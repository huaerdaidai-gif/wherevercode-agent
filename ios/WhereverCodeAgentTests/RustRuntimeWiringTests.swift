// Rust runtime whole-block wiring tests: real FFI against a temp
// sandbox root (Xcode Simulator target only; excluded from SwiftPM
// like RustCoreWiringTests).
//
// SPDX-License-Identifier: Apache-2.0

import XCTest
import Network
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
        // AsyncExecutorHost owns the ledger: submit dispatches to
        // a worker, completion signals it; no synchronous claim.
        XCTAssertTrue(RustRuntimeWiring.asyncRunning)
        let receipt = RustRuntimeWiring.submitJob(
            key: "job-1", payload: Data("ping".utf8),
            deadlineMs: nil, nowMs: 1_001)
        XCTAssertTrue(["queued", "running"].contains(receipt?.state ?? ""))
        if case .failed = RustRuntimeWiring.claimNextJobResult(nowMs: 1_002) {} else {
            XCTFail("sync claim must fail on async-owned ledger")
        }
        let done = RustRuntimeWiring.completeJob(
            key: "job-1", success: true, output: Data("pong".utf8),
            error: "")
        XCTAssertEqual(done?.outcomeKind, "completed")
        XCTAssertEqual(done?.output, Data("pong".utf8))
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


    // Round9 verdict: terminal-to-active reopen crash
    // consistency. Failure at the final map commit after a
    // successful Rust reopen leaves pendingReopen on disk;
    // restart reconciliation queries the Rust state, sees it
    // already queued, and commits without a duplicate reopen.
    // The mirror window (crash after intent, before reopen)
    // reopens exactly once on restart.
    func testPendingReopenCrashConsistencyAndRestart() throws {
        let root = tempRoot()
        _ = RustRuntimeWiring.startup(root: root, nowMs: 1_000)
        XCTAssertTrue(RustRuntimeWiring.isRustActive)
        if case .rust = RustRuntimeWiring.mirrorTaskResult(
            localId: "local-r", state: "queued", agent: "ios-shell") {} else {
            XCTFail("seed mirror")
        }
        if case .rust = RustRuntimeWiring.mirrorTaskResult(
            localId: "local-r", state: "completed", agent: "ios-shell") {} else {
            XCTFail("terminal mirror")
        }
        let mapURL = URL(fileURLWithPath: root)
            .appendingPathComponent("task-map.json")
        // Intent save lands (1st), Rust reopen succeeds, final
        // commit save fails (2nd): mirror must report failure.
        RustRuntimeWiring.taskMapSaveFailureCountdownForTests = 2
        if case .failed(let code) = RustRuntimeWiring.mirrorTaskResult(
            localId: "local-r", state: "queued", agent: "ios-shell") {
            XCTAssertEqual(code, RustRuntimeWiring.taskMapFailureCode)
        } else { XCTFail("final commit failure must fail") }
        let pending = try JSONSerialization.jsonObject(
            with: Data(contentsOf: mapURL)) as? [String: [String: Any]]
        XCTAssertEqual(pending?["local-r"]?["pendingReopen"] as? Bool, true)
        XCTAssertEqual(pending?["local-r"]?["pendingReopenState"] as? String,
                       "queued")
        XCTAssertEqual(pending?["local-r"]?["state"] as? String, "completed")
        // Restart: startup reconciliation converges the mapping
        // (Rust task already queued; a duplicate reopen would
        // fail) and clears the intent.
        RustRuntimeWiring.resetForTests()
        _ = RustRuntimeWiring.startup(root: root, nowMs: 2_000)
        XCTAssertTrue(RustRuntimeWiring.isRustActive)
        let committed = try JSONSerialization.jsonObject(
            with: Data(contentsOf: mapURL)) as? [String: [String: Any]]
        XCTAssertNil(committed?["local-r"]?["pendingReopen"],
                     "startup replay must clear pendingReopen")
        XCTAssertEqual(committed?["local-r"]?["state"] as? String, "queued")
        if case .rust(let ids) = RustRuntimeWiring.taskIdsResult() {
            XCTAssertEqual(ids.count, 1)
        } else { XCTFail("task ids after restart") }
        if case .rust = RustRuntimeWiring.mirrorTaskResult(
            localId: "local-r", state: "working", agent: "ios-shell") {} else {
            XCTFail("mirror after recovery")
        }
        // Crash after intent, before reopen: Rust task terminal,
        // pendingReopen persisted. Restart reopens exactly once.
        if case .rust = RustRuntimeWiring.mirrorTaskResult(
            localId: "local-r", state: "completed", agent: "ios-shell") {} else {
            XCTFail("terminal again")
        }
        var map = try XCTUnwrap(JSONSerialization.jsonObject(
            with: Data(contentsOf: mapURL)) as? [String: [String: Any]])
        let rustId = try XCTUnwrap(map["local-r"]?["rustId"] as? String)
        map["local-r"] = ["rustId": rustId, "state": "completed",
                          "pendingReopen": true,
                          "pendingReopenState": "queued"]
        try JSONSerialization.data(withJSONObject: map).write(to: mapURL)
        RustRuntimeWiring.resetForTests()
        _ = RustRuntimeWiring.startup(root: root, nowMs: 3_000)
        let recommitted = try JSONSerialization.jsonObject(
            with: Data(contentsOf: mapURL)) as? [String: [String: Any]]
        XCTAssertNil(recommitted?["local-r"]?["pendingReopen"])
        XCTAssertEqual(recommitted?["local-r"]?["state"] as? String, "queued")
        if case .rust(let ids) = RustRuntimeWiring.taskIdsResult() {
            XCTAssertEqual(ids.count, 1)
        } else { XCTFail("task ids after intent replay") }
    }

    // Round5 verdict 1+3: terminal states map to distinct job
    // outcomes (never all success), repeat is idempotent, a
    // conflicting outcome fails closed, and a working job
    // submitted before restart settles after restart.
    func testJobTerminalOutcomesDistinctIdempotentAndRestart() {
        let root = tempRoot()
        _ = RustRuntimeWiring.startup(root: root, nowMs: 1_000)
        XCTAssertTrue(RustRuntimeWiring.isRustActive)
        for (key, state) in [("job-ok", "completed"),
                             ("job-bad", "failed"),
                             ("job-stop", "cancelled")] {
            if case .rust = RustRuntimeWiring.submitTaskJobResult(
                key: key, payload: Data("{\"state\":\"working\"}".utf8)) {} else {
                XCTFail("submit \(key)")
            }
            if case .rust = RustRuntimeWiring.completeTaskJobResult(
                key: key, state: state, output: Data("out".utf8),
                error: "boom", payload: Data()) {} else {
                XCTFail("complete \(key) \(state)")
            }
            if case .rust(let receipt) = RustRuntimeWiring.getJobResult(key: key) {
                XCTAssertEqual(receipt?.state, "finished")
                XCTAssertEqual(receipt?.outcomeKind, state,
                               "\(state) must not record as another outcome")
            } else { XCTFail("get \(key)") }
            // Repeat same terminal: idempotent no-op.
            if case .rust = RustRuntimeWiring.completeTaskJobResult(
                key: key, state: state, output: Data(), error: "",
                payload: Data()) {} else {
                XCTFail("repeat \(state) must be idempotent")
            }
            // Conflicting terminal outcome fails closed.
            let other = state == "completed" ? "failed" : "completed"
            if case .failed(let code) = RustRuntimeWiring.completeTaskJobResult(
                key: key, state: other, output: Data(), error: "",
                payload: Data()) {
                XCTAssertEqual(code, RustRuntimeWiring.jobOutcomeConflictCode)
            } else { XCTFail("conflict \(state)->\(other) must fail") }
            // Resubmitting a finished job must not resurrect it.
            if case .failed = RustRuntimeWiring.submitTaskJobResult(
                key: key, payload: Data()) {} else {
                XCTFail("resubmit finished \(key) must fail")
            }
        }
        // First-seen terminal (no working submit) still recorded.
        if case .rust = RustRuntimeWiring.completeTaskJobResult(
            key: "job-first", state: "failed", output: Data(),
            error: "first", payload: Data("{\"state\":\"failed\"}".utf8)) {} else {
            XCTFail("first-seen terminal")
        }
        if case .rust(let receipt) = RustRuntimeWiring.getJobResult(key: "job-first") {
            XCTAssertEqual(receipt?.outcomeKind, "failed")
        } else { XCTFail("get first-seen") }
        // Restart recovery: working job survives, settles once.
        if case .rust = RustRuntimeWiring.submitTaskJobResult(
            key: "job-restart", payload: Data("{\"state\":\"working\"}".utf8)) {} else {
            XCTFail("submit restart job")
        }
        RustRuntimeWiring.resetForTests()
        _ = RustRuntimeWiring.startup(root: root, nowMs: 2_000)
        XCTAssertTrue(RustRuntimeWiring.isRustActive)
        if case .rust = RustRuntimeWiring.completeTaskJobResult(
            key: "job-restart", state: "cancelled", output: Data(),
            error: "", payload: Data()) {} else {
            XCTFail("settle after restart")
        }
        if case .rust(let receipt) = RustRuntimeWiring.getJobResult(key: "job-restart") {
            XCTAssertEqual(receipt?.outcomeKind, "cancelled")
        } else { XCTFail("get restart job") }
    }

    // Round5 verdict 4: frame `.rust(false)` is a validation
    // failure with a recorded fallback code, not a delivery.
    func testFrameFalseIsValidationFallback() {
        XCTAssertEqual(
            RustRuntimeBridge.frameFallbackCode(for: .rust(false)),
            RustRuntimeBridge.frameValidationFailureCode)
        XCTAssertNil(RustRuntimeBridge.frameFallbackCode(for: .rust(true)))
        XCTAssertNil(RustRuntimeBridge.frameFallbackCode(for: .unavailable))
        XCTAssertNil(RustRuntimeBridge.frameFallbackCode(for: nil))
        XCTAssertEqual(
            RustRuntimeBridge.frameFallbackCode(for: .failed(code: "X")), "X")
    }

    // Round5 verdict 2: production TCP entry (LoopbackProbe)
    // consumes the Rust tcpProbe hook; a Rust failure records
    // fallback and the legacy path decides (closed port here,
    // so unreachable), while `.rust(true)` short-circuits.
    func testTcpProductionEntryFallbackAndRustPath() async {
        let root = tempRoot()
        _ = RustRuntimeWiring.startup(root: root, nowMs: 1_000)
        XCTAssertTrue(RustRuntimeWiring.isRustActive)
        XCTAssertNotNil(RustRuntimeBridge.hooks.tcpProbe)
        // Closed loopback port: Rust connect fails, fallback is
        // recorded, legacy NWConnection also fails -> false.
        let before = RustRuntimeBridge.fallbackCount
        let closed = await LoopbackProbe.probeOne(
            host: "127.0.0.1", port: 1, timeout: 2)
        XCTAssertFalse(closed)
        XCTAssertGreaterThan(RustRuntimeBridge.fallbackCount, before)
        XCTAssertNotNil(RustRuntimeBridge.lastFailureCode)
    }

    // Round6 verdict 1: graceful shutdown cancels a working job
    // (never completed/failed), joins the pool, and after
    // restart the cancelled outcome is idempotent while a
    // conflicting outcome fails closed.
    func testAsyncShutdownCancelsWorkingJobAndRestart() {
        let root = tempRoot()
        _ = RustRuntimeWiring.startup(root: root, nowMs: 1_000)
        XCTAssertTrue(RustRuntimeWiring.asyncRunning)
        if case .rust = RustRuntimeWiring.submitTaskJobResult(
            key: "job-shutdown",
            payload: Data("{\"state\":\"working\"}".utf8)) {} else {
            XCTFail("submit working")
        }
        if case .rust = RustRuntimeWiring.shutdownAsync() {} else {
            XCTFail("shutdown")
        }
        XCTAssertFalse(RustRuntimeWiring.asyncRunning)
        if case .rust(let receipt) = RustRuntimeWiring.getJobResult(key: "job-shutdown") {
            XCTAssertEqual(receipt?.state, "finished")
            XCTAssertEqual(receipt?.outcomeKind, "cancelled")
        } else { XCTFail("get after shutdown") }
        RustRuntimeWiring.resetForTests()
        _ = RustRuntimeWiring.startup(root: root, nowMs: 2_000)
        XCTAssertTrue(RustRuntimeWiring.asyncRunning)
        if case .rust = RustRuntimeWiring.completeTaskJobResult(
            key: "job-shutdown", state: "cancelled", output: Data(),
            error: "", payload: Data()) {} else {
            XCTFail("cancelled repeat after restart idempotent")
        }
        if case .failed = RustRuntimeWiring.completeTaskJobResult(
            key: "job-shutdown", state: "completed", output: Data(),
            error: "", payload: Data()) {} else {
            XCTFail("conflicting outcome after restart must fail")
        }
    }

    // Round6 verdict 2: approved Hand commands go through the
    // Rust persistent Hand gate in the production approval path:
    // allow, password deny, open-app needs-confirmation then
    // user-confirmed allow, emergency stop/reset, and Rust
    // failure falling back to the legacy decision.
    func testApprovedHandCommandsThroughRustGate() async {
        let root = tempRoot()
        _ = RustRuntimeWiring.startup(root: root, nowMs: 1_000)
        XCTAssertNotNil(RustRuntimeBridge.hooks.handSubmit)
        let store = InteractiveApprovalStore()
        func action(_ tool: String, _ args: [String: JSONValue],
                    _ key: String) -> BrainAction {
            BrainAction(tool: tool, args: args,
                        requiresApproval: false, idempotencyKey: key)
        }
        // Allow: tap in own app.
        let tap = action("tap", ["x": .number(10), "y": .number(20),
                                 "targetPackage": .string("wherevercode.agent")],
                         "hand-tap-1")
        let tapOK = await store.requestApproval(action: tap)
        XCTAssertTrue(tapOK)
        XCTAssertTrue(store.auditTrail.contains { $0.contains("HAND-EXECUTED") })
        // Deny: password field never crosses, confirmed or not.
        let pw = action("input_text",
                        ["text": .string("secret"),
                         "targetPackage": .string("wherevercode.agent"),
                         "passwordField": .bool(true)], "hand-pw-1")
        let pwOK = await store.requestApproval(action: pw)
        XCTAssertFalse(pwOK)
        // Needs confirmation: cross-app launch unconfirmed denied
        // by Rust; user decide(approve) confirms and executes.
        let open = BrainAction(
            tool: "open_app",
            args: ["package": .string("com.example.other")],
            requiresApproval: true, idempotencyKey: "hand-open-1")
        XCTAssertFalse(store.submitApprovedHand(open, userConfirmed: false))
        store.enqueue(open)
        store.decide(actionId: open.id, approve: true)
        XCTAssertEqual(store.items.first?.decision, true)
        // Emergency stop denies in production path; reset allows.
        if case .rust = RustRuntimeWiring.handEmergencyStopResult(atMs: 10, actor: "test") {} else {
            XCTFail("hand stop")
        }
        let stoppedOK = await store.requestApproval(action: action(
            "screenshot", ["targetPackage": .string("wherevercode.agent")],
            "hand-shot-1"))
        XCTAssertFalse(stoppedOK)
        // Non-Hand tools keep original approval semantics while
        // Hand is stopped: no-approval tool still allowed, and a
        // requires-approval tool still queues undecided instead
        // of being denied by the Hand stop gate.
        let stoppedAuditCount = store.auditTrail.filter {
            $0.contains("HAND-STOPPED")
        }.count
        let readOK = await store.requestApproval(action: action(
            "read_file", [:], "nonhand-read-1"))
        XCTAssertTrue(readOK)
        let queued = BrainAction(
            tool: "write_file", args: [String: JSONValue](),
            requiresApproval: true, idempotencyKey: "nonhand-write-1")
        let queuedOK = await store.requestApproval(action: queued)
        XCTAssertFalse(queuedOK)
        XCTAssertTrue(store.items.contains {
            $0.action.idempotencyKey == "nonhand-write-1"
                && $0.decision == nil
        })
        XCTAssertEqual(store.auditTrail.filter {
            $0.contains("HAND-STOPPED")
        }.count, stoppedAuditCount)
        if case .rust = RustRuntimeWiring.handResetStopResult(atMs: 11, actor: "test") {} else {
            XCTFail("hand reset")
        }
        let resetOK = await store.requestApproval(action: action(
            "screenshot", ["targetPackage": .string("wherevercode.agent")],
            "hand-shot-2"))
        XCTAssertTrue(resetOK)
        // Failure fallback: Rust hook failure keeps legacy allow
        // and records the fallback.
        var hooks = RustRuntimeBridge.Hooks()
        hooks.handSubmit = { _, _, _, _, _, _, _, _, _ in
            .failed(code: "RUST_RUNTIME_UNAVAILABLE")
        }
        RustRuntimeBridge.install(hooks)
        let before = RustRuntimeBridge.fallbackCount
        XCTAssertTrue(store.submitApprovedHand(tap, userConfirmed: false))
        XCTAssertGreaterThan(RustRuntimeBridge.fallbackCount, before)
    }

    // Round6 verdict 3: generic probe is connect-only — a local
    // listener receives no application payload bytes.
    func testTcpProbeConnectOnlySendsNoPayload() async throws {
        let root = tempRoot()
        _ = RustRuntimeWiring.startup(root: root, nowMs: 1_000)
        let listener = try NWListener(using: .tcp, on: .any)
        let received = LockedBox<Data>(Data())
        let ready = expectation(description: "listener ready")
        listener.stateUpdateHandler = { state in
            if case .ready = state { ready.fulfill() }
        }
        listener.newConnectionHandler = { conn in
            conn.start(queue: .global())
            conn.receive(minimumIncompleteLength: 1, maximumLength: 4096) {
                data, _, _, _ in
                if let data { received.mutate { $0.append(data) } }
            }
        }
        listener.start(queue: .global())
        await fulfillment(of: [ready], timeout: 5)
        let port = try XCTUnwrap(listener.port?.rawValue)
        let ok = await LoopbackProbe.probeOne(
            host: "127.0.0.1", port: port, timeout: 2)
        XCTAssertTrue(ok)
        try await Task.sleep(nanoseconds: 300_000_000)
        XCTAssertEqual(received.value.count, 0,
                       "probe must not inject payload bytes")
        listener.cancel()
    }

    // Round6 verdict 4: app-level startup chain — core failure
    // never opens runtime/hooks; core ok + runtime failure keeps
    // legacy (no hooks) and retries; core ok + runtime ok
    // registers hooks and starts the async pool.
    func testAppStartupChainGateHooksAndRetry() {
        var runtimeCalls = 0
        let coreFailed = RustCoreWiring.startupProbe(
            probe: { throw RustCoreWiringError.invariant("test") },
            runtimeStartup: {
                runtimeCalls += 1
                return .legacyFallback(code: "X")
            })
        if case .failed = coreFailed {} else { XCTFail("core failed") }
        XCTAssertEqual(runtimeCalls, 0)
        XCTAssertNil(RustRuntimeBridge.hooks.handSubmit)
        // Runtime failure: legacy, no hooks, retry succeeds.
        let root = tempRoot()
        let first = RustCoreWiring.startupProbe(
            probe: { "wc-bindings test" },
            runtimeStartup: { RustRuntimeWiring.startup(root: "", nowMs: 1_000) })
        if case .ok = first {} else { XCTFail("core ok") }
        XCTAssertFalse(RustRuntimeWiring.isRustActive)
        XCTAssertNil(RustRuntimeBridge.hooks.handSubmit)
        let second = RustCoreWiring.startupProbe(
            probe: { "wc-bindings test" },
            runtimeStartup: { RustRuntimeWiring.startup(root: root, nowMs: 2_000) })
        if case .ok = second {} else { XCTFail("core ok retry") }
        XCTAssertTrue(RustRuntimeWiring.isRustActive)
        XCTAssertTrue(RustRuntimeWiring.asyncRunning)
        XCTAssertNotNil(RustRuntimeBridge.hooks.handSubmit)
        XCTAssertNotNil(RustRuntimeBridge.hooks.jobSubmit)
        XCTAssertNotNil(RustRuntimeBridge.hooks.tcpProbe)
    }
    // Round7 verdict: AsyncExecutorHost restart recovery.
    // Crash window 1: SQLite row already terminal, Rust job
    // still Running (worker waiting on the in-memory signal).
    // Next-launch startup reconciliation enumerates persisted
    // rows and settles the job exactly once; repeating it (and
    // a conflicting outcome) cannot duplicate execution.
    // Crash window 2: task-map entry persisted pendingWithdraw
    // is finished by startup replay, not masked as success.
    func testStartupReconciliationSettlesCrashWindows() throws {
        let root = tempRoot()
        _ = RustRuntimeWiring.startup(root: root, nowMs: 1_000)
        XCTAssertTrue(RustRuntimeWiring.isRustActive)
        let db = try SQLiteDatabase(path: ":memory:")
        let store = LocalTaskStore(db: db)
        let created = try store.createTask(
            LocalTask(taskId: "crash-1", title: "crash window",
                      state: "queued", assignedAgentId: "ios-shell"))
        _ = try store.transition(taskId: created.taskId, to: "working")
        _ = try store.transition(taskId: created.taskId, to: "review")
        // Crash after the SQLite terminal write, before the
        // mirror/jobComplete could run: write the terminal row
        // directly, bypassing mirrorToRust.
        try db.execute(
            "UPDATE tasks SET state = ?, result = ? WHERE taskId = ?",
            [.text("completed"), .text("done-result"),
             .text(created.taskId)])
        if case .rust(let receipt) = RustRuntimeWiring.getJobResult(
            key: created.taskId) {
            XCTAssertNotEqual(receipt?.state, "finished",
                              "job must still be unsettled pre-reconcile")
        } else { XCTFail("get crash job") }
        // Next launch: startup reconciliation replays persisted
        // rows through the production store path.
        _ = RustRuntimeWiring.startup(
            root: root, nowMs: 2_000,
            reconcilePersisted: { store.reconcilePersistedTasksToRust() })
        if case .rust(let receipt) = RustRuntimeWiring.getJobResult(
            key: created.taskId) {
            XCTAssertEqual(receipt?.state, "finished")
            XCTAssertEqual(receipt?.outcomeKind, "completed")
            XCTAssertEqual(receipt?.output, Data("done-result".utf8))
        } else { XCTFail("get settled crash job") }
        // Idempotent: replay again, still completed exactly once;
        // a conflicting outcome fails closed.
        store.reconcilePersistedTasksToRust()
        if case .rust(let receipt) = RustRuntimeWiring.getJobResult(
            key: created.taskId) {
            XCTAssertEqual(receipt?.outcomeKind, "completed")
        } else { XCTFail("get after repeat reconcile") }
        if case .failed(let code) = RustRuntimeWiring.completeTaskJobResult(
            key: created.taskId, state: "failed", output: Data(),
            error: "late", payload: Data()) {
            XCTAssertEqual(code, RustRuntimeWiring.jobOutcomeConflictCode)
        } else { XCTFail("conflicting outcome must fail") }
        // Crash window 2: pendingWithdraw persisted in the map.
        if case .rust = RustRuntimeWiring.mirrorTaskResult(
            localId: "crash-2", state: "queued", agent: "ios-shell") {} else {
            XCTFail("seed crash-2 mirror")
        }
        let mapURL = URL(fileURLWithPath: root)
            .appendingPathComponent("task-map.json")
        var map = try XCTUnwrap(JSONSerialization.jsonObject(
            with: Data(contentsOf: mapURL)) as? [String: [String: Any]])
        let rustId = try XCTUnwrap(map["crash-2"]?["rustId"] as? String)
        map["crash-2"] = ["rustId": rustId, "state": "cancelled",
                          "pendingWithdraw": true]
        try JSONSerialization.data(withJSONObject: map).write(to: mapURL)
        // Restart against the same root: startup replay finishes
        // the pending withdraw and commits the map entry.
        RustRuntimeWiring.resetForTests()
        _ = RustRuntimeWiring.startup(
            root: root, nowMs: 3_000,
            reconcilePersisted: { store.reconcilePersistedTasksToRust() })
        XCTAssertTrue(RustRuntimeWiring.isRustActive)
        let committed = try JSONSerialization.jsonObject(
            with: Data(contentsOf: mapURL)) as? [String: [String: Any]]
        XCTAssertNil(committed?["crash-2"]?["pendingWithdraw"],
                     "startup replay must finish pendingWithdraw")
        XCTAssertEqual(committed?["crash-2"]?["state"] as? String,
                       "cancelled")
        // The settled crash-1 job survives the restart finished,
        // and reconciliation after restart stays idempotent.
        if case .rust(let receipt) = RustRuntimeWiring.getJobResult(
            key: created.taskId) {
            XCTAssertEqual(receipt?.state, "finished")
            XCTAssertEqual(receipt?.outcomeKind, "completed")
        } else { XCTFail("get crash job after restart") }
    }
}


/// Tiny locked box for listener test callbacks.
final class LockedBox<T> {
    private let lock = NSLock()
    private var _value: T
    init(_ value: T) { _value = value }
    var value: T { lock.lock(); defer { lock.unlock() }; return _value }
    func mutate(_ body: (inout T) -> Void) {
        lock.lock(); body(&_value); lock.unlock()
    }
}
