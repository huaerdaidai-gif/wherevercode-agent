// swift-tools-version: 5.10
import PackageDescription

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
                "Models/PlatformConnectionSummary.swift",
                "Services/ChannelListCache.swift",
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
                "BrainBootstrapTests.swift",
                "BrainLayerTests.swift",
                "ChannelCollaborationTests.swift",
                "ChannelParsingTests.swift",
                "CloudflareTests.swift",
                "DataLayerTests.swift",
                "DeviceCodeLoginTests.swift",
                "FlagshipRoutesParityTests.swift",
                "GenericOpenAiTests.swift",
                "HandClientTests.swift",
                "ModelDecoupleTests.swift",
                "PairingTests.swift",
                "Phase2Tests.swift",
                "ScreenshotRenderTests.swift",
                "SettingsKeychainTests.swift",
                "SupervisorDecisionTests.swift",
                "SupervisorProviderTests.swift",
                "TriadFeaturesTests.swift",
                "WebSeatTests.swift",
            ]
        )
    ]
)
