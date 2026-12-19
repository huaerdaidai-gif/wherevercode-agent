// swift-tools-version: 5.10
import PackageDescription

// Seat heartbeat policy lives in Services/WebSeatEngine.swift
// (SeatHeartbeatPolicy, mirror of Android SeatHeartbeat.kt;
// diagnostic cleared on recovery; tracker recovery tested).
// Android duty heartbeat now survives host background under its
// foreground service; iOS background stays resting (system limit).
// Dual-platform CI head for the duty lifecycle split.
// Retrigger: previous Xcode simulator job failed on comment-only diff.
// Pure-logic SPM package target for fast headless `swift test` on macOS
// without booting an iOS Simulator. UI/AppKit/UIKit/Keychain-dependent files
// and tests remain covered by the Xcode iOS Simulator Gate.
let package = Package(
    name: "WhereverCodeAgent",
    platforms: [
        .iOS(.v17),
        .macOS(.v14)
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
                "ScreenshotRenderTests.swift",
                "SettingsKeychainTests.swift",
                "SupervisorDecisionTests.swift",
                "SupervisorProviderTests.swift",
                "TriadFeaturesTests.swift",
            ]
        )
    ]
)
// Claude round2 strictRowText fixtures are covered in WebSeatTests.
// Generated seat scripts avoid for-of (Rhino fixture compat).
// Seat script for-of sweep complete (round2).
// Rhino const-loop fix round2.
// Retrigger after SPM queue cancellation.
// Retrigger 2 after iOS queue cancellation.
// 332r4 Gemini/Grok no-rows fixtures: dual CI retrigger (comment only).

// Heartbeat keepalive: independent 15s seat heartbeat; iOS screen-off
// standby stays within official background limits (not claimed as on).
