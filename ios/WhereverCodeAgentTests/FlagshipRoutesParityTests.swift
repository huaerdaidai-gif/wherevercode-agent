import XCTest
import SwiftUI
#if canImport(UIKit)
import UIKit
#endif
@testable import WhereverCodeAgent

final class FlagshipRoutesParityTests: XCTestCase {
    func testAll70RoutesPresentAndUnique() {
        let all = FlagshipRoutes.all
        XCTAssertEqual(all.count, 71, "功能路由不得删减，必须严格为 71 个")
        let uniqueIds = Set(all.map(\.id))
        XCTAssertEqual(uniqueIds.count, 71, "所有 route_id 必须全局唯一")
    }

    func testDrawerPrimaryMenuAndRouteDomainsEnforced() {
        let menus = FlagshipDrawerMenu.allCases.map(\.rawValue)
        XCTAssertEqual(menus, ["对话", "项目", "频道", "控制"], "左侧抽屉一级菜单严格为：对话、项目、频道、控制")
        let domains = FlagshipDrawerParent.allCases.map(\.rawValue)
        XCTAssertEqual(domains, ["对话", "项目", "控制", "设置"], "功能领域严格划分为：对话、项目、控制、设置")
        XCTAssertEqual(FlagshipRoutes.routes(for: .chat).count, 5)
        XCTAssertEqual(FlagshipRoutes.routes(for: .projects).count, 39)
        XCTAssertEqual(FlagshipRoutes.routes(for: .control).count, 18)
        XCTAssertEqual(FlagshipRoutes.routes(for: .settings).count, 9)
    }

    func testWebhookAndSeatManagementHonestLabels() {
        // Webhook 入站/出站双段已接服务端：入站签名口径、出站 register_webhook_seat 如实标注。
        XCTAssertEqual(WebhookManagementView.inboundTitle, "入站 Webhook")
        XCTAssertEqual(WebhookManagementView.outboundTitle, "出站 Webhook")
        XCTAssertTrue(WebhookManagementView.inboundNotice.contains("X-Webhook-Signature"))
        XCTAssertTrue(WebhookManagementView.outboundNotice.contains("register_webhook_seat"))
        XCTAssertTrue(SeatManagementView.deleteConfirmNotice.contains("机主删除席位"))
        XCTAssertTrue(SeatManagementView.deleteConfirmNotice.contains("撤销该席位令牌"))
        XCTAssertTrue(SeatManagementView.createSeatNotice.contains("issue_agent_token"))
        XCTAssertTrue(SeatManagementView.isHiddenOwnerSeat("app"))
        XCTAssertTrue(SeatManagementView.isHiddenOwnerSeat("local-app"))
        XCTAssertFalse(SeatManagementView.isHiddenOwnerSeat("muse"))
    }


    // I07/I08/I09 返修（2026-12-14）：本机大脑行、加号菜单三项、
    // 独立事件页任务状态轨迹的纯逻辑/注册表断言。
    func testI09EventTrailLineAndEntryImplemented() {
        let event = TaskEvent(taskId: "t1", kind: "state", fromState: "queued", toState: "working", note: "分派", createdAtEpochSeconds: 1)
        XCTAssertEqual(EventTrailPresentation.taskEventLine(event), "state：queued → working · 分派")
        let bare = TaskEvent(taskId: "t1", kind: "created", fromState: nil, toState: "queued", note: nil, createdAtEpochSeconds: 1)
        XCTAssertEqual(EventTrailPresentation.taskEventLine(bare), "created：— → queued")
        let entry = EntryRegistry.find("feature_events_notifications")
        XCTAssertEqual(entry?.status, .implemented)
        XCTAssertEqual(entry?.routeId, "activity")
        XCTAssertEqual(FlagshipRoutes.route(for: "activity")?.title, "事件页 · 任务状态轨迹")
    }

    func testAlign3NewProjectValidationMatchesAndroidFolderRules() {
        // A10：与安卓 NewProjectForm.normalizeFolderProject(local=true)
        // 同口径同文案——名称必填、分支空取 main 且须合法、工作区
        // 路径必填且为本机相对路径。
        XCTAssertEqual(
            NewProjectFormValidation.error(name: " ", branch: "main", path: "demo"),
            "请填写项目名称。")
        XCTAssertEqual(
            NewProjectFormValidation.error(name: "demo", branch: "bad branch", path: "demo"),
            "默认分支不合法：请填一个 git 分支名，如 main。")
        XCTAssertEqual(
            NewProjectFormValidation.error(name: "demo", branch: "main", path: " "),
            "请填写工作区路径。")
        XCTAssertEqual(
            NewProjectFormValidation.error(name: "demo", branch: "main", path: "../escape"),
            "工作区路径不合法：填本机工作区内的相对路径，不要含 .. 或以 / 开头。")
        XCTAssertEqual(
            NewProjectFormValidation.error(name: "demo", branch: "main", path: "/abs"),
            "工作区路径不合法：填本机工作区内的相对路径，不要含 .. 或以 / 开头。")
        XCTAssertNil(NewProjectFormValidation.error(name: " demo ", branch: " ", path: "Documents/workspace"))
        XCTAssertEqual(NewProjectFormValidation.normalizedBranch(" "), "main")
        XCTAssertEqual(NewProjectFormValidation.normalizedBranch(" dev "), "dev")
    }

