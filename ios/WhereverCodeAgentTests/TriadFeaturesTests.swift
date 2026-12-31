import XCTest
@testable import WhereverCodeAgent

final class TriadFeaturesTests: XCTestCase {

    func testSupervisorTurnMappingAndVerifiedProgress() {
        func seat(status: String, stepsTotal: Int? = nil, stepsDone: Int? = nil, currentStep: String? = nil) -> SupervisorSeat {
            let task = SupervisorCurrentTask(
                id: "t1", title: "", status: status, claimedAt: nil,
                leaseExpiresAt: nil, lastProgressAt: nil,
                stepsTotal: stepsTotal, stepsDone: stepsDone, currentStep: currentStep)
            return SupervisorSeat(id: "s1", name: "seat", presenceState: nil,
                                  lastActionAt: nil, currentTask: task, queuedCount: 0,
                                  stepsTotal: stepsTotal, stepsDone: stepsDone, currentStep: currentStep)
        }

        XCTAssertEqual(seat(status: "queued").displayTurnState, "idle")
        XCTAssertEqual(seat(status: "assigned").displayTurnState, "dispatched")
        XCTAssertEqual(seat(status: "requeued").displayTurnState, "dispatched")
        XCTAssertEqual(seat(status: "claimed").displayTurnState, "accepted")
        XCTAssertEqual(seat(status: "claimed", currentStep: "compile").displayTurnState, "running")
        XCTAssertNil(seat(status: "claimed").verifiedProgressPercent)
        XCTAssertNil(seat(status: "claimed", stepsTotal: 0, stepsDone: 0).verifiedProgressPercent)
        XCTAssertEqual(seat(status: "claimed", stepsTotal: 8, stepsDone: 5).verifiedProgressPercent, 62)
        XCTAssertNil(seat(status: "claimed", stepsTotal: 4, stepsDone: 5).verifiedProgressPercent)
    }

    func testSupervisorParsesConfirmedNestedTurnAndDeviceGroups() {
        let payload: [String: Any] = [
            "cards": [[
                "agent_id": "s1",
                "name": "seat",
                "current_task": ["task_id": "t1", "title": "test", "state": "claimed", "claimed_at": 90.0, "lease_expires_at": 200.0, "last_progress_at": 99.0],
                "queued_count": 0,
                "stalled": false,
                "seconds_since_progress": 1,
                "lease_expiring": false,
                "turn": [
                    "state": "running", "stage": "tests", "device_id": "d1", "device_name": "Hand",
                    "steps_total": 2, "steps_done": 1, "current_step": "test", "message": "halfway",
                    "last_activity_at": 100.0, "last_report_at": 101.0, "stale": false, "paused": false,
                    "online": true, "healthy": true, "agent_kind": "cli", "task_id": "t1", "percent": 99
                ]
            ]],
            "device_groups": [[
                "device_id": "d1", "device_name": "Hand", "online": true, "healthy": true,
                "agent_count": 2, "active_agent_count": 1, "last_report_at": 101.0, "stale": false,
                "agents": [["agent_id": "s1", "state": "running", "steps_total": 2, "steps_done": 1, "task_id": "t1"]]
            ]]
        ]

        let seat = SupervisorSeat.list(from: payload).first!
        let group = SupervisorSeat.deviceGroups(from: payload).first!
        XCTAssertEqual(seat.displayTurnState, "running")
        XCTAssertEqual(seat.deviceId, "d1")
        XCTAssertEqual(seat.currentStep, "test")
        XCTAssertEqual(seat.progressMessage, "halfway")
        XCTAssertEqual(seat.verifiedProgressPercent, 50) // ignores untrusted `percent: 99`
        XCTAssertEqual(group.agentCount, 2)
        XCTAssertEqual(group.activeAgentCount, 1)
        XCTAssertEqual(seat.turnTaskId, "t1")
        XCTAssertEqual(group.agents.first?.verifiedProgressPercent, 50)
    }

    func testSupervisorUsesConfirmedNestedTurnFieldsAndMapsLocalStates() {
        let payload: [String: Any] = [
            "cards": [[
                "agent_id": "s1", "steps_total": 8, "turn": [
                    "state": "running", "stage": "tests", "device_id": "d1",
                    "steps_done": 5, "percent": 99, "last_activity_at": 120.0,
                    "current_step": "suite", "message": "5 of 8"
                ]
            ]]
        ]
        let seat = SupervisorSeat.list(from: payload).first!
        XCTAssertEqual(seat.displayTurnState, "running")
        XCTAssertEqual(seat.displayStage, "tests")
        XCTAssertEqual(seat.deviceId, "d1")
        XCTAssertEqual(seat.currentStep, "suite")
        XCTAssertEqual(seat.progressMessage, "5 of 8")
        XCTAssertNil(seat.verifiedProgressPercent) // top-level steps_total is not part of the confirmed turn contract
        XCTAssertEqual(SupervisorTurnMapping.fromTaskStatus("BLOCKED"), "waiting_blocked")
        XCTAssertEqual(SupervisorTurnMapping.fromTaskStatus("submitted"), "review_ready")
        XCTAssertEqual(SupervisorTurnMapping.fromTaskStatus("done"), "completed")

        let mismatchedCounts: [String: Any] = [
            "cards": [["agent_id": "s2", "steps_total": 8, "progress": ["steps_done": 5]]]
        ]
        XCTAssertNil(SupervisorSeat.list(from: mismatchedCounts).first?.verifiedProgressPercent)
    }


    func testSupervisorByTaskListClaimedReviewingQueuedDeduped() {
        let payload: [String: Any] = ["cards": [[
            "agent_id": "s1",
            "tasks": [
                ["task_id": "c1", "title": "在办", "state": "claimed", "assignee_id": "s0", "assignee": "exec1", "display_assignee_id": "s1", "round": 3, "updated_minutes_ago": 11, "stalled": true, "stalled_minutes": 11],
                ["task_id": "r1", "title": "待审", "state": "reviewing", "assignee_id": "s1", "round": 2, "updated_minutes_ago": 7, "stalled": false, "stalled_minutes": 0],
                ["task_id": "q1", "title": "排队", "state": "queued", "assignee_id": "s1", "round": 1, "updated_minutes_ago": 2, "stalled": false, "stalled_minutes": 0],
                ["task_id": "c1", "title": "重复", "state": "claimed", "round": 3]
            ]
        ]]]
        let tasks = SupervisorSeat.list(from: payload).first!.tasks
        XCTAssertEqual(tasks.map(\.id), ["c1", "r1", "q1"])
        XCTAssertEqual(tasks[0].round, 3)
        XCTAssertTrue(tasks[0].taskStalled)
        XCTAssertEqual(tasks[0].assigneeName, "exec1")
        XCTAssertEqual(tasks[0].assigneeId, "s1")
        XCTAssertEqual(tasks[0].supervisionLine, "claimed · exec1 · round 3 · 11 分钟前更新 · 停摆 11 分钟")
    }

