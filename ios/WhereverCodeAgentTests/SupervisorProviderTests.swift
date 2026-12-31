// 五类监督面分类：排队/待审/僵尸/在办/待决（与 Android 同口径；queued 以 task_counts 为准）
// WhereverCode Agent — iOS
//
// 监督 provider 契约单测（审计跟进 F-1）：
// 1. mock MCP client 覆盖：工具名 supervision_card、空参数调用、返回快照到模型的映射；
// 2. scope 分支：owner/coordinator 可见、Agent 拒绝的响应在 App 侧的处理；
// 3. 催办前置条件：无当前任务的席位不允许发送催办；
// 4. 阈值边界：300 秒边界不判停摆/超过判停摆，600 秒边界不告急/低于告急；
// 5. device_groups 缺失或滞后时的兜底解析；
// 6. 监督增量缓存：种子不整页 load、有效空快照覆盖、失败保留、游标/liveFeed 回写重建续接。

import Foundation
import XCTest
@testable import WhereverCodeAgent

final class SupervisorProviderTests: XCTestCase {
    @MainActor
    func testViewModelSeedsFromCacheWithoutFullReload() {
        SupervisorSnapshotCache.clearForTest()
        defer { SupervisorSnapshotCache.clearForTest() }
        let seat = SupervisorSeat(id: "agy", name: "AGY", presenceState: "online", lastActionAt: nil, currentTask: nil, queuedCount: 0)
        SupervisorSnapshotCache.lastSnapshot = SupervisorSnapshot(seats: [seat], summary: SupervisorSummary(totalSeats: 1, workingTasks: 0, reviewingTasks: 0, needsDecisionTasks: 0, queuedTasks: 0, stalledSeats: 0))
        SupervisorSnapshotCache.lastSeq = 42
        struct EmptyProvider: SupervisorDataProvider {
            func loadSnapshot() async throws -> SupervisorSnapshot { SupervisorSnapshot(seats: [], summary: .empty) }
        }
        let vm = SupervisorDashboardViewModel(provider: EmptyProvider())
        XCTAssertEqual(vm.seats.count, 1)
        XCTAssertFalse(vm.isLoading)
        XCTAssertEqual(vm.lastSeq, 42)
    }

    private final class CacheTestProvider: SupervisorDataProvider, @unchecked Sendable {
        var calls = 0
        var snapshotToReturn: SupervisorSnapshot
        var errorToThrow: Error?
        var observedAfterSeqs: [Int64] = []
        var continuation: AsyncStream<SupervisionStreamSignal>.Continuation?

        init(snapshot: SupervisorSnapshot) { snapshotToReturn = snapshot }

        func loadSnapshot() async throws -> SupervisorSnapshot {
            calls += 1
            if let errorToThrow { throw errorToThrow }
            return snapshotToReturn
        }

        func observeSupervisionEvents(afterSeq: Int64, projectID: String?) -> AsyncStream<SupervisionStreamSignal>? {
            observedAfterSeqs.append(afterSeq)
            return AsyncStream { continuation in self.continuation = continuation }
        }
    }

    private func cacheSeatSnapshot() -> SupervisorSnapshot {
        let seat = SupervisorSeat(id: "agy", name: "AGY", presenceState: "online", lastActionAt: nil, currentTask: nil, queuedCount: 0)
        return SupervisorSnapshot(seats: [seat], summary: SupervisorSummary(totalSeats: 1, workingTasks: 0, reviewingTasks: 0, needsDecisionTasks: 0, queuedTasks: 0, stalledSeats: 0))
    }

    @MainActor
    func testNoCacheKeepsFirstLoadingAndFailureDoesNotSeedCache() async {
        SupervisorSnapshotCache.clearForTest()
        defer { SupervisorSnapshotCache.clearForTest() }
        let provider = CacheTestProvider(snapshot: SupervisorSnapshot(seats: [], summary: .empty))
        provider.errorToThrow = NSError(domain: "CacheTest", code: 1, userInfo: [NSLocalizedDescriptionKey: "boom"])
        let vm = SupervisorDashboardViewModel(provider: provider)
        // 无缓存：保留首次加载态，构造不触发 load。
        XCTAssertTrue(vm.isLoading)
        XCTAssertEqual(provider.calls, 0)
        await vm.refresh()
        XCTAssertEqual(provider.calls, 1)
        XCTAssertFalse(vm.isLoading)
        XCTAssertNil(vm.snapshot)
        XCTAssertNil(SupervisorSnapshotCache.lastSnapshot)
    }