    func testAlign3ChannelAvailabilityIsNotTautology() {
        // N6（align3）：远程未配且本地未装 → 不可用（显未配置引导页）；
        // 任一可用 → 可用。旧恒真式 hasToken || usesLocal 已撤。
        XCTAssertFalse(AppState.channelAvailable(remoteConfigured: false, localInstalled: false))
        XCTAssertTrue(AppState.channelAvailable(remoteConfigured: false, localInstalled: true))
        XCTAssertTrue(AppState.channelAvailable(remoteConfigured: true, localInstalled: false))
        XCTAssertTrue(AppState.channelAvailable(remoteConfigured: true, localInstalled: true))
    }

    func testTaskDetailRouteRetainsRequestedTaskID() {
        let route = FlagshipRoutes.taskDetailRoute(taskID: " task-42 ")
        XCTAssertEqual(route?.id, "taskdetail")
        XCTAssertEqual(route?.taskID, "task-42")
        XCTAssertNil(FlagshipRoutes.taskDetailRoute(taskID: "  "))
    }

    func testTaskCenterRouteRetainsPendingApprovalsMode() {
        let route = FlagshipRoutes.taskCenterRoute(showPendingApprovals: true)
        XCTAssertEqual(route?.id, "tasks")
        XCTAssertTrue(route?.showPendingApprovals ?? false)
    }

    func testPrivateChatPolicyValidatorStrictlyBlocksAgentToAgentDirectMessage() {
        // 用户 ↔ 用户：允许
        XCTAssertNoThrow(try PrivateChatPolicyValidator.validate(initiatorIsAgent: false, targetIsAgent: false))
        // 用户 ↔ Agent：允许
        XCTAssertNoThrow(try PrivateChatPolicyValidator.validate(initiatorIsAgent: false, targetIsAgent: true))
        XCTAssertNoThrow(try PrivateChatPolicyValidator.validate(initiatorIsAgent: true, targetIsAgent: false))

        // 严格禁止：Agent ↔ Agent 私聊
        XCTAssertThrowsError(try PrivateChatPolicyValidator.validate(initiatorIsAgent: true, targetIsAgent: true)) { error in
            guard let policyErr = error as? PrivateChatPolicyError else {
                XCTFail("应抛出 PrivateChatPolicyError")
                return
            }
            XCTAssertEqual(policyErr, .forbiddenAgentToAgentChat)
            XCTAssertTrue(policyErr.localizedDescription.contains("严格禁止 Agent ↔ Agent 私聊"))
        }
    }

    func testChannelItemModelAndActionFlags() {
        var ch = ChannelItem(id: "c1", name: "架构设计", topic: "内核与边界讨论", isPrivate: true)
        XCTAssertEqual(ch.name, "架构设计")
        XCTAssertTrue(ch.isPrivate)
        XCTAssertFalse(ch.isMuted)
        XCTAssertFalse(ch.isIgnored)

        ch.isMuted = true
        XCTAssertTrue(ch.isMuted)
        ch.isIgnored = true
        XCTAssertTrue(ch.isIgnored)
    }

    func testTerminalRouteExplicitlyMarksPlatformRestriction() {
        let caps = AppFlagshipCapabilities(appState: nil)
        let termStatus = caps.status(for: "terminal")
        XCTAssertEqual(termStatus.state, .unsupported, "iOS 终端路由必须如实标注 .unsupported（此平台暂不支持本地任意进程），不得伪装本地 Shell")
    }

    @MainActor
    func testCapabilitiesStatusThreadSafeOnMainAndDetachedBackgroundThreads() async {
        let appState = AppState()
        let caps = AppFlagshipCapabilities(appState: appState)
        let routeIds = FlagshipRoutes.all.map(\.id)

        // 1. MainActor 调用验证
        for routeId in routeIds {
            let status = caps.status(for: routeId)
            XCTAssertFalse(status.evidence.isEmpty, "主线程查询路由 \(routeId) 状态证据不得为空")
        }

        // 2. 后台线程 (Task.detached) 并发调用验证：验证脱离主线程时绝不触发 MainActor.assumeIsolated 崩溃
        let bgResults: [String: CapabilityState] = await Task.detached(priority: .userInitiated) {
            var map: [String: CapabilityState] = [:]
            for routeId in routeIds {
                let status = caps.status(for: routeId)
                map[routeId] = status.state
            }
            return map
        }.value

        XCTAssertEqual(bgResults.count, 71, "后台线程必须安全返回全部 71 个路由状态")
        XCTAssertEqual(bgResults["terminal"], .unsupported)
        XCTAssertEqual(bgResults["harness"], .unsupported)
        XCTAssertEqual(bgResults["channels"], .disconnected)
        XCTAssertEqual(bgResults["mcp"], .disconnected)
    }

    func testInteractiveApprovalStoreConcurrentThreadSafety() async {
        let store = InteractiveApprovalStore()
        await withTaskGroup(of: Void.self) { group in
            for i in 0..<20 {
                group.addTask {
                    let id = "act-\(i)"
                    let action = BrainAction(actionId: id, tool: "shell.exec", idempotencyKey: "idem-\(i)")
                    store.enqueue(action)
                    store.decide(actionId: id, approve: i % 2 == 0)
                }
            }
        }
        XCTAssertEqual(store.items.count, 20)
        XCTAssertEqual(store.auditTrail.count, 40)
    }