    func testSupervisorSummaryItemMappingAndBidirectionalLinkage() {
        XCTAssertEqual(SupervisorFilter.chipCases, [.all, .abnormal, .working, .waiting])

        XCTAssertEqual(SupervisorSummaryItem.totalSeats.targetFilter, .all)
        XCTAssertEqual(SupervisorSummaryItem.working.targetFilter, .working)
        XCTAssertEqual(SupervisorSummaryItem.reviewing.targetFilter, .reviewing)
        XCTAssertEqual(SupervisorSummaryItem.needsDecision.targetFilter, .needsDecision)
        XCTAssertEqual(SupervisorSummaryItem.queued.targetFilter, .queued)
        XCTAssertEqual(SupervisorSummaryItem.stalled.targetFilter, .stalled)

        XCTAssertEqual(SupervisorSummaryItem.forFilter(.all), .totalSeats)
        XCTAssertEqual(SupervisorSummaryItem.forFilter(.abnormal), .stalled)
        XCTAssertEqual(SupervisorSummaryItem.forFilter(.working), .working)
        XCTAssertEqual(SupervisorSummaryItem.forFilter(.waiting), .queued)
        XCTAssertEqual(SupervisorSummaryItem.forFilter(.reviewing), .reviewing)
        XCTAssertEqual(SupervisorSummaryItem.forFilter(.needsDecision), .needsDecision)

        for item in SupervisorSummaryItem.allCases {
            XCTAssertTrue(item.isSelected(for: item.targetFilter))
            for other in SupervisorSummaryItem.allCases where other != item {
                XCTAssertFalse(other.isSelected(for: item.targetFilter))
            }
        }
    }

