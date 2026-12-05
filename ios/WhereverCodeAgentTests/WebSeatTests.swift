// WhereverCode Agent — iOS tests
//
// Web seat (chat mode): trigger gate discipline, mention
// stripping, reply chunking, login probe heuristic and the Claude
// page-script contract. Pure logic only; no WebView, no network.

import Foundation
import XCTest
@testable import WhereverCodeAgent

final class WebSeatTests: XCTestCase {

    private let claude = WebSeatSite.claude

    private func gate(
        sender: String,
        text: String,
        root: String? = nil,
        isDM: Bool = false,
        mentions: [String]? = nil,
        mentionsInvalidReason: String? = nil,
        mentionsAll: Bool = false,
        channelMemberIds: Set<String>? = Set(["app", "claude-web", "gpt-chat", "agy", "muse"]),
        diagnostic: ((String) -> Void)? = nil
    ) -> Bool {
        WebSeatGate.shouldRespond(
            senderId: sender,
            ownerAgentId: "app",
            seatAgentId: "claude-web",
            text: text,
            threadRoot: root,
            isDM: isDM,
            handles: claude.mentionHandles,
            otherHandles: claude.otherHandles(),
            mentions: mentions,
            mentionsInvalidReason: mentionsInvalidReason,
            mentionsAll: mentionsAll,
            channelMemberIds: channelMemberIds,
            diagnostic: diagnostic)
    }

    // MARK: Gate — @whoever is @'d answers; bots never trigger

    func testOwnerMentionTriggers() {
        XCTAssertTrue(gate(sender: "app", text: "@Claude（网页版）在吗"))
        XCTAssertTrue(gate(sender: "app", text: "@所有人 都看看"))
    }

    func testBotMentionTriggersDoorbell() {
        // Seats may talk to each other — with an @ as the doorbell.
        XCTAssertTrue(gate(sender: "gpt-chat", text: "@Claude（网页版）你怎么看"))
        XCTAssertTrue(gate(sender: "agy", text: "@Claude（网页版）回一下"))
        XCTAssertTrue(gate(sender: "gemini", text: "@所有人 都看一下"))
    }

    func testOwnMentionMustMatchTheCompleteName() {
        XCTAssertFalse(gate(sender: "app", text: "@Claude Chat 测试"))
        XCTAssertFalse(gate(sender: "app", text: "@Claude Code 测试"))
        XCTAssertFalse(gate(sender: "app", text: "@Claude（网页版）Code"))
        XCTAssertTrue(gate(sender: "app", text: "@Claude（网页版）测试"))
    }

    func testFullNameAliasesAndAgentIdRemainValid() {
        XCTAssertEqual(
            claude.mentionHandles,
            ["@Claude（网页版）", "@Claude(网页版)", "@claude-web", "@所有人"])
        XCTAssertTrue(gate(sender: "gpt-chat", text: "@Claude(网页版) 测试"))
        XCTAssertTrue(gate(sender: "gpt-chat", text: "@claude-web 测试"))
    }

    func testBotPlainMessageNeverTriggers() {
        XCTAssertFalse(gate(sender: "gpt-chat", text: "我先说一句"))
        XCTAssertFalse(gate(sender: "agy", text: "补充一个数据"))
    }

    func testSeatNeverAnswersItself() {
        XCTAssertFalse(gate(sender: "claude-web", text: "@Claude（网页版）自问自答"))
    }

    func testOwnerThreadReplyContinuesWithoutMention() {
        XCTAssertTrue(gate(sender: "app", text: "那第二个问题呢", root: "root1"))
    }

    func testBotThreadReplyNeverContinues() {
        XCTAssertFalse(gate(sender: "gpt-chat", text: "我补充一句", root: "root1"))
        XCTAssertFalse(gate(sender: "gemini", text: "同上", root: "root1"))
    }

    func testStructuredMentionsOverrideTextAndOwnerFallback() {
        XCTAssertTrue(gate(sender: "gpt-chat", text: "请查一下", mentions: ["claude-web"]))
        XCTAssertFalse(gate(sender: "app", text: "@Claude（网页版）", mentions: []))
        XCTAssertFalse(gate(sender: "app", text: "@Claude（网页版）", mentions: ["gpt-chat"]))
        XCTAssertTrue(gate(sender: "app", text: "@Claude（网页版）", mentions: nil))
        XCTAssertFalse(gate(sender: "app", text: "私聊正文", isDM: true, mentions: []))
        XCTAssertTrue(gate(sender: "app", text: "私聊正文", isDM: true, mentions: nil))
    }

