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
}
