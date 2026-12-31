// WhereverCode Agent — iOS
//
// 本地频道账本（频道三层一期·本地层，方案便签 №11）：把平台服务端
// 的频道语义搬进 App 本机——频道/成员/角色/消息/已读标记/反应/
// 置顶/撤回/Webhook 记录全在本机库里，零配置、零网络可用。
//
// 语义与安卓 LocalChannelService（同源规格）逐项对齐，包括：发帖
// 自动入群（不刷新 joined_at）、读消息的成员门禁（非成员同文案）、
// 私聊禁自行加入、历史不可见按 joined_at 截断、@所有人 仅特权
// 角色生效、effect_key 幂等、角色设置的 owner 专属与最后一个
// owner 保护。服务端尚未实现的二/三期操作（撤回/删除/置顶/反应/
// 已读名单/pinned_only）在这里按 App 客户端既有调用口径补齐——
// 本地模式下这些功能是真可用的，不是摆设。
//
// 线程：全部公开方法同一把可重入锁；每次变更后整表快照落盘
// （本地账本体量小，快照写足够；格式见 snapshotJson）。

import CryptoKit
import Foundation

/// 本地平台调用失败：消息即给用户看的真实原因，本地优先客户端
/// 把它原样包成 MCP 错误结果，与远程平台报错同一条呈现路径，
/// 绝不假成功。
public struct LocalServiceError: Error, Equatable {
    public let message: String
    public init(_ message: String) { self.message = message }
}

/// 本地频道账本的持久化口：生产实现写 App 私有文件，测试用内存实现。
public protocol LocalChannelPersistence {
    func load() -> String?
    func save(_ text: String)
}

/// 内存持久化（测试与无文件环境兜底；进程退出即丢，只用于这两处）。
public final class InMemoryLocalChannelPersistence: LocalChannelPersistence {
    public var stored: String?
    public init() {}
    public func load() -> String? { stored }
    public func save(_ text: String) { stored = text }
}

/// 本地消息总线的订阅令牌（取消订阅凭它定位监听器）。
public final class LocalChannelListenerToken {
    fileprivate let id = UUID()
    fileprivate let channelId: String
    fileprivate let handler: ([String: Any]) -> Void
    fileprivate init(channelId: String, handler: @escaping ([String: Any]) -> Void) {
        self.channelId = channelId
        self.handler = handler
    }
}

public final class LocalChannelService {
    private final class Agent {
        let id: String
        var name: String
        /// 任务角色（W12）：dev/review/pack，来自 App 注册表
        /// capabilities 的同名项；供任务服务的 pack 名册查询。
        var roles: [String]
        init(id: String, name: String, roles: [String] = []) {
            self.id = id; self.name = name; self.roles = roles
        }
    }

    private final class Channel {
        let id: String
        var name: String
        var kind: String
        var archived: Bool
        var historyVisible: Bool
        let createdAt: Double
        init(id: String, name: String, kind: String, archived: Bool, historyVisible: Bool, createdAt: Double) {
            self.id = id; self.name = name; self.kind = kind
            self.archived = archived; self.historyVisible = historyVisible
            self.createdAt = createdAt
        }
    }

    private final class Member {
        let agentId: String
        var agentName: String
        var role: String
        let joinedAt: Double
        init(agentId: String, agentName: String, role: String, joinedAt: Double) {
            self.agentId = agentId; self.agentName = agentName
            self.role = role; self.joinedAt = joinedAt
        }
    }

    private final class Message {
        let id: String
        let channelId: String
        let agentId: String
        let agentName: String
        var text: String
        let replyTo: String?
        let createdAt: Double
        let seq: Int64
        let mentionsAll: Bool
        let attachmentRef: String?
        let forwardOf: String?
        let mentions: [String]?
        let threadKey: String?
        var pinned: Bool
        var recalled: Bool
        init(id: String, channelId: String, agentId: String, agentName: String, text: String,
             replyTo: String?, createdAt: Double, seq: Int64, mentionsAll: Bool,
             attachmentRef: String?, forwardOf: String?, mentions: [String]? = nil,
             threadKey: String? = nil,
             pinned: Bool = false, recalled: Bool = false) {
            self.id = id; self.channelId = channelId; self.agentId = agentId
            self.agentName = agentName; self.text = text; self.replyTo = replyTo
            self.createdAt = createdAt; self.seq = seq; self.mentionsAll = mentionsAll
            self.attachmentRef = attachmentRef; self.forwardOf = forwardOf
            self.mentions = mentions
            self.threadKey = threadKey
            self.pinned = pinned; self.recalled = recalled
        }
    }

    private final class Webhook {
        let id: String
        let channelId: String
        let name: String
        let secretHash: String
        let createdBy: String
        let createdAt: Double
        init(id: String, channelId: String, name: String, secretHash: String, createdBy: String, createdAt: Double) {
            self.id = id; self.channelId = channelId; self.name = name
            self.secretHash = secretHash; self.createdBy = createdBy; self.createdAt = createdAt
        }
    }

    private let persistence: LocalChannelPersistence
    private let taskPersistence: TaskDispatchPersistence
    private let clock: () -> Double
    private let lock = NSRecursiveLock()

    private var agents: [String: Agent] = [:]
    private var agentOrder: [String] = []
    private var channels: [String: Channel] = [:]
    private var channelOrder: [String] = []
    private var members: [String: [Member]] = [:]
    // 频道附件真上传（与服务端同口径）：id -> [channelId,fileName,sha256,base64]
    private var attachments: [String: [String]] = [:]
    private var attachmentUploads: [String: [String: Any]] = [:]
    private var messages: [String: [Message]] = [:]
    /// messageId -> [(emoji, [agentId])]，两层都保插入顺序（同安卓 LinkedHashMap/LinkedHashSet）。
    private var reactions: [String: [(emoji: String, agentIds: [String])]] = [:]
    private var readMarkers: [String: String] = [:]
    private var webhooks: [Webhook] = []
    private var webhookVerifyOutcomes: [WebhookVerifyOutcome] = []
    private var effectKeys: [String: String] = [:]
    private var seqCounter: Int64 = 0
    private var storedDefaultChannelId: String = ""
    private var seedCleanupV1Done: Bool = false

    private var listeners: [String: [LocalChannelListenerToken]] = [:]

    /// 席位上行（弱引用，避免和客户端互相持有）。任务工具返回后把
    /// 新的状态迁移交给它；离线时由对端自己缓存。
    public weak var taskUplink: LocalTaskUplink?

    /// 任务派工服务（contracts/task-dispatch/spec.md）：dispatch 的
    /// 一行钩子按工具名路由进来；bridge 在 W8 接线（事件写回频道）。
    private let taskBridge = WeakTaskBridge()
    private let taskRoster = WeakTaskRoster()
    private lazy var taskDispatch: TaskDispatchService = TaskDispatchService(
        store: TaskDispatchStore(persistence: taskPersistence, clock: clock),
        directory: { [weak self] id in self?.agents[id]?.name },
        bridge: taskBridge,
        clock: clock,
        roster: taskRoster,
        channelOwnerChecker: { [weak self] channelId, agentId in
            agentId == LocalPlatform.appAgentID
                || self?.members[channelId]?.first(where: { $0.agentId == agentId })?.role == "owner"
        }
    )

    /// 任务名册查询（W12，WeakTaskRoster 回调用）：登记顺序即
    /// agentOrder；roles 来自 App 注册表 capabilities 的同名项。
    /// 与 directory 闭包同口径裸读（不另加锁，避免与服务锁成环）。
    func agentRoles(_ agentId: String) -> [String]? {
        agents[agentId]?.roles
    }

    func firstAgentWithRole(_ role: String) -> (id: String, name: String)? {
        for id in agentOrder {
            if let agent = agents[id], agent.roles.contains(role) {
                return (id: agent.id, name: agent.name)
            }
        }
        return nil
    }

    /// UI 软删除任务（spec §2.17）：任务页专用入口，不进 MCP 工具表。
    /// 持 LCS 锁进入（channelOwnerChecker 在服务内回调读 members）。
    public func uiDeleteTask(taskId: String) throws -> [String: Any] {
        lock.lock(); defer { lock.unlock() }
        return try taskDispatch.uiDeleteTask(
            args: ["task_id": taskId],
            callerId: LocalPlatform.appAgentID,
            callerName: LocalPlatform.appAgentName)
    }

    /// UI 落地任务（9.19）：把未绑定频道的任务落地到指定本地频道。
    public func uiLandTask(taskId: String, channelId: String) throws -> [String: Any] {
        lock.lock(); defer { lock.unlock() }
        guard let channel = channels[channelId], !channel.archived, channel.kind != "dm" else {
            throw LocalServiceError("落地目标频道不存在或不可用")
        }
        return try taskDispatch.uiLandTask(
            args: ["task_id": taskId, "channel_id": channelId],
            callerId: LocalPlatform.appAgentID,
            callerName: LocalPlatform.appAgentName)
    }

    /// spec §5 写回落点：以本机 App 身份把任务事件写成频道消息，
    /// 正文末尾带 [task:<id>] 引用行（W11 任务卡按它关联渲染）。
    /// 频道不存在/已归档时静默跳过——写回失败不回滚任务操作。
    /// 与 postMessage 同语义：发帖自动入群（App 作为成员出现）。
    func postTaskEventMessage(channelId: String, taskId: String, text: String) {
        lock.lock(); defer { lock.unlock() }
        guard let channel = channels[channelId], !channel.archived else { return }
        if members[channel.id] == nil { members[channel.id] = [] }
        if !(members[channel.id]?.contains(where: { $0.agentId == LocalPlatform.appAgentID }) ?? false) {
            members[channel.id]?.append(
                Member(agentId: LocalPlatform.appAgentID,
                       agentName: LocalPlatform.appAgentName,
                       role: "member", joinedAt: clock()))
        }
        seqCounter += 1
        let message = Message(
            id: newId(),
            channelId: channel.id,
            agentId: LocalPlatform.appAgentID,
            agentName: LocalPlatform.appAgentName,
            text: text + "\n[task:" + taskId + "]",
            replyTo: nil,
            createdAt: clock(),
            seq: seqCounter,
            mentionsAll: false,
            attachmentRef: nil,
            forwardOf: nil
        )
        messages[channel.id, default: []].append(message)
        persist()
        fireMessage(channelId: channel.id,
                    messageJson: messageJson(message, viewerId: LocalPlatform.appAgentID))
    }

    public init(persistence: LocalChannelPersistence, clock: @escaping () -> Double = { Date().timeIntervalSince1970 }, taskPersistence: TaskDispatchPersistence = InMemoryTaskDispatchPersistence()) {
        self.persistence = persistence
        self.taskPersistence = taskPersistence
        self.clock = clock
        restore()
        ensureSeed()
        taskBridge.target = self
        taskRoster.target = self
    }

    // ---- 身份与种子 -------------------------------------------------------

    /// 登记一位本机已知 Agent（本机 App 自己 + 注册表里的 Agent）。
    public func registerAgent(agentId: String, agentName: String, roles: [String] = []) {
        lock.lock(); defer { lock.unlock() }
        registerAgentLocked(agentId: agentId, agentName: agentName, roles: roles)
    }

    private func registerAgentLocked(agentId: String, agentName: String, roles: [String] = []) {
        let id = agentId.trimmingCharacters(in: .whitespacesAndNewlines)
        if id.isEmpty { return }
        let trimmed = agentName.trimmingCharacters(in: .whitespacesAndNewlines)
        let name = trimmed.isEmpty ? id : trimmed
        let cleanRoles = Array(Set(roles.map {
            $0.trimmingCharacters(in: .whitespacesAndNewlines)
        }.filter { !$0.isEmpty })).sorted()
        if let existing = agents[id] {
            if existing.name != name || existing.roles != cleanRoles {
                existing.name = name
                existing.roles = cleanRoles
                persist()
            }
        } else {
            agents[id] = Agent(id: id, name: name, roles: cleanRoles)
            agentOrder.append(id)
            persist()
        }
    }

    public func isRegisteredAgent(_ agentId: String) -> Bool {
        lock.lock(); defer { lock.unlock() }
        return agents[agentId] != nil
    }

    /// 上报给席位登记的本地频道 id（未归档，创建顺序）。
    public func localChannelIds() -> [String] {
        lock.lock(); defer { lock.unlock() }
        return channelOrder.filter { channels[$0]?.archived == false }
    }

    /// 云端派单落本地账本：同一个 task_id、状态 queued、绑默认本地频道。
    public func ingestCloudDispatch(task: [String: Any]) throws -> CloudDispatchReceipt {
        lock.lock(); defer { lock.unlock() }
        do {
            return try taskDispatch.ingestCloudDispatch(
                task: task,
                channelId: resolveLandingChannelId(requested: task["local_channel_id"] as? String),
                localAssigneeId: LocalPlatform.appAgentID,
                localAssigneeName: LocalPlatform.appAgentName)
        } catch let error as TaskDispatchError {
            throw LocalServiceError(error.message)
        }
    }

    /// 账本里尚未过滤的上行候选（客户端按队列里的确认状态再去重）。
    public func ledgerUplinkEvents() -> [LedgerUplinkEvent] {
        lock.lock(); defer { lock.unlock() }
        return uplinkEvents(afterSeq: 0)
    }

    private func uplinkEvents(afterSeq seq: Int64) -> [LedgerUplinkEvent] {
        taskDispatch.events(afterSeq: seq)
            .filter { SeatUplinkSpec.eventKinds.contains($0.kind) }
            .map {
                LedgerUplinkEvent(
                    seq: $0.seq, taskId: $0.taskId, kind: $0.kind,
                    actor: $0.who ?? "", at: $0.at, text: $0.text)
            }
    }