    func testBroadcastMarkerAndSelfMessagePrecedence() {
        XCTAssertTrue(gate(sender: "muse", text: "@所有人", mentions: [], mentionsAll: true))
        XCTAssertFalse(gate(sender: "claude-web", text: "@所有人", mentions: [], mentionsAll: true))
    }

    func testMalformedAndNonMemberMentionsFailClosedWithDiagnostics() {
        var reasons: [String] = []
        XCTAssertFalse(gate(
            sender: "app",
            text: "@Claude（网页版）",
            mentionsInvalidReason: "expected_array",
            diagnostic: { reasons.append($0) }))
        XCTAssertFalse(gate(
            sender: "app",
            text: "@Claude（网页版）",
            mentions: ["not-a-member"],
            channelMemberIds: ["app", "claude-web"],
            diagnostic: { reasons.append($0) }))
        XCTAssertEqual(reasons, [
            "invalid_mentions:expected_array",
            "invalid_mentions:non_member_id",
        ])
    }

    func testStructuredMentionRequiresMemberSnapshot() {
        var reasons: [String] = []
        XCTAssertFalse(gate(
            sender: "gpt-chat",
            text: "no body mention",
            mentions: ["claude-web"],
            channelMemberIds: nil,
            diagnostic: { reasons.append($0) }))
        XCTAssertEqual(reasons, ["invalid_mentions:member_snapshot_unavailable"])
    }

    func testOwnerThreadReplyAddressedElsewhereDoesNotTrigger() {
        XCTAssertFalse(gate(sender: "app", text: "@GPT Chat 你来说", root: "root1"))
    }

    func testOwnerTopLevelWithoutMentionDoesNotTrigger() {
        XCTAssertFalse(gate(sender: "app", text: "随便聊聊"))
    }

    func testDMFromOwnerAlwaysTriggers() {
        XCTAssertTrue(gate(sender: "app", text: "在吗", isDM: true))
    }

    func testDMFromBotNeverTriggers() {
        XCTAssertFalse(gate(sender: "gpt-chat", text: "在吗", isDM: true))
    }

    // MARK: Strip mentions

    func testStripMentions() {
        let out = WebSeatGate.stripMentions(
            "@Claude（网页版）帮我看看 @所有人", handles: claude.mentionHandles)
        XCTAssertEqual(out, "帮我看看")
    }

    // MARK: Chunking

    func testChunkShortTextUnchanged() {
        XCTAssertEqual(WebSeatEngine.chunkText("短消息"), ["短消息"])
    }

    func testChunkLongTextSplitsWithinLimit() {
        let text = String(repeating: "a", count: 8000)
        let chunks = WebSeatEngine.chunkText(text)
        XCTAssertEqual(chunks.count, 3)
        XCTAssertTrue(chunks.allSatisfy { $0.count <= 3900 })
        XCTAssertEqual(chunks.joined().count, 8000)
    }

    func testChunkPrefersNewlineBoundary() {
        let text = String(repeating: "x", count: 3890) + "\n" + String(repeating: "y", count: 100)
        let chunks = WebSeatEngine.chunkText(text)
        XCTAssertEqual(chunks.count, 2)
        XCTAssertEqual(chunks[0].count, 3890)
    }

    // MARK: Login probe heuristic

    func testProbeLooksLoggedIn() {
        XCTAssertTrue(ClaudeSeatScripts.probeLooksLoggedIn(
            href: "https://claude.ai/new", composer: true))
        XCTAssertFalse(ClaudeSeatScripts.probeLooksLoggedIn(
            href: "https://claude.ai/login", composer: true))
        XCTAssertFalse(ClaudeSeatScripts.probeLooksLoggedIn(
            href: "https://claude.ai/new", composer: false))
    }

    // MARK: Script contract