    func testHistorySearchFilterMatchesTitleModelAndId() {
        let items = [
            Conversation(id: "conv-alpha", brainId: "deepseek-chat", title: "修复搜索框", createdAtEpochSeconds: 100),
            Conversation(id: "conv-beta", brainId: "claude-sonnet", title: "双端走查", createdAtEpochSeconds: 200),
        ]

        XCTAssertEqual(LocalChatHomeView.filterConversations(items, query: "").count, 2)
        XCTAssertEqual(LocalChatHomeView.filterConversations(items, query: "   ").count, 2)
        XCTAssertEqual(LocalChatHomeView.filterConversations(items, query: "搜索框").map(\.id), ["conv-alpha"])
        XCTAssertEqual(LocalChatHomeView.filterConversations(items, query: "CLAUDE").map(\.id), ["conv-beta"])
        XCTAssertEqual(LocalChatHomeView.filterConversations(items, query: "conv-alpha").map(\.id), ["conv-alpha"])
        XCTAssertTrue(LocalChatHomeView.filterConversations(items, query: "不存在的会话").isEmpty)
    }

    func testQueueRouteHasNoHardcodedPlaceholderRowsOrStats() {
        if let queueSpec = PrototypeCatalog.specs["queue"] {
            XCTAssertTrue(queueSpec.rows.isEmpty, "队列与调度不得包含硬编码原型假任务行")
            XCTAssertTrue(queueSpec.lines.isEmpty, "队列与调度不得包含硬编码假任务数/执行槽")
        }

        let emptySummary = QueueTaskSummary.build(tasks: [], pendingApprovalCount: 0)
        XCTAssertEqual(emptySummary.totalCount, 0)
        XCTAssertEqual(emptySummary.queued.count, 0)
        XCTAssertEqual(emptySummary.working.count, 0)
        XCTAssertEqual(emptySummary.finished.count, 0)
        XCTAssertEqual(emptySummary.pendingApprovalCount, 0)

        let sampleTasks = [
            LocalTask(taskId: "t-1", title: "排队任务", state: "queued", priority: 1),
            LocalTask(taskId: "t-2", title: "执行中任务", state: "working"),
            LocalTask(taskId: "t-3", title: "失败任务", state: "failed"),
            LocalTask(taskId: "t-4", title: "已取消任务", state: "cancelled"),
        ]
        let summary = QueueTaskSummary.build(tasks: sampleTasks, pendingApprovalCount: 2)
        XCTAssertEqual(summary.totalCount, 4)
        XCTAssertEqual(summary.queued.map(\.taskId), ["t-1"])
        XCTAssertEqual(summary.working.map(\.taskId), ["t-2"])
        XCTAssertEqual(summary.finished.map(\.taskId), ["t-3", "t-4"])
        XCTAssertEqual(summary.pendingApprovalCount, 2)
    }

    func testControlHomeBadgesMatch268AlignmentContract() {
        XCTAssertEqual(ControlHomeView.agentBadgeText(registeredAgentCount: 0), "1 个（含本机 App）")
        XCTAssertEqual(ControlHomeView.agentBadgeText(registeredAgentCount: 3), "4 个（含本机 App）")
        XCTAssertEqual(ControlHomeView.usageBadgeText, "引擎事件")
        XCTAssertFalse(ControlHomeView.usageBadgeText.contains("待开发"))
        XCTAssertTrue(ControlHomeView.usageSubtitleText.contains("本机引擎日志"))
    }

    func test270TaskCenterFilterCoversQueuePendingHistory() {
        XCTAssertTrue(TaskCenterFilter.queue.matchesLocal(state: "queued"))
        XCTAssertTrue(TaskCenterFilter.queue.matchesLocal(state: "working"))
        XCTAssertFalse(TaskCenterFilter.queue.matchesLocal(state: "completed"))
        XCTAssertTrue(TaskCenterFilter.pendingApproval.matchesLocal(state: "review"))
        XCTAssertTrue(TaskCenterFilter.pendingApproval.matchesLocal(state: "blocked"))
        XCTAssertTrue(TaskCenterFilter.history.matchesLocal(state: "completed"))
        XCTAssertTrue(TaskCenterFilter.history.matchesLocal(state: "cancelled"))
        XCTAssertTrue(TaskCenterFilter.queue.matchesPlatform(status: "claimed"))
        XCTAssertFalse(TaskCenterFilter.history.matchesPlatform(status: "approved"))
        XCTAssertTrue(TaskCenterFilter.pendingApproval.matchesPlatform(status: "approved"))
        // 270 返工：平台待审批只认 WhereverCode 真实待决状态，不得恒真显示全部。
        XCTAssertTrue(TaskCenterFilter.pendingApproval.matchesPlatform(status: "needs_decision"))
        XCTAssertTrue(TaskCenterFilter.pendingApproval.matchesPlatform(status: "reviewing"))
        XCTAssertTrue(TaskCenterFilter.pendingApproval.matchesPlatform(status: "blocked"))
        XCTAssertFalse(TaskCenterFilter.pendingApproval.matchesPlatform(status: "queued"))
        XCTAssertFalse(TaskCenterFilter.pendingApproval.matchesPlatform(status: "claimed"))
        XCTAssertFalse(TaskCenterFilter.pendingApproval.matchesPlatform(status: "completed"))
        XCTAssertFalse(TaskCenterFilter.pendingApproval.matchesPlatform(status: "cancelled"))
        XCTAssertFalse(TaskCenterFilter.pendingApproval.matchesPlatform(status: "working"))
        XCTAssertFalse(TaskCenterFilter.pendingApproval.matchesPlatform(status: "done"))
        XCTAssertTrue(TaskCenterFilter.all.matchesPlatform(status: "queued"))
        XCTAssertTrue(TaskCenterFilter.all.matchesPlatform(status: "working"))
        XCTAssertTrue(TaskCenterFilter.all.matchesPlatform(status: "done"))
        XCTAssertEqual(TaskCenterFilter.allCases.map(\.rawValue), ["全部", "队列", "待审批", "历史"])
        let now = 1_800_000_000.0
        XCTAssertEqual(TaskStaleLabel.label(status: "queued", updatedAt: now - 3 * 86400, now: now), "陈旧 3天")
        XCTAssertEqual(TaskStaleLabel.label(status: "approved", updatedAt: now - 3 * 86400, now: now), "待合 · 陈旧 3天")
        // approved 待合始终可见：新近、无时间戳也标待合，不等超 24h。
        XCTAssertEqual(TaskStaleLabel.label(status: "approved", updatedAt: now - 3600, now: now), "待合")
        XCTAssertEqual(TaskStaleLabel.label(status: "approved", updatedAt: nil, now: now), "待合")
        XCTAssertNil(TaskStaleLabel.label(status: "claimed", updatedAt: now - 3 * 86400, now: now))
        XCTAssertNil(TaskStaleLabel.label(status: "queued", updatedAt: now - 3600, now: now))
        // 旧 created_at + 缺失 updated_at：创建时间不能证明最后推进，
        // 不得标陈旧；created_at 只作排序兜底。approved 仍始终标待合。
        let oldCreatedOnly = AgentTask.from(dict: [
            "task_id": "platform-11", "state": "queued", "created_at": now - 3 * 86400,
        ])
        XCTAssertNil(oldCreatedOnly?.updatedAt)
        XCTAssertEqual(oldCreatedOnly?.createdAt, now - 3 * 86400)
        XCTAssertEqual(oldCreatedOnly?.sortAt, now - 3 * 86400)
        XCTAssertNil(TaskStaleLabel.label(status: "queued", updatedAt: oldCreatedOnly?.updatedAt, now: now))
        let oldCreatedApproved = AgentTask.from(dict: [
            "task_id": "platform-12", "state": "approved", "created_at": now - 3 * 86400,
        ])
        XCTAssertEqual(
            TaskStaleLabel.label(status: "approved", updatedAt: oldCreatedApproved?.updatedAt, now: now),
            "待合")
    }

