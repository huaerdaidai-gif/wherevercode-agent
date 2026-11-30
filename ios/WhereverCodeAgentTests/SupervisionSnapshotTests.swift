import XCTest
@testable import WhereverCodeAgent

/// S3 只读监督控制台 · 快照逻辑单测（与安卓 SupervisionSnapshotTest 同构）。
final class SupervisionSnapshotTests: XCTestCase {

    private let now = 1_796_048_000.0

    private func task(
        leaseUntilSeconds: Double? = nil,
        verdict: String? = nil,
        feedback: String? = nil,
        decisionReason: String? = nil
    ) -> SupervisionTask {
        SupervisionTask(
            id: "t1",
            state: "claimed",
            stateLabel: "执行中",
            assignee: "a1",
            claimedBy: "a1",
            leaseUntilSeconds: leaseUntilSeconds,
            verdict: verdict,
            feedback: feedback,
            decisionReason: decisionReason,
            reworkPending: false,
            branch: nil,
            commit: nil,
            prUrl: nil,
            version: 1,
            createdAtSeconds: now - 600,
            updatedAtSeconds: now - 60
        )
    }

    private func instance(
        lastHeartbeatSeconds: Double? = nil,
        ageSeconds: Double? = nil,
        fresh: Bool? = nil
    ) -> SupervisionInstance {
        SupervisionInstance(
            agentId: "a1",
            alias: "席位",
            state: "online",
            lastHeartbeatSeconds: lastHeartbeatSeconds ?? (now - 10),
            ageSeconds: ageSeconds,
            fresh: fresh
        )
    }

    func testQuotaNullShowsUnknownLabel() {
        XCTAssertEqual("未知", SupervisionSnapshotLogic.quotaLabel(SupervisionQuota(agentId: "a1", quota: nil, lastReportSeconds: nil)))
        XCTAssertEqual("未知", SupervisionSnapshotLogic.quotaLabel(SupervisionQuota(agentId: "a1", quota: "  ", lastReportSeconds: nil)))
        XCTAssertEqual("剩 120 次", SupervisionSnapshotLogic.quotaLabel(SupervisionQuota(agentId: "a1", quota: "剩 120 次", lastReportSeconds: now)))
    }

    func testLeaseRemainingTextCoversMissingExpiredAndFuture() {
        XCTAssertEqual("", SupervisionSnapshotLogic.leaseRemainingText(leaseUntilSeconds: nil, nowSeconds: now))
        XCTAssertEqual("租约已过期", SupervisionSnapshotLogic.leaseRemainingText(leaseUntilSeconds: now - 10, nowSeconds: now))
        XCTAssertEqual("剩 30 分钟", SupervisionSnapshotLogic.leaseRemainingText(leaseUntilSeconds: now + 1800, nowSeconds: now))
        XCTAssertEqual("剩 2 小时", SupervisionSnapshotLogic.leaseRemainingText(leaseUntilSeconds: now + 7200, nowSeconds: now))
    }

    func testStuckReasonPrefersDecisionReasonThenFeedbackThenVerdict() {
        XCTAssertEqual("等审查", SupervisionSnapshotLogic.stuckReason(task(verdict: "结论", feedback: "反馈", decisionReason: "等审查")))
        XCTAssertEqual("反馈", SupervisionSnapshotLogic.stuckReason(task(verdict: "结论", feedback: "反馈")))
        XCTAssertEqual("结论", SupervisionSnapshotLogic.stuckReason(task(verdict: "结论")))
        XCTAssertEqual("", SupervisionSnapshotLogic.stuckReason(task()))
    }

    func testStaleInstanceFollowsFreshFlagWhenPresent() {
        XCTAssertFalse(SupervisionSnapshotLogic.isStaleInstance(instance(fresh: true), nowSeconds: now))
        XCTAssertTrue(SupervisionSnapshotLogic.isStaleInstance(instance(fresh: false), nowSeconds: now))
    }

    func testStaleInstanceFallsBackToHeartbeatAge() {
        XCTAssertFalse(SupervisionSnapshotLogic.isStaleInstance(instance(lastHeartbeatSeconds: now - 10), nowSeconds: now))
        XCTAssertTrue(SupervisionSnapshotLogic.isStaleInstance(instance(lastHeartbeatSeconds: now - 3600), nowSeconds: now))
        XCTAssertTrue(SupervisionSnapshotLogic.isStaleInstance(instance(lastHeartbeatSeconds: 0.0), nowSeconds: now))
    }