    func testInsertScriptEscapesQuestion() {
        let js = ClaudeSeatScripts.insert(question: "他说\"你好\"\n第二行")
        XCTAssertTrue(js.contains("insertText"))
        XCTAssertFalse(js.contains("他说\"你好\""))
        XCTAssertTrue(js.contains("\\u") || js.contains("\\n") || js.contains("\\\""))
    }

    func testExtractScriptTargetsLastRow() {
        let js = ClaudeSeatScripts.extractLast
        XCTAssertTrue(js.contains("asst[asst.length - 1]"))
        XCTAssertTrue(js.contains("standard-markdown"))
        XCTAssertTrue(js.contains("count: asst.length"))
    }

    // MARK: Record coding

    func testRecordCodableRoundTrip() throws {
        var record = WebSeatRecord(
            seatId: "claude-web-ab12", site: .claude, dataStoreId: "UUID-1")
        record.channelIds = ["chan-1"]
        let data = try JSONEncoder().encode(record)
        let decoded = try JSONDecoder().decode(WebSeatRecord.self, from: data)
        XCTAssertEqual(decoded, record)
        XCTAssertEqual(decoded.site?.driverId, "claude-web")
    }

    // MARK: Site catalog & driver registry (public-version seats)

    func testSiteCatalogHasEightSites() {
        XCTAssertEqual(WebSeatSite.all.count, 8)
        XCTAssertEqual(
            Set(WebSeatSite.all.map { $0.driverId }),
            ["claude-web", "chatgpt-web", "gemini-web", "grok-web",
             "doubao-web", "deepseek-web", "qianwen-web", "kimi-web"])
        for site in WebSeatSite.all {
            XCTAssertEqual(WebSeatSite.site(driverId: site.driverId)?.driverId, site.driverId)
            XCTAssertFalse(site.officialOrigin.isEmpty)
        }
    }

    func testRegistryHasDriverForEverySite() {
        let registry = WebSeatDriverRegistry.shared
        XCTAssertEqual(registry.allDrivers().count, 8)
        for site in WebSeatSite.all {
            let driver = registry.driverFor(site.driverId)
            XCTAssertNotNil(driver, site.driverId)
            XCTAssertEqual(driver?.capabilities.driverId, site.driverId)
            // No built-in driver may claim verified send on day one:
            // promotion requires real-device evidence per site.
            XCTAssertFalse(driver?.capabilities.canPromoteToReady ?? true, site.driverId)
        }
    }

    func testObserveOnlyDriversHaveNoSendScripts() {
        let registry = WebSeatDriverRegistry.shared
        for site in WebSeatSite.all where site.driverId != "claude-web" {
            let driver = registry.driverFor(site.driverId)
            XCTAssertNil(driver?.insertScript(question: "q"), site.driverId)
            XCTAssertNil(driver?.sendScript(), site.driverId)
            XCTAssertNil(driver?.extractLastScript(), site.driverId)
            XCTAssertNotNil(driver?.probeScript(), site.driverId)
        }
    }

    // MARK: Record — driver/consent fields

    func testRecordNewFieldsRoundTrip() throws {
        var record = WebSeatRecord(
            seatId: "claude-web-ab12", site: .claude, dataStoreId: "UUID-1")
        record.driverGate = .ready
        record.killSwitch = true
        record.manualHandoff = true
        record.consentGrantId = "grant-1234abcd"
        record.consentScope = .allowSend
        record.submissionUnknownThreads = ["root-1", "root-2"]
        let data = try JSONEncoder().encode(record)
        let json = String(data: data, encoding: .utf8) ?? ""
        XCTAssertTrue(json.contains("\"driverGate\":\"ready\""), json)
        XCTAssertTrue(json.contains("\"consentScope\":\"allow_send\""), json)
        let decoded = try JSONDecoder().decode(WebSeatRecord.self, from: data)
        XCTAssertEqual(decoded, record)
    }

    func testRecordDecodesLegacyJSONWithSafeDefaults() throws {
        // A record written before the driver/consent fields existed.
        let legacy = """
        {"seatId":"claude-web-old1","driverId":"claude-web","displayName":"Claude（网页版）",
         "platformAgentId":"claude-web","dataStoreId":"UUID-0","channelIds":["c1"],
         "enabled":true,"createdAtEpochSeconds":1700000000}
        """
        let decoded = try JSONDecoder().decode(
            WebSeatRecord.self, from: Data(legacy.utf8))
        XCTAssertEqual(decoded.driverGate, .observeOnly)
        XCTAssertFalse(decoded.killSwitch)
        XCTAssertFalse(decoded.manualHandoff)
        XCTAssertNil(decoded.consentGrantId)
        XCTAssertEqual(decoded.consentScope, .observeOnly)
        XCTAssertEqual(decoded.submissionUnknownThreads, [])
        XCTAssertEqual(decoded.channelIds, ["c1"])
    }