    func test270DefaultConversationClearsRecordsNotDelete() throws {
        XCTAssertTrue(DefaultConversationRules.isDefaultConversation(id: "d1", defaultId: "d1"))
        XCTAssertFalse(DefaultConversationRules.isDefaultConversation(id: "x", defaultId: "d1"))
        XCTAssertFalse(DefaultConversationRules.isDefaultConversation(id: "d1", defaultId: nil))
        XCTAssertEqual(DefaultConversationRules.destructiveMenuTitle(id: "d1", defaultId: "d1"), "清空记录")
        XCTAssertEqual(DefaultConversationRules.destructiveMenuTitle(id: "x", defaultId: "d1"), "删除会话")
        let store = InMemoryConversationStore()
        let conv = try store.createConversation(brainId: nil, title: "默认会话")
        _ = try store.addMessage(ConversationMessage(conversationId: conv.id, role: "user", content: "hi"))
        try store.clearMessages(conversationId: conv.id)
        XCTAssertEqual(try store.listMessages(conversationId: conv.id).count, 0)
        XCTAssertNotNil(try store.getConversation(id: conv.id), "清空记录保留会话本体")
    }

    func test270ChannelArchiveAndOwnerDeleteRules() {
        XCTAssertTrue(ChannelManagementRules.canDeleteChannel(myRole: "owner"))
        XCTAssertFalse(ChannelManagementRules.canDeleteChannel(myRole: "member"))
        XCTAssertFalse(ChannelManagementRules.canDeleteChannel(myRole: nil))
        XCTAssertEqual(ChannelManagementRules.archiveLabel(isArchived: false, isDM: true), "归档私聊")
        XCTAssertEqual(ChannelManagementRules.archiveLabel(isArchived: false, isDM: false), "归档频道")
        XCTAssertEqual(ChannelManagementRules.archiveLabel(isArchived: true, isDM: true), "移出归档")
        var dm = DirectMessageItem(id: "dm1", targetId: "u1", targetName: "甲", isAgent: false)
        XCTAssertFalse(dm.isArchived)
        dm.isArchived = true
        XCTAssertTrue(dm.isArchived)
    }

    func test271CRUDVisibleEntryRules() {
        // 增：新建入口文案
        XCTAssertEqual(CRUDEntryRules.createLabel(.channel), "新建频道")
        XCTAssertEqual(CRUDEntryRules.createLabel(.directMessage), "发起私聊")
        XCTAssertEqual(CRUDEntryRules.createLabel(.seat), "添加席位")
        // 删改入口行内常驻可见，不只藏长按/滑动/管理页深处
        XCTAssertEqual(
            CRUDEntryRules.visibleRowActions(.channel, isArchived: false),
            ["归档频道", "管理频道", "删除频道"])
        XCTAssertEqual(
            CRUDEntryRules.visibleRowActions(.channel, isArchived: true),
            ["移出归档", "管理频道", "删除频道"])
        XCTAssertEqual(
            CRUDEntryRules.visibleRowActions(.directMessage, isArchived: false),
            ["归档私聊", "私聊设置", "删除私聊"])
        XCTAssertEqual(
            CRUDEntryRules.visibleRowActions(.directMessage, isArchived: true),
            ["移出归档", "私聊设置", "删除私聊"])
        XCTAssertEqual(
            CRUDEntryRules.visibleRowActions(.seat, isArchived: false),
            ["管理席位", "删除席位"])
        // 删除一律二次确认；频道删除仅 owner，非 owner 有明确说明而非藏入口
        for kind in CRUDTargetKind.allCases {
            XCTAssertTrue(CRUDEntryRules.deleteRequiresConfirmation(kind))
        }
        XCTAssertTrue(CRUDEntryRules.canDeleteChannel(myRole: "owner"))
        XCTAssertFalse(CRUDEntryRules.canDeleteChannel(myRole: "member"))
        XCTAssertFalse(CRUDEntryRules.canDeleteChannel(myRole: nil))
        XCTAssertTrue(CRUDEntryRules.channelDeleteDeniedHint(myRole: "member").contains("owner"))
        XCTAssertTrue(CRUDEntryRules.channelDeleteDeniedHint(myRole: nil).contains("归档"))
    }