    func testThreeStateSamplesAreDistinctAndHonest() {
        let normal = SupervisionSnapshotLogic.sampleNormal(nowSeconds: now)
        XCTAssertFalse(normal.unauthorized)
        XCTAssertEqual(1, normal.tasks.count)
        XCTAssertFalse(SupervisionSnapshotLogic.isStaleInstance(normal.instances[0], nowSeconds: now))
        XCTAssertEqual("剩 1 小时", SupervisionSnapshotLogic.leaseRemainingText(leaseUntilSeconds: normal.tasks[0].leaseUntilSeconds, nowSeconds: now))

        let stale = SupervisionSnapshotLogic.sampleStale(nowSeconds: now)
        XCTAssertFalse(stale.unauthorized)
        XCTAssertTrue(SupervisionSnapshotLogic.isStaleInstance(stale.instances[0], nowSeconds: now))
        XCTAssertEqual("租约已过期", SupervisionSnapshotLogic.leaseRemainingText(leaseUntilSeconds: stale.tasks[0].leaseUntilSeconds, nowSeconds: now))
        XCTAssertEqual("等待审查结论", SupervisionSnapshotLogic.stuckReason(stale.tasks[0]))
        XCTAssertEqual("未知", SupervisionSnapshotLogic.quotaLabel(stale.quotas[0]))

        let unauthorized = SupervisionSnapshotLogic.sampleUnauthorized()
        XCTAssertTrue(unauthorized.unauthorized)
        XCTAssertTrue(unauthorized.tasks.isEmpty)
        XCTAssertTrue(unauthorized.instances.isEmpty)
    }
}

/// S3 只读监督页 · 呈现映射单测（与安卓 SupervisionPresentationTest 同构）。
final class SupervisionPresentationTests: XCTestCase {

    private let now = 1_796_048_000.0

    private func inst(lastHeartbeatSeconds: Double, ageSeconds: Double? = nil) -> SupervisionInstance {
        SupervisionInstance(agentId: "a1", alias: nil, state: "online", lastHeartbeatSeconds: lastHeartbeatSeconds, ageSeconds: ageSeconds, fresh: nil)
    }

    func testHeartbeatAgeTextCoversMissingAndRanges() {
        XCTAssertEqual("无心跳记录", SupervisionPresentation.heartbeatAgeText(inst(lastHeartbeatSeconds: 0.0), nowSeconds: now))
        XCTAssertEqual("10 秒前", SupervisionPresentation.heartbeatAgeText(inst(lastHeartbeatSeconds: now - 10), nowSeconds: now))
        XCTAssertEqual("30 分钟前", SupervisionPresentation.heartbeatAgeText(inst(lastHeartbeatSeconds: now - 1800), nowSeconds: now))
        XCTAssertEqual("2 小时前", SupervisionPresentation.heartbeatAgeText(inst(lastHeartbeatSeconds: now - 7200), nowSeconds: now))
        XCTAssertEqual("3 天前", SupervisionPresentation.heartbeatAgeText(inst(lastHeartbeatSeconds: now - 259200), nowSeconds: now))
    }

    func testNormalSampleMapsToFreshRows() {
        let page = SupervisionPresentation.page(SupervisionSnapshotLogic.sampleNormal(nowSeconds: now), nowSeconds: now)
        XCTAssertFalse(page.unauthorized)
        XCTAssertEqual(1, page.tasks.count)
        XCTAssertEqual("执行中", page.tasks[0].stateLabel)
        XCTAssertEqual("剩 1 小时", page.tasks[0].leaseText)
        XCTAssertEqual("", page.tasks[0].stuckReason)
        XCTAssertFalse(page.instances[0].stale)
        XCTAssertEqual("10 秒前", page.instances[0].ageText)
        XCTAssertEqual(["sample-agent · claimed ×1"], page.claimLines)
        XCTAssertEqual("剩 120 次", page.quotas[0].label)
    }

    func testStaleSampleMapsToStaleRowsWithReason() {
        let page = SupervisionPresentation.page(SupervisionSnapshotLogic.sampleStale(nowSeconds: now), nowSeconds: now)
        XCTAssertFalse(page.unauthorized)
        XCTAssertTrue(page.instances[0].stale)
        XCTAssertEqual("租约已过期", page.tasks[0].leaseText)
        XCTAssertEqual("等待审查结论", page.tasks[0].stuckReason)
        XCTAssertTrue(page.tasks[0].reworkPending)
        XCTAssertEqual("未知", page.quotas[0].label)
    }

    func testUnauthorizedSampleMapsToLabelledEmptyPage() {
        let page = SupervisionPresentation.page(SupervisionSnapshotLogic.sampleUnauthorized(), nowSeconds: now)
        XCTAssertTrue(page.unauthorized)
        XCTAssertTrue(page.tasks.isEmpty)
        XCTAssertTrue(page.instances.isEmpty)
        XCTAssertTrue(page.claimLines.isEmpty)
        XCTAssertTrue(page.quotas.isEmpty)
    }

    func testClaimLineHandlesUnassigned() {
        XCTAssertEqual("未归属 · queued ×2", SupervisionPresentation.claimLine(SupervisionClaim(agentId: nil, state: "queued", count: 2)))
    }
}