    func testGateAndConsentWireParsing() {
        XCTAssertEqual(DriverGate.fromWire(nil), .observeOnly)
        XCTAssertEqual(DriverGate.fromWire("READY"), .ready)
        XCTAssertEqual(DriverGate.fromWire("garbage"), .observeOnly)
        XCTAssertEqual(WebSeatConsentScope.fromWire("allow_send"), .allowSend)
        XCTAssertEqual(WebSeatConsentScope.fromWire(nil), .observeOnly)
    }

    // MARK: SafeUrl & origin policy

    func testSafeUrlStripsSecrets() {
        XCTAssertEqual(
            SafeUrl.sanitize("https://user:pass@claude.ai:8443/chat/abc?token=xyz#frag"),
            "https://claude.ai:8443/chat/abc")
        XCTAssertEqual(SafeUrl.sanitize("https://chatgpt.com/"), "https://chatgpt.com/")
        XCTAssertEqual(SafeUrl.sanitize(nil), "<invalid-url>")
        XCTAssertEqual(SafeUrl.sanitize("not a url"), "<invalid-url>")
        XCTAssertEqual(SafeUrl.sanitize(""), "<invalid-url>")
    }

    func testOriginPolicy() {
        let hosts: Set<String> = ["claude.ai", "claude.com"]
        XCTAssertTrue(SiteOriginPolicy.isAllowedOrigin("https://claude.ai/new", allowedHosts: hosts))
        XCTAssertTrue(SiteOriginPolicy.isAllowedOrigin("https://sub.claude.ai/x", allowedHosts: hosts))
        XCTAssertFalse(SiteOriginPolicy.isAllowedOrigin("http://claude.ai/new", allowedHosts: hosts))
        XCTAssertFalse(SiteOriginPolicy.isAllowedOrigin("https://claude.ai.evil.com/", allowedHosts: hosts))
        XCTAssertFalse(SiteOriginPolicy.isAllowedOrigin("https://evilclaude.ai/", allowedHosts: hosts))
        XCTAssertTrue(SiteOriginPolicy.isExternalGoogleOAuthURL("https://accounts.google.com/signin"))
        XCTAssertFalse(SiteOriginPolicy.isExternalGoogleOAuthURL("https://gemini.google.com/"))
    }

    func testLoginClassification() {
        let registry = WebSeatDriverRegistry.shared
        let claudeDriver = registry.driverFor("claude-web")!
        XCTAssertEqual(
            claudeDriver.classifyLoginState(href: "https://claude.ai/login", composerPresent: false, bodyHint: ""),
            .loginRequired)
        XCTAssertEqual(
            claudeDriver.classifyLoginState(href: "https://claude.ai/new", composerPresent: true, bodyHint: ""),
            .authenticated)
        XCTAssertEqual(
            claudeDriver.classifyLoginState(href: "https://claude.ai/app-unavailable-in-region", composerPresent: false, bodyHint: ""),
            .restricted)
        let geminiDriver = registry.driverFor("gemini-web")!
        XCTAssertEqual(
            geminiDriver.classifyLoginState(href: "https://accounts.google.com/signin", composerPresent: false, bodyHint: ""),
            .challenge)
        XCTAssertEqual(
            geminiDriver.classifyLoginState(href: "https://gemini.google.com/", composerPresent: true, bodyHint: ""),
            .authenticated)
    }

    // MARK: Send guard

    private struct VerifiedTestDriver: WebSeatDriver {
        let site: WebSeatSite = .claude
        let capabilities = WebSeatDriverCapabilities(
            siteId: .claude, driverId: "claude-web",
            allowedHosts: ["claude.ai", "claude.com"],
            officialOrigin: "https://claude.ai",
            verifiedSend: true, verifiedExtract: true, verifiedCompletion: true)
        func insertScript(question: String) -> String? { "insert" }
        func sendScript() -> String? { "send" }
    }

