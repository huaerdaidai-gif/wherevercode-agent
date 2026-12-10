// WhereverCode Agent — iOS tests
//
// 监督页执行动作（重排 / 转派 / 取消）可用性矩阵与契约载荷测试。
// 与安卓 SupervisorExecutionActionTest 同口径覆盖全部状态显隐与参数校验。

import Foundation
import XCTest
@testable import WhereverCodeAgent

final class SupervisorExecutionActionTests: XCTestCase {

    private let now = Date(timeIntervalSince1970: 10_000)

    private func makeTask(
        status: String,
        leaseExpiresAt: Date? = nil,
        updatedAt: Date? = nil,
        version: Int? = 3,
        decisionReason: String? = nil,
        channelId: String? = "ch_main",
        assigneeId: String? = "agent_a"
    ) -> SupervisorCurrentTask {
        SupervisorCurrentTask(
            id: "task_1",
            title: "测试任务",
            status: status,
            claimedAt: Date(timeIntervalSince1970: 8_000),
            leaseExpiresAt: leaseExpiresAt,
            lastProgressAt: Date(timeIntervalSince1970: 8_500),
            version: version,
            decisionReason: decisionReason,
            updatedAt: updatedAt,
            channelId: channelId,
            assigneeId: assigneeId,
            assigneeName: "Seat A"
        )
    }

    func testAvailabilityMatrixForQueued() {
        let actions = SupervisorTaskActionMatrix.availableActions(for: makeTask(status: "queued"), now: now)
        XCTAssertEqual(actions, [.reassign, .cancel])
    }

    func testAvailabilityMatrixForClaimedDependsOnLease() {
        let activeLease = makeTask(status: "claimed", leaseExpiresAt: now.addingTimeInterval(120))
        XCTAssertEqual(SupervisorTaskActionMatrix.availableActions(for: activeLease, now: now), [.cancel])

        let expiredLease = makeTask(status: "claimed", leaseExpiresAt: now.addingTimeInterval(-1))
        XCTAssertEqual(SupervisorTaskActionMatrix.availableActions(for: expiredLease, now: now), [.requeue, .cancel])

        let exactBoundary = makeTask(status: "claimed", leaseExpiresAt: now)
        XCTAssertTrue(SupervisorTaskActionMatrix.canRequeue(exactBoundary, now: now))

        let missingLease = makeTask(status: "claimed", leaseExpiresAt: nil)
        XCTAssertFalse(SupervisorTaskActionMatrix.canRequeue(missingLease, now: now))
    }

    func testAvailabilityMatrixForDispatchedRequiresOneHourAge() {
        let fresh = makeTask(status: "dispatched", updatedAt: now.addingTimeInterval(-3599))
        XCTAssertEqual(SupervisorTaskActionMatrix.availableActions(for: fresh, now: now), [.reassign, .cancel])

        let stale = makeTask(status: "dispatched", updatedAt: now.addingTimeInterval(-3600))
        XCTAssertEqual(SupervisorTaskActionMatrix.availableActions(for: stale, now: now), [.requeue, .reassign, .cancel])
    }

    func testAvailabilityMatrixForNeedsDecisionRequiresReleasedAndVersion() {
        let releasedWithVersion = makeTask(status: "needs_decision", version: 7, decisionReason: "released")
        XCTAssertEqual(SupervisorTaskActionMatrix.availableActions(for: releasedWithVersion, now: now), [.requeue, .reassign, .cancel])

        let releasedNoVersion = makeTask(status: "needs_decision", version: nil, decisionReason: "released")
        XCTAssertFalse(SupervisorTaskActionMatrix.canRequeue(releasedNoVersion, now: now))
        XCTAssertTrue(SupervisorTaskActionMatrix.canReassign(releasedNoVersion))
        XCTAssertTrue(SupervisorTaskActionMatrix.canCancel(releasedNoVersion))

        let otherDecision = makeTask(status: "needs_decision", version: 7, decisionReason: "review_exhausted")
        XCTAssertEqual(SupervisorTaskActionMatrix.availableActions(for: otherDecision, now: now), [.reassign, .cancel])
    }

