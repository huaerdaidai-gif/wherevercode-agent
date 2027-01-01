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
        if case .failed = RustRuntimeWiring.tcpConnectResult(addr: "127.0.0.1:1") {} else {
            XCTFail("tcp connect to closed port must fail, not empty")
        }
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
        if case .failed = hooks.tcpProbe!("127.0.0.1:1") {} else { XCTFail("tcp probe closed port") }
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
}