    private func guardSeat(
        gate: DriverGate = .ready,
        scope: WebSeatConsentScope = .allowSend,
        grant: String? = "grant-1",
        kill: Bool = false,
        handoff: Bool = false,
        locked: [String] = []
    ) -> WebSeatRecord {
        var record = WebSeatRecord(
            seatId: "claude-web-t1", site: .claude, dataStoreId: "UUID-T")
        record.driverGate = gate
        record.consentScope = scope
        record.consentGrantId = grant
        record.killSwitch = kill
        record.manualHandoff = handoff
        record.submissionUnknownThreads = locked
        return record
    }

    func testSendGuardAllowsVerifiedReadyConsentedSeat() {
        let decision = WebSeatSendGuard.evaluate(
            seat: guardSeat(), driver: VerifiedTestDriver(), threadKey: "root-9")
        XCTAssertEqual(decision, .allowed)
    }

    func testSendGuardBlocksUnverifiedDriverEvenWhenGateReady() {
        // The Android round-1 review finding: a READY gate must not
        // bypass verifiedSend/verifiedExtract/verifiedCompletion.
        let claudeDriver = WebSeatDriverRegistry.shared.driverFor("claude-web")!
        let decision = WebSeatSendGuard.evaluate(
            seat: guardSeat(), driver: claudeDriver, threadKey: nil)
        guard case .blocked(let code, _) = decision else {
            return XCTFail("expected blocked, got \(decision)")
        }
        XCTAssertEqual(code, .unsupportedHost)
    }

    func testSendGuardBlocksObserveOnlyGate() {
        let decision = WebSeatSendGuard.evaluate(
            seat: guardSeat(gate: .observeOnly), driver: VerifiedTestDriver(), threadKey: nil)
        guard case .blocked = decision else { return XCTFail("expected blocked") }
    }

    func testSendGuardBlocksKillSwitchAndHandoff() {
        guard case .blocked(let killCode, _) = WebSeatSendGuard.evaluate(
            seat: guardSeat(kill: true), driver: VerifiedTestDriver(), threadKey: nil)
        else { return XCTFail("expected blocked") }
        XCTAssertEqual(killCode, .accessRestricted)
        guard case .blocked(let handoffCode, _) = WebSeatSendGuard.evaluate(
            seat: guardSeat(handoff: true), driver: VerifiedTestDriver(), threadKey: nil)
        else { return XCTFail("expected blocked") }
        XCTAssertEqual(handoffCode, .cancelled)
    }

    func testSendGuardBlocksLockedThread() {
        guard case .blocked(let code, _) = WebSeatSendGuard.evaluate(
            seat: guardSeat(locked: ["root-1"]), driver: VerifiedTestDriver(), threadKey: "root-1")
        else { return XCTFail("expected blocked") }
        XCTAssertEqual(code, .submissionUnknown)
        // A different thread is not locked.
        XCTAssertEqual(
            WebSeatSendGuard.evaluate(
                seat: guardSeat(locked: ["root-1"]), driver: VerifiedTestDriver(), threadKey: "root-2"),
            .allowed)
    }

    func testSendGuardBlocksMissingConsent() {
        guard case .blocked(let code, _) = WebSeatSendGuard.evaluate(
            seat: guardSeat(scope: .observeOnly), driver: VerifiedTestDriver(), threadKey: nil)
        else { return XCTFail("expected blocked") }
        XCTAssertEqual(code, .accessRestricted)
        guard case .blocked = WebSeatSendGuard.evaluate(
            seat: guardSeat(grant: nil), driver: VerifiedTestDriver(), threadKey: nil)
        else { return XCTFail("expected blocked") }
    }

    func testSendGuardBlocksMissingDriver() {
        guard case .blocked(let code, _) = WebSeatSendGuard.evaluate(
            seat: guardSeat(), driver: nil, threadKey: nil)
        else { return XCTFail("expected blocked") }
        XCTAssertEqual(code, .unsupportedHost)
    }

    // MARK: Seat pairing (SeatPairing.swift)

