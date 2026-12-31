// WhereverCode Agent — iOS tests
//
// Rust core wiring: real FFI smoke against the generated
// WhereverCodeBindings sources compiled into the app target plus
// the linked XCFramework, and the fail-closed error surface for
// injected probe failures. On-device loading is NOT_RUN; these
// tests run on the simulator in CI.

import Foundation
import XCTest
@testable import WhereverCodeAgent

final class RustCoreWiringTests: XCTestCase {

    func testSmokeOkPassesHealthThrough() {
        let result = RustCoreWiring.smoke { "wc-bindings v0.1.0" }
        XCTAssertEqual(result, .ok(health: "wc-bindings v0.1.0"))
    }

    func testSmokeInvariantFailureFailsClosed() {
        let result = RustCoreWiring.smoke {
            throw RustCoreWiringError.invariant("handle id must be non-zero")
        }
        guard case .failed(let code, _) = result else {
            return XCTFail("expected failed, got \(result)")
        }
        XCTAssertEqual(code, "RUST_CORE_SMOKE_FAILED")
    }

    func testSmokeUnknownErrorFailsClosedWithoutEcho() {
        struct Boom: Error {}
        let result = RustCoreWiring.smoke { throw Boom() }
        guard case .failed(let code, let message) = result else {
            return XCTFail("expected failed, got \(result)")
        }
        XCTAssertEqual(code, "RUST_CORE_SMOKE_FAILED")
        XCTAssertFalse(message.contains("Boom"))
    }

    // Visible failure surface: the status the launch gate writes
    // on failure is exactly the code the banner/settings row key
    // on, and non-failure statuses show no banner.
    func testRustCoreStatusDisplayKeysOnSmokeFailureCode() {
        let result = RustCoreWiring.smoke {
            throw RustCoreWiringError.invariant("probe failed")
        }
        guard case .failed(let code, _) = result else {
            return XCTFail("expected failed, got \(result)")
        }
        XCTAssertEqual(code, RustCoreStatusDisplay.failureCode)
        XCTAssertTrue(RustCoreStatusDisplay.isFailure(status: code))
        let banner = RustCoreStatusDisplay.bannerText(status: code)
        XCTAssertNotNil(banner)
        XCTAssertTrue(banner?.contains(code) ?? false)
    }

    func testRustCoreStatusDisplaySilentForHealthyAndUnprobed() {
        for status in ["wc-bindings v0.1.0", "not probed", ""] {
            XCTAssertFalse(
                RustCoreStatusDisplay.isFailure(status: status),
                "status \(status) must not read as failure")
            XCTAssertNil(RustCoreStatusDisplay.bannerText(status: status))
        }
    }

    // Real FFI: the default probe constructs a CoreHandle through
    // the generated bindings and runs the task + channel sequence
    // against the linked static library.
    func testDefaultProbeRunsRealFFISmoke() {
        let result = RustCoreWiring.smoke()
        guard case .ok(let health) = result else {
            return XCTFail("linked core must smoke ok, got \(result)")
        }
        XCTAssertTrue(health.contains("wc-bindings"))
    }

    // Real channel FFI: mention verdict, dedup idempotency and
    // sequence ordering delegated to wc-channel in Rust.
    func testChannelFFIDedupAndSequence() throws {
        let handle = try CoreHandle()
        let verdict = try handle.channelMentionVerdict(
            channelId: "chan-1",
            messageId: "msg-1",
            fromSeat: "muse",
            targets: ["muse4"],
            sentAtMs: 1_700_000_000_000,
            seatId: "muse4")
        XCTAssertTrue(verdict.mentionsSeat)
        XCTAssertEqual(verdict.dedupKey, "chan-1:msg-1:muse4")
        XCTAssertEqual(
            try handle.channelDedupOffer(
                channelId: "chan-1", messageId: "msg-1", seatId: "muse4"),
            .fresh)
        XCTAssertEqual(
            try handle.channelDedupOffer(
                channelId: "chan-1", messageId: "msg-1", seatId: "muse4"),
            .duplicate)
        XCTAssertEqual(
            try handle.channelSequenceObserve(channelId: "chan-1", seq: 1),
            1)
        XCTAssertThrowsError(
            try handle.channelSequenceObserve(channelId: "chan-1", seq: 1))
        try handle.close()
        XCTAssertThrowsError(
            try handle.channelDedupOffer(
                channelId: "chan-1", messageId: "msg-2", seatId: "muse4"))
    }
}