    @MainActor
    func testEmptySnapshotOverwritesCacheAndFailureRetainsIt() async {
        SupervisorSnapshotCache.clearForTest()
        defer { SupervisorSnapshotCache.clearForTest() }
        SupervisorSnapshotCache.lastSnapshot = cacheSeatSnapshot()
        SupervisorSnapshotCache.lastSeq = 42
        SupervisorSnapshotCache.lastToolSeq = 7
        SupervisorSnapshotCache.lastLiveFeed = [
            SupervisionLiveFeedItem(id: "feed-1", type: .taskProgress, seq: 42, summary: "旧流水")
        ]
        let provider = CacheTestProvider(snapshot: SupervisorSnapshot(seats: [], summary: .empty))
        let vm = SupervisorDashboardViewModel(provider: provider)
        XCTAssertEqual(vm.seats.count, 1)
        XCTAssertFalse(vm.isLoading)
        XCTAssertEqual(provider.calls, 0)

        // 合法空快照覆盖旧缓存，游标/liveFeed 同步保留。
        await vm.refresh()
        XCTAssertEqual(provider.calls, 1)
        XCTAssertEqual(vm.seats.count, 0)
        XCTAssertEqual(SupervisorSnapshotCache.lastSnapshot?.seats.count, 0)
        XCTAssertEqual(SupervisorSnapshotCache.lastSeq, 42)
        XCTAssertEqual(SupervisorSnapshotCache.lastToolSeq, 7)
        XCTAssertEqual(SupervisorSnapshotCache.lastLiveFeed.count, 1)

        // 增量刷新失败保留上次有效快照与缓存，只报错误。
        provider.errorToThrow = NSError(domain: "CacheTest", code: 2, userInfo: [NSLocalizedDescriptionKey: "boom"])
        await vm.refresh()
        XCTAssertEqual(provider.calls, 2)
        XCTAssertEqual(vm.seats.count, 0)
        XCTAssertNotNil(vm.errorText)
        XCTAssertEqual(SupervisorSnapshotCache.lastSnapshot?.seats.count, 0)

        // 重建以有效空快照种子启动：非 loading、游标/liveFeed 续接、构造不 load。
        let rebuilt = SupervisorDashboardViewModel(provider: provider)
        XCTAssertEqual(rebuilt.seats.count, 0)
        XCTAssertFalse(rebuilt.isLoading)
        XCTAssertEqual(rebuilt.lastSeq, 42)
        XCTAssertEqual(rebuilt.lastToolSeq, 7)
        XCTAssertEqual(rebuilt.liveFeed.count, 1)
        XCTAssertEqual(provider.calls, 2)
    }

    @MainActor
    func testEventStreamPersistsCursorsLiveFeedAndRebuildResumes() async {
        SupervisorSnapshotCache.clearForTest()
        defer { SupervisorSnapshotCache.clearForTest() }
        SupervisorSnapshotCache.lastSnapshot = cacheSeatSnapshot()
        SupervisorSnapshotCache.lastSeq = 10
        SupervisorSnapshotCache.lastToolSeq = 5
        let provider = CacheTestProvider(snapshot: cacheSeatSnapshot())
        let vm = SupervisorDashboardViewModel(provider: provider, eventRefreshDebounceNs: 0)
        vm.setVisible(true)
        for _ in 0..<200 {
            if provider.calls >= 1 { break }
            await Task.yield()
        }
        XCTAssertEqual(provider.observedAfterSeqs, [10])
        XCTAssertEqual(provider.calls, 1)
        XCTAssertNotNil(provider.continuation)

        // 事件流推进 seq/toolSeq 并产生 liveFeed：三者回写缓存，toolCall 不触发快照拉取。
        provider.continuation?.yield(.event(SupervisionStreamEvent(
            type: .toolCall, seq: 11, toolSeq: 7, agentID: "agy",
            summary: "工具推进", nextAfterToolSeq: 9
        )))
        for _ in 0..<200 {
            if SupervisorSnapshotCache.lastSeq == 11 { break }
            await Task.yield()
        }
        XCTAssertEqual(SupervisorSnapshotCache.lastSeq, 11)
        XCTAssertEqual(SupervisorSnapshotCache.lastToolSeq, 9)
        XCTAssertTrue(SupervisorSnapshotCache.lastLiveFeed.contains { $0.summary == "工具推进" })
        XCTAssertEqual(provider.calls, 1)

        // 心跳只推进游标：不拉快照，游标仍回写。
        provider.continuation?.yield(.event(SupervisionStreamEvent(
            type: .heartbeat, seq: 12, toolSeq: 10
        )))
        for _ in 0..<200 {
            if SupervisorSnapshotCache.lastSeq == 12 { break }
            await Task.yield()
        }
        XCTAssertEqual(SupervisorSnapshotCache.lastSeq, 12)
        XCTAssertEqual(SupervisorSnapshotCache.lastToolSeq, 10)
        XCTAssertEqual(provider.calls, 1)
        vm.setVisible(false)

        // 重建：快照/liveFeed/游标续接，构造不 load，可见时以新游标订阅。
        let rebuilt = SupervisorDashboardViewModel(provider: provider, eventRefreshDebounceNs: 0)
        XCTAssertEqual(rebuilt.seats.count, 1)
        XCTAssertFalse(rebuilt.isLoading)
        XCTAssertEqual(rebuilt.lastSeq, 12)
        XCTAssertEqual(rebuilt.lastToolSeq, 10)
        XCTAssertTrue(rebuilt.liveFeed.contains { $0.summary == "工具推进" })
        XCTAssertEqual(provider.calls, 1)
        rebuilt.setVisible(true)
        XCTAssertEqual(provider.observedAfterSeqs.last, 12)
        rebuilt.setVisible(false)
    }


    private struct RecordedMcpCall {
        let token: String
        let method: String
        let toolName: String
        let arguments: [String: Any]
    }

    private func toolSuccessEnvelope(_ payload: [String: Any]) throws -> Data {
        let payloadData = try JSONSerialization.data(withJSONObject: payload)
        let payloadText = String(data: payloadData, encoding: .utf8) ?? "{}"
        let envelope: [String: Any] = [
            "jsonrpc": "2.0",
            "id": "1",
            "result": [
                "content": [["type": "text", "text": payloadText]],
                "isError": false,
            ] as [String: Any],
        ]
        return try JSONSerialization.data(withJSONObject: envelope)
    }