    func testAvailabilityMatrixHidesAllForReviewAndTerminalStates() {
        for state in ["in_review", "reviewing", "done", "completed", "cancelled", "failed", ""] {
            let task = makeTask(status: state, leaseExpiresAt: now.addingTimeInterval(-10))
            XCTAssertEqual(
                SupervisorTaskActionMatrix.availableActions(for: task, now: now),
                [],
                "state=\(state) should have no execution actions"
            )
        }
    }

    func testDangerousFlagOnlyOnCancel() {
        XCTAssertTrue(SupervisorTaskExecutionAction.cancel.isDangerous)
        XCTAssertFalse(SupervisorTaskExecutionAction.requeue.isDangerous)
        XCTAssertFalse(SupervisorTaskExecutionAction.reassign.isDangerous)
    }

    func testPayloadBuildersStrictKeysAndValidation() throws {
        let requeue = try SupervisorTaskActionPayload.buildRequeueArgs(taskID: "t1", reason: "租约过期重排", expectedVersion: 5)
        XCTAssertEqual(Set(requeue.keys), Set(["task_id", "reason", "expected_version"]))
        XCTAssertEqual(requeue["task_id"] as? String, "t1")
        XCTAssertEqual(requeue["reason"] as? String, "租约过期重排")
        XCTAssertEqual(requeue["expected_version"] as? Int, 5)

        let cancelNoVer = try SupervisorTaskActionPayload.buildCancelArgs(taskID: "t2", reason: "重复单清理", expectedVersion: nil)
        XCTAssertEqual(Set(cancelNoVer.keys), Set(["task_id", "reason"]))

        let reassign = try SupervisorTaskActionPayload.buildReassignArgs(taskID: "t3", agentID: "agent_b", reason: "改派空闲席位", expectedVersion: 2)
        XCTAssertEqual(Set(reassign.keys), Set(["task_id", "agent", "reason", "expected_version"]))
        XCTAssertEqual(reassign["agent"] as? String, "agent_b")

        XCTAssertThrowsError(try SupervisorTaskActionPayload.buildCancelArgs(taskID: "t2", reason: "   ", expectedVersion: nil))
        XCTAssertThrowsError(try SupervisorTaskActionPayload.buildReassignArgs(taskID: "t3", agentID: " ", reason: "理由", expectedVersion: nil))
    }

    func testTaskDictParsingPreservesExecutionActionFields() {
        let dict: [String: Any] = [
            "task_id": "t99",
            "title": "单子",
            "state": "needs_decision",
            "version": 12,
            "decision_reason": "released",
            "updated_at": 9000.0,
            "channel_id": "ch_dev",
            "assignee_id": "ag_1",
            "assignee_name": "AGY",
        ]
        let parsed = SupervisorCurrentTask(dict: dict)
        XCTAssertNotNil(parsed)
        XCTAssertEqual(parsed?.version, 12)
        XCTAssertEqual(parsed?.decisionReason, "released")
        XCTAssertEqual(parsed?.channelId, "ch_dev")
        XCTAssertEqual(parsed?.assigneeId, "ag_1")
        XCTAssertEqual(parsed?.assigneeName, "AGY")
        XCTAssertTrue(SupervisorTaskActionMatrix.canRequeue(parsed!, now: now))
    }

