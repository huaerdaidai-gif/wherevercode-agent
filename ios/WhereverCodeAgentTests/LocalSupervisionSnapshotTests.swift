// WhereverCode Agent — iOS tests
//
// 本地模式监督数据源（supervision_card / supervision_snapshot）口径测试。
// 与安卓 LocalSupervisionSnapshotTest 同口径断言：
// - 领单即执行中、300s 停摆、600s 租约预警、待审/待决/排队计数
// - 本地无对应概念字段如实置空/空数组，不编造在线状态或实例
// - source="local" 明确标注，不假装连着远程平台

import Foundation
import XCTest
@testable import WhereverCodeAgent

final class LocalSupervisionSnapshotTests: XCTestCase {

    private final class ClockBox {
        var now: Double = 10_000.0
    }

    private func newService(_ clock: ClockBox) -> LocalChannelService {
        let service = LocalChannelService(
            persistence: InMemoryLocalChannelPersistence(),
            clock: { clock.now },
            taskPersistence: InMemoryTaskDispatchPersistence()
        )
        service.registerAgent(agentId: "dev_1", agentName: "Dev One", roles: ["dev"])
        service.registerAgent(agentId: "rev_1", agentName: "Reviewer One", roles: ["review"])
        return service
    }

    private func callOwner(_ service: LocalChannelService, _ tool: String, _ args: [String: Any] = [:]) throws -> [String: Any] {
        try service.dispatch(tool: tool, args: args, callerId: LocalPlatform.appAgentID, callerName: LocalPlatform.appAgentName)
    }

    private func callAgent(
        _ service: LocalChannelService,
        agentId: String,
        agentName: String,
        _ tool: String,
        _ args: [String: Any] = [:]
    ) throws -> [String: Any] {
        try service.dispatch(tool: tool, args: args, callerId: agentId, callerName: agentName)
    }

    func testSupervisionCardMatchesPlatformThresholdsAndHonestLocalFields() throws {
        let clock = ClockBox()
        let service = newService(clock)

        let started = try callOwner(service, "start_task", [
            "project_id": "proj_local",
            "agent": "dev_1",
            "title": "本地执行单",
            "goal": "验证本地监督口径",
        ])
        let taskId = ((started["task"] as? [String: Any])?["task_id"] as? String) ?? ""
        XCTAssertFalse(taskId.isEmpty)

        // 1) 刚建单：queued_tasks=1, working_tasks=0
        let beforeClaim = try callOwner(service, "supervision_card")
        XCTAssertEqual(beforeClaim["source"] as? String, "local")
        XCTAssertEqual(beforeClaim["stall_after_seconds"] as? Double, 300.0)
        XCTAssertEqual(beforeClaim["lease_expiring_within_seconds"] as? Double, 600.0)
        let beforeSummary = SupervisorSummary.from(dict: beforeClaim)
        XCTAssertEqual(beforeSummary?.workingTasks, 0)
        XCTAssertEqual(beforeSummary?.queuedTasks, 1)

        // 2) 领单即执行中，未停摆，未临近租约到期
        _ = try callAgent(service, agentId: "dev_1", agentName: "Dev One", "claim_task", ["task_id": taskId])
        let claimedCard = try callOwner(service, "supervision_card")
        let claimedSummary = SupervisorSummary.from(dict: claimedCard)
        XCTAssertEqual(claimedSummary?.workingTasks, 1)
        XCTAssertEqual(claimedSummary?.queuedTasks, 0)
        XCTAssertEqual(claimedSummary?.stalledSeats, 0)

        let seats = SupervisorSeat.list(from: claimedCard)
        let devSeat = try XCTUnwrap(seats.first(where: { $0.id == "dev_1" }))
        XCTAssertEqual(devSeat.currentTask?.status, "claimed")
        XCTAssertEqual(devSeat.cardStalled, false)
        XCTAssertEqual(devSeat.cardLeaseExpiring, false)
        XCTAssertNil(devSeat.presenceState)
        XCTAssertEqual(SupervisorSourceMode.from(dict: claimedCard), .local)

        // 3) 推进 301 秒无进度 -> 停摆（>300s）
        clock.now += 901.0
        let stalledCard = try callOwner(service, "supervision_card")
        XCTAssertEqual(SupervisorSummary.from(dict: stalledCard)?.stalledSeats, 1)
        let stalledSeat = try XCTUnwrap(SupervisorSeat.list(from: stalledCard).first(where: { $0.id == "dev_1" }))
        XCTAssertEqual(stalledSeat.cardStalled, true)
        XCTAssertEqual(stalledSeat.stalledMinutes, 15)
        XCTAssertEqual(stalledSeat.stalledText, "停摆 15 分钟")

        // 4) 上报进度 -> 停摆解除
        _ = try callAgent(service, agentId: "dev_1", agentName: "Dev One", "report_progress", [
            "task_id": taskId,
            "text": "正在跑测试",
        ])
        let resumedCard = try callOwner(service, "supervision_card")
        XCTAssertEqual(SupervisorSummary.from(dict: resumedCard)?.stalledSeats, 0)
        let resumedSeat = try XCTUnwrap(SupervisorSeat.list(from: resumedCard).first(where: { $0.id == "dev_1" }))
        XCTAssertEqual(resumedSeat.cardStalled, false)
        XCTAssertEqual(resumedSeat.stalledMinutes, 0)
        XCTAssertNil(resumedSeat.stalledText)

        // 5) 推进至租约剩余 <600s -> lease_expiring=true
        clock.now += 6700.0
        let expiringCard = try callOwner(service, "supervision_card")
        let expiringSeat = try XCTUnwrap(SupervisorSeat.list(from: expiringCard).first(where: { $0.id == "dev_1" }))
        XCTAssertEqual(expiringSeat.cardLeaseExpiring, true)
    }