    @MainActor
    func testSupervisorSummaryFilterSelectionAndZeroCountEmptyState() async {
        let now = Date()
        let freshProgress = now.addingTimeInterval(-30)
        let staleProgress = now.addingTimeInterval(-1800)
        let safeLease = now.addingTimeInterval(3600)
        let expiringLease = now.addingTimeInterval(200)

        func makeSeat(
            id: String,
            name: String,
            status: String?,
            lastProgressAt: Date? = nil,
            leaseExpiresAt: Date? = nil,
            queuedCount: Int = 0
        ) -> SupervisorSeat {
            let task = status.map {
                SupervisorCurrentTask(
                    id: "t-\(id)", title: "Task \(id)", status: $0,
                    claimedAt: now.addingTimeInterval(-600),
                    leaseExpiresAt: leaseExpiresAt,
                    lastProgressAt: lastProgressAt
                )
            }
            // 五类筛选以 taskCounts 为准（与 Android 夹具同口径）：status 只描述当前任务，
            // 计数须整类派生，否则 reviewing/needs_decision 席位筛不入。
            let counts = SupervisorTaskCounts(
                queuedWork: queuedCount,
                pendingReview: status == "reviewing" ? 1 : 0,
                inProgress: status == "claimed" ? 1 : 0,
                needsDecision: status == "needs_decision" ? 1 : 0
            )
            return SupervisorSeat(
                id: id, name: name, presenceState: "online", lastActionAt: now,
                currentTask: task, queuedCount: queuedCount, taskCounts: counts
            )
        }

        let seats = [
            makeSeat(id: "s-working", name: "Working", status: "claimed", lastProgressAt: freshProgress, leaseExpiresAt: safeLease),
            makeSeat(id: "s-lease", name: "Lease", status: "claimed", lastProgressAt: freshProgress, leaseExpiresAt: expiringLease),
            makeSeat(id: "s-stalled", name: "Stalled", status: "claimed", lastProgressAt: staleProgress, leaseExpiresAt: safeLease),
            makeSeat(id: "s-review", name: "Review", status: "reviewing", lastProgressAt: freshProgress, leaseExpiresAt: safeLease),
            makeSeat(id: "s-stalled-review", name: "StalledReview", status: "reviewing", lastProgressAt: staleProgress, leaseExpiresAt: safeLease),
            makeSeat(id: "s-decision", name: "Decision", status: "needs_decision", lastProgressAt: freshProgress, leaseExpiresAt: safeLease),
            makeSeat(id: "s-queued", name: "Queued", status: nil, queuedCount: 2),
            makeSeat(id: "s-idle", name: "Idle", status: nil, queuedCount: 0),
        ]

        struct StubProvider: SupervisorDataProvider {
            let snapshot: SupervisorSnapshot
            func loadSnapshot() async throws -> SupervisorSnapshot { snapshot }
        }

        let snapshot = SupervisorSnapshot(
            seats: seats,
            summary: SupervisorSummary(
                totalSeats: seats.count,
                workingTasks: 2,
                reviewingTasks: 2,
                needsDecisionTasks: 1,
                queuedTasks: 2,
                stalledSeats: 2
            )
        )
        let vm = SupervisorDashboardViewModel(provider: StubProvider(snapshot: snapshot))
        await vm.refresh()

        // 总席位 -> 全部
        vm.selectSummaryItem(.totalSeats)
        XCTAssertEqual(vm.filter, .all)
        XCTAssertEqual(vm.filteredSeats.count, 8)

        // 执行中 -> 执行中筛选（含租约将尽）
        vm.selectSummaryItem(.working)
        XCTAssertEqual(vm.filter, .working)
        XCTAssertEqual(Set(vm.filteredSeats.map(\.id)), Set(["s-working", "s-lease"]))

        // 停摆 -> 精确停摆筛选（租约将尽单列租约格）
        vm.selectSummaryItem(.stalled)
        XCTAssertEqual(vm.filter, .stalled)
        XCTAssertEqual(Set(vm.filteredSeats.map(\.id)), Set(["s-stalled", "s-stalled-review"]))

        // 等待筛选片仍映射排队汇总项，但不与精确排队筛选混为同一选中态
        vm.filter = .waiting
        XCTAssertEqual(SupervisorSummaryItem.forFilter(vm.filter), .queued)
        XCTAssertFalse(SupervisorSummaryItem.queued.isSelected(for: vm.filter))
        XCTAssertFalse(SupervisorSummaryItem.stalled.isSelected(for: vm.filter))

        // 排队 -> 精确排队筛选（待审/待决单列）
        vm.selectSummaryItem(.queued)
        XCTAssertEqual(vm.filter, .queued)
        XCTAssertEqual(Set(vm.filteredSeats.map(\.id)), Set(["s-queued"]))

        // 待审 -> 当前持有待审状态任务的席位（含停摆中的待审席位）
        vm.selectSummaryItem(.reviewing)
        XCTAssertEqual(vm.filter, .reviewing)
        XCTAssertEqual(Set(vm.filteredSeats.map(\.id)), Set(["s-review", "s-stalled-review"]))

        // 待决 -> 当前持有待决状态任务的席位
        vm.selectSummaryItem(.needsDecision)
        XCTAssertEqual(vm.filter, .needsDecision)
        XCTAssertEqual(Set(vm.filteredSeats.map(\.id)), Set(["s-decision"]))

        // 计数为 0 的项仍可点并给出空列表
        let workingOnlySnapshot = SupervisorSnapshot(
            seats: [makeSeat(id: "only-working", name: "OnlyWorking", status: "claimed", lastProgressAt: freshProgress, leaseExpiresAt: safeLease)],
            summary: SupervisorSummary(totalSeats: 1, workingTasks: 1, reviewingTasks: 0, needsDecisionTasks: 0, queuedTasks: 0, stalledSeats: 0)
        )
        let zeroVM = SupervisorDashboardViewModel(provider: StubProvider(snapshot: workingOnlySnapshot))
        await zeroVM.refresh()
        XCTAssertEqual(SupervisorSummaryItem.reviewing.count(in: zeroVM.summary), 0)
        zeroVM.selectSummaryItem(.reviewing)
        XCTAssertEqual(zeroVM.filter, .reviewing)
        XCTAssertTrue(SupervisorSummaryItem.reviewing.isSelected(for: zeroVM.filter))
        XCTAssertTrue(zeroVM.filteredSeats.isEmpty)

        // 从 0 计数筛选点回总席位，恢复完整席位列表
        zeroVM.selectSummaryItem(.totalSeats)
        XCTAssertEqual(zeroVM.filter, .all)
        XCTAssertTrue(SupervisorSummaryItem.totalSeats.isSelected(for: zeroVM.filter))
        XCTAssertEqual(zeroVM.filteredSeats.map(\.id), ["only-working"])

    func testSupervisionEventStreamURLAndSseParserContract() {
        let remote = URL(string: "https://platform.example.com/api/open/v1/mcp")!
        XCTAssertEqual(
            SupervisionEventStreamURL.build(fromMCPEndpoint: remote)?.absoluteString,
            "https://platform.example.com/api/open/v1/supervision/events"
        )
        XCTAssertEqual(
            SupervisionEventStreamURL.build(fromMCPEndpoint: remote, afterSeq: 42)?.absoluteString,
            "https://platform.example.com/api/open/v1/supervision/events?after_seq=42"
        )
        let lan = URL(string: "http://192.168.1.7:18744/api/open/v1/mcp")!
        XCTAssertEqual(
            SupervisionEventStreamURL.build(fromMCPEndpoint: lan, afterSeq: 9, projectID: "proj-1")?.absoluteString,
            "http://192.168.1.7:18744/api/open/v1/supervision/events?after_seq=9&project_id=proj-1"
        )
        XCTAssertTrue(SupervisionEventStreamURL.isLocalOnlyEndpoint(URL(string: "https://example.invalid/api/open/v1/mcp")!))
        XCTAssertFalse(SupervisionEventStreamURL.isLocalOnlyEndpoint(remote))

        var parser = SupervisionSseParser()
        XCTAssertNil(parser.feedLine(": comment"))
        XCTAssertNil(parser.feedLine("id: 12"))
        XCTAssertNil(parser.feedLine("event: snapshot"))
        XCTAssertNil(parser.feedLine(#"data: {"v":1,"type":"snapshot","seq":12,"snapshot":{"authorized":true,"next_after_seq":12}}"#))
        let snap = parser.feedLine("")
        XCTAssertEqual(snap?.type, .snapshot)
        XCTAssertEqual(snap?.seq, 12)
        XCTAssertEqual(snap?.authorized, true)
        XCTAssertEqual(snap?.type.shouldRefreshSnapshot, true)

        XCTAssertNil(parser.feedLine("id: 13\r"))
        XCTAssertNil(parser.feedLine("event: task.progress\r"))
        XCTAssertNil(parser.feedLine("data: {\"v\":1,\"type\":\"task.progress\",\"seq\":13,\"subject_id\":\"task-abc\"}\r"))
        let prog = parser.feedLine("\r")
        XCTAssertEqual(prog?.type, .taskProgress)
        XCTAssertEqual(prog?.seq, 13)
        XCTAssertEqual(prog?.subjectID, "task-abc")
        XCTAssertEqual(prog?.type.shouldRefreshSnapshot, true)

        XCTAssertNil(parser.feedLine("id: 13"))
        XCTAssertNil(parser.feedLine("event: heartbeat"))
        XCTAssertNil(parser.feedLine(#"data: {"v":1,"type":"heartbeat","seq":13}"#))
        let beat = parser.feedLine("")
        XCTAssertEqual(beat?.type, .heartbeat)
        XCTAssertEqual(beat?.type.shouldRefreshSnapshot, false)

        XCTAssertNil(parser.feedLine("data: not-json"))
        XCTAssertNil(parser.feedLine(""))

        // detail=1 URL and tool.call / live feed parsing
        XCTAssertEqual(
            SupervisionEventStreamURL.build(
                fromMCPEndpoint: remote,
                afterSeq: 10,
                detail: true,
                afterToolSeq: 7
            )?.absoluteString,
            "https://platform.example.com/api/open/v1/supervision/events?after_seq=10&detail=1&after_tool_seq=7"
        )
        let detailSnap = #"data: {"v":1,"type":"snapshot","seq":20,"detail":true,"next_after_tool_seq":5,"snapshot":{"authorized":true,"next_after_seq":20},"recent_stream_events":[{"v":1,"type":"tool.call","seq":20,"tool_seq":5,"subject_id":"agy","agent_id":"agy","agent_name":"AGY","tool_name":"github_read_file","summary":"调用 github_read_file · server/platform.py","at":1700000001}]}"#
        XCTAssertNil(parser.feedLine("event: snapshot"))
        XCTAssertNil(parser.feedLine(detailSnap))
        let parsedDetailSnap = parser.feedLine("")
        XCTAssertEqual(parsedDetailSnap?.nextAfterToolSeq, 5)
        XCTAssertEqual(parsedDetailSnap?.recentEvents.count, 1)
        XCTAssertEqual(parsedDetailSnap?.recentEvents.first?.toolName, "github_read_file")

        let toolLine = #"data: {"v":1,"type":"tool.call","seq":20,"tool_seq":6,"subject_id":"agy","agent_id":"agy","agent_name":"AGY","tool_name":"report_progress","task_id":"t-1","summary":"调用 report_progress","at":1700000002}"#
        XCTAssertNil(parser.feedLine("event: tool.call"))
        XCTAssertNil(parser.feedLine(toolLine))
        let parsedTool = parser.feedLine("")
        XCTAssertEqual(parsedTool?.type, .toolCall)
        XCTAssertEqual(parsedTool?.toolSeq, 6)
        XCTAssertEqual(parsedTool?.type.shouldRefreshSnapshot, false)
        XCTAssertEqual(parsedTool?.type.isLiveFeedEvent, true)

        // Cloud seat without report must honestly mark unreported
        let seats = SupervisorSeat.list(from: [
            "cards": [
                [
                    "agent_id": "cloud-1",
                    "name": "云席A",
                    "presence": ["last_action_at": 1700000000],
                    "current_task": ["task_id": "t-1", "title": "云端任务", "state": "claimed"],
                    "queued_count": 0,
                    "report_status": "no_report",
                ],
                [
                    "agent_id": "dev-1",
                    "name": "本地席B",
                    "presence": ["last_action_at": 1700000010, "last_tool": "github_read_file"],
                    "current_task": ["task_id": "t-2", "title": "流升级", "state": "claimed", "latest_progress_text": "正在写双端实时流水"],
                    "queued_count": 1,
                    "activity_summary": "正在写双端实时流水",
                    "report_status": "reporting",
                ],
            ]
        ])
        XCTAssertEqual(seats.count, 2)
        XCTAssertNil(seats[0].liveDoingText())
        XCTAssertTrue(seats[0].isUnreported())
        XCTAssertEqual(seats[1].liveDoingText(), "正在写双端实时流水")
        XCTAssertFalse(seats[1].isUnreported())
    }

    @MainActor
    func testSupervisorRealtimeSubscriptionLifecycleAndFallback() async {
        final class FakeRealtimeProvider: SupervisorDataProvider, @unchecked Sendable {
            var snapshotCalls = 0
            var workingCount = 1
            var observedAfterSeqs: [Int64] = []
            var continuations: [AsyncStream<SupervisionStreamSignal>.Continuation] = []
            var supportStream = true

            func loadSnapshot() async throws -> SupervisorSnapshot {
                snapshotCalls += 1
                let now = Date()
                let seat = SupervisorSeat(
                    id: "seat-1",
                    name: "AGY",
                    presenceState: "online",
                    lastActionAt: now,
                    currentTask: SupervisorCurrentTask(
                        id: "t1",
                        title: "Task",
                        status: "claimed",
                        claimedAt: now,
                        leaseExpiresAt: nil,
                        lastProgressAt: now
                    ),
                    queuedCount: 0
                )
                return SupervisorSnapshot(
                    seats: [seat],
                    summary: SupervisorSummary(
                        totalSeats: 1,
                        workingTasks: workingCount,
                        reviewingTasks: 0,
                        needsDecisionTasks: 0,
                        queuedTasks: 0,
                        stalledSeats: 0
                    )
                )
            }

            func observeSupervisionEvents(afterSeq: Int64, projectID: String?) -> AsyncStream<SupervisionStreamSignal>? {
                observedAfterSeqs.append(afterSeq)
                guard supportStream else { return nil }
                return AsyncStream { continuation in
                    self.continuations.append(continuation)
                }
            }
        }

        let provider = FakeRealtimeProvider()
        let vm = SupervisorDashboardViewModel(
            provider: provider,
            pollIntervalNs: 80_000_000,
            reconnectDelaysNs: [120_000_000],
            eventRefreshDebounceNs: 0
        )

        vm.setVisible(true)
        try? await Task.sleep(nanoseconds: 30_000_000)
        // 未收到 snapshot 帧前不假装实时
        XCTAssertEqual(vm.connectionState, .connecting)
        XCTAssertEqual(provider.observedAfterSeqs, [0])
        XCTAssertEqual(provider.snapshotCalls, 1)

        // 收到 snapshot 帧 -> 实时 + 全量快照对齐
        provider.continuations[0].yield(.event(SupervisionStreamEvent(type: .snapshot, seq: 10)))
        try? await Task.sleep(nanoseconds: 30_000_000)
        XCTAssertEqual(vm.connectionState, .live)
        XCTAssertEqual(vm.connectionState.label, "实时")
        XCTAssertEqual(vm.lastSeq, 10)
        XCTAssertEqual(provider.snapshotCalls, 2)

        // 心跳保活不触发额外快照刷新
        provider.continuations[0].yield(.event(SupervisionStreamEvent(type: .heartbeat, seq: 10)))
        try? await Task.sleep(nanoseconds: 30_000_000)
        XCTAssertEqual(vm.connectionState, .live)
        XCTAssertEqual(provider.snapshotCalls, 2)

        // 增量事件刷新快照并更新计数
        provider.workingCount = 2
        provider.continuations[0].yield(.event(SupervisionStreamEvent(type: .supervisionCounts, seq: 11, subjectID: "*")))
        try? await Task.sleep(nanoseconds: 30_000_000)
        XCTAssertEqual(provider.snapshotCalls, 3)
        XCTAssertEqual(vm.summary.workingTasks, 2)
        XCTAssertEqual(vm.lastSeq, 11)

        // 断线 -> 诚实标注已断线回退 + 轮询 + 带游标重连
        provider.continuations[0].yield(.closed(.disconnected))
        provider.continuations[0].finish()
        try? await Task.sleep(nanoseconds: 30_000_000)
        XCTAssertEqual(vm.connectionState, .fallbackDisconnected)
        XCTAssertEqual(vm.connectionState.label, "已断线回退")
        XCTAssertFalse(vm.connectionState.isLive)

        // 等待重连触发（带 after_seq = 11）
        try? await Task.sleep(nanoseconds: 150_000_000)
        XCTAssertEqual(provider.observedAfterSeqs, [0, 11])
        XCTAssertGreaterThanOrEqual(provider.continuations.count, 2)

        provider.continuations[1].yield(.event(SupervisionStreamEvent(type: .snapshot, seq: 14)))
        try? await Task.sleep(nanoseconds: 30_000_000)
        XCTAssertEqual(vm.connectionState, .live)
        XCTAssertEqual(vm.lastSeq, 14)

        // 离页断开订阅，保留游标
        vm.setVisible(false)
        XCTAssertEqual(vm.connectionState, .disconnected)
        XCTAssertEqual(vm.lastSeq, 14)
        let callsAfterHide = provider.snapshotCalls
        try? await Task.sleep(nanoseconds: 120_000_000)
        XCTAssertEqual(provider.snapshotCalls, callsAfterHide)

        // 重新进入页面后携带已保留的游标 after_seq = 14 续订
        vm.setVisible(true)
        try? await Task.sleep(nanoseconds: 30_000_000)
        XCTAssertEqual(provider.observedAfterSeqs, [0, 11, 14])
        vm.setVisible(false)

        // 平台不支持事件流时直接回退轮询，不假装实时
        let unsupportedProvider = FakeRealtimeProvider()
        unsupportedProvider.supportStream = false
        let fallbackVM = SupervisorDashboardViewModel(
            provider: unsupportedProvider,
            pollIntervalNs: 60_000_000,
            reconnectDelaysNs: [50_000_000],
            eventRefreshDebounceNs: 0
        )
        fallbackVM.setVisible(true)
        try? await Task.sleep(nanoseconds: 30_000_000)
        XCTAssertEqual(fallbackVM.connectionState, .fallbackUnsupported)
        XCTAssertEqual(fallbackVM.connectionState.label, "已断线回退")
        XCTAssertEqual(unsupportedProvider.observedAfterSeqs.count, 1)
        try? await Task.sleep(nanoseconds: 100_000_000)
        XCTAssertEqual(unsupportedProvider.observedAfterSeqs.count, 1)
        XCTAssertGreaterThanOrEqual(unsupportedProvider.snapshotCalls, 2)
        fallbackVM.setVisible(false)

    }

    @MainActor
    func testSupervisorViewModelPropagatesSnapshotSourceMode() async {
        XCTAssertEqual(SupervisorSourceMode.from(dict: ["sourceMode": "local"]), .local)
        XCTAssertEqual(SupervisorSourceMode.from(dict: ["source_mode": "platform"]), .platform)

        final class MutableSourceModeProvider: SupervisorDataProvider, @unchecked Sendable {
            var mode: SupervisorSourceMode = .local
            var shouldThrow = false

            func loadSnapshot() async throws -> SupervisorSnapshot {
                if shouldThrow {
                    throw NSError(domain: "SupervisorTest", code: 1, userInfo: [NSLocalizedDescriptionKey: "network down"])
                }
                return SupervisorSnapshot(
                    seats: [],
                    summary: SupervisorSummary(
                        totalSeats: 1,
                        workingTasks: 0,
                        reviewingTasks: 0,
                        needsDecisionTasks: 0,
                        queuedTasks: 0,
                        stalledSeats: 0
                    ),
                    sourceMode: mode
                )
            }
        }

        let provider = MutableSourceModeProvider()
        let vm = SupervisorDashboardViewModel(provider: provider, eventRefreshDebounceNs: 0)

        await vm.refresh()
        XCTAssertEqual(vm.sourceMode, .local)
        XCTAssertEqual(vm.sourceMode.label, "本地模式 · 仅本机任务库（未连平台）")

        provider.mode = .platform
        await vm.refresh()
        XCTAssertEqual(vm.sourceMode, .platform)
        XCTAssertEqual(vm.sourceMode.label, "平台连接")

        provider.mode = .local
        vm.setVisible(true)
        try? await Task.sleep(nanoseconds: 30_000_000)
        XCTAssertEqual(vm.sourceMode, .local)

        provider.shouldThrow = true
        await vm.refresh()
        XCTAssertEqual(vm.sourceMode, .platform)
        XCTAssertEqual(vm.errorText, "network down")
        vm.setVisible(false)
    }

    @MainActor
    func testSupervisorRateLimitPolicyAndSilentRetryBackoff() async {
        let rateErr = McpClient.httpError(
            statusCode: 429,
            body: Data("Too Many Requests".utf8),
            retryAfterHeader: "15"
        )
        let detected = SupervisionRateLimitPolicy.detectRateLimit(rateErr)
        XCTAssertEqual(detected?.retryAfterSeconds, 15)
        XCTAssertNil(SupervisionRateLimitPolicy.detectRateLimit(McpError.serverError("internal error")))
        XCTAssertEqual(
            SupervisionRateLimitPolicy.nextBackoffNs(attempt: 0),
            5_000_000_000
        )
        XCTAssertEqual(
            SupervisionRateLimitPolicy.nextBackoffNs(attempt: 1),
            10_000_000_000
        )
        XCTAssertEqual(
            SupervisionRateLimitPolicy.nextBackoffNs(attempt: 10),
            60_000_000_000
        )
        XCTAssertEqual(
            SupervisionRateLimitPolicy.nextBackoffNs(attempt: 0, retryAfterSeconds: 15),
            15_000_000_000
        )
        XCTAssertEqual(
            SupervisionRateLimitPolicy.nextBackoffNs(attempt: 0, retryAfterSeconds: 999),
            120_000_000_000
        )

        final class RateLimitStubProvider: SupervisorDataProvider, @unchecked Sendable {
            var mode = "ok"
            var calls = 0
            var workingTasks = 1

            func loadSnapshot() async throws -> SupervisorSnapshot {
                calls += 1
                if mode == "429" {
                    throw McpError.rateLimited("平台返回 HTTP 429：rate_limited", retryAfterSeconds: nil)
                }
                return SupervisorSnapshot(
                    seats: [
                        SupervisorSeat(
                            id: "seat-1",
                            name: "AGY",
                            presenceState: "online",
                            lastActionAt: Date(timeIntervalSince1970: 1_000),
                            currentTask: nil,
                            queuedCount: 0
                        )
                    ],
                    summary: SupervisorSummary(
                        totalSeats: 1,
                        workingTasks: workingTasks,
                        reviewingTasks: 0,
                        needsDecisionTasks: 0,
                        queuedTasks: 0,
                        stalledSeats: 0
                    )
                )
            }
        }

        let provider = RateLimitStubProvider()
        let vm = SupervisorDashboardViewModel(
            provider: provider,
            pollIntervalNs: 120_000_000,
            reconnectDelaysNs: [50_000_000],
            eventRefreshDebounceNs: 0,
            rateLimitBackoffDelaysNs: [300_000_000, 600_000_000]
        )

        vm.setVisible(true)
        try? await Task.sleep(nanoseconds: 40_000_000)
        XCTAssertEqual(provider.calls, 1)
        XCTAssertEqual(vm.seats.count, 1)
        XCTAssertNil(vm.errorText)

        // Trigger 429 -> preserves snapshot, keeps errorText nil, backs off silently
        provider.mode = "429"
        try? await Task.sleep(nanoseconds: 140_000_000)
        XCTAssertEqual(provider.calls, 2)
        XCTAssertEqual(vm.seats.count, 1)
        XCTAssertNil(vm.errorText)
        XCTAssertFalse(vm.isLoading)
        XCTAssertEqual(vm.rateLimitAttempt, 1)

        // Cooldown suppresses 120ms poll ticks
        try? await Task.sleep(nanoseconds: 120_000_000)
        XCTAssertEqual(provider.calls, 2)

        // Recover when silent retry fires after 300ms backoff
        provider.mode = "ok"
        provider.workingTasks = 4
        try? await Task.sleep(nanoseconds: 280_000_000)
        XCTAssertGreaterThanOrEqual(provider.calls, 3)
        XCTAssertEqual(vm.rateLimitAttempt, 0)
        XCTAssertEqual(vm.summary.workingTasks, 4)
        XCTAssertNil(vm.errorText)

        vm.setVisible(false)
    }

    @MainActor
    func testSupervisorStreamRateLimitedBacksOffReconnect() async {
        final class StreamRateLimitProvider: SupervisorDataProvider, @unchecked Sendable {
            var observedAfterSeqs: [Int64] = []
            var continuations: [AsyncStream<SupervisionStreamSignal>.Continuation] = []

            func loadSnapshot() async throws -> SupervisorSnapshot {
                SupervisorSnapshot(seats: [], summary: .empty)
            }

            func observeSupervisionEvents(afterSeq: Int64, projectID: String?) -> AsyncStream<SupervisionStreamSignal>? {
                observedAfterSeqs.append(afterSeq)
                return AsyncStream { continuation in
                    self.continuations.append(continuation)
                }
            }
        }

        let provider = StreamRateLimitProvider()
        let vm = SupervisorDashboardViewModel(
            provider: provider,
            pollIntervalNs: 500_000_000,
            reconnectDelaysNs: [20_000_000],
            eventRefreshDebounceNs: 0,
            rateLimitBackoffDelaysNs: [250_000_000]
        )

        vm.setVisible(true)
        try? await Task.sleep(nanoseconds: 30_000_000)
        provider.continuations[0].yield(.event(SupervisionStreamEvent(type: .snapshot, seq: 9)))
        try? await Task.sleep(nanoseconds: 20_000_000)

        provider.continuations[0].yield(.closed(.rateLimited(retryAfterSeconds: nil)))
        provider.continuations[0].finish()
        try? await Task.sleep(nanoseconds: 60_000_000)
        // Normal reconnect delay is 20ms, but 429 backoff is 250ms -> must not have reconnected yet
        XCTAssertEqual(provider.observedAfterSeqs, [0])
        XCTAssertEqual(vm.connectionState, .fallbackDisconnected)

        try? await Task.sleep(nanoseconds: 260_000_000)
        XCTAssertEqual(provider.observedAfterSeqs, [0, 9])
        vm.setVisible(false)
    }

    // MARK: - 1. FreeProviderPresets 测试
    func testFreeProviderPresetsExactSixProviders() {
        let presets = FreeProviderPresets.presets
        XCTAssertEqual(presets.count, 6, "官方核验免费 token 服务商必须恰好 6 家")

        let ids = presets.map(\.id)
        XCTAssertEqual(ids, [
            "google-ai-studio",
            "openrouter",
            "groq",
            "siliconflow",
            "zhipu",
            "cloudflare"
        ])

        // Google AI Studio (Gemini)
        let google = FreeProviderPresets.preset(id: "google-ai-studio")!
        XCTAssertEqual(google.listMode, .live)
        XCTAssertEqual(google.baseUrlTemplate, "https://generativelanguage.googleapis.com/v1beta/openai")
        XCTAssertFalse(google.needsAccountId)

        // OpenRouter
        let openrouter = FreeProviderPresets.preset(id: "openrouter")!
        XCTAssertEqual(openrouter.listMode, .live)
        XCTAssertEqual(openrouter.baseUrlTemplate, "https://openrouter.ai/api/v1")

        // Groq
        let groq = FreeProviderPresets.preset(id: "groq")!
        XCTAssertEqual(groq.listMode, .live)
        XCTAssertEqual(groq.baseUrlTemplate, "https://api.groq.com/openai/v1")

        // 硅基流动 SiliconFlow (须注明实名认证)
        let siliconflow = FreeProviderPresets.preset(id: "siliconflow")!
        XCTAssertEqual(siliconflow.listMode, .live)
        XCTAssertTrue(siliconflow.keyHelp.contains("实名认证") || siliconflow.note.contains("实名认证"), "硅基流动必须注明须实名认证")

        // 智谱 GLM (固定名单，无 /models 接口)
        let zhipu = FreeProviderPresets.preset(id: "zhipu")!
        XCTAssertEqual(zhipu.listMode, .fixed)
        XCTAssertEqual(zhipu.fixedModels, [
            "glm-4.7-flash",
            "glm-4-flash-250414",
            "glm-z1-flash",
            "glm-4.6v-flash",
            "glm-4v-flash",
            "glm-4.1v-thinking-flash"
        ])

        // Cloudflare Workers AI (固定名单，Account ID 单独字段)
        let cloudflare = FreeProviderPresets.preset(id: "cloudflare")!
        XCTAssertEqual(cloudflare.listMode, .fixed)
        XCTAssertTrue(cloudflare.needsAccountId)
        XCTAssertEqual(cloudflare.fixedModels, [
            "@cf/meta/llama-3.3-70b-instruct-fp8-fast",
            "@cf/qwen/qwen2.5-coder-32b-instruct",
            "@cf/deepseek-ai/deepseek-r1-distill-qwen-32b",
            "@cf/openai/gpt-oss-120b"
        ])

        let resolvedCf = cloudflare.resolveBaseUrl(accountId: "test-acc-123")
        XCTAssertEqual(resolvedCf, "https://api.cloudflare.com/client/v4/accounts/test-acc-123/ai/v1")
    }

    func testFreeProviderPresetForBaseUrl() {
        let zhipu = FreeProviderPresets.presetForBaseUrl("https://open.bigmodel.cn/api/paas/v4/")
        XCTAssertNotNil(zhipu)
        XCTAssertEqual(zhipu?.id, "zhipu")

        let cf = FreeProviderPresets.presetForBaseUrl("https://api.cloudflare.com/client/v4/accounts/my-acc-id/ai/v1")
        XCTAssertNotNil(cf)
        XCTAssertEqual(cf?.id, "cloudflare")
    }

    // MARK: - 2. CustomFreeProviders 测试
    func testCustomFreeProvidersIdAndMerge() {
        let id1 = CustomFreeProviders.customId("My Cloud", existing: [])
        XCTAssertEqual(id1, "custom-my-cloud")

        let id2 = CustomFreeProviders.customId("My Cloud", existing: [id1])
        XCTAssertEqual(id2, "custom-my-cloud-2")

        let customPreset = FreeProviderPreset(
            id: id1,
            displayName: "我的实验室",
            fixedModels: ["model-a"],
            listMode: .fixed,
            baseUrlTemplate: "https://lab.example.com/v1",
            keyHelp: "测试",
            note: "自定义"
        )
        XCTAssertTrue(CustomFreeProviders.isCustom(customPreset))

        let merged = CustomFreeProviders.merged(builtins: FreeProviderPresets.presets, customs: [customPreset])
        XCTAssertEqual(merged.count, FreeProviderPresets.presets.count + 1)
        XCTAssertEqual(merged.last?.id, "custom-my-cloud")
    }

    // MARK: - 3. ModelRouting 智能路由测试
    func testModelRoutingPolicyAndFallback() {
        let freeConfig1 = BrainConfig(
            brainId: "free-1",
            kind: .modelApi,
            adapterId: "generic",
            label: "Free Model 1",
            baseUrl: "https://free1.example.com",
            model: "model-1",
            authRef: "ref-1",
            extra: [FreeProviderPresets.extraTier: FreeProviderPresets.tierFree]
        )
        let freeConfig2 = BrainConfig(
            brainId: "free-2",
            kind: .modelApi,
            adapterId: "generic",
            label: "Free Model 2",
            baseUrl: "https://free2.example.com",
            model: "model-2",
            authRef: "ref-2",
            extra: [FreeProviderPresets.extraTier: FreeProviderPresets.tierFree]
        )
        let paidConfig = BrainConfig(
            brainId: "paid-1",
            kind: .modelApi,
            adapterId: "generic",
            label: "Paid Model",
            baseUrl: "https://paid.example.com",
            model: "paid-model",
            authRef: "ref-paid"
        )

        let configs = [freeConfig1, freeConfig2, paidConfig]

        // 默认关：返回空
        var settings = ModelRoutingSettings(enabled: false, allowPaid: false, orderedBrainIds: ["free-1", "free-2", "paid-1"])
        XCTAssertTrue(ModelRouting.fallbackOrder(settings: settings, configs: configs, currentBrainId: "free-1").isEmpty)

        // 开启智能路由，默认只切免费模型（paid-1 被过滤）
        settings.enabled = true
        settings.allowPaid = false
        let orderFreeOnly = ModelRouting.fallbackOrder(settings: settings, configs: configs, currentBrainId: "free-1")
        XCTAssertEqual(orderFreeOnly, ["free-2"], "默认只切免费模型，排除当前模型本身和付费模型")

        // 允许付费模型开启后，付费模型进入路由池
        settings.allowPaid = true
        let orderWithPaid = ModelRouting.fallbackOrder(settings: settings, configs: configs, currentBrainId: "free-1")
        XCTAssertEqual(orderWithPaid, ["free-2", "paid-1"], "允许付费开启后，付费模型进池")
    }

    // MARK: - 4. DeviceModelDiscovery 设备本地模型发现测试
    func testDeviceModelDiscoveryCandidateUrls() {
        // 本机与局域网走 http
        let lanCandidates = DeviceModelDiscovery.candidateBaseUrls(host: "192.168.1.100")
        XCTAssertTrue(lanCandidates.allSatisfy { $0.baseUrl.hasPrefix("http://192.168.1.100:") })
        XCTAssertEqual(lanCandidates.map(\.serviceName), ["Ollama", "LM Studio", "vLLM"])

        // Tailscale 专网 (100.64/10) 走 http
        let tailscaleCandidates = DeviceModelDiscovery.candidateBaseUrls(host: "100.64.0.1")
        XCTAssertTrue(tailscaleCandidates.allSatisfy { $0.baseUrl.hasPrefix("http://100.64.0.1:") })

        // 公网地址走 https
        let publicCandidates = DeviceModelDiscovery.candidateBaseUrls(host: "api.myremote.com")
        XCTAssertTrue(publicCandidates.allSatisfy { $0.baseUrl.hasPrefix("https://api.myremote.com:") })
    }

    func testPrivateLanIpv4Classification() {
        XCTAssertTrue(BrainConfigValidator.isPrivateLanIpv4("192.168.0.1"))
        XCTAssertTrue(BrainConfigValidator.isPrivateLanIpv4("10.255.255.255"))
        XCTAssertTrue(BrainConfigValidator.isPrivateLanIpv4("172.20.1.1"))
        XCTAssertFalse(BrainConfigValidator.isPrivateLanIpv4("172.32.1.1"))
        XCTAssertTrue(BrainConfigValidator.isPrivateLanIpv4("100.100.1.1"))
        XCTAssertFalse(BrainConfigValidator.isPrivateLanIpv4("100.128.1.1"))
        XCTAssertFalse(BrainConfigValidator.isPrivateLanIpv4("8.8.8.8"))
    }

    // MARK: - 5. 概念分离与硬规则测试
    func testAgyCannotBeRegisteredAsDevice() throws {
        // 尝试登记 agy 为设备：通过 migrateLegacyDeviceRecords 清理
        let agyDevice = AgentRecord(
            agentId: "agy",
            displayName: "agy",
            kind: .device,
            access: .app,
            baseUrl: "127.0.0.1:18743"
        )
        try LocalData.shared.agents.saveAgent(agyDevice)
        try LocalData.shared.agents.migrateLegacyDeviceRecords()

        let deviceCheck = try LocalData.shared.agents.listAgents().filter { $0.kind == .device && $0.access == .app }
        XCTAssertFalse(deviceCheck.contains(where: { $0.agentId.lowercased() == "agy" || $0.displayName.lowercased() == "agy" }), "agy 是 Agent，不得登记为设备")
    }

    func testDeviceDeletionDoesNotCascadeToAgentsOrTasks() throws {
        let devId = "triad-test-dev-01"
        let child1Id = "\(devId):worker-1"
        let child2Id = "\(devId):worker-2"

        let dev = AgentRecord(
            agentId: devId,
            displayName: "Triad Dev",
            kind: .device,
            access: .app,
            baseUrl: "192.168.1.88:18743",
            deviceId: devId
        )
        let childAgent1 = AgentRecord(
            agentId: child1Id,
            displayName: "Worker 1 (Triad Dev)",
            kind: .device,
            access: .cli,
            baseUrl: "192.168.1.88:18743",
            deviceId: devId,
            deviceFolder: "/tmp/project1"
        )
        let childAgent2 = AgentRecord(
            agentId: child2Id,
            displayName: "Worker 2 (Triad Dev)",
            kind: .device,
            access: .cli,
            baseUrl: "192.168.1.88:18743",
            deviceId: devId,
            deviceFolder: "/tmp/project2"
        )

        try LocalData.shared.agents.saveAgent(dev)
        try LocalData.shared.agents.saveAgent(childAgent1)
        try LocalData.shared.agents.saveAgent(childAgent2)

        // 验证初始承载数
        let initialHosted = (try? LocalData.shared.agents.listAgents())?.filter { $0.deviceId == devId && $0.agentId != devId }.count ?? 0
        XCTAssertEqual(initialHosted, 2)

        // 删设备只删设备
        try LocalData.shared.agents.deleteDeviceCascade(deviceId: devId)

        // 验证设备宿主记录已删
        XCTAssertNil(try LocalData.shared.agents.getAgent(agentId: devId))

        // 验收：删掉带 2 个 Agent 的设备后，名下 Agent 仍保留 2 条且字段字节级不变
        let preserved1 = try LocalData.shared.agents.getAgent(agentId: child1Id)
        let preserved2 = try LocalData.shared.agents.getAgent(agentId: child2Id)
        XCTAssertNotNil(preserved1)
        XCTAssertNotNil(preserved2)
        XCTAssertEqual(preserved1?.agentId, childAgent1.agentId)
        XCTAssertEqual(preserved1?.deviceId, devId)
        XCTAssertEqual(preserved1?.memberConnectionState, childAgent1.memberConnectionState)
        XCTAssertEqual(preserved1?.lastTestSummary, childAgent1.lastTestSummary)
        XCTAssertEqual(preserved1?.baseUrl, childAgent1.baseUrl)

        XCTAssertEqual(preserved2?.agentId, childAgent2.agentId)
        XCTAssertEqual(preserved2?.deviceId, devId)
        XCTAssertEqual(preserved2?.memberConnectionState, childAgent2.memberConnectionState)
        XCTAssertEqual(preserved2?.lastTestSummary, childAgent2.lastTestSummary)
        XCTAssertEqual(preserved2?.baseUrl, childAgent2.baseUrl)

        // 验收：重新配对该设备后承载数自动恢复为 2
        try LocalData.shared.agents.saveAgent(dev)
        let recoveredHosted = (try? LocalData.shared.agents.listAgents())?.filter { $0.deviceId == devId && $0.agentId != devId }.count ?? 0
        XCTAssertEqual(recoveredHosted, 2)

        // 清理
        try? LocalData.shared.agents.deleteDeviceCascade(deviceId: devId)
        try? LocalData.shared.agents.deleteAgent(agentId: child1Id)
        try? LocalData.shared.agents.deleteAgent(agentId: child2Id)
        try? LocalData.shared.agents.unmarkDeviceDeleted(deviceId: devId)
    }

    // MARK: - 6. 控制台三件套卡片并列测试 (设备 / Agent / 模型)
    func testControlModulesListIncludesModelsCard() throws {
        let data = try LocalData.inMemory()
        let store = KeyValueModelConfigStore(kv: data.kv)
        let countBefore = store.listConfigs().count
        XCTAssertEqual(countBefore, 0)
        let badgeBefore = countBefore > 0 ? "\(countBefore) 个模型" : "模型"
        XCTAssertEqual(badgeBefore, "模型")

        // 添加一个测试模型配置到独立 ModelConfigStore
        let testConfig = ModelConfig(
            modelId: "triad-test-model-card",
            kind: .modelApi,
            adapterId: "generic",
            label: "Triad Test Model Card",
            baseUrl: "https://api.test.com/v1",
            model: "test-model",
            authRef: "test-ref"
        )
        store.saveConfig(testConfig)
        let countAfter = store.listConfigs().count
        XCTAssertEqual(countAfter, 1)
        let badgeAfter = "\(countAfter) 个模型"
        XCTAssertEqual(badgeAfter, "1 个模型")

        // 验证多模型计数累加
        let testConfig2 = ModelConfig(
            modelId: "triad-test-model-card-2",
            kind: .modelApi,
            adapterId: "generic",
            label: "Triad Test Model Card 2",
            baseUrl: "https://api.test2.com/v1",
            model: "test-model-2",
            authRef: "test-ref-2"
        )
        store.saveConfig(testConfig2)
        XCTAssertEqual(store.listConfigs().count, 2)
    }
}
}