    func testPairingHandUriRoundTrip() {
        let uri = SeatPairingParser.formatHandPairingUri(
            host: "192.168.1.4", port: 18743, displayName: "我的 Mac",
            pairCode: "123456", fingerprintPrefix: "AB:CD", publicHost: nil)
        XCTAssertTrue(uri.hasPrefix("wherevercode://pair?"), uri)
        guard case .ok(.handDevicePair(let name, let host, let port, let code, let fp, _)) =
            SeatPairingParser.parse(uri) else {
            return XCTFail("expected hand pair payload")
        }
        XCTAssertEqual(name, "我的 Mac")
        XCTAssertEqual(host, "192.168.1.4")
        XCTAssertEqual(port, 18743)
        XCTAssertEqual(code, "123456")
        XCTAssertEqual(fp, "AB:CD")
    }

    func testPairingRejectsSecretFields() {
        guard case .rejected = SeatPairingParser.parse(
            "wherevercode://pair?host=1.2.3.4&token=abc") else {
            return XCTFail("expected rejection for token param")
        }
        guard case .rejected = SeatPairingParser.parse(
            "{\"type\":\"hand_pair\",\"host\":\"h\",\"api_key\":\"x\"}") else {
            return XCTFail("expected rejection for api_key field")
        }
    }

    func testPairingRejectsBadHandCodeAndPort() {
        guard case .rejected = SeatPairingParser.parse(
            "{\"type\":\"hand_pair\",\"host\":\"h\",\"code\":\"12345\"}") else {
            return XCTFail("expected rejection for 5-digit code")
        }
        guard case .rejected = SeatPairingParser.parse(
            "{\"type\":\"hand_pair\",\"host\":\"h\",\"port\":70000}") else {
            return XCTFail("expected rejection for bad port")
        }
        guard case .rejected = SeatPairingParser.parse(
            "{\"type\":\"hand_pair\",\"port\":18743}") else {
            return XCTFail("expected rejection for missing host")
        }
    }

    func testPairingCloudSeatJson() {
        guard case .ok(.cloudMcpSeat(let name, let roles, let dispatch, let endpoint)) =
            SeatPairingParser.parse(
                "{\"type\":\"cloud_mcp\",\"name\":\"ChatGPT 席\",\"roles\":[\"dev\",\"review\"],\"dispatch\":true}")
        else { return XCTFail("expected cloud seat payload") }
        XCTAssertEqual(name, "ChatGPT 席")
        XCTAssertEqual(roles, ["dev", "review"])
        XCTAssertTrue(dispatch)
        XCTAssertNil(endpoint)
    }

    func testPairingRejectsBadCloudSeat() {
        guard case .rejected = SeatPairingParser.parse(
            "{\"type\":\"cloud_mcp\",\"name\":\"X\",\"roles\":[\"hack\"]}") else {
            return XCTFail("expected rejection for unknown role")
        }
        guard case .rejected = SeatPairingParser.parse(
            "{\"type\":\"cloud_mcp\",\"name\":\"X\",\"endpoint\":\"http://example.com/mcp\"}") else {
            return XCTFail("expected rejection for http endpoint")
        }
        guard case .rejected = SeatPairingParser.parse(
            "{\"type\":\"cloud_mcp\",\"name\":\"X\",\"endpoint\":\"https://localhost/mcp\"}") else {
            return XCTFail("expected rejection for loopback endpoint")
        }
        guard case .rejected = SeatPairingParser.parse("hello") else {
            return XCTFail("expected rejection for unrecognized content")
        }
    }

    // MARK: Cloud seat presets & form

    func testCloudSeatPresetBuildsCloudRecord() {
        guard case .ok(let record) = CloudSeatPreset.chatgpt.buildRecord(
            agentId: "chatgpt", keyRef: "key:chatgpt") else {
            return XCTFail("expected ok record")
        }
        XCTAssertEqual(record.kind, .cloud)
        XCTAssertEqual(record.access, .connector)
        XCTAssertEqual(record.brainKind, "CLOUD_AGENT")
        XCTAssertEqual(record.adapterId, "cloud-agent")
        XCTAssertEqual(record.cloudRoles, ["dev", "review"])
        XCTAssertFalse(record.canDispatch)
        XCTAssertEqual(record.capabilities, ["mcp", "cloud-seat"])
        XCTAssertEqual(record.authRef, "key:chatgpt")
    }