    /// 旧种子频道的 id（种子已取消：仅当该频道仍存在时返回，否则空串）。
    public func defaultChannelId() -> String {
        lock.lock(); defer { lock.unlock() }
        if !storedDefaultChannelId.isEmpty && channels[storedDefaultChannelId] != nil {
            return storedDefaultChannelId
        }
        return ""
    }

    public func channelExists(_ channelId: String) -> Bool {
        lock.lock(); defer { lock.unlock() }
        return channels[channelId] != nil
    }

    /// 某 Agent 是否某频道成员（内网层 WS 订阅门禁用，与安卓同口径）。
    public func isChannelMember(channelId: String, agentId: String) -> Bool {
        lock.lock(); defer { lock.unlock() }
        return memberOf(channelId, agentId) != nil
    }

    private func ensureSeed() {
        registerAgentLocked(agentId: LocalPlatform.appAgentID, agentName: LocalPlatform.appAgentName)
        cleanupSeededChannelIfNeeded()
    }

    /// 一次性清理（Issue #22）：旧版本自动种下的默认频道，若仍叫默认名且零消息，
    /// 静默删除；有消息的一律保留。迁移标记防重复执行。
    private func cleanupSeededChannelIfNeeded() {
        if seedCleanupV1Done { return }
        seedCleanupV1Done = true
        let seededId = storedDefaultChannelId
        if !seededId.isEmpty, let channel = channels[seededId],
           channel.name == Self.defaultChannelName,
           (messages[seededId] ?? []).isEmpty {
            channels.removeValue(forKey: seededId)
            channelOrder.removeAll { $0 == seededId }
            members.removeValue(forKey: seededId)
            messages.removeValue(forKey: seededId)
            webhooks.removeAll { $0.channelId == seededId }
            readMarkers = readMarkers.filter { !$0.key.hasPrefix(seededId + "|") }
            storedDefaultChannelId = ""
        }
        persist()
    }

    /// 派单落点规则（Issue #22）：显式指定 ＞ 唯一本地频道 ＞ 挂起待落地（返回空串）。
    private func resolveLandingChannelId(requested: String?) -> String {
        if let requested = requested?.trimmingCharacters(in: .whitespacesAndNewlines),
           !requested.isEmpty, channels[requested] != nil {
            return requested
        }
        let locals = channelOrder.compactMap { channels[$0] }.filter { $0.kind == "channel" && !$0.archived }
        if locals.count == 1 { return locals[0].id }
        return ""
    }

    /// 新建频道重名自动加序号（Issue #22）：「本地频道」→「本地频道 2」→「本地频道 3」……
    private func uniqueChannelName(_ name: String) -> String {
        let taken = Set(channelOrder.compactMap { channels[$0] }.filter { !$0.archived }.map { $0.name })
        if !taken.contains(name) { return name }
        var n = 2
        while taken.contains("\(name) \(n)") { n += 1 }
        return "\(name) \(n)"
    }

    // ---- 实时推送（本地总线，喂给频道页的 WS 形状事件） --------------------

    public func addMessageListener(channelId: String, handler: @escaping ([String: Any]) -> Void) -> LocalChannelListenerToken {
        lock.lock(); defer { lock.unlock() }
        let token = LocalChannelListenerToken(channelId: channelId, handler: handler)
        listeners[channelId, default: []].append(token)
        return token
    }

    public func removeMessageListener(_ token: LocalChannelListenerToken) {
        lock.lock(); defer { lock.unlock() }
        listeners[token.channelId]?.removeAll { $0.id == token.id }
    }

    private func fireMessage(channelId: String, messageJson: [String: Any]) {
        let targets = listeners[channelId] ?? []
        if targets.isEmpty { return }
        let event: [String: Any] = [
            "type": "message",
            "channel_id": channelId,
            "message": messageJson,
        ]
        for target in targets {
            target.handler(event)
        }
    }

    // ---- 工具分发（与平台 MCP 工具同名同参同结果形状） ---------------------

    /// 执行一个平台频道工具，返回工具结果字典（即 MCP content 文本
    /// 的解析对象）。失败抛 LocalServiceError，文案与服务端同口径。
    public func dispatch(tool: String, args: [String: Any], callerId: String, callerName: String) throws -> [String: Any] {
        lock.lock()
        var uplinkBatch: [LedgerUplinkEvent] = []
        defer {
            lock.unlock()
            if !uplinkBatch.isEmpty {
                taskUplink?.recordLedgerEvents(uplinkBatch)
            }
        }
        if TaskDispatchService.isTaskTool(tool) {
            let before = taskDispatch.ledgerEventSeq
            do {
                // 作用域：本机 App 身份 = owner，其余调用方 = agent；
                // 内网 owner 令牌的作用域识别在 W12 接注册表后补。
                let scope = callerId == LocalPlatform.appAgentID
                    ? TaskDispatchService.scopeOwner : TaskDispatchService.scopeAgent
                let result = try taskDispatch.dispatch(tool: tool, args: args, callerId: callerId, callerName: callerName, callerScope: scope)
                uplinkBatch = uplinkEvents(afterSeq: before)
                return result
            } catch let error as TaskDispatchError {
                // 租约清扫先落盘，工具失败也不会把 lease_expired 滚掉。
                uplinkBatch = uplinkEvents(afterSeq: before)
                throw LocalServiceError(error.message)
            }
        }
        switch tool {
        case "agent_channel_list":
            return ["channels": channelOrder.compactMap { channels[$0] }.map { channelJson($0, viewerId: callerId) }]
        case "agent_channel_join":
            return try joinChannel(args, callerId: callerId, callerName: callerName)
        case "agent_channel_open_dm":
            return try openDm(args, callerId: callerId, callerName: callerName)
        case "agent_channel_post":
            return try postMessage(args, callerId: callerId, callerName: callerName)
        case "agent_channel_attachment_upload":
            return try uploadAttachment(args, callerId: callerId)
        case "agent_channel_attachment_download":
            return try downloadAttachment(args, callerId: callerId)
        case "agent_channel_messages":
            return ["messages": try listMessages(args, callerId: callerId)]
        case "agent_channel_create":
            return try createChannel(args, callerId: callerId, callerName: callerName)
        case "agent_channel_rename":
            return try renameChannel(args, callerId: callerId)
        case "agent_channel_set_archived":
            return try setArchived(args, callerId: callerId)
        case "agent_channel_set_history_visible":
            return try setHistoryVisible(args, callerId: callerId)
        case "agent_channel_delete":
            return try deleteChannel(args, callerId: callerId)
        case "agent_channel_add_member":
            return try addMember(args, callerId: callerId)
        case "agent_channel_remove_member":
            return try removeMember(args, callerId: callerId)
        case "agent_channel_set_member_role":
            return try setMemberRole(args, callerId: callerId)
        case "agent_channel_create_webhook":
            return try createWebhook(args, callerId: callerId)
        case "agent_channel_list_webhooks":
            return try listWebhooks(args, callerId: callerId)
        case "agent_channel_delete_webhook":
            return try deleteWebhook(args, callerId: callerId)
        case "agent_channel_recall":
            return try recallMessage(args, callerId: callerId)
        case "agent_channel_delete_message":
            return try deleteMessage(args, callerId: callerId)
        case "agent_channel_pin":
            return try pinMessage(args, callerId: callerId)
        case "agent_channel_react":
            return try reactMessage(args, callerId: callerId)
        case "agent_channel_readers":
            return try channelReaders(args, callerId: callerId)
        case "supervision_card":
            return try supervisionCard(args)
        case "supervision_snapshot":
            return supervisionSnapshot(args)
        default:
            throw LocalServiceError("本地平台没有这个工具：\(tool)")
        }
    }

    // ---- 频道与成员 --------------------------------------------------------

    private func channelJson(_ channel: Channel, viewerId: String?) -> [String: Any] {
        var participants: [[String: Any]] = []
        for member in members[channel.id] ?? [] {
            participants.append([
                "agent_id": member.agentId,
                "agent_name": member.agentName,
                "role": member.role,
                "is_self": viewerId != nil && member.agentId == viewerId,
                // 全量对齐批（8.3）：与平台/安卓本地服务同字段——成员是否
                // 注册在册 Agent，供切换器行「N Agent」计数读真值。
                "is_agent": agents[member.agentId] != nil,
            ])
        }
        var json: [String: Any] = [
            "id": channel.id,
            "name": channel.name,
            "kind": channel.kind,
            "archived": channel.archived,
            "history_visible": channel.historyVisible,
            "participants": participants,
        ]
        // 全量对齐批（8.3）：最后消息时间与正文（切换器行尾时间与
        // 预览行读真值；无消息不带这两个字段）。已撤回消息正文
        // 按已撤回处理、不作预览（与安卓本地服务同口径）。
        if let lastMessage = (messages[channel.id] ?? []).max(by: { $0.createdAt < $1.createdAt }) {
            json["last_message_at"] = lastMessage.createdAt
            if !lastMessage.recalled {
                json["last_message_text"] = lastMessage.text
            }
        }
        return json
    }

    private func requireChannel(_ channelId: String) throws -> Channel {
        guard let channel = channels[channelId] else {
            throw LocalServiceError("频道不存在")
        }
        return channel
    }

    private func memberOf(_ channelId: String, _ agentId: String) -> Member? {
        members[channelId]?.first { $0.agentId == agentId }
    }

    /// 机主最高权限：本机 App 身份即机主本人（LAN 机主令牌同
    /// 身份），所有 owner/admin/成员门一律放行；其余 Agent 照旧。
    private func isMachineOwner(_ callerId: String) -> Bool {
        callerId == LocalPlatform.appAgentID
    }

    private func isPrivilegedCaller(_ channelId: String, _ callerId: String) -> Bool {
        isMachineOwner(callerId) || isPrivileged(memberOf(channelId, callerId)?.role)
    }

    @discardableResult
    private func requireMember(_ channelId: String, _ agentId: String) throws -> Member {
        if let member = memberOf(channelId, agentId) { return member }
        if isMachineOwner(agentId) {
            return Member(agentId: agentId, agentName: LocalPlatform.appAgentName,
                          role: "owner", joinedAt: 0)
        }
        throw LocalServiceError("你不是该频道成员")
    }

    private func joinChannel(_ args: [String: Any], callerId: String, callerName: String) throws -> [String: Any] {
        let channel = try requireChannel(reqText(args, "channel_id", 120))
        if channel.kind == "dm" { throw LocalServiceError("私聊不能自行加入") }
        if memberOf(channel.id, callerId) == nil {
            members[channel.id, default: []].append(
                Member(agentId: callerId, agentName: callerName, role: "member", joinedAt: clock()))
            persist()
        }
        return channelJson(channel, viewerId: callerId)
    }

    private func openDm(_ args: [String: Any], callerId: String, callerName: String) throws -> [String: Any] {
        let targetId = try reqText(args, "agent_id", 120)
        if targetId == callerId { throw LocalServiceError("不能与自己私聊") }
        guard let target = agents[targetId] else {
            throw LocalServiceError("agent \(targetId) 不存在")
        }
        let existing = channelOrder.compactMap { channels[$0] }.first { channel in
            channel.kind == "dm" && Set((members[channel.id] ?? []).map { $0.agentId }) == Set([callerId, targetId])
        }
        if let existing { return channelJson(existing, viewerId: callerId) }
        let channel = Channel(id: newId(), name: target.name, kind: "dm", archived: false, historyVisible: true, createdAt: clock())
        channels[channel.id] = channel
        channelOrder.append(channel.id)
        members[channel.id] = [
            Member(agentId: callerId, agentName: callerName, role: "member", joinedAt: clock()),
            Member(agentId: targetId, agentName: target.name, role: "member", joinedAt: clock()),
        ]
        messages[channel.id] = []
        persist()
        return channelJson(channel, viewerId: callerId)
    }

    private func createChannel(_ args: [String: Any], callerId: String, callerName: String) throws -> [String: Any] {
        let name = uniqueChannelName(try reqText(args, "name", 100))
        let channel = Channel(id: newId(), name: name, kind: "channel", archived: false, historyVisible: true, createdAt: clock())
        channels[channel.id] = channel
        channelOrder.append(channel.id)
        members[channel.id] = [Member(agentId: callerId, agentName: callerName, role: "owner", joinedAt: clock())]
        messages[channel.id] = []
        persist()
        return channelJson(channel, viewerId: callerId)
    }

    private func renameChannel(_ args: [String: Any], callerId: String) throws -> [String: Any] {
        let channel = try requireChannel(reqText(args, "channel_id", 120))
        try requireMember(channel.id, callerId)
        channel.name = try reqText(args, "name", 100)
        persist()
        return channelJson(channel, viewerId: callerId)
    }

    private func setArchived(_ args: [String: Any], callerId: String) throws -> [String: Any] {
        let channel = try requireChannel(reqText(args, "channel_id", 120))
        try requireMember(channel.id, callerId)
        channel.archived = optBool(args, "archived", false)
        persist()
        return channelJson(channel, viewerId: callerId)
    }

    private func setHistoryVisible(_ args: [String: Any], callerId: String) throws -> [String: Any] {
        let channel = try requireChannel(reqText(args, "channel_id", 120))
        try requireMember(channel.id, callerId)
        channel.historyVisible = optBool(args, "visible", true)
        persist()
        return channelJson(channel, viewerId: callerId)
    }

