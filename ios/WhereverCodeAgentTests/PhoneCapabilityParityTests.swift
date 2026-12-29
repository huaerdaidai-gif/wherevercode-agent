import XCTest
@testable import WhereverCodeAgent

/// Phone-control parity: canonical list must stay identical to
/// server `SCREEN_ACTIONS` (56 unique, incl. input-system
/// screen_text_action/screen_ime) and every iOS status
/// must stay honest until a bridge actually dispatches it.
final class PhoneCapabilityParityTests: XCTestCase {

    /// Count/uniqueness only here: the cross-end equality with
    /// server `SCREEN_ACTIONS` (exact list, server order) is
    /// enforced by CI reading both real sources --
    /// `server/test_phone_capability_registry.py` and
    /// `scripts/verify_ios_assembly.py` Check 9 -- not by a
    /// hardcoded copy in this file.
    func testCanonicalListIs56Unique() {
        XCTAssertEqual(PhoneCapabilityParity.all.count, 56)
        XCTAssertEqual(
            Set(PhoneCapabilityParity.all.map(\.action)).count, 56)
    }

    func testIOSStatusesAreHonest() {
        XCTAssertEqual(PhoneCapabilityParity.notImplementedCount, 49)
        XCTAssertEqual(
            PhoneCapabilityParity.logicCompiledNotWiredCount, 7)
        let fileActions = PhoneCapabilityParity.all.filter {
            $0.iosStatus == .logicCompiledNotWired
        }.map(\.action)
        XCTAssertEqual(Set(fileActions), [
            "screen_file_list", "screen_file_read",
            "screen_file_write", "screen_file_mkdir",
            "screen_file_delete", "screen_file_move",
            "screen_file_share",
        ])
        XCTAssertTrue(PhoneCapabilityParity.summaryLine
            .contains("0 项可经平台派发"))
        XCTAssertTrue(PhoneCapabilityParity.summaryLine
            .contains("NOT_RUN"))
    }

    func testUnifiedNotImplementedContract() {
        let result = PhoneCapabilityParity
            .notImplementedResult(for: "screen_click")
        XCTAssertEqual(result?.outcome, "NOT_IMPLEMENTED")
        XCTAssertEqual(result?.error, "screen_not_implemented_ios")
        XCTAssertEqual(result?.platform, "ios")
        XCTAssertEqual(result?.blocker, "loopback_pairing_required")
        XCTAssertEqual(result?.retryable, false)
        XCTAssertTrue(result?.message.contains("screen_click") ?? false)
        // Every known action uses the same code/outcome.
        for capability in PhoneCapabilityParity.all {
            let item = PhoneCapabilityParity
                .notImplementedResult(for: capability.action)
            XCTAssertEqual(item?.error, "screen_not_implemented_ios",
                           capability.action)
            XCTAssertEqual(item?.outcome, "NOT_IMPLEMENTED",
                           capability.action)
        }
        for action in ["screen_text_action", "screen_ime"] {
            let item = PhoneCapabilityParity
                .notImplementedResult(for: action)
            XCTAssertEqual(item?.blocker,
                           "loopback_pairing_required", action)
            XCTAssertEqual(
                PhoneCapabilityParity.capability(for: action)?
                    .iosStatus, .notImplemented, action)
        }
        // Unknown actions stay distinct, like Android.
        XCTAssertNil(PhoneCapabilityParity
            .notImplementedResult(for: "rm_rf"))
        XCTAssertEqual(PhoneCapabilityParity.unknownActionErrorCode,
                       "screen_unknown_action")
    }

    func testLoopbackDiagnosticNeverUpgradesClaim() {
        let notRun = LoopbackDiagnostic.fromProbeResults(
            [], host: "10.7.0.1", ports: [62078])
        XCTAssertEqual(notRun.state, .notRun)
        let reachable = LoopbackDiagnostic.fromProbeResults(
            ["10.7.0.1:62078 reachable"], host: "10.7.0.1",
            ports: [62078])
        XCTAssertEqual(reachable.state, .tcpReachable)
        let unreachable = LoopbackDiagnostic.fromProbeResults(
            ["10.7.0.1:62078 unreachable"], host: "10.7.0.1",
            ports: [62078])
        XCTAssertEqual(unreachable.state, .tcpUnreachable)
        XCTAssertTrue(reachable.note.contains("不代表已配对"))
        XCTAssertTrue(reachable.note.contains("NOT_RUN"))
    }
}