    private func toolErrorEnvelope(_ message: String) throws -> Data {
        let envelope: [String: Any] = [
            "jsonrpc": "2.0",
            "id": "1",
            "result": [
                "content": [["type": "text", "text": message]],
                "isError": true,
            ] as [String: Any],
        ]
        return try JSONSerialization.data(withJSONObject: envelope)
    }

    private final class CallRecorder: @unchecked Sendable {
        private let lock = NSLock()
        private var storage: [RecordedMcpCall] = []

        func append(_ call: RecordedMcpCall) {
            lock.lock()
            storage.append(call)
            lock.unlock()
        }

        var calls: [RecordedMcpCall] {
            lock.lock()
            defer { lock.unlock() }
            return storage
        }
    }

    private func makeMockClient(
        token: String = "owner_token",
        recorder: CallRecorder? = nil,
        handler: @escaping (RecordedMcpCall) throws -> Data
    ) -> McpClient {
        McpClient(
            endpoint: URL(string: "https://platform.example.test/api/open/v1/mcp")!,
            tokenProvider: { token },
            localHandler: { bodyData, bearerToken in
                let obj = (try JSONSerialization.jsonObject(with: bodyData)) as? [String: Any] ?? [:]
                let method = obj["method"] as? String ?? ""
                let params = obj["params"] as? [String: Any] ?? [:]
                let call = RecordedMcpCall(
                    token: bearerToken,
                    method: method,
                    toolName: params["name"] as? String ?? "",
                    arguments: params["arguments"] as? [String: Any] ?? [:]
                )
                recorder?.append(call)
                return try handler(call)
            }
        )
    }

    // 1. mock MCP client：工具名 supervision_card、空参数调用、返回快照到模型的映射
    func testLoadSnapshotCallsSupervisionCardWithEmptyArgsAndMapsModel() async throws {
        let recorder = CallRecorder()
        let now = Date().timeIntervalSince1970
        let payload: [String: Any] = [
            "cards": [
                [
                    "agent_id": "agy",
                    "name": "AGY",
                    "presence": ["state": "online", "last_action_at": now - 30],
                    "current_task": [
                        "task_id": "task-1",
                        "title": "F-1 单测",
                        "state": "claimed",
                        "claimed_at": now - 600,
                        "lease_expires_at": now + 3600,
                        "last_progress_at": now - 60,
                    ] as [String: Any],
                    "queued_count": 2,
                    "stalled": false,
                    "lease_expiring": false,
                    "turn": [
                        "state": "running",
                        "stage": "tests",
                        "device_id": "xiaomi12",
                        "device_name": "Xiaomi 12",
                        "steps_total": 4,
                        "steps_done": 3,
                        "current_step": "run unit tests",
                        "message": "3/4 done",
                        "last_activity_at": now - 20,
                        "last_report_at": now - 10,
                        "stale": false,
                        "paused": false,
                        "online": true,
                        "healthy": true,
                        "agent_kind": "cli",
                        "task_id": "task-1",
                    ] as [String: Any],
                ] as [String: Any],
                [
                    "agent_id": "muse",
                    "name": "Muse",
                    "current_task": [
                        "task_id": "task-2",
                        "title": "审查",
                        "state": "reviewing",
                        "claimed_at": now - 1200,
                        "lease_expires_at": now + 3600,
                        "last_progress_at": now - 60,
                    ] as [String: Any],
                    "queued_count": 1,
                    "stalled": true,
                    "lease_expiring": false,
                ] as [String: Any],
                [
                    "agent_id": "codex",
                    "name": "Mac Codex",
                    "current_task": [
                        "task_id": "task-3",
                        "title": "待拍板",
                        "state": "needs_decision",
                        "claimed_at": now - 300,
                        "lease_expires_at": now + 3600,
                        "last_progress_at": now - 30,
                    ] as [String: Any],
                    "queued_count": 0,
                    "stalled": false,
                    "lease_expiring": false,
                ] as [String: Any],
            ],
            "device_groups": [
                [
                    "device_id": "xiaomi12",
                    "device_name": "Xiaomi 12",
                    "online": true,
                    "healthy": true,
                    "agent_count": 1,
                    "active_agent_count": 1,
                    "last_report_at": now - 10,
                    "stale": false,
                    "agents": [
                        [
                            "agent_id": "agy",
                            "agent_name": "AGY",
                            "state": "running",
                            "stage": "tests",
                            "steps_total": 4,
                            "steps_done": 3,
                            "current_step": "run unit tests",
                            "message": "3/4 done",
                            "task_id": "task-1",
                        ] as [String: Any],
                    ],
                ] as [String: Any],
            ],
        ]

        let client = makeMockClient(recorder: recorder) { call in
            XCTAssertEqual(call.method, "tools/call")
            switch call.toolName {
            case "supervision_card":
                XCTAssertTrue(call.arguments.isEmpty, "supervision_card must be called with empty arguments")
                return try self.toolSuccessEnvelope(payload)
            case "list_tasks":
                XCTAssertEqual(call.arguments["state"] as? String, "needs_decision")
                XCTAssertEqual(call.arguments["limit"] as? Int, 50)
                return try self.toolSuccessEnvelope(["tasks": []])
            default:
                XCTFail("Unexpected tool call: \(call.toolName)")
                return try self.toolSuccessEnvelope([:])
            }
        }
        let provider = PlatformSupervisorProvider(client: client, channelID: "ch-team")
        let snapshot = try await provider.loadSnapshot()

        let calls = recorder.calls
        XCTAssertEqual(calls.count, 2)
        XCTAssertEqual(calls[0].toolName, "supervision_card")
        XCTAssertTrue(calls[0].arguments.isEmpty)
        XCTAssertEqual(calls[1].toolName, "list_tasks")
        XCTAssertEqual(calls[1].arguments["state"] as? String, "needs_decision")
        XCTAssertEqual(calls[1].arguments["limit"] as? Int, 50)

        XCTAssertEqual(snapshot.seats.count, 3)
        let agy = try XCTUnwrap(snapshot.seats.first(where: { $0.id == "agy" }))
        XCTAssertEqual(agy.name, "AGY")
        XCTAssertEqual(agy.presenceState, "online")
        XCTAssertEqual(agy.currentTask?.id, "task-1")
        XCTAssertEqual(agy.currentTask?.title, "F-1 单测")
        XCTAssertEqual(agy.currentTask?.status, "claimed")
        XCTAssertEqual(agy.queuedCount, 2)
        XCTAssertEqual(agy.displayTurnState, "running")
        XCTAssertEqual(agy.displayStage, "tests")
        XCTAssertEqual(agy.deviceId, "xiaomi12")
        XCTAssertEqual(agy.deviceName, "Xiaomi 12")
        XCTAssertEqual(agy.verifiedProgressPercent, 75)
        XCTAssertEqual(agy.currentStep, "run unit tests")
        XCTAssertEqual(agy.progressMessage, "3/4 done")
        XCTAssertEqual(agy.turnTaskId, "task-1")
        XCTAssertFalse(agy.stalled)

        XCTAssertEqual(snapshot.deviceGroups.count, 1)
        let group = snapshot.deviceGroups[0]
        XCTAssertEqual(group.id, "xiaomi12")
        XCTAssertEqual(group.name, "Xiaomi 12")
        XCTAssertEqual(group.online, true)
        XCTAssertEqual(group.healthy, true)
        XCTAssertEqual(group.agentCount, 1)
        XCTAssertEqual(group.activeAgentCount, 1)
        XCTAssertFalse(group.stale)
        XCTAssertEqual(group.agents.count, 1)
        XCTAssertEqual(group.agents[0].id, "agy")
        XCTAssertEqual(group.agents[0].verifiedProgressPercent, 75)

        XCTAssertEqual(snapshot.summary.totalSeats, 3)
        XCTAssertEqual(snapshot.summary.workingTasks, 1)
        XCTAssertEqual(snapshot.summary.reviewingTasks, 1)
        XCTAssertEqual(snapshot.summary.needsDecisionTasks, 1)
        XCTAssertEqual(snapshot.summary.queuedTasks, 3)
        XCTAssertEqual(snapshot.summary.stalledSeats, 1)
    }

