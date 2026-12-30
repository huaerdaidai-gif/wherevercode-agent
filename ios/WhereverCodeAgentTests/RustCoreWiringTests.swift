// WhereverCode Agent — iOS tests
//
// Rust core wiring error surface: fail-closed codes when the
// WhereverCodeBindings module is not linked, and when the probe
// throws. The native library is not loaded here; on-device Rust
// core loading is NOT_RUN.

import Foundation
import XCTest
@testable import WhereverCodeAgent

final class RustCoreWiringTests: XCTestCase {

    func testSmokeOkPassesHealthThrough() {
        let result = RustCoreWiring.smoke { "wc-bindings v0.1.0" }
        XCTAssertEqual(result, .ok(health: "wc-bindings v0.1.0"))
    }

    func testSmokeNotLinkedFailsClosed() {
        let result = RustCoreWiring.smoke {
            throw RustCoreWiringError.notLinked
        }
        guard case .failed(let code, let message) = result else {
            return XCTFail("expected failed, got \(result)")
        }
        XCTAssertEqual(code, "RUST_CORE_NOT_LINKED")
        XCTAssertTrue(message.contains("WhereverCodeBindings"))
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

    // Until CI links WhereverCodeBindings.xcframework plus the
    // generated Swift sources into the app target, the default probe
    // must report not-linked rather than a fabricated success. When
    // the module lands, this test flips to asserting the real smoke
    // result instead of being deleted.
    func testDefaultProbeMatchesLinkStatus() {
        let result = RustCoreWiring.smoke()
        if RustCoreWiring.isLinked {
            guard case .ok(let health) = result else {
                return XCTFail("linked core must smoke ok, got \(result)")
            }
            XCTAssertTrue(health.contains("wc-bindings"))
        } else {
            guard case .failed(let code, _) = result else {
                return XCTFail("unlinked core must fail, got \(result)")
            }
            XCTAssertEqual(code, "RUST_CORE_NOT_LINKED")
        }
    }
}
