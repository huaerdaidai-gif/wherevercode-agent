// Rust runtime whole-block wiring tests: real FFI against a temp
// sandbox root (Xcode Simulator target only; excluded from SwiftPM
// like RustCoreWiringTests).
//
// SPDX-License-Identifier: Apache-2.0

import XCTest
@testable import WhereverCodeAgent

final class RustRuntimeWiringTests: XCTestCase {
    private func tempRoot() -> String {
        let dir = FileManager.default.temporaryDirectory
            .appendingPathComponent("rust-runtime-\(UUID().uuidString)")
        return dir.path
    }

    override func tearDown() {
        RustRuntimeWiring.resetForTests()
        super.tearDown()
    }

    func testStartupOpensWholeBlockAndDedupSurvivesRestart() throws {
        let root = tempRoot()
        let result = RustRuntimeWiring.startup(root: root, nowMs: 1_000)
        guard case .rust = result else {
            return XCTFail("expected rust startup, got \(result)")
        }
        XCTAssertTrue(RustRuntimeWiring.isRustActive)
        XCTAssertEqual(
            RustRuntimeWiring.inboxOffer(
                channelId: "c", messageId: "m", seatId: "muse4"), true)
        XCTAssertEqual(
            RustRuntimeWiring.inboxOffer(
                channelId: "c", messageId: "m", seatId: "muse4"), false)
        let receipt = RustRuntimeWiring.submitJob(
            key: "job-1", payload: Data("ping".utf8),
            deadlineMs: nil, nowMs: 1_001)
        XCTAssertEqual(receipt?.state, "queued")
        let claim = RustRuntimeWiring.claimNextJob(nowMs: 1_002)
        XCTAssertEqual(claim?.key, "job-1")
        let done = RustRuntimeWiring.completeJob(
            key: "job-1", success: true, output: Data("pong".utf8),
            error: "")
        XCTAssertEqual(done?.outcomeKind, "completed")
        XCTAssertEqual(RustRuntimeWiring.gatewayDecide(host: "example.com"),
                       "direct")
        XCTAssertEqual(RustRuntimeWiring.handIsStopped(), false)
        // Restart against the same root: dedup stays duplicate.
        RustRuntimeWiring.resetForTests()
        let again = RustRuntimeWiring.startup(root: root, nowMs: 2_000)
        guard case .rust = again else {
            return XCTFail("expected rust restart, got \(again)")
        }
        XCTAssertEqual(
            RustRuntimeWiring.inboxOffer(
                channelId: "c", messageId: "m", seatId: "muse4"), false)
    }

    func testInvalidRootFallsBackToLegacy() {
        let result = RustRuntimeWiring.startup(root: "", nowMs: 1_000)
        XCTAssertEqual(
            result,
            .legacyFallback(code: RustRuntimeWiring.failureCode))
        XCTAssertFalse(RustRuntimeWiring.isRustActive)
        XCTAssertNil(RustRuntimeWiring.inboxOffer(
            channelId: "c", messageId: "m", seatId: "muse4"))
    }

    func testFullWrapperSurfaceAndFailureContract() {
        let root = tempRoot()
        // Unavailable before startup is distinct from failure.
        if case .unavailable = RustRuntimeWiring.gatewayDecideResult(host: "example.com") {} else {
            XCTFail("expected unavailable")
        }
        _ = RustRuntimeWiring.startup(root: root, nowMs: 1_000)
        XCTAssertTrue(RustRuntimeWiring.isRustActive)
        // Bridge hooks registered for production call sites.
        XCTAssertNotNil(RustRuntimeBridge.inboxOfferHook)
        XCTAssertNotNil(RustRuntimeBridge.auditAppendHook)
        XCTAssertNotNil(RustRuntimeBridge.handIsStoppedHook)
        XCTAssertNotNil(RustRuntimeBridge.taskMirrorHook)
        // Full surface smoke: frame, task, gateway rules, hand stop.
        if case .rust(let encoded) = RustRuntimeWiring.frameEncodeResult(messageType: 1, payload: Data("hi".utf8)) {
            if case .rust(let frame) = RustRuntimeWiring.frameDecodeResult(bytes: encoded) {
                XCTAssertEqual(frame?.payload, Data("hi".utf8))
            } else { XCTFail("frame decode") }
        } else { XCTFail("frame encode") }
        // No live TCP probe in unit tests: a real connect can block
        // the simulator test process; hook registration is asserted
        // in testTaskMirrorStableMappingTransitionsAndRestart.
        if case .rust = RustRuntimeWiring.gatewaySetUserRulesResult(rules: [RuntimeGatewayRule(suffix: "example.com", action: "reject")]) {} else {
            XCTFail("gateway rules")
        }
        XCTAssertEqual(RustRuntimeWiring.gatewayDecide(host: "example.com"), "reject")
        if case .rust = RustRuntimeWiring.handEmergencyStopResult(atMs: 1, actor: "test") {} else { XCTFail("hand stop") }
        XCTAssertEqual(RustRuntimeWiring.handIsStopped(), true)
        if case .rust = RustRuntimeWiring.handResetStopResult(atMs: 2, actor: "test") {} else { XCTFail("hand reset") }
    }

