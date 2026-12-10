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
        var ch = V5ChannelItem(id: "c1", name: "架构设计", topic: "内核与边界讨论", isPrivate: true)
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

    func testControlRulingBadgesParity() {
        // 1. Agent 含本机 App
        XCTAssertEqual(ControlRulingBadges.agentBadge(remoteAgentCount: 0), "1 个 Agent")
        XCTAssertEqual(ControlRulingBadges.agentBadge(remoteAgentCount: 2), "3 个 Agent")

        // 2. 监督全量
        XCTAssertEqual(ControlRulingBadges.supervisionBadge(totalSeats: nil, stalledSeats: 0), "看板")
        XCTAssertEqual(ControlRulingBadges.supervisionBadge(totalSeats: 5, stalledSeats: 0), "5 席")
        XCTAssertEqual(ControlRulingBadges.supervisionBadge(totalSeats: 5, stalledSeats: 2), "5 席 · 2 停摆")

        // 3. MCP 以 tools/list 为准
        XCTAssertEqual(ControlRulingBadges.mcpBadge(hasToken: false, toolsListCount: nil, probeFailed: false), "未配 Token")
        XCTAssertEqual(ControlRulingBadges.mcpBadge(hasToken: true, toolsListCount: nil, probeFailed: false), "待探测")
        XCTAssertEqual(ControlRulingBadges.mcpBadge(hasToken: true, toolsListCount: nil, probeFailed: true), "探测失败")
        XCTAssertEqual(ControlRulingBadges.mcpBadge(hasToken: true, toolsListCount: 12, probeFailed: false), "12 项工具")

        // 4. 用量角标真实来源（绝不写死「待开发」）
        XCTAssertEqual(ControlRulingBadges.usageBadge(usageEventCount: 0), "本机记录")
        XCTAssertNotEqual(ControlRulingBadges.usageBadge(usageEventCount: 0), "待开发")
        XCTAssertEqual(ControlRulingBadges.usageBadge(usageEventCount: 7), "7 次调用")

        // 5. 路由统一
        XCTAssertEqual(ControlRulingBadges.taskCenterRouteId, "tasks")
        XCTAssertEqual(ControlRulingBadges.messageCenterRouteId, "notifications")
    }

    func testFlagshipRouteResolverUnifiesRootAndSubRoutes() {
        XCTAssertEqual(FlagshipRouteResolver.resolve("dashboard"), .rootMenu(.control))
        XCTAssertEqual(FlagshipRouteResolver.resolve("control"), .rootMenu(.control))
        XCTAssertEqual(FlagshipRouteResolver.resolve("console"), .rootMenu(.control))
        XCTAssertEqual(FlagshipRouteResolver.resolve("channels"), .rootMenu(.channels))
        XCTAssertEqual(FlagshipRouteResolver.resolve("settings-root"), .settings)

        if case .destination(let msgRoute) = FlagshipRouteResolver.resolve("message_center") {
            XCTAssertEqual(msgRoute.id, "notifications")
        } else {
            XCTFail("message_center 应统一解析到 notifications 消息中心路由")
        }

        if case .destination(let pendingRoute) = FlagshipRouteResolver.resolve("tasks:pending-approvals") {
            XCTAssertEqual(pendingRoute.id, "tasks")
            XCTAssertTrue(pendingRoute.showPendingApprovals)
        } else {
            XCTFail("tasks:pending-approvals 应解析到任务中心待审批视图")
        }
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
    #endif
}
