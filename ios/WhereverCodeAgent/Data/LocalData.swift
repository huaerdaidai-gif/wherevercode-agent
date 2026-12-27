import AVFoundation
import Foundation
import SwiftUI
import PhotosUI
import UIKit
import UniformTypeIdentifiers

// `LocalData` core store facade lives in `LocalDataStore.swift` so pure-logic
// SPM tests can compile and exercise it without SwiftUI/UIKit dependencies.

/// Until native workspace tools are wired, advertise none and refuse all
/// execution. A model response must never be treated as an executed action.
struct ChatUnavailableTools: ToolRegistry {
    var workspaceRoot: String? { nil }
    func toolsForCapabilities(_ capabilities: BrainCapabilities?, authorizedTools: Set<String>) -> [ToolDef] { [] }
    func gitHostToolsFor(project: Project?, location: ProjectLocation?) -> [ToolDef] { [] }
    func allToolNames() -> Set<String> { [] }
    func validateOnly(_ action: BrainAction, _ context: ToolContext) -> ToolOutcome? {
        ToolOutcome(ok: false, summary: "iOS 尚未接入工作区执行工具", errorCode: "not_implemented")
    }
    func execute(_ action: BrainAction, _ context: ToolContext, stopped: @escaping () -> Bool) async throws -> ToolOutcome {
        ToolOutcome(ok: false, summary: "iOS 尚未接入工作区执行工具", errorCode: "not_implemented")
    }
    func isReadOnlyExtensionTool(_ name: String) -> Bool { false }
}

/// 统一对话（2026-12-15）：各类型 Agent 同一套选择，删直连开关。
public enum ConversationContinuity: String {
    case same
    case independent
}

@MainActor
public final class LocalChatModel: ObservableObject {
    @Published public var draft: String = ""
    @Published public var messages: [ConversationMessage] = []
    @Published public var history: [Conversation] = []
    @Published public var selectedBrain: String = ""
    @Published public var selectedAgent: AgentRecord? = nil
    /// 按 Agent 记的对话连续性（无 Agent 记 "brain"），持久化 kv。
    @Published public var continuityByAgent: [String: String] = [:]
    public var conversationContinuity: ConversationContinuity {
        ConversationContinuity(rawValue: continuityByAgent[selectedAgent?.agentId ?? "brain"] ?? "same") ?? .same
    }
    public func toggleConversationContinuity() {
        let key = selectedAgent?.agentId ?? "brain"
        continuityByAgent[key] = conversationContinuity == .same
            ? ConversationContinuity.independent.rawValue
            : ConversationContinuity.same.rawValue
        try? data.chatPrefs.setConversationContinuity(continuityByAgent)
    }
    /// 通用模型切换（ACP session/set_model）：清单来自 Hand hello
    /// 与每轮结果回填，选择按 Agent 记并持久化；未选=默认模型。
    @Published public var acpModelByAgent: [String: AcpModelChoice] = [:]
    /// 模型选择键归一：只归一合法设备复合 ID——agentId 恰为
    /// "<deviceId>:<adapterId>" 且与记录的 deviceId/adapterId
    /// 对得上时按纯 adapterId 记，同类 Agent 跨设备共用选择。
    /// 其余带冒号的 ID（其他命名空间）原样保留，防止不同
    /// Agent 意外共享；纯 ID 原样。与 Android 同一套规则。
    /// 纯函数已移 Data/AcpModelKey.swift（进 SPM 纯逻辑目标）；
    /// 此处保留同名转发，调用方不变，行为不变。
    public static func acpModelKey(_ agentId: String,
                                   deviceId: String? = nil,
                                   adapterId: String? = nil) -> String {
        AcpModelKey.normalize(agentId, deviceId: deviceId, adapterId: adapterId)
    }
    public static func acpModelKey(_ agent: AgentRecord) -> String {
        acpModelKey(agent.agentId, deviceId: agent.deviceId,
                    adapterId: agent.adapterId)
    }
    public var acpModelChoice: AcpModelChoice {
        guard let agent = selectedAgent else { return AcpModelChoice() }
        return acpModelByAgent[Self.acpModelKey(agent)] ?? AcpModelChoice()
    }
    public func noteAcpModels(agentId: String, models: [AcpModelOption],
                              currentModel: String?) {
        if agentId.isEmpty || (models.isEmpty && (currentModel ?? "").isEmpty) { return }
        let key = agentId
        var next = acpModelByAgent[key] ?? AcpModelChoice()
        if !models.isEmpty { next.models = models }
        if let currentModel, !currentModel.isEmpty { next.currentModel = currentModel }
        if next == acpModelByAgent[key] { return }
        acpModelByAgent[key] = next
        try? data.chatPrefs.setAcpModelChoices(acpModelByAgent)
    }
    public func setAcpModel(_ modelId: String?) {
        guard let agent = selectedAgent else { return }
        let key = Self.acpModelKey(agent)
        var next = acpModelByAgent[key] ?? AcpModelChoice()
        let trimmedModel = modelId?.trimmingCharacters(in: .whitespaces)
        next.selectedModel = (trimmedModel?.isEmpty == false) ? trimmedModel : nil
        acpModelByAgent[key] = next
        try? data.chatPrefs.setAcpModelChoices(acpModelByAgent)
    }
    /// 本轮 provider 会话键：同一对话稳定，独立对话每轮新键。
    public func providerThreadId(_ conversationId: String) -> String {
        conversationContinuity == .same
            ? conversationId
            : conversationId + "#" + UUID().uuidString
    }
    @Published public var selectedExecutionTarget: String = "local_brain"
    /// I08 网页搜索开关（对齐 Android PlusMenuSheet：默认关、持久化；
    /// 开启后本机大脑回答前先联网搜，见 BrainEngine webSearchEnabled）。
    @Published public var webSearchEnabled: Bool = false {
        didSet { try? data.kv.set("chat.webSearchEnabled", webSearchEnabled ? "1" : nil) }
    }
    @Published public var activeProjectId: String? = nil
    @Published public var attachedFiles: [String] = []
    @Published public var error: String? = nil
    @Published public var streaming: String = ""
    /// ACP thought streaming this turn; folded, never shown as body.
    @Published public var streamingThought: String = ""
    @Published public var isSending: Bool = false
    /// Conversation the in-flight turn belongs to. Navigation
    /// (new/open/delete-other) stays unlocked while it replies;
    /// streaming/error UI only shows in that conversation.
    @Published public var sendingConversationID: String? = nil
    @Published public var errorConversationID: String? = nil
    private var suppressCancelError = false
    @Published public var showHistory: Bool = false
    /// Project source / working path bound to this conversation
    /// (independent of the brain/model selection).
    @Published public var projectSource: ProjectSourceBinding = .localDefault
    /// Execution permission for this conversation. Only modes the
    /// current chat path can honour are selectable.
    @Published public var permissionMode: ChatPermissionMode = .readOnly

    public private(set) var conversationID: String?
    /// 270 默认会话：启动时恢复的当前会话，本次运行内固定。
    public let defaultConversationID: String?
    public func isDefaultConversation(_ conversation: Conversation) -> Bool {
        DefaultConversationRules.isDefaultConversation(id: conversation.id, defaultId: defaultConversationID)
    }
    public func clearConversationRecords(_ conversation: Conversation) {
        if isSending && sendingConversationID == conversation.id {
            cancelTurnForNavigation()
        }
        // Atomic clear + title reset to 新对话 (title comes from
        // the first message; without the reset the drawer row
        // looks undeleted). Storage failure must not fake
        // success: keep the visible messages and say so.
        do {
            let cleared = try data.conversations.clearConversation(
                id: conversation.id, title: "新对话")
            guard cleared else {
                reload()
                error = "清空记录失败：该会话已不存在。"
                errorConversationID = conversation.id
                return
            }
        } catch {
            reload()
            self.error = "清空记录失败：\(error.localizedDescription)"
            errorConversationID = conversation.id
            return
        }
        if conversationID == conversation.id { messages = [] }
        reload()
    }

    /// Cancel the in-flight turn because its conversation is being
    /// deleted/cleared. The turn task unwinds on its own; no
    /// "回复已停止" error is shown for a deliberate navigation.
    private func cancelTurnForNavigation() {
        suppressCancelError = true
        currentTurn?.cancel()
        sendingConversationID = nil
        streaming = ""
    }

    private func setTurnError(_ message: String?) {
        error = message
        errorConversationID = sendingConversationID ?? conversationID
    }

    private func noteTurnCancelled() {
        if suppressCancelError {
            suppressCancelError = false
        } else {
            setTurnError("回复已停止")
        }
    }

    /// Finish a local turn task through the legal state path
    /// working -> review -> completed. Direct working->completed
    /// is illegal and was silently swallowed, leaving "处理中".
    private func finishTask(_ taskId: String, note: String) {
        let state = (try? data.tasks.getTask(taskId: taskId))??.state
        if state == "working" {
            _ = try? data.tasks.transition(taskId: taskId, to: "review", note: note)
        }
        _ = try? data.tasks.transition(taskId: taskId, to: "completed", note: note)
    }
    public unowned let appState: AppState
    public let eventLog: InMemoryEventLog
    public let data: LocalData
    private var currentTurn: Task<Void, Never>?

    public init(appState: AppState, data: LocalData = .shared) {
        self.appState = appState
        self.data = data
        self.eventLog = data.eventLog
        self.selectedBrain = ""
        self.selectedAgent = nil
        self.webSearchEnabled = ((try? data.kv.get("chat.webSearchEnabled")) ?? nil) == "1"
        self.continuityByAgent = (try? data.chatPrefs.conversationContinuity()) ?? [:]
        self.acpModelByAgent = (try? data.chatPrefs.acpModelChoices()) ?? [:]
        self.conversationID = data.chatPrefs.currentSessionId
        self.defaultConversationID = data.chatPrefs.currentSessionId
        if let id = conversationID, let conversation = try? data.conversations.getConversation(id: id) {
            self.selectedBrain = conversation.brainId ?? ""
        }
        restoreSessionConfig()
        reload()
    }

    // MARK: - Filtered Messages for UI (Single Agent / Speaker)