    // 271 返工行为测试：不只断言文案，断言副作用顺序与分流。
    func test271ReworkDirectMessageCloseServerFirstThenLocalAndRefresh() async throws {
        var steps: [String] = []
        try await CRUDDirectMessageCloseFlow.run(
            serverDelete: { steps.append("serverDelete") },
            removeLocal: { steps.append("removeLocal") },
            refresh: { steps.append("refresh") })
        XCTAssertEqual(steps, ["serverDelete", "removeLocal", "refresh"],
                       "私聊关闭必须先服务端删除，成功后才移除本地并刷新")
        XCTAssertTrue(CRUDEntryRules.directMessageCloseHint().contains("服务端删除"))
        XCTAssertTrue(CRUDEntryRules.directMessageCloseHint().contains("归档"))
    }

    func test271ReworkDirectMessageCloseFailureKeepsLocalRow() async {
        var steps: [String] = []
        do {
            try await CRUDDirectMessageCloseFlow.run(
                serverDelete: {
                    steps.append("serverDelete")
                    throw NSError(domain: "test271", code: 1)
                },
                removeLocal: { steps.append("removeLocal") },
                refresh: { steps.append("refresh") })
            XCTFail("服务端删除失败必须抛错")
        } catch {
            XCTAssertEqual(steps, ["serverDelete"],
                           "失败时本地行保留、不刷新、不假装关闭成功")
        }
    }

    func test271ReworkChannelDeleteDecisionByRealRole() {
        // owner 进确认，文案是删除承诺+服务端校验
        guard case .confirm(let ownerHint) =
                CRUDEntryRules.channelDeleteDecision(myRole: "owner") else {
            return XCTFail("owner 应进删除确认")
        }
        XCTAssertTrue(ownerHint.contains("无法撤销"))
        // 非 owner / 无角色只给说明，不进确认
        for role in ["member", "admin", nil] as [String?] {
            guard case .denied(let hint) =
                    CRUDEntryRules.channelDeleteDecision(myRole: role) else {
                return XCTFail("非 owner 不应进删除确认: \(String(describing: role))")
            }
            XCTAssertTrue(hint.contains("只有频道 owner"))
            XCTAssertTrue(hint.contains("归档"))
        }
        // 确认弹窗文案随真实角色变化，不是硬编码 owner
        XCTAssertNotEqual(
            CRUDEntryRules.channelDeleteConfirmationHint(myRole: "owner"),
            CRUDEntryRules.channelDeleteConfirmationHint(myRole: "member"))
        XCTAssertEqual(
            CRUDEntryRules.channelDeleteConfirmationHint(myRole: nil),
            CRUDEntryRules.channelDeleteDeniedHint(myRole: nil))
    }

    func testLocalChannelDeleteBypassesOwnerGate() {
        // 本地残留频道（云端报不存在、无 owner 角色）机主直接删本地记录
        for role in ["member", nil] as [String?] {
            guard case .confirm(let hint) = CRUDEntryRules.channelDeleteDecision(
                myRole: role, isLocal: true) else {
                return XCTFail("本地频道应进删除确认: \(String(describing: role))")
            }
            XCTAssertTrue(hint.contains("本地频道"))
            XCTAssertTrue(CRUDEntryRules.canDeleteChannel(myRole: role, isLocal: true))
        }
        // 云端非 owner 仍拒绝
        guard case .denied = CRUDEntryRules.channelDeleteDecision(
            myRole: nil, isLocal: false) else {
            return XCTFail("云端无角色不应进删除确认")
        }
    }

    func testMachineOwnerDeletesCloudChannelWithoutOwnerRole() {
        // 机主就是 owner：云端频道角色查不到/非 owner 也进删除确认
        for role in ["member", nil] as [String?] {
            guard case .confirm(let hint) = CRUDEntryRules.channelDeleteDecision(
                myRole: role, isLocal: false, isMachineOwner: true) else {
                return XCTFail("机主删云端频道应进删除确认: \(String(describing: role))")
            }
            XCTAssertTrue(hint.contains("机主可删除云端频道"))
            XCTAssertTrue(CRUDEntryRules.canDeleteChannel(
                myRole: role, isLocal: false, isMachineOwner: true))
        }
        // 非机主非 owner 仍拒绝
        guard case .denied = CRUDEntryRules.channelDeleteDecision(
            myRole: nil, isLocal: false, isMachineOwner: false) else {
            return XCTFail("非机主无角色不应进删除确认")
        }
    }

    func test271ReworkSeatRowMenuActionsInvokeManageAndDelete() {
        XCTAssertEqual(CRUDEntryRules.seatRowMenuLabels(), ["管理席位", "删除席位"])
        var invoked: [String] = []
        let actions = [
            CRUDMenuAction(id: "manage", label: CRUDEntryRules.manageLabel(.seat),
                           systemImage: "slider.horizontal.3") { invoked.append("manage") },
            CRUDMenuAction(id: "delete", label: CRUDEntryRules.deleteLabel(.seat),
                           systemImage: "trash", isDestructive: true) { invoked.append("delete") },
        ]
        XCTAssertEqual(actions.map(\.label), CRUDEntryRules.seatRowMenuLabels())
        XCTAssertFalse(actions[0].isDestructive)
        XCTAssertTrue(actions[1].isDestructive)
        actions.forEach { $0.action() }
        XCTAssertEqual(invoked, ["manage", "delete"], "席位菜单两项都必须可触发")
    }

