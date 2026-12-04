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
}