    // 2. scope 分支：owner/coordinator 可见、Agent 拒绝的响应在 App 侧的处理
    @MainActor
    func testScopeVisibilityAndAgentRejectionHandling() async throws {
        SupervisorSnapshotCache.clearForTest()
        let visiblePayload: [String: Any] = [
            "cards": [["agent_id": "agy", "name": "AGY", "queued_count": 0] as [String: Any]],
            "device_groups": [],
        ]

        for scopeToken in ["owner_tok", "coordinator_tok"] {
            let client = makeMockClient(token: scopeToken) { _ in
                try self.toolSuccessEnvelope(visiblePayload)
            }
            let provider = PlatformSupervisorProvider(client: client, channelID: "ch-team")
            let vm = SupervisorDashboardViewModel(provider: provider)
            await vm.refresh()
            XCTAssertNil(vm.errorText)
            XCTAssertEqual(vm.seats.count, 1)
            XCTAssertEqual(vm.seats[0].id, "agy")
        }

        let agentToken = "agent_secret_tok"
        let agentClient = makeMockClient(token: agentToken) { _ in
            try self.toolErrorEnvelope("请求失败：未知工具")
        }
        let agentProvider = PlatformSupervisorProvider(client: agentClient, channelID: "ch-team")

        do {
            _ = try await agentProvider.loadSnapshot()
            XCTFail("Agent scope rejection must throw McpError.serverError")
        } catch let err as McpError {
            XCTAssertEqual(err, .serverError("请求失败：未知工具"))
            XCTAssertFalse(err.message.contains(agentToken))
        }

        // 隔离无缓存拒绝场景：前段成功刷新已写进程缓存，有缓存时失败保留快照
        // 由增量缓存用例覆盖；此处验证无缓存拒绝不伪造空快照。
        SupervisorSnapshotCache.clearForTest()
        let vm = SupervisorDashboardViewModel(provider: agentProvider)
        await vm.refresh()
        XCTAssertNil(vm.snapshot, "Rejected refresh must not fabricate an empty snapshot")
        XCTAssertNotNil(vm.errorText, "Rejected refresh must preserve an error state")
        XCTAssertFalse((vm.errorText ?? "").contains(agentToken))
    }