    /// Messages visible to user in the chat UI.
    /// Internal protocol messages (tool calls, tool results) are filtered out so that
    /// the user never sees multiple duplicate "Assistant" bubbles for a single turn.
    public var visibleMessages: [ConversationMessage] {
        // 单聊中间区一问一答：先 DmMiddleRules 去同 id/连续同 task
        // 同正文，再 muse4 GPT 去重按轮次重置（新 user 轮次清 seen，
        // 同 taskId 跨轮相同回复保留，不误丢）。
        DmMiddlePresentation.deduplicated(DmMiddleRules.deduplicated(messages.filter { msg in
            if msg.role == "tool" { return false }
            if msg.source.hasPrefix("tool-call:") || msg.source.hasPrefix("tool:") { return false }
            if msg.role != "user" && msg.content.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return false }
            return true
        }))
    }

    // MARK: Session config + draft persistence + default resources (P0)

    public var defaultBrainId: String {
        get { (try? data.kv.get("chat.defaultBrainId")) ?? nil ?? "" }
        set {
            try? data.kv.set("chat.defaultBrainId", newValue.isEmpty ? nil : newValue)
            appState.modelSettingsModel.configStore.setCurrentModelId(newValue.isEmpty ? nil : newValue)
            appState.modelSettingsModel.reload()
            appState.modelSettingsModel.onChange()
        }
    }

    public var defaultAgentId: String? {
        get { (try? data.kv.get("chat.defaultAgentId")) ?? nil }
        set {
            try? data.kv.set("chat.defaultAgentId", (newValue?.isEmpty ?? true) ? nil : newValue)
        }
    }

    public var defaultSelectionId: String {
        if let defAid = defaultAgentId, !defAid.isEmpty {
            return "agent:\(defAid)"
        }
        if !defaultBrainId.isEmpty {
            return "brain:\(defaultBrainId)"
        }
        return ""
    }

    public enum SelectionType {
        case brain
        case agent
    }

    public func setDefaultSelection(type: SelectionType, id: String) {
        switch type {
        case .brain:
            defaultAgentId = nil
            defaultBrainId = id
            selectBrainInCurrentSession(id)
        case .agent:
            defaultBrainId = ""
            defaultAgentId = id
            if let ag = (try? data.agents.getAgent(agentId: id)) {
                selectAgentInCurrentSession(ag)
            }
        }
    }

    private var draftKey: String { "chat.draft.\(conversationID ?? "new")" }
    private var configKey: String? { conversationID.map { "chat.sessionConfig.\($0)" } }

    private func restoreSessionConfig() {
        let cfg = configKey.flatMap { try? data.kv.getJSON($0, as: ChatSessionConfig.self) }
        projectSource = cfg?.source ?? .localDefault
        permissionMode = cfg?.permission ?? .readOnly

        // Strictly restore either Agent OR Brain (mutually exclusive)
        if let aid = cfg?.agentId, !aid.isEmpty, let ag = try? data.agents.getAgent(agentId: aid) {
            selectedAgent = ag
            selectedBrain = cfg?.brainId ?? defaultBrainId
        } else if let bid = cfg?.brainId, !bid.isEmpty {
            selectedBrain = bid
            selectedAgent = nil
        } else if let convId = conversationID, let conv = try? data.conversations.getConversation(id: convId), let bid = conv.brainId, !bid.isEmpty {
            selectedBrain = bid
            selectedAgent = nil
        } else if let defAid = defaultAgentId, !defAid.isEmpty, let ag = try? data.agents.getAgent(agentId: defAid) {
            selectedAgent = ag
            selectedBrain = defaultBrainId
        } else if !defaultBrainId.isEmpty {
            selectedBrain = defaultBrainId
            selectedAgent = nil
        } else {
            selectedBrain = ""
            selectedAgent = nil
        }
        draft = (try? data.kv.get(draftKey)) ?? nil ?? ""
    }

    public func persistSessionConfig() {
        guard let key = configKey else { return }
        try? data.kv.setJSON(key, ChatSessionConfig(
            source: projectSource,
            permission: permissionMode,
            brainId: selectedAgent == nil ? (selectedBrain.isEmpty ? nil : selectedBrain) : nil,
            agentId: selectedAgent?.agentId
        ))
        if let cid = conversationID {
            try? data.conversations.updateConversationBrain(
                id: cid,
                brainId: selectedAgent == nil ? (selectedBrain.isEmpty ? nil : selectedBrain) : nil
            )
        }
    }

    public func selectBrainInCurrentSession(_ brainId: String) {
        selectedBrain = brainId
        selectedAgent = nil
        persistSessionConfig()
    }

    public func selectAgentInCurrentSession(_ agent: AgentRecord?) {
        selectedAgent = agent
        persistSessionConfig()
    }

    /// I07 本机大脑（不使用 Agent）：对齐 Android 选择对话方首行——
    /// 清除 Agent 默认对话方，当前会话回到本机大脑；无已选大脑时
    /// 回退到默认大脑（仍为空则发送时如实提示配置模型）。
    public func selectLocalBrainInCurrentSession() {
        defaultAgentId = nil
        selectedAgent = nil
        if selectedBrain.isEmpty {
            selectedBrain = defaultBrainId
        }
        persistSessionConfig()
    }

    /// A09（对齐安卓）：「设为默认」是独立动作，只写默认对话方，
    /// 不改当前会话已选对话方（点行才选当前）；清默认大脑标记
    /// 只动 kv，不触发当前模型切换。
    public func setDefaultAgentPartner(_ agentId: String) {
        defaultAgentId = agentId
        try? data.kv.set("chat.defaultBrainId", nil)
    }

    public func setAsDefaultBrain(_ brainId: String) {
        setDefaultSelection(type: .brain, id: brainId)
    }

    public func setAsDefaultAgent(_ agent: AgentRecord?) {
        if let ag = agent {
            setDefaultSelection(type: .agent, id: ag.agentId)
        } else {
            defaultAgentId = nil
            selectAgentInCurrentSession(nil)
        }
    }

    public func persistDraft() {
        try? data.kv.set(draftKey, draft.isEmpty ? nil : draft)
    }

    /// Brains that can actually serve a chat right now.
    public var usableBrains: [BrainConfig] {
        let configs = appState.compositeBrainConfigStore.listConfigs()
        return configs.filter { cfg in
            let modelCfg = ModelConfig.fromBrainConfig(cfg)
            return appState.modelSettingsModel.unusableReason(for: modelCfg) == nil
        }
    }

    /// Resolve the brain to send with. A stale binding (e.g. the
    /// "siwc-chatgpt" membership brain that has no iOS adapter) falls
    /// back to the current usable brain instead of failing with
    /// "找不到大脑配置".
    private func resolveBrainForSend() -> (String?, String?) {
        guard !selectedBrain.isEmpty else {
            return (nil, "请在模型与连接中配置并选择模型")
        }
        if let cfg = appState.brainRegistry.configFor(selectedBrain),
           appState.brainRegistry.get(cfg.adapterId) != nil {
            if cfg.authRef == nil || appState.modelSettingsModel.hasKey(for: ModelConfig.fromBrainConfig(cfg)) {
                return (selectedBrain, nil)
            }
        }
        let usable = usableBrains
        if let current = appState.modelSettingsModel.currentModelId,
           usable.contains(where: { $0.brainId == current }) {
            return (current, nil)
        }
        if let first = usable.first { return (first.brainId, nil) }
        if let cfg = appState.compositeBrainConfigStore.getConfig(brainId: selectedBrain),
           let reason = appState.modelSettingsModel.unusableReason(for: ModelConfig.fromBrainConfig(cfg)) {
            return (nil, "「\(cfg.label)」不可用：\(reason)。请到 设置 › 模型 连接一个可用的模型。")
        }
        if let cfg = appState.brainRegistry.configFor(selectedBrain),
           appState.brainRegistry.get(cfg.adapterId) != nil {
            return (selectedBrain, nil)
        }
        return (nil, "还没有可用的模型：请到 设置 › 模型 填写 API Key 并设为当前模型。")
    }

    public func reload() {
        do {
            history = try data.conversations.listConversations()
            messages = try conversationID.map { try data.conversations.listMessages(conversationId: $0) } ?? []
        } catch {
            self.error = error.localizedDescription
        }
    }

    public func reloadHistory() {
        reload()
    }

    // MARK: - 新建项目待绑定（本机 / 远程来源离开聊天去建项目时）

    private var pendingProjectBindKey: String { "chat.pendingProjectBindIds" }

    /// 离开聊天去建项目（文件页 / 设备页）前记下当前项目 id 集合；
    /// 回到聊天时若有新项目出现，自动绑最新建的那个（与安卓
    /// 「建好自动切过去」同口径，见 consumePendingProjectBindIfNeeded）。
    public func markPendingProjectBind() {
        let ids = ((try? data.projects.listProjects()) ?? []).map { $0.project.projectId }
        try? data.kv.setJSON(pendingProjectBindKey, ids)
    }

    /// 显式选定项目（名单点选 / git 当场建好）时清掉待绑定标记，
    /// 防它日后误绑无关的新项目。
    public func clearPendingProjectBind() {
        try? data.kv.setJSON(pendingProjectBindKey, nil as [String]?)
    }

    /// 聊天页出现时消费待绑定标记：有新建项目则绑最新一个并清
    /// 标记；还没有新项目则保留标记（可能还没建完）。
    public func consumePendingProjectBindIfNeeded() {
        guard let known = (try? data.kv.getJSON(pendingProjectBindKey, as: [String].self)) ?? nil else { return }
        let projects = (try? data.projects.listProjects()) ?? []
        let fresh = projects.filter { !known.contains($0.project.projectId) }
        guard let newest = fresh.max(by: { $0.project.createdAtEpochSeconds < $1.project.createdAtEpochSeconds }) else { return }
        clearPendingProjectBind()
        projectSource = ProjectSourceBinding(
            providerId: "local", targetId: newest.project.projectId,
            targetTitle: newest.project.name, path: newest.activeHome?.workspacePath)
        permissionMode = .readOnly
        persistSessionConfig()
    }

    public func newConversation() {
        // Replying in another conversation never locks creating a
        // new one; that turn keeps running in the background.
        persistDraft()
        conversationID = nil
        data.chatPrefs.currentSessionId = nil
        draft = ""
        // 新对话继承当前对话的项目绑定（2026-11-22 定，对齐
        // GPT/Claude 项目模式：从项目里开新对话就属于该项目），
        // 不再重置为沙盒。新对话建立后，绑定随其会话配置落盘，
        // 每条对话各自保留自己的绑定。
        if let defAid = defaultAgentId, !defAid.isEmpty, let ag = try? data.agents.getAgent(agentId: defAid) {
            selectedAgent = ag
            selectedBrain = defaultBrainId
        } else if !defaultBrainId.isEmpty {
            selectedBrain = defaultBrainId
            selectedAgent = nil
        } else {
            selectedBrain = ""
            selectedAgent = nil
        }
        messages = []
    }

    public func open(_ conversation: Conversation) {
        persistDraft()
        conversationID = conversation.id
        data.chatPrefs.currentSessionId = conversation.id
        selectedBrain = conversation.brainId ?? appState.brainConfigStore.currentBrainId() ?? ""
        if errorConversationID == conversation.id {
            error = nil
            errorConversationID = nil
        }
        restoreSessionConfig()
        showHistory = false
        reload()
    }

    public func forkConversation(_ conversation: Conversation) {
        guard let forked = try? data.conversations.createConversation(
            brainId: conversation.brainId ?? selectedBrain,
            title: "\(conversation.title) (分叉)"
        ) else { return }
        let oldMsgs = (try? data.conversations.listMessages(conversationId: conversation.id)) ?? []
        for m in oldMsgs {
            let copy = ConversationMessage(
                conversationId: forked.id,
                role: m.role,
                content: m.content,
                source: m.source,
                taskId: m.taskId,
                toolCalls: m.toolCalls,
                toolCallId: m.toolCallId,
                thought: m.thought
            )
            try? data.conversations.appendMessage(copy)
        }
        reload()
        open(forked)
    }

    public func deleteConversation(_ conversation: Conversation) {
        // Every conversation is deletable, including the current /
        // default one (Android parity; Funk 2026-12-14: the default
        // conversation could neither be deleted nor cleared).
        if isSending && sendingConversationID == conversation.id {
            cancelTurnForNavigation()
        }
        let id = conversation.id
        // True delete, verified: storage failure (or the row
        // still being there afterwards) must not fake success —
        // keep the current conversation on screen and say so.
        do {
            _ = try data.conversations.deleteConversation(id: id)
            if try data.conversations.getConversation(id: id) != nil {
                reload()
                error = "删除会话失败：记录仍在，请重试。"
                errorConversationID = id
                return
            }
        } catch {
            reload()
            self.error = "删除会话失败：\(error.localizedDescription)"
            errorConversationID = id
            return
        }
        do {
            try data.kv.set("chat.draft.\(id)", nil)
            try data.kv.set("chat.sessionConfig.\(id)", nil)
        } catch {
            // The conversation itself is gone; only its draft /
            // session config may linger. Surface it, don't hide it.
            self.error = "会话已删除，但草稿清理失败：\(error.localizedDescription)"
            errorConversationID = nil
        }
        if conversationID == id {
            conversationID = nil
            data.chatPrefs.currentSessionId = nil
            messages = []
            draft = ""
            selectedBrain = defaultBrainId
            if let defAid = defaultAgentId, !defAid.isEmpty {
                selectedAgent = (try? data.agents.getAgent(agentId: defAid))
            } else {
                selectedAgent = nil
            }
        }
        reload()
    }

    public func deleteConversations(at offsets: IndexSet, in list: [Conversation]) {
        for index in offsets {
            guard index < list.count else { continue }
            deleteConversation(list[index])
        }
    }

    public func startSending() {
        guard currentTurn == nil, !isSending else {
            if isSending {
                error = "上一条还在回复中，稍等片刻再发。"
                errorConversationID = conversationID
            }
            return
        }
        currentTurn = Task {
            await send()
            currentTurn = nil
        }
    }

    public func stopSending() {
        if let agent = selectedAgent, agent.kind == .device, let hostRaw = agent.baseUrl {
            let clean = hostRaw.replacingOccurrences(of: "http://", with: "").replacingOccurrences(of: "https://", with: "")
            let parts = clean.split(separator: ":")
            let host = String(parts[0])
            let port = parts.count >= 2 ? (Int(parts[1]) ?? 18743) : 18743
            let targetDev = agent.deviceId ?? ""
            let folder = agent.deviceFolder ?? ""
            let realAgentId = agent.agentId.contains(":") ? String(agent.agentId.split(separator: ":").last!) : agent.agentId
            Task {
                _ = try? await HandClient.shared.sendControl(host: host, port: port, targetDeviceId: targetDev, folder: folder, agentId: realAgentId, action: "stop")
            }
        }
        currentTurn?.cancel()
        currentTurn = nil
        isSending = false
        sendingConversationID = nil
        streaming = ""
        if let cid = conversationID {
            eventLog.append(conversationId: cid, kind: "STOPPED", detail: "已停止：剩余工具调用不再执行。")
        }
    }

    public func stopGenerating() {
        stopSending()
    }

    public func appendSystemNotice(_ notice: String) {
        do {
            if conversationID == nil {
                let conv = try data.conversations.createConversation(brainId: selectedBrain, title: "系统控制")
                conversationID = conv.id
            }
            guard let cid = conversationID else { return }
            let msg = ConversationMessage(
                conversationId: cid,
                role: "assistant",
                content: notice,
                source: "codex_control"
            )
            try data.conversations.appendMessage(msg)
            reload()
        } catch {}
    }

    public func send() async {
        let text = draft.trimmingCharacters(in: .whitespacesAndNewlines)
        // 纯附件消息也是有效轮次；与 Android 保持空文本+附件一致。
        guard (!text.isEmpty || !attachedFiles.isEmpty), !isSending else { return }

        // 自然语言任务控制：暂停、停止、继续
        if text == "暂停" || text == "暂停任务" {
            draft = ""
            if let agent = selectedAgent, agent.kind == .device, let hostRaw = agent.baseUrl {
                let clean = hostRaw.replacingOccurrences(of: "http://", with: "").replacingOccurrences(of: "https://", with: "")
                let parts = clean.split(separator: ":")
                let host = String(parts[0])
                let port = parts.count >= 2 ? (Int(parts[1]) ?? 18743) : 18743
                let targetDev = agent.deviceId ?? ""
                let folder = agent.deviceFolder ?? ""
                let realAgentId = agent.agentId.contains(":") ? String(agent.agentId.split(separator: ":").last!) : agent.agentId
                Task {
                    _ = try? await HandClient.shared.sendControl(host: host, port: port, targetDeviceId: targetDev, folder: folder, agentId: realAgentId, action: "pause")
                }
            }
            if let working = (try? data.tasks.listTasks())?.first(where: { $0.state == "working" }) {
                _ = try? data.tasks.setPaused(taskId: working.taskId, isPaused: true)
                eventLog.append(conversationId: conversationID ?? "conv", kind: "TASK_PAUSED", detail: "任务已通过自然语言暂停。")
                appendSystemNotice("已暂停任务「\(working.title)」。可通过自然语言输入「继续」恢复执行，或输入「停止」取消任务。")
            } else {
                appendSystemNotice("已向设备发送暂停指令。")
            }
            return
        }

        if text == "继续" || text == "继续执行" || text == "恢复" {
            draft = ""
            if let agent = selectedAgent, agent.kind == .device, let hostRaw = agent.baseUrl {
                let clean = hostRaw.replacingOccurrences(of: "http://", with: "").replacingOccurrences(of: "https://", with: "")
                let parts = clean.split(separator: ":")
                let host = String(parts[0])
                let port = parts.count >= 2 ? (Int(parts[1]) ?? 18743) : 18743
                let targetDev = agent.deviceId ?? ""
                let folder = agent.deviceFolder ?? ""
                let realAgentId = agent.agentId.contains(":") ? String(agent.agentId.split(separator: ":").last!) : agent.agentId
                Task {
                    _ = try? await HandClient.shared.sendControl(host: host, port: port, targetDeviceId: targetDev, folder: folder, agentId: realAgentId, action: "resume")
                }
            }
            if let paused = (try? data.tasks.listTasks())?.first(where: { $0.isPaused }) {
                _ = try? data.tasks.setPaused(taskId: paused.taskId, isPaused: false)
                eventLog.append(conversationId: conversationID ?? "conv", kind: "TASK_RESUMED", detail: "任务已通过自然语言恢复。")
                appendSystemNotice("已恢复任务「\(paused.title)」的执行。")
            } else {
                appendSystemNotice("已向设备发送恢复指令。")
            }
            return
        }

        if text == "停止" || text == "停止任务" || text == "取消任务" {
            draft = ""
            stopSending()
            if let working = (try? data.tasks.listTasks())?.first(where: { $0.state == "working" }) {
                _ = try? data.tasks.transition(taskId: working.taskId, to: "cancelled", note: "用户自然语言终止")
                appendSystemNotice("已终止任务「\(working.title)」。")
            } else {
                appendSystemNotice("当前生成与任务已全部停止。")
            }
            return
        }

        if let agent = selectedAgent {
            // 单选模式：当前明确选定了 Agent，由目标 Agent 独立且完整回复，绝不触发大脑二次回复
            isSending = true
            error = nil
            errorConversationID = nil
            streaming = ""
            var activeTaskId: String? = nil
            defer {
                isSending = false
                sendingConversationID = nil
                streaming = ""
                reload()
            }
            do {
                if conversationID == nil {
                    let conversation = try data.conversations.createConversation(
                        brainId: nil,
                        title: String(text.prefix(48))
                    )
                    try? data.kv.set(draftKey, nil)
                    conversationID = conversation.id
                    data.chatPrefs.currentSessionId = conversation.id
                    persistSessionConfig()
                }
                guard let id = conversationID else { return }
                sendingConversationID = id
                draft = ""
                persistDraft()
                let outgoing = text + attachmentContext()
                attachedFiles = []

                // 单聊直连不建任务（2026-12-15 定案）：选中 Agent 的单聊
                // 一律直连（Hand/内嵌页），不落任务表、不挂 taskId；
                // 派活只从任务中心走。activeTaskId 恒 nil，下方任务
                // 状态迁移均为 no-op。

                if agent.isWebSeat {
                    // 网页席位单聊直连：消息落 DM 后由本机引擎直接
                    // 喂内嵌页 ask()（不走频道 claim/派单），回复
                    // 回贴 DM，这里轮询把回复落回本会话。直连失败
                    // 显式报错收尾，绝不让用户去别处看。
                    guard let seatAgentId = agent.platformAgentId,
                          let transport = appState.makeChannelTransport() else {
                        let errMsg = "平台未连接：先在设置里连好平台，网页席位才能对话。"
                        setTurnError(errMsg)
                        if let tid = activeTaskId {
                            _ = try? data.tasks.transition(taskId: tid, to: "failed", note: errMsg)
                        }
                        try? data.conversations.appendMessage(ConversationMessage(
                            conversationId: id, role: "assistant", content: errMsg,
                            source: agent.displayName, taskId: activeTaskId))
                        reload()
                        return
                    }
                    let userMsg = ConversationMessage(conversationId: id, role: "user", content: outgoing, source: "user", taskId: activeTaskId)
                    try? data.conversations.appendMessage(userMsg)
                    reload()
                    do {
                        let dm = try await transport.openDm(agentID: seatAgentId)
                        guard let dmChannelId = dm["id"] as? String, !dmChannelId.isEmpty else {
                            throw NSError(domain: "WebSeatChat", code: 1, userInfo: [NSLocalizedDescriptionKey: "打不开与该席位的私聊通道。"])
                        }
                        // Idempotent post: a network-lost error may mean
                        // the message already landed (tunnel jitter);
                        // retry once with the same effect key, the
                        // server dedupes instead of double-posting.
                        let effectKey = "webseat-chat-\(UUID().uuidString)"
                        // This App conversation maps to its own
                        // provider thread via thread_key.
                        let threadKey = "app-conversation:\(providerThreadId(id))"
                        let postedId: String
                        do {
                            postedId = try await transport.postMessageEx(
                                channelID: dmChannelId, text: outgoing,
                                effectKey: effectKey, threadKey: threadKey)
                        } catch {
                            try await Task.sleep(nanoseconds: 2_000_000_000)
                            postedId = try await transport.postMessageEx(
                                channelID: dmChannelId, text: outgoing,
                                effectKey: effectKey, threadKey: threadKey)
                        }
                        self.streaming = "\(agent.displayName) 直连回复中…"
                        var replyText: String? = nil
                        let deadline = Date().addingTimeInterval(180)
                        while replyText == nil, Date() < deadline {
                            try await Task.sleep(nanoseconds: 1_000_000_000)
                            // Transient poll failure (tunnel jitter /
                            // network connection lost) must not fail
                            // the whole turn: the message already
                            // landed, keep polling until the deadline
                            // (Android WebSeatChatBridge parity).
                            let incoming = (try? await transport.pollMessages(channelID: dmChannelId, afterID: postedId, limit: 20)) ?? []
                            if let reply = incoming.first(where: {
                                $0.agentId == seatAgentId
                                    && ($0.threadKey == threadKey || $0.replyTo == postedId)
                                    && !$0.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                            }) {
                                replyText = reply.text
                            }
                        }
                        let timedOut = replyText == nil
                        let failureText = "发送失败：直连超时（180 秒内未收到回复），请重试。"
                        let assistantMsg = ConversationMessage(
                            conversationId: id, role: "assistant",
                            content: replyText ?? failureText,
                            source: agent.displayName, taskId: activeTaskId)
                        try? data.conversations.appendMessage(assistantMsg)
                        if timedOut { setTurnError(failureText) }
                        if let tid = activeTaskId {
                            if timedOut {
                                _ = try? data.tasks.transition(taskId: tid, to: "failed", note: failureText)
                            } else {
                                finishTask(tid, note: "网页席位单聊直连已回复")
                            }
                        }
                    } catch is CancellationError {
                        throw CancellationError()
                    } catch {
                        let errorText = SecretRedactor.redact(error.localizedDescription)
                        setTurnError(errorText)
                        if let tid = activeTaskId {
                            _ = try? data.tasks.transition(taskId: tid, to: "failed", note: errorText)
                        }
                        try? data.conversations.appendMessage(ConversationMessage(
                            conversationId: id, role: "assistant",
                            content: "发送失败：\(errorText)", source: agent.displayName, taskId: activeTaskId))
                    }
                    reload()
                    return
                }

                guard agent.kind == .device else {
                    let errMsg = "当前选中的 Agent 类型「\(agent.kind.rawValue)」在 iOS 端尚未开放直接对话。"
                    setTurnError(errMsg)
                    if let tid = activeTaskId {
                        _ = try? data.tasks.transition(taskId: tid, to: "failed", note: errMsg)
                    }
                    let assistantMsg = ConversationMessage(
                        conversationId: id,
                        role: "assistant",
                        content: errMsg,
                        source: agent.displayName,
                        taskId: activeTaskId
                    )
                    try? data.conversations.appendMessage(assistantMsg)
                    reload()
                    return
                }

                guard let hostRaw = agent.baseUrl ?? ((try? data.agents.listAgents())?.first(where: { $0.deviceId == agent.deviceId && $0.baseUrl != nil })?.baseUrl), !hostRaw.isEmpty else {
                    let errMsg = "设备「\(agent.deviceId ?? "未知")」离线或未配置连接地址，无法直连。"
                    if let tid = activeTaskId {
                        _ = try? data.tasks.transition(taskId: tid, to: "failed", note: errMsg)
                    }
                    setTurnError(errMsg)
                    let assistantMsg = ConversationMessage(
                        conversationId: id,
                        role: "assistant",
                        content: errMsg,
                        source: agent.displayName,
                        taskId: activeTaskId
                    )
                    try? data.conversations.appendMessage(assistantMsg)
                    reload()
                    return
                }

                let clean = hostRaw.replacingOccurrences(of: "http://", with: "").replacingOccurrences(of: "https://", with: "")
                let parts = clean.split(separator: ":")
                let host = String(parts[0])
                let port = parts.count >= 2 ? (Int(parts[1]) ?? 18743) : 18743
                let targetDev = agent.deviceId ?? ""

                let projectFolder = (projectSource.targetId == targetDev || projectSource.providerId == "device") ? (projectSource.path ?? "") : ""
                let rawFolder = !projectFolder.isEmpty ? projectFolder :
                                ((agent.deviceFolder?.isEmpty == false) ? agent.deviceFolder! :
                                ((try? data.agents.listAgents())?.first(where: { $0.deviceId == targetDev && $0.deviceFolder?.isEmpty == false })?.deviceFolder ?? ""))
                let folder = !rawFolder.isEmpty ? rawFolder : (agent.deviceFolder ?? "")

                let realAgentId = agent.agentId.contains(":") ? String(agent.agentId.split(separator: ":").last!) : agent.agentId

                var attachmentNotice = ""
                for name in attachedFiles {
                    let url = ChatAttachmentStore.url(for: name)
                    if let d = try? Data(contentsOf: url) {
                        let relPath = "attachments/\(name)"
                        _ = try? await HandClient.shared.writeFile(
                            host: host,
                            port: port,
                            targetDeviceId: targetDev,
                            folder: folder,
                            agentId: realAgentId,
                            path: relPath,
                            content: d.base64EncodedString(),
                            encoding: "base64"
                        )
                        attachmentNotice += "\n- 附件已上传至项目路径：\(relPath)"
                    }
                }

                let finalPrompt = outgoing + (attachmentNotice.isEmpty ? "" : "\n\n[已传输附件]" + attachmentNotice)

                let userMsg = ConversationMessage(conversationId: id, role: "user", content: finalPrompt, source: "user", taskId: activeTaskId)
                try? data.conversations.appendMessage(userMsg)
                reload()

                streamingThought = ""
                let runResult = try await HandClient.shared.runAgentWithThought(
                    host: host,
                    port: port,
                    targetDeviceId: targetDev,
                    folder: folder,
                    agentId: realAgentId,
                    prompt: finalPrompt,
                    // 与安卓单聊直连同口径 300s：ACP 冷启动（opencode
                    // 沙盒/中继）60s 不够，会把真回复误报成超时。
                    timeoutSeconds: 300.0,
                    conversationId: providerThreadId(id),
                    conversationContinuity: conversationContinuity.rawValue,
                    modelId: acpModelChoice.selectedModel,
                    onModelState: { [weak self] models, current in
                        Task { @MainActor in
                            self?.noteAcpModels(agentId: LocalChatModel.acpModelKey(agent),
                                                models: models,
                                                currentModel: current)
                        }
                    }
                ) { progress, kind in
                    Task { @MainActor in
                        if kind == "thought" {
                            self.streamingThought += progress
                        } else {
                            self.streaming = progress
                        }
                    }
                }
                let output = runResult.output
                let thought = runResult.thought.isEmpty ? streamingThought : runResult.thought
                streamingThought = ""

                let assistantMsg = ConversationMessage(
                    conversationId: id,
                    role: "assistant",
                    content: output.isEmpty ? "（直连已回复，无控制台输出）" : output,
                    source: agent.displayName,
                    taskId: activeTaskId,
                    thought: thought
                )
                try? data.conversations.appendMessage(assistantMsg)

                if let tid = activeTaskId {
                    finishTask(tid, note: "Agent 执行完毕")
                }
            } catch is CancellationError {
                noteTurnCancelled()
                if let tid = activeTaskId {
                    _ = try? data.tasks.transition(taskId: tid, to: "cancelled", note: "任务已取消")
                }
                reload()
            } catch {
                let errorText = SecretRedactor.redact(error.localizedDescription)
                setTurnError(errorText)
                if let tid = activeTaskId {
                    _ = try? data.tasks.transition(taskId: tid, to: "failed", note: errorText)
                }
                let failMsg = ConversationMessage(
                    conversationId: sendingConversationID ?? conversationID ?? "conv",
                    role: "assistant",
                    content: "直连失败：\(errorText)",
                    source: agent.displayName,
                    taskId: activeTaskId
                )
                try? data.conversations.appendMessage(failMsg)
                reload()
                if sendingConversationID == conversationID, messages.last?.content != text { draft = text }
            }
            return
        }

        // selectedAgent == nil: 大脑直接对话与推理模式
        let (resolvedBrain, brainError) = resolveBrainForSend()
        guard let resolvedBrain else {
            error = brainError
            return
        }
        selectedBrain = resolvedBrain
        isSending = true
        error = nil
        errorConversationID = nil
        streaming = ""
        var activeTaskId: String? = nil
        defer {
            isSending = false
            sendingConversationID = nil
            streaming = ""
            reload()
        }
        do {
            if conversationID == nil {
                let conversation = try data.conversations.createConversation(
                    brainId: selectedBrain,
                    title: String(text.prefix(48))
                )
                try? data.kv.set(draftKey, nil)
                conversationID = conversation.id
                data.chatPrefs.currentSessionId = conversation.id
                persistSessionConfig()
            }
            guard let id = conversationID else { return }
            sendingConversationID = id
            draft = ""
            persistDraft()
            let outgoing = text + attachmentContext()
            attachedFiles = []

            let trimmedText = text.trimmingCharacters(in: .whitespacesAndNewlines)
            let lowerText = trimmedText.lowercased()
            let isGreetingOrSmallTalk = lowerText == "在吗" || lowerText == "你好" || lowerText == "在不在" ||
                                        lowerText == "hi" || lowerText == "hello" || lowerText.hasPrefix("你好") ||
                                        lowerText == "在吗？" || lowerText == "在吗?" || lowerText == "你是谁" || lowerText == "你能做什么"

            let isTaskIntent = !isGreetingOrSmallTalk && (
                text.contains("任务") || text.contains("实现") || text.contains("编写") ||
                text.contains("修复") || text.contains("测试") || text.contains("开发") ||
                text.contains("运行") || text.contains("执行") || text.contains("构建") ||
                text.contains("代码") || text.contains("写") || text.contains("改")
            )

            if isTaskIntent {
                let taskTitle = String(text.prefix(32))
                if let task = try? data.tasks.createTask(
                    LocalTask(
                        title: taskTitle,
                        description: text,
                        priority: 0,
                        brainId: selectedBrain
                    )
                ) {
                    activeTaskId = task.taskId
                    _ = try? data.tasks.transition(taskId: task.taskId, to: "working", note: "自然语言发起 Agent 任务")
                    eventLog.append(conversationId: id, kind: "TASK_DISPATCH", detail: "已在本机 SQLite 登记任务 \(task.taskId)")
                }
            }

            let toolRegistry: ToolRegistry
            if isGreetingOrSmallTalk {
                toolRegistry = ChatUnavailableTools()
            } else {
                let targetDevObj = (try? data.agents.listAgents())?.first(where: { $0.deviceId == projectSource.targetId && $0.memberConnectionState == "CONNECTED" }) ??
                                   (try? data.agents.listAgents())?.first(where: { $0.kind == .device && $0.memberConnectionState == "CONNECTED" })

                if let dev = targetDevObj, let hostRaw = dev.baseUrl ?? ((try? data.agents.listAgents())?.first(where: { $0.deviceId == dev.deviceId && $0.baseUrl != nil })?.baseUrl) {
                    let clean = hostRaw.replacingOccurrences(of: "http://", with: "").replacingOccurrences(of: "https://", with: "")
                    let parts = clean.split(separator: ":")
                    let host = String(parts[0])
                    let port = parts.count >= 2 ? (Int(parts[1]) ?? 18743) : 18743

                    let targetDevId = dev.deviceId ?? dev.agentId
                    let projectFolder = (projectSource.targetId == targetDevId || projectSource.providerId == "device") ? (projectSource.path ?? "") : ""
                    let rawFolder = !projectFolder.isEmpty ? projectFolder :
                                    ((dev.deviceFolder?.isEmpty == false) ? dev.deviceFolder! : "")
                    let folder = !rawFolder.isEmpty ? rawFolder : (dev.deviceFolder ?? "")

                    let boundAgentId = (try? data.agents.listAgents())?.first(where: { $0.deviceId == targetDevId && $0.agentId != targetDevId })?.agentId ?? ""
                    let realAgentId = boundAgentId.contains(":") ? String(boundAgentId.split(separator: ":").last!) : boundAgentId

                    toolRegistry = HandCrossDeviceToolRegistry(host: host, port: port, targetDeviceId: targetDevId, agentId: realAgentId, defaultFolder: folder)
                } else {
                    toolRegistry = ChatUnavailableTools()
                }
            }

            let engine = appState.makeBrainEngine(
                conversations: data.conversations,
                tools: toolRegistry,
                eventLog: eventLog,
                approvalGate: DenyApprovalGate()
            )
            let images = collectImageDataUrls()
            for try await event in engine.chat(
                conversationId: providerThreadId(id),
                userText: outgoing,
                brainIdOverride: selectedBrain,
                allowFailover: isGreetingOrSmallTalk,
                taskId: activeTaskId,
                imageDataUrls: images,
                webSearchEnabled: webSearchEnabled
            ) {
                try Task.checkCancellation()
                switch event {
                case .textDelta(let delta): streaming += delta
                case .error(let info): setTurnError(info.message)
                default: break
                }
            }

            if let tid = activeTaskId {
                finishTask(tid, note: "Agent 任务轮次完成")
            }
        } catch is CancellationError {
            noteTurnCancelled()
            if let tid = activeTaskId {
                _ = try? data.tasks.transition(taskId: tid, to: "cancelled", note: "任务已取消")
            }
            reload()
        } catch {
            let errorText = SecretRedactor.redact(error.localizedDescription)
            setTurnError(errorText)
            if let tid = activeTaskId {
                _ = try? data.tasks.transition(taskId: tid, to: "failed", note: errorText)
                let failMsg = ConversationMessage(
                    conversationId: sendingConversationID ?? conversationID ?? "conv",
                    role: "assistant",
                    content: "任务执行失败：\(errorText)",
                    source: "系统",
                    taskId: tid
                )
                try? data.conversations.appendMessage(failMsg)
            }
            reload()
            if sendingConversationID == conversationID, messages.last?.content != text { draft = text }
        }
    }

    public func send(userText: String) async {
        draft = userText
        await send()
    }

    /// 提取本轮所有图片附件为 Data URL 供大脑多模态使用
    private func collectImageDataUrls() -> [String] {
        var urls: [String] = []
        for name in attachedFiles {
            let lower = name.lowercased()
            if lower.hasSuffix(".jpg") || lower.hasSuffix(".jpeg") || lower.hasSuffix(".png") || lower.hasSuffix(".webp") || lower.hasSuffix(".gif") {
                let url = ChatAttachmentStore.url(for: name)
                if let d = try? Data(contentsOf: url), d.count <= 5 * 1024 * 1024 {
                    let mime: String
                    if lower.hasSuffix(".png") { mime = "image/png" }
                    else if lower.hasSuffix(".webp") { mime = "image/webp" }
                    else if lower.hasSuffix(".gif") { mime = "image/gif" }
                    else { mime = "image/jpeg" }
                    urls.append("data:\(mime);base64,\(d.base64EncodedString())")
                }
            }
        }
        return urls
    }

    /// Text attachments are inlined (bounded); binary attachments are
    /// named honestly with file sizes.
    private func attachmentContext() -> String {
        guard !attachedFiles.isEmpty else { return "" }
        var out = "\n\n[附件]"
        for name in attachedFiles {
            let url = ChatAttachmentStore.url(for: name)
            if let d = try? Data(contentsOf: url) {
                if d.count <= 64 * 1024, let text = String(data: d, encoding: .utf8) {
                    out += "\n--- \(name) ---\n\(text)"
                } else {
                    let lower = name.lowercased()
                    let isImg = lower.hasSuffix(".jpg") || lower.hasSuffix(".jpeg") || lower.hasSuffix(".png") || lower.hasSuffix(".webp") || lower.hasSuffix(".gif")
                    let kind = isImg ? "图片" : "二进制文件"
                    out += "\n- \(name)（\(kind)，\(d.count / 1024) KB，已作为多模态图像/任务附件传递）"
                }
            }
        }
        return out
    }
}