    func test270MessageCenterMenuLabelIsExactlyFourChars() {
        let entry = EntryRegistry.ENTRIES.first { $0.id == "feature_message_center" }
        XCTAssertEqual(entry?.title, "消息中心")
        XCTAssertEqual(FlagshipRoutes.all.first { $0.id == "notifications" }?.title, "消息中心")
    }

    // 双端对齐整顿 iOS 六项（20261215align1）纯逻辑断言。
    func testAlign1AgentPickerLabelsMatchAndroid() {
        var cli = AgentRecord(agentId: "cli", displayName: "CLI", kind: .device, access: .cli, brainKind: "AGENT_RUNTIME")
        XCTAssertEqual(AgentPickerLabels.placeLabel(cli), "本地")
        cli.deviceId = "mac-1"
        XCTAssertEqual(AgentPickerLabels.placeLabel(cli), "远程设备 · mac-1")
        var platform = AgentRecord(agentId: "p", displayName: "P", kind: .cloud, access: .webhook, brainKind: "NONE")
        platform.platformAgentId = "muse1"
        XCTAssertEqual(AgentPickerLabels.subtitle(platform, isDefault: false), "平台 Agent · 云端")
        platform.platformHost = "example.invalid"
        XCTAssertEqual(AgentPickerLabels.placeLabel(platform), "云端 · example.invalid")
        let cloud = AgentRecord(agentId: "c", displayName: "C", kind: .cloud, access: .api, brainKind: "MODEL_API")
        XCTAssertEqual(AgentPickerLabels.subtitle(cloud, isDefault: true), "云端 Agent · 云端 · 默认 Agent")
        XCTAssertFalse(AgentPickerLabels.subtitle(cloud, isDefault: false).contains("本地/云端"))
        XCTAssertEqual(AgentPickerLabels.setDefaultLabel(isDefault: true), "已设为默认")
        XCTAssertEqual(AgentPickerLabels.setDefaultLabel(isDefault: false), "设为默认")
        XCTAssertEqual(AgentPickerLabels.kindLabel(cli), "设备 Agent")
        XCTAssertEqual(AgentPickerLabels.title(cloud), "C")
        var chatOnly = cloud
        chatOnly.dispatchable = false
        XCTAssertEqual(AgentPickerLabels.title(chatOnly), "C（仅对话）")
        cli.deviceId = ""
        XCTAssertEqual(AgentPickerLabels.placeLabel(cli), "本地", "空 deviceId 不得拼出远程设备标签")
        platform.platformHost = ""
        XCTAssertEqual(AgentPickerLabels.placeLabel(platform), "云端", "空 host 不得拼出云端后缀")
        let subscription = AgentRecord(agentId: "s", displayName: "S", kind: .cloud, access: .cli, brainKind: "SUBSCRIPTION")
        XCTAssertEqual(AgentPickerLabels.placeLabel(subscription), "本地")
        let localModel = AgentRecord(agentId: "lm", displayName: "LM", kind: .localModel, access: .cli, brainKind: "NONE")
        XCTAssertEqual(AgentPickerLabels.placeLabel(localModel), "本地", "本地模型不得标成云端")
    }

    func testAlign1SupervisionBadgeAndOwnerRoster() {
        XCTAssertEqual(ControlHomeView.supervisionBadgeText(totalSeats: nil), "— 席")
        XCTAssertEqual(ControlHomeView.supervisionBadgeText(totalSeats: 5), "5 席")
        XCTAssertEqual(ControlHomeView.supervisionBadgeText(totalSeats: 5, stalledSeats: 2), "5 席 · 2 停摆")
        XCTAssertEqual(ControlHomeView.supervisionBadgeText(totalSeats: 0), "0 席")
        XCTAssertEqual(ControlHomeView.supervisionBadgeText(totalSeats: 5, stalledSeats: 0), "5 席")
        XCTAssertEqual(ControlHomeView.supervisionBadgeText(totalSeats: nil, stalledSeats: 3), "— 席", "未配置时不得用停摆数顶出席位数")
        XCTAssertEqual(ControlHomeView.supervisionBadgeText(totalSeats: 5, stalledSeats: -1), "5 席", "负停摆数按无停摆处理")
        XCTAssertTrue(LocalChannelService.isOwnerSeatID("local-app"))
        XCTAssertTrue(LocalChannelService.isOwnerSeatID("app"))
        XCTAssertFalse(LocalChannelService.isOwnerSeatID("muse1"))
        XCTAssertFalse(LocalChannelService.isOwnerSeatID(""))
        XCTAssertFalse(LocalChannelService.isOwnerSeatID("local-app-2"))
    }