    // 3. 催办前置条件：无当前任务的席位不允许发送催办；有任务才发帖
    func testNudgePreconditionBlocksSeatWithoutCurrentTask() async throws {
        let recorder = CallRecorder()
        let channelListPayload: [String: Any] = [
            "channels": [
                ["id": "ch-dm", "name": "DM", "kind": "dm"],
                ["id": "ch-team", "name": "Team", "kind": "group", "participants": ["busy-1"]],
            ] as [[String: Any]],
        ]
        let client = makeMockClient(recorder: recorder) { call in
            switch call.toolName {
            case "agent_channel_list":
                return try self.toolSuccessEnvelope(channelListPayload)
            case "agent_channel_post":
                return try self.toolSuccessEnvelope(["id": "msg-1"])
            default:
                XCTFail("Unexpected tool call: \(call.toolName)")
                return try self.toolSuccessEnvelope([:])
            }
        }
        let provider = PlatformSupervisorProvider(client: client, channelID: "ch-team")

        let idleSeat = SupervisorSeat(
            id: "idle-1",
            name: "IdleBot",
            presenceState: "online",
            lastActionAt: nil,
            currentTask: nil,
            queuedCount: 2
        )

        do {
            try await provider.nudge(seat: idleSeat)
            XCTFail("Seat without currentTask must not be allowed to nudge")
        } catch let err as NSError {
            XCTAssertEqual(err.domain, "Supervisor")
            XCTAssertEqual(err.code, -3)
            XCTAssertTrue(err.localizedDescription.contains("无任务"))
        }
        XCTAssertTrue(recorder.calls.isEmpty, "No MCP post should be sent when currentTask is nil")

        let busySeat = SupervisorSeat(
            id: "busy-1",
            name: "BusyBot",
            presenceState: "online",
            lastActionAt: nil,
            currentTask: SupervisorCurrentTask(
                id: "task-99",
                title: "修复构建",
                status: "claimed",
                claimedAt: Date().addingTimeInterval(-600),
                leaseExpiresAt: Date().addingTimeInterval(1800),
                lastProgressAt: Date().addingTimeInterval(-120)
            ),
            queuedCount: 0
        )
        try await provider.nudge(seat: busySeat)
        let calls = recorder.calls
        let postCall = try XCTUnwrap(calls.first(where: { $0.toolName == "agent_channel_post" }))
        XCTAssertEqual(postCall.arguments["channel_id"] as? String, "ch-team")
        let postedText = postCall.arguments["text"] as? String ?? ""
        XCTAssertTrue(postedText.contains("@BusyBot"))
        XCTAssertTrue(postedText.contains("修复构建"))

        // 未配置频道也必须拒绝且不发帖
        let emptyChannelRecorder = CallRecorder()
        let emptyChannelClient = makeMockClient(recorder: emptyChannelRecorder) { _ in
            try self.toolSuccessEnvelope(["id": "unexpected"])
        }
        let emptyChannelProvider = PlatformSupervisorProvider(client: emptyChannelClient, channelID: "")
        do {
            try await emptyChannelProvider.nudge(seat: busySeat)
            XCTFail("Empty channelID must not be allowed to nudge")
        } catch let err as NSError {
            XCTAssertEqual(err.domain, "Supervisor")
            XCTAssertEqual(err.code, -2)
        }
        XCTAssertTrue(emptyChannelRecorder.calls.isEmpty)

        // 非频道成员催办必须报错且不发帖
        let outsiderSeat = SupervisorSeat(
            id: "outsider-1",
            name: "OutsiderBot",
            presenceState: "online",
            lastActionAt: nil,
            currentTask: busySeat.currentTask,
            queuedCount: 0
        )
        let postsBefore = recorder.calls.filter { $0.toolName == "agent_channel_post" }.count
        do {
            try await provider.nudge(seat: outsiderSeat)
            XCTFail("Non-member seat must not be allowed to nudge")
        } catch let err as NSError {
            XCTAssertEqual(err.domain, "Supervisor")
            XCTAssertEqual(err.code, -4)
        }
        XCTAssertEqual(recorder.calls.filter { $0.toolName == "agent_channel_post" }.count, postsBefore)
    }

