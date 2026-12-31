// swift-tools-version: 5.9
import PackageDescription

// Seat heartbeat policy lives in Services/WebSeatEngine.swift
// (SeatHeartbeatPolicy, mirror of Android SeatHeartbeat.kt;
// diagnostic cleared on recovery; tracker recovery tested).
// Android duty heartbeat now survives host background under its
// foreground service; iOS background stays resting (system limit).
// Dual-platform CI head for the duty lifecycle split.
// Pure-logic SPM package target for fast headless `swift test` on macOS
// without booting an iOS Simulator. UI/AppKit/UIKit/Keychain-dependent files
// and tests remain covered by the Xcode iOS Simulator Gate.
let package = Package(
    name: "WhereverCodeAgent",
    platforms: [
        .iOS(.v17),
        .macOS(.v13)
    ],
    products: [
        .library(name: "WhereverCodeAgent", targets: ["WhereverCodeAgent"])
    ],
    targets: [
        .target(
            name: "WhereverCodeAgent",
            path: "WhereverCodeAgent",
            exclude: [
                "Info.plist",
                "WhereverCodeAgent.entitlements",
                "App",
                "Views",
                "FlagshipUI",
                "Resources",
                "Data/LocalData.swift",
                "Services/GenericMcp.swift",
                // Rust FFI wiring needs the CI-generated UniFFI
                // bindings + XCFramework in the Xcode app target;
                // SPM pure-logic tests cannot link it.
                "Services/RustCoreWiring.swift",
            ],
            linkerSettings: [
                .linkedLibrary("sqlite3")
            ]
        ),
        .testTarget(
            name: "WhereverCodeAgentTests",
            dependencies: ["WhereverCodeAgent"],
            path: "WhereverCodeAgentTests",
            exclude: [
                "FlagshipRoutesParityTests.swift",
                "HandClientTests.swift",
                "ModelDecoupleTests.swift",
                "Phase2Tests.swift",
                "RustCoreWiringTests.swift",
                "ScreenshotRenderTests.swift",
                "SettingsKeychainTests.swift",
                "SupervisorDecisionTests.swift",
                "SupervisorProviderTests.swift",
                "TriadFeaturesTests.swift",
            ]
        )
    ]
)
// Generated seat scripts avoid for-of (Rhino fixture compat).

// Heartbeat keepalive: independent 15s seat heartbeat; iOS screen-off
// standby stays within official background limits (not claimed as on).

// 355 GPT risk-circuit (banner + 10-min latch) fixtures live in
// WebSeatTests.swift (WKWebView DOM, mirror of the
// Android Rhino fixtures) and run in the SPM and
// Xcode simulator jobs; no SPM exclude entry needed.
// 355 Doubao confirm normalized-empty + any-size stop (dual-platform CI head).