// DmMiddleRules 纯规则在 ConversationStore.swift（SPM 纯逻辑目标可测）。

/// 过程折叠行（原常驻任务卡收敛为一行）：「已处理 Ns」+ 状态行内标签，
/// 点开看映射后的步骤。无常驻三按钮（暂停任务 / 任务中心 / 交付成果），
/// 不外露 working / P0 等内部字段；暂停/任务中心走既有独立入口。
/// 成果芯片与底部小图标行走 DmMiddlePresentation.plan（与 Android
/// 同口径），见 TaskDeliverableChip / dmMiddleFooter。
public struct ThoughtFoldView: View {
    public let thought: String
    @State private var expanded = false
    public init(thought: String) { self.thought = thought }
    public var body: some View {
        DisclosureGroup(isExpanded: $expanded) {
            Text(thought)
                .font(.caption)
                .foregroundStyle(.secondary)
                .textSelection(.enabled)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.top, 4)
        } label: {
            Text("已处理 ›")
                .font(.caption)
                .foregroundStyle(.secondary)
        }
        .tint(.secondary)
    }
}

public struct AgentTaskInlineCard: View {
    public let taskId: String
    @ObservedObject private var localData: LocalData = .shared
    public var onNavigateRoute: (String) -> Void
    @State private var expanded = false