    // 4. 阈值边界：300 秒边界不判停摆/超过判停摆，600 秒边界不告急/低于告急
    func testThresholdBoundariesAt300SecondsAnd600Seconds() {
        XCTAssertEqual(SupervisorSpec.stalledAfterSeconds, 300)
        XCTAssertEqual(SupervisorSpec.leaseExpiringBeforeSeconds, 600)

        func makeSeat(
            lastProgressOffset: TimeInterval,
            leaseOffset: TimeInterval,
            cardStalled: Bool? = nil,
            cardLeaseExpiring: Bool? = nil
        ) -> SupervisorSeat {
            let now = Date()
            return SupervisorSeat(
                id: "s1",
                name: "Seat",
                presenceState: "online",
                lastActionAt: now,
                currentTask: SupervisorCurrentTask(
                    id: "t1",
                    title: "Boundary",
                    status: "claimed",
                    claimedAt: now.addingTimeInterval(-2000),
                    leaseExpiresAt: now.addingTimeInterval(leaseOffset),
                    lastProgressAt: now.addingTimeInterval(lastProgressOffset)
                ),
                queuedCount: 0,
                cardStalled: cardStalled,
                cardLeaseExpiring: cardLeaseExpiring
            )
        }

        // 客户端阈值计算：<=300 秒内不判停摆、>300 秒判停摆（留出 1s 余量避免 Date() 时钟漂移）
        XCTAssertFalse(makeSeat(lastProgressOffset: -299, leaseOffset: 3600).stalled)
        XCTAssertTrue(makeSeat(lastProgressOffset: -301, leaseOffset: 3600).stalled)

        // 客户端阈值计算：>=600 秒不告急、<600 秒且 >0 告急、<=0 已过期不判将尽
        XCTAssertFalse(makeSeat(lastProgressOffset: -10, leaseOffset: 601).leaseExpiring)
        XCTAssertTrue(makeSeat(lastProgressOffset: -10, leaseOffset: 599).leaseExpiring)
        XCTAssertFalse(makeSeat(lastProgressOffset: -10, leaseOffset: -10).leaseExpiring)

        // 服务端在精确 300s / 600s 边界下发的标记在模型中如实优先保留
        let exactBoundaryFromServer = SupervisorSeat(dict: [
            "agent_id": "exact",
            "name": "Exact",
            "current_task": [
                "task_id": "t-exact",
                "title": "Exact",
                "state": "claimed",
                "last_progress_at": Date().addingTimeInterval(-300).timeIntervalSince1970,
                "lease_expires_at": Date().addingTimeInterval(600).timeIntervalSince1970,
            ] as [String: Any],
            "stalled": false,
            "lease_expiring": false,
        ])
        XCTAssertEqual(exactBoundaryFromServer?.stalled, false)
        XCTAssertEqual(exactBoundaryFromServer?.leaseExpiring, false)

        let breachedFromServer = SupervisorSeat(dict: [
            "agent_id": "breached",
            "name": "Breached",
            "current_task": [
                "task_id": "t-breached",
                "title": "Breached",
                "state": "claimed",
                "last_progress_at": Date().addingTimeInterval(-301).timeIntervalSince1970,
                "lease_expires_at": Date().addingTimeInterval(599).timeIntervalSince1970,
            ] as [String: Any],
            "stalled": true,
            "stalled_minutes": 5,
            "lease_expiring": true,
        ])
        XCTAssertEqual(breachedFromServer?.stalled, true)
        XCTAssertEqual(breachedFromServer?.stalledMinutes, 5)
        XCTAssertEqual(breachedFromServer?.stalledText, "停摆 5 分钟")
        XCTAssertNil(exactBoundaryFromServer?.stalledText)
        XCTAssertEqual(breachedFromServer?.leaseExpiring, true)
    }

    // 5. device_groups 缺失或滞后时的兜底解析
    func testMissingOrStaleDeviceGroupsFallbackParsing() async throws {
        // 5a: 缺失 device_groups 键（旧服务端响应）
        let legacyClient = makeMockClient { _ in
            try self.toolSuccessEnvelope([
                "cards": [
                    ["agent_id": "agy", "name": "AGY", "queued_count": 1] as [String: Any],
                ],
            ])
        }
        let legacyProvider = PlatformSupervisorProvider(client: legacyClient, channelID: "ch-team")
        let legacySnap = try await legacyProvider.loadSnapshot()
        XCTAssertTrue(legacySnap.deviceGroups.isEmpty)
        XCTAssertEqual(legacySnap.seats.count, 1)
        XCTAssertNil(legacySnap.seats[0].presenceState)
        XCTAssertEqual(legacySnap.seats[0].displayTurnState, "idle")

        // 5b: device_groups 滞后（stale=true）、缺可选字段、含无效条目，且 turn.stale=true
        let staleClient = makeMockClient { _ in
            try self.toolSuccessEnvelope([
                "cards": [
                    [
                        "agent_id": "agy",
                        "name": "AGY",
                        "turn": [
                            "state": "running",
                            "stale": true,
                            "device_id": "dev-stale",
                        ] as [String: Any],
                    ] as [String: Any],
                ],
                "device_groups": [
                    ["device_name": "missing id skipped"] as [String: Any],
                    [
                        "device_id": "dev-stale",
                        "stale": true,
                        "agent_count": 1,
                        "active_agent_count": 0,
                        "agents": [
                            ["name": "missing agent_id skipped"] as [String: Any],
                            ["agent_id": "agy"] as [String: Any],
                        ],
                    ] as [String: Any],
                ],
            ])
        }
        let staleProvider = PlatformSupervisorProvider(client: staleClient, channelID: "ch-team")
        let staleSnap = try await staleProvider.loadSnapshot()
        XCTAssertEqual(staleSnap.seats[0].displayTurnState, "stale")
        XCTAssertEqual(staleSnap.deviceGroups.count, 1)
        let group = staleSnap.deviceGroups[0]
        XCTAssertEqual(group.id, "dev-stale")
        XCTAssertEqual(group.name, "dev-stale")
        XCTAssertTrue(group.stale)
        XCTAssertNil(group.online)
        XCTAssertNil(group.healthy)
        XCTAssertNil(group.lastReportAt)
        XCTAssertEqual(group.agents.count, 1)
        XCTAssertEqual(group.agents[0].id, "agy")
        XCTAssertEqual(group.agents[0].name, "agy")
    }

    func testRenameSeatIDCallsToolWithArgumentsAndMapsSuccessResult() async throws {
        let recorder = CallRecorder()
        let client = makeMockClient(recorder: recorder) { call in
            XCTAssertEqual(call.method, "tools/call")
            XCTAssertEqual(call.toolName, "rename_seat_id")
            XCTAssertEqual(call.arguments["old_id"] as? String, "seat-old")
            XCTAssertEqual(call.arguments["new_id"] as? String, "seat-new")
            XCTAssertEqual(call.arguments.count, 2)
            return try self.toolSuccessEnvelope([
                "old_id": "seat-old",
                "new_id": "seat-new",
                "alias_expires_at": "2026-12-18T11:00:00Z",
            ])
        }
        let provider = PlatformSupervisorProvider(client: client, channelID: "ch-team")

        let result = try await provider.renameSeatID(oldID: "seat-old", newID: "seat-new")

        XCTAssertEqual(result, SupervisorSeatRenameResult(
            oldID: "seat-old", newID: "seat-new", aliasExpiresAt: "2026-12-18T11:00:00Z"))
        XCTAssertEqual(recorder.calls.count, 1)
        XCTAssertEqual(recorder.calls[0].toolName, "rename_seat_id")
        XCTAssertEqual(recorder.calls[0].arguments["old_id"] as? String, "seat-old")
        XCTAssertEqual(recorder.calls[0].arguments["new_id"] as? String, "seat-new")
    }