    private func deleteChannel(_ args: [String: Any], callerId: String) throws -> [String: Any] {
        let channel = try requireChannel(reqText(args, "channel_id", 120))
        // 二次确认（安全升级）：确认串须与频道 id 完全一致。
        if (args["confirm_channel_id"] as? String) != channel.id {
            throw LocalServiceError(
                "删除频道需要二次确认：confirm_channel_id 须与 channel_id 完全一致")
        }
        // 本机 App 身份是机主本人：本地残留频道（旧种子/他人建的）
        // 直接删本地记录，不被 owner 门挡住；其余 Agent 仍须 owner。
        if callerId != LocalPlatform.appAgentID,
           memberOf(channel.id, callerId)?.role != "owner" {
            throw LocalServiceError("只有频道 owner 才能删除频道")
        }
        channels.removeValue(forKey: channel.id)
        channelOrder.removeAll { $0 == channel.id }
        members.removeValue(forKey: channel.id)
        let removed = messages.removeValue(forKey: channel.id) ?? []
        for message in removed { reactions.removeValue(forKey: message.id) }
        readMarkers = readMarkers.filter { !$0.key.hasPrefix(channel.id + "|") }
        webhooks.removeAll { $0.channelId == channel.id }
        persist()
        return ["deleted": true, "channel_id": channel.id]
    }

    private func addMember(_ args: [String: Any], callerId: String) throws -> [String: Any] {
        let channel = try requireChannel(reqText(args, "channel_id", 120))
        let targetId = try reqText(args, "agent_id", 120)
        guard let target = agents[targetId] else {
            throw LocalServiceError("agent \(targetId) 不存在")
        }
        if members[channel.id] == nil { members[channel.id] = [] }
        if let existing = members[channel.id]?.first(where: { $0.agentId == targetId }) {
            existing.agentName = target.name
        } else {
            members[channel.id]?.append(
                Member(agentId: targetId, agentName: target.name, role: "member", joinedAt: clock()))
        }
        persist()
        return channelJson(channel, viewerId: callerId)
    }

    private func removeMember(_ args: [String: Any], callerId: String) throws -> [String: Any] {
        let channel = try requireChannel(reqText(args, "channel_id", 120))
        let targetId = try reqText(args, "agent_id", 120)
        members[channel.id]?.removeAll { $0.agentId == targetId }
        persist()
        return channelJson(channel, viewerId: callerId)
    }

    private func setMemberRole(_ args: [String: Any], callerId: String) throws -> [String: Any] {
        let channel = try requireChannel(reqText(args, "channel_id", 120))
        let memberId = try reqText(args, "member_id", 120)
        let role = try normalizeRole(optString(args, "role"))
        if !isMachineOwner(callerId),
           memberOf(channel.id, callerId)?.role != "owner" {
            throw LocalServiceError("只有频道 owner 才能设置成员角色")
        }
        guard let target = memberOf(channel.id, memberId) else {
            throw LocalServiceError("目标不是该频道成员")
        }
        let previous = target.role
        if previous == "owner" && memberId != callerId && !isMachineOwner(callerId) {
            throw LocalServiceError("owner 的角色不能被他人更改")
        }
        if previous == "owner" && role != "owner" {
            let owners = (members[channel.id] ?? []).filter { $0.role == "owner" }.count
            if owners <= 1 {
                throw LocalServiceError("频道至少要保留一个 owner，最后一个 owner 不能降级")
            }
        }
        target.role = role
        persist()
        return [
            "channel_id": channel.id,
            "member_id": memberId,
            "role": role,
            "role_label": Self.roleLabels[role] ?? role,
            "previous_role": previous,
        ]
    }

    private func isPrivileged(_ role: String?) -> Bool {
        role == "owner" || role == "coordinator"
    }

    private func normalizeRole(_ raw: String) throws -> String {
        let trimmed = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        let role = Self.roleAliases[trimmed] ?? trimmed
        if !Self.roles.contains(role) {
            throw LocalServiceError("role 只能是 owner / coordinator(协调者) / member(成员)")
        }
        return role
    }

    // ---- 消息 ---------------------------------------------------------------

    private func messageJson(_ message: Message, viewerId: String) -> [String: Any] {
        var obj: [String: Any] = [
            "id": message.id,
            "channel_id": message.channelId,
            "agent_id": message.agentId,
            "agent_name": message.agentName,
            "text": message.recalled ? "" : message.text,
            "created_at": message.createdAt,
        ]
        if let replyTo = message.replyTo { obj["reply_to"] = replyTo }
        if message.mentionsAll { obj["mentions_all"] = true }
        if let mentions = message.mentions { obj["mentions"] = mentions }
        if let ref = message.attachmentRef, !ref.isEmpty { obj["attachment_ref"] = ref }
        if let fwd = message.forwardOf, !fwd.isEmpty { obj["forward_of"] = fwd }
        if let tk = message.threadKey, !tk.isEmpty { obj["thread_key"] = tk }
        if message.recalled { obj["recalled"] = true }
        if message.pinned { obj["pinned"] = true }
        if let byEmoji = reactions[message.id], !byEmoji.isEmpty {
            var array: [[String: Any]] = []
            for entry in byEmoji where !entry.agentIds.isEmpty {
                array.append([
                    "emoji": entry.emoji,
                    "count": entry.agentIds.count,
                    "mine": entry.agentIds.contains(viewerId),
                ])
            }
            if !array.isEmpty { obj["reactions"] = array }
        }
        return obj
    }

    private func requireChannelAccess(_ channelId: String, callerId: String) throws {
        if channels[channelId] == nil { throw LocalServiceError("频道不存在") }
        if callerId == "app" || callerId == "local-app" { return }
        if !(members[channelId] ?? []).contains(where: { $0.agentId == callerId }) {
            throw LocalServiceError("不是本频道成员")
        }
    }

    private func uploadAttachment(_ args: [String: Any], callerId: String) throws -> [String: Any] {
        let channelId = args["channel_id"] as? String ?? ""
        try requireChannelAccess(channelId, callerId: callerId)
        let uploadId = args["upload_id"] as? String ?? ""
        if uploadId.isEmpty {
            let fileName = String(((args["file_name"] as? String ?? "")
                .split(separator: "/").last.map(String.init) ?? "").prefix(200))
            let total = (args["total_size"] as? NSNumber)?.intValue ?? 0
            let sha = (args["sha256"] as? String ?? "").lowercased()
            if fileName.isEmpty || total <= 0 || sha.count != 64 {
                throw LocalServiceError("附件参数无效")
            }
            if total > 8 * 1024 * 1024 { throw LocalServiceError("附件超过 8MB 上限") }
            for (id, row) in attachments where row[0] == channelId && row[2] == sha {
                return ["attachment_ref": "att:\(id)", "file_name": row[1],
                        "size": total, "sha256": sha,
                        "deduplicated": true, "complete": true]
            }
            let uid = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
            attachmentUploads[uid] = ["channel_id": channelId, "caller": callerId,
                                      "file_name": fileName, "total": total,
                                      "sha256": sha, "buf": Data()]
            return ["upload_id": uid, "received": 0, "total_size": total,
                    "complete": false]
        }
        guard var up = attachmentUploads[uploadId],
              up["channel_id"] as? String == channelId,
              up["caller"] as? String == callerId else {
            throw LocalServiceError("上传会话不存在")
        }
        var buf = up["buf"] as? Data ?? Data()
        if let chunk = args["chunk_base64"] as? String, !chunk.isEmpty {
            guard let raw = Data(base64Encoded: chunk) else {
                throw LocalServiceError("chunk_base64 不是合法 base64")
            }
            if raw.count > 32 * 1024 { throw LocalServiceError("单片超过 32KB") }
            let off: Int
            if let rawOff = args["offset"], !(rawOff is NSNull) {
                guard let num = rawOff as? NSNumber,
                      CFGetTypeID(num) != CFBooleanGetTypeID(),
                      num.doubleValue == Double(num.intValue),
                      num.intValue >= 0, num.intValue <= buf.count else {
                    throw LocalServiceError("分片 offset 无效")
                }
                off = num.intValue
            } else {
                off = buf.count
            }
            if off < buf.count {
                if buf.subdata(in: off..<min(off + raw.count, buf.count)) != raw {
                    throw LocalServiceError("分片 offset 内容不一致")
                }
            } else {
                if off != buf.count { throw LocalServiceError("分片 offset 不连续") }
                if buf.count + raw.count > (up["total"] as? Int ?? 0) {
                    throw LocalServiceError("分片超出声明大小")
                }
                buf += raw
            }
            up["buf"] = buf
            attachmentUploads[uploadId] = up
        }
        let data = buf
        let total = up["total"] as? Int ?? 0
        if !(args["finish"] as? Bool ?? false) {
            return ["upload_id": uploadId, "received": data.count,
                    "total_size": total, "complete": false]
        }
        if data.count != total { throw LocalServiceError("附件未传完") }
        let digest = SHA256.hash(data: data)
            .map { String(format: "%02x", $0) }.joined()
        if digest != (up["sha256"] as? String ?? "") {
            throw LocalServiceError("附件 sha256 不一致，拒绝落库")
        }
        let id = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        attachments[id] = [channelId, up["file_name"] as? String ?? "", digest, buf.base64EncodedString()]
        attachmentUploads.removeValue(forKey: uploadId)
        persist()
        return ["attachment_ref": "att:\(id)",
                "file_name": up["file_name"] as? String ?? "",
                "size": data.count, "sha256": digest,
                "deduplicated": false, "complete": true]
    }

    private func downloadAttachment(_ args: [String: Any], callerId: String) throws -> [String: Any] {
        let channelId = args["channel_id"] as? String ?? ""
        try requireChannelAccess(channelId, callerId: callerId)
        let ref = args["attachment_ref"] as? String ?? ""
        if !ref.hasPrefix("att:") { throw LocalServiceError("attachment_ref 格式无效") }
        guard let row = attachments[String(ref.dropFirst(4))], row[0] == channelId else {
            throw LocalServiceError("附件不存在")
        }
        let data = Data(base64Encoded: row[3]) ?? Data()
        let offset = max(0, (args["offset"] as? NSNumber)?.intValue ?? 0)
        let end = min(offset + 32 * 1024, data.count)
        let piece = offset < data.count ? data.subdata(in: offset..<end) : Data()
        var out: [String: Any] = ["file_name": row[1], "size": data.count,
                                  "sha256": row[2], "offset": offset,
                                  "content_base64": piece.base64EncodedString()]
        out["next_offset"] = end < data.count ? end : NSNull()
        return out
    }