    func testControl34EventsAndUsageImplementedLikeAndroid() {
        // 双端对齐（控制34项核查）：事件页与用量页双端均有真落点，
        // iOS 注册表与能力表须与安卓同为已实现，不得标待开发/待适配。
        let events = EntryRegistry.find("feature_events_notifications")
        XCTAssertEqual(events?.title, "事件页 · 任务状态轨迹")
        XCTAssertEqual(events?.status, .implemented)
        XCTAssertNil(events?.todoMessage)
        XCTAssertEqual(events?.routeId, "activity")
        let usage = EntryRegistry.find("feature_usage_cost")
        XCTAssertEqual(usage?.status, .implemented)
        XCTAssertNil(usage?.todoMessage)
        XCTAssertEqual(usage?.routeId, "usage")
        XCTAssertEqual(EntryRegistry.validate(), [])
        let caps = AppFlagshipCapabilities(appState: nil)
        XCTAssertEqual(caps.status(for: "usage").state, .implementedUnverified)
        XCTAssertEqual(caps.status(for: "activity").state, .implementedUnverified)
        // 控制分组复核（2026-12-26）：本测试锁定事件页/用量页双端已实现口径，
        // 与安卓 EntryRegistryTest 对应断言互为镜像，防止再次漂移为待开发。
    }

    func testAlign1DirectMessageEntryImplemented() {
        let entry = EntryRegistry.find("feature_direct_message")
        XCTAssertEqual(entry?.status, .implemented)
        XCTAssertNil(entry?.todoMessage)
        XCTAssertEqual(EntryRegistry.validate(), [])
        let caps = AppFlagshipCapabilities(appState: nil)
        XCTAssertEqual(caps.status(for: "supervision").state, .implementedUnverified)
        XCTAssertEqual(caps.status(for: "notifications").state, .implementedUnverified)
        XCTAssertEqual(caps.status(for: "devices").state, .implementedUnverified)
        XCTAssertEqual(caps.status(for: "devicedetail").state, .implementedUnverified)
        XCTAssertEqual(caps.status(for: "modelroute").state, .implementedUnverified)
    }

    #if canImport(UIKit)
    @MainActor
    func testAll70FlagshipRoutesRenderInSimulatorHostingController() {
        let appState = AppState()
        let chatModel = appState.chat
        let caps = AppFlagshipCapabilities(appState: appState)

        // 挂载顶层 Claude 风格无 Tab 壳层与 4 父级抽屉
        let shellHost = UIHostingController(rootView: FlagshipShellView(appState: appState, chatModel: chatModel))
        shellHost.loadViewIfNeeded()
        shellHost.view.frame = CGRect(x: 0, y: 0, width: 393, height: 852)
        shellHost.view.setNeedsLayout()
        shellHost.view.layoutIfNeeded()
        XCTAssertEqual(shellHost.view.bounds.width, 393)

        // 逐屏挂载全部 70 个路由的原生 SwiftUI 页面并执行布局渲染
        for route in FlagshipRoutes.all {
            let destView = NavigationStack {
                FlagshipRouteDestinationView(
                    route: route,
                    appState: appState,
                    chatModel: chatModel,
                    capabilities: caps,
                    onNavigateRoute: { _ in }
                )
            }
            let host = UIHostingController(rootView: destView)
            host.loadViewIfNeeded()
            host.view.frame = CGRect(x: 0, y: 0, width: 393, height: 852)
            host.view.setNeedsLayout()
            host.view.layoutIfNeeded()
            XCTAssertEqual(host.view.bounds.size, CGSize(width: 393, height: 852), "路由 \(route.id) 在模拟器 UIHostingController 中挂载布局失败")
        }
    }
    @MainActor
    func testComposerAuxiliaryOverlayHiddenIsZeroHeightAndComposerDoesNotMove() {
        // 输入框防抖真布局：辅助行悬浮叠消息区底部；全隐时整层
        // 不渲染（零高、无背景、不抢点按），显隐前后输入框位置不变。
        func overlayHeight(visible: Bool) -> CGFloat {
            let host = UIHostingController(
                rootView: DialogComposerAuxiliaryOverlay(isVisible: visible) {
                    Text("Funk 正在输入…").font(.caption2)
                }
            )
            return host.sizeThatFits(
                in: CGSize(width: 320, height: 600)
            ).height
        }
        XCTAssertEqual(overlayHeight(visible: false), 0, accuracy: 0.5)
        XCTAssertGreaterThan(overlayHeight(visible: true), 0)

        func totalHeight(auxiliaryVisible: Bool) -> CGFloat {
            let host = UIHostingController(
                rootView: VStack(spacing: 0) {
                    Color.clear
                        .frame(height: 400)
                        .overlay(alignment: .bottom) {
                            DialogComposerAuxiliaryOverlay(
                                isVisible: auxiliaryVisible
                            ) {
                                Text("Funk 正在输入…").font(.caption2)
                            }
                        }
                    Text("输入框").frame(height: 44)
                }
            )
            return host.sizeThatFits(
                in: CGSize(width: 320, height: 1000)
            ).height
        }
        XCTAssertEqual(totalHeight(auxiliaryVisible: false), 444, accuracy: 0.5)
        XCTAssertEqual(
            totalHeight(auxiliaryVisible: true),
            totalHeight(auxiliaryVisible: false),
            accuracy: 0.5
        )
    }

