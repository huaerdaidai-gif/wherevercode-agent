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
// SwiftPM boundary: RustCoreWiring.swift / RustCoreWiringTests.swift are
// EXCLUDED below (exclude:, not sources:) because they reference UniFFI
// generated types (CoreHandle etc.) that only the Xcode app/test targets
// link (CI-generated ios/Generated/WhereverCodeBindings.swift +
// WhereverCodeBindings.xcframework). SwiftPM must never compile them;
// ios/tools/check-swiftpm-boundary.py enforces this in CI, and the
// spm-tests job runs `swift test --package-path ios` on this boundary.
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
                // EXCLUDED from SwiftPM (not a sources: entry):
                // Rust FFI wiring needs the CI-generated UniFFI
                // bindings + XCFramework in the Xcode app target;
                // SPM pure-logic tests cannot link it.
                "Services/RustCoreWiring.swift",
                "Services/RustRuntimeWiring.swift",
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
                // EXCLUDED from SwiftPM tests (not a sources: entry):
                // real FFI probe runs only in the Xcode Simulator
                // test target that links the generated bindings.
                "RustCoreWiringTests.swift",
                "RustRuntimeWiringTests.swift",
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