    public init(taskId: String, onNavigateRoute: @escaping (String) -> Void) {
        self.taskId = taskId
        self.onNavigateRoute = onNavigateRoute
    }

    public var body: some View {
        let task = (try? localData.tasks.listTasks())?.first(where: { $0.taskId == taskId })
        let now = Int64(Date().timeIntervalSince1970)
        let elapsed = task.map {
            DmMiddleRules.elapsedSeconds(
                createdAt: $0.createdAt, startedAt: $0.startedAt,
                finishedAt: $0.finishedAt, updatedAt: $0.updatedAt,
                now: now, isFinished: $0.finishedAt != nil)
        } ?? 0
        DisclosureGroup(isExpanded: $expanded) {
            VStack(alignment: .leading, spacing: 4) {
                ForEach(Array(stepLabels(task).enumerated()), id: \.offset) { _, step in
                    HStack(spacing: 6) {
                        Image(systemName: "checkmark.circle")
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                        Text(step)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
            }
            .padding(.top, 4)
        } label: {
            HStack(spacing: 8) {
                Text(DmMiddleRules.processLine(elapsedSeconds: elapsed))
                    .font(.caption)
                    .foregroundStyle(.secondary)
                Text(DmMiddleRules.statusLabel(state: task?.state, isPaused: task?.isPaused ?? false))
                    .font(.caption2.bold())
                    .padding(.horizontal, 7)
                    .padding(.vertical, 3)
                    .background(Color.orange.opacity(0.15), in: Capsule())
                    .foregroundStyle(.orange)
                Spacer()
            }
        }
        .tint(.secondary)
    }

    private func stepLabels(_ task: LocalTask?) -> [String] {
        guard let task else { return ["处理中"] }
        let events = (try? localData.tasks.listEvents(taskId: task.taskId)) ?? []
        var labels: [String] = []
        for event in events {
            let label = DmMiddleRules.stepLabel(kind: event.kind, toState: event.toState)
            if labels.last != label { labels.append(label) }
        }
        if labels.isEmpty {
            labels = [DmMiddleRules.statusLabel(state: task.state, isPaused: task.isPaused)]
        }
        return labels
    }
}

/// 交付成果文件芯片：只在确有交付文件时出现在回复末尾，点击进交付成果页。
public struct TaskDeliverableChip: View {
    public let taskId: String
    @ObservedObject private var localData: LocalData = .shared
    public var onNavigateRoute: (String) -> Void

    public init(taskId: String, onNavigateRoute: @escaping (String) -> Void) {
        self.taskId = taskId
        self.onNavigateRoute = onNavigateRoute
    }

    public var body: some View {
        let task = (try? localData.tasks.listTasks())?.first(where: { $0.taskId == taskId })
        Group {
            // 只在 result 本身是单个交付文件时出芯片（不解析正文、
            // 不伪造芯片）；芯片呈现走 plan 同口径的 DmArtifactChipRow，
            // 点按进交付成果页。
            if let name = DmMiddleRules.deliverableFileName(result: task?.result) {
                DmArtifactChipRow(
                    chips: DmMiddlePresentation.artifactChips(fileNames: [name])
                ) { _ in
                    onNavigateRoute("artifacts")
                }
            }
        }
    }
}

private final class ReplySpeaker: NSObject, ObservableObject, AVSpeechSynthesizerDelegate {
    private let synthesizer = AVSpeechSynthesizer()
    @Published var isSpeaking = false

    override init() {
        super.init()
        synthesizer.delegate = self
    }

    func toggle(_ text: String) {
        if synthesizer.isSpeaking {
            synthesizer.stopSpeaking(at: .immediate)
            isSpeaking = false
            return
        }
        let utterance = AVSpeechUtterance(string: text)
        utterance.voice = AVSpeechSynthesisVoice(language: "zh-CN")
        synthesizer.speak(utterance)
        isSpeaking = true
    }

    func speechSynthesizer(
        _ synthesizer: AVSpeechSynthesizer, didFinish utterance: AVSpeechUtterance
    ) {
        DispatchQueue.main.async { self.isSpeaking = false }
    }

    func speechSynthesizer(
        _ synthesizer: AVSpeechSynthesizer, didCancel utterance: AVSpeechUtterance
    ) {
        DispatchQueue.main.async { self.isSpeaking = false }
    }
}

/// Claude 极简风格对话首页（严格遵循设计冻结要求：顶部圆按钮、中部 ∞ 品牌字标与问候、底部悬浮胶囊输入栏，无底部 Tab Bar、无功能宫格、无首页统计卡片）
public struct LocalChatHomeView: View {
    @ObservedObject public var appState: AppState
    @ObservedObject public var model: LocalChatModel
    public var onOpenDrawer: () -> Void
    public var onSelectRoute: (String) -> Void

    @State private var greetingDismissed = false
    @StateObject private var replySpeaker = ReplySpeaker()
    @State private var query = ""
    @State private var pendingDeleteConversations: [Conversation] = []
    @FocusState private var inputFocused: Bool

    public init(
        appState: AppState,
        model: LocalChatModel,
        onOpenDrawer: @escaping () -> Void = {},
        onSelectRoute: @escaping (String) -> Void = { _ in }
    ) {
        self.appState = appState
        self.model = model
        self.onOpenDrawer = onOpenDrawer
        self.onSelectRoute = onSelectRoute
    }

    public init(model: LocalChatModel) {
        self.appState = model.appState
        self.model = model
        self.onOpenDrawer = {}
        self.onSelectRoute = { _ in }
    }

    public static func filterConversations(_ conversations: [Conversation], query: String) -> [Conversation] {
        let q = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !q.isEmpty else { return conversations }
        return conversations.filter { conv in
            conv.title.localizedCaseInsensitiveContains(q)
                || conv.id.localizedCaseInsensitiveContains(q)
                || (conv.brainId?.localizedCaseInsensitiveContains(q) ?? false)
        }
    }

    private var filteredHistory: [Conversation] {
        Self.filterConversations(model.history, query: query)
    }

    public var body: some View {
        VStack(spacing: 0) {
            // 顶部极简按钮栏（左：四父级抽屉按钮；右：搜索会话 / 删除会话 / 新对话）
            HStack(spacing: 8) {
                Button(action: onOpenDrawer) {
                    Image(systemName: "line.3.horizontal")
                        .font(.system(size: 18, weight: .medium))
                        .foregroundStyle(Color(red: 0.16, green: 0.15, blue: 0.14))
                        .frame(width: 44, height: 44)
                        .background(Color.white, in: Circle())
                        .overlay(Circle().stroke(Color(red: 0.87, green: 0.86, blue: 0.84), lineWidth: 1))
                }
                .accessibilityIdentifier("navigation.menu")
                .accessibilityLabel("打开导航")

                Spacer()

                Button {
                    model.showHistory = true
                } label: {
                    Image(systemName: "magnifyingglass")
                        .font(.system(size: 16, weight: .medium))
                        .foregroundStyle(Color(red: 0.16, green: 0.15, blue: 0.14))
                        .frame(width: 38, height: 38)
                        .background(Color.white, in: Circle())
                        .overlay(Circle().stroke(Color(red: 0.87, green: 0.86, blue: 0.84), lineWidth: 1))
                }
                .accessibilityLabel("搜索会话")

                if model.conversationID != nil {
                    Button {
                        if let convId = model.conversationID, let conv = model.history.first(where: { $0.id == convId }) {
                            pendingDeleteConversations = [conv]
                        } else {
                            model.newConversation()
                        }
                    } label: {
                        Image(systemName: "trash")
                            .font(.system(size: 15, weight: .medium))
                            .foregroundStyle(Color.red.opacity(0.8))
                            .frame(width: 38, height: 38)
                            .background(Color.white, in: Circle())
                            .overlay(Circle().stroke(Color(red: 0.87, green: 0.86, blue: 0.84), lineWidth: 1))
                    }
                    .accessibilityLabel("删除当前会话")
                }

                Button {
                    model.newConversation()
                } label: {
                    Image(systemName: "square.and.pencil")
                        .font(.system(size: 16, weight: .medium))
                        .foregroundStyle(Color(red: 0.16, green: 0.15, blue: 0.14))
                        .frame(width: 38, height: 38)
                        .background(Color.white, in: Circle())
                        .overlay(Circle().stroke(Color(red: 0.87, green: 0.86, blue: 0.84), lineWidth: 1))
                }
                .accessibilityIdentifier("chat.newConversation")
                .accessibilityLabel("新对话")
            }
            .padding(.horizontal, 16)
            .padding(.top, 10)
            .padding(.bottom, 8)

            // 主体消息流或 Claude 风格极简留白问候区
            // 对话组件收敛：列表脚手架与频道页共用 DialogMessageListView
            // （消息数变化滚到最后一条、点内容区收键盘，口径不变）。
            DialogMessageListView(
                spacing: 16,
                horizontalPadding: 20,
                bottomPadding: 16,
                scrollTrigger: model.visibleMessages.count,
                scrollTargetID: model.visibleMessages.last?.id,
                onTapContent: { inputFocused = false }
            ) {
                        if model.visibleMessages.isEmpty && !(model.isSending && model.sendingConversationID == model.conversationID) && !greetingDismissed {
                            Spacer(minLength: 88)
                            VStack(spacing: 14) {
                                Text("∞")
                                    .font(.system(size: 52, weight: .medium))
                                    .foregroundStyle(Color(red: 123 / 255.0, green: 92 / 255.0, blue: 1.0))

                                Text("今天想做什么？")
                                    .font(.system(size: 27, weight: .regular, design: .serif))
                                    .foregroundStyle(Color(red: 0.16, green: 0.15, blue: 0.14))

                                VStack(spacing: 8) {
                                    HStack(spacing: 8) {
                                        suggestion("开发一个 App", icon: "sparkles", fillPrefix: "开发一个 App：")
                                        suggestion("导入项目并交付", icon: "folder", fillPrefix: "导入项目并交付：")
                                    }
                                    HStack(spacing: 8) {
                                        suggestion("组织多 Agent 团队", icon: "person.2", fillPrefix: "组织多 Agent 团队：")
                                        suggestion("自动化任务", icon: "bolt.horizontal", fillPrefix: "自动化任务：")
                                    }
                                }
                                .padding(.top, 8)
                            }
                            .frame(maxWidth: .infinity)
                            .padding(.vertical, 32)
                        } else {
                            ForEach(model.visibleMessages) { message in
                                VStack(alignment: message.role == "user" ? .trailing : .leading, spacing: 6) {
                                    HStack {
                                        if message.role == "user" { Spacer() }
                                        Text(messageSenderName(message))
                                            .font(.system(size: 12, weight: .medium))
                                            .foregroundStyle(.secondary)
                                        if message.role != "user" { Spacer() }
                                    }
                                    if message.role != "user", let tid = message.taskId,
                                       DmMiddleRules.isProcessAnchor(message, in: model.visibleMessages) {
                                        AgentTaskInlineCard(taskId: tid, onNavigateRoute: onSelectRoute)
                                    }
                                    if message.role != "user",
                                       !message.thought.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                                        ThoughtFoldView(thought: message.thought)
                                    }
                                    // 结论正文直露：助手回复不再套气泡卡，用户消息保留原气泡。
                                    Text(message.content)
                                        .font(.system(size: 15))
                                        .lineSpacing(4)
                                        .foregroundStyle(Color(red: 0.16, green: 0.15, blue: 0.14))
                                        .textSelection(.enabled)
                                        .padding(.horizontal, message.role == "user" ? 14 : 0)
                                        .padding(.vertical, message.role == "user" ? 11 : 2)
                                        .background(
                                            message.role == "user"
                                                ? Color(red: 0.93, green: 0.92, blue: 0.89)
                                                : Color.clear
                                        )
                                        .clipShape(RoundedRectangle(cornerRadius: 16))
                                        .overlay(
                                            RoundedRectangle(cornerRadius: 16)
                                                .stroke(
                                                    message.role == "user"
                                                        ? Color(red: 0.89, green: 0.88, blue: 0.85)
                                                        : Color.clear,
                                                    lineWidth: 1)
                                        )

                                    if message.role != "user", let tid = message.taskId,
                                       DmMiddleRules.isProcessAnchor(message, in: model.visibleMessages) {
                                        TaskDeliverableChip(taskId: tid, onNavigateRoute: onSelectRoute)
                                    }
                                    if message.role != "user" {
                                        dmMiddleFooter(message)
                                    }
                                }
                                .frame(maxWidth: .infinity, alignment: message.role == "user" ? .trailing : .leading)
                                .id(message.id)
                            }
                        }

            } trailing: {
                if model.isSending && model.sendingConversationID == model.conversationID {
                    VStack(alignment: .leading, spacing: 6) {
                        if !model.streamingThought.isEmpty {
                            ThoughtFoldView(thought: model.streamingThought)
                        }
                        HStack(spacing: 8) {
                            ProgressView()
                            Text(model.streaming.isEmpty ? "正在等待模型回复…" : model.streaming)
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        }
                    }
                    .padding(.vertical, 8)
                }

                if let err = model.error,
                   model.errorConversationID == nil || model.errorConversationID == model.conversationID {
                    HStack(alignment: .top, spacing: 8) {
                        Image(systemName: "exclamationmark.triangle.fill")
                            .foregroundStyle(.orange)
                        Text(err)
                            .font(.footnote)
                            .foregroundStyle(.primary)
                        Spacer()
                    }
                    .padding(12)
                    .background(Color.orange.opacity(0.12), in: RoundedRectangle(cornerRadius: 12))
                }
            }
            .scrollDismissesKeyboard(.interactively)

            // Codex 参考输入框：来源选择器在上，输入框随键盘上移
            ChatComposerBar(model: model, focused: $inputFocused, onSelectRoute: onSelectRoute)
        }
        .background(Color(red: 0.98, green: 0.976, blue: 0.968).ignoresSafeArea())
        .onAppear { model.consumePendingProjectBindIfNeeded() }
        .onChange(of: model.isSending) { _, sending in
            // Sending must never (re)raise the keyboard: reply
            // state rebuilds can restore focus in SwiftUI.
            if sending { inputFocused = false }
        }
        .sheet(isPresented: $model.showHistory) {
            NavigationStack {
                List {
                    Section {
                        HStack(spacing: 8) {
                            Image(systemName: "magnifyingglass")
                                .foregroundStyle(.secondary)
                            TextField("搜索会话名、模型或 ID...", text: $query)
                                .textInputAutocapitalization(.never)
                                .autocorrectionDisabled()
                                .submitLabel(.search)
                                .accessibilityIdentifier("history.searchField")
                            if !query.isEmpty {
                                Button {
                                    query = ""
                                } label: {
                                    Image(systemName: "xmark.circle.fill")
                                        .foregroundStyle(.secondary)
                                }
                                .buttonStyle(.plain)
                                .accessibilityLabel("清空搜索")
                            }
                        }
                    }
                    Section {
                        Button("新建对话") {
                            model.newConversation()
                            model.showHistory = false
                        }
                    }
                    Section {
                        if filteredHistory.isEmpty {
                            Text(query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                                 ? "暂无保存的本地会话"
                                 : "未找到匹配的会话")
                                .foregroundStyle(.secondary)
                        } else {
                            ForEach(filteredHistory) { conv in
                                HStack {
                                    Button {
                                        model.open(conv)
                                    } label: {
                                        VStack(alignment: .leading, spacing: 4) {
                                            Text(conv.title.isEmpty ? conv.id : conv.title)
                                                .font(.headline)
                                                .foregroundStyle(.primary)
                                            Text("模型：\(conv.brainId ?? "未指定")")
                                                .font(.caption)
                                                .foregroundStyle(.secondary)
                                        }
                                    }
                                    Spacer()
                                    Button {
                                        pendingDeleteConversations = [conv]
                                    } label: {
                                        Image(systemName: "trash")
                                            .font(.system(size: 14))
                                            .foregroundStyle(Color.red.opacity(0.8))
                                    }
                                    .buttonStyle(.plain)
                                    .accessibilityLabel("删除会话")
                                }
                                .swipeActions(edge: .trailing, allowsFullSwipe: true) {
                                    Button(role: .destructive) {
                                        pendingDeleteConversations = [conv]
                                    } label: {
                                        Label("删除", systemImage: "trash")
                                    }
                                }
                                .contextMenu {
                                    Button(role: .destructive) {
                                        model.clearConversationRecords(conv)
                                    } label: {
                                        Label("清空记录", systemImage: "eraser")
                                    }
                                    Button(role: .destructive) {
                                        pendingDeleteConversations = [conv]
                                    } label: {
                                        Label("删除会话", systemImage: "trash")
                                    }
                                    Button {
                                        model.forkConversation(conv)
                                    } label: {
                                        Label("分叉会话", systemImage: "arrow.triangle.branch")
                                    }
                                }
                            }
                             .onDelete { offsets in
                                 pendingDeleteConversations = offsets.compactMap {
                                     $0 < filteredHistory.count ? filteredHistory[$0] : nil
                                 }
                             }
                        }
                    } header: { Text("历史会话").textCase(nil) }
                }
                .navigationTitle("会话")
                .toolbar {
                    Button("完成") { model.showHistory = false }
                }
                 .onDisappear { query = "" }
                 .confirmationDialog("删除会话", isPresented: Binding(get: { !pendingDeleteConversations.isEmpty }, set: { if !$0 { pendingDeleteConversations = [] } })) {
                     Button("删除", role: .destructive) {
                         pendingDeleteConversations.forEach { model.deleteConversation($0) }
                         pendingDeleteConversations = []
                     }
                     Button("取消", role: .cancel) { pendingDeleteConversations = [] }
                 } message: {
                     Text("确定删除选中的 \(pendingDeleteConversations.count) 个会话吗？全部消息记录都会删除，无法恢复。")
                 }
            }
        }
    }

    /// 回复尾部：正文提及的交付文件芯片（muse4 GPT 呈现 fileChips，
    /// 与 TaskDeliverableChip 按任务 result 出的芯片同名去重）+
    /// 底部小图标行（DmMiddlePresentation.plan + DmBottomActionRow，
    /// 与 Android 同序同义），只放已真实支持的复制/朗读/分享；
    /// 反馈与更多暂无后端支持，不显示、不做假按钮。
    @ViewBuilder
    private func dmMiddleFooter(_ message: ConversationMessage) -> some View {
        let deliverableName = message.taskId.flatMap { taskId in
            (try? LocalData.shared.tasks.listTasks())?
                .first(where: { $0.taskId == taskId })
                .flatMap { DmMiddleRules.deliverableFileName(result: $0.result) }
        }
        let contentChips = DmMiddlePresentation.fileChips(in: message.content)
            .filter { $0.lowercased() != deliverableName?.lowercased() }
        if !contentChips.isEmpty {
            DmArtifactChipRow(
                chips: DmMiddlePresentation.artifactChips(fileNames: contentChips)
            ) { _ in
                onSelectRoute("artifacts")
            }
        }
        let plan = DmMiddlePresentation.plan(
            elapsedSeconds: 0,
            stepCount: message.toolCalls.count,
            rawState: nil,
            artifactFileNames: [],
            supportedActions: [.copy, .readAloud, .share]
        )
        DmBottomActionRow(actions: plan.bottomActions) { action in
            switch action {
            case .copy:
                UIPasteboard.general.string = message.content
            case .readAloud:
                replySpeaker.toggle(message.content)
            case .share:
                shareMessage(message.content)
            case .feedback, .more:
                break
            }
        }
    }

    private func shareMessage(_ text: String) {
        let activity = UIActivityViewController(activityItems: [text], applicationActivities: nil)
        let scene = UIApplication.shared.connectedScenes
            .compactMap { $0 as? UIWindowScene }
            .first
        scene?.keyWindow?.rootViewController?.present(activity, animated: true)
    }

    @ViewBuilder
    private func suggestion(_ title: String, icon: String, route: String? = nil, fillPrefix: String? = nil) -> some View {
        Button {
            if let fillPrefix {
                model.draft = fillPrefix
                inputFocused = true
            } else if let route {
                onSelectRoute(route)
            } else {
                model.draft = "\(title)："
                inputFocused = true
            }
        } label: {
            HStack(spacing: 6) {
                Image(systemName: icon)
                    .font(.caption)
                Text(title)
                    .font(.caption)
            }
            .foregroundStyle(Color(red: 0.25, green: 0.24, blue: 0.22))
            .padding(.horizontal, 12)
            .padding(.vertical, 8)
            .background(Color.white, in: Capsule())
            .overlay(Capsule().stroke(Color(red: 0.88, green: 0.87, blue: 0.85), lineWidth: 1))
        }
    }

    private func messageSenderName(_ message: ConversationMessage) -> String {
        if message.role == "user" { return "你" }
        if message.source == "codex_control" { return "系统" }
        if message.source.hasPrefix("brain:") {
            let bid = String(message.source.dropFirst(6))
            if let cfg = model.appState.compositeBrainConfigStore.getConfig(brainId: bid) {
                return cfg.label
            }
            return bid
        }
        if !message.source.isEmpty && message.source != "assistant" && message.source != "user" && !message.source.hasPrefix("tool") {
            return message.source
        }
        if let ag = model.selectedAgent {
            return ag.displayName
        }
        if let cfg = model.appState.compositeBrainConfigStore.getConfig(brainId: model.selectedBrain) {
            return cfg.label
        }
        return "Assistant"
    }
}

public struct LocalWorkbenchView: View {
    public enum Section: String, CaseIterable, Equatable {
        case projects
        case agents
        case console
    }

