import XCTest
@testable import WhereverCodeAgent

/// Phone-control parity: canonical list must stay identical to
/// server `SCREEN_ACTIONS` (56 unique, incl. input-system
/// screen_text_action/screen_ime) and every iOS status
/// must stay honest until a bridge actually dispatches it.
final class PhoneCapabilityParityTests: XCTestCase {

    func testCanonicalListMatchesServerActions() {
        let expected: Set<String> = [
            "screen_status", "screen_set_target", "screen_observe",
            "screen_click", "screen_swipe", "screen_input",
            "screen_multi_swipe", "screen_gesture", "screen_key",
            "screen_text_action", "screen_ime", "screen_global", "screen_stop", "screen_reset",
            "screen_ocr_locate", "screen_volume", "screen_brightness",
            "screen_app_list", "screen_app_kill_background",
            "screen_app_uninstall", "screen_wifi", "screen_bluetooth",
            "screen_app_info", "screen_app_clear_cache",
            "screen_app_open_settings", "screen_clipboard_get",
            "screen_clipboard_set", "screen_file_list",
            "screen_file_read", "screen_file_write",
            "screen_file_mkdir", "screen_file_delete",
            "screen_file_move", "screen_file_share", "screen_dialog",
            "screen_airplane_mode", "screen_dnd", "screen_location",
            "screen_hotspot", "screen_nfc", "screen_auto_rotate",
            "screen_screen_timeout", "screen_font_scale",
            "screen_media", "screen_keep_awake",
            "screen_notification_list", "screen_notification_action",
            "screen_torch", "screen_vibrate", "screen_device_status",
            "screen_screenshot", "screen_capture",
            "screen_record_start", "screen_record_stop",
            "screen_capture_status", "screen_capture_release",
        ]
        XCTAssertEqual(PhoneCapabilityParity.all.count, 56)
        XCTAssertEqual(Set(PhoneCapabilityParity.all.map(\.action)),
                       expected)
        XCTAssertTrue(PhoneCapabilityParity.all.allSatisfy(\.androidWired))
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
                    .androidWired, true, action)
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
