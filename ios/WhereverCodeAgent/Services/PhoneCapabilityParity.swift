import Foundation

/// Phone-control capability parity (2026-12-29).
///
/// Canonical action list = server `platform.py` `SCREEN_ACTIONS`
/// (57 unique actions, incl. `screen_text_action`/`screen_ime`
/// from the input system; registry union on main).
/// Android dispatch wiring is verified separately by
/// `server/test_phone_capability_registry.py`, which parses the
/// real `ScreenLegHost` dispatch table; this table makes no
/// Android-wiring claim. iOS has no
/// screen-command bridge (no claim/result loop), so no action is
/// dispatchable end-to-end on iOS today. This file is the single
/// honest iOS status table plus the unified NOT_IMPLEMENTED error
/// contract, so a future iOS bridge returns exactly this shape
/// instead of inventing per-action wording.
///
/// Truth labels, never upgraded silently:
/// - `logicCompiledNotWired`: pure logic compiles into the App
///   (sandbox file ops) but nothing dispatches to it.
/// - `notImplemented`: no iOS implementation behind the name.
/// The loopback probe is a read-only TCP diagnostic only; TCP
/// reachability does NOT mean pairing, screenshot or tap works.
/// Real-device / sideload / loopback verification: NOT_RUN.
public enum PhoneCapabilityIOSStatus: String, Equatable, Codable {
    case logicCompiledNotWired = "LOGIC_COMPILED_NOT_WIRED"
    case notImplemented = "NOT_IMPLEMENTED"
}

public enum PhoneCapabilityBlocker: String, Equatable, Codable {
    /// Cross-app observe/inject needs the external-loopback
    /// developer-services route: pairing + screenshot + HID are
    /// not built, and the route is unverified on a real device.
    case loopbackPairingRequired = "loopback_pairing_required"
    /// iOS exposes no public API for this system/app surface.
    case noPublicSystemAPI = "no_public_system_api"
    /// In-app APIs exist for part of this, but iOS has no
    /// screen-command bridge to dispatch it from the platform.
    case noScreenBridge = "no_screen_bridge"
    /// Sandbox logic exists and compiles; dispatch/UI wiring
    /// does not, and shared storage is unreachable on iOS.
    case sandboxLogicNotWired = "sandbox_logic_not_wired"
}

public struct PhoneCapability: Equatable, Codable {
    public let action: String
    public let iosStatus: PhoneCapabilityIOSStatus
    public let blocker: PhoneCapabilityBlocker

    public init(action: String,
                iosStatus: PhoneCapabilityIOSStatus,
                blocker: PhoneCapabilityBlocker) {
        self.action = action
        self.iosStatus = iosStatus
        self.blocker = blocker
    }
}

/// Unified error returned for every iOS phone-control action that
/// cannot run. One code, one outcome, one wording template.
public struct PhoneNotImplementedResult: Equatable, Codable {
    public let outcome: String
    public let error: String
    public let action: String
    public let platform: String
    public let blocker: String
    public let message: String
    public let retryable: Bool
}

public enum PhoneCapabilityParity {
    public static let notImplementedErrorCode = "screen_not_implemented_ios"
    public static let unknownActionErrorCode = "screen_unknown_action"

    private static func cap(_ action: String,
                            _ blocker: PhoneCapabilityBlocker)
        -> PhoneCapability {
        PhoneCapability(action: action, iosStatus: .notImplemented,
                        blocker: blocker)
    }

    private static func fileCap(_ action: String) -> PhoneCapability {
        PhoneCapability(action: action,
                        iosStatus: .logicCompiledNotWired,
                        blocker: .sandboxLogicNotWired)
    }

    /// All 57 canonical actions, server order.
    public static let all: [PhoneCapability] = [
        cap("screen_status", .noScreenBridge),
        cap("screen_set_target", .loopbackPairingRequired),
        cap("screen_observe", .loopbackPairingRequired),
        cap("screen_click", .loopbackPairingRequired),
        cap("screen_swipe", .loopbackPairingRequired),
        cap("screen_input", .loopbackPairingRequired),
        // Cross-app text actions / IME show-hide need injected
        // input into another app: same loopback+HID blocker as
        // screen_input/screen_key.
        cap("screen_text_action", .loopbackPairingRequired),
        cap("screen_ime", .loopbackPairingRequired),
        cap("screen_multi_swipe", .loopbackPairingRequired),
        cap("screen_gesture", .loopbackPairingRequired),
        cap("screen_key", .loopbackPairingRequired),
        cap("screen_global", .loopbackPairingRequired),
        cap("screen_stop", .noScreenBridge),
        cap("screen_reset", .noScreenBridge),
        cap("screen_ocr_locate", .loopbackPairingRequired),
        cap("screen_volume", .noPublicSystemAPI),
        cap("screen_brightness", .noScreenBridge),
        cap("screen_app_list", .noPublicSystemAPI),
        cap("screen_app_kill_background", .noPublicSystemAPI),
        cap("screen_app_uninstall", .noPublicSystemAPI),
        cap("screen_wifi", .noPublicSystemAPI),
        cap("screen_bluetooth", .noPublicSystemAPI),
        cap("screen_app_info", .noPublicSystemAPI),
        cap("screen_app_clear_cache", .noPublicSystemAPI),
        cap("screen_app_open_settings", .noPublicSystemAPI),
        cap("screen_clipboard_get", .noScreenBridge),
        cap("screen_clipboard_set", .noScreenBridge),
        fileCap("screen_file_list"),
        fileCap("screen_file_read"),
        fileCap("screen_file_write"),
        fileCap("screen_file_mkdir"),
        fileCap("screen_file_delete"),
        fileCap("screen_file_move"),
        fileCap("screen_file_share"),
        cap("screen_dialog", .loopbackPairingRequired),
        cap("screen_airplane_mode", .noPublicSystemAPI),
        cap("screen_dnd", .noPublicSystemAPI),
        cap("screen_location", .noPublicSystemAPI),
        cap("screen_hotspot", .noPublicSystemAPI),
        cap("screen_nfc", .noPublicSystemAPI),
        cap("screen_auto_rotate", .noPublicSystemAPI),
        cap("screen_screen_timeout", .noPublicSystemAPI),
        cap("screen_font_scale", .noPublicSystemAPI),
        cap("screen_media", .noScreenBridge),
        cap("screen_keep_awake", .noScreenBridge),
        cap("screen_notification_list", .noPublicSystemAPI),
        cap("screen_notification_action", .noPublicSystemAPI),
        cap("screen_torch", .noScreenBridge),
        cap("screen_vibrate", .noScreenBridge),
        cap("screen_device_status", .noScreenBridge),
        cap("screen_screenshot", .loopbackPairingRequired),
        cap("screen_capture", .loopbackPairingRequired),
        cap("screen_record_start", .loopbackPairingRequired),
        cap("screen_record_stop", .loopbackPairingRequired),
        cap("screen_capture_status", .noScreenBridge),
        cap("screen_capture_release", .noScreenBridge),
        cap("screen_permission", .noPublicSystemAPI),
    ]