    func testTaskMirrorStableMappingTransitionsAndRestart() {
        let root = tempRoot()
        _ = RustRuntimeWiring.startup(root: root, nowMs: 1_000)
        XCTAssertTrue(RustRuntimeWiring.isRustActive)
        // Create once, repeat + active transitions do not duplicate.
        for state in ["queued", "queued", "working", "working", "review"] {
            if case .rust = RustRuntimeWiring.mirrorTaskResult(localId: "local-1", state: state, agent: "ios-shell") {} else {
                XCTFail("mirror \(state)")
            }
        }
        if case .rust(let ids) = RustRuntimeWiring.taskIdsResult() {
            XCTAssertEqual(ids.count, 1)
        } else { XCTFail("task ids") }
        // Terminal withdraws; repeat terminal no-op; reopen reuses id.
        _ = RustRuntimeWiring.mirrorTaskResult(localId: "local-1", state: "completed", agent: "ios-shell")
        _ = RustRuntimeWiring.mirrorTaskResult(localId: "local-1", state: "completed", agent: "ios-shell")
        _ = RustRuntimeWiring.mirrorTaskResult(localId: "local-1", state: "queued", agent: "ios-shell")
        if case .rust(let ids) = RustRuntimeWiring.taskIdsResult() {
            XCTAssertEqual(ids.count, 1)
        } else { XCTFail("task ids after reopen") }
        // Restart: mapping persisted, still one Rust task.
        RustRuntimeWiring.resetForTests()
        _ = RustRuntimeWiring.startup(root: root, nowMs: 2_000)
        _ = RustRuntimeWiring.mirrorTaskResult(localId: "local-1", state: "working", agent: "ios-shell")
        if case .rust(let ids) = RustRuntimeWiring.taskIdsResult() {
            XCTAssertEqual(ids.count, 1)
        } else { XCTFail("task ids after restart") }
        // Production hooks for whole block registered.
        let hooks = RustRuntimeBridge.hooks
        XCTAssertNotNil(hooks.jobSubmit); XCTAssertNotNil(hooks.jobComplete)
        XCTAssertNotNil(hooks.frameRoundTrip); XCTAssertNotNil(hooks.tcpProbe)
        XCTAssertNotNil(hooks.gatewayDecide)
        if case .rust(true) = hooks.frameRoundTrip!(Data("hi".utf8)) {} else { XCTFail("frame hook") }
        // tcpProbe hook registered above; not invoked live in tests.
    }

    func testNilRootFailsClosedNoTempFallback() {
        let result = RustRuntimeWiring.startup(root: nil, nowMs: 1_000)
        XCTAssertEqual(result, .legacyFallback(code: RustRuntimeWiring.failureCode))
        XCTAssertFalse(RustRuntimeWiring.isRustActive)
    }

    func testStartupFailureNotCachedRetries() {
        let bad = RustRuntimeWiring.startup(root: "", nowMs: 1_000)
        guard case .legacyFallback = bad else { return XCTFail("expected fallback") }
        let good = RustRuntimeWiring.startup(root: tempRoot(), nowMs: 2_000)
        guard case .rust = good else { return XCTFail("retry after failure must open, got \(good)") }
    }

    func testTaskMapCorruptionFailsClosedNoDuplicate() throws {
        let root = tempRoot()
        _ = RustRuntimeWiring.startup(root: root, nowMs: 1_000)
        XCTAssertTrue(RustRuntimeWiring.isRustActive)
        if case .rust = RustRuntimeWiring.mirrorTaskResult(localId: "local-1", state: "queued", agent: "ios-shell") {} else {
            XCTFail("first mirror")
        }
        // Corrupt the persisted mapping: load must fail closed,
        // not fold into an empty map that creates duplicates.
        let mapURL = URL(fileURLWithPath: root).appendingPathComponent("task-map.json")
        try Data("not json".utf8).write(to: mapURL)
        if case .failed(let code) = RustRuntimeWiring.mirrorTaskResult(localId: "local-1", state: "working", agent: "ios-shell") {
            XCTAssertEqual(code, RustRuntimeWiring.taskMapFailureCode)
        } else { XCTFail("corrupt map must fail") }
        if case .failed = RustRuntimeWiring.mirrorTaskResult(localId: "local-2", state: "queued", agent: "ios-shell") {} else {
            XCTFail("corrupt map must fail for new local id too")
        }
        if case .rust(let ids) = RustRuntimeWiring.taskIdsResult() {
            XCTAssertEqual(ids.count, 1)
        } else { XCTFail("task ids") }
    }