    func testRenameSeatIDPropagatesServerRejectionWithoutFabricatingSuccess() async throws {
        let recorder = CallRecorder()
        let client = makeMockClient(recorder: recorder) { call in
            XCTAssertEqual(call.toolName, "rename_seat_id")
            return try self.toolErrorEnvelope("不能迁移：存在进行中任务")
        }
        let provider = PlatformSupervisorProvider(client: client, channelID: "ch-team")

        do {
            _ = try await provider.renameSeatID(oldID: "seat-old", newID: "seat-new")
            XCTFail("Server rejection must be thrown, not reported as a rename success")
        } catch let error as McpError {
            XCTAssertEqual(error, .serverError("不能迁移：存在进行中任务"))
        }
        XCTAssertEqual(recorder.calls.count, 1)
        XCTAssertEqual(recorder.calls[0].toolName, "rename_seat_id")
    }

    func testRenameSeatIDRejectsBlankOrUnchangedIDsBeforeCallingMcp() async throws {
        let recorder = CallRecorder()
        let client = makeMockClient(recorder: recorder) { _ in
            XCTFail("Invalid rename input must not reach MCP")
            return try self.toolSuccessEnvelope([:])
        }
        let provider = PlatformSupervisorProvider(client: client, channelID: "ch-team")

        for (oldID, newID) in [("seat-old", "  \n"), ("same-seat", "same-seat")] {
            do {
                _ = try await provider.renameSeatID(oldID: oldID, newID: newID)
                XCTFail("Blank or unchanged IDs must be rejected")
            } catch let error as NSError {
                XCTAssertEqual(error.domain, "Supervisor")
                XCTAssertEqual(error.code, -17)
            }
        }
        XCTAssertTrue(recorder.calls.isEmpty)
    }