    func testAvailabilityMatrixNormalizesStatusCaseAndWhitespace() {
        let queued = makeTask(status: "  QUEUED  ")
        XCTAssertEqual(SupervisorTaskActionMatrix.availableActions(for: queued, now: now), [.reassign, .cancel])

        let released = makeTask(status: " NEEDS_DECISION ", version: 4, decisionReason: " RELEASED ")
        XCTAssertEqual(SupervisorTaskActionMatrix.availableActions(for: released, now: now), [.requeue, .reassign, .cancel])
    }
    func testSessionLiveSnapshotParsing() {
        let dict: [String: Any] = [
            "agent_id": "seat_a",
            "session": ["session_id": "s1", "title": "会话", "state": "running",
                        "started_at": 9000.0, "last_frame_at": "1970-01-01T02:40:00Z", "last_seq": 7],
            "frames": [["seq": 7, "kind": "output", "text": "hello", "at": 9600.0, "source": "seat"]],
            "next_after_seq": 7,
            "inputs": [["input_id": "i1", "kind": "instruction", "status": "acked",
                        "created_at": 9500.0, "delivered_at": 9510.0, "acked_at": 9520.0]],
            "activity": [["task_id": "t1", "title": "单子", "kind": "progress", "text": "推进中", "at": 9400.0]],
            "as_of": 9700.0,
        ]
        let snap = SessionLiveSnapshot.parse(dict)
        XCTAssertEqual(snap.agentId, "seat_a")
        XCTAssertEqual(snap.session?.sessionId, "s1")
        XCTAssertEqual(snap.session?.lastSeq, 7)
        XCTAssertEqual(snap.session?.lastFrameAt, Date(timeIntervalSince1970: 9600))
        XCTAssertEqual(snap.frames.first?.text, "hello")
        XCTAssertEqual(snap.nextAfterSeq, 7)
        XCTAssertEqual(snap.inputs.first?.status, "acked")
        XCTAssertEqual(snap.activity.first?.taskId, "t1")
        XCTAssertEqual(snap.asOf, Date(timeIntervalSince1970: 9700))

        let empty = SessionLiveSnapshot.parse(["agent_id": "seat_b", "session": NSNull()], fallbackAgentId: "seat_b")
        XCTAssertNil(empty.session)
        XCTAssertTrue(empty.frames.isEmpty)
    }

    func testSessionLivePayloadBuilders() throws {
        let snapArgs = try SessionLivePayload.snapshotArgs(agentID: " seat_a ", afterSeq: 3, limit: 50)
        XCTAssertEqual(Set(snapArgs.keys), Set(["agent_id", "after_seq", "limit"]))
        XCTAssertEqual(snapArgs["agent_id"] as? String, "seat_a")

        let instruction = try SessionLivePayload.inputArgs(
            agentID: "seat_a", kind: "instruction", text: " 继续 ", sessionID: "s1", idempotencyKey: "k1")
        XCTAssertEqual(Set(instruction.keys), Set(["agent_id", "kind", "text", "session_id", "idempotency_key"]))
        XCTAssertEqual(instruction["text"] as? String, "继续")

        let tap = try SessionLivePayload.inputArgs(agentID: "seat_a", kind: "tap", x: 0.25, y: 0.75)
        XCTAssertEqual(tap["x"] as? Double, 0.25)
        XCTAssertEqual(tap["y"] as? Double, 0.75)

        XCTAssertThrowsError(try SessionLivePayload.inputArgs(agentID: "seat_a", kind: "instruction", text: "  "))
        XCTAssertThrowsError(try SessionLivePayload.inputArgs(agentID: "seat_a", kind: "tap", x: 1.2, y: 0.5))
        XCTAssertThrowsError(try SessionLivePayload.inputArgs(agentID: " ", kind: "tap", x: 0.5, y: 0.5))
        XCTAssertThrowsError(try SessionLivePayload.snapshotArgs(agentID: ""))

        let normalized = SessionLivePayload.normalizedTap(x: 50, y: 200, width: 200, height: 100)
        XCTAssertEqual(normalized?.x, 0.25)
        XCTAssertEqual(normalized?.y, 1.0)
        XCTAssertNil(SessionLivePayload.normalizedTap(x: 1, y: 1, width: 0, height: 100))
    }

    func testSessionLiveInputResultParsing() throws {
        let result = try SessionLiveInputResult.parse(
            ["ok": true, "input_id": "i9", "agent_id": "seat_a", "kind": "tap",
             "status": "queued", "created_at": 9600.0, "replayed": false])
        XCTAssertEqual(result.inputId, "i9")
        XCTAssertEqual(result.status, "queued")
        XCTAssertThrowsError(try SessionLiveInputResult.parse(["ok": false, "error": "席位离线"]))
    }
}