    public let section: Section
    @ObservedObject public var data: LocalData = .shared

    public init(section: Section) {
        self.section = section
    }

    private var projectsList: [ProjectWithHomes] { (try? data.projects.listProjects()) ?? [] }
    private var agentsList: [AgentRecord] { (try? data.agents.listAgents()) ?? [] }
    private var eventsList: [EngineEvent] { data.eventLog.listEvents() }

    public var body: some View {
        List {
            switch section {
            case .projects:
                if projectsList.isEmpty {
                    Text("暂无本地项目").foregroundStyle(.secondary)
                } else {
                    ForEach(projectsList) { item in
                        DisclosureGroup(item.project.name) {
                            ForEach(item.homes) { loc in
                                Text("\(loc.hostId): \(loc.workspacePath) (\(loc.availability))")
                                    .font(.caption)
                                    .textSelection(.enabled)
                            }
                        }
                    }
                }
            case .agents:
                if agentsList.isEmpty {
                    Text("暂无已登记 Agent").foregroundStyle(.secondary)
                } else {
                    ForEach(agentsList) { agent in
                        VStack(alignment: .leading, spacing: 4) {
                            Text(agent.displayName).font(.headline)
                            Text("\(agent.kind.rawValue) · \(agent.memberConnectionState)").font(.caption).foregroundStyle(.secondary)
                        }
                    }
                }
            case .console:
                if eventsList.isEmpty {
                    Text("当前进程暂无模型事件").foregroundStyle(.secondary)
                } else {
                    ForEach(eventsList) { ev in
                        VStack(alignment: .leading, spacing: 4) {
                            Text("[#\(ev.seq)] \(ev.kind)").font(.caption.bold())
                            Text(ev.detail).font(.caption2).foregroundStyle(.secondary)
                        }
                    }
                }
            }
        }
        .navigationTitle(section == .projects ? "项目" : (section == .agents ? "团队（Agent / 成员）" : "控制台事件"))
    }
}

// MARK: - Project sources (extensible registry, P0)
//
// Sources are NOT a fixed enum: each is a `ProjectSourceProvider`
// registered in `ProjectSourceRegistry`. Built-ins cover 本机 / 局域网
// 电脑 / NAT·远程设备 / VPS / 网盘 / GitHub; new kinds (WebDAV, SSH,
// GitLab, 自建服务 …) register a provider — or the user adds a custom
// source in the picker — without touching the composer, the binding
// format or session restore. A binding stores only `providerId` +
// target ids, so unknown providers restore as "不可用" rather than
// crash. Selecting a source never grants command execution.

public enum ProjectSourceStatus: Equatable, Sendable {
    case ready
    case needsAuth(String)
    case offline(String)
    case unsupported(String)