    func testTaskCountsFiveCategoriesParseFallbacksAndSummary() {
        let root: [String: Any] = [
            "seat_count": 2, "stalled_count": 1, "blocked_count": 2, "lease_expiring_count": 1, "anomaly_count": 3,
            "task_counts": ["queued_work": 2, "pending_review": 3, "zombie_subtask": 1,
                            "in_progress": 4, "needs_decision": 5],
            "cards": [
                ["agent_id": "a", "name": "A", "queued_count": 99, "reviewing_count": 99, "blocked_count": 2, "quota": ["quota_text": "43%"], "wake_method": "instance", "latest_delivery": ["title": "T1", "verdict": "approve"], "anomaly_count": 1, "anomalies": [["type": "blocked", "reason": "r"]], "reviewing_tasks": [["task_id": "rt", "title": "R", "state": "reviewing", "reviewer_id": "chatgpt", "review_consistent": true]],
                 "task_counts": ["queued_work": 1, "pending_review": 2, "zombie_subtask": 1,
                                 "in_progress": 1, "needs_decision": 1]] as [String: Any],
                ["agent_id": "b", "name": "B", "queued_work_count": 1, "pending_review_count": 1,
                 "zombie_subtask_count": 0, "in_progress_count": 3,
                 "needs_decision_count": 4] as [String: Any],
                ["agent_id": "c", "name": "C", "queued_count": 7, "reviewing_count": 2,
                 "current_task": ["task_id": "t", "title": "T", "state": "claimed"]] as [String: Any],
                ["agent_id": "d", "name": "D",
                 "task_counts": ["queued_work": "x", "pending_review": -2]] as [String: Any],
                ["agent_id": "e", "name": "E",
                 "turn": ["state": "running"]] as [String: Any],
                ["agent_id": "f", "name": "F",
                 "turn": ["state": "reviewing"]] as [String: Any],
                ["agent_id": "g", "name": "G",
                 "turn": ["state": "running", "stale": true]] as [String: Any],
            ],
        ]
        let seats = SupervisorSeat.list(from: root)
        XCTAssertEqual(seats[0].taskCounts, SupervisorTaskCounts(
            queuedWork: 1, pendingReview: 2, zombieSubtask: 1, inProgress: 1, needsDecision: 1))
        XCTAssertEqual(seats[0].queuedCount, 1); XCTAssertEqual(seats[0].reviewingCount, 2)
        XCTAssertEqual(seats[1].taskCounts, SupervisorTaskCounts(
            queuedWork: 1, pendingReview: 1, zombieSubtask: 0, inProgress: 3, needsDecision: 4))
        XCTAssertEqual(seats[2].taskCounts, SupervisorTaskCounts(
            queuedWork: 7, pendingReview: 2, zombieSubtask: 0, inProgress: 1, needsDecision: 0))
        XCTAssertEqual(seats[3].taskCounts, SupervisorTaskCounts())
        // 旧字段回退：仅 turn.state、无 task_counts/current_task 不得漏计。
        XCTAssertEqual(seats[4].taskCounts, SupervisorTaskCounts(inProgress: 1))
        XCTAssertEqual(seats[5].taskCounts, SupervisorTaskCounts(pendingReview: 1))
        XCTAssertEqual(seats[6].taskCounts, SupervisorTaskCounts())
        let summary = SupervisorSummary.from(dict: root)
        XCTAssertEqual(summary?.queuedTasks, 2); XCTAssertEqual(summary?.reviewingTasks, 3)
        XCTAssertEqual(summary?.zombieTasks, 1); XCTAssertEqual(summary?.workingTasks, 4)
        XCTAssertEqual(summary?.needsDecisionTasks, 5); XCTAssertEqual(summary?.hasTaskCounts, true)
        XCTAssertEqual(summary?.missingTaskCountFields, [])
        XCTAssertNil(summary?.missingTaskCountsText)
        // 多任务不匹配：a 无 currentTask 但 pendingReview/needsDecision>0 须筛入；
        // c 当前 claimed、pendingReview=2 须筛入待审，needsDecision=0 不得筛入待决。
        XCTAssertTrue(SupervisorFilter.reviewing.includes(seats[0]))
        XCTAssertTrue(SupervisorFilter.needsDecision.includes(seats[0]))
        XCTAssertTrue(SupervisorFilter.waiting.includes(seats[0]))
        XCTAssertTrue(SupervisorFilter.reviewing.includes(seats[2]))
        XCTAssertFalse(SupervisorFilter.needsDecision.includes(seats[2]))
        XCTAssertFalse(SupervisorFilter.reviewing.includes(seats[3]))
        XCTAssertEqual(SupervisorSummaryItem.working.label, "在办")
        XCTAssertEqual(SupervisorSummaryItem.zombie.count(in: summary!), 1)
        XCTAssertEqual(SupervisorSummaryItem.allCases.count, 12)
        XCTAssertEqual(summary?.blockedTasks, 2); XCTAssertEqual(summary?.leaseExpiringSeats, 1)
        XCTAssertEqual(summary?.anomalyTasks, 3); XCTAssertEqual(summary?.quotaSeats, 1)
        XCTAssertEqual(summary?.wakeSeats, 1)
        XCTAssertEqual(seats[0].blockedCount, 2); XCTAssertEqual(seats[0].quotaText, "43%")
        XCTAssertEqual(seats[0].wakeMethod, "instance"); XCTAssertEqual(seats[0].reviewerText, "chatgpt")
        XCTAssertTrue(seats[0].latestDeliveryText?.contains("approve") == true)
        XCTAssertTrue(SupervisorFilter.blocked.includes(seats[0]))
        XCTAssertTrue(SupervisorFilter.quota.includes(seats[0]))
        XCTAssertFalse(SupervisorFilter.anomaly.includes(seats[1]))
        XCTAssertEqual(SupervisorTurnMapping.label("Running"), "在办")
        XCTAssertEqual(SupervisorTurnMapping.fromTaskStatus("working"), "running")
        let flatTop = SupervisorSummary.from(dict: [
            "seat_count": 2, "queued_work_count": 2, "pending_review_count": 3,
            "zombie_subtask_count": 1, "in_progress_count": 4, "needs_decision_count": 5])
        XCTAssertEqual(flatTop?.queuedTasks, 2); XCTAssertEqual(flatTop?.reviewingTasks, 3)
        XCTAssertEqual(flatTop?.zombieTasks, 1); XCTAssertEqual(flatTop?.workingTasks, 4)
        XCTAssertEqual(flatTop?.needsDecisionTasks, 5); XCTAssertEqual(flatTop?.hasTaskCounts, true)
        let flatSummary = SupervisorSummary.from(dict: ["summary": [
            "total_seats": 2, "zombie_subtask_count": 1,
            "in_progress_count": 4, "needs_decision_count": 5] as [String: Any]])
        XCTAssertEqual(flatSummary?.zombieTasks, 1); XCTAssertEqual(flatSummary?.workingTasks, 4)
        XCTAssertEqual(flatSummary?.needsDecisionTasks, 5)
        XCTAssertEqual(flatSummary?.hasTaskCounts, true)
        XCTAssertEqual(flatSummary?.missingTaskCountFields, ["queued_work", "pending_review"])
        XCTAssertTrue(flatSummary?.missingTaskCountsText?.contains("queued_work") == true)
        let noCounts = SupervisorSummary.from(dict: ["summary": [
            "total_seats": 2, "working_tasks": 1] as [String: Any]])
        XCTAssertEqual(noCounts?.hasTaskCounts, false)
        XCTAssertEqual(noCounts?.missingTaskCountFields, SupervisorSummary.allTaskCountFields)
        let invalid = SupervisorSummary.from(dict: ["seat_count": 1,
            "task_counts": ["queued_work": "x", "pending_review": -2] as [String: Any]])
        XCTAssertEqual(invalid?.missingTaskCountFields, SupervisorSummary.allTaskCountFields)
    }
}
// iOS CI 排队取消后同SHA双端重跑
// SPM排队取消后双端重跑
// WebSeat偶发失败/SPM取消后重跑
// Xcode排队取消后重跑
// Xcode再次排队取消后重跑
// flat five-category summary regression (dual CI)
// twelve-grid dual-platform CI trigger
// twelve-grid b598 dual CI
// twelve-grid b598 dual CI r2
// b598 twelve-grid dual CI final