    func testMusePresetHasAllRolesAndDispatch() {
        XCTAssertEqual(CloudSeatPreset.muse.defaultRoles, ["dev", "review", "deliver"])
        XCTAssertTrue(CloudSeatPreset.muse.defaultCanDispatch)
        XCTAssertEqual(CloudSeatPreset.all.count, 5)
        XCTAssertEqual(CloudSeatPreset.byId("manus-mcp")?.displayName, "Manus")
    }

    func testCloudAgentFormRejectsInvalidInput() {
        guard case .rejected = CloudAgentForm.buildRecord(
            name: " ", agentId: "x", cloudHomeDeviceId: nil, roles: ["dev"],
            canDispatch: false, keyRef: "key:x", capabilities: [],
            dispatchable: true, knownLimits: nil, existing: nil) else {
            return XCTFail("expected rejection for blank name")
        }
        guard case .rejected = CloudAgentForm.buildRecord(
            name: "X", agentId: "x", cloudHomeDeviceId: nil, roles: [],
            canDispatch: false, keyRef: "key:x", capabilities: [],
            dispatchable: true, knownLimits: nil, existing: nil) else {
            return XCTFail("expected rejection for empty roles")
        }
        guard case .rejected = CloudAgentForm.buildRecord(
            name: "X", agentId: "x", cloudHomeDeviceId: nil, roles: ["dev"],
            canDispatch: false, keyRef: "  ", capabilities: [],
            dispatchable: true, knownLimits: nil, existing: nil) else {
            return XCTFail("expected rejection for blank key ref")
        }
    }
}

// MARK: - Seat pairing UI view models (SeatPairingViews.swift)

@MainActor
final class SeatPairingUITests: XCTestCase {

    private final class FakeRegistry {
        var existing: [String] = []
        var saved: [AgentRecord] = []
    }

    private func makePresetModel(preset: CloudSeatPreset, registry: FakeRegistry) -> CloudSeatAddViewModel {
        CloudSeatAddViewModel(
            preset: preset,
            existingIds: { registry.existing },
            saver: { record in registry.saved.append(record); return true })
    }

    private func makePairingModel(registry: FakeRegistry) -> SeatPairingViewModel {
        SeatPairingViewModel(
            existingIds: { registry.existing },
            saver: { record in registry.saved.append(record); return true })
    }

    func testPresetViewModelDefaults() {
        let registry = FakeRegistry()
        let model = makePresetModel(preset: .chatgpt, registry: registry)
        XCTAssertEqual(model.displayName, "ChatGPT")
        XCTAssertEqual(model.agentId, "chatgpt-mcp")
        XCTAssertEqual(model.keyRef, "key:chatgpt-mcp")
        XCTAssertNil(model.errorText)
    }

    func testPresetViewModelAvoidsIdCollision() {
        let registry = FakeRegistry()
        registry.existing = ["chatgpt-mcp", "chatgpt-mcp-2"]
        let model = makePresetModel(preset: .chatgpt, registry: registry)
        XCTAssertEqual(model.agentId, "chatgpt-mcp-3")
        XCTAssertEqual(model.keyRef, "key:chatgpt-mcp-3")
    }

    func testPresetViewModelSaveProducesUnverifiedCloudRecord() {
        let registry = FakeRegistry()
        let model = makePresetModel(preset: .grok, registry: registry)
        let name = model.save()
        XCTAssertEqual(name, "Grok")
        XCTAssertEqual(registry.saved.count, 1)
        let record = registry.saved[0]
        XCTAssertEqual(record.kind, .cloud)
        XCTAssertEqual(record.access, .connector)
        XCTAssertEqual(record.adapterId, "cloud-agent")
        XCTAssertEqual(record.authRef, "key:grok-mcp")
        XCTAssertEqual(record.cloudRoles, ["dev", "review"])
        XCTAssertFalse(record.canDispatch)
        // 出生即未连接、未验证：App 不替云端席位发送任何东西。
        XCTAssertEqual(record.loginState, .unknown)
        XCTAssertEqual(record.memberConnectionState, "NOT_CONNECTED")
        XCTAssertEqual(record.lastTestSummary, "本地已登记")
    }