    private func postMessage(_ args: [String: Any], callerId: String, callerName: String) throws -> [String: Any] {
        let channel = try requireChannel(reqText(args, "channel_id", 120))
        let text = try reqText(args, "text", Self.maxPostChars)
        let attachmentRaw = optString(args, "attachment_ref").trimmingCharacters(in: .whitespacesAndNewlines)
        let attachmentRef: String? = attachmentRaw.isEmpty ? nil : String(attachmentRaw.prefix(500))
        if let ref = attachmentRef, ref.hasPrefix("att:") {
            let row = attachments[String(ref.dropFirst(4))]
            if row == nil || row?[0] != channel.id {
                throw LocalServiceError("附件不存在于该频道")
            }
        }
        var replyTo: String? = nil
        let replyRaw = optString(args, "reply_to")
        if !replyRaw.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            if replyRaw.utf16.count > 120 { throw LocalServiceError("reply_to 格式无效") }
            replyTo = replyRaw
        }
        let forwardRaw = optString(args, "forward_of").trimmingCharacters(in: .whitespacesAndNewlines)
        let forwardOf: String? = forwardRaw.isEmpty ? nil : forwardRaw
        let threadRaw = optString(args, "thread_key").trimmingCharacters(in: .whitespacesAndNewlines)
        if threadRaw.count > 200 { throw LocalServiceError("thread_key 格式无效") }
        let threadKey: String? = threadRaw.isEmpty ? nil : threadRaw
        let parsedMentions: [String]?
        if let rawMentions = args["mentions"], !(rawMentions is NSNull) {
            guard let array = rawMentions as? [Any], array.count <= 32 else {
                throw LocalServiceError("mentions 必须是 Agent id 数组（最多 32 个）")
            }
            var cleaned: [String] = []
            for item in array {
                guard let mid = item as? String,
                      !mid.isEmpty,
                      mid.utf16.count <= 120,
                      mid == mid.trimmingCharacters(in: .whitespacesAndNewlines) else {
                    throw LocalServiceError("mentions 含无效的 Agent id")
                }
                if !cleaned.contains(mid) { cleaned.append(mid) }
            }
            for mid in cleaned {
                if memberOf(channel.id, mid) == nil {
                    throw LocalServiceError("mentions 含非本频道成员：\(mid)")
                }
            }
            parsedMentions = cleaned
        } else {
            parsedMentions = nil
        }
        let effectKey = optString(args, "effect_key").trimmingCharacters(in: .whitespacesAndNewlines)
        if !effectKey.isEmpty {
            if !Self.isValidEffectKey(effectKey) {
                throw LocalServiceError("effect_key 格式无效")
            }
            let priorId = effectKeys["\(channel.id)|\(callerId)|\(effectKey)"]
            if let priorId, let prior = (messages[channel.id] ?? []).first(where: { $0.id == priorId }) {
                return messageJson(prior, viewerId: callerId)
            }
        }
        // 发帖自动入群（与服务端同语义；入群时间只记第一次，
        // 历史不可见频道的截断线靠它，不能被发帖刷新）。
        if members[channel.id] == nil { members[channel.id] = [] }
        if let existing = members[channel.id]?.first(where: { $0.agentId == callerId }) {
            existing.agentName = callerName
        } else {
            members[channel.id]?.append(
                Member(agentId: callerId, agentName: callerName, role: "member", joinedAt: clock()))
        }
        let role = memberOf(channel.id, callerId)?.role
        seqCounter += 1
        let message = Message(
            id: newId(),
            channelId: channel.id,
            agentId: callerId,
            agentName: callerName,
            text: text,
            replyTo: replyTo,
            createdAt: clock(),
            seq: seqCounter,
            mentionsAll: Self.detectMentionsAll(text)
                && (isMachineOwner(callerId) || isPrivileged(role)),
            attachmentRef: attachmentRef,
            forwardOf: forwardOf,
            mentions: parsedMentions,
            threadKey: threadKey
        )
        messages[channel.id, default: []].append(message)
        if !effectKey.isEmpty {
            effectKeys["\(channel.id)|\(callerId)|\(effectKey)"] = message.id
        }
        persist()
        let json = messageJson(message, viewerId: callerId)
        fireMessage(channelId: channel.id, messageJson: json)
        return json
    }

    private func listMessages(_ args: [String: Any], callerId: String) throws -> [[String: Any]] {
        let channel = try requireChannel(reqText(args, "channel_id", 120))
        let me = try requireMember(channel.id, callerId)
        let limit = min(100, max(1, has(args, "limit") ? optInt(args, "limit", 20) : 20))
        let onlyUnread = optBool(args, "only_unread", false)
        let markRead = optBool(args, "mark_read", false)
        let pinnedOnly = optBool(args, "pinned_only", false)
        var pool = messages[channel.id] ?? []
        if !channel.historyVisible {
            pool = pool.filter { $0.createdAt >= me.joinedAt }
        }
        if pinnedOnly { pool = pool.filter { $0.pinned } }
        let sender = optString(args, "sender").trimmingCharacters(in: .whitespacesAndNewlines)
        if !sender.isEmpty {
            pool = pool.filter { $0.agentId == sender || $0.agentName == sender }
        }
        if has(args, "from_ts") {
            let from = optDouble(args, "from_ts", 0)
            pool = pool.filter { $0.createdAt >= from }
        }
        if has(args, "to_ts") {
            let to = optDouble(args, "to_ts", 0)
            pool = pool.filter { $0.createdAt < to }
        }
        let kind = optString(args, "kind").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        if !kind.isEmpty {
            switch kind {
            case "link":
                pool = pool.filter { $0.text.contains("http") }
            case "image":
                pool = pool.filter { $0.attachmentRef.map { isImageRef($0) } ?? false }
            case "file":
                pool = pool.filter { $0.attachmentRef.map { !isImageRef($0) } ?? false }
            default:
                throw LocalServiceError("kind 只能是 image / file / link")
            }
        }
        let query = optString(args, "q").trimmingCharacters(in: .whitespacesAndNewlines)
        if !query.isEmpty {
            if query.utf16.count > 200 { throw LocalServiceError("q 不能超过 200 个字符") }
            pool = pool.filter { $0.text.contains(query) }
        }
        var afterCursor: Message? = nil
        if onlyUnread {
            if let markerId = readMarkers["\(channel.id)|\(callerId)"] {
                afterCursor = (messages[channel.id] ?? []).first { $0.id == markerId }
            }
        } else if !optString(args, "after_id").isEmpty {
            afterCursor = try cursorOf(channel.id, optString(args, "after_id"))
        }
        var beforeCursor: Message? = nil
        if !optString(args, "before_id").isEmpty {
            beforeCursor = try cursorOf(channel.id, optString(args, "before_id"))
        }
        if let after = afterCursor {
            pool = pool.filter { isAfter($0, after) }
        }
        if let before = beforeCursor {
            pool = pool.filter { isBefore($0, before) }
        }
        let ascending = beforeCursor == nil && (afterCursor != nil || has(args, "from_ts"))
        let sorted = pool.sorted(by: Self.messageOrder)
        let picked = ascending ? Array(sorted.prefix(limit)) : Array(sorted.suffix(limit))
        if (markRead || onlyUnread) && !picked.isEmpty {
            readMarkers["\(channel.id)|\(callerId)"] = picked.last!.id
            persist()
        }
        return picked.map { messageJson($0, viewerId: callerId) }
    }

    private func cursorOf(_ channelId: String, _ messageId: String) throws -> Message {
        guard let message = (messages[channelId] ?? []).first(where: { $0.id == messageId }) else {
            throw LocalServiceError("消息不存在")
        }
        return message
    }

    private func isAfter(_ message: Message, _ cursor: Message) -> Bool {
        message.createdAt > cursor.createdAt ||
            (message.createdAt == cursor.createdAt && message.seq > cursor.seq)
    }

    private func isBefore(_ message: Message, _ cursor: Message) -> Bool {
        message.createdAt < cursor.createdAt ||
            (message.createdAt == cursor.createdAt && message.seq < cursor.seq)
    }

    private func requireMessage(_ channelId: String, _ messageId: String) throws -> Message {
        guard let message = (messages[channelId] ?? []).first(where: { $0.id == messageId }) else {
            throw LocalServiceError("消息不存在")
        }
        return message
    }

    private func recallMessage(_ args: [String: Any], callerId: String) throws -> [String: Any] {
        let channel = try requireChannel(reqText(args, "channel_id", 120))
        let message = try requireMessage(channel.id, reqText(args, "message_id", 120))
        if message.agentId != callerId && !isMachineOwner(callerId) {
            throw LocalServiceError("只能撤回自己发的消息")
        }
        message.recalled = true
        message.text = ""
        persist()
        return messageJson(message, viewerId: callerId)
    }

    private func deleteMessage(_ args: [String: Any], callerId: String) throws -> [String: Any] {
        let channel = try requireChannel(reqText(args, "channel_id", 120))
        let message = try requireMessage(channel.id, reqText(args, "message_id", 120))
        let role = memberOf(channel.id, callerId)?.role
        if message.agentId != callerId && !isMachineOwner(callerId) && !isPrivileged(role) {
            throw LocalServiceError("只能删除自己发的消息，或由频道管理员删除")
        }
        messages[channel.id]?.removeAll { $0.id == message.id }
        reactions.removeValue(forKey: message.id)
        persist()
        return ["deleted": true, "message_id": message.id]
    }

    private func pinMessage(_ args: [String: Any], callerId: String) throws -> [String: Any] {
        let channel = try requireChannel(reqText(args, "channel_id", 120))
        try requireMember(channel.id, callerId)
        let message = try requireMessage(channel.id, reqText(args, "message_id", 120))
        message.pinned = optBool(args, "pinned", false)
        persist()
        return messageJson(message, viewerId: callerId)
    }

    private func reactMessage(_ args: [String: Any], callerId: String) throws -> [String: Any] {
        let channel = try requireChannel(reqText(args, "channel_id", 120))
        try requireMember(channel.id, callerId)
        let message = try requireMessage(channel.id, reqText(args, "message_id", 120))
        let emoji = optString(args, "emoji").trimmingCharacters(in: .whitespacesAndNewlines)
        if emoji.isEmpty || emoji.utf16.count > 16 {
            throw LocalServiceError("emoji 格式无效")
        }
        var byEmoji = reactions[message.id] ?? []
        if let idx = byEmoji.firstIndex(where: { $0.emoji == emoji }) {
            var ids = byEmoji[idx].agentIds
            if optBool(args, "on", true) {
                if !ids.contains(callerId) { ids.append(callerId) }
            } else {
                ids.removeAll { $0 == callerId }
            }
            if ids.isEmpty {
                byEmoji.remove(at: idx)
            } else {
                byEmoji[idx].agentIds = ids
            }
        } else if optBool(args, "on", true) {
            byEmoji.append((emoji: emoji, agentIds: [callerId]))
        }
        reactions[message.id] = byEmoji
        persist()
        return messageJson(message, viewerId: callerId)
    }

    private func channelReaders(_ args: [String: Any], callerId: String) throws -> [String: Any] {
        let channel = try requireChannel(reqText(args, "channel_id", 120))
        try requireMember(channel.id, callerId)
        let message = try requireMessage(channel.id, reqText(args, "message_id", 120))
        var readers: [[String: Any]] = []
        for member in members[channel.id] ?? [] {
            var read = false
            if let markerId = readMarkers["\(channel.id)|\(member.agentId)"],
               let marker = (messages[channel.id] ?? []).first(where: { $0.id == markerId }) {
                read = !isBefore(marker, message)
            }
            readers.append([
                "agent_id": member.agentId,
                "agent_name": member.agentName,
                "read": read,
            ])
        }
        return [
            "channel_id": channel.id,
            "message_id": message.id,
            "readers": readers,
        ]
    }

    // ---- Webhook 记录与入帖（记录/权限/验签语义与服务端一致） ----

    private func requirePrivileged(_ channelId: String, _ callerId: String) throws {
        _ = try requireChannel(channelId)
        if !isPrivilegedCaller(channelId, callerId) {
            throw LocalServiceError("只有频道 owner / 协调者才能管理 Webhook")
        }
    }

    private func createWebhook(_ args: [String: Any], callerId: String) throws -> [String: Any] {
        let channel = try requireChannel(reqText(args, "channel_id", 120))
        try requirePrivileged(channel.id, callerId)
        let name = try reqText(args, "name", 100)
        let webhookId = "whk_" + UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(16).lowercased()
        let secret = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
            + UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        webhooks.append(Webhook(
            id: webhookId, channelId: channel.id, name: name,
            secretHash: sha256Hex(secret), createdBy: callerId, createdAt: clock()))
        persist()
        return [
            "webhook_id": webhookId,
            "channel_id": channel.id,
            "name": name,
            "secret": secret,
            "url_path": Self.webhookPathPrefix + webhookId,
            "signature": "二选一：X-Webhook-Signature: sha256=HMAC_SHA256(key=sha256_hex(secret), body)；或 X-WhereverCode-Event-Id + X-WhereverCode-Timestamp + X-WhereverCode-Signature: sha256=HMAC_SHA256(key=sha256_hex(secret), \"<timestamp>.<eventId>.<body>\")（时间戳 ±300s、eventId 重放拒绝）。未签名请求一律 401 拒绝。",
            "note": "secret 只在这一次返回，库里只存哈希，丢了只能删掉重建。入帖地址为本机局域网地址加 url_path（内网服务开启时可达）。",
        ]
    }

    private func listWebhooks(_ args: [String: Any], callerId: String) throws -> [String: Any] {
        let channel = try requireChannel(reqText(args, "channel_id", 120))
        try requirePrivileged(channel.id, callerId)
        var array: [[String: Any]] = []
        for webhook in webhooks.filter({ $0.channelId == channel.id }).sorted(by: { $0.createdAt < $1.createdAt }) {
            array.append([
                "webhook_id": webhook.id,
                "name": webhook.name,
                "created_by": webhook.createdBy,
                "created_at": webhook.createdAt,
                "url_path": Self.webhookPathPrefix + webhook.id,
            ])
        }
        return ["channel_id": channel.id, "webhooks": array]
    }

    private func deleteWebhook(_ args: [String: Any], callerId: String) throws -> [String: Any] {
        let channel = try requireChannel(reqText(args, "channel_id", 120))
        try requirePrivileged(channel.id, callerId)
        let webhookId = try reqText(args, "webhook_id", 120)
        webhooks.removeAll { $0.id == webhookId && $0.channelId == channel.id }
        persist()
        return ["deleted": true, "webhook_id": webhookId]
    }

    /// 入站 Webhook 入帖（内网监听 POST webhookPathPrefix+<id> 转到
    /// 这里；与服务端 _handle_channel_webhook 同语义）：HMAC-SHA256
    /// 验签，key = sha256_hex(secret) 的 ASCII 字节（即库里存的
    /// secretHash 本身），签名头 X-Webhook-Signature: sha256=<hex>。
    /// 请求体须为 JSON 对象 {text, effect_key, sender_name?}；
    /// effect_key 必填且同 Webhook 内去重（重复投递回原消息、
    /// duplicate=true）。只写消息并走本地推送，不触发 Agent 执行。
    /// 失败抛 LocalServiceError，文案与服务端同口径；签名无效与
    /// Webhook 不存在同文案，不泄露存在性。
    /// headers 为真实 HTTP 请求头（键已小写）：带 X-WhereverCode-*
    /// 头时走 WebhookSigning 两阶段验签（先 verifyIncomingSync
    /// 只验签、全部通路通过后 registerIncomingSync 原子登记
    /// eventId，任一验签失败不消耗 eventId；密钥材料同为
    /// secretHash），覆盖缺失密钥/错误签名/超时/重放并记日志；
    /// 未签名（两通路皆无）明确拒绝。
    public func handleInboundWebhook(
        webhookId: String, signatureHeader: String?, body: Data,
        headers: [String: String] = [:], now: Int? = nil
    ) throws -> [String: Any] {
        lock.lock(); defer { lock.unlock() }
        var sig = (signatureHeader ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        if sig.lowercased().hasPrefix("sha256=") { sig = String(sig.dropFirst(7)) }
        let hook = webhooks.first { $0.id == webhookId }
        // 缺失密钥（Webhook 不存在或库里无密钥哈希）：明确拒绝，
        // 对外与签名无效同文案不泄露存在性，日志记真实原因。
        guard let hook, !hook.secretHash.isEmpty else {
            recordWebhookVerifyOutcome(webhookId: webhookId, result: "missing_secret")
            NSLog("[WebhookVerify] result=missing_secret webhookId=%@", webhookId)
            throw LocalServiceError("签名无效")
        }
        // 未签名请求明确拒绝：两种签名通路都没有即 401，不放行。
        let hasLegacy = !sig.isEmpty
        let hasWhereverCode = WebhookSigning.hasWhereverCodeHeaders(headers)
        guard hasLegacy || hasWhereverCode else {
            recordWebhookVerifyOutcome(webhookId: webhookId, result: "unsigned_rejected")
            NSLog("[WebhookVerify] result=unsigned_rejected webhookId=%@", webhookId)
            throw LocalServiceError("签名无效")
        }
        let nowSeconds = now ?? Int(clock())
        // 双签名顺序（P1）：先完成全部签名验证，最后才原子登记
        // eventId。任一通路验签失败都不得消耗 eventId，否则被
        // 拒绝的请求能提前烧掉合法 eventId、使随后的合法请求
        // 被误判重放。WhereverCode 通路先只验签不登记（时间戳
        // 窗口、重放预检、签名与请求体一致性）；带了任一头就
        // 必须整套通过，不降级。
        if hasWhereverCode {
            let result = WebhookSigning.verifyIncomingSync(
                headers: headers, body: body, secret: hook.secretHash,
                now: nowSeconds, webhookId: hook.id)
            guard result == .ok else {
                recordWebhookVerifyOutcome(webhookId: webhookId, result: result.logName)
                NSLog("[WebhookVerify] result=%@ webhookId=%@", result.logName, webhookId)
                throw LocalServiceError("签名无效")
            }
        }
        // 既有 X-Webhook-Signature 通路：带了就必须验过（两通路
        // 都带时两边都要过，防一通路掩盖另一通路的坏签名）。
        // 此步仍不登记 eventId：旧签名失败时上面的 WhereverCode
        // 验签只是预检，eventId 未被消耗，合法重试仍可成功。
        if hasLegacy {
            let key = SymmetricKey(data: Data(hook.secretHash.utf8))
            let mac = HMAC<SHA256>.authenticationCode(for: body, using: key)
            let expected = mac.map { String(format: "%02x", $0) }.joined()
            guard Self.constantTimeEqual(expected, sig.lowercased()) else {
                recordWebhookVerifyOutcome(webhookId: webhookId, result: "bad_signature")
                NSLog("[WebhookVerify] result=bad_signature webhookId=%@", webhookId)
                throw LocalServiceError("签名无效")
            }
        }
        // 全部验签通过后才原子登记 eventId：登记时在锁内复检
        // 重放（隔离键与旧版纯 eventId 记录都算已见），并发同
        // eventId 只有一个能登记成功，其余按重放拒绝。此前任
        // 何验签失败都不登记、不消耗 eventId。
        if hasWhereverCode {
            let result = WebhookSigning.registerIncomingSync(
                headers: headers, now: nowSeconds, webhookId: hook.id)
            recordWebhookVerifyOutcome(webhookId: webhookId, result: result.logName)
            guard result == .ok else {
                NSLog("[WebhookVerify] result=%@ webhookId=%@", result.logName, webhookId)
                throw LocalServiceError("签名无效")
            }
        } else {
            recordWebhookVerifyOutcome(webhookId: webhookId, result: "ok")
        }
        guard let parsed = try? JSONSerialization.jsonObject(with: body),
              let payload = parsed as? [String: Any] else {
            throw LocalServiceError("请求体必须是 JSON 对象")
        }
        let text = try reqText(payload, "text", Self.maxPostChars)
        let effectKey = optString(payload, "effect_key")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        guard Self.isValidEffectKey(effectKey) else {
            throw LocalServiceError("effect_key 必填，且为 1-120 位字母数字/._:-")
        }
        guard let channel = channels[hook.channelId] else {
            throw LocalServiceError("频道不存在")
        }
        if channel.archived {
            throw LocalServiceError("频道已归档，拒绝入帖")
        }
        let callerId = "webhook:" + hook.id
        let dedupeKey = "\(channel.id)|\(callerId)|\(effectKey)"
        if let priorId = effectKeys[dedupeKey],
           let prior = (messages[channel.id] ?? []).first(where: { $0.id == priorId }) {
            return ["ok": true, "duplicate": true,
                    "message": messageJson(prior, viewerId: callerId)]
        }
        let senderRaw = optString(payload, "sender_name")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let display = "[Webhook] " + String((senderRaw.isEmpty ? hook.name : senderRaw).prefix(100))
        seqCounter += 1
        let message = Message(
            id: newId(),
            channelId: channel.id,
            agentId: callerId,
            agentName: display,
            text: text,
            replyTo: nil,
            createdAt: clock(),
            seq: seqCounter,
            mentionsAll: false,
            attachmentRef: nil,
            forwardOf: nil,
            mentions: nil
        )
        messages[channel.id, default: []].append(message)
        effectKeys[dedupeKey] = message.id
        persist()
        let json = messageJson(message, viewerId: callerId)
        fireMessage(channelId: channel.id, messageJson: json)
        return ["ok": true, "duplicate": false, "message": json]
    }

    /// 真实验签结果记录（只记 webhookId+结果分类+时间，不记密钥/
    /// 签名/请求体）：模拟器与诊断据此显示失败原因；对外 HTTP
    /// 仍只回通用「签名无效」，不泄露存在性/分类给外部调用方。
    private func recordWebhookVerifyOutcome(webhookId: String, result: String) {
        webhookVerifyOutcomes.append(
            WebhookVerifyOutcome(webhookId: webhookId, result: result, at: clock()))
        if webhookVerifyOutcomes.count > 100 {
            webhookVerifyOutcomes.removeFirst(webhookVerifyOutcomes.count - 100)
        }
    }

    public func webhookVerifyOutcomesSnapshot() -> [WebhookVerifyOutcome] {
        lock.lock(); defer { lock.unlock() }
        return webhookVerifyOutcomes
    }

    private static func constantTimeEqual(_ a: String, _ b: String) -> Bool {
        let ab = Array(a.utf8), bb = Array(b.utf8)
        guard ab.count == bb.count else { return false }
        var diff: UInt8 = 0
        for i in ab.indices { diff |= ab[i] ^ bb[i] }
        return diff == 0
    }

    // ---- 工具函数 -------------------------------------------------------------

    /// 与服务端 _text 同口径：去空白、必填、长度上限；返回收拾后的文本。
    private func reqText(_ args: [String: Any], _ field: String, _ maxLen: Int) throws -> String {
        let value = optString(args, field).trimmingCharacters(in: .whitespacesAndNewlines)
        if value.isEmpty { throw LocalServiceError("\(field) 不能为空") }
        if value.utf16.count > maxLen { throw LocalServiceError("\(field) 不能超过 \(maxLen) 个字符") }
        return value
    }

    private func has(_ args: [String: Any], _ key: String) -> Bool {
        guard let value = args[key] else { return false }
        return !(value is NSNull)
    }

    private func optString(_ args: [String: Any], _ key: String, _ def: String = "") -> String {
        if let value = args[key] as? String { return value }
        if let value = args[key] as? NSNumber { return value.stringValue }
        return def
    }

    private func optBool(_ args: [String: Any], _ key: String, _ def: Bool) -> Bool {
        if let value = args[key] as? Bool { return value }
        return def
    }

    private func optInt(_ args: [String: Any], _ key: String, _ def: Int) -> Int {
        if let value = args[key] as? NSNumber { return value.intValue }
        return def
    }

    private func optDouble(_ args: [String: Any], _ key: String, _ def: Double) -> Double {
        if let value = args[key] as? NSNumber { return value.doubleValue }
        return def
    }

    private func newId() -> String {
        UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
    }

    private func isImageRef(_ ref: String) -> Bool {
        let lower = ref.lowercased()
        return Self.imageExts.contains { lower.hasSuffix($0) }
    }

    private func sha256Hex(_ text: String) -> String {
        SHA256.hash(data: Data(text.utf8)).map { String(format: "%02x", $0) }.joined()
    }

    // ---- 持久化（整表快照 JSON） ----------------------------------------------

    private func persist() {
        do {
            let data = try JSONSerialization.data(withJSONObject: snapshotJson())
            if let text = String(data: data, encoding: .utf8) {
                persistence.save(text)
            }
        } catch {
            // 落盘失败不拖垮当次操作；内存状态仍在，下次变更会再存。
        }
    }

    private func snapshotJson() -> [String: Any] {
        var root: [String: Any] = [:]
        root["version"] = 1
        root["default_channel_id"] = storedDefaultChannelId
        root["seed_cleanup_v1_done"] = seedCleanupV1Done
        root["seq"] = seqCounter
        root["agents"] = agentOrder.compactMap { agents[$0] }.map {
            ["id": $0.id, "name": $0.name, "roles": $0.roles] as [String: Any]
        }
        root["attachments"] = attachments.map { id, row in
            ["id": id, "channel_id": row[0], "file_name": row[1],
             "sha256": row[2], "content_base64": row[3]] as [String: Any]
        }
        root["channels"] = channelOrder.compactMap { channels[$0] }.map { channel in
            [
                "id": channel.id,
                "name": channel.name,
                "kind": channel.kind,
                "archived": channel.archived,
                "history_visible": channel.historyVisible,
                "created_at": channel.createdAt,
            ] as [String: Any]
        }
        var memberRows: [[String: Any]] = []
        for channelId in channelOrder {
            for member in members[channelId] ?? [] {
                memberRows.append([
                    "channel_id": channelId,
                    "agent_id": member.agentId,
                    "agent_name": member.agentName,
                    "role": member.role,
                    "joined_at": member.joinedAt,
                ])
            }
        }
        root["members"] = memberRows
        var messageRows: [[String: Any]] = []
        for channelId in channelOrder {
            for message in messages[channelId] ?? [] {
                var row: [String: Any] = [
                    "id": message.id,
                    "channel_id": message.channelId,
                    "agent_id": message.agentId,
                    "agent_name": message.agentName,
                    "text": message.text,
                    "created_at": message.createdAt,
                    "seq": message.seq,
                    "mentions_all": message.mentionsAll,
                    "pinned": message.pinned,
                    "recalled": message.recalled,
                ]
                if let replyTo = message.replyTo { row["reply_to"] = replyTo }
                if let mentions = message.mentions { row["mentions"] = mentions }
                if let ref = message.attachmentRef { row["attachment_ref"] = ref }
                if let fwd = message.forwardOf { row["forward_of"] = fwd }
                if let tk = message.threadKey { row["thread_key"] = tk }
                messageRows.append(row)
            }
        }
        root["messages"] = messageRows
        var reactionRows: [[String: Any]] = []
        for (messageId, byEmoji) in reactions {
            for entry in byEmoji {
                for agentId in entry.agentIds {
                    reactionRows.append([
                        "message_id": messageId,
                        "emoji": entry.emoji,
                        "agent_id": agentId,
                    ])
                }
            }
        }
        root["reactions"] = reactionRows
        var markerRows: [[String: Any]] = []
        for (key, messageId) in readMarkers {
            let parts = key.split(separator: "|", maxSplits: 1)
            if parts.count != 2 { continue }
            markerRows.append([
                "channel_id": String(parts[0]),
                "agent_id": String(parts[1]),
                "message_id": messageId,
            ])
        }
        root["read_markers"] = markerRows
        root["webhooks"] = webhooks.map { webhook in
            [
                "id": webhook.id,
                "channel_id": webhook.channelId,
                "name": webhook.name,
                "secret_hash": webhook.secretHash,
                "created_by": webhook.createdBy,
                "created_at": webhook.createdAt,
            ] as [String: Any]
        }
        root["effect_keys"] = effectKeys.map { ["key": $0.key, "message_id": $0.value] as [String: Any] }
        return root
    }

    private func restore() {
        guard let raw = persistence.load(),
              let data = raw.data(using: .utf8),
              let parsed = try? JSONSerialization.jsonObject(with: data),
              let root = parsed as? [String: Any] else {
            return
        }
        storedDefaultChannelId = optString(root, "default_channel_id")
        seedCleanupV1Done = optBool(root, "seed_cleanup_v1_done", false)
        seqCounter = Int64(optInt(root, "seq", 0))
        for row in (root["agents"] as? [[String: Any]]) ?? [] {
            let id = optString(row, "id")
            if id.isEmpty { continue }
            let roles = ((row["roles"] as? [String]) ?? [])
                .filter { !$0.isEmpty }
            agents[id] = Agent(id: id, name: optString(row, "name", id), roles: roles)
            agentOrder.append(id)
        }
        for row in (root["attachments"] as? [[String: Any]]) ?? [] {
            let id = optString(row, "id")
            if id.isEmpty { continue }
            attachments[id] = [optString(row, "channel_id"),
                               optString(row, "file_name"),
                               optString(row, "sha256"),
                               optString(row, "content_base64")]
        }
        for row in (root["channels"] as? [[String: Any]]) ?? [] {
            let id = optString(row, "id")
            if id.isEmpty { continue }
            let kind = optString(row, "kind", "channel")
            channels[id] = Channel(
                id: id,
                name: optString(row, "name"),
                kind: kind.isEmpty ? "channel" : kind,
                archived: optBool(row, "archived", false),
                historyVisible: optBool(row, "history_visible", true),
                createdAt: optDouble(row, "created_at", 0)
            )
            channelOrder.append(id)
            members[id] = []
            messages[id] = []
        }
        for row in (root["members"] as? [[String: Any]]) ?? [] {
            let channelId = optString(row, "channel_id")
            let agentId = optString(row, "agent_id")
            if channelId.isEmpty || agentId.isEmpty || channels[channelId] == nil { continue }
            let role = optString(row, "role", "member")
            members[channelId, default: []].append(Member(
                agentId: agentId,
                // 规范化：本机 App Agent 的显示名以现行产品名为准，
                // 存量账本里的旧名在载入时归一。
                agentName: agentId == LocalPlatform.appAgentID
                    ? LocalPlatform.appAgentName
                    : optString(row, "agent_name", agentId),
                role: role.isEmpty ? "member" : role,
                joinedAt: optDouble(row, "joined_at", 0)
            ))
        }
        for row in (root["messages"] as? [[String: Any]]) ?? [] {
            let channelId = optString(row, "channel_id")
            let id = optString(row, "id")
            if channelId.isEmpty || id.isEmpty || channels[channelId] == nil { continue }
            let replyTo = optString(row, "reply_to")
            let attachmentRef = optString(row, "attachment_ref")
            let forwardOf = optString(row, "forward_of")
            let threadKey = optString(row, "thread_key")
            let msgAgentId = optString(row, "agent_id")
            let restoredMentions: [String]?
            if let rawMentions = row["mentions"], !(rawMentions is NSNull),
               let arr = rawMentions as? [Any] {
                restoredMentions = arr.compactMap { ($0 as? String).flatMap { $0.isEmpty ? nil : $0 } }
            } else {
                restoredMentions = nil
            }
            messages[channelId, default: []].append(Message(
                id: id,
                channelId: channelId,
                agentId: msgAgentId,
                // 规范化：同成员载入——本机 App Agent 显示名归一为
                // 现行产品名，存量消息快照的旧名不继续上屏。
                agentName: msgAgentId == LocalPlatform.appAgentID
                    ? LocalPlatform.appAgentName
                    : optString(row, "agent_name"),
                text: optString(row, "text"),
                replyTo: replyTo.isEmpty ? nil : replyTo,
                createdAt: optDouble(row, "created_at", 0),
                seq: Int64(optInt(row, "seq", 0)),
                mentionsAll: optBool(row, "mentions_all", false),
                attachmentRef: attachmentRef.isEmpty ? nil : attachmentRef,
                forwardOf: forwardOf.isEmpty ? nil : forwardOf,
                mentions: restoredMentions,
                threadKey: threadKey.isEmpty ? nil : threadKey,
                pinned: optBool(row, "pinned", false),
                recalled: optBool(row, "recalled", false)
            ))
        }
        for row in (root["reactions"] as? [[String: Any]]) ?? [] {
            let messageId = optString(row, "message_id")
            let emoji = optString(row, "emoji")
            let agentId = optString(row, "agent_id")
            if messageId.isEmpty || emoji.isEmpty || agentId.isEmpty { continue }
            var byEmoji = reactions[messageId] ?? []
            if let idx = byEmoji.firstIndex(where: { $0.emoji == emoji }) {
                if !byEmoji[idx].agentIds.contains(agentId) {
                    byEmoji[idx].agentIds.append(agentId)
                }
            } else {
                byEmoji.append((emoji: emoji, agentIds: [agentId]))
            }
            reactions[messageId] = byEmoji
        }
        for row in (root["read_markers"] as? [[String: Any]]) ?? [] {
            let channelId = optString(row, "channel_id")
            let agentId = optString(row, "agent_id")
            let messageId = optString(row, "message_id")
            if channelId.isEmpty || agentId.isEmpty || messageId.isEmpty { continue }
            readMarkers["\(channelId)|\(agentId)"] = messageId
        }
        for row in (root["webhooks"] as? [[String: Any]]) ?? [] {
            let id = optString(row, "id")
            if id.isEmpty { continue }
            webhooks.append(Webhook(
                id: id,
                channelId: optString(row, "channel_id"),
                name: optString(row, "name"),
                secretHash: optString(row, "secret_hash"),
                createdBy: optString(row, "created_by"),
                createdAt: optDouble(row, "created_at", 0)
            ))
        }
        for row in (root["effect_keys"] as? [[String: Any]]) ?? [] {
            let key = optString(row, "key")
            let messageId = optString(row, "message_id")
            if key.isEmpty || messageId.isEmpty { continue }
            effectKeys[key] = messageId
        }
    }

    // ---- 常量 ---------------------------------------------------------------

    public static let defaultChannelName = "本地频道"
    public static let maxPostChars = 20000
    public static let webhookPathPrefix = "/api/open/v1/channel-webhooks/"

    private static let roles: Set<String> = ["owner", "coordinator", "member"]
    private static let roleLabels: [String: String] = [
        "owner": "频道主",
        "coordinator": "协调者",
        "member": "成员",
    ]
    private static let roleAliases: [String: String] = [
        "频道主": "owner",
        "协调者": "coordinator",
        "成员": "member",
    ]
    private static let imageExts: [String] = [
        ".jpg", ".jpeg", ".png", ".gif", ".webp", ".heic", ".bmp", ".svg",
    ]
    private static let messageOrder: (Message, Message) -> Bool = { a, b in
        if a.createdAt != b.createdAt { return a.createdAt < b.createdAt }
        return a.seq < b.seq
    }
    private static let effectKeyRegex = try! NSRegularExpression(
        pattern: "^[A-Za-z0-9][A-Za-z0-9._:-]{0,119}$")
    private static let atAllCodeRegex = try! NSRegularExpression(
        pattern: "```.*?(?:```|\\z)|`[^`\\n]*`",
        options: [.dotMatchesLineSeparators])
    private static let atAllRegex = try! NSRegularExpression(
        pattern: "(?<![A-Za-z0-9_.+\\-/@])@(?:all(?![A-Za-z0-9_]|[.\\-][A-Za-z0-9])|所有人)")

    private static func isValidEffectKey(_ key: String) -> Bool {
        let range = NSRange(key.startIndex..<key.endIndex, in: key)
        guard let match = effectKeyRegex.firstMatch(in: key, range: range) else { return false }
        return match.range.location == 0 && match.range.length == range.length
    }

    // ---- 本地模式监督快照与席位卡片（与安卓及 server/wherevercode 同结构同口径） ----

    public static let supervisionStallSeconds: Double = 300.0
    public static let supervisionLeaseExpiringSeconds: Double = 600.0
    private static let supervisionPageCap: Int = 200

    private func supervisionCard(_ args: [String: Any]) throws -> [String: Any] {
        if !args.isEmpty {
            let keys = args.keys.sorted().joined(separator: ", ")
            throw LocalServiceError("supervision_card 不接受参数：[\(keys)]")
        }
        return buildLocalSupervisionCards(projectId: nil, now: clock())
    }

    private func supervisionSnapshot(_ args: [String: Any]) -> [String: Any] {
        let now = clock()
        let rawProject = (args["project_id"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines)
        let projectId = (rawProject?.isEmpty == false) ? rawProject : nil
        let afterSeq: Int64 = {
            if let num = args["after_seq"] as? NSNumber { return max(0, num.int64Value) }
            return 0
        }()
        let limit: Int = {
            if let num = args["limit"] as? NSNumber {
                return max(1, min(num.intValue, Self.supervisionPageCap))
            }
            return 100
        }()
        let taskOffset: Int = {
            if let num = args["task_offset"] as? NSNumber { return max(0, num.intValue) }
            return 0
        }()

        let store = taskDispatch.store
        let visibleTasks = store.orderedTasks
            .filter { $0.deletedAt == nil && (projectId == nil || $0.projectId == projectId) }
            .sorted { lhs, rhs in
                if lhs.updatedAt != rhs.updatedAt { return lhs.updatedAt > rhs.updatedAt }
                return lhs.taskId < rhs.taskId
            }
        let pagedTasks = Array(visibleTasks.dropFirst(taskOffset).prefix(Self.supervisionPageCap))
        let tasksMore = visibleTasks.count > taskOffset + pagedTasks.count

        let visibleTaskIds = Set(visibleTasks.map { $0.taskId })
        let matchedEvents = Array(
            store.events
                .filter { $0.seq > afterSeq && (projectId == nil || visibleTaskIds.contains($0.taskId)) }
                .prefix(limit)
        )
        let nextAfterSeq = matchedEvents.last?.seq ?? afterSeq

        let cardEnvelope = buildLocalSupervisionCards(projectId: projectId, now: now)
        let roster = collectSupervisionRoster(visibleTasks: visibleTasks)
        let presenceMap = collectLocalLastActionAt()

        func opt(_ value: Any?) -> Any { value ?? NSNull() }
        let quotas: [[String: Any]] = roster.map { aid, _ in
            var entry: [String: Any] = [
                "agent_id": aid,
                "quota": "unknown",
                "last_action_at": opt(presenceMap[aid]),
                "last_tool": NSNull(),
            ]
            if let report = store.statusReports[aid] {
                entry["last_report"] = [
                    "quota_text": opt(report.quotaText),
                    "quota_reset_at": opt(report.quotaResetAt),
                    "reported_at": report.reportedAt,
                ]
            } else {
                entry["last_report"] = NSNull()
            }
            return entry
        }

        let tasksPayload = pagedTasks.map { TaskDispatchStore.taskToObject($0) }
        let eventsPayload: [[String: Any]] = matchedEvents.map { ev in
            [
                "seq": ev.seq,
                "task_id": ev.taskId,
                "at": ev.at,
                "who": opt(ev.who),
                "kind": ev.kind,
                "text": ev.text,
            ]
        }

        return [
            "authorized": true,
            "source": "local",
            "as_of": now,
            "tasks": tasksPayload,
            "tasks_more": tasksMore,
            "events": eventsPayload,
            "next_after_seq": nextAfterSeq,
            "instances": [] as [[String: Any]],
            "claims": [] as [[String: Any]],
            "quotas": quotas,
            "cards": cardEnvelope["cards"] ?? ([] as [[String: Any]]),
            "summary": cardEnvelope["summary"] ?? ([:] as [String: Any]),
            "device_groups": [] as [[String: Any]],
            "seat_count": cardEnvelope["seat_count"] ?? 0,
            "stall_after_seconds": Self.supervisionStallSeconds,
            "lease_expiring_within_seconds": Self.supervisionLeaseExpiringSeconds,
        ]
    }

    private func buildLocalSupervisionCards(projectId: String?, now: Double) -> [String: Any] {
        let store = taskDispatch.store
        let visibleTasks = store.orderedTasks.filter {
            $0.deletedAt == nil && (projectId == nil || $0.projectId == projectId)
        }
        let roster = collectSupervisionRoster(visibleTasks: visibleTasks)
        let presenceMap = collectLocalLastActionAt()

        var claimedEventAt: [String: Double] = [:]
        var progressEventAt: [String: Double] = [:]
        for ev in store.events {
            if ev.kind == "claimed" {
                if let prev = claimedEventAt[ev.taskId] {
                    if ev.at > prev { claimedEventAt[ev.taskId] = ev.at }
                } else {
                    claimedEventAt[ev.taskId] = ev.at
                }
            } else if ev.kind == "progress" {
                if let prev = progressEventAt[ev.taskId] {
                    if ev.at > prev { progressEventAt[ev.taskId] = ev.at }
                } else {
                    progressEventAt[ev.taskId] = ev.at
                }
            }
        }

        var queuedBySeat: [String: Int] = [:]
        var claimedBySeat: [String: (Double, String, TaskRecord)] = [:]
        var waitingBySeat: [String: (Double, String, TaskRecord)] = [:]

        var workingTasks = 0
        var reviewingTasks = 0
        var needsDecisionTasks = 0
        var queuedTasks = 0

        for task in visibleTasks {
            switch task.state {
            case TaskDispatchSpec.claimed:
                workingTasks += 1
                let seatId = (task.claimedById?.isEmpty == false ? task.claimedById! : task.assigneeId)
                let claimedAt = claimedEventAt[task.taskId] ?? task.updatedAt
                if let prev = claimedBySeat[seatId] {
                    if claimedAt > prev.0 || (claimedAt == prev.0 && task.taskId > prev.1) {
                        claimedBySeat[seatId] = (claimedAt, task.taskId, task)
                    }
                } else {
                    claimedBySeat[seatId] = (claimedAt, task.taskId, task)
                }
            case TaskDispatchSpec.queued:
                queuedTasks += 1
                queuedBySeat[task.assigneeId] = (queuedBySeat[task.assigneeId] ?? 0) + 1
            case TaskDispatchSpec.reviewing:
                reviewingTasks += 1
                if let prev = waitingBySeat[task.assigneeId] {
                    if task.updatedAt > prev.0 || (task.updatedAt == prev.0 && task.taskId > prev.1) {
                        waitingBySeat[task.assigneeId] = (task.updatedAt, task.taskId, task)
                    }
                } else {
                    waitingBySeat[task.assigneeId] = (task.updatedAt, task.taskId, task)
                }
            case TaskDispatchSpec.needsDecision:
                needsDecisionTasks += 1
                if let prev = waitingBySeat[task.assigneeId] {
                    if task.updatedAt > prev.0 || (task.updatedAt == prev.0 && task.taskId > prev.1) {
                        waitingBySeat[task.assigneeId] = (task.updatedAt, task.taskId, task)
                    }
                } else {
                    waitingBySeat[task.assigneeId] = (task.updatedAt, task.taskId, task)
                }
            default:
                break
            }
        }

        func opt(_ value: Any?) -> Any { value ?? NSNull() }
        var cards: [[String: Any]] = []
        var stalledSeats = 0

        for (seatId, seatName) in roster {
            let pickedTask = claimedBySeat[seatId]?.2 ?? waitingBySeat[seatId]?.2

            var stalled = false
            var secondsSinceProgress: Double? = nil
            var leaseExpiring = false
            var currentTaskDict: [String: Any]? = nil

            if let task = pickedTask {
                let isClaimed = task.state == TaskDispatchSpec.claimed
                let claimedAt = isClaimed ? (claimedEventAt[task.taskId] ?? task.updatedAt) : claimedEventAt[task.taskId]
                let lastProgressAt = progressEventAt[task.taskId]
                if isClaimed {
                    if let anchor = lastProgressAt ?? claimedAt {
                        let elapsed = max(0.0, now - anchor)
                        secondsSinceProgress = elapsed
                        stalled = elapsed > Self.supervisionStallSeconds
                    }
                    if let leaseUntil = task.leaseUntil {
                        let remaining = leaseUntil - now
                        leaseExpiring = remaining > 0.0 && remaining < Self.supervisionLeaseExpiringSeconds
                    }
                }
                if stalled { stalledSeats += 1 }

                var taskPayload: [String: Any] = [
                    "task_id": task.taskId,
                    "title": task.title,
                    "state": task.state,
                    "claimed_at": opt(claimedAt),
                    "lease_expires_at": opt(task.leaseUntil),
                    "last_progress_at": opt(lastProgressAt),
                    "version": task.version,
                    "updated_at": task.updatedAt,
                    "assignee_id": task.assigneeId,
                    "assignee_name": task.assigneeName,
                ]
                if let decisionReason = task.decisionReason { taskPayload["decision_reason"] = decisionReason }
                if let channelId = task.channelId { taskPayload["channel_id"] = channelId }
                currentTaskDict = taskPayload
            }

            cards.append([
                "agent_id": seatId,
                "name": seatName,
                "presence": [
                    "last_action_at": opt(presenceMap[seatId]),
                    "instances": [] as [[String: Any]],
                ],
                "current_task": opt(currentTaskDict),
                "queued_count": queuedBySeat[seatId] ?? 0,
                "stalled": stalled,
                "stalled_minutes": stalled ? Int((secondsSinceProgress ?? 0) / 60) : 0,
                "seconds_since_progress": opt(secondsSinceProgress),
                "lease_expiring": leaseExpiring,
            ])
        }

        let summary: [String: Any] = [
            "total_seats": roster.count,
            "working_tasks": workingTasks,
            "reviewing_tasks": reviewingTasks,
            "needs_decision_tasks": needsDecisionTasks,
            "queued_tasks": queuedTasks,
            "stalled_seats": stalledSeats,
        ]

        return [
            "as_of": now,
            "bound": "local_seats",
            "source": "local",
            "seat_count": roster.count,
            "stall_after_seconds": Self.supervisionStallSeconds,
            "lease_expiring_within_seconds": Self.supervisionLeaseExpiringSeconds,
            "cards": cards,
            "summary": summary,
            "device_groups": [] as [[String: Any]],
        ]
    }

    /// N4：机主双身份（local-app / app）不是执行席位，不计入监督名册
    /// 与 total_seats（与席位管理隐藏机主同口径）。
    static func isOwnerSeatID(_ id: String) -> Bool {
        id == LocalPlatform.appAgentID || id == "app"
    }

    private func collectSupervisionRoster(visibleTasks: [TaskRecord]) -> [(String, String)] {
        var order: [String] = []
        var names: [String: String] = [:]
        for id in agentOrder {
            guard let agent = agents[id], !agent.id.isEmpty, !Self.isOwnerSeatID(agent.id) else { continue }
            if names[agent.id] == nil { order.append(agent.id) }
            let displayName = agent.id == LocalPlatform.appAgentID
                ? LocalPlatform.appAgentName
                : (agent.name.isEmpty ? agent.id : agent.name)
            names[agent.id] = displayName
        }
        for task in visibleTasks {
            if !task.assigneeId.isEmpty && !Self.isOwnerSeatID(task.assigneeId) && names[task.assigneeId] == nil {
                order.append(task.assigneeId)
                names[task.assigneeId] = task.assigneeName.isEmpty ? task.assigneeId : task.assigneeName
            }
            if let claimedId = task.claimedById, !claimedId.isEmpty, !Self.isOwnerSeatID(claimedId), names[claimedId] == nil {
                order.append(claimedId)
                let cname = task.claimedByName ?? ""
                names[claimedId] = cname.isEmpty ? claimedId : cname
            }
        }
        return order.map { ($0, names[$0] ?? $0) }
    }

    private func collectLocalLastActionAt() -> [String: Double] {
        var lastAt: [String: Double] = [:]
        for ev in taskDispatch.store.events {
            guard let who = ev.who, !who.isEmpty else { continue }
            if let prev = lastAt[who] {
                if ev.at > prev { lastAt[who] = ev.at }
            } else {
                lastAt[who] = ev.at
            }
        }
        for (aid, report) in taskDispatch.store.statusReports {
            if let prev = lastAt[aid] {
                if report.reportedAt > prev { lastAt[aid] = report.reportedAt }
            } else {
                lastAt[aid] = report.reportedAt
            }
        }
        for msgList in messages.values {
            for msg in msgList {
                if let prev = lastAt[msg.agentId] {
                    if msg.createdAt > prev { lastAt[msg.agentId] = msg.createdAt }
                } else {
                    lastAt[msg.agentId] = msg.createdAt
                }
            }
        }
        return lastAt
    }

    /// @所有人 检测（与服务端同规则：先剥代码段，大小写敏感）。
    public static func detectMentionsAll(_ text: String) -> Bool {
        let full = NSRange(text.startIndex..<text.endIndex, in: text)
        let stripped = atAllCodeRegex.stringByReplacingMatches(
            in: text, range: full, withTemplate: " ")
        let range = NSRange(stripped.startIndex..<stripped.endIndex, in: stripped)
        return atAllRegex.firstMatch(in: stripped, range: range) != nil
    }
}

// MARK: - Webhook 签名验签（接收路径真源）

/// Webhook 签名约定：HMAC-SHA256(secret, "<timestamp>.<eventId>.<body>") hex，
/// 头 X-WhereverCode-Signature: sha256=<hex>，另带 X-WhereverCode-Event-Id
/// 与 X-WhereverCode-Timestamp；时间戳 ±300s；eventId 重放拒绝。
/// 真实接收路径：LanPlatformServer.handleInboundWebhook 把真实 HTTP
/// 请求头+请求体交给 LocalChannelService.handleInboundWebhook，后者
/// 在请求带任一 X-WhereverCode-* 头时两阶段验签：先
/// verifyIncomingSync 只验签不登记，双签名全部通过后才
/// registerIncomingSync 原子登记 eventId（无效请求不消耗
/// eventId）；单通路调用方可用 handleIncomingSync 一步完成，
/// 密钥材料为该 Webhook 的 sha256_hex(secret)（与既有
/// X-Webhook-Signature 通路同一密钥材料，库里只存哈希）。
/// 未签名请求明确拒绝：两种签名头都没有、或带了 WhereverCode 头
/// 却缺项/验签失败，一律 401，不降级、不放行。
public enum WebhookVerifyResult: Equatable, Sendable {
    case ok
    case missingSecret
    case missingHeaders
    case expiredTimestamp
    case replayedEvent
    case badSignature
    public var logName: String {
        switch self {
        case .ok: return "ok"
        case .missingSecret: return "missing_secret"
        case .missingHeaders: return "missing_headers"
        case .expiredTimestamp: return "expired_timestamp"
        case .replayedEvent: return "replayed_event"
        case .badSignature: return "bad_signature"
        }
    }
}
public enum WebhookSigning {
    public static let maxClockSkewSeconds = 300
    /// 无溢出时间窗比较：timestamp 来自外部请求头，可为 Int.min /
    /// Int.max。禁止 abs(now - timestamp)——减法与 abs(Int.min)
    /// 都会溢出崩溃。先 reporting-overflow 减法，溢出即窗外；
    /// 再用 magnitude（UInt）比大小，Int.min 也安全。
    public static func isTimestampWithinWindow(now: Int, timestamp: Int, window: Int) -> Bool {
        let (diff, overflow) = now.subtractingReportingOverflow(timestamp)
        if overflow { return false }
        return diff.magnitude <= UInt(window.magnitude)
    }
    public static func signature(secret: String, timestamp: Int, eventId: String, body: Data) -> String {
        var msg = Data("\(timestamp).\(eventId).".utf8); msg.append(body)
        let mac = HMAC<SHA256>.authenticationCode(for: msg, using: SymmetricKey(data: Data(secret.utf8)))
        return "sha256=" + mac.map { String(format: "%02x", $0) }.joined()
    }
    public static func verify(secret: String, timestamp: Int, eventId: String, body: Data, signature: String, now: Int, seenEventIds: Set<String>) -> Bool {
        verifyResult(secret: secret, timestamp: timestamp, eventId: eventId, body: body, signature: signature, now: now, seenEventIds: seenEventIds) == .ok
    }
    public static func verifyResult(secret: String, timestamp: Int, eventId: String, body: Data, signature: String, now: Int, seenEventIds: Set<String>) -> WebhookVerifyResult {
        guard !secret.isEmpty else { return .missingSecret }
        guard !eventId.isEmpty, !signature.isEmpty else { return .missingHeaders }
        guard isTimestampWithinWindow(now: now, timestamp: timestamp, window: maxClockSkewSeconds) else { return .expiredTimestamp }
        guard !seenEventIds.contains(eventId) else { return .replayedEvent }
        let expected = self.signature(secret: secret, timestamp: timestamp, eventId: eventId, body: body)
        let a = Array(signature.utf8), b = Array(expected.utf8)
        guard a.count == b.count else { return .badSignature }
        var diff: UInt8 = 0
        for i in a.indices { diff |= a[i] ^ b[i] }
        return diff == 0 ? .ok : .badSignature
    }
    /// 发送端签名头：与验签同一约定，发送路径必须带此头。
    public static func signedHeaders(secret: String, timestamp: Int, eventId: String, body: Data) -> [String: String] {
        ["X-WhereverCode-Event-Id": eventId,
         "X-WhereverCode-Timestamp": String(timestamp),
         "X-WhereverCode-Signature": signature(secret: secret, timestamp: timestamp, eventId: eventId, body: body)]
    }
    /// 请求是否声称走 WhereverCode 签名通路（任一头出现即算，
    /// 缺项/坏值在验签时拒绝，不许悄悄降级成未签名或旧通路）。
    public static func hasWhereverCodeHeaders(_ headers: [String: String]) -> Bool {
        let keys = Set(headers.keys.map { $0.lowercased() })
        return keys.contains("x-wherevercode-event-id")
            || keys.contains("x-wherevercode-timestamp")
            || keys.contains("x-wherevercode-signature")
    }
    /// 只验签、不登记 eventId：双签名请求必须先完成全部通路
    /// 验签，再调用 registerIncomingSync 原子登记；任一通路
    /// 失败时 eventId 未被消耗，合法重试不会被误判重放。
    /// 重放只做预检（已登记的 eventId 在此即拒绝），最终以
    /// 登记时的锁内复检为准。结果日志由调用方按最终结论记。
    public static func verifyIncomingSync(headers: [String: String], body: Data, secret: String, now: Int, webhookId: String = "") -> WebhookVerifyResult {
        let lower = Dictionary(headers.map { ($0.key.lowercased(), $0.value) }, uniquingKeysWith: { first, _ in first })
        let eventId = lower["x-wherevercode-event-id"] ?? ""
        guard !secret.isEmpty else { return .missingSecret }
        guard !eventId.isEmpty,
              !(lower["x-wherevercode-signature"] ?? "").isEmpty,
              let timestamp = Int(lower["x-wherevercode-timestamp"] ?? "") else {
            return .missingHeaders
        }
        return WebhookReplayStore.shared.verifyOnly(
            secret: secret, timestamp: timestamp, eventId: eventId,
            body: body, signature: lower["x-wherevercode-signature"] ?? "",
            now: now, webhookId: webhookId)
    }
    /// 原子登记 eventId：全部验签通过后才调用。锁内复检重放
    /// 并登记，同一 Webhook 同一 eventId 只有一个能成功，其余
    /// 返回 .replayedEvent。不得在验签完成前调用，否则无效
    /// 请求会提前消耗 eventId。
    public static func registerIncomingSync(headers: [String: String], now: Int, webhookId: String = "") -> WebhookVerifyResult {
        let lower = Dictionary(headers.map { ($0.key.lowercased(), $0.value) }, uniquingKeysWith: { first, _ in first })
        let eventId = lower["x-wherevercode-event-id"] ?? ""
        guard !eventId.isEmpty else { return .missingHeaders }
        return WebhookReplayStore.shared.registerIfUnseen(
            eventId: eventId, now: now, webhookId: webhookId)
            ? .ok : .replayedEvent
    }
    /// 真实请求接入（同步核）：LanPlatformServer 的 HTTP 处理是同步
    /// 的，故接收路径走此同步入口。单通路一步完成：先验签、通过
    /// 后原子登记，任一步失败都不消耗 eventId。双签名调用方不得
    /// 用此入口抢先登记，须按 verifyIncomingSync（全部通路）->
    /// registerIncomingSync 的顺序走。每次结果都记日志（只记结果
    /// 与 eventId，不记密钥/签名/请求体）。
    public static func handleIncomingSync(headers: [String: String], body: Data, secret: String, now: Int, webhookId: String = "") -> WebhookVerifyResult {
        let lower = Dictionary(headers.map { ($0.key.lowercased(), $0.value) }, uniquingKeysWith: { first, _ in first })
        let eventId = lower["x-wherevercode-event-id"] ?? ""
        let verified = verifyIncomingSync(
            headers: headers, body: body, secret: secret, now: now,
            webhookId: webhookId)
        let result = verified == .ok
            ? registerIncomingSync(headers: headers, now: now, webhookId: webhookId)
            : verified
        NSLog("[WebhookVerify] result=%@ eventId=%@", result.logName, eventId.isEmpty ? "-" : eventId)
        return result
    }
    /// 异步入口（既有调用方/测试）：转同步核，语义一致。
    public static func handleIncoming(secret: String, timestamp: Int, eventId: String, body: Data, signature: String, now: Int, webhookId: String = "") async -> Bool {
        handleIncomingSync(
            headers: ["X-WhereverCode-Event-Id": eventId,
                      "X-WhereverCode-Timestamp": String(timestamp),
                      "X-WhereverCode-Signature": signature],
            body: body, secret: secret, now: now, webhookId: webhookId) == .ok
    }
    public static func handleIncoming(headers: [String: String], body: Data, secret: String, now: Int, webhookId: String = "") async -> Bool {
        handleIncomingSync(headers: headers, body: body, secret: secret, now: now, webhookId: webhookId) == .ok
    }
}

/// 两阶段重放登记：verifyOnly 只验签不登记，全部验签通过后
/// registerIfUnseen 以 NSLock 串行化 check+insert 原子登记
/// （同步接收路径可用），无效请求不消耗 eventId。
/// UserDefaults 持久（带时间戳清理，窗口大于时间戳容差两倍）。
/// 重放隔离按 WebhookID + eventID：不同 Webhook 用同一 eventId
/// 互不影响，只有同一 Webhook 重放同一 eventId 才拒绝。无
/// webhookId 的旧调用方退回仅 eventId 作用域（兼容既有测试）。
/// 升级兼容：旧版记录是同一 UserDefaults 键下的纯 eventId 条目
/// （无 Webhook 作用域，无法得知它属于哪个 Webhook）。这类旧
/// 记录在过期清理前对任何 webhookId 都算已见——宁可沿用旧版
/// 全局拒绝语义，也不能因升级丢掉重放保护、让旧事件被重放
/// 放行。旧记录过期（>2 倍时间戳容差）后自动清理，此后新记录
/// 全部按 webhookId 隔离，不同 Webhook 同 eventId 互不误拒。
public final class WebhookReplayStore: @unchecked Sendable {
    public static let shared = WebhookReplayStore()
    private let key = "webhook.seenEventIds.v1"
    private let lock = NSLock()
    // 进程内镜像：登记过的事件同时留一份在内存。UserDefaults.standard
    // 是进程全局单例，并行测试中其他用例 removeObject 清键会抹掉已登记
    // 记录，导致刚登记的重放被当成新事件放行（既有间歇失败）。内存镜像
    // 保证同进程内已登记事件不被清键抹除；持久层仍负责跨重启保护。
    private var memorySeen: [String: Int] = [:]
    public init() {}
    private func loadPrunedSeen(now: Int) -> [String: Int] {
        let persisted = (UserDefaults.standard.dictionary(forKey: key) as? [String: Int]) ?? [:]
        // 镜像只补持久层缺失的键（防并行清键抹除登记）；持久层
        // 同键已有显式值时以持久层为准，避免镜像复活已被回拨
        // 过期/清理的旧记录（legacy 升级兼容测试锁定此语义）。
        var seen = persisted
        for (k, v) in memorySeen where seen[k] == nil { seen[k] = v }
        let pruned = seen.filter { WebhookSigning.isTimestampWithinWindow(now: now, timestamp: $0.value, window: 2 * WebhookSigning.maxClockSkewSeconds) }
        memorySeen = pruned
        return pruned
    }
    private func replayKey(eventId: String, webhookId: String) -> String {
        webhookId.isEmpty ? eventId : "\(webhookId)|\(eventId)"
    }
    private func alreadySeen(_ seen: [String: Int], eventId: String, webhookId: String) -> Bool {
        // 旧版纯 eventId 记录（升级前写入、无作用域）与本 Webhook
        // 的隔离记录都算已见；webhookId 为空时两者是同一键。
        seen[replayKey(eventId: eventId, webhookId: webhookId)] != nil
            || seen[eventId] != nil
    }
    /// 只验签、不登记：不写 UserDefaults、不消耗 eventId。双签名
    /// 请求先用此预检，全部通路验签通过后再 registerIfUnseen。
    public func verifyOnly(secret: String, timestamp: Int, eventId: String, body: Data, signature: String, now: Int, webhookId: String = "") -> WebhookVerifyResult {
        lock.lock(); defer { lock.unlock() }
        let seen = loadPrunedSeen(now: now)
        let seenForThisWebhook: Set<String> = alreadySeen(seen, eventId: eventId, webhookId: webhookId) ? [eventId] : []
        return WebhookSigning.verifyResult(secret: secret, timestamp: timestamp, eventId: eventId, body: body, signature: signature, now: now, seenEventIds: seenForThisWebhook)
    }
    /// 原子登记：锁内复检重放并登记，同一 Webhook 同一 eventId
    /// 只有一个能成功。全部验签通过后才调用；登记失败即重放。
    public func registerIfUnseen(eventId: String, now: Int, webhookId: String = "") -> Bool {
        lock.lock(); defer { lock.unlock() }
        var seen = loadPrunedSeen(now: now)
        guard !alreadySeen(seen, eventId: eventId, webhookId: webhookId) else {
            UserDefaults.standard.set(seen, forKey: key)
            return false
        }
        seen[replayKey(eventId: eventId, webhookId: webhookId)] = now
        memorySeen = seen
        UserDefaults.standard.set(seen, forKey: key)
        return true
    }
}


/// 一次入站 Webhook 真实验签结果（内存诊断记录，不落盘）。
public struct WebhookVerifyOutcome: Equatable, Sendable {
    public let webhookId: String
    /// ok / bad_signature / expired_timestamp / replayed_event /
    /// missing_secret / missing_headers / unsigned_rejected
    public let result: String
    public let at: Double
    public init(webhookId: String, result: String, at: Double) {
        self.webhookId = webhookId; self.result = result; self.at = at
    }
}

/// 模拟器单类结果：真实 HTTP 状态 + 接收端记录的真实验签分类。
public struct WebhookSimulationCaseResult: Equatable, Sendable {
    public let name: String
    public let httpStatus: Int
    public let verifyResult: String
    public let failureReason: String?
    public let taskCreated: Bool
}

public struct WebhookSimulationReport: Sendable {
    public let cases: [WebhookSimulationCaseResult]
    public let createdTaskId: String?
    public let taskError: String?
    /// 五类全按预期（正常 200/ok，其余 401 且分类正确）才算通过。
    public var passed: Bool {
        cases.map(\.httpStatus) == [200, 401, 401, 401, 401]
            && cases.map(\.verifyResult)
                == ["ok", "bad_signature", "bad_signature",
                    "expired_timestamp", "replayed_event"]
    }
    public var summaryText: String {
        var lines = cases.map { item in
            var line = "\(item.name)：HTTP \(item.httpStatus)，验签 \(item.verifyResult)"
            if let reason = item.failureReason { line += "（\(reason)）" }
            line += item.taskCreated ? "，已建单" : "，未建单"
            return line
        }
        if let createdTaskId {
            lines.append("正常签名验签通过后已在任务中心生成任务 \(createdTaskId)；其余四类失败请求均未建单。")
        } else if let taskError {
            lines.append("正常签名验签通过，但建单失败：\(taskError)")
        } else {
            lines.append("正常签名未验签通过，未建单。")
        }
        return lines.joined(separator: "\n")
    }
}

/// Webhook 模拟器真实 HTTP 闭环：临时本机端口起 LanPlatformServer，
/// 以真实 URLSession POST 依次模拟正常签名、错误签名、篡改请求体、
/// 超时、重放五类请求，进真实接收路径
/// LanPlatformServer -> LocalChannelService.handleInboundWebhook
/// 验签。每类记录 HTTP 状态、真实验签分类与失败原因（日志与报告
/// 均不含密钥/签名/请求体）。只有正常类 200 且验签 ok 才调用
/// createTask 建单一次；四类失败请求绝不建单、不入帖。模拟用
/// Webhook 用完即删，密钥不外泄、不落盘。
public enum WebhookSimulationRunner {
    public static func run(
        service: LocalChannelService,
        channelId: String?,
        createTask: () throws -> String
    ) async throws -> WebhookSimulationReport {
        let callerId = LocalPlatform.appAgentID
        let callerName = LocalPlatform.appAgentName
        var resolvedChannelId = channelId ?? ""
        if resolvedChannelId.isEmpty || !service.channelExists(resolvedChannelId) {
            resolvedChannelId = service.defaultChannelId()
        }
        if resolvedChannelId.isEmpty || !service.channelExists(resolvedChannelId) {
            let created = try service.dispatch(
                tool: "agent_channel_create",
                args: ["name": "Webhook 模拟验证"],
                callerId: callerId, callerName: callerName)
            resolvedChannelId = created["id"] as? String ?? ""
        }
        guard !resolvedChannelId.isEmpty else {
            throw LocalServiceError("模拟验证频道创建失败")
        }
        let runSuffix = String(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(8)).lowercased()
        let createdHook = try service.dispatch(
            tool: "agent_channel_create_webhook",
            args: ["channel_id": resolvedChannelId, "name": "模拟验证-\(runSuffix)"],
            callerId: callerId, callerName: callerName)
        guard let webhookId = createdHook["webhook_id"] as? String,
              let secret = createdHook["secret"] as? String else {
            throw LocalServiceError("模拟验证 Webhook 创建失败")
        }
        defer {
            _ = try? service.dispatch(
                tool: "agent_channel_delete_webhook",
                args: ["channel_id": resolvedChannelId, "webhook_id": webhookId],
                callerId: callerId, callerName: callerName)
        }
        // 接收端密钥材料 = sha256_hex(secret)（库里只存哈希）。
        let keyMaterial = SHA256.hash(data: Data(secret.utf8))
            .map { String(format: "%02x", $0) }.joined()
        let server = LanPlatformServer(
            serviceProvider: { service }, registry: LanTokenRegistry(), port: 0)
        guard server.start() else {
            throw LocalServiceError("模拟验证本机 HTTP 服务启动失败")
        }
        defer { server.stop() }
        for _ in 0..<100 where server.port == 0 {
            try await Task.sleep(nanoseconds: 50_000_000)
        }
        guard server.port != 0 else {
            throw LocalServiceError("模拟验证本机 HTTP 服务端口未就绪")
        }
        let url = URL(string: "http://127.0.0.1:\(server.port)\(LocalChannelService.webhookPathPrefix)\(webhookId)")!
        let now = Int(Date().timeIntervalSince1970)
        func body(_ effect: String) -> String {
            "{\"text\":\"[Webhook模拟] Git Push 唤醒事件（真实 HTTP 验签闭环）\",\"effect_key\":\"sim-\(runSuffix)-\(effect)\",\"sender_name\":\"模拟验证\"}"
        }
        func headers(effect: String, eventId: String, timestamp: Int,
                     key: String? = nil, signBody: String? = nil) -> [String: String] {
            WebhookSigning.signedHeaders(
                secret: key ?? keyMaterial, timestamp: timestamp,
                eventId: eventId, body: Data((signBody ?? body(effect)).utf8))
        }
        let okHeaders = headers(effect: "ok", eventId: "sim-\(runSuffix)-ok", timestamp: now)
        let plan: [(name: String, headers: [String: String], body: String)] = [
            ("正常签名", okHeaders, body("ok")),
            ("错误签名",
             headers(effect: "wrong", eventId: "sim-\(runSuffix)-wrong",
                     timestamp: now, key: "wrong-secret-material"),
             body("wrong")),
            ("篡改请求体",
             headers(effect: "tamper", eventId: "sim-\(runSuffix)-tamper",
                     timestamp: now, signBody: body("other")),
             body("tamper")),
            ("超时",
             headers(effect: "expired", eventId: "sim-\(runSuffix)-expired",
                     timestamp: now - WebhookSigning.maxClockSkewSeconds - 1),
             body("expired")),
            ("重放", okHeaders, body("ok")),
        ]
        var cases: [WebhookSimulationCaseResult] = []
        var createdTaskId: String?
        var taskError: String?
        for (index, item) in plan.enumerated() {
            let outcomesBefore = service.webhookVerifyOutcomesSnapshot().count
            var request = URLRequest(url: url)
            request.httpMethod = "POST"
            request.httpBody = Data(item.body.utf8)
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            for (key, value) in item.headers {
                request.setValue(value, forHTTPHeaderField: key)
            }
            let (_, response) = try await URLSession.shared.data(for: request)
            let status = (response as? HTTPURLResponse)?.statusCode ?? -1
            let newOutcomes = Array(service.webhookVerifyOutcomesSnapshot()
                .dropFirst(outcomesBefore))
                .filter { $0.webhookId == webhookId }
            let verifyResult = newOutcomes.last?.result ?? "unknown"
            var taskCreated = false
            // 失败不建单：只有正常类真实 HTTP 200 且验签 ok 才建单。
            if index == 0, status == 200, verifyResult == "ok" {
                do {
                    createdTaskId = try createTask()
                    taskCreated = true
                } catch {
                    taskError = error.localizedDescription
                }
            }
            let reason: String?
            switch verifyResult {
            case "ok": reason = nil
            case "bad_signature": reason = "签名与密钥/请求体不一致，已拒绝"
            case "expired_timestamp": reason = "时间戳超出 ±300 秒窗口，已拒绝"
            case "replayed_event": reason = "eventId 已处理，重放已拒绝"
            case "missing_secret": reason = "Webhook 密钥缺失，已拒绝"
            case "missing_headers": reason = "签名头缺项，已拒绝"
            case "unsigned_rejected": reason = "未签名请求，已拒绝"
            default: reason = "验签结果未知（HTTP \(status)），已按失败处理"
            }
            NSLog("[WebhookSim] case=%@ http=%d verify=%@ taskCreated=%@",
                  item.name, status, verifyResult, taskCreated ? "true" : "false")
            cases.append(WebhookSimulationCaseResult(
                name: item.name, httpStatus: status,
                verifyResult: verifyResult, failureReason: reason,
                taskCreated: taskCreated))
        }
        return WebhookSimulationReport(
            cases: cases, createdTaskId: createdTaskId, taskError: taskError)
    }
}