    public var text: String {
        switch self {
        case .ready: return "可用"
        case .needsAuth(let m), .offline(let m), .unsupported(let m): return m
        }
    }
    public var isReady: Bool { if case .ready = self { return true } else { return false } }
}

public struct ProjectSourceTarget: Identifiable, Equatable, Sendable {
    public var id: String
    public var title: String
    public var subtitle: String
    public var path: String?
    public init(id: String, title: String, subtitle: String = "", path: String? = nil) {
        self.id = id; self.title = title; self.subtitle = subtitle; self.path = path
    }
}

@MainActor
public protocol ProjectSourceProvider {
    var id: String { get }
    var title: String { get }
    var icon: String { get }
    /// Real connection / authorisation state.
    func status(data: LocalData) -> ProjectSourceStatus
    /// Devices / accounts / projects the user can choose (step 3-4).
    func targets(data: LocalData) -> [ProjectSourceTarget]
    /// Whether choosing this source can ever enable command execution.
    var canExecute: Bool { get }
}

/// Device-backed sources (LAN / NAT / VPS): targets are paired device
/// agents from the agent registry, filtered by an access predicate.
public struct DeviceProjectSource: ProjectSourceProvider {
    public let id: String
    public let title: String
    public let icon: String
    public let matches: @Sendable (AgentRecord) -> Bool
    public var canExecute: Bool { true }

    public func targets(data: LocalData) -> [ProjectSourceTarget] {
        let agents = ((try? data.agents.listAgents()) ?? []).filter { $0.kind == .device && $0.enabled && matches($0) }
        return agents.map {
            ProjectSourceTarget(id: $0.agentId, title: $0.displayName,
                                subtitle: $0.memberConnectionState == "CONNECTED" ? "在线" : "离线 / 未连接",
                                path: $0.deviceFolder)
        }
    }

    public func status(data: LocalData) -> ProjectSourceStatus {
        targets(data: data).isEmpty ? .needsAuth("尚未配对设备：到 控制 › 设备 添加并配对") : .ready
    }
}

public struct LocalProjectSource: ProjectSourceProvider {
    public let id = "local"
    public let title = "本机"
    public let icon = "iphone"
    public var canExecute: Bool { false }
    public func status(data: LocalData) -> ProjectSourceStatus { .ready }
    public func targets(data: LocalData) -> [ProjectSourceTarget] {
        var out = [ProjectSourceTarget(id: "sandbox", title: "App 沙盒", subtitle: "iPhone 本机文件（只读对话）", path: "/")]
        for p in (try? data.projects.listProjects()) ?? [] {
            out.append(ProjectSourceTarget(id: p.project.projectId, title: p.project.name,
                                           subtitle: p.activeHome?.workspacePath ?? "未设置位置",
                                           path: p.activeHome?.workspacePath))
        }
        return out
    }
}

/// Account-backed sources whose authorisation flow is not on iOS yet.
public struct PendingAccountSource: ProjectSourceProvider {
    public let id: String
    public let title: String
    public let icon: String
    public let reason: String
    public var canExecute: Bool { false }
    public func status(data: LocalData) -> ProjectSourceStatus { .unsupported(reason) }
    public func targets(data: LocalData) -> [ProjectSourceTarget] { [] }
}

/// A user-added source (e.g. WebDAV / SSH / 自建 Git) — stored in kv,
/// shown honestly as "未接入" until a provider for its scheme exists.
public struct CustomSourceRecord: Codable, Equatable, Identifiable, Sendable {
    public var id: String
    public var title: String
    public var endpoint: String
}

public struct CustomProjectSource: ProjectSourceProvider {
    public let record: CustomSourceRecord
    public var id: String { record.id }
    public var title: String { record.title }
    public var icon: String { "link" }
    public var canExecute: Bool { false }
    public func status(data: LocalData) -> ProjectSourceStatus {
        .unsupported("自定义来源：已保存地址，暂无对应接入模块")
    }
    public func targets(data: LocalData) -> [ProjectSourceTarget] {
        [ProjectSourceTarget(id: record.id, title: record.title, subtitle: record.endpoint, path: record.endpoint)]
    }
}

public struct ProjectSourceDescriptor: Identifiable, Equatable, Sendable {
    public let id: String
    public let title: String
    public let available: Bool
    public let note: String

    public init(id: String, title: String, available: Bool, note: String) {
        self.id = id
        self.title = title
        self.available = available
        self.note = note
    }
}

@MainActor
public final class ProjectSourceRegistry {
    public static let shared = ProjectSourceRegistry()
    private var builtIns: [ProjectSourceProvider] = []
    private let customKey = "chat.customProjectSources"

    /// 双端共用项目来源类型注册表（与 Android ProjectSourceRegistry 6 项 ID 严格对齐，支持动态扩展）
    public private(set) var sharedSources: [ProjectSourceDescriptor] = [
        ProjectSourceDescriptor(
            id: "local_folder",
            title: "本机文件夹",
            available: true,
            note: "本机或同步/挂载到本机的文件夹都是文件夹"
        ),
        ProjectSourceDescriptor(
            id: "device_folder",
            title: "远程设备上的文件夹",
            available: true,
            note: "已配对设备上经 Hand 授权的文件夹"
        ),
        ProjectSourceDescriptor(
            id: "git_host",
            title: "git 仓库地址",
            available: true,
            note: "登记地址、经该站 API 读；厂商可扩展，不写死 GitHub/GitLab/Gitee 名单"
        ),
        ProjectSourceDescriptor(
            id: "drive_sync",
            title: "网盘同步文件夹",
            available: true,
            note: "同步到本机/设备后按文件夹处理，不单列入口"
        ),
        ProjectSourceDescriptor(
            id: "nas_mount",
            title: "NAS 挂载文件夹",
            available: true,
            note: "挂在某台设备上按设备文件夹处理，不单列入口"
        ),
        ProjectSourceDescriptor(
            id: "custom",
            title: "自定义来源",
            available: false,
            note: "自定义来源待开发（注册表预留扩展位，新增来源只加注册项、不改流程）"
        )
    ]

    public func sources() -> [ProjectSourceDescriptor] {
        sharedSources
    }

    @discardableResult
    public func registerSource(_ source: ProjectSourceDescriptor) -> Bool {
        if sharedSources.contains(where: { $0.id == source.id }) { return false }
        sharedSources.append(source)
        return true
    }

    public func findSource(_ id: String) -> ProjectSourceDescriptor? {
        sharedSources.first { $0.id == id }
    }

    public init() {
        builtIns = [
            LocalProjectSource(),
            DeviceProjectSource(id: "lan", title: "局域网电脑", icon: "desktopcomputer",
                                matches: { ($0.baseUrl ?? "").contains("192.168.") || ($0.baseUrl ?? "").contains(".local") || $0.baseUrl == nil }),
            DeviceProjectSource(id: "remote", title: "NAT / 远程设备", icon: "network",
                                matches: { $0.access == .connector || $0.access == .webhook }),
            DeviceProjectSource(id: "vps", title: "VPS", icon: "server.rack",
                                matches: { $0.access == .cli || $0.access == .api }),
            PendingAccountSource(id: "clouddrive", title: "网盘", icon: "externaldrive.badge.icloud",
                                 reason: "网盘授权尚未在 iOS 接入"),
            PendingAccountSource(id: "github", title: "GitHub", icon: "chevron.left.forwardslash.chevron.right",
                                 reason: "GitHub 授权尚未在 iOS 接入"),
        ]
    }

    /// Register an additional provider (new source kinds plug in here).
    public func register(_ provider: ProjectSourceProvider) {
        builtIns.removeAll { $0.id == provider.id }
        builtIns.append(provider)
    }

    public func customRecords(data: LocalData) -> [CustomSourceRecord] {
        (try? data.kv.getJSON(customKey, as: [CustomSourceRecord].self)) ?? nil ?? []
    }

    public func addCustom(title: String, endpoint: String, data: LocalData) {
        var list = customRecords(data: data)
        list.append(CustomSourceRecord(id: "custom-\(UUID().uuidString.prefix(8))", title: title, endpoint: endpoint))
        try? data.kv.setJSON(customKey, list)
    }

    public func removeCustom(id: String, data: LocalData) {
        try? data.kv.setJSON(customKey, customRecords(data: data).filter { $0.id != id })
    }

    public func all(data: LocalData) -> [ProjectSourceProvider] {
        builtIns + customRecords(data: data).map { CustomProjectSource(record: $0) }
    }

    public func provider(id: String, data: LocalData) -> ProjectSourceProvider? {
        let mappedId: String
        switch id {
        case "local_folder", "drive_sync": mappedId = "local"
        case "device_folder", "nas_mount": mappedId = "lan"
        case "git_host": mappedId = "github"
        default: mappedId = id
        }
        return all(data: data).first { $0.id == mappedId }
    }
}

public struct ProjectSourceBinding: Codable, Equatable, Sendable {
    public var providerId: String
    public var targetId: String?
    public var targetTitle: String?
    public var path: String?

    public static let localDefault = ProjectSourceBinding(providerId: "local", targetId: "sandbox", targetTitle: "App 沙盒", path: "/")

    public var chipLabel: String { targetTitle ?? providerId }
}

public enum ChatPermissionMode: String, Codable, CaseIterable, Identifiable, Sendable {
    case readOnly, askEveryTime, autoInWorkspace
    public var id: String { rawValue }
    public var title: String {
        switch self {
        case .readOnly: return "只读对话"
        case .askEveryTime: return "每次审批"
        case .autoInWorkspace: return "工作区内自动"
        }
    }
}

public struct ChatSessionConfig: Codable, Equatable, Sendable {
    public var source: ProjectSourceBinding
    public var permission: ChatPermissionMode
    public var brainId: String?
    public var agentId: String?

    public init(
        source: ProjectSourceBinding,
        permission: ChatPermissionMode,
        brainId: String? = nil,
        agentId: String? = nil
    ) {
        self.source = source
        self.permission = permission
        self.brainId = brainId
        self.agentId = agentId
    }
}

public enum ChatAttachmentStore {
    public static var dir: URL {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        let d = base.appendingPathComponent("chat-attachments", isDirectory: true)
        try? FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        return d
    }
    public static func url(for name: String) -> URL { dir.appendingPathComponent(name) }
    @discardableResult
    public static func save(_ data: Data, name: String) -> String {
        let safe = name.replacingOccurrences(of: "/", with: "_")
        try? data.write(to: url(for: safe))
        return safe
    }
}

// MARK: - Codex-style composer (P0)


/// 聊天项目显示口径（2026-11-22 双端统一，对齐 GPT/Claude 项目
/// 模式）：聊天只认项目——chip 与选择器都按「提供方 · 项目名」
/// 显示，提供方取项目当前家的位置种类（本机 / 设备名 / Git 托管名）。
public enum ChatProjectDisplay {
    /// 经本机来源绑到某个项目时返回该项目；沙盒与设备来源返回 nil。
    public static func boundProject(for binding: ProjectSourceBinding, data: LocalData) -> ProjectWithHomes? {
        guard binding.providerId == "local", let tid = binding.targetId, tid != "sandbox" else { return nil }
        return (try? data.projects.listProjects())?.first { $0.project.projectId == tid }
    }

    public static func providerTitle(for home: ProjectLocation?, data: LocalData) -> String {
        switch home?.homeKind {
        case "LOCAL": return "本机"
        case "GITHUB": return "GitHub"
        case "GITLAB": return "GitLab"
        case "GITEE": return "Gitee"
        case "DEVICE":
            if home?.hostId == "iphone-local" { return "本机" }
            if let hostId = home?.hostId,
               let agent = (try? data.agents.listAgents())?.first(where: { $0.deviceId == hostId }) {
                return agent.displayName
            }
            return "设备"
        default: return "本机"
        }
    }

    public static func icon(for home: ProjectLocation?) -> String {
        switch home?.homeKind {
        case "LOCAL": return "iphone"
        case "DEVICE": return home?.hostId == "iphone-local" ? "iphone" : "desktopcomputer"
        case "GITHUB", "GITLAB", "GITEE": return "chevron.left.forwardslash.chevron.right"
        default: return "folder"
        }
    }

    public static func homeLabel(for project: ProjectWithHomes, data: LocalData) -> String {
        guard let home = project.activeHome else { return "未指定家" }
        return "\(providerTitle(for: home, data: data)) · \(home.workspacePath)"
    }
}

public struct ProjectSourceChip: View {
    @ObservedObject var model: LocalChatModel
    @State private var showPicker = false

    private var display: (icon: String, text: String) {
        if let project = ChatProjectDisplay.boundProject(for: model.projectSource, data: model.data) {
            let home = project.activeHome
            return (ChatProjectDisplay.icon(for: home),
                    "\(ChatProjectDisplay.providerTitle(for: home, data: model.data)) · \(project.project.name)")
        }
        let provider = ProjectSourceRegistry.shared.provider(id: model.projectSource.providerId, data: model.data)
        return (provider?.icon ?? "questionmark.folder",
                provider.map { "\($0.title) · \(model.projectSource.chipLabel)" } ?? "来源不可用")
    }