    func testSupervisionSnapshotCountsStatesAndKeepsUnmappedFieldsEmpty() throws {
        let clock = ClockBox()
        clock.now = 20_000.0
        let service = newService(clock)

        _ = try callOwner(service, "start_task", [
            "project_id": "p1",
            "agent": "dev_1",
            "title": "排队单",
            "goal": "g1",
        ])

        let reviewStart = try callOwner(service, "start_task", [
            "project_id": "p1",
            "agent": "dev_1",
            "reviewer": "rev_1",
            "title": "待审单",
            "goal": "g2",
        ])
        let tReview = try XCTUnwrap((reviewStart["task"] as? [String: Any])?["task_id"] as? String)
        _ = try callAgent(service, agentId: "dev_1", agentName: "Dev One", "claim_task", ["task_id": tReview])
        _ = try callAgent(service, agentId: "dev_1", agentName: "Dev One", "submit_result", [
            "task_id": tReview,
            "summary": "完成提交",
            "commit": "abcdef1234567",
        ])

        let decisionStart = try callOwner(service, "start_task", [
            "project_id": "p1",
            "agent": "dev_1",
            "title": "待决单",
            "goal": "g3",
        ])
        let tDecision = try XCTUnwrap((decisionStart["task"] as? [String: Any])?["task_id"] as? String)
        _ = try callAgent(service, agentId: "dev_1", agentName: "Dev One", "claim_task", ["task_id": tDecision])
        _ = try callAgent(service, agentId: "dev_1", agentName: "Dev One", "release_task", [
            "task_id": tDecision,
            "reason": "本地阻塞释放",
        ])

        let snap = try callOwner(service, "supervision_snapshot", ["project_id": "p1"])
        XCTAssertEqual(snap["authorized"] as? Bool, true)
        XCTAssertEqual(snap["source"] as? String, "local")
        XCTAssertEqual((snap["instances"] as? [[String: Any]])?.count, 0)
        XCTAssertEqual((snap["claims"] as? [[String: Any]])?.count, 0)
        XCTAssertEqual((snap["device_groups"] as? [[String: Any]])?.count, 0)
        XCTAssertGreaterThanOrEqual((snap["tasks"] as? [[String: Any]])?.count ?? 0, 3)
        XCTAssertGreaterThan((snap["events"] as? [[String: Any]])?.count ?? 0, 0)

        let summary = try XCTUnwrap(SupervisorSummary.from(dict: snap))
        XCTAssertEqual(summary.workingTasks, 0)
        XCTAssertEqual(summary.reviewingTasks, 1)
        XCTAssertEqual(summary.needsDecisionTasks, 1)
        XCTAssertGreaterThanOrEqual(summary.queuedTasks, 1)
    }

    func testSupervisionRosterExcludesMachineOwner() throws {
        let clock = ClockBox()
        let service = newService(clock)
        service.registerAgent(agentId: LocalPlatform.appAgentID, agentName: LocalPlatform.appAgentName, roles: [])
        service.registerAgent(agentId: "app", agentName: "App", roles: [])
        let card = try callOwner(service, "supervision_card")
        // N4：只计 dev_1 / rev_1 两席，机主 local-app 与 app 不计入。
        XCTAssertEqual(card["seat_count"] as? Int, 2)
        XCTAssertEqual(SupervisorSummary.from(dict: card)?.totalSeats, 2)
        let seatIds = SupervisorSeat.list(from: card).map(\.id)
        XCTAssertFalse(seatIds.contains(LocalPlatform.appAgentID))
        XCTAssertFalse(seatIds.contains("app"))
    }

    func testSupervisionCardRejectsUnknownArguments() {
        let service = newService(ClockBox())
        XCTAssertThrowsError(try callOwner(service, "supervision_card", ["bad_key": 1]))
    }
}