    func testPresetViewModelRejectsTakenIdOnSave() {
        let registry = FakeRegistry()
        registry.existing = ["claude-mcp"]
        let model = makePresetModel(preset: .claude, registry: registry)
        model.agentId = "claude-mcp"
        XCTAssertNil(model.save())
        XCTAssertNotNil(model.errorText)
        XCTAssertTrue(registry.saved.isEmpty)
    }

    func testPairingViewModelCloudSeatConfirmSavesRecord() {
        let registry = FakeRegistry()
        let model = makePairingModel(registry: registry)
        model.input = "{\"type\":\"cloud_mcp\",\"name\":\"远端席\",\"roles\":[\"dev\"],\"dispatch\":false,\"endpoint\":\"https://mcp.example.com/sse\"}"
        model.parseInput()
        XCTAssertNil(model.errorText)
        guard let payload = model.payload, case .cloudMcpSeat = payload else {
            return XCTFail("expected cloud payload")
        }
        XCTAssertTrue(model.confirmCloudSeat())
        XCTAssertEqual(registry.saved.count, 1)
        let record = registry.saved[0]
        XCTAssertEqual(record.displayName, "远端席")
        XCTAssertEqual(record.agentId, "cloud-seat")
        XCTAssertEqual(record.authRef, "key:cloud-seat")
        XCTAssertEqual(record.cloudRoles, ["dev"])
        XCTAssertFalse(record.canDispatch)
        XCTAssertEqual(record.baseUrl, "https://mcp.example.com/sse")
        XCTAssertEqual(record.loginState, .unknown)
        XCTAssertEqual(record.memberConnectionState, "NOT_CONNECTED")
        XCTAssertEqual(model.savedAgentName, "远端席")
    }

    func testPairingViewModelHandPairNeverSavesAgent() {
        let registry = FakeRegistry()
        let model = makePairingModel(registry: registry)
        model.input = "wherevercode://pair?host=192.168.1.4&port=18743&code=123456&name=我的 Mac"
        model.parseInput()
        guard let payload = model.payload, case .handDevicePair = payload else {
            return XCTFail("expected hand payload")
        }
        XCTAssertFalse(model.confirmCloudSeat())
        XCTAssertTrue(registry.saved.isEmpty)
        let lines = model.summaryLines(for: payload)
        XCTAssertTrue(lines.contains("地址：192.168.1.4:18743"))
    }

    func testPairingViewModelRejectsSecretBearingInput() {
        let registry = FakeRegistry()
        let model = makePairingModel(registry: registry)
        model.input = "wherevercode://seat?kind=cloud_mcp&name=X&token=abc"
        model.parseInput()
        XCTAssertNil(model.payload)
        XCTAssertNotNil(model.errorText)
        XCTAssertTrue(registry.saved.isEmpty)
    }

    func testPairingViewModelScannedTextUsesSameParsePath() {
        let registry = FakeRegistry()
        let model = makePairingModel(registry: registry)
        model.applyScannedText("wherevercode://seat?kind=cloud_mcp&name=GPT 席")
        guard let payload = model.payload,
              case .cloudMcpSeat(let name, let roles, let dispatch, _) = payload else {
            return XCTFail("expected cloud payload")
        }
        XCTAssertEqual(name, "GPT 席")
        XCTAssertEqual(roles, ["dev", "review"])
        XCTAssertFalse(dispatch)
    }

    func testCloudSeatIdsSlugAndUnique() {
        XCTAssertEqual(CloudSeatIds.slug("ChatGPT 席"), "chatgpt")
        XCTAssertEqual(CloudSeatIds.slug("我的席位"), "cloud-seat")
        XCTAssertEqual(CloudSeatIds.slug("  Grok--MCP "), "grok-mcp")
        XCTAssertEqual(CloudSeatIds.uniqueAgentId(base: "grok-mcp", existing: []), "grok-mcp")
        XCTAssertEqual(CloudSeatIds.uniqueAgentId(base: "grok-mcp", existing: ["grok-mcp"]), "grok-mcp-2")
    }

    func testAllPresetsCarryHintAndPrefix() {
        for preset in CloudSeatPreset.all {
            XCTAssertFalse(preset.setupHint.isEmpty, preset.presetId)
            XCTAssertEqual(preset.agentIdPrefix, preset.presetId)
        }
    }
}