    public var body: some View {
        let display = display
        Button { showPicker = true } label: {
            HStack(spacing: 5) {
                Image(systemName: display.icon)
                Text(display.text)
                    .lineLimit(1)
                Image(systemName: "chevron.down").font(.system(size: 10, weight: .semibold))
            }
            .font(.system(size: 13, weight: .medium))
            .foregroundStyle(Color(red: 0.30, green: 0.29, blue: 0.27))
            .padding(.horizontal, 10)
            .padding(.vertical, 6)
            .background(Color.white.opacity(0.9), in: Capsule())
            .overlay(Capsule().stroke(Color(red: 0.89, green: 0.88, blue: 0.86), lineWidth: 1))
        }
        .accessibilityIdentifier("chat.projectSource")
        .sheet(isPresented: $showPicker) {
            ProjectPickerSheet(model: model)
                .presentationDetents([.medium, .large])
                .presentationDragIndicator(.visible)
        }
    }
}

/// 聊天选项目（2026-11-22 双端统一，对齐 GPT/Claude 项目模式）：
/// 聊天层只选项目——沙盒（无项目）+ 已建项目名单 + 新建项目入口。
/// 来源（本机 / 设备 / git）只在新建项目时选：「新建项目」在单内
/// 进来源步（与项目页「打开文件夹」对话框同三项同文案），git
/// 一项当场登记、建好自动绑到当前对话；本机 / 远程两项与项目页
/// 同去向（文件页 / 设备页）。
public struct ProjectPickerSheet: View {
    @ObservedObject var model: LocalChatModel
    @Environment(\.dismiss) private var dismiss

    private var projects: [ProjectWithHomes] {
        (try? model.data.projects.listProjects()) ?? []
    }

    private var isSandbox: Bool {
        model.projectSource.providerId == "local"
            && (model.projectSource.targetId ?? "sandbox") == "sandbox"
    }

    private func isCurrent(_ project: ProjectWithHomes) -> Bool {
        model.projectSource.providerId == "local"
            && model.projectSource.targetId == project.project.projectId
    }

    public var body: some View {
        NavigationStack {
            VStack(spacing: 0) {
                // 顶部说明与安卓卡片对话框同文案（2026-11-22 顶部文字双端统一）。
                Text(projects.isEmpty
                    ? "还没有建好的项目。先聊也行，建好后自动切过去。"
                    : "选一个项目作为当前对话的项目。")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 20)
                    .padding(.vertical, 10)
                List {
                Section {
                    Button {
                        model.clearPendingProjectBind()
                        model.projectSource = .localDefault
                        model.permissionMode = .readOnly
                        model.persistSessionConfig()
                        dismiss()
                    } label: {
                        HStack {
                            Image(systemName: "iphone").frame(width: 24)
                            VStack(alignment: .leading, spacing: 2) {
                                Text("App 沙盒（无项目）").foregroundStyle(.primary)
                                Text("本机 · 只读对话").font(.caption).foregroundStyle(.secondary)
                            }
                            Spacer()
                            if isSandbox {
                                Image(systemName: "checkmark").foregroundStyle(.blue)
                            }
                        }
                    }
                    ForEach(projects) { project in
                        Button {
                            model.clearPendingProjectBind()
                            model.projectSource = ProjectSourceBinding(
                                providerId: "local", targetId: project.project.projectId,
                                targetTitle: project.project.name,
                                path: project.activeHome?.workspacePath)
                            model.permissionMode = .readOnly
                            model.persistSessionConfig()
                            dismiss()
                        } label: {
                            HStack {
                                Image(systemName: ChatProjectDisplay.icon(for: project.activeHome)).frame(width: 24)
                                VStack(alignment: .leading, spacing: 2) {
                                    Text(project.project.name).foregroundStyle(.primary)
                                    Text(ChatProjectDisplay.homeLabel(for: project, data: model.data))
                                        .font(.caption).foregroundStyle(.secondary)
                                }
                                Spacer()
                                if isCurrent(project) {
                                    Image(systemName: "checkmark").foregroundStyle(.blue)
                                }
                            }
                        }
                    }
                }
                Section {
                    NavigationLink {
                        ProjectSourceStepView(model: model)
                    } label: {
                        HStack {
                            Image(systemName: "plus").frame(width: 24).foregroundStyle(.blue)
                            Text("新建项目").foregroundStyle(.blue)
                        }
                    }
                }
                }
            }
            .navigationTitle("选择项目")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() } } }
        }
    }
}

/// 新建项目·选来源（与项目页「打开文件夹」对话框同三项同文案）：
/// 来源只在新建项目时选。本机 / 远程两项与项目页同去向（文件页 /
/// 设备页）；git 一项在本单内完成登记，建好自动绑到当前对话。
public struct ProjectSourceStepView: View {
    @ObservedObject var model: LocalChatModel
    @Environment(\.dismiss) private var dismiss

    public var body: some View {
        VStack(spacing: 0) {
            // 顶部说明与安卓卡片对话框同文案、同位置（标题之下）。
            Text("选一个位置打开它作为项目之家。")
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, 20)
                .padding(.vertical, 10)
            List {
                Section {
                    Button {
                        model.markPendingProjectBind()
                        dismiss()
                        model.appState.onSelectRoute?("files")
                    } label: {
                        sourceRow("本机文件夹", detail: "本机工作区里的文件夹；挂载、网盘同步下来的也是文件夹。")
                    }
                    Button {
                        model.markPendingProjectBind()
                        dismiss()
                        model.appState.onSelectRoute?("devices")
                    } label: {
                        sourceRow("远程设备上的文件夹", detail: "连一台已配对设备（局域网、远程都一样），再打开上面的文件夹。")
                    }
                    NavigationLink {
                        GitProjectFormView(model: model)
                    } label: {
                        sourceRow("git 仓库地址", detail: "粘 GitHub / GitLab / Gitee / Hugging Face / Git URL 登记位置，经 API 读，不拉代码。")
                    }
                } header: { Text("打开文件夹").textCase(nil) }
            }
        }
        .navigationTitle("新建项目")
        .navigationBarTitleDisplayMode(.inline)
    }

    private func sourceRow(_ title: String, detail: String) -> some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(title).font(.subheadline.weight(.semibold)).foregroundStyle(.primary)
            Text(detail).font(.footnote).foregroundStyle(.secondary)
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .padding(.vertical, 4)
    }
}

/// 新建项目·git 登记表单（与项目页新建表单同字段同口径，共用
/// createProjectFromGitForm）：建好自动绑到当前对话并关单。
public struct GitProjectFormView: View {
    @ObservedObject var model: LocalChatModel
    @Environment(\.dismiss) private var dismiss
    @State private var name = ""
    @State private var repo = ""
    @State private var branch = "main"
    @State private var path = ""

    public var body: some View {
        Form {
            Section {
                TextField("项目名称（如 wherevercode-agent）", text: $name)
                TextField("Git 仓库地址（可选）", text: $repo)
                TextField("默认分支", text: $branch)
                TextField("工作区路径（如 Documents/workspace）", text: $path)
            } header: { Text("项目基本信息").textCase(nil) } footer: {
                // A10 双端同校验：与安卓文件夹来源同一套错误文案。
                if let error = NewProjectFormValidation.error(name: name, branch: branch, path: path) {
                    Text(error).foregroundStyle(.red)
                }
            }
        }
        .navigationTitle("新建项目")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .confirmationAction) {
                Button("创建") {
                    if let created = createProjectFromGitForm(
                        name: name,
                        repoUrl: repo.isEmpty ? nil : repo,
                        branch: branch,
                        path: path,
                        data: model.data
                    ) {
                        model.clearPendingProjectBind()
                        model.projectSource = ProjectSourceBinding(
                            providerId: "local", targetId: created.project.projectId,
                            targetTitle: created.project.name,
                            path: created.activeHome?.workspacePath)
                        model.permissionMode = .readOnly
                        model.persistSessionConfig()
                    }
                    dismiss()
                }
                .disabled(NewProjectFormValidation.error(name: name, branch: branch, path: path) != nil)
            }
        }
    }
}

/// 新建项目四字段统一校验（A10 双端同字段同校验）：与安卓
/// NewProjectForm.normalizeFolderProject(local=true) 同一口径——
/// 名称必填；默认分支空取 main、填了须是合法 git 分支名；
/// 工作区路径必填且须是本机工作区内相对路径（不含 ..、不以 /
/// 开头）。Git 仓库地址可选（两端同）。错误文案与安卓一字一致。
public enum NewProjectFormValidation {
    public static let defaultBranch = "main"

    public static func normalizedBranch(_ branch: String) -> String {
        let trimmed = branch.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? defaultBranch : trimmed
    }

    public static func error(name: String, branch: String, path: String) -> String? {
        let cleanName = name.trimmingCharacters(in: .whitespacesAndNewlines)
        let cleanBranch = normalizedBranch(branch)
        let cleanPath = path.trimmingCharacters(in: .whitespacesAndNewlines)
        if cleanName.isEmpty { return "请填写项目名称。" }
        if !isValidGitBranch(cleanBranch) {
            return "默认分支不合法：请填一个 git 分支名，如 main。"
        }
        if cleanPath.isEmpty { return "请填写工作区路径。" }
        if !isValidLocalWorkspacePath(cleanPath) {
            return "工作区路径不合法：填本机工作区内的相对路径，不要含 .. 或以 / 开头。"
        }
        return nil
    }

    /// 与安卓 isValidGitBranch 同规则（空串在规整后不会出现）。
    public static func isValidGitBranch(_ branch: String) -> Bool {
        if branch.count > 256 { return false }
        if branch.isEmpty { return true }
        if branch == "@" || branch.hasPrefix("/") || branch.hasSuffix("/") || branch.hasSuffix(".") {
            return false
        }
        let forbidden: Set<Character> = [" ", "~", "^", ":", "?", "*", "[", "\\"]
        if branch.contains(where: { ch in
            ch.unicodeScalars.contains { $0.value < 32 || $0.value == 127 } || forbidden.contains(ch)
        }) { return false }
        if branch.contains("..") || branch.contains("@{") || branch.contains("//") { return false }
        for component in branch.split(separator: "/", omittingEmptySubsequences: false) {
            if component.hasPrefix(".") || component.hasSuffix(".lock") { return false }
        }
        return true
    }

    /// 与安卓 isValidLocalWorkspacePath 同规则。
    public static func isValidLocalWorkspacePath(_ path: String) -> Bool {
        if path.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return false }
        if path.hasPrefix("/") { return false }
        if path.contains("\\") || path.contains("\0") { return false }
        let parts = path.split(separator: "/", omittingEmptySubsequences: false)
        if parts.contains(where: {
            $0.trimmingCharacters(in: .whitespaces).isEmpty || $0 == "." || $0 == ".."
        }) { return false }
        return true
    }
}

/// git 登记表单建项目（项目页与聊天新建项目共用）：建项目本体 +
/// 本机位置（hostId iphone-local），返回建好的项目；校验不过
/// （A10 与安卓同口径，见 NewProjectFormValidation）或保存失败
/// 返回 nil。
public func createProjectFromGitForm(name: String, repoUrl: String?, branch: String, path: String, data: LocalData) -> ProjectWithHomes? {
    let clean = name.trimmingCharacters(in: .whitespacesAndNewlines)
    guard NewProjectFormValidation.error(name: name, branch: branch, path: path) == nil else { return nil }
    let cleanRepo = repoUrl?.trimmingCharacters(in: .whitespacesAndNewlines)
    let proj = Project(
        name: clean,
        repoUrl: (cleanRepo?.isEmpty ?? true) ? nil : cleanRepo,
        defaultBranch: NewProjectFormValidation.normalizedBranch(branch),
        origin: "LOCAL_SANDBOX"
    )
    do {
        try data.projects.saveProject(proj)
    } catch {
        return nil
    }
    let loc = ProjectLocation(
        projectId: proj.projectId,
        hostId: "iphone-local",
        workspacePath: path.trimmingCharacters(in: .whitespacesAndNewlines)
    )
    _ = try? data.projects.addLocation(loc)
    return (try? data.projects.listProjects())?.first { $0.project.projectId == proj.projectId }
        ?? ProjectWithHomes(project: proj, homes: [loc], activeHome: loc)
}

/// A09 选择对话方行文案纯规则（与安卓 AgentPickerLabels 同口径）：
/// 每行标清本地 / 云端 / 远程设备，不再用含糊的「本地/云端」兜底；
/// 「设为默认」独立于点行选当前对话方。
public enum AgentPickerLabels {
    public static func kindLabel(_ agent: AgentRecord) -> String {
        if agent.kind == .device { return "设备 Agent" }
        if agent.platformAgentId != nil { return "平台 Agent" }
        return "云端 Agent"
    }

    public static func placeLabel(_ agent: AgentRecord) -> String {
        if agent.kind == .localModel { return "本地" }
        if agent.kind == .device {
            if let deviceId = agent.deviceId, !deviceId.isEmpty {
                return "远程设备 · \(deviceId)"
            }
            return "本地"
        }
        if agent.platformAgentId != nil {
            if let host = agent.platformHost, !host.isEmpty {
                return "云端 · \(host)"
            }
            return "云端"
        }
        if agent.brainKind == "AGENT_RUNTIME" || agent.brainKind == "SUBSCRIPTION" {
            return "本地"
        }
        return "云端"
    }

    public static func subtitle(_ agent: AgentRecord, isDefault: Bool) -> String {
        let base = "\(kindLabel(agent)) · \(placeLabel(agent))"
        return isDefault ? "\(base) · 默认 Agent" : base
    }

    public static func title(_ agent: AgentRecord) -> String {
        agent.displayName + (agent.dispatchable ? "" : "（仅对话）")
    }

    public static func setDefaultLabel(isDefault: Bool) -> String {
        isDefault ? "已设为默认" : "设为默认"
    }
}

/// 对话方选择器（I07：首行「本机大脑（不使用 Agent）」对齐 Android，
/// 其后智能建议与可选 Agent；整节不列已配置模型）
public struct ModelAndAgentSheet: View {
    @ObservedObject var model: LocalChatModel
    var onManageAgents: () -> Void
    @Environment(\.dismiss) private var dismiss
    /// A09：本页内设默认后即时刷新标记（默认存 kv，不经 @Published）。
    @State private var defaultAgentIdOverride: String?? = nil

    private var effectiveDefaultAgentId: String? {
        if let override = defaultAgentIdOverride { return override }
        return model.defaultAgentId
    }

    private var availableAgents: [AgentRecord] {
        let allAgents = (try? model.data.agents.listAgents()) ?? []
        return allAgents.filter { $0.enabled && !$0.isDeviceHost && $0.kind != .localModel }
    }