    func testTaskMapSaveFailureFailsAndDoesNotCreate() {
        let root = tempRoot()
        _ = RustRuntimeWiring.startup(root: root, nowMs: 1_000)
        XCTAssertTrue(RustRuntimeWiring.isRustActive)
        RustRuntimeWiring.taskMapWriteFailureForTests = true
        if case .failed(let code) = RustRuntimeWiring.mirrorTaskResult(localId: "local-1", state: "queued", agent: "ios-shell") {
            XCTAssertEqual(code, RustRuntimeWiring.taskMapFailureCode)
        } else { XCTFail("save failure must return failed, not rust") }
        if case .rust(let ids) = RustRuntimeWiring.taskIdsResult() {
            XCTAssertEqual(ids.count, 0)
        } else { XCTFail("task ids") }
        // Retry after the write path recovers creates exactly once.
        RustRuntimeWiring.taskMapWriteFailureForTests = false
        if case .rust = RustRuntimeWiring.mirrorTaskResult(localId: "local-1", state: "queued", agent: "ios-shell") {} else {
            XCTFail("retry mirror")
        }
        if case .rust(let ids) = RustRuntimeWiring.taskIdsResult() {
            XCTAssertEqual(ids.count, 1)
        } else { XCTFail("task ids after retry") }
        // Save failure on a later transition also fails closed.
        RustRuntimeWiring.taskMapWriteFailureForTests = true
        if case .failed = RustRuntimeWiring.mirrorTaskResult(localId: "local-1", state: "working", agent: "ios-shell") {} else {
            XCTFail("transition save failure must fail")
        }
        RustRuntimeWiring.taskMapWriteFailureForTests = false
        if case .rust = RustRuntimeWiring.mirrorTaskResult(localId: "local-1", state: "working", agent: "ios-shell") {} else {
            XCTFail("transition retry")
        }
    }

    func testWithdrawFailurePersistsPendingAndRetries() throws {
        let root = tempRoot()
        _ = RustRuntimeWiring.startup(root: root, nowMs: 1_000)
        XCTAssertTrue(RustRuntimeWiring.isRustActive)
        if case .rust = RustRuntimeWiring.mirrorTaskResult(localId: "local-real", state: "queued", agent: "ios-shell") {} else {
            XCTFail("seed mirror")
        }
        let mapURL = URL(fileURLWithPath: root).appendingPathComponent("task-map.json")
        let seeded = try JSONSerialization.jsonObject(
            with: Data(contentsOf: mapURL)) as? [String: [String: Any]]
        let realRustId = seeded?["local-real"]?["rustId"] as? String
        XCTAssertNotNil(realRustId)
        // Point local-x at a nonexistent Rust task: withdraw fails.
        var map = seeded ?? [:]
        map["local-x"] = ["rustId": "nonexistent-rust-id", "state": "working"]
        try JSONSerialization.data(withJSONObject: map).write(to: mapURL)
        if case .failed = RustRuntimeWiring.mirrorTaskResult(localId: "local-x", state: "completed", agent: "ios-shell") {} else {
            XCTFail("withdraw failure must fail")
        }
        // Pending state persisted; same-state retry is not a
        // no-op success, it retries the withdraw and fails again.
        let pending = try JSONSerialization.jsonObject(
            with: Data(contentsOf: mapURL)) as? [String: [String: Any]]
        XCTAssertEqual(pending?["local-x"]?["pendingWithdraw"] as? Bool, true)
        XCTAssertEqual(pending?["local-x"]?["state"] as? String, "completed")
        if case .failed = RustRuntimeWiring.mirrorTaskResult(localId: "local-x", state: "completed", agent: "ios-shell") {} else {
            XCTFail("pending retry must not mask as success")
        }
        // Repair the mapping to the real task: retry succeeds and
        // commits (pending cleared), repeat is then a no-op.
        var repaired = pending ?? [:]
        repaired["local-x"] = ["rustId": realRustId ?? "", "state": "completed",
                                "pendingWithdraw": true]
        try JSONSerialization.data(withJSONObject: repaired).write(to: mapURL)
        if case .rust = RustRuntimeWiring.mirrorTaskResult(localId: "local-x", state: "completed", agent: "ios-shell") {} else {
            XCTFail("pending retry after repair")
        }
        let committed = try JSONSerialization.jsonObject(
            with: Data(contentsOf: mapURL)) as? [String: [String: Any]]
        XCTAssertNil(committed?["local-x"]?["pendingWithdraw"])
        if case .rust = RustRuntimeWiring.mirrorTaskResult(localId: "local-x", state: "completed", agent: "ios-shell") {} else {
            XCTFail("repeat terminal no-op")
        }
        // First-seen terminal creates then withdraws, committed.
        if case .rust = RustRuntimeWiring.mirrorTaskResult(localId: "local-term", state: "completed", agent: "ios-shell") {} else {
            XCTFail("first-seen terminal")
        }
        if case .rust = RustRuntimeWiring.mirrorTaskResult(localId: "local-term", state: "completed", agent: "ios-shell") {} else {
            XCTFail("first-seen terminal repeat")
        }
    }
}