    @MainActor
    func testChannelRouteComposerFrameStableAcrossAuxiliaryStates() {
        // 真实频道路由布局回归（审查打回补齐）：挂载生产
        // ChannelDetailWorkspaceView（非通用容器），播种 typing/
        // @候选/topic 三类辅助行分别与组合出现，采集真实
        // channel.composer.input 的 frame，断言 minY/尺寸不变；
        // 并以渲染像素证明辅助层确实画在输入区上方条带内、
        // 全隐时条带无覆盖（不遮列表尾部）。
        struct Scenario {
            let name: String
            let text: String
            let typing: String?
            let topicRootId: String?
            let seeds: [String]
            let expectAuxiliary: Bool
        }
        let scenarios: [Scenario] = [
            Scenario(name: "baseline", text: "", typing: nil,
                     topicRootId: nil, seeds: [], expectAuxiliary: false),
            Scenario(name: "typing", text: "", typing: "Funk",
                     topicRootId: nil, seeds: [], expectAuxiliary: true),
            Scenario(name: "mention+topic", text: "@", typing: nil,
                     topicRootId: nil, seeds: ["Funk", "Muse"],
                     expectAuxiliary: true),
            Scenario(name: "topic", text: "", typing: nil,
                     topicRootId: "root-1", seeds: [],
                     expectAuxiliary: true),
            Scenario(name: "combined", text: "@", typing: "Funk",
                     topicRootId: "root-1", seeds: ["Funk", "Muse"],
                     expectAuxiliary: true),
        ]

        func measure(_ scenario: Scenario) -> (frame: CGRect, darkPixels: Int) {
            let appState = AppState()
            let view = ChannelDetailWorkspaceView(
                appState: appState,
                channelItem: ChannelItem(id: "ch-jitter-test", name: "抖动回归"),
                embedded: true,
                initialComposerText: scenario.text,
                initialTypingSenderName: scenario.typing,
                initialActiveTopicThreadRootId: scenario.topicRootId,
                mentionCandidateNamesSeed: scenario.seeds
            )
            let host = UIHostingController(rootView: NavigationStack { view })
            let window = UIWindow(
                frame: CGRect(x: 0, y: 0, width: 393, height: 852)
            )
            window.rootViewController = host
            window.makeKeyAndVisible()
            host.view.setNeedsLayout()
            host.view.layoutIfNeeded()
            RunLoop.main.run(until: Date(timeIntervalSinceNow: 0.05))
            host.view.layoutIfNeeded()

            func findInput(_ root: UIView) -> UIView? {
                if root.accessibilityIdentifier == "channel.composer.input" {
                    return root
                }
                for sub in root.subviews {
                    if let found = findInput(sub) { return found }
                }
                return nil
            }
            func findTextField(_ root: UIView) -> UITextField? {
                if let field = root as? UITextField,
                   (field.placeholder ?? "").contains("给频道") {
                    return field
                }
                for sub in root.subviews {
                    if let found = findTextField(sub) { return found }
                }
                return nil
            }
            guard let input = findInput(host.view) ?? findTextField(host.view)
            else {
                XCTFail("场景 \(scenario.name)：未找到 channel.composer.input")
                window.isHidden = true
                return (.zero, 0)
            }
            let frame = input.convert(input.bounds, to: host.view)

            // 渲染整页，数输入区上方条带内的深色像素：辅助行
            // （正在输入/@候选/话题提示文字）画在此条带内；
            // 全隐时条带只有页面底色，无覆盖层。
            let format = UIGraphicsImageRendererFormat()
            format.scale = 1
            let renderer = UIGraphicsImageRenderer(
                bounds: host.view.bounds, format: format
            )
            let image = renderer.image { _ in
                host.view.drawHierarchy(
                    in: host.view.bounds, afterScreenUpdates: true
                )
            }
            var darkPixels = 0
            if let cg = image.cgImage {
                let width = 393
                let height = 852
                var pixels = [UInt8](repeating: 0, count: width * height * 4)
                if let context = CGContext(
                    data: &pixels, width: width, height: height,
                    bitsPerComponent: 8, bytesPerRow: width * 4,
                    space: CGColorSpaceCreateDeviceRGB(),
                    bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
                ) {
                    context.draw(
                        cg, in: CGRect(x: 0, y: 0, width: width, height: height)
                    )
                    let stripTop = max(0, Int(frame.minY) - 140)
                    let stripBottom = max(stripTop, Int(frame.minY) - 52)
                    for y in stripTop..<stripBottom {
                        // 位图缓冲行序与 UIKit 一致（首行在上），
                        // 直接按 y 取行；此前翻转取到了页眉条带。
                        let row = y
                        for x in 8..<280 {
                            let offset = (row * width + x) * 4
                            let r = Double(pixels[offset]) / 255
                            let g = Double(pixels[offset + 1]) / 255
                            let b = Double(pixels[offset + 2]) / 255
                            if 0.299 * r + 0.587 * g + 0.114 * b < 0.65 {
                                darkPixels += 1
                            }
                        }
                    }
                }
            }
            window.isHidden = true
            return (frame, darkPixels)
        }

        let baseline = measure(scenarios[0])
        XCTAssertGreaterThan(baseline.frame.width, 0)
        XCTAssertLessThan(
            baseline.darkPixels, 250,
            "全隐时辅助条带不应有整层覆盖，实测 \(baseline.darkPixels)"
        )
        for scenario in scenarios.dropFirst() {
            let result = measure(scenario)
            XCTAssertEqual(
                result.frame.minY, baseline.frame.minY, accuracy: 0.5,
                "场景 \(scenario.name)：输入框 minY 被辅助行顶动"
            )
            XCTAssertEqual(
                result.frame.height, baseline.frame.height, accuracy: 0.5,
                "场景 \(scenario.name)：输入框高度变化"
            )
            XCTAssertEqual(
                result.frame.width, baseline.frame.width, accuracy: 0.5,
                "场景 \(scenario.name)：输入框宽度变化"
            )
            if scenario.expectAuxiliary {
                XCTAssertGreaterThan(
                    result.darkPixels, baseline.darkPixels + 20,
                    "场景 \(scenario.name)：辅助行未渲染在输入区上方条带"
                        + "（基线 \(baseline.darkPixels)，实测 \(result.darkPixels)）"
                )
            }
        }
    }
    #endif
}