    private func suggestedAgent(from agents: [AgentRecord]) -> (agent: AgentRecord, reason: String)? {
        let candidates = agents.filter { $0.kind != .device || $0.memberConnectionState == "CONNECTED" }
        if let target = model.projectSource.targetId,
           let match = candidates.first(where: { $0.kind == .device && $0.deviceId == target && $0.dispatchable }) {
            return (match, "与当前项目使用同一台已连接设备")
        }
        if let match = candidates.first(where: { $0.agentId == model.defaultAgentId }) {
            return (match, "你设置的默认 Agent")
        }
        if candidates.count == 1, let match = candidates.first {
            return (match, "当前唯一符合建议条件的 Agent")
        }
        return nil
    }

    public var body: some View {
        let agents = availableAgents
        NavigationStack {
            List {
                Section {
                    Button {
                        model.selectLocalBrainInCurrentSession()
                    } label: {
                        HStack {
                            VStack(alignment: .leading, spacing: 2) {
                                Text("本机大脑（不使用 Agent）")
                                    .foregroundStyle(.primary)
                                Text("清除 Agent 默认对话方；新对话回到本机大脑")
                                    .font(.caption2)
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                            if model.selectedAgent == nil {
                                Image(systemName: "checkmark").foregroundStyle(.blue)
                            }
                        }
                    }
                    .accessibilityIdentifier("chat.partner.localBrain")
                }

                Section {
                    if let suggestion = suggestedAgent(from: agents) {
                        Button {
                            model.selectAgentInCurrentSession(suggestion.agent)
                        } label: {
                            VStack(alignment: .leading, spacing: 3) {
                                Label(suggestion.agent.displayName, systemImage: "sparkles")
                                Text(suggestion.reason)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                        }
                    } else {
                        Text("暂无明确建议，请手动选择 Agent。")
                            .foregroundStyle(.secondary)
                    }
                } header: { Text("智能建议").textCase(nil) }

                Section {
                    if agents.isEmpty {
                        Text("暂无已启用的 Agent：可在「Agent 与团队」中添加，或在设备配对后连接。")
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    } else {
                        ForEach(agents) { ag in
                            let isSelected = (model.selectedAgent?.agentId == ag.agentId)
                            let isDefault = (effectiveDefaultAgentId == ag.agentId)
                            HStack {
                                // A09：点行只选当前对话方，不改默认。
                                Button {
                                    model.selectAgentInCurrentSession(ag)
                                } label: {
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(AgentPickerLabels.title(ag))
                                            .foregroundStyle(.primary)
                                        Text(AgentPickerLabels.subtitle(ag, isDefault: isDefault))
                                            .font(.caption2)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                                Spacer()
                                if isSelected {
                                    Image(systemName: "checkmark").foregroundStyle(.blue)
                                }
                                // A09：每行独立「设为默认」；已是默认明说且不可点，
                                // 设默认不顺手改当前对话方、不关选择器。
                                Button(AgentPickerLabels.setDefaultLabel(isDefault: isDefault)) {
                                    model.setDefaultAgentPartner(ag.agentId)
                                    defaultAgentIdOverride = ag.agentId
                                }
                                .font(.caption2)
                                .buttonStyle(.bordered)
                                .disabled(isDefault)
                                .accessibilityIdentifier("chat.partner.setDefault.\(ag.agentId)")
                            }
                        }
                    }
                } header: { Text("可选 Agent（设备 / 平台 / 云端）").textCase(nil) }

                Section {
                    Button("管理 Agent") { dismiss(); onManageAgents() }
                } footer: {
                    Text("单选规则：对话框仅保留一个勾选的对话方（本机大脑或一个 Agent），由用户自选。")
                }
            }
            .navigationTitle("选择对话方")
            .navigationBarTitleDisplayMode(.inline)
        }
    }
}

public struct ChatComposerBar: View {
    @ObservedObject var model: LocalChatModel
    var focused: FocusState<Bool>.Binding
    var onSelectRoute: (String) -> Void
    @State private var showModelSheet = false
    @State private var showPhotoPicker = false
    @State private var photoItems: [PhotosPickerItem] = []
    @State private var showFileImporter = false
    @State private var showCamera = false
    @State private var showProjectPicker = false

    private var partnerLabel: String {
        if let ag = model.selectedAgent {
            // 跨设备信息压缩进选择器标签（2026-11-22 定）：名字后跟
            // 「· 设备名 / 云端 / 本机」，与项目 chip 的「提供方 ·
            // 项目名」同模式；名字里已带该设备名时不重复加。
            var label = ag.displayName
            if let place = partnerPlaceLabel(ag), !label.contains(place) {
                label += " · " + place
            }
            return label + (ag.dispatchable ? "" : "（仅对话）")
        }
        let cfg = model.appState.compositeBrainConfigStore.getConfig(brainId: model.selectedBrain)
        guard let cfg else { return "本机大脑（不使用 Agent）" }
        return cfg.model.isEmpty ? cfg.label : cfg.model
    }

    /// 对话方所在位置的短标签：云端 Agent 记「云端」，本地模型记
    /// 「本机」，设备 Agent 记设备显示名（查不到记「远程设备」）。
    private func partnerPlaceLabel(_ agent: AgentRecord) -> String? {
        switch agent.kind {
        case .cloud: return "云端"
        case .localModel: return "本机"
        case .device:
            if let deviceId = agent.deviceId {
                if deviceId == "iphone-local" { return "本机" }
                // 设备显示名与 ChatProjectDisplay.providerTitle 同来源：
                // 在 Agent 名单里找该设备的宿主 Agent 取其显示名。
                if let host = (try? model.data.agents.listAgents())?
                    .first(where: { $0.deviceId == deviceId }) {
                    return host.displayName
                }
                return "远程设备"
            }
            return agent.brainKind == "AGENT_RUNTIME" ? "本机" : nil
        }
    }

    public var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack(spacing: 8) {
                ProjectSourceChip(model: model)
                Button {
                    model.toggleConversationContinuity()
                } label: {
                    Text(model.conversationContinuity == .same ? "对话：同一" : "对话：独立")
                        .font(.system(size: 12, weight: .medium))
                        .padding(.horizontal, 10).padding(.vertical, 5)
                        .background(Color(red: 0.94, green: 0.93, blue: 0.90), in: Capsule())
                }
                .accessibilityIdentifier("chat.conversationContinuity")
                if !model.acpModelChoice.models.isEmpty {
                    Menu {
                        Button("默认模型") { model.setAcpModel(nil) }
                        ForEach(model.acpModelChoice.models) { option in
                            Button {
                                model.setAcpModel(option.modelId)
                            } label: {
                                if option.modelId == model.acpModelChoice.selectedModel {
                                    Label(option.name, systemImage: "checkmark")
                                } else if option.modelId == model.acpModelChoice.currentModel {
                                    Text("\(option.name)（当前）")
                                } else {
                                    Text(option.name)
                                }
                            }
                        }
                    } label: {
                        let choice = model.acpModelChoice
                        let shownId = choice.selectedModel ?? choice.currentModel
                        let shown = choice.models.first(where: { $0.modelId == shownId })?.name
                            ?? shownId ?? "默认"
                        Text("模型：\(shown) ⌄")
                            .font(.system(size: 12, weight: .medium))
                            .padding(.horizontal, 10).padding(.vertical, 5)
                            .background(Color(red: 0.94, green: 0.93, blue: 0.90), in: Capsule())
                    }
                    .accessibilityIdentifier("chat.modelSelect")
                }
            }

            // 对话组件收敛：卡片内部与频道页共用 DialogComposerView
            // （stacked 排布）：附件条走 above、「＋」菜单与对话方选择
            // 走 leading、麦克风走 accessory；发送状态钮三态（停止/
            // 语音/发送）由组件状态机承接，回调与标识逐字不变。
            DialogComposerView(
                text: $model.draft,
                placeholder: "向 Agent 提问或分派任务",
                layout: .stacked,
                sendButtonStyle: .blackCircle,
                 isSending: model.isSending && model.sendingConversationID == model.conversationID,
                 hasAttachment: !model.attachedFiles.isEmpty,
                focused: focused,
                onTextChange: { model.persistDraft() },
                onSend: {
                    // Resign focus explicitly so SwiftUI does not
                    // restore the keyboard on reply-state rebuilds.
                    focused.wrappedValue = false
                    model.startSending()
                },
                onStop: { model.stopSending() },
                onEmptyAction: { onSelectRoute("voice") },
                emptyActionIcon: "waveform",
                emptyActionLabel: "语音会话",
                inputAccessibilityID: "chat.input",
                sendAccessibilityID: "chat.send",
                stopAccessibilityID: "chat.stop"
            ) {
                if !model.attachedFiles.isEmpty {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 6) {
                            ForEach(model.attachedFiles, id: \.self) { file in
                                HStack(spacing: 4) {
                                    Image(systemName: "paperclip")
                                    Text(file).lineLimit(1)
                                    Button { model.attachedFiles.removeAll { $0 == file } } label: {
                                        Image(systemName: "xmark.circle.fill")
                                    }
                                }
                                .font(.caption)
                                .padding(.horizontal, 8).padding(.vertical, 4)
                                .background(Color(red: 0.94, green: 0.93, blue: 0.90), in: Capsule())
                            }
                        }
                    }
                }
            } leading: {
                Menu {
                    // I08 对齐 Android PlusMenuSheet 两组：添加到对话
                    // （相机/照片/文件+网页搜索开关）/ 切换上下文
                    // （项目/选 Agent/选设备）+ 工具与连接行。
                    Section("添加到对话") {
                        Button { showCamera = true } label: { Label("相机", systemImage: "camera") }
                        Button { showPhotoPicker = true } label: { Label("照片", systemImage: "photo") }
                        Button { showFileImporter = true } label: { Label("文件", systemImage: "doc") }
                        Toggle(isOn: $model.webSearchEnabled) {
                            Label("网页搜索", systemImage: "magnifyingglass")
                        }
                        .accessibilityIdentifier("home.plusMenu.webSearch")
                    }
                    Section("切换上下文") {
                        Button { showProjectPicker = true } label: { Label("项目", systemImage: "folder") }
                        Button { showModelSheet = true } label: { Label("选 Agent", systemImage: "person.crop.circle") }
                        Button { onSelectRoute("devices") } label: { Label("选设备", systemImage: "iphone") }
                    }
                    Section {
                        Button { onSelectRoute("connections") } label: { Label("工具与连接", systemImage: "wrench.and.screwdriver") }
                        Button { onSelectRoute("mcp") } label: { Label("插件", systemImage: "puzzlepiece.extension") }
                    }
                } label: {
                    Image(systemName: "plus")
                        .font(.system(size: 17, weight: .medium))
                        .frame(width: 32, height: 32)
                }
                .accessibilityIdentifier("home.plusMenu")

                Button { showModelSheet = true } label: {
                    HStack(spacing: 3) {
                        Text(partnerLabel).lineLimit(1)
                        Image(systemName: "chevron.down").font(.system(size: 9, weight: .semibold))
                    }
                    .font(.system(size: 13, weight: .medium))
                }
                .accessibilityIdentifier("home.agentSelectorButton")
            } accessory: {
                Button {
                    focused.wrappedValue = true
                } label: {
                    Image(systemName: "mic").font(.system(size: 16, weight: .medium))
                }
                .accessibilityLabel("语音输入（使用键盘听写）")
            } below: {
                EmptyView()
            }
            .padding(.horizontal, 14)
            .padding(.top, 12)
            .padding(.bottom, 8)
            .background(Color.white, in: RoundedRectangle(cornerRadius: 24))
            .overlay(RoundedRectangle(cornerRadius: 24).stroke(Color(red: 0.89, green: 0.88, blue: 0.86), lineWidth: 1))
        }
        .padding(.horizontal, 12)
        .padding(.bottom, 8)
        .sheet(isPresented: $showProjectPicker) {
            ProjectPickerSheet(model: model)
                .presentationDetents([.medium, .large])
                .presentationDragIndicator(.visible)
        }
        .sheet(isPresented: $showModelSheet) {
            ModelAndAgentSheet(
                model: model,
                onManageAgents: { onSelectRoute("agents") }
            )
            .presentationDetents([.medium, .large])
            .presentationDragIndicator(.visible)
        }
        .photosPicker(isPresented: $showPhotoPicker, selection: $photoItems, maxSelectionCount: 5, matching: .images)
        .onChange(of: photoItems) { _, items in
            for item in items {
                Task {
                    if let d = try? await item.loadTransferable(type: Data.self) {
                        let name = ChatAttachmentStore.save(d, name: "photo-\(UUID().uuidString.prefix(6)).jpg")
                        model.attachedFiles.append(name)
                    }
                }
            }
            photoItems = []
        }
        .fileImporter(isPresented: $showFileImporter, allowedContentTypes: [.item], allowsMultipleSelection: true) { result in
            guard case .success(let urls) = result else { return }
            for url in urls {
                let ok = url.startAccessingSecurityScopedResource()
                defer { if ok { url.stopAccessingSecurityScopedResource() } }
                if let d = try? Data(contentsOf: url) {
                    model.attachedFiles.append(ChatAttachmentStore.save(d, name: url.lastPathComponent))
                }
            }
        }
        .fullScreenCover(isPresented: $showCamera) {
            CameraCaptureView { data in
                if let data {
                    model.attachedFiles.append(ChatAttachmentStore.save(data, name: "camera-\(UUID().uuidString.prefix(6)).jpg"))
                }
                showCamera = false
            }
            .ignoresSafeArea()
        }
    }
}

#if canImport(UIKit)
import UIKit

struct CameraCaptureView: UIViewControllerRepresentable {
    let onFinish: (Data?) -> Void

    func makeUIViewController(context: Context) -> UIImagePickerController {
        let picker = UIImagePickerController()
        picker.sourceType = UIImagePickerController.isSourceTypeAvailable(.camera) ? .camera : .photoLibrary
        picker.delegate = context.coordinator
        return picker
    }

    func updateUIViewController(_ uiViewController: UIImagePickerController, context: Context) {}

    func makeCoordinator() -> Coordinator { Coordinator(onFinish: onFinish) }

    final class Coordinator: NSObject, UIImagePickerControllerDelegate, UINavigationControllerDelegate {
        let onFinish: (Data?) -> Void
        init(onFinish: @escaping (Data?) -> Void) { self.onFinish = onFinish }
        func imagePickerController(_ picker: UIImagePickerController,
                                   didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
            let image = info[.originalImage] as? UIImage
            onFinish(image?.jpegData(compressionQuality: 0.8))
        }
        func imagePickerControllerDidCancel(_ picker: UIImagePickerController) { onFinish(nil) }
    }
}
#endif