    public static func capability(for action: String) -> PhoneCapability? {
        all.first { $0.action == action }
    }

    public static var notImplementedCount: Int {
        all.filter { $0.iosStatus == .notImplemented }.count
    }

    public static var logicCompiledNotWiredCount: Int {
        all.filter { $0.iosStatus == .logicCompiledNotWired }.count
    }

    /// One-line honest summary for diagnostics UI. Never claims
    /// end-to-end iOS phone control.
    public static var summaryLine: String {
        "iOS 手机控制：\(all.count) 项能力中 "
            + "\(notImplementedCount) 项 NOT_IMPLEMENTED、"
            + "\(logicCompiledNotWiredCount) 项仅沙盒逻辑已编译未接线、"
            + "0 项可经平台派发（无 iOS Screen Bridge）；"
            + "安卓接线不在此声称，由服务端注册表测试核对。真机/侧载/回环 NOT_RUN。"
    }

    /// Unified NOT_IMPLEMENTED result for a known action; nil for
    /// an unknown action (caller reports `screen_unknown_action`,
    /// matching Android `ScreenLegHost`).
    public static func notImplementedResult(
        for action: String) -> PhoneNotImplementedResult? {
        guard let capability = capability(for: action) else { return nil }
        return PhoneNotImplementedResult(
            outcome: "NOT_IMPLEMENTED",
            error: notImplementedErrorCode,
            action: action,
            platform: "ios",
            blocker: capability.blocker.rawValue,
            message: "iOS 未实现 \(action)：\(blockerText(capability.blocker))",
            retryable: false)
    }

    public static func blockerText(_ blocker: PhoneCapabilityBlocker) -> String {
        switch blocker {
        case .loopbackPairingRequired:
            return "跨 App 观察/注入需外部回环配对+截图+HID，尚未建成，真机未验证"
        case .noPublicSystemAPI:
            return "iOS 无公开 API 可完成此系统/应用管理操作"
        case .noScreenBridge:
            return "iOS 尚无 Screen Bridge 派发通道，未接线不假装可用"
        case .sandboxLogicNotWired:
            return "仅 App 沙盒文件逻辑已编译，无派发/界面接线，共享存储不可达"
        }
    }
}

/// Read-only loopback diagnostic state. `notRun` is the default
/// and the only claim until a probe actually ran on device;
/// reachable/unreachable describe TCP connect only.
public enum LoopbackDiagnosticState: String, Equatable, Codable {
    case notRun = "NOT_RUN"
    case tcpReachable = "TCP_REACHABLE"
    case tcpUnreachable = "TCP_UNREACHABLE"
}

public struct LoopbackDiagnostic: Equatable, Codable {
    public let host: String
    public let ports: [UInt16]
    public let state: LoopbackDiagnosticState
    public let note: String

    public static let honestyNote =
        "仅 TCP 可达性诊断：可达不代表已配对、能截图或能点按；"
        + "配对/截图/HID 未建成，真机与侧载 NOT_RUN。"

    public init(host: String, ports: [UInt16],
                state: LoopbackDiagnosticState) {
        self.host = host
        self.ports = ports
        self.state = state
        self.note = LoopbackDiagnostic.honestyNote
    }

    /// Classify raw `LoopbackProbe.probe()` lines without
    /// upgrading them into a control claim. Empty input stays
    /// NOT_RUN; any reachable line wins; otherwise unreachable.
    public static func fromProbeResults(
        _ results: [String], host: String, ports: [UInt16])
        -> LoopbackDiagnostic {
        if results.isEmpty {
            return LoopbackDiagnostic(host: host, ports: ports,
                                      state: .notRun)
        }
        let reachable = results.contains {
            $0.hasSuffix(" reachable") && !$0.hasSuffix(" unreachable")
        }
        return LoopbackDiagnostic(
            host: host, ports: ports,
            state: reachable ? .tcpReachable : .tcpUnreachable)
    }
}

// screen_permission: Android only, iOS NOT_IMPLEMENTED.

// screen_permission: Android only, iOS NOT_IMPLEMENTED.

// screen_permission: Android only, iOS NOT_IMPLEMENTED.
