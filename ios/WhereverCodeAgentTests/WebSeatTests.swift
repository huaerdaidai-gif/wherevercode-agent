// WhereverCode Agent — iOS tests
//
// Web seat (chat mode): trigger gate discipline, mention
// stripping, reply chunking, login probe heuristic and the Claude
// page-script contract. Pure logic only; no WebView, no network.
// Round2: strictRowText negative fixtures live below.

import Foundation
import JavaScriptCore
import WebKit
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

    func testOwnerAliasDMTriggersWhenRegistryIdDiffers() {
        // Registry-derived owner id may be local-app/custom while the
        // server canonicalises the DM sender to app.
        XCTAssertTrue(WebSeatGate.shouldRespond(
            senderId: "app", ownerAgentId: "local-app",
            seatAgentId: "gemini-web", text: "你好", threadRoot: nil,
            isDM: true, handles: ["@Gemini"], otherHandles: [],
            mentions: nil, channelMemberIds: Set(["app", "gemini-web"])))
    }

    func testMergedSeatCanonicalMentionTriggers() {
        // 322 merge: embedded gpt-web token, canonical seat chatgpt.
        // Structured mentions carry chatgpt; preset identity is gpt-web.
        func gptGate(sender: String, aliases: Set<String>) -> Bool {
            WebSeatGate.shouldRespond(
                senderId: sender, ownerAgentId: "app",
                seatAgentId: "gpt-web", text: "@ChatGPT 在吗",
                threadRoot: nil, isDM: false,
                handles: ["@ChatGPT"], otherHandles: [],
                mentions: ["chatgpt"],
                channelMemberIds: Set(["app", "chatgpt", "muse"]),
                seatAgentAliases: aliases)
        }
        XCTAssertTrue(gptGate(sender: "app", aliases: ["chatgpt"]))
        XCTAssertFalse(gptGate(sender: "app", aliases: []))
        // Own reply posts as chatgpt: never answer self.
        XCTAssertFalse(gptGate(sender: "chatgpt", aliases: ["chatgpt"]))
    }

    func testOwnerIdentityNormalizationAndCursorAndSoftPolicy() {
        XCTAssertEqual(OwnerIdentity.normalize("local-app"), "app")
        XCTAssertEqual(OwnerIdentity.normalize(""), "app")
        XCTAssertTrue(OwnerIdentity.isOwner(senderId: "app", ownerAgentId: "local-app"))
        XCTAssertTrue(OwnerIdentity.isOwner(senderId: "local-app", ownerAgentId: "app"))
        XCTAssertFalse(OwnerIdentity.isOwner(senderId: "gemini-web", ownerAgentId: "app"))
        let now = 10000.0
        let msgs: [(id: String, createdAtSeconds: Double)] = [
            ("old", now - 1801), ("edge", now - 1800),
            ("dm-fresh", now - 600), ("chan-fresh", now - 60),
        ]
        XCTAssertEqual(
            WebSeatCursorPolicy.initialCursor(messages: msgs, nowSeconds: now, isDM: true),
            "edge")
        XCTAssertEqual(
            WebSeatCursorPolicy.initialCursor(messages: msgs, nowSeconds: now, isDM: false),
            "dm-fresh")
        XCTAssertEqual(SoftRetryPolicy.decide(roundsSoFar: 1), .retry)
        XCTAssertEqual(SoftRetryPolicy.decide(roundsSoFar: 3), .retry)
        XCTAssertEqual(SoftRetryPolicy.decide(roundsSoFar: 4), .terminalNotice)
    }

    func testDutyErrorPersistsInRecordCodable() throws {
        let site = WebSeatCustomSite(
            id: "site-gemini", name: "Gemini",
            homeURL: URL(string: "https://gemini.google.com/app")!,
            loginURL: URL(string: "https://gemini.google.com/app")!)
        var record = WebSeatRecord(
            seatId: "gemini-web-abcd", customSite: site,
            platformAgentId: "gemini-web", dataStoreId: UUID().uuidString)
        record.createdAtEpochSeconds = 1
        record.pendingDutySelf = true
        record.pendingDutyAtEpochSeconds = 999_999
        record.dutyError = "instance_offline"
        record.dutyErrorAtEpochSeconds = 123
        let data = try JSONEncoder().encode(record)
        let restored = try JSONDecoder().decode(WebSeatRecord.self, from: data)
        XCTAssertEqual(restored.dutyError, "instance_offline")
        XCTAssertEqual(restored.dutyErrorAtEpochSeconds, 123)
        XCTAssertTrue(restored.pendingDutySelf)
        XCTAssertEqual(restored.createdAtEpochSeconds, 1)
        XCTAssertEqual(restored.pendingDutyAtEpochSeconds, 999_999)
        XCTAssertEqual(restored.effectiveDriverId, "gemini-web")
    }

    func testNonClaudeDedicatedDriversUseGenericHealthAndLoginCriteria() {
        func resolved(_ driverId: String, _ home: String)
            -> WebSeatResolvedSite {
            WebSeatResolvedSite(
                driverId: driverId, displayName: driverId,
                homeURL: URL(string: home)!, loginURL: URL(string: home)!,
                mentionHandles: [], platformAgentId: driverId,
                isCustom: false)
        }
        let dedicated: [(String, String)] = [
            (WebSeatDriverKind.gpt, "https://chatgpt.com/"),
            (WebSeatDriverKind.gemini, "https://gemini.google.com/app"),
            (WebSeatDriverKind.grok, "https://grok.com/"),
            (WebSeatDriverKind.muse, "https://muse.ai/"),
            (WebSeatDriverKind.doubao, "https://www.doubao.com/chat/"),
            (WebSeatDriverKind.deepseek, "https://chat.deepseek.com/"),
            (WebSeatDriverKind.qwen, "https://www.qianwen.com/"),
            (WebSeatDriverKind.kimi, "https://www.kimi.com/"),
            (WebSeatDriverKind.generic, "https://example.com/"),
        ]
        for (driverId, home) in dedicated {
            XCTAssertFalse(resolved(driverId, home).usesClaudeDriver, driverId)
        }
        XCTAssertTrue(resolved(
            WebSeatDriverKind.claude, "https://claude.ai/new"
        ).usesClaudeDriver)
        func classify(_ href: String) -> WebSeatHealthPolicy.Health {
            WebSeatHealthPolicy.classify(
                href: href,
                sameSite: WebSeatHostPolicy.isSameSite(
                    homeURL: URL(string: "https://chatgpt.com/")!,
                    href: href),
                composer: true, visibleComposer: true,
                sendPresent: true, innerWidth: 390, innerHeight: 844)
        }
        XCTAssertEqual(classify("https://chatgpt.com/"), .ok)
        XCTAssertEqual(classify("https://chatgpt.com/auth/login"), .hardLogin)
        XCTAssertTrue(GenericSeatScripts.probeLooksLoggedIn(
            href: "https://chatgpt.com/c/abc", composer: true))
        XCTAssertFalse(GenericSeatScripts.probeLooksLoggedIn(
            href: "https://chatgpt.com/auth/login", composer: true))
        XCTAssertTrue(ClaudeSeatScripts.probeLooksLoggedIn(
            href: "https://claude.ai/new", composer: true))
        XCTAssertFalse(ClaudeSeatScripts.probeLooksLoggedIn(
            href: "https://claude.ai/login", composer: true))
    }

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
            ["@Claude", "@Claude（网页版）", "@Claude(网页版)",
             "@claude-web", "@所有人"])
        XCTAssertTrue(gate(sender: "gpt-chat", text: "@Claude(网页版) 测试"))
        XCTAssertTrue(gate(sender: "gpt-chat", text: "@claude-web 测试"))
        // Canonical bare name triggers; longer other-seat names
        // starting with it do not (longest handle wins).
        XCTAssertTrue(gate(sender: "gpt-chat", text: "@Claude 测试"))
        XCTAssertFalse(gate(sender: "app", text: "@Claude Chat 测试", root: "m1"))
        XCTAssertFalse(gate(sender: "app", text: "@Claude Code 测试", root: "m1"))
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
        XCTAssertTrue(gate(sender: "app", text: "私聊正文", isDM: true, mentions: []))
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
        XCTAssertEqual(WebSeatGate.stripMentions(
            "@claude（网页版）帮我看看", handles: claude.mentionHandles), "帮我看看")
        XCTAssertEqual(WebSeatPollPolicy.delayMs(consecutiveFailures: 0), 3_000)
        XCTAssertEqual(WebSeatPollPolicy.delayMs(consecutiveFailures: 1, retryAfterMs: 90_000), 90_000)
        XCTAssertEqual(WebSeatPollPolicy.discoverEveryCycles, 20)
        // Blocker 1: failed discover retries next cycle, not in 20.
        XCTAssertTrue(WebSeatPollPolicy.discoverDue(cycle: 2, discoverPending: true))
        XCTAssertFalse(WebSeatPollPolicy.discoverDue(cycle: 2, discoverPending: false))
        XCTAssertTrue(WebSeatPollPolicy.discoverDue(cycle: 21, discoverPending: false))
        // Blocker 2 (negative): same-cycle success must not clear
        // failure streak or Retry-After.
        let kept = WebSeatPollPolicy.resolveCycle(
            previousFailures: 0, failuresThisCycle: 1, maxRetryAfterMs: 90_000)
        XCTAssertEqual(kept.failures, 1)
        XCTAssertEqual(kept.delayMs, 90_000)
        let streak = WebSeatPollPolicy.resolveCycle(
            previousFailures: 2, failuresThisCycle: 1, maxRetryAfterMs: nil)
        XCTAssertEqual(streak.failures, 3)
        XCTAssertEqual(streak.delayMs, 20_000)
        // Fully clean cycle resets.
        let clean = WebSeatPollPolicy.resolveCycle(
            previousFailures: 3, failuresThisCycle: 0, maxRetryAfterMs: 90_000)
        XCTAssertEqual(clean.failures, 0)
        XCTAssertEqual(clean.delayMs, 3_000)
        // Negative: 3 channels failing one cycle = one streak step.
        let multi = WebSeatPollPolicy.resolveCycle(
            previousFailures: 0, failuresThisCycle: 3, maxRetryAfterMs: nil)
        XCTAssertEqual(multi.failures, 1)
        XCTAssertEqual(multi.delayMs, 5_000)
        // Retry-After capped at 120 s in delayMs itself.
        XCTAssertEqual(WebSeatPollPolicy.delayMs(
            consecutiveFailures: 1, retryAfterMs: 999_000), 120_000)
    }

    // MARK: Chunking

    func testChunkShortTextUnchanged() {
        XCTAssertEqual(WebSeatEngine.chunkText("短消息"), ["短消息"])
    }

    func testChunkLongTextSplitsWithinLimit() {
        let text = String(repeating: "a", count: 40000)
        let chunks = WebSeatEngine.chunkText(text)
        XCTAssertEqual(chunks.count, 3)
        XCTAssertTrue(chunks.allSatisfy { $0.count <= 19900 })
        XCTAssertEqual(chunks.joined().count, 40000)
    }

    func testChunkPrefersNewlineBoundary() {
        let text = String(repeating: "x", count: 19890) + "\n" + String(repeating: "y", count: 100)
        let chunks = WebSeatEngine.chunkText(text)
        XCTAssertEqual(chunks.count, 2)
        XCTAssertEqual(chunks[0].count, 19890)
    }

    // MARK: Direct-DM budget / host / healthy (285 GPT regression)

    func testDirectDmPolicyBoundsRetriesInsideWindow() {
        XCTAssertTrue(DirectDmPolicy.shouldRetryAsk(elapsedSeconds: 5, submitted: false))
        XCTAssertFalse(DirectDmPolicy.shouldRetryAsk(elapsedSeconds: 60, submitted: false))
        XCTAssertFalse(DirectDmPolicy.shouldRetryAsk(elapsedSeconds: 5, submitted: true))
        XCTAssertTrue(DirectDmPolicy.isSubmittedPhase("CONFIRM"))
        XCTAssertTrue(DirectDmPolicy.isSubmittedPhase("EXTRACT"))
        XCTAssertFalse(DirectDmPolicy.isSubmittedPhase("READY"))
        XCTAssertEqual(DirectDmPolicy.maxAskAttempts, 2)
        // needsVerify but logged in must heartbeat healthy.
        XCTAssertTrue(DirectDmPolicy.heartbeatHealthy(loggedIn: true))
        XCTAssertFalse(DirectDmPolicy.heartbeatHealthy(loggedIn: false))
        // Direct DM: SOFT (page loading after serial-recycle
        // rebuild) must ask the page, not fail resting;
        // only hard states block without asking.
        XCTAssertEqual(DirectDmPolicy.healthDecision(.ok), .ask)
        XCTAssertEqual(DirectDmPolicy.healthDecision(.soft), .ask)
        XCTAssertEqual(
            DirectDmPolicy.healthDecision(.hardLogin), .failLogin)
        XCTAssertEqual(
            DirectDmPolicy.healthDecision(.hardBlocked),
            .failUnavailable)
    }


    func testDirectDmWholeRoundBudgetAndHealthClassifier() {
        XCTAssertEqual(DirectDmPolicy.roundBudgetMs, 165_000)
        XCTAssertLessThan(
            DirectDmPolicy.roundBudgetMs,
            DirectDmPolicy.windowSeconds * 1000)
        let started = Date(timeIntervalSince1970: 1_000)
        XCTAssertEqual(
            DirectDmPolicy.remainingMs(
                started: started, offsetMs: 10_000,
                now: started.addingTimeInterval(25)), 0)
        func c(_ href: String, same: Bool = true, composer: Bool = true,
               vis: Bool = true, send: Bool? = true,
               w: Int = 390, h: Int = 844) -> WebSeatHealthPolicy.Health {
            WebSeatHealthPolicy.classify(
                href: href, sameSite: same, composer: composer,
                visibleComposer: vis, sendPresent: send,
                innerWidth: w, innerHeight: h)
        }
        XCTAssertEqual(c("https://chatgpt.com/"), .ok)
        XCTAssertEqual(c("https://gemini.google.com/app"), .ok)
        XCTAssertEqual(c("https://chatgpt.com/auth/login"), .hardLogin)
        XCTAssertEqual(c("https://accounts.google.com/signin"), .hardLogin)
        XCTAssertEqual(c("about:blank"), .soft)
        XCTAssertEqual(c(""), .soft)
        // 322: empty ChatGPT composer has no send button and
        // may report invisible; neither gates health.
        XCTAssertEqual(c("https://chatgpt.com/", vis: false), .ok)
        XCTAssertEqual(c("https://chatgpt.com/", send: false), .ok)
        XCTAssertEqual(
            c("https://chatgpt.com/", vis: false, send: false), .ok)
        XCTAssertEqual(
            c("https://chatgpt.com/", composer: false, vis: false), .soft)
        // 353: zero viewport + same-site composer is soft;
        // true logout/region stay hard even at 0x0.
        XCTAssertEqual(c("https://chatgpt.com/", w: 0, h: 0), .soft)
        XCTAssertEqual(
            c("https://gemini.google.com/app", w: 0, h: 844), .soft)
        XCTAssertEqual(
            c("https://chatgpt.com/auth/login", w: 0, h: 0), .hardLogin)
        XCTAssertEqual(
            c("https://chatgpt.com/app-unavailable-in-region",
              w: 0, h: 0), .hardBlocked)
        XCTAssertEqual(c("https://example.com/", same: false), .soft)
        // 353 B3 geometry recovery: trigger is inner <= 0,
        // size from real host/window/screen, restore only
        // a usable original after a failed re-probe.
        XCTAssertTrue(WebSeatGeometryPolicy.shouldRecover(
            innerWidth: 0, innerHeight: 0))
        XCTAssertTrue(WebSeatGeometryPolicy.shouldRecover(
            innerWidth: 390, innerHeight: 0))
        XCTAssertFalse(WebSeatGeometryPolicy.shouldRecover(
            innerWidth: 390, innerHeight: 844))
        XCTAssertEqual(
            WebSeatGeometryPolicy.resolveSize(
                hostWidth: 800, hostHeight: 600,
                windowWidth: 390, windowHeight: 844,
                screenWidth: 390, screenHeight: 844)?.width,
            800)
        XCTAssertEqual(
            WebSeatGeometryPolicy.resolveSize(
                hostWidth: 0, hostHeight: 0,
                windowWidth: 0, windowHeight: 0,
                screenWidth: 430, screenHeight: 932)?.height,
            932)
        XCTAssertNil(WebSeatGeometryPolicy.resolveSize(
            hostWidth: 0, hostHeight: 0,
            windowWidth: 0, windowHeight: 0,
            screenWidth: 0, screenHeight: 0))
        XCTAssertTrue(WebSeatGeometryPolicy.shouldRestore(
            originalWidth: 390, originalHeight: 844,
            innerWidth: 0, innerHeight: 0))
        XCTAssertFalse(WebSeatGeometryPolicy.shouldRestore(
            originalWidth: 0, originalHeight: 0,
            innerWidth: 0, innerHeight: 0))
        XCTAssertFalse(WebSeatGeometryPolicy.shouldRestore(
            originalWidth: 390, originalHeight: 844,
            innerWidth: 390, innerHeight: 844))
        // GPT B1: re-probe nil/timeout restores a usable
        // original; zero/NaN originals never restore.
        XCTAssertTrue(WebSeatGeometryPolicy
            .shouldRestoreOnReprobeFailure(
                originalWidth: 390, originalHeight: 844))
        XCTAssertFalse(WebSeatGeometryPolicy
            .shouldRestoreOnReprobeFailure(
                originalWidth: 0, originalHeight: 844))
        XCTAssertFalse(WebSeatGeometryPolicy
            .shouldRestoreOnReprobeFailure(
                originalWidth: .nan, originalHeight: 844))
        // Bounds-read failure: NaN/negative/infinite read
        // -1, huge clamps, resolveSize falls through a
        // NaN host to the real screen size.
        // Claude B1: a real zero reads 0, not -1.
        XCTAssertEqual(
            WebSeatGeometryPolicy.diagCount(0), 0)
        XCTAssertEqual(
            WebSeatGeometryPolicy.diagCount(.nan), -1)
        XCTAssertEqual(
            WebSeatGeometryPolicy.diagCount(-5), -1)
        XCTAssertEqual(
            WebSeatGeometryPolicy.diagCount(.infinity), -1)
        XCTAssertEqual(
            WebSeatGeometryPolicy.diagCount(1e12), 100_000)
        XCTAssertEqual(
            WebSeatGeometryPolicy.resolveSize(
                hostWidth: .nan, hostHeight: .nan,
                windowWidth: 0, windowHeight: 0,
                screenWidth: 430, screenHeight: 932)?.width,
            430)
        // Site probes report send presence; generic does not.
        XCTAssertTrue(
            WebSeatScriptLibrary.builtinSet(driverId: "gpt-web")
                .probe.contains("sendPresent"))
        XCTAssertTrue(
            WebSeatScriptLibrary.builtinSet(driverId: "gemini-web")
                .probe.contains("sendPresent"))
    }

    /// R3 async flow: CONFIRM/EXTRACT failure never re-asks;
    /// failure-notice chunk failure and reply post failure
    /// retry only the post with the same effectKeys; frequent
    /// polling after success sends nothing again.
    func testDirectDmPendingAsyncRecoveryNeverReasks() async {
        for phase in ["CONFIRM", "EXTRACT"] {
            let pending = DirectDmPending()
            var asks = 0
            var postedKeys: [String] = []
            // The one submitted ask fails in a submitted phase.
            asks += 1
            XCTAssertTrue(DirectDmPolicy.isSubmittedPhase(phase))
            XCTAssertFalse(DirectDmPolicy.shouldRetryAsk(
                elapsedSeconds: 1, submitted: true))
            pending.putFailure("m1", "发送失败：[\(phase)] 未收尾")
            func postNotice(failAt: Int) async -> Bool {
                guard let notice = pending.failure("m1") else {
                    return true // already posted; poll is a no-op
                }
                _ = notice
                do {
                    for i in 0..<2 {
                        if i == failAt { throw CancellationError() }
                        postedKeys.append("fail-\(i)")
                    }
                } catch { return false }
                pending.clear("m1")
                return true
            }
            let first = await postNotice(failAt: 1)
            XCTAssertFalse(first)
            // High-frequency polling: only the post retries.
            var done = false
            for _ in 0..<20 where !done {
                done = await postNotice(failAt: -1)
            }
            XCTAssertTrue(done)
            for _ in 0..<20 { _ = await postNotice(failAt: -1) }
            XCTAssertEqual(asks, 1)
            XCTAssertEqual(postedKeys, ["fail-0", "fail-0", "fail-1"])
        }
        // Generated reply, post fails midway: same recovery.
        let pending = DirectDmPending()
        pending.putReply("m2", "reply")
        var replyKeys: [String] = []
        func postReply(failAt: Int) -> Bool {
            guard pending.reply("m2") != nil else { return true }
            for i in 0..<2 {
                if i == failAt { return false }
                replyKeys.append("reply-\(i)")
            }
            pending.clear("m2")
            return true
        }
        XCTAssertFalse(postReply(failAt: 1))
        XCTAssertTrue(postReply(failAt: -1))
        XCTAssertTrue(postReply(failAt: -1))
        XCTAssertEqual(replyKeys, ["reply-0", "reply-0", "reply-1"])
    }

    /// R3: two App conversations share one WebView; the serial
    /// gate must never interleave NAV/TYPE/EXTRACT, and each
    /// threadKey keeps its own provider thread mapping.
    @MainActor
    func testDirectDmSerialGateIsolatesConcurrentConversations() async {
        let gate = DirectDmSerialGate()
        var active = 0
        var maxActive = 0
        var order: [String] = []
        var providerThreads: [String: String] = [:]
        func ask(_ threadKey: String) async {
            try? await gate.run {
                active += 1
                maxActive = max(maxActive, active)
                order.append("\(threadKey)-nav")
                try? await Task.sleep(nanoseconds: 30_000_000)
                order.append("\(threadKey)-extract")
                providerThreads[threadKey] = "https://chatgpt.com/c/\(threadKey)"
                active -= 1
            }
        }
        async let a: Void = ask("app-conversation:a")
        async let b: Void = ask("app-conversation:b")
        _ = await (a, b)
        XCTAssertEqual(maxActive, 1)
        XCTAssertEqual(order.count, 4)
        // Each conversation's nav/extract pair stays adjacent.
        XCTAssertEqual(
            Set([order[0], order[1]]).count, 2)
        XCTAssertTrue(order[0].hasSuffix("-nav"))
        XCTAssertTrue(order[1].hasSuffix("-extract"))
        XCTAssertEqual(
            providerThreads["app-conversation:a"],
            "https://chatgpt.com/c/app-conversation:a")
        XCTAssertEqual(
            providerThreads["app-conversation:b"],
            "https://chatgpt.com/c/app-conversation:b")
    }

    /// R2: the deadline race returns nil promptly instead of
    /// waiting out a hung ask/health/post.
    func testDirectDmTimeoutBoundsHungOperation() async throws {
        let started = Date()
        let result = try await withDirectDmTimeout(ms: 50) {
            () async throws -> Bool in
            try await Task.sleep(nanoseconds: 5_000_000_000)
            return true
        }
        XCTAssertNil(result)
        XCTAssertLessThan(Date().timeIntervalSince(started), 2)
        let fast = try await withDirectDmTimeout(ms: 5_000) {
            () async throws -> Bool in true
        }
        XCTAssertEqual(fast, true)
    }

    /// R2 rework round 3: drive the SAME coordinator
    /// handleDirectDM injects into, with observable health/ask
    /// spies. For health failure and ask failure, and for a
    /// first notice post that hangs (cut at budget) or throws
    /// mid-chunks, re-entering the same message must consult
    /// neither health nor ask again: it only re-posts the
    /// stored notice chunks under the same effectKeys, and
    /// pending clears only after every chunk lands.
    @MainActor
    func testDirectDmCoordinatorHealthAndAskFailureNeverReasksOnReentry() async {
        final class Spy {
            var healthCalls = 0
            var asks = 0
            var failFirstPost = true
            var keys: [String] = []
        }
        struct Jitter: Error {}
        // Real chunker: a 20000-char detail makes 2 chunks.
        let longDetail = String(repeating: "x", count: 20000)
        for path in ["health", "ask"] {
            for mode in ["hang", "throw"] {
                let pending = DirectDmPending()
                let spy = Spy()
                func round(
                    budgetMs: UInt64
                ) async -> DirectDmRoundOutcome {
                    await runDirectDmRound(
                        pending: pending, messageId: "m1",
                        chunk: { WebSeatEngine.chunkText($0) },
                        postBudgetMs: budgetMs,
                        healthNotice: {
                            spy.healthCalls += 1
                            return path == "health"
                                ? "发送失败：\(longDetail)" : nil
                        },
                        ask: {
                            spy.asks += 1
                            return .failure("[EXTRACT] \(longDetail)")
                        },
                        postFailure: { index, _ in
                            spy.keys.append("fail-\(index)")
                            if spy.failFirstPost && index == 1 {
                                if mode == "hang" {
                                    try await Task.sleep(
                                        nanoseconds: 5_000_000_000)
                                } else {
                                    throw Jitter()
                                }
                            }
                        },
                        postReply: { index, _ in
                            spy.keys.append("reply-\(index)")
                        })
                }
                let started = Date()
                let first = await round(
                    budgetMs: mode == "hang" ? 50 : 5_000)
                XCTAssertEqual(first, .retryLater)
                XCTAssertLessThan(
                    Date().timeIntervalSince(started), 2)
                // Exactly the expected first-round calls.
                XCTAssertEqual(spy.healthCalls, 1)
                XCTAssertEqual(spy.asks, path == "ask" ? 1 : 0)
                XCTAssertEqual(spy.keys, ["fail-0", "fail-1"])
                XCTAssertTrue(
                    pending.failure("m1")?.hasPrefix("发送失败：")
                        ?? false)
                // Re-enter the same message (next poll cycle):
                // pending-first, so neither spy moves; only the
                // same chunks/effectKeys are re-posted.
                spy.failFirstPost = false
                let second = await round(budgetMs: 5_000)
                XCTAssertEqual(second, .failureNoticePosted)
                XCTAssertEqual(spy.healthCalls, 1)
                XCTAssertEqual(spy.asks, path == "ask" ? 1 : 0)
                XCTAssertEqual(
                    spy.keys,
                    ["fail-0", "fail-1", "fail-0", "fail-1"])
                XCTAssertNil(pending.failure("m1"))
            }
        }
        // Answer path through the same coordinator: ask once,
        // reply stored then posted, pending cleared; a stored
        // reply skips ask entirely.
        let pending = DirectDmPending()
        let spy = Spy()
        func answerRound() async -> DirectDmRoundOutcome {
            await runDirectDmRound(
                pending: pending, messageId: "m2",
                chunk: { WebSeatEngine.chunkText($0) },
                healthNotice: { nil },
                ask: {
                    spy.asks += 1
                    return .answer("hi")
                },
                postFailure: { index, _ in
                    spy.keys.append("fail-\(index)")
                },
                postReply: { index, _ in
                    spy.keys.append("reply-\(index)")
                })
        }
        let answered = await answerRound()
        XCTAssertEqual(answered, .replyPosted)
        XCTAssertEqual(spy.asks, 1)
        XCTAssertEqual(spy.keys, ["reply-0"])
        XCTAssertNil(pending.reply("m2"))
        pending.putReply("m2", "hi again")
        let stored = await answerRound()
        XCTAssertEqual(stored, .replyPosted)
        XCTAssertEqual(spy.asks, 1) // stored reply: no re-ask
    }

    func testHostPolicyTreatsGptRedirectHostsAsSameSite() {
        let home = URL(string: "https://chat.openai.com/")!
        XCTAssertTrue(WebSeatHostPolicy.isSameSite(
            homeURL: home, href: "https://chatgpt.com/c/abc"))
        XCTAssertTrue(WebSeatHostPolicy.isSameSite(
            homeURL: URL(string: "https://chatgpt.com/")!,
            href: "https://chat.openai.com/"))
        XCTAssertFalse(WebSeatHostPolicy.isSameSite(
            homeURL: home, href: "https://gemini.google.com/app"))
        XCTAssertFalse(WebSeatHostPolicy.isSameSite(
            homeURL: home, href: "about:blank"))
        let gpt = WebSeatScriptLibrary.builtinSet(driverId: "gpt-web")
        XCTAssertTrue(gpt.probe.contains("wcAnyComposer"))
        XCTAssertTrue(gpt.probe.contains("data-testid"))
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

    func testProviderIdSelectsDedicatedDriverForStaleGenericRecord() {
        XCTAssertEqual(WebSeatDriverKind.forProvider("gpt", fallbackDriverId: "generic-web"), "gpt-web")
        XCTAssertEqual(WebSeatDriverKind.forProvider("gemini", fallbackDriverId: "generic-web"), "gemini-web")
        let gpt = WebSeatScriptLibrary.builtinSet(driverId: "gpt-web")
        let gemini = WebSeatScriptLibrary.builtinSet(driverId: "gemini-web")
        XCTAssertTrue(gpt.probe.contains("#prompt-textarea"))
        XCTAssertFalse(gpt.probe.contains("ql-editor"))
        XCTAssertTrue(gemini.probe.contains("ql-editor"))
        XCTAssertFalse(gemini.probe.contains("#prompt-textarea"))
        XCTAssertFalse(gpt.insertTemplate.contains("slice(0, 20)"))
        XCTAssertFalse(gemini.insertTemplate.contains("slice(0, 20)"))
    }

    func testLegacyCustomSeatInfersProviderIdentityAndHome() {
        // 289真机形态：providerId=custom、platformAgentId=web-custom-*、
        // driver=generic，靠显示名推断 GPT/Gemini 专用驱动与统一身份。
        var gpt = WebSeatRecord(
            seatId: "web-custom-9aa0bf40",
            site: .claude, dataStoreId: UUID().uuidString)
        gpt.driverId = "generic-web"
        gpt.displayName = "GPT Chat（网页版）"
        gpt.platformAgentId = "web-custom-9AA0BF40"
        gpt.providerId = "custom"
        XCTAssertEqual(gpt.effectiveProviderId, "gpt")
        XCTAssertEqual(gpt.effectiveDriverId, "gpt-web")
        XCTAssertFalse(gpt.isGenericDriver)
        XCTAssertEqual(gpt.effectivePlatformAgentId, "chatgpt")
        XCTAssertEqual(gpt.effectiveHomeURL?.absoluteString, "https://chatgpt.com/")
        var gemini = gpt
        gemini.displayName = "Gemini（网页版）"
        gemini.platformAgentId = "web-custom-0BB600DA"
        XCTAssertEqual(gemini.effectiveProviderId, "gemini")
        XCTAssertEqual(gemini.effectiveDriverId, "gemini-web")
        XCTAssertEqual(gemini.effectivePlatformAgentId, "gemini")
        XCTAssertEqual(
            gemini.effectiveHomeURL?.absoluteString,
            "https://gemini.google.com/app")
        var grok = gpt
        grok.displayName = "Grok（网页版）"
        grok.platformAgentId = "web-custom-GROK1"
        XCTAssertEqual(grok.effectiveProviderId, "grok")
        XCTAssertEqual(grok.effectiveDriverId, "grok-web")
        XCTAssertFalse(grok.isGenericDriver)
        // 专用驱动未实测：验证状态独立于驱动类型，不接单。
        XCTAssertTrue(grok.requiresLiveVerification)
        XCTAssertFalse(grok.verificationReady)
        XCTAssertEqual(grok.effectivePlatformAgentId, "grok-web")
        XCTAssertEqual(grok.effectiveHomeURL?.absoluteString, "https://grok.com/")
        var muse = gpt
        muse.displayName = "Muse（网页版）"
        muse.platformAgentId = "web-custom-MUSE1"
        XCTAssertEqual(muse.effectiveProviderId, "muse")
        XCTAssertEqual(muse.effectiveDriverId, "muse-web")
        XCTAssertFalse(muse.isGenericDriver)
        XCTAssertTrue(muse.requiresLiveVerification)
        XCTAssertFalse(muse.verificationReady)
        XCTAssertEqual(muse.effectivePlatformAgentId, "muse-web")
        XCTAssertEqual(muse.effectiveHomeURL?.absoluteString, "https://muse.ai/")
        var custom = gpt
        custom.displayName = "测试站（网页版）"
        custom.platformAgentId = "web-custom-1"
        XCTAssertEqual(custom.effectiveProviderId, "custom")
        XCTAssertTrue(custom.isGenericDriver)
        XCTAssertEqual(custom.effectivePlatformAgentId, "web-custom-1")
        XCTAssertNil(custom.effectiveHomeURL)
    }

    func testLegacyCustomSiteIdResolvesToDedicatedPreset() throws {
        // 真实遗留形态：customSiteId 指向仍然存在的旧条目（网址
        // 不是预设站），最终 session 仍须用专用驱动/脚本/预设 URL。
        let data = try LocalData.inMemory()
        let store = WebSeatStore(kv: data.kv)
        try store.saveCustomSite(WebSeatCustomSite(
            id: "legacy-gpt", name: "GPT Chat",
            homeURL: URL(string: "https://example.com/old-gpt")!,
            loginURL: URL(string: "https://example.com/old-gpt/login")!))
        try store.saveCustomSite(WebSeatCustomSite(
            id: "legacy-gemini", name: "Gemini",
            homeURL: URL(string: "https://example.com/old-gemini")!,
            loginURL: URL(string: "https://example.com/old-gemini/login")!))
        try store.saveCustomSite(WebSeatCustomSite(
            id: "custom-1", name: "测试站",
            homeURL: URL(string: "https://example.com/chat")!,
            loginURL: URL(string: "https://example.com/login")!))

        var gpt = WebSeatRecord(
            seatId: "web-custom-9aa0bf40",
            site: .claude, dataStoreId: UUID().uuidString)
        gpt.driverId = "generic-web"
        gpt.displayName = "GPT Chat（网页版）"
        gpt.platformAgentId = "web-custom-9AA0BF40"
        gpt.providerId = "custom"
        gpt.customSiteId = "legacy-gpt"
        let gptResolved = store.resolvedSite(for: gpt)
        XCTAssertEqual(gptResolved?.driverId, "gpt-web")
        XCTAssertFalse(gptResolved?.usesGenericDriver ?? true)
        XCTAssertEqual(gptResolved?.homeURL.absoluteString, "https://chatgpt.com/")
        XCTAssertEqual(gptResolved?.loginURL.absoluteString, "https://chatgpt.com/")
        XCTAssertEqual(gptResolved?.platformAgentId, "chatgpt")
        let gptScripts = store.scriptSet(driverId: gptResolved!.driverId)
        XCTAssertTrue(gptScripts.probe.contains("#prompt-textarea"))
        XCTAssertFalse(gptScripts.probe.contains("ql-editor"))

        var gemini = gpt
        gemini.displayName = "Gemini（网页版）"
        gemini.platformAgentId = "web-custom-0BB600DA"
        gemini.customSiteId = "legacy-gemini"
        let geminiResolved = store.resolvedSite(for: gemini)
        XCTAssertEqual(geminiResolved?.driverId, "gemini-web")
        XCTAssertFalse(geminiResolved?.usesGenericDriver ?? true)
        XCTAssertEqual(
            geminiResolved?.homeURL.absoluteString,
            "https://gemini.google.com/app")
        XCTAssertEqual(
            geminiResolved?.loginURL.absoluteString,
            "https://gemini.google.com/app")
        XCTAssertEqual(geminiResolved?.platformAgentId, "gemini")
        let geminiScripts = store.scriptSet(driverId: geminiResolved!.driverId)
        XCTAssertTrue(geminiScripts.probe.contains("ql-editor"))
        XCTAssertFalse(geminiScripts.probe.contains("#prompt-textarea"))

        // 真自定义站不被抢占：通用驱动、原网址、原身份。
        var custom = gpt
        custom.displayName = "测试站（网页版）"
        custom.platformAgentId = "web-custom-1"
        custom.customSiteId = "custom-1"
        let customResolved = store.resolvedSite(for: custom)
        XCTAssertEqual(customResolved?.driverId, WebSeatDriverKind.generic)
        XCTAssertEqual(customResolved?.homeURL.absoluteString, "https://example.com/chat")
        XCTAssertEqual(customResolved?.loginURL.absoluteString, "https://example.com/login")
        XCTAssertEqual(customResolved?.platformAgentId, "web-custom-1")
        XCTAssertTrue(customResolved?.usesGenericDriver ?? false)
        XCTAssertTrue(customResolved?.isCustom ?? false)

        // Grok/Muse 同形态：专用驱动/脚本/预设 URL/统一身份。
        for (name, provider, home, marker) in [
            ("Grok", "grok", "https://grok.com/", "ProseMirror"),
            ("Muse", "muse", "https://muse.ai/", "message"),
            ("豆包", "doubao", "https://www.doubao.com/chat/", "dbx"),
            ("DeepSeek", "deepseek", "https://chat.deepseek.com/", "chat-input"),
            ("千问", "qwen", "https://www.qianwen.com/", "千问"),
            ("Kimi", "kimi", "https://www.kimi.com/", "segment"),
        ] {
            try store.saveCustomSite(WebSeatCustomSite(
                id: "legacy-\(provider)", name: name,
                homeURL: URL(string: "https://example.com/old-\(provider)")!,
                loginURL: URL(string: "https://example.com/old-\(provider)/login")!))
            var record = gpt
            record.displayName = "\(name)（网页版）"
            record.platformAgentId = "web-custom-\(provider)"
            record.customSiteId = "legacy-\(provider)"
            let resolved = store.resolvedSite(for: record)
            XCTAssertEqual(resolved?.driverId, "\(provider)-web")
            XCTAssertFalse(resolved?.usesGenericDriver ?? true)
            XCTAssertEqual(resolved?.homeURL.absoluteString, home)
            XCTAssertEqual(resolved?.loginURL.absoluteString, home)
            XCTAssertEqual(resolved?.platformAgentId, provider == "doubao" ? "doubao" : "\(provider)-web")
            let scripts = store.scriptSet(driverId: resolved!.driverId)
            XCTAssertTrue(scripts.probe.contains(marker))
            XCTAssertFalse(scripts.probe.contains("ql-editor"))
            XCTAssertFalse(scripts.probe.contains("#prompt-textarea"))
        }

        // DeepSeek 发送钮回归：不得用无语义的通用图标按钮兜底，须明确发送标识。
        let deepseekScripts = store.scriptSet(driverId: "deepseek-web")
        XCTAssertFalse(deepseekScripts.probe.contains("ds-icon-button"))
        XCTAssertTrue(deepseekScripts.probe.contains("aria-label*=\\\"发送\\\""))

        // Claude 同形态：专用驱动不被误判为通用。
        try store.saveCustomSite(WebSeatCustomSite(
            id: "legacy-claude", name: "Claude",
            homeURL: URL(string: "https://example.com/old-claude")!,
            loginURL: URL(string: "https://example.com/old-claude/login")!))
        var claude = gpt
        claude.displayName = "Claude（网页版）"
        claude.platformAgentId = "web-custom-CLAUDE1"
        claude.customSiteId = "legacy-claude"
        let claudeResolved = store.resolvedSite(for: claude)
        XCTAssertEqual(claudeResolved?.driverId, "claude-web")
        XCTAssertFalse(claudeResolved?.usesGenericDriver ?? true)
        XCTAssertEqual(
            claudeResolved?.homeURL.absoluteString, "https://claude.ai/new")
        XCTAssertEqual(claudeResolved?.platformAgentId, "claude")
    }

    /// 357 device: multiline ask lands as <p> per line and
    /// textContent concatenates blocks with no newline, so
    /// exact must fold whitespace (typed 965 vs len 962).
    @MainActor
    func testGPTMultilineInsertExactFoldsNewlines() async throws {
        let html = """
        <html><body>
        <div id="prompt-textarea" contenteditable="true"><p>第一行审查</p><p>第二行内容</p><p>第三行结论</p></div>
        <button data-testid="send-button">Send</button>
        </body></html>
        """
        let web = try await loadedWebView(html)
        let set = WebSeatScriptLibrary.builtinSet(driverId: "gpt-web")
        let q = "第一行审查\n第二行内容\n第三行结论"
        let insert = try await evalJSON(web, set.insert(question: q))
        XCTAssertEqual(insert["exact"] as? Bool, true, "\(insert)")
        XCTAssertEqual(insert["ok"] as? Bool, true, "\(insert)")
        // Negative: different text stays not exact.
        _ = try await web.evaluateJavaScript(
            "document.getElementById('prompt-textarea').innerHTML='<p>完全不同的草稿</p>'; true")
        let bad = try await evalJSON(web, set.insert(question: q))
        // Fallbacks may retype over it in a real DOM; only
        // assert exact implies the folded text really matches.
        if bad["exact"] as? Bool == true {
            let txt = try await web.evaluateJavaScript(
                "document.getElementById('prompt-textarea').textContent") as? String
            XCTAssertEqual(
                txt?.filter { !$0.isWhitespace },
                q.filter { !$0.isWhitespace })
        }
    }

    /// Real DOM execution in WKWebView (not string assertions):
    /// GPT-shaped page, long question, editor enables send on input.
    @MainActor
    func testGPTDriverInsertSendExtractInRealDOM() async throws {
        let html = """
        <html><body>
        <div data-message-author-role="assistant"><div class="markdown">旧回复</div></div>
        <div id="prompt-textarea" contenteditable="true" style="width:300px;height:60px"></div>
        <button data-testid="send-button" disabled style="width:60px;height:30px">Send</button>
        <script>
        const ce=document.getElementById('prompt-textarea');
        const btn=document.querySelector('[data-testid="send-button"]');
        ce.addEventListener('input',()=>{btn.disabled=ce.innerText.trim().length===0;});
        btn.addEventListener('click',()=>{window.__sent=ce.innerText;});
        </script></body></html>
        """
        let web = try await loadedWebView(html)
        let set = WebSeatScriptLibrary.builtinSet(driverId: "gpt-web")
        let question = "这是一个超过二十个字符的完整问题，必须逐字比对不能截断"
        let insert = try await evalJSON(web, set.insert(question: question))
        XCTAssertEqual(insert["ok"] as? Bool, true, "\(insert)")
        XCTAssertEqual(insert["exact"] as? Bool, true)
        let send = try await web.evaluateJavaScript(set.send) as? String
        XCTAssertEqual(send, "clicked")
        let sent = try await web.evaluateJavaScript("window.__sent") as? String
        XCTAssertEqual(sent?.trimmingCharacters(in: .whitespacesAndNewlines), question)
        let extract = try await evalJSON(web, set.extract)
        XCTAssertEqual((extract["candidates"] as? [String])?.last, "旧回复")
        // 327 真机复现：assistant 行存在、正文可见，但行内
        // 没有 .markdown（GPT326-OK 当时就这样抽不到）。
        // fallback 须取行可见正文，排除 sr-only 与操作按钮。
        _ = try await web.evaluateJavaScript("""
        (() => { const row = document.createElement('div');
          row.setAttribute('data-message-author-role', 'assistant');
          row.innerHTML = '<span class="sr-only">ChatGPT 说：</span>'
            + '<div><p>GPT326-OK</p></div>'
            + '<div role="toolbar"><button>复制</button></div>'
            + '<span style="display:none">隐藏文本</span>';
          document.body.appendChild(row); return true; })()
        """)
        let extract2 = try await evalJSON(web, set.extract)
        XCTAssertEqual(extract2["rows"] as? Int, 2)
        XCTAssertEqual((extract2["candidates"] as? [String])?.last, "GPT326-OK")
        // 328 ownership: exact failed-ask draft clears; user
        // draft unfocused kept (not-owned); focused kept.
        _ = try await web.evaluateJavaScript(
            "document.getElementById('prompt-textarea').innerText='326残留草稿'; document.activeElement.blur(); true")
        let cleared = try await evalJSON(
            web, WebSeatDraftScripts.clearIfOwned("326残留草稿"))
        XCTAssertEqual(cleared["cleared"] as? Bool, true, "\(cleared)")
        _ = try await web.evaluateJavaScript(
            "document.getElementById('prompt-textarea').innerText='用户未发送草稿'; document.activeElement.blur(); true")
        let userKept = try await evalJSON(
            web, WebSeatDraftScripts.clearIfOwned("326残留草稿"))
        XCTAssertEqual(userKept["cleared"] as? Bool, false, "\(userKept)")
        XCTAssertEqual(userKept["reason"] as? String, "not-owned")
        _ = try await web.evaluateJavaScript(
            "const c=document.getElementById('prompt-textarea'); c.innerText='326残留草稿'; c.focus(); true")
        let kept = try await evalJSON(
            web, WebSeatDraftScripts.clearIfOwned("326残留草稿"))
        XCTAssertEqual(kept["cleared"] as? Bool, false, "\(kept)")
        XCTAssertEqual(kept["reason"] as? String, "focused")
        // Marker lifecycle regression (GPT 328 re-review):
        // A failed -> user edits to B -> B kept, marker
        // destroyed -> user re-types A -> still kept.
        _ = try await web.evaluateJavaScript(
            "document.getElementById('prompt-textarea').innerText='用户改的B'; document.activeElement.blur(); true")
        let bKept = try await evalJSON(
            web, WebSeatDraftScripts.clearIfOwned("326残留草稿"))
        XCTAssertEqual(bKept["cleared"] as? Bool, false, "\(bKept)")
        XCTAssertEqual(bKept["reason"] as? String, "not-owned")
        XCTAssertTrue(WebSeatDraftScripts.shouldDestroyMarker(
            reason: bKept["reason"] as? String, cleared: false))
        // Marker destroyed: native no longer calls clear with
        // A; an unowned A draft is kept.
        _ = try await web.evaluateJavaScript(
            "document.getElementById('prompt-textarea').innerText='326残留草稿'; document.activeElement.blur(); true")
        let aKept = try await evalJSON(
            web, WebSeatDraftScripts.clearIfOwned(""))
        XCTAssertEqual(aKept["cleared"] as? Bool, false, "\(aKept)")
        XCTAssertEqual(aKept["reason"] as? String, "not-owned")
        // Focused but changed: not-owned (marker invalidated),
        // draft kept. Focused exact keeps marker.
        _ = try await web.evaluateJavaScript(
            "(() => { const c=document.getElementById('prompt-textarea'); c.innerText='聚焦改动'; c.focus(); return true; })()")
        let focusChanged = try await evalJSON(
            web, WebSeatDraftScripts.clearIfOwned("326残留草稿"))
        XCTAssertEqual(focusChanged["cleared"] as? Bool, false)
        XCTAssertEqual(focusChanged["reason"] as? String, "not-owned")
        XCTAssertFalse(WebSeatDraftScripts.shouldDestroyMarker(
            reason: "focused", cleared: false))
        XCTAssertFalse(WebSeatDraftScripts.shouldDestroyMarker(
            reason: "no-composer", cleared: false))
        XCTAssertTrue(WebSeatDraftScripts.shouldDestroyMarker(
            reason: "empty", cleared: false))
        // 333 clearAny: a focused residual draft is blurred and
        // cleared (startup / pre-type / ask failure), unlike the
        // ownership clear above which keeps a focused draft.
        _ = try await web.evaluateJavaScript(
            "(() => { const c=document.getElementById('prompt-textarea'); c.innerText='聚焦残留草稿'; c.focus(); return true; })()")
        let anyCleared = try await evalJSON(
            web, WebSeatDraftScripts.clearAny)
        XCTAssertEqual(anyCleared["cleared"] as? Bool, true, "\(anyCleared)")
        XCTAssertEqual(anyCleared["reason"] as? String, "any")
        let afterAny = try await web.evaluateJavaScript(
            "document.getElementById('prompt-textarea').innerText") as? String
        XCTAssertEqual(
            afterAny?.trimmingCharacters(in: .whitespacesAndNewlines), "")
        // .markdown 存在但为空同样走 fallback。
        _ = try await web.evaluateJavaScript("""
        (() => { const row = document.createElement('div');
          row.setAttribute('data-message-author-role', 'assistant');
          row.innerHTML = '<div class="markdown"></div><p>空markdown回复</p>';
          document.body.appendChild(row); return true; })()
        """)
        let extract3 = try await evalJSON(web, set.extract)
        XCTAssertEqual((extract3["candidates"] as? [String])?.last, "空markdown回复")
    }

    /// 330 真机复现：data-message-author-role 行选择器失效
    /// （rows=0），页面只有 conversation-turn 包装。回退须
    /// 抽到 assistant 正文、排除 user turn 与 sr-only，
    /// rows 回退计数非零。
    @MainActor
    func testGPTExtractFallsBackWhenRowSelectorDead() async throws {
        let html = """
        <html><body><main>
        <section data-testid="conversation-turn-0"><div data-turn="user"><div class="whitespace-pre-wrap">用户问题330</div></div></section>
        <section data-testid="conversation-turn-1"><span class="sr-only">ChatGPT 说：</span><div class="markdown prose"><p>GPT330-OK</p></div><div role="toolbar"><button>复制</button></div></section>
        </main>
        <div id="prompt-textarea" contenteditable="true" style="width:300px;height:60px"></div>
        </body></html>
        """
        let web = try await loadedWebView(html)
        let set = WebSeatScriptLibrary.builtinSet(driverId: "gpt-web")
        let extract = try await evalJSON(web, set.extract)
        let cands = extract["candidates"] as? [String] ?? []
        XCTAssertEqual(cands.last, "GPT330-OK", "\(extract)")
        XCTAssertFalse(cands.contains("用户问题330"))
        XCTAssertGreaterThanOrEqual(extract["rows"] as? Int ?? 0, 1)
        XCTAssertGreaterThanOrEqual(extract["users"] as? Int ?? 0, 1)
    }

    /// 330r2 负向：所有回退级角色过滤。only user markdown、
    /// main .markdown 无可确认 assistant 容器时零候选，绝不把
    /// 用户消息当回复；宽泛 spec.replies 也不选 user。
    @MainActor
    func testGPTExtractFallbackNeverPicksUser() async throws {
        let composer = "<div id=\"prompt-textarea\" contenteditable=\"true\" style=\"width:300px;height:60px\"></div>"
        // 只有 user turn（含 .markdown 气泡）：零候选。
        let onlyUser = "<html><body><main>"
            + "<section data-testid=\"conversation-turn-0\"><div data-turn=\"user\"><div class=\"user-message-bubble-color markdown\"><p>只有用户330</p></div></div></section>"
            + "</main>" + composer + "</body></html>"
        let web = try await loadedWebView(onlyUser)
        var extract = try await evalJSON(web, WebSeatScriptLibrary.builtinSet(driverId: "gpt-web").extract)
        XCTAssertEqual((extract["candidates"] as? [String] ?? []).count, 0, "\(extract)")
        // main .markdown 无角色容器 + user 气泡：最后一层零候选。
        let noRole = "<html><body><main>"
            + "<div class=\"user-message-bubble-color markdown\"><p>用户气泡330</p></div>"
            + "<div class=\"markdown prose\"><p>无角色正文330</p></div>"
            + "</main>" + composer + "</body></html>"
        try await load(noRole, into: web)
        extract = try await evalJSON(web, WebSeatScriptLibrary.builtinSet(driverId: "gpt-web").extract)
        XCTAssertEqual((extract["candidates"] as? [String] ?? []).count, 0, "\(extract)")
        // muse 宽泛 replies（[class*=markdown]）：user 被过滤，
        // assistant 正文保留。
        let broad = "<html><body><main>"
            + "<div data-message-author-role=\"user\"><div class=\"markdown\"><p>宽泛用户330</p></div></div>"
            + "<div data-turn=\"assistant\"><div class=\"markdown\"><p>宽泛回复330</p></div></div>"
            + "</main>" + composer + "</body></html>"
        try await load(broad, into: web)
        extract = try await evalJSON(web, WebSeatScriptLibrary.builtinSet(driverId: "muse-web").extract)
        let cands = extract["candidates"] as? [String] ?? []
        XCTAssertEqual(cands.last, "宽泛回复330", "\(extract)")
        XCTAssertFalse(cands.contains("宽泛用户330"))
    }

    /// 330r3 正面证据：replies 级无 assistant 容器、conversation-turn
    /// 无 assistant 标记/标签时零候选。
    @MainActor
    func testGPTExtractFallbackNeedsPositiveAssistantEvidence() async throws {
        let composer = "<div id=\"prompt-textarea\" contenteditable=\"true\" style=\"width:300px;height:60px\"></div>"
        let plain = "<html><body><main><div class=\"markdown\"><p>无证据330</p></div></main>" + composer + "</body></html>"
        let web = try await loadedWebView(plain)
        var extract = try await evalJSON(web, WebSeatScriptLibrary.builtinSet(driverId: "muse-web").extract)
        XCTAssertEqual((extract["candidates"] as? [String] ?? []).count, 0, "\(extract)")
        let noLabel = "<html><body><main>"
            + "<section data-testid=\"conversation-turn-0\"><div class=\"markdown prose\"><p>无标签330</p></div></section>"
            + "</main>" + composer + "</body></html>"
        try await load(noLabel, into: web)
        extract = try await evalJSON(web, WebSeatScriptLibrary.builtinSet(driverId: "gpt-web").extract)
        XCTAssertEqual((extract["candidates"] as? [String] ?? []).count, 0, "\(extract)")
        // Claude 条件1：只有 "You said:" sr-only 标题 + .markdown，
        // 无 data-turn/role 属性，绝不能误判 assistant，零候选。
        let youSaid = "<html><body><main>"
            + "<section data-testid=\"conversation-turn-0\"><h6 class=\"sr-only\">You said:</h6><div class=\"markdown prose\"><p>用户原话330</p></div></section>"
            + "</main>" + composer + "</body></html>"
        try await load(youSaid, into: web)
        extract = try await evalJSON(web, WebSeatScriptLibrary.builtinSet(driverId: "gpt-web").extract)
        XCTAssertEqual((extract["candidates"] as? [String] ?? []).count, 0, "\(extract)")
    }

    /// 330r5 真机 DOM 夹具：conversation-turn 嵌套、user 气泡、
    /// sr-only 标签、markdown prose、toolbar，与小米12 实页同构。
    @MainActor
    func testGPTExtractRealDeviceDOMFixture() async throws {
        let html = """
        <html><body><main><div class="flex flex-col">
        <section data-testid="conversation-turn-0"><div class="group"><div data-turn="user"><div class="user-message-bubble-color"><div class="whitespace-pre-wrap">真机问题330</div></div></div></div></section>
        <section data-testid="conversation-turn-1"><div class="group"><span class="sr-only">ChatGPT 说：</span><div class="markdown prose dark:prose-invert"><p>真机回复330</p></div><div role="toolbar"><button aria-label="复制">复制</button></div></div></section>
        </div></main>
        <form><div id="prompt-textarea" contenteditable="true" style="width:300px;height:60px"></div></form>
        </body></html>
        """
        let web = try await loadedWebView(html)
        let extract = try await evalJSON(web, WebSeatScriptLibrary.builtinSet(driverId: "gpt-web").extract)
        let cands = extract["candidates"] as? [String] ?? []
        XCTAssertEqual(cands.last, "真机回复330", "\(extract)")
        XCTAssertFalse(cands.contains("真机问题330"))
        XCTAssertGreaterThanOrEqual(extract["users"] as? Int ?? 0, 1)
        XCTAssertGreaterThanOrEqual(extract["rows"] as? Int ?? 0, 1)
        XCTAssertFalse((extract["level"] as? String ?? "").isEmpty, "\(extract)")
        XCTAssertNotNil(extract["anchors"] as? [String: Any], "\(extract)")
    }

    /// 330r6 JS 漏项夹具：sr-only 英文标签、data-role 容器。
    @MainActor
    func testGPTExtractSrOnlyEnglishAndDataRole() async throws {
        let composer = "<div id=\"prompt-textarea\" contenteditable=\"true\" style=\"width:300px;height:60px\"></div>"
        let en = "<html><body><main>"
            + "<section data-testid=\"conversation-turn-0\"><div data-turn=\"user\"><div class=\"whitespace-pre-wrap\">EN question</div></div></section>"
            + "<section data-testid=\"conversation-turn-1\"><span class=\"sr-only\">ChatGPT said:</span><div class=\"markdown prose\"><p>EN reply330</p></div></section>"
            + "</main>" + composer + "</body></html>"
        let web = try await loadedWebView(en)
        var extract = try await evalJSON(web, WebSeatScriptLibrary.builtinSet(driverId: "gpt-web").extract)
        XCTAssertEqual((extract["candidates"] as? [String])?.last, "EN reply330", "\(extract)")
        let role = "<html><body><main><div data-role=\"assistant\"><div class=\"markdown\"><p>role reply330</p></div></div></main>" + composer + "</body></html>"
        try await load(role, into: web)
        extract = try await evalJSON(web, WebSeatScriptLibrary.builtinSet(driverId: "gpt-web").extract)
        XCTAssertEqual((extract["candidates"] as? [String])?.last, "role reply330", "\(extract)")
    }


    /// 331 sr 分段：真机 turns/dataTurn/mainMd 全 0、srOnly=5。
    /// 按文档顺序以 sr-only 标题分段，8 夹具行为测试。
    @MainActor
    func testGPTExtractSrSegments() async throws {
        let composer = "<form><div id=\"prompt-textarea\" contenteditable=\"true\"></div></form>"
        func page(_ body: String) -> String { "<html><body><main>" + body + "</main>" + composer + "</body></html>" }
        let set = WebSeatScriptLibrary.builtinSet(driverId: "gpt-web")
        // 1 平铺兄弟节点
        let web = try await loadedWebView(page("<h5 class=\"sr-only\">You said:</h5><p>用户原话331</p><h6 class=\"sr-only\">ChatGPT said:</h6><p>回复331</p>"))
        var ex = try await evalJSON(web, set.extract)
        XCTAssertEqual(ex["candidates"] as? [String], ["回复331"], "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "sr")
        XCTAssertEqual(ex["rows"] as? Int, 1); XCTAssertEqual(ex["users"] as? Int, 1)
        let anchors = ex["anchors"] as? [String: Any]
        XCTAssertEqual(anchors?["srAsst"] as? Int, 1); XCTAssertEqual(anchors?["srUser"] as? Int, 1)
        XCTAssertEqual((anchors?["segLens"] as? [Int])?.count, 2)
        // 2 两轮
        try await load(page("<h5 class=\"sr-only\">You said:</h5><p>问一</p><h6 class=\"sr-only\">ChatGPT said:</h6><p>答一</p><h5 class=\"sr-only\">You said:</h5><p>问二</p><h6 class=\"sr-only\">ChatGPT said:</h6><p>答二</p>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual(ex["candidates"] as? [String], ["答一", "答二"], "\(ex)")
        XCTAssertEqual(ex["rows"] as? Int, 2); XCTAssertEqual(ex["users"] as? Int, 2)
        // 3 标题嵌套包装层、正文在外
        try await load(page("<div><div><h6 class=\"sr-only\">ChatGPT said:</h6></div></div><p>嵌套回复331</p>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual(ex["candidates"] as? [String], ["嵌套回复331"], "\(ex)")
        // 4 sr-only 噪声
        try await load(page("<span class=\"sr-only\">Skip to content</span><span class=\"sr-only\">Chat history</span><p>噪声正文</p>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual((ex["candidates"] as? [String] ?? []).count, 0, "\(ex)")
        // 5 只有 You said
        try await load(page("<h5 class=\"sr-only\">You said:</h5><p>只有用户331</p>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual((ex["candidates"] as? [String] ?? []).count, 0, "\(ex)")
        // 6 用户正文含 ChatGPT said 不在 sr-only
        try await load(page("<h5 class=\"sr-only\">You said:</h5><p>ChatGPT said hello</p>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual((ex["candidates"] as? [String] ?? []).count, 0, "\(ex)")
        // 7 回复后 form 文字不进入
        try await load(page("<h6 class=\"sr-only\">ChatGPT said:</h6><p>正文331</p><form><p>表单文字331</p></form>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual(ex["candidates"] as? [String], ["正文331"], "\(ex)")
        // 8 assistant 标题后正文空：候选 0 但 rows +1
        try await load(page("<h5 class=\"sr-only\">You said:</h5><p>问331</p><h6 class=\"sr-only\">ChatGPT said:</h6>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual((ex["candidates"] as? [String] ?? []).count, 0, "\(ex)")
        XCTAssertEqual(ex["rows"] as? Int, 1)
        // 9 页脚免责声明不进入回复
        try await load(page("<h6 class=\"sr-only\">ChatGPT said:</h6><p>回复331</p><div><p>ChatGPT 也可能会犯错，请核查重要信息。</p></div>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual(ex["candidates"] as? [String], ["回复331"], "\(ex)")
        // 10 锚点在 main 外：根回退 body
        try await load("<html><body><main><p>无关</p></main><h5 class=\"sr-only\">You said:</h5><p>问外</p><h6 class=\"sr-only\">ChatGPT said:</h6><p>答外331</p>" + composer + "</body></html>", into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual(ex["candidates"] as? [String], ["答外331"], "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "sr")
    }

    /// 332 Claude channel spec: rows first (assistant-message /
    /// standard-markdown, thinking-tool outside the markdown
    /// block excluded), sr segmentation as last level, and
    /// negative fixtures never guess (zero candidates, none).
    /// Fixtures are guessed shapes labelled as such; they are
    /// not real-device acceptance (probe anchors NOT_RUN).
    /// CI retrigger: prior run wedged in the simulator with
    /// no test output for 180s (rc=124), no case failure.
    /// RowText scope fix (332): rerun iOS lines on final SHA.
    @MainActor
    func testClaudeExtractRowsSrAndNegatives() async throws {
        let composer = "<form><div contenteditable=\"true\"></div></form>"
        func page(_ body: String) -> String { "<html><body><main>" + body + "</main>" + composer + "</body></html>" }
        let set = SiteSeatScripts.scriptSet(providerId: "claude")
        // 1 rows: user row excluded, thinking/tool + footer
        // outside standard-markdown excluded.
        let web = try await loadedWebView(page(
            "<div data-testid=\"user-message\"><p>用户原话332</p></div>"
            + "<div data-testid=\"assistant-message\"><div>Thinking332</div>"
            + "<div class=\"standard-markdown\"><p>Claude回复332</p></div>"
            + "<div role=\"toolbar\"><button>Copy</button></div></div>"
            + "<footer><p>页脚332</p></footer>"))
        var ex = try await evalJSON(web, set.extract)
        XCTAssertEqual(ex["candidates"] as? [String], ["Claude回复332"], "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "rows")
        XCTAssertEqual(ex["rows"] as? Int, 1); XCTAssertEqual(ex["users"] as? Int, 1)
        // 2 sr segmentation: You said / Claude said.
        try await load(page("<h5 class=\"sr-only\">You said:</h5><p>问332</p>"
            + "<h6 class=\"sr-only\">Claude said:</h6><p>sr回复332</p>"
            + "<p>Claude 也可能会犯错，请核查重要信息。</p>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual(ex["candidates"] as? [String], ["sr回复332"], "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "sr")
        let anchors = ex["anchors"] as? [String: Any]
        XCTAssertEqual(anchors?["srAsst"] as? Int, 1)
        XCTAssertEqual(anchors?["srUser"] as? Int, 1)
        // 3 negative: only You said -> zero, none.
        try await load(page("<h5 class=\"sr-only\">You said:</h5><p>只有用户332</p>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual((ex["candidates"] as? [String] ?? []).count, 0, "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "none")
        // 4 negative: history/noise sr-only + main paragraphs.
        try await load(page("<span class=\"sr-only\">Chat history</span>"
            + "<span class=\"sr-only\">Skip to content</span><p>历史噪声332</p>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual((ex["candidates"] as? [String] ?? []).count, 0, "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "none")
        // 5 negative: assistant anchor, empty body -> zero
        // candidates but rows counts the anchor.
        try await load(page("<h5 class=\"sr-only\">You said:</h5><p>问332</p>"
            + "<h6 class=\"sr-only\">Claude said:</h6>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual((ex["candidates"] as? [String] ?? []).count, 0, "\(ex)")
        XCTAssertEqual(ex["rows"] as? Int, 1)
        // 6 negative: user text mentioning Claude said outside
        // sr-only is not assistant evidence.
        try await load(page("<div data-testid=\"user-message\"><p>Claude said hello332</p></div>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual((ex["candidates"] as? [String] ?? []).count, 0, "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "none")
        // 7 P1-1 negative: empty standard-markdown + Thinking/
        // tool text in the row -> strict body extraction returns
        // empty, never TreeWalker-sweeps the row.
        try await load(page(
            "<div data-testid=\"user-message\"><p>用户原话332</p></div>"
            + "<div data-testid=\"assistant-message\"><div class=\"thinking\">Thinking332</div>"
            + "<div class=\"standard-markdown\"></div>"
            + "<div class=\"tool-use\">ToolUse332</div></div>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual((ex["candidates"] as? [String] ?? []).count, 0, "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "none")
        XCTAssertEqual(ex["rows"] as? Int, 1)
        XCTAssertEqual(ex["users"] as? Int, 1)
        // 8 P1-1 negative: missing standard-markdown + Thinking/
        // tool text in the row -> zero candidates, none.
        try await load(page(
            "<div data-testid=\"user-message\"><p>用户原话332</p></div>"
            + "<div data-testid=\"assistant-message\"><div class=\"thinking\">Thinking332</div>"
            + "<div class=\"tool-use\">ToolUse332</div></div>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual((ex["candidates"] as? [String] ?? []).count, 0, "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "none")
        XCTAssertEqual(ex["rows"] as? Int, 1)
        XCTAssertEqual(ex["users"] as? Int, 1)
        // 9 P1-1 negative: empty body + Thinking + sr anchor ->
        // sr segmentation must not rescue non-body text when an
        // assistant row exists.
        try await load(page(
            "<h6 class=\"sr-only\">Claude said:</h6>"
            + "<div data-testid=\"assistant-message\"><div class=\"thinking\">Thinking332</div>"
            + "<div class=\"standard-markdown\"></div></div>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual((ex["candidates"] as? [String] ?? []).count, 0, "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "none")
        XCTAssertEqual(ex["rows"] as? Int, 1)
        let anchors9 = ex["anchors"] as? [String: Any]
        XCTAssertEqual(anchors9?["srAsst"] as? Int, 1)
        XCTAssertEqual(anchors9?["srUser"] as? Int, 0)
        // 10 row-visible fallback (349): no markdown body,
        // plain reply counts; thinking/tool/button excluded.
        try await load(page(
            "<div data-testid=\"user-message\"><p>用户原话349</p></div>"
            + "<div data-testid=\"assistant-message\"><div class=\"thinking\">Thinking349</div>"
            + "<p>Claude可见回复349</p><div class=\"tool-use\">Tool349</div>"
            + "<button>Copy349</button></div>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual(ex["candidates"] as? [String], ["Claude可见回复349"], "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "rows")
        XCTAssertNotNil(ex["diag"] as? [String: Any], "\(ex)")
    }

    /// 332 Gemini sr anchor: Spec has no users/rows yet
    /// (real-device probe pending duty switch, guessed
    /// fixtures are not acceptance). Replies-empty must reach
    /// sr level with positive Gemini evidence; You-said-only
    /// and no-evidence pages stay zero candidates / none.
    @MainActor
    func testGeminiExtractSrAnchorWithoutRowsSpec() async throws {
        let composer = "<form><rich-textarea><div class=\"ql-editor\" contenteditable=\"true\"></div></rich-textarea></form>"
        func page(_ body: String) -> String { "<html><body><main>" + body + "</main>" + composer + "</body></html>" }
        let set = WebSeatScriptLibrary.builtinSet(driverId: "gemini-web")
        let web = try await loadedWebView(page("<h5 class=\"sr-only\">You said:</h5><p>Gemini用户问题332</p><h6 class=\"sr-only\">Gemini said:</h6><p>Gemini回复332</p>"))
        var ex = try await evalJSON(web, set.extract)
        XCTAssertEqual(ex["candidates"] as? [String], ["Gemini回复332"], "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "sr")
        XCTAssertEqual(ex["users"] as? Int, 1)
        XCTAssertEqual(ex["rows"] as? Int, 1)
        XCTAssertNotNil(ex["path"] as? String, "\(ex)")
        let anchors = ex["anchors"] as? [String: Any]
        XCTAssertEqual(anchors?["srAsst"] as? Int, 1)
        XCTAssertEqual(anchors?["srUser"] as? Int, 1)
        // Negative: only You said -> zero, never user as reply.
        try await load(page("<h5 class=\"sr-only\">You said:</h5><p>只有用户332</p>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual((ex["candidates"] as? [String] ?? []).count, 0, "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "none")
        // Negative: no role evidence at all -> zero / none.
        try await load(page("<div class=\"markdown\"><p>无证据332</p></div>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual((ex["candidates"] as? [String] ?? []).count, 0, "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "none")
        // Replies level still wins when model-response present.
        try await load(page("<model-response><message-content><p>模型回复332</p></message-content></model-response>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual(ex["candidates"] as? [String], ["模型回复332"], "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "rows")
        // 332r2: replies wins over sr anchors when both present.
        try await load(page("<h5 class=\"sr-only\">You said:</h5><p>问332</p><h6 class=\"sr-only\">Gemini said:</h6><p>sr回复不应胜出</p><model-response><message-content><p>模型回复优先332</p></message-content></model-response>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual(ex["candidates"] as? [String], ["模型回复优先332"], "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "rows")
        XCTAssertEqual(ex["users"] as? Int, 1)
        // 332r2: consecutive sr turns, users/rows/anchors = 2.
        try await load(page("<h5 class=\"sr-only\">You said:</h5><p>问一332</p><h6 class=\"sr-only\">Gemini said:</h6><p>答一332</p><h5 class=\"sr-only\">You said:</h5><p>问二332</p><h6 class=\"sr-only\">Gemini said:</h6><p>答二332</p>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual(ex["candidates"] as? [String], ["答一332", "答二332"], "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "sr")
        XCTAssertEqual(ex["users"] as? Int, 2)
        XCTAssertEqual(ex["rows"] as? Int, 2)
        let anchors2 = ex["anchors"] as? [String: Any]
        XCTAssertEqual(anchors2?["srAsst"] as? Int, 2)
        XCTAssertEqual(anchors2?["srUser"] as? Int, 2)
        // 349: user-query/model-response rows counted.
        try await load(page("<user-query><p>Gemini问题349</p></user-query><model-response><message-content><p>Gemini回复349</p></message-content></model-response>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual(ex["candidates"] as? [String], ["Gemini回复349"], "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "rows")
        XCTAssertEqual(ex["users"] as? Int, 1)
        XCTAssertEqual(ex["rows"] as? Int, 1)
        // 332r2 negative: sr-only noise is not role evidence.
        try await load(page("<span class=\"sr-only\">Skip to content</span><span class=\"sr-only\">Chat history</span><p>噪声正文332</p>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual((ex["candidates"] as? [String] ?? []).count, 0, "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "none")
        let anchors3 = ex["anchors"] as? [String: Any]
        XCTAssertEqual(anchors3?["srAsst"] as? Int, 0)
        XCTAssertEqual(anchors3?["srUser"] as? Int, 0)
        XCTAssertEqual(ex["users"] as? Int, 0)
        XCTAssertEqual(ex["rows"] as? Int, 0)
    }


    /// 332r4 other no-rows provider regression (Grok): guard
    /// removal must reach sr there too; You-said-only stays
    /// zero / none and users fall back to the sr user anchor.
    @MainActor
    func testGrokExtractSrAnchorWithoutRowsSpec() async throws {
        let composer = "<form><div class=\"ProseMirror\" contenteditable=\"true\"></div></form>"
        func page(_ body: String) -> String { "<html><body><main>" + body + "</main>" + composer + "</body></html>" }
        let set = WebSeatScriptLibrary.builtinSet(driverId: "grok-web")
        XCTAssertFalse(set.extract.contains("if (!wcRowsSel) return out"))
        XCTAssertFalse(set.extract.contains("n > 0 || !wcRowsSel"))
        let web = try await loadedWebView(page("<h5 class=\"sr-only\">You said:</h5><p>Grok用户问题332</p><h6 class=\"sr-only\">Grok said:</h6><p>Grok回复332</p>"))
        var ex = try await evalJSON(web, set.extract)
        XCTAssertEqual(ex["candidates"] as? [String], ["Grok回复332"], "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "sr")
        XCTAssertEqual(ex["users"] as? Int, 1)
        XCTAssertEqual(ex["rows"] as? Int, 1)
        try await load(page("<h5 class=\"sr-only\">You said:</h5><p>只有Grok用户332</p>"), into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual((ex["candidates"] as? [String] ?? []).count, 0, "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "none")
        XCTAssertEqual(ex["users"] as? Int, 1)
        XCTAssertEqual(ex["rows"] as? Int, 0)
    }

    /// f9143f50 B2/B3: Doubao extract in a real DOM (not
    /// string assertions). Missing/empty message_text_content
    /// must yield zero candidates (never thinking/tool/
    /// markdown fallback); send_message is not a users guess
    /// (users only via data-turn/SR fallback), and user/
    /// history/footer markdown outside the receive row is
    /// never a candidate.
    @MainActor
    func testDoubaoExtractStrictInRealDOM() async throws {
        let set = SiteSeatScripts.scriptSet(providerId: "doubao")
        func page(_ body: String) -> String {
            "<html><body>" + body + "</body></html>"
        }
        let web = try await loadedWebView(page(""))
        // 1 receive row without text node: thinking/tool only.
        try await load(page(
            "<div data-turn='user'><p>用户问题</p></div>"
            + "<div data-testid='receive_message'>"
            + "<div class='markdown'>思考与工具文本</div></div>"
            + "<footer><div class='markdown'>页脚文本</div></footer>"),
            into: web)
        var ex = try await evalJSON(web, set.extract)
        XCTAssertEqual((ex["candidates"] as? [String] ?? []).count, 0, "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "none", "\(ex)")
        // users=1 via data-turn fallback (B3 wcUsers).
        XCTAssertEqual(ex["users"] as? Int, 1, "\(ex)")
        XCTAssertEqual(ex["rows"] as? Int, 1, "\(ex)")
        XCTAssertEqual(ex["stop"] as? Bool, false, "\(ex)")
        // 2 text node present but empty: still zero candidates.
        try await load(page(
            "<div data-testid='receive_message'>"
            + "<div data-testid='message_content'>"
            + "<div data-testid='message_text_content'></div></div>"
            + "<div class='markdown'>工具文本</div></div>"),
            into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual((ex["candidates"] as? [String] ?? []).count, 0, "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "none", "\(ex)")
        // 3 positive row + send row + visible stop control.
        try await load(page(
            "<div data-testid='send_message'><p>用户问题</p></div>"
            + "<div data-testid='union_message'>"
            + "<div data-testid='receive_message'>"
            + "<div data-testid='message_content'>"
            + "<div data-testid='message_text_content'>豆包回复正文</div>"
            + "</div></div></div>"
            + "<div class='markdown'>历史与页脚文本</div>"
            + "<button aria-label='停止生成' "
            + "style='width:80px;height:32px'>停止</button>"),
            into: web)
        ex = try await evalJSON(web, set.extract)
        XCTAssertEqual(ex["candidates"] as? [String], ["豆包回复正文"], "\(ex)")
        XCTAssertEqual(ex["level"] as? String, "rows", "\(ex)")
        // B3: send_message row present but not counted.
        XCTAssertEqual(ex["users"] as? Int, 0, "\(ex)")
        XCTAssertEqual(ex["rows"] as? Int, 1, "\(ex)")
        XCTAssertEqual(ex["stop"] as? Bool, true, "\(ex)")
    }

    /// 355 (mirror Android): Doubao confirm normalized
    /// emptiness (placeholder / zero-width), draft stays
    /// non-empty with zero-size stop (generating is
    /// diagnostics only), zero-size stop counts in
    /// extract with emptyPolls 75; Grok negative.
    @MainActor
    func testDoubaoConfirmNormalizedEmptyRealDOM() async throws {
        let doubao = SiteSeatScripts.scriptSet(providerId: "doubao")
        let web = try await loadedWebView(
            "<html><body>"
            + "<div class='ProseMirror' contenteditable='true' "
            + "data-placeholder='发消息或按住说话' "
            + "style='width:0;height:0'>发消息或按住说话</div>"
            + "</body></html>")
        var cf = try await evalJSON(web, doubao.confirm)
        XCTAssertEqual(cf["composerPresent"] as? Bool, true, "\(cf)")
        XCTAssertEqual(cf["composerEmpty"] as? Bool, true, "\(cf)")
        XCTAssertEqual(cf["generating"] as? Bool, false, "\(cf)")
        try await load(
            "<html><body>"
            + "<div class='ProseMirror' contenteditable='true' "
            + "data-placeholder='发消息或按住说话' "
            + "style='width:0;height:0'>未发草稿</div>"
            + "<button aria-label='停止生成' "
            + "style='width:0;height:0;padding:0;border:0'></button>"
            + "</body></html>", into: web)
        cf = try await evalJSON(web, doubao.confirm)
        XCTAssertEqual(cf["composerEmpty"] as? Bool, false, "\(cf)")
        XCTAssertEqual(cf["generating"] as? Bool, true, "\(cf)")
        try await load(
            "<html><body>"
            + "<div data-testid='receive_message'>"
            + "<div data-testid='message_text_content'>豆包回复正文</div>"
            + "</div>"
            + "<button aria-label='停止生成' "
            + "style='width:0;height:0;padding:0;border:0'></button>"
            + "</body></html>", into: web)
        let ex = try await evalJSON(web, doubao.extract)
        XCTAssertEqual(ex["candidates"] as? [String],
                       ["豆包回复正文"], "\(ex)")
        XCTAssertEqual(ex["stop"] as? Bool, true, "\(ex)")
        XCTAssertEqual(ex["emptyPolls"] as? Int, 75, "\(ex)")
        let grok = SiteSeatScripts.scriptSet(providerId: "grok")
        try await load(
            "<html><body>"
            + "<div class='ProseMirror' contenteditable='true' "
            + "data-placeholder='Ask anything'>Ask anything</div>"
            + "</body></html>", into: web)
        cf = try await evalJSON(web, grok.confirm)
        XCTAssertEqual(cf["composerEmpty"] as? Bool, false, "\(cf)")
        XCTAssertNil(cf["generating"], "\(cf)")
    }

    /// 344 GPT opt-in in a real DOM: zero-size stop plus the
    /// sr generating status count as generating with no
    /// assistant row yet; 356 Grok zero-size stop also
    /// counts (DOM-only), emptyPolls stays 20.
    @MainActor
    func testGptGeneratingOptInRealDOMAndGrokNegative() async throws {
        let gpt = SiteSeatScripts.scriptSet(providerId: "gpt")
        let web = try await loadedWebView(
            "<html><body>"
            + "<div data-message-author-role='user'><p>问题</p></div>"
            + "<div class='sr-only'>ChatGPT 正在回应</div>"
            + "<button data-testid='stop-button' "
            + "style='width:0;height:0;padding:0;border:0'></button>"
            + "</body></html>")
        var ex = try await evalJSON(web, gpt.extract)
        XCTAssertEqual((ex["candidates"] as? [String] ?? []).count, 0, "\(ex)")
        XCTAssertEqual(ex["stop"] as? Bool, true, "\(ex)")
        XCTAssertEqual(ex["emptyPolls"] as? Int, 150, "\(ex)")
        let grok = SiteSeatScripts.scriptSet(providerId: "grok")
        try await load(
            "<html><body>"
            + "<div class='sr-only'>ChatGPT 正在回应</div>"
            + "<button aria-label='Stop' "
            + "style='width:0;height:0;padding:0;border:0'></button>"
            + "</body></html>", into: web)
        ex = try await evalJSON(web, grok.extract)
        XCTAssertEqual(ex["stop"] as? Bool, true, "\(ex)")
        XCTAssertEqual(ex["emptyPolls"] as? Int, 20, "\(ex)")
    }


    /// 346 screen-off: Doubao/Gemini send+confirm accept
    /// zero-size controls; 356 Grok zero-size also works.
    /// Gemini send resyncs Quill + host change; Enter is the
    /// keydown/keypress/keyup triple with keyCode 13.
    @MainActor
    func testScreenOffSendAnyConfirmAnyAndGeminiResync() async throws {
        let doubao = SiteSeatScripts.scriptSet(providerId: "doubao")
        let gemini = SiteSeatScripts.scriptSet(providerId: "gemini")
        let grok = SiteSeatScripts.scriptSet(providerId: "grok")
        for set in [doubao, gemini] {
            XCTAssertTrue(set.send.contains("for (var i = 0; i < sels.length"), set.send)
            XCTAssertTrue(set.confirm.contains(
                "const ce = wcComposer() || wcAnyComposer();"))
        }
        XCTAssertTrue(gemini.send.contains("wcGeminiResync(ce)"))
        XCTAssertTrue(gemini.send.contains("wcFindQuill"))
        XCTAssertTrue(gemini.sendEnter.contains("wcGeminiResync(ce)"))
        XCTAssertFalse(grok.send.contains("__quill"))
        for provider in ["gpt", "doubao", "grok"] {
            let other = SiteSeatScripts.scriptSet(providerId: provider)
            XCTAssertFalse(other.send.contains("__quill"), provider)
            XCTAssertFalse(other.sendEnter.contains("__quill"), provider)
            XCTAssertFalse(other.insertTemplate.contains("__quill"), provider)
            XCTAssertFalse(other.send.contains("wcGeminiResync"), provider)
        }
        XCTAssertTrue(gemini.insertTemplate.contains("wcFindQuill"))
        XCTAssertTrue(gemini.send.contains("closest('rich-textarea')"))
        XCTAssertTrue(gemini.send.contains("new Event('change'"))
        XCTAssertTrue(gemini.sendEnter.contains("'keypress'"))
        XCTAssertTrue(gemini.sendEnter.contains("'keyup'"))
        XCTAssertTrue(gemini.sendEnter.contains(
            "Object.defineProperty(ev, 'keyCode', {value: 13})"))
        XCTAssertFalse(grok.send.contains("for (var i = 0; i < sels.length"))
        XCTAssertFalse(grok.confirm.contains("|| wcAnyComposer()"))
        XCTAssertFalse(grok.sendEnter.contains("keypress"))

        // Doubao zero-size composer + send button.
        let web = try await loadedWebView(
            "<html><body>"
            + "<div class='ProseMirror' contenteditable='true' "
            + "style='width:0;height:0'>豆包草稿</div>"
            + "<button class='bg-dbx-fill-highlight' "
            + "style='width:0;height:0;padding:0;border:0'></button>"
            + "<script>document.querySelector('button')"
            + ".addEventListener('click',()=>{window.__sent='dbx';});"
            + "</script></body></html>")
        var cf = try await evalJSON(web, doubao.confirm)
        XCTAssertEqual(cf["composerPresent"] as? Bool, true, "\(cf)")
        XCTAssertEqual(cf["composerEmpty"] as? Bool, false, "\(cf)")
        var raw = try await web.evaluateJavaScript(doubao.send) as? String
        XCTAssertEqual(raw, "clicked")
        raw = try await web.evaluateJavaScript("window.__sent") as? String
        XCTAssertEqual(raw, "dbx")

        // Gemini zero-size Quill composer: stale model resyncs,
        // host sees change, zero-size send still clicks.
        try await load(
            "<html><body><rich-textarea>"
            + "<div class='ql-editor' contenteditable='true' "
            + "style='width:0;height:0'><p>Gemini草稿</p></div>"
            + "</rich-textarea>"
            + "<button aria-label='Send message' "
            + "style='width:0;height:0;padding:0;border:0'></button>"
            + "<script>"
            + "const ce=document.querySelector('.ql-editor');"
            + "const host=document.querySelector('rich-textarea');"
            + "ce.__quill={getText:()=>'stale\\n',"
            + "setText:(t,src)=>{window.__quillSet=t+'|'+src;}};"
            + "host.addEventListener('change',"
            + "()=>{window.__hostChange='yes';});"
            + "document.querySelector('button').addEventListener("
            + "'click',()=>{window.__sent='gem';});"
            + "window.__keys=[];"
            + "['keydown','keypress','keyup'].forEach(t=>"
            + "ce.addEventListener(t,e=>window.__keys.push("
            + "t+':'+e.key+':'+e.keyCode+':'+e.which)));"
            + "</script></body></html>", into: web)
        cf = try await evalJSON(web, gemini.confirmFor(question: "Gemini草稿"))
        XCTAssertEqual(cf["composerPresent"] as? Bool, true, "\(cf)")
        XCTAssertEqual(cf["composerEmpty"] as? Bool, false, "\(cf)")
        var sendDiag = try await evalJSON(web, gemini.sendEnter)
        XCTAssertEqual(sendDiag["r"] as? String, "enter", "\(sendDiag)")
        XCTAssertEqual(sendDiag["quill_reachable_before"] as? Bool, true)
        XCTAssertEqual(sendDiag["set_text_called"] as? Bool, true)
        raw = try await web.evaluateJavaScript(
            "window.__keys.join(',')") as? String
        XCTAssertEqual(
            raw,
            "keydown:Enter:13:13,keypress:Enter:13:13,keyup:Enter:13:13")
        _ = try await web.evaluateJavaScript(
            "window.__wcGeminiSubmit = null")
        sendDiag = try await evalJSON(web, gemini.send)
        XCTAssertEqual(sendDiag["r"] as? String, "no-send-btn", "\(sendDiag)")
        XCTAssertEqual(sendDiag["quill_reachable_after"] as? Bool, true)
        XCTAssertEqual(sendDiag["set_text_ok"] as? Bool, true)
        raw = try await web.evaluateJavaScript(
            "window.__quillSet") as? String
        XCTAssertEqual(raw, "Gemini草稿\n|user")
        raw = try await web.evaluateJavaScript(
            "window.__hostChange") as? String
        XCTAssertEqual(raw, "yes")
        raw = try await web.evaluateJavaScript("window.__sent") as? String
        XCTAssertEqual(raw, "gem")

        // 356: Grok zero-size send/composer count (DOM-only).
        try await load(
            "<html><body>"
            + "<div class='ProseMirror' contenteditable='true' "
            + "style='width:0;height:0'>grok草稿</div>"
            + "<button aria-label='Submit' "
            + "style='width:0;height:0;padding:0;border:0'></button>"
            + "</body></html>", into: web)
        cf = try await evalJSON(web, grok.confirm)
        XCTAssertEqual(cf["composerPresent"] as? Bool, true, "\(cf)")
        raw = try await web.evaluateJavaScript(grok.send) as? String
        XCTAssertEqual(raw, "clicked")
    }

    /// GPT reverted to the 345 shape (347 widening broke
    /// the short screen-off probe): 347-only stop/sr words
    /// must not count as generating, threshold 150, no
    /// anchors diagnostics.
    @MainActor
    func testGptRevertedTo345StopGeneratingAndAnchors() async throws {
        let gpt = SiteSeatScripts.scriptSet(providerId: "gpt")
        for marker in [
            "停止流式传输", "Stop streaming", "停止回答",
            "正在思考", "正在回答", "流式传输", "生成中",
            "streaming", "stopRaw", "segLensRaw", "genSr",
            "ignoreAriaHidden",
        ] {
            XCTAssertFalse(gpt.extract.contains(marker), marker)
        }
        let web = try await loadedWebView(
            "<html><body><main>"
            + "<div data-message-author-role='user'><p>问题</p></div>"
            + "<div class='sr-only'>ChatGPT 正在思考</div>"
            + "<button aria-label='停止流式传输' "
            + "style='width:0;height:0;padding:0;border:0'></button>"
            + "</main></body></html>")
        let ex = try await evalJSON(web, gpt.extract)
        XCTAssertEqual(ex["stop"] as? Bool, false, "\(ex)")
        XCTAssertEqual(ex["emptyPolls"] as? Int, 150, "\(ex)")
        let anchors = ex["anchors"] as? [String: Any] ?? [:]
        XCTAssertNil(anchors["stopRaw"], "\(anchors)")
        XCTAssertNil(anchors["segLensRaw"], "\(anchors)")
        XCTAssertNil(anchors["genSr"], "\(anchors)")
    }


    /// 355 GPT risk circuit in a real DOM (mirror Android):
    /// Unusual-activity banner refuses insert/send/enter,
    /// clears the residual draft, latches after the banner
    /// disappears (no blind retry), and confirm never treats
    /// the breaker-cleared composer as sent evidence.
    @MainActor
    func testGptRiskCircuitRealDOM() async throws {
        let gpt = SiteSeatScripts.scriptSet(providerId: "gpt")
        func page(banner: String, draft: String) -> String {
            "<html><body>" + banner
                + "<div id='prompt-textarea' "
                + "contenteditable='true' "
                + "style='width:200px;height:40px'>"
                + draft + "</div>"
                + "<button data-testid='send-button' "
                + "style='width:60px;height:32px'>Send</button>"
                + "<script>window.__sent=0;window.__keys=0;"
                + "document.querySelector('button')"
                + ".addEventListener('click',"
                + "()=>{window.__sent++;});"
                + "document.getElementById('prompt-textarea')"
                + ".addEventListener('keydown',"
                + "()=>{window.__keys++;});"
                + "</script></body></html>"
        }
        let banner = "<div role='alert'>Unusual activity "
            + "has been detected. Please try again later.</div>"
        let web = try await loadedWebView(
            page(banner: banner, draft: "草稿残留"))
        var ins = try await evalJSON(
            web, gpt.insert(question: "新问题"))
        XCTAssertEqual(ins["ok"] as? Bool, false, "\(ins)")
        XCTAssertEqual(ins["err"] as? String, "risk-circuit")
        XCTAssertEqual(ins["risk"] as? Bool, true)
        XCTAssertEqual(ins["draft_cleared"] as? Bool, true)
        var raw = try await web.evaluateJavaScript(
            "document.getElementById('prompt-textarea')"
            + ".innerText.trim()") as? String
        XCTAssertEqual(raw, "")
        raw = try await web.evaluateJavaScript(gpt.send)
            as? String
        XCTAssertEqual(raw, "risk-circuit")
        raw = try await web.evaluateJavaScript(gpt.sendEnter)
            as? String
        XCTAssertEqual(raw, "risk-circuit")
        // Banner removed: page-local latch still refuses.
        _ = try await web.evaluateJavaScript(
            "document.querySelector('[role=alert]').remove();"
            + "document.getElementById('prompt-textarea')"
            + ".innerText='待发问题'; true")
        raw = try await web.evaluateJavaScript(gpt.send)
            as? String
        XCTAssertEqual(raw, "risk-circuit")
        var num = try await web.evaluateJavaScript(
            "window.__sent") as? Int
        XCTAssertEqual(num, 0)
        num = try await web.evaluateJavaScript(
            "window.__keys") as? Int
        XCTAssertEqual(num, 0)
        raw = try await web.evaluateJavaScript(
            "document.getElementById('prompt-textarea')"
            + ".innerText.trim()") as? String
        XCTAssertEqual(raw, "")
        // Confirm/probe on a fresh risk page.
        try await load(page(banner: banner, draft: ""),
                       into: web)
        let cf = try await evalJSON(web, gpt.confirm)
        XCTAssertEqual(cf["risk"] as? Bool, true, "\(cf)")
        XCTAssertEqual(cf["composerPresent"] as? Bool, true)
        XCTAssertEqual(cf["composerEmpty"] as? Bool, false)
        let probe = try await evalJSON(web, gpt.probe)
        XCTAssertEqual(probe["risk"] as? Bool, true, "\(probe)")
        // No banner: residual draft cleared before typing,
        // question replaces it instead of appending.
        try await load(page(banner: "", draft: "旧草稿残留"),
                       into: web)
        ins = try await evalJSON(
            web, gpt.insert(question: "新问题"))
        XCTAssertEqual(ins["ok"] as? Bool, true, "\(ins)")
        XCTAssertEqual(ins["exact"] as? Bool, true)
        XCTAssertEqual(ins["risk"] as? Bool, false)
        raw = try await web.evaluateJavaScript(
            "document.getElementById('prompt-textarea')"
            + ".innerText.trim()") as? String
        XCTAssertEqual(raw, "新问题")
        // Conversation text / hidden banner do not trip.
        try await load(
            "<html><body><div data-message-author-role="
            + "'assistant'><p>Unusual activity 是什么</p></div>"
            + "<div id='prompt-textarea' "
            + "contenteditable='true' "
            + "style='width:200px;height:40px'></div>"
            + "<button data-testid='send-button' "
            + "style='width:60px;height:32px'>Send</button>"
            + "</body></html>", into: web)
        ins = try await evalJSON(
            web, gpt.insert(question: "继续问"))
        XCTAssertEqual(ins["ok"] as? Bool, true, "\(ins)")
        XCTAssertEqual(ins["risk"] as? Bool, false)
        try await load(
            page(banner: "<div role='alert' hidden>"
                + "Unusual activity detected</div>",
                 draft: ""), into: web)
        ins = try await evalJSON(
            web, gpt.insert(question: "继续问"))
        XCTAssertEqual(ins["ok"] as? Bool, true, "\(ins)")
        XCTAssertEqual(ins["risk"] as? Bool, false)
    }

    /// 355 rework: banner visible but ancestor hides it
    /// (display/visibility/hidden/aria-hidden): no circuit,
    /// draft kept, normal send still clicks. Mirror Android.
    @MainActor
    func testGptHiddenAncestorBannerDoesNotTrip()
        async throws {
        let gpt = SiteSeatScripts.scriptSet(providerId: "gpt")
        func page(wrap: String) -> String {
            "<html><body>" + wrap
                + "<div id='prompt-textarea' "
                + "contenteditable='true' "
                + "style='width:200px;height:40px'>"
                + "用户草稿</div>"
                + "<button data-testid='send-button' "
                + "style='width:60px;height:32px'>Send</button>"
                + "<script>window.__sent=0;"
                + "document.querySelector('button')"
                + ".addEventListener('click',"
                + "()=>{window.__sent++;});</script>"
                + "</body></html>"
        }
        let inner = "<div role='alert'>Unusual activity "
            + "detected</div>"
        let wraps = [
            "<div style='display:none'>" + inner + "</div>",
            "<div style='visibility:hidden'>" + inner
                + "</div>",
            "<div hidden>" + inner + "</div>",
            "<div aria-hidden='true'>" + inner + "</div>",
        ]
        let web = try await loadedWebView(page(wrap: wraps[0]))
        for wrap in wraps {
            try await load(page(wrap: wrap), into: web)
            let probe = try await evalJSON(web, gpt.probe)
            XCTAssertEqual(probe["risk"] as? Bool, false,
                           "\(probe)")
            let raw = try await web.evaluateJavaScript(
                gpt.send) as? String
            XCTAssertEqual(raw, "clicked")
            let num = try await web.evaluateJavaScript(
                "window.__sent") as? Int
            XCTAssertEqual(num, 1)
            let draft = try await web.evaluateJavaScript(
                "document.getElementById('prompt-textarea')"
                + ".innerText.trim()") as? String
            XCTAssertEqual(draft, "用户草稿")
        }
    }

    /// 355 negative: risk circuit must not leak to other
    /// seats; Grok still clicks with the same banner text.
    @MainActor
    func testRiskCircuitDoesNotLeakToOtherSeats()
        async throws {
        for provider in ["grok", "gemini", "doubao", "claude"] {
            let set = SiteSeatScripts.scriptSet(
                providerId: provider)
            for script in [set.probe,
                           set.insert(question: "问题"),
                           set.send, set.sendEnter,
                           set.confirm, set.extract] {
                XCTAssertFalse(
                    script.contains("wcRisk"), provider)
                XCTAssertFalse(
                    script.contains("risk-circuit"), provider)
            }
        }
        let grok = SiteSeatScripts.scriptSet(
            providerId: "grok")
        let web = try await loadedWebView(
            "<html><body><div role='alert'>Unusual activity "
            + "has been detected.</div>"
            + "<button aria-label='Submit' "
            + "style='width:60px;height:32px'>Submit</button>"
            + "<script>document.querySelector('button')"
            + ".addEventListener('click',"
            + "()=>{window.__sent='grok';});</script>"
            + "</body></html>")
        let raw = try await web.evaluateJavaScript(grok.send)
            as? String
        XCTAssertEqual(raw, "clicked")
        let sent = try await web.evaluateJavaScript(
            "window.__sent") as? String
        XCTAssertEqual(sent, "grok")
    }

    /// 346 Gemini CONFIRM retry policy: only Gemini, only
    /// evidence-free with a present non-empty composer, max 2.
    func testGeminiConfirmRetryPolicy() {
        func retry(
            _ provider: String, confirmed: Bool = false,
            present: Bool = true, empty: Bool = false,
            attempt: Int = 0
        ) -> Bool {
            WebSeatAskPolicy.geminiConfirmRetry(
                providerId: provider, confirmed: confirmed,
                composerPresent: present, composerEmpty: empty,
                attempt: attempt,
                reliableUnsentEvidence: true)
        }
        // 354 B5: default (production) is fail-closed.
        XCTAssertFalse(WebSeatAskPolicy.geminiConfirmRetry(
            providerId: "gemini", confirmed: false,
            composerPresent: true, composerEmpty: false,
            attempt: 0))
        XCTAssertTrue(retry("gemini"))
        XCTAssertTrue(retry("gemini", attempt: 1))
        XCTAssertFalse(retry("gemini", attempt: 2))
        XCTAssertFalse(retry("doubao"))
        XCTAssertFalse(retry("gpt"))
        XCTAssertFalse(retry("gemini", confirmed: true))
        XCTAssertFalse(retry("gemini", present: false))
        XCTAssertFalse(retry("gemini", empty: true))
    }


    /// 352 Gemini confirm state machine + retry re-check
    /// (mirror Android GeminiConfirmPolicy).
    func testGeminiConfirmPolicy352() {
        func decide(
            users: Int = 0, match: Bool = false,
            generating: Bool = false, empty: Bool = false,
            exhausted: Bool = false
        ) -> GeminiConfirmPolicy.State {
            GeminiConfirmPolicy.decide(
                beforeUsers: 0, users: users, userMatch: match,
                generating: generating, composerPresent: true,
                composerEmptyNorm: empty,
                pollsExhausted: exhausted)
        }
        XCTAssertEqual(
            decide(users: 1, match: true), .sentConfirmed)
        XCTAssertEqual(decide(match: true), .sentUncertain)
        // Auxiliary signals never confirm alone.
        XCTAssertEqual(decide(generating: true), .sentUncertain)
        XCTAssertEqual(decide(empty: true), .sentUncertain)
        XCTAssertEqual(
            decide(generating: true, empty: true),
            .sentUncertain)
        XCTAssertEqual(
            decide(generating: true, exhausted: true),
            .sentUncertain)
        // 354r3 GPT B1: no reliable unsent evidence ->
        // uncertain even with draft present/users flat.
        XCTAssertEqual(decide(exhausted: true), .sentUncertain)
        XCTAssertEqual(
            GeminiConfirmPolicy.decide(
                beforeUsers: 0, users: 0, userMatch: false,
                generating: false, composerPresent: true,
                composerEmptyNorm: false,
                pollsExhausted: true,
                reliableUnsentEvidence: true),
            .submitFailed)
        XCTAssertTrue(
            GeminiConfirmPolicy.mayResend(.submitFailed))
        XCTAssertFalse(
            GeminiConfirmPolicy.mayResend(.sentUncertain))
        XCTAssertEqual(
            decide(empty: true, exhausted: true),
            .sentUncertain)
        // Retry re-check: grown users / match / generating
        // each block the resend.
        func retry(
            users: Int = 0, match: Bool = false,
            generating: Bool = false
        ) -> Bool {
            WebSeatAskPolicy.geminiConfirmRetry(
                providerId: "gemini", confirmed: false,
                composerPresent: true, composerEmpty: false,
                attempt: 0, users: users, beforeUsers: 0,
                userMatch: match, generating: generating,
                reliableUnsentEvidence: true)
        }
        XCTAssertTrue(retry())
        XCTAssertFalse(retry(users: 1))
        XCTAssertFalse(retry(match: true))
        XCTAssertFalse(retry(generating: true))
        // Script evidence is Gemini-only.
        let gemini = SiteSeatScripts.scriptSet(
            providerId: "gemini")
        XCTAssertTrue(gemini.confirm.contains("userMatch"))
        XCTAssertTrue(
            gemini.confirm.contains("__WC_QUESTION_JSON__"))
        XCTAssertTrue(
            gemini.confirm.contains(
                "slice(__WC_BEFORE_USERS__)"))
        XCTAssertTrue(
            gemini.confirm.contains(
                "ql-blank') && wcStripZw"))
        for provider in ["gpt", "doubao", "grok"] {
            let confirm = SiteSeatScripts.scriptSet(
                providerId: provider).confirm
            XCTAssertFalse(confirm.contains("userMatch"), provider)
            XCTAssertFalse(confirm.contains("__quill"), provider)
            XCTAssertFalse(
                confirm.contains("__WC_QUESTION_JSON__"), provider)
        }
    }

    /// 352 Claude login three-state (mirror Android).
    func testClaudeLoginPolicy352() {
        let hidden = ClaudeLoginPolicy.classify(
            href: "https://claude.ai/new", anyComposer: true,
            visibleComposer: false, loginForm: false,
            challenge: false, readyState: "complete",
            innerWidth: 392, innerHeight: 872)
        XCTAssertEqual(hidden.state, .loggedIn)
        XCTAssertEqual(hidden.reason, .composerHidden)
        XCTAssertFalse(hidden.strongNegative)
        let form = ClaudeLoginPolicy.classify(
            href: "https://claude.ai/new", anyComposer: false,
            visibleComposer: false, loginForm: true,
            challenge: false, readyState: "complete",
            innerWidth: 392, innerHeight: 872)
        XCTAssertEqual(form.state, .loggedOut)
        XCTAssertTrue(form.strongNegative)
        let probeNull = ClaudeLoginPolicy.classify(
            href: nil, anyComposer: false,
            visibleComposer: false, loginForm: false,
            challenge: false, readyState: "",
            innerWidth: 0, innerHeight: 0)
        XCTAssertEqual(probeNull.state, .unknown)
        XCTAssertEqual(
            ClaudeLoginPolicy.merge(
                previous: .loggedIn, next: probeNull.state,
                previousAge: .zero),
            .loggedIn)
        // GPT B2: visible login form is highest priority
        // — visibleComposer + loginForm + challenge is
        // loggedOut, never loggedIn.
        let resident = ClaudeLoginPolicy.classify(
            href: "https://claude.ai/new", anyComposer: true,
            visibleComposer: true, loginForm: true,
            challenge: true, readyState: "complete",
            innerWidth: 392, innerHeight: 872)
        XCTAssertEqual(resident.state, .loggedOut)
        XCTAssertEqual(resident.reason, .loginForm)
        // Visible composer + challenge, no login form:
        // still loggedIn.
        let widgetOnly = ClaudeLoginPolicy.classify(
            href: "https://claude.ai/new", anyComposer: true,
            visibleComposer: true, loginForm: false,
            challenge: true, readyState: "complete",
            innerWidth: 392, innerHeight: 872)
        XCTAssertEqual(widgetOnly.state, .loggedIn)
        XCTAssertEqual(
            ClaudeLoginPolicy.merge(
                previous: .loggedIn, next: .unknown,
                previousAge:
                    ClaudeLoginPolicy.unknownStale
                        + .seconds(1)),
            .unknown)
        XCTAssertEqual(
            ClaudeLoginPolicy.unknownStale, .seconds(600))
        XCTAssertFalse(
            ClaudeSeatScripts.probe.contains("[class*=\"captcha\""))
        XCTAssertTrue(ClaudeSeatScripts.probe.contains("loginForm"))
        XCTAssertTrue(ClaudeSeatScripts.probe.contains("challenge"))
        XCTAssertTrue(
            ClaudeSeatScripts.probe.contains("readyState"))
    }


    /// 355 Claude limit page vs invisible composer
    /// (mirror Android): limit notice is unknown /
    /// limitPage, never loggedOut, never a quota verdict,
    /// not a strong negative; invisible composer alone
    /// stays loggedIn/composerHidden.
    func testClaudeLimitPage355() {
        func classify(
            href: String = "https://claude.ai/new",
            visible: Bool = false, form: Bool = false,
            limit: Bool = false
        ) -> ClaudeLoginPolicy.Verdict {
            ClaudeLoginPolicy.classify(
                href: href, anyComposer: true,
                visibleComposer: visible, loginForm: form,
                challenge: false, readyState: "complete",
                innerWidth: 392, innerHeight: 872,
                limitPage: limit)
        }
        let limit = classify(limit: true)
        XCTAssertEqual(limit.state, .unknown)
        XCTAssertEqual(limit.reason, .limitPage)
        XCTAssertEqual(limit.reason.rawValue, 12)
        XCTAssertFalse(limit.strongNegative)
        XCTAssertEqual(
            ClaudeLoginPolicy.merge(
                previous: .loggedIn, next: limit.state,
                previousAge: .zero),
            .loggedIn)
        XCTAssertEqual(
            classify(visible: true, limit: true).reason,
            .limitPage)
        let form = classify(form: true, limit: true)
        XCTAssertEqual(form.state, .loggedOut)
        XCTAssertTrue(form.strongNegative)
        XCTAssertEqual(
            classify(href: "https://claude.ai/settings/usage")
                .reason,
            .limitPage)
        let chat = classify(
            href: "https://claude.ai/chat/upgrade-notes")
        XCTAssertEqual(chat.state, .loggedIn)
        XCTAssertEqual(chat.reason, .composerHidden)
        XCTAssertEqual(
            classify(href: "https://example.com/new",
                     limit: true).reason,
            .offSite)
        let hidden = classify()
        XCTAssertEqual(hidden.state, .loggedIn)
        XCTAssertEqual(hidden.reason, .composerHidden)
        // Probe carries the Claude-only limit signal;
        // Grok probe must not leak it.
        XCTAssertTrue(ClaudeSeatScripts.probe.contains("limitPage"))
        XCTAssertFalse(
            SiteSeatScripts.scriptSet(providerId: "grok")
                .probe.contains("limitPage"))
        // Parse: limitPage round-trips, absent defaults false.
        let parsed = WebSeatSession.parseProbe(
            "{\"href\":\"https://claude.ai/new\","
                + "\"anyComposer\":true,\"limitPage\":true}")
        XCTAssertEqual(parsed?.limitPage, true)
        let legacy = WebSeatSession.parseProbe(
            "{\"href\":\"https://claude.ai/new\"}")
        XCTAssertEqual(legacy?.limitPage, false)
    }

    /// 352 rework: challenge beside a hidden composer is
    /// not a strong negative; only no composer at all is.
    /// Claude site judgement parses the host, so lookalike
    /// hosts never count as claude.ai.
    func testClaudeChallengeHiddenComposerAndHostParsing() {
        func classify(
            href: String?, any: Bool, visible: Bool = false,
            form: Bool = false, challenge: Bool
        ) -> ClaudeLoginPolicy.Verdict {
            ClaudeLoginPolicy.classify(
                href: href, anyComposer: any,
                visibleComposer: visible, loginForm: form,
                challenge: challenge, readyState: "complete",
                innerWidth: 392, innerHeight: 872)
        }
        let hiddenChallenge = classify(
            href: "https://claude.ai/new", any: true,
            challenge: true)
        XCTAssertEqual(hiddenChallenge.state, .loggedIn)
        XCTAssertEqual(hiddenChallenge.reason, .composerHidden)
        XCTAssertFalse(hiddenChallenge.strongNegative)
        let bareChallenge = classify(
            href: "https://claude.ai/new", any: false,
            challenge: true)
        XCTAssertEqual(bareChallenge.state, .unknown)
        XCTAssertEqual(bareChallenge.reason, .challenge)
        XCTAssertTrue(bareChallenge.strongNegative)
        // Login form still beats a hidden composer.
        XCTAssertEqual(
            classify(
                href: "https://claude.ai/new", any: true,
                form: true, challenge: true).state,
            .loggedOut)
        // Same input/output table as Android
        // claudeLoginClassifyTableMirrorIos: both ends
        // must agree row for row, reason codes included.
        let rows: [(String?, Bool, Bool, Bool, Bool,
                    ClaudeLoginPolicy.State,
                    ClaudeLoginPolicy.Reason)] = [
            ("https://claude.ai/new", true, false,
             false, true, .loggedIn, .composerHidden),
            ("https://claude.ai/new", false, false,
             false, true, .unknown, .challenge),
            ("https://claude.ai/new", true, false,
             true, true, .loggedOut, .loginForm),
            ("https://claude.ai/new", false, false,
             true, true, .loggedOut, .loginForm),
            ("https://claude.ai/new", true, true,
             true, true, .loggedOut, .loginForm),
            ("https://example.com/", true, false,
             false, true, .unknown, .challengeWithComposer),
            ("https://claude.ai/new", true, false,
             false, false, .loggedIn, .composerHidden),
            (nil, false, false, false, false,
             .unknown, .probeNull),
        ]
        for row in rows {
            let v = classify(
                href: row.0, any: row.1, visible: row.2,
                form: row.3, challenge: row.4)
            XCTAssertEqual(v.state, row.5, "\(row)")
            XCTAssertEqual(v.reason, row.6, "\(row)")
            XCTAssertEqual(v.reason.rawValue,
                           row.6.rawValue, "\(row)")
        }
        XCTAssertEqual(
            ClaudeLoginPolicy.Reason
                .challengeWithComposer.rawValue, 11)
        for spoof in [
            "https://claude.ai.evil.com/new",
            "https://claude.ai@evil.com/new",
            "https://evil.com/claude.ai/new",
            "http://claude.ai/new",
            "https://claude.com.evil.com/",
        ] {
            XCTAssertFalse(
                WebSeatHostPolicy.isClaudeSite(href: spoof), spoof)
            XCTAssertNotEqual(
                WebSeatDiagPolicy.hrefClass(spoof), 1, spoof)
            XCTAssertNotEqual(
                classify(
                    href: spoof, any: true, visible: true,
                    challenge: false).state,
                .loggedIn, spoof)
        }
        // Same rule as Android: trim + trailing dot
        // accepted; userinfo / illegal chars rejected.
        XCTAssertTrue(WebSeatHostPolicy.isClaudeSite(
            href: "  https://claude.ai./new  "))
        XCTAssertFalse(WebSeatHostPolicy.isClaudeSite(
            href: "https://user@claude.ai/new"))
        XCTAssertFalse(WebSeatHostPolicy.isClaudeSite(
            href: "https://claude.ai/new|<>"))
        for real in [
            "https://claude.ai/new",
            "https://claude.com/chat/x",
            "https://CLAUDE.AI/new",
            "https://www.claude.ai/new",
        ] {
            XCTAssertTrue(
                WebSeatHostPolicy.isClaudeSite(href: real), real)
            XCTAssertEqual(
                WebSeatDiagPolicy.hrefClass(real), 1, real)
        }
        // Backoff is nanoseconds: 500 ms steps, 2 s cap.
        XCTAssertEqual(
            ClaudeLoginPolicy.unknownBackoffNanoseconds(
                unknownStreak: 0), 500_000_000)
        XCTAssertEqual(
            ClaudeLoginPolicy.unknownBackoffNanoseconds(
                unknownStreak: 3), 2_000_000_000)
        XCTAssertEqual(
            ClaudeLoginPolicy.unknownBackoffNanoseconds(
                unknownStreak: 99), 2_000_000_000)
    }

    /// 352 rework: the 600 s UNKNOWN stale window runs on
    /// monotonic time. Wall-clock jumps forward or backward
    /// do not move the deadline; only monotonic age does.
    func testClaudeLoginUnknownStaleMonotonicClock() {
        let t0 = ContinuousClock().now
        let loggedIn = ClaudeLoginPolicy.Verdict(
            state: .loggedIn, reason: .composerVisible)
        let unknown = ClaudeLoginPolicy.Verdict(
            state: .unknown, reason: .probeNull)
        for wallJumpSeconds in [86_400.0, -86_400.0] {
            var tracker = ClaudeLoginStateTracker()
            var wall = Date(timeIntervalSince1970: 1_000_000)
            tracker.record(loggedIn, now: t0)
            // Wall clock jumps; monotonic age is 599 s.
            wall = wall.addingTimeInterval(wallJumpSeconds)
            _ = wall
            tracker.record(
                unknown,
                now: t0.advanced(by: .seconds(599)))
            XCTAssertEqual(
                tracker.state, .loggedIn,
                "wall jump \(wallJumpSeconds) moved the TTL")
            // Boundary: exactly 600 s still merges.
            tracker.record(
                unknown,
                now: t0.advanced(by: .seconds(600)))
            XCTAssertEqual(tracker.state, .loggedIn)
            // Past the monotonic window the state expires,
            // whichever way the wall clock jumped.
            tracker.record(
                unknown,
                now: t0.advanced(by: .seconds(601)))
            XCTAssertEqual(
                tracker.state, .unknown,
                "wall jump \(wallJumpSeconds) stretched the TTL")
        }
        // No known state ever: UNKNOWN stays UNKNOWN.
        var empty = ClaudeLoginStateTracker()
        empty.record(unknown, now: t0)
        XCTAssertEqual(empty.state, .unknown)
        // A fresh known verdict re-arms the window.
        var rearmed = ClaudeLoginStateTracker()
        rearmed.record(loggedIn, now: t0)
        rearmed.record(
            loggedIn, now: t0.advanced(by: .seconds(500)))
        rearmed.record(
            unknown, now: t0.advanced(by: .seconds(1000)))
        XCTAssertEqual(rearmed.state, .loggedIn)
    }

    /// 352 rework: Gemini confirm loop against a fake host.
    /// Nil eval never decides from cache, UNCERTAIN never
    /// resends, the fresh pre-resend snapshot can veto, and
    /// resends stop at two.
    func testGeminiConfirmLoopFakeHost() async throws {
        final class FakeHost {
            var queue: [GeminiConfirmLoop.Snapshot?]
            var repeatLast = false
            var fetches = 0
            var resends: [Int] = []
            init(
                _ queue: [GeminiConfirmLoop.Snapshot?],
                repeatLast: Bool = false
            ) {
                self.queue = queue
                self.repeatLast = repeatLast
            }
            func fetch() async -> GeminiConfirmLoop.Snapshot? {
                fetches += 1
                if queue.isEmpty { return nil }
                if repeatLast && queue.count == 1 {
                    return queue[0]
                }
                return queue.removeFirst()
            }
            func resend(_ attempt: Int) async {
                resends.append(attempt)
            }
        }
        func snap(
            users: Int = 0, match: Bool = false,
            generating: Bool = false, present: Bool = true,
            empty: Bool = false
        ) -> GeminiConfirmLoop.Snapshot {
            GeminiConfirmLoop.Snapshot(
                users: users, userMatch: match,
                generating: generating,
                composerPresent: present, composerEmpty: empty)
        }
        func run(
            _ host: FakeHost
        ) async throws -> GeminiConfirmLoop.Outcome {
            try await GeminiConfirmLoop.run(
                beforeUsers: 0,
                // Loop resend mechanics are exercised with
                // reliable evidence; production passes
                // false (354r3) and never resends.
                reliableUnsentEvidence: true,
                basePolls: 2, extendedPolls: 2,
                fetchSnapshot: { await host.fetch() },
                resend: { await host.resend($0) },
                sleep: {})
        }
        // Strong signal confirms, no resend.
        var host = FakeHost([snap(users: 1, match: true)])
        var outcome = try await run(host)
        XCTAssertTrue(outcome.confirmed)
        XCTAssertEqual(host.resends, [])
        // Nil eval at round end: the cached submitFailed
        // snapshot must not authorise a resend.
        host = FakeHost([snap(), nil])
        outcome = try await run(host)
        XCTAssertFalse(outcome.confirmed)
        XCTAssertEqual(outcome.state, .sentUncertain)
        XCTAssertFalse(outcome.lastFresh)
        XCTAssertEqual(host.resends, [])
        // Nil fresh snapshot before the resend: no resend,
        // even though the round ended submitFailed.
        host = FakeHost([snap(), snap(), nil])
        outcome = try await run(host)
        XCTAssertEqual(outcome.state, .sentUncertain)
        XCTAssertEqual(host.resends, [])
        // UNCERTAIN (generating) never resends.
        host = FakeHost(
            [snap(generating: true)], repeatLast: true)
        outcome = try await run(host)
        XCTAssertEqual(outcome.state, .sentUncertain)
        XCTAssertEqual(host.resends, [])
        // Fresh snapshot vetoes: generating appeared between
        // the round and the resend.
        host = FakeHost([snap(), snap(), snap(generating: true)])
        outcome = try await run(host)
        XCTAssertFalse(outcome.confirmed)
        XCTAssertEqual(outcome.state, .sentUncertain)
        XCTAssertEqual(host.resends, [])
        // Fresh snapshot confirms instead of resending.
        host = FakeHost(
            [snap(), snap(), snap(users: 1, match: true)])
        outcome = try await run(host)
        XCTAssertTrue(outcome.confirmed)
        XCTAssertEqual(host.resends, [])
        // Draft never leaves: exactly two resends (attempt
        // 0 then 1), each preceded by a fresh fetch, then
        // stop. 3 rounds x 2 polls + 2 fresh = 8 fetches.
        host = FakeHost([snap()], repeatLast: true)
        outcome = try await run(host)
        XCTAssertFalse(outcome.confirmed)
        XCTAssertEqual(outcome.state, .submitFailed)
        XCTAssertEqual(outcome.retries, 2)
        XCTAssertEqual(host.resends, [0, 1])
        XCTAssertEqual(host.fetches, 8)
        // 354r3 production default: draft remains but no
        // reliable unsent evidence -> uncertain, no resend.
        host = FakeHost([snap()], repeatLast: true)
        outcome = try await GeminiConfirmLoop.run(
            beforeUsers: 0, basePolls: 2, extendedPolls: 2,
            fetchSnapshot: { await host.fetch() },
            resend: { await host.resend($0) },
            sleep: {})
        XCTAssertEqual(outcome.state, .sentUncertain)
        XCTAssertEqual(host.resends, [])
        // One authorised resend, then every fetch in the
        // next round returns nil: lastFresh must read
        // false, not inherit the pre-resend fresh.
        host = FakeHost(
            [snap(), snap(), snap(), nil, nil])
        outcome = try await run(host)
        XCTAssertEqual(outcome.retries, 1)
        XCTAssertFalse(outcome.lastFresh)
        XCTAssertEqual(outcome.state, .sentUncertain)
        // Parse: nil/unparseable stay nil (no cache fill).
        XCTAssertNil(GeminiConfirmLoop.parseSnapshot(nil))
        XCTAssertNil(GeminiConfirmLoop.parseSnapshot("nope"))
        let parsed = GeminiConfirmLoop.parseSnapshot(
            "{\"users\":3,\"userMatch\":true,"
            + "\"generating\":false,\"composerPresent\":true,"
            + "\"composerEmpty\":true,\"qlBlank\":true}")
        XCTAssertEqual(parsed?.users, 3)
        XCTAssertEqual(parsed?.userMatch, true)
        XCTAssertEqual(parsed?.qlBlank, true)
    }

    /// 352 rework: confirmFor placeholder guard. Question
    /// text containing the placeholder literals survives
    /// verbatim; the template placeholders are substituted.
    func testGeminiConfirmForPlaceholderGuard() {
        let gemini = SiteSeatScripts.scriptSet(
            providerId: "gemini")
        let question =
            "问 __WC_BEFORE_USERS__ 和 __WC_QUESTION_JSON__ \"x\""
        let script = gemini.confirmFor(
            question: question, beforeUsers: 3)
        XCTAssertTrue(
            script.contains("slice(3)"), script)
        XCTAssertTrue(
            script.contains(
                "问 __WC_BEFORE_USERS__ 和 "
                + "__WC_QUESTION_JSON__"),
            script)
        XCTAssertFalse(
            script.contains("slice(__WC_BEFORE_USERS__)"))
        // Negative counts clamp to zero.
        XCTAssertTrue(
            gemini.confirmFor(question: "q", beforeUsers: -2)
                .contains("slice(0)"))
        // Non-Gemini confirm has no placeholders and passes
        // through unchanged.
        let grok = SiteSeatScripts.scriptSet(providerId: "grok")
        XCTAssertEqual(
            grok.confirmFor(question: question, beforeUsers: 3),
            grok.confirm)
    }

    /// 346 Claude wcClaudePick: hidden-first skipped, zero-size
    /// degraded accepted, bright-screen non-stick judged dead,
    /// only-hidden judged dead with no-usable-ce.
    @MainActor
    func testClaudePickFocusScreenOffCases() async throws {
        for script in [
            ClaudeSeatScripts.probe, ClaudeSeatScripts.focusProbe,
            ClaudeSeatScripts.insertTemplate,
        ] {
            XCTAssertTrue(script.contains("wcClaudePick"), script)
        }
        XCTAssertTrue(ClaudeSeatScripts.focusProbe.contains("no-usable-ce"))
        XCTAssertTrue(ClaudeSeatScripts.focusProbe.contains(
            "stuck || !document.hasFocus()"))

        // Hidden editor first, usable ProseMirror second.
        let web = try await loadedWebView(
            "<html><body>"
            + "<div id='hidden' contenteditable='true' "
            + "style='display:none'></div>"
            + "<div id='real' class='ProseMirror' "
            + "contenteditable='true' aria-label='Write prompt to Claude' "
            + "style='width:300px;height:60px'></div>"
            + "</body></html>")
        var probe = try await evalJSON(web, ClaudeSeatScripts.probe)
        XCTAssertEqual(probe["composer"] as? Bool, true, "\(probe)")
        XCTAssertEqual(probe["visComposer"] as? Bool, true, "\(probe)")
        var focus = try await evalJSON(web, ClaudeSeatScripts.focusProbe)
        XCTAssertEqual(focus["ok"] as? Bool, true, "\(focus)")
        var raw = try await web.evaluateJavaScript(
            "document.activeElement.id") as? String
        XCTAssertEqual(raw, "real")
        let insert = try await evalJSON(
            web, ClaudeSeatScripts.insert(question: "Claude问题"))
        XCTAssertEqual(insert["ok"] as? Bool, true, "\(insert)")
        raw = try await web.evaluateJavaScript(
            "document.getElementById('real').innerText") as? String
        XCTAssertTrue((raw ?? "").contains("Claude问题"), raw ?? "nil")
        raw = try await web.evaluateJavaScript(
            "document.getElementById('hidden').innerText") as? String
        XCTAssertEqual(raw ?? "", "")

        // 356 zero-size: DOM presence counts (screen-off
        // geometry must not hide the composer), focus ok.
        try await load(
            "<html><body><div class='ProseMirror' "
            + "contenteditable='true' aria-label='Prompt' "
            + "style='width:0;height:0'></div></body></html>",
            into: web)
        probe = try await evalJSON(web, ClaudeSeatScripts.probe)
        XCTAssertEqual(probe["composer"] as? Bool, true, "\(probe)")
        XCTAssertEqual(probe["visComposer"] as? Bool, true, "\(probe)")
        focus = try await evalJSON(web, ClaudeSeatScripts.focusProbe)
        XCTAssertEqual(focus["ok"] as? Bool, true, "\(focus)")

        // Bright screen (hasFocus) but focus does not stick: dead.
        try await load(
            "<html><body><div class='ProseMirror' "
            + "contenteditable='true' style='width:300px;height:60px'>"
            + "</div><script>"
            + "Object.defineProperty(document,'hasFocus',"
            + "{value:()=>true});"
            + "document.querySelector('.ProseMirror').focus=()=>{};"
            + "</script></body></html>", into: web)
        focus = try await evalJSON(web, ClaudeSeatScripts.focusProbe)
        XCTAssertEqual(focus["ok"] as? Bool, false, "\(focus)")
        XCTAssertEqual(focus["stuck"] as? Bool, false, "\(focus)")
        XCTAssertEqual(focus["hasFocus"] as? Bool, true, "\(focus)")

        // Only hidden/unusable editors: dead, no-usable-ce.
        try await load(
            "<html><body>"
            + "<div contenteditable='true' style='display:none'></div>"
            + "<div contenteditable='true' aria-hidden='true' "
            + "style='width:300px;height:60px'></div>"
            + "<div contenteditable='true' aria-disabled='true' "
            + "style='width:300px;height:60px'></div>"
            + "<div contenteditable='true' inert "
            + "style='width:300px;height:60px'></div>"
            + "</body></html>", into: web)
        probe = try await evalJSON(web, ClaudeSeatScripts.probe)
        XCTAssertEqual(probe["composer"] as? Bool, false, "\(probe)")
        XCTAssertEqual(probe["visComposer"] as? Bool, false, "\(probe)")
        // 351: login evidence separated from typing usability.
        XCTAssertEqual(probe["anyComposer"] as? Bool, true, "\(probe)")
        focus = try await evalJSON(web, ClaudeSeatScripts.focusProbe)
        XCTAssertEqual(focus["ok"] as? Bool, false, "\(focus)")
        XCTAssertEqual(focus["err"] as? String, "no-usable-ce", "\(focus)")
    }

    /// 351 diag policy: hrefClass every class (nil probe is
    /// -1, never the previous snapshot), lastProbe parse
    /// clears on nil/unparseable, heartbeat state-change
    /// rate limit, send-result parse (Gemini JSON + legacy).
    func testDiagPolicyHrefClassLastProbeAndHeartbeat() {
        XCTAssertEqual(WebSeatDiagPolicy.hrefClass(nil), -1)
        XCTAssertEqual(WebSeatDiagPolicy.hrefClass(""), 4)
        XCTAssertEqual(WebSeatDiagPolicy.hrefClass("about:blank"), 4)
        XCTAssertEqual(WebSeatDiagPolicy.hrefClass(
            "https://claude.ai/app-unavailable-in-region"), 3)
        XCTAssertEqual(WebSeatDiagPolicy.hrefClass(
            "https://claude.ai/login"), 2)
        XCTAssertEqual(WebSeatDiagPolicy.hrefClass(
            "https://claude.ai/new"), 1)
        XCTAssertEqual(WebSeatDiagPolicy.hrefClass(
            "https://claude.com/chat/x"), 1)
        XCTAssertEqual(WebSeatDiagPolicy.hrefClass(
            "https://example.com/"), 0)
        XCTAssertNil(WebSeatSession.parseProbe(nil))
        XCTAssertNil(WebSeatSession.parseProbe("not-json"))
        let parsed = WebSeatSession.parseProbe(
            "{\"href\":\"https://claude.ai/new\","
            + "\"composer\":false,\"anyComposer\":true,"
            + "\"visComposer\":false,\"iw\":0,\"ih\":0}")
        XCTAssertEqual(parsed?.composer, false)
        XCTAssertEqual(parsed?.anyComposer, true)
        XCTAssertTrue(WebSeatDiagPolicy.heartbeatShouldRecord(
            previous: nil, state: "ok_unhealthy:false"))
        XCTAssertFalse(WebSeatDiagPolicy.heartbeatShouldRecord(
            previous: "ok_unhealthy:false", state: "ok_unhealthy:false"))
        XCTAssertTrue(WebSeatDiagPolicy.heartbeatShouldRecord(
            previous: "ok_unhealthy:false",
            state: "fail:false:false:io"))
        let t0 = ContinuousClock().now
        XCTAssertEqual(WebSeatDiagPolicy.msSinceProbeLogin(
            lastProbeLoginAt: nil, now: t0), -1)
        XCTAssertEqual(WebSeatDiagPolicy.msSinceProbeLogin(
            lastProbeLoginAt: t0,
            now: t0.advanced(by: .milliseconds(500))), 500)
        let gem = WebSeatDiagPolicy.parseSendResult(
            "{\"r\":\"clicked\",\"quill_reachable_before\":true,"
            + "\"quill_reachable_after\":true,"
            + "\"set_text_called\":true,\"set_text_ok\":false}")
        XCTAssertEqual(gem.result, "clicked")
        XCTAssertEqual(gem.counts["quill_reachable_before"], 1)
        XCTAssertEqual(gem.counts["set_text_ok"], 0)
        XCTAssertEqual(
            WebSeatDiagPolicy.parseSendResult("clicked").result,
            "clicked")
        XCTAssertNil(WebSeatDiagPolicy.parseSendResult(nil).result)
        XCTAssertEqual(WebSeatDiagPolicy.sendResultCode("clicked"), 1)
        XCTAssertEqual(WebSeatDiagPolicy.sendResultCode("no-send-btn"), 2)
        XCTAssertEqual(WebSeatDiagPolicy.sendResultCode(nil), 0)
    }

    /// 351 Gemini: already-synced Quill must not setText;
    /// subtree-sibling instance resyncs; insert reports
    /// quill_reachable/quill_len/sendReady diag.
    @MainActor
    func testGeminiQuillSyncedSubtreeAndInsertDiag() async throws {
        let gemini = SiteSeatScripts.scriptSet(providerId: "gemini")
        // Already synced: setText would reset selection.
        let web = try await loadedWebView(
            "<html><body><rich-textarea>"
            + "<div class='ql-editor' contenteditable='true'>"
            + "<p>草稿问题</p></div></rich-textarea>"
            + "<button aria-label='Send message'></button>"
            + "<script>"
            + "const ce=document.querySelector('.ql-editor');"
            + "window.__setCalls=0;"
            + "ce.__quill={getText:()=>'草稿问题\\n',"
            + "setText:()=>{window.__setCalls++;}};"
            + "document.querySelector('button').addEventListener("
            + "'click',()=>{window.__sent='gem';});"
            + "</script></body></html>")
        var diag = try await evalJSON(web, gemini.send)
        XCTAssertEqual(diag["r"] as? String, "no-send-btn", "\(diag)")
        XCTAssertEqual(diag["quill_reachable_before"] as? Bool, true)
        XCTAssertEqual(diag["set_text_called"] as? Bool, false)
        var raw = try await web.evaluateJavaScript(
            "window.__setCalls") as? Int
        XCTAssertEqual(raw, 0)

        // Subtree sibling: __quill neither on ce nor ancestor.
        try await load(
            "<html><body><rich-textarea>"
            + "<div class='wrap'><div class='ql-editor' "
            + "contenteditable='true'><p>草稿问题</p></div></div>"
            + "<div class='ql-holder'></div></rich-textarea>"
            + "<button aria-label='Send message' disabled></button>"
            + "<script>"
            + "const btn=document.querySelector('button');"
            + "window.__setCalls=0;"
            + "document.querySelector('.ql-holder').__quill={"
            + "getText:()=>'',"
            + "setText:(t)=>{window.__setCalls++;btn.disabled=false;}};"
            + "btn.addEventListener('click',()=>{window.__sent='gem';});"
            + "</script></body></html>", into: web)
        diag = try await evalJSON(web, gemini.send)
        XCTAssertEqual(diag["r"] as? String, "no-send-btn", "\(diag)")
        XCTAssertEqual(diag["quill_reachable_before"] as? Bool, true)
        XCTAssertEqual(diag["set_text_called"] as? Bool, true)
        XCTAssertEqual(diag["set_text_ok"] as? Bool, true)
        raw = try await web.evaluateJavaScript(
            "window.__setCalls") as? Int
        XCTAssertEqual(raw, 1)

        // Insert diag on a container-ancestor instance.
        try await load(
            "<html><body><rich-textarea><div class='ql-container'>"
            + "<div class='ql-editor ql-blank' "
            + "contenteditable='true'><p><br></p></div></div>"
            + "</rich-textarea>"
            + "<button aria-label='Send message' disabled></button>"
            + "<script>"
            + "const ce=document.querySelector('.ql-editor');"
            + "const btn=document.querySelector('button');"
            + "let text='';"
            + "document.querySelector('.ql-container').__quill={"
            + "getText:()=>text,"
            + "setText:(t)=>{text=t;ce.innerHTML='<p>插入问题</p>';"
            + "ce.classList.remove('ql-blank');btn.disabled=false;},"
            + "setSelection:()=>{}};"
            + "</script></body></html>", into: web)
        let ins = try await evalJSON(
            web, gemini.insert(question: "插入问题"))
        XCTAssertEqual(ins["ok"] as? Bool, true, "\(ins)")
        XCTAssertEqual(ins["exact"] as? Bool, true)
        XCTAssertEqual(ins["editorOk"] as? Bool, true)
        XCTAssertEqual(ins["sendReady"] as? Bool, true)
        XCTAssertEqual(ins["quill_reachable"] as? Bool, true)
        XCTAssertEqual(ins["quill_len"] as? Int, 4)
    }

    /// 355 Gemini: a visible aria-disabled send button must
    /// not shadow the usable any-size fallback; with no
    /// usable button the send never force-clicks.
    @MainActor
    func testGeminiAriaDisabledSendDoesNotShadowFallback() async throws {
        let gemini = SiteSeatScripts.scriptSet(providerId: "gemini")
        let web = try await loadedWebView(
            "<html><body><rich-textarea>"
            + "<div class='ql-editor' contenteditable='true'>"
            + "<p>草稿问题</p></div></rich-textarea>"
            + "<button id='decoy' aria-label='Send message'"
            + " aria-disabled='true'"
            + " style='width:40px;height:40px'></button>"
            + "<button id='real' aria-label='Send message'"
            + " style='width:0;height:0'></button>"
            + "<script>"
            + "const ce=document.querySelector('.ql-editor');"
            + "ce.__quill={getText:()=>'草稿问题\\n',"
            + "setText:()=>{}};"
            + "window.__clicks={decoy:0,real:0};"
            + "document.getElementById('decoy').addEventListener("
            + "'click',()=>{window.__clicks.decoy++;});"
            + "document.getElementById('real').addEventListener("
            + "'click',()=>{window.__clicks.real++;});"
            + "</script></body></html>")
        var diag = try await evalJSON(web, gemini.send)
        XCTAssertEqual(diag["r"] as? String, "no-send-btn", "\(diag)")
        var clicks = try await evalJSON(
            web, "JSON.stringify(window.__clicks)")
        XCTAssertEqual(clicks["real"] as? Int, 1)
        XCTAssertEqual(clicks["decoy"] as? Int, 0)

        // Negative: only an aria-disabled button exists.
        try await load(
            "<html><body><rich-textarea>"
            + "<div class='ql-editor' contenteditable='true'>"
            + "<p>草稿问题</p></div></rich-textarea>"
            + "<button id='only' aria-label='Send message'"
            + " aria-disabled='true'"
            + " style='width:40px;height:40px'></button>"
            + "<script>"
            + "const ce=document.querySelector('.ql-editor');"
            + "ce.__quill={getText:()=>'草稿问题\\n',"
            + "setText:()=>{}};"
            + "window.__clicks={only:0};"
            + "document.getElementById('only').addEventListener("
            + "'click',()=>{window.__clicks.only++;});"
            + "</script></body></html>", into: web)
        diag = try await evalJSON(web, gemini.send)
        XCTAssertEqual(diag["r"] as? String, "no-send-btn", "\(diag)")
        clicks = try await evalJSON(
            web, "JSON.stringify(window.__clicks)")
        XCTAssertEqual(clicks["only"] as? Int, 0)
        // Non-leak: picker stays Gemini-only.
        XCTAssertTrue(gemini.send.contains("wcGeminiSendReady")) // 360 dual-engine
        for provider in ["gpt", "doubao", "grok"] {
            XCTAssertFalse(
                SiteSeatScripts.scriptSet(providerId: provider)
                    .send.contains("wcGeminiSendReady"))
        }
    }

    /// 355r G1: hidden send decoys (display:none,
    /// visibility:hidden, hidden, aria-hidden) must not
    /// shadow the usable zero-size non-hidden fallback;
    /// with only hidden buttons, never force-click.
    @MainActor
    // Mirror Android geminiHiddenSendDecoysDoNotShadowFallback.
    func testGeminiHiddenSendDecoysDoNotShadowFallback()
        async throws {
        let gemini = SiteSeatScripts.scriptSet(providerId: "gemini")
        let web = try await loadedWebView(
            "<html><body><rich-textarea>"
            + "<div class='ql-editor' contenteditable='true'>"
            + "<p>草稿问题</p></div></rich-textarea>"
            + "<button id='dDisplay' aria-label='Send message'"
            + " style='display:none;width:40px;height:40px'>"
            + "</button>"
            + "<button id='dVis' aria-label='Send message'"
            + " style='visibility:hidden;width:40px;"
            + "height:40px'></button>"
            + "<button id='dHidden' aria-label='Send message'"
            + " hidden style='width:40px;height:40px'>"
            + "</button>"
            + "<button id='dAria' aria-label='Send message'"
            + " aria-hidden='true'"
            + " style='width:40px;height:40px'></button>"
            + "<button id='real' aria-label='Send message'"
            + " style='width:0;height:0'></button>"
            + "<script>"
            + "const ce=document.querySelector('.ql-editor');"
            + "ce.__quill={getText:()=>'草稿问题\\n',"
            + "setText:()=>{}};"
            + "window.__clicks={decoys:0,real:0};"
            + "['dDisplay','dVis','dHidden','dAria'].forEach(id=>"
            + "document.getElementById(id).addEventListener("
            + "'click',()=>{window.__clicks.decoys++;}));"
            + "document.getElementById('real').addEventListener("
            + "'click',()=>{window.__clicks.real++;});"
            + "</script></body></html>")
        var diag = try await evalJSON(web, gemini.send)
        XCTAssertEqual(diag["r"] as? String, "no-send-btn", "\(diag)")
        var clicks = try await evalJSON(
            web, "JSON.stringify(window.__clicks)")
        XCTAssertEqual(clicks["real"] as? Int, 1)
        XCTAssertEqual(clicks["decoys"] as? Int, 0)

        // Negative: only hidden buttons exist.
        try await load(
            "<html><body><rich-textarea>"
            + "<div class='ql-editor' contenteditable='true'>"
            + "<p>草稿问题</p></div></rich-textarea>"
            + "<button id='onlyDisplay'"
            + " aria-label='Send message'"
            + " style='display:none;width:40px;height:40px'>"
            + "</button>"
            + "<button id='onlyHidden'"
            + " aria-label='Send message' hidden"
            + " style='width:40px;height:40px'></button>"
            + "<button id='onlyAria'"
            + " aria-label='Send message' aria-hidden='true'"
            + " style='width:40px;height:40px'></button>"
            + "<script>"
            + "const ce=document.querySelector('.ql-editor');"
            + "ce.__quill={getText:()=>'草稿问题\\n',"
            + "setText:()=>{}};"
            + "window.__clicks={only:0};"
            + "['onlyDisplay','onlyHidden','onlyAria']"
            + ".forEach(id=>document.getElementById(id)"
            + ".addEventListener('click',"
            + "()=>{window.__clicks.only++;}));"
            + "</script></body></html>", into: web)
        diag = try await evalJSON(web, gemini.send)
        XCTAssertEqual(
            diag["r"] as? String, "no-send-btn", "\(diag)")
        clicks = try await evalJSON(
            web, "JSON.stringify(window.__clicks)")
        XCTAssertEqual(clicks["only"] as? Int, 0)
        // Non-leak (G2): picker stays in the Gemini Spec.
        XCTAssertTrue(gemini.send.contains("wcGeminiSendReady"))
        for provider in ["gpt", "claude", "doubao", "grok"] {
            XCTAssertFalse(
                SiteSeatScripts.scriptSet(providerId: provider)
                    .send.contains("wcGeminiSendReady"))
        }
    }

    /// 356 screen-off DOM-only: zero geometry must not
    /// hide a composer/send/reply present in the DOM.
    /// Mirror Android screenOffDomOnlyZeroSizeStillWorks.
    @MainActor
    func testScreenOffDomOnlyZeroSizeStillWorks()
        async throws {
        let gpt = SiteSeatScripts.scriptSet(providerId: "gpt")
        let web = try await loadedWebView(
            "<html><body>"
            + "<div data-message-author-role='assistant'>"
            + "<div class='markdown' style='width:0;height:0;"
            + "overflow:hidden'>GPT355-OFF-OK</div></div>"
            + "<div id='prompt-textarea' contenteditable='true'"
            + " style='width:0;height:0;overflow:hidden'></div>"
            + "<button id='send' data-testid='send-button'"
            + " style='width:0;height:0'></button>"
            + "<script>window.__clicks=0;"
            + "document.getElementById('send')"
            + ".addEventListener('click',"
            + "()=>{window.__clicks++;});</script>"
            + "</body></html>")
        let probe = try await evalJSON(web, gpt.probe)
        XCTAssertEqual(probe["composer"] as? Bool, true, "\(probe)")
        XCTAssertEqual(
            probe["visComposer"] as? Bool, true, "\(probe)")
        let extract = try await evalJSON(web, gpt.extract)
        let cands = extract["candidates"] as? [String] ?? []
        XCTAssertTrue(
            cands.contains { $0.contains("GPT355-OFF-OK") },
            "\(extract)")
        let send = try await evalJSON(
            web,
            "JSON.stringify({r: (" + gpt.send
                + "), clicks: window.__clicks})")
        XCTAssertEqual(send["r"] as? String, "clicked", "\(send)")
        XCTAssertEqual(send["clicks"] as? Int, 1)
    }

    /// 356r: computed style + ancestor chain exclude
    /// truly hidden (CSS class / ancestor hidden /
    /// aria-hidden) while zero-size DOM still counts.
    /// Mirror Android cssHiddenStopExcludedZeroSizeCounts.
    @MainActor
    func testCssHiddenStopExcludedZeroSizeCounts()
        async throws {
        let gpt = SiteSeatScripts.scriptSet(providerId: "gpt")
        let style = "<style>.css-gone{display:none}"
            + ".css-invis{visibility:hidden}</style>"
        func page(_ inner: String) -> String {
            "<html><head>" + style + "</head><body>"
                + inner + "</body></html>"
        }
        let stopBtn = "<button data-testid='stop-button'"
            + " style='width:0;height:0'></button>"
        let web = try await loadedWebView(page(stopBtn))
        var extract = try await evalJSON(web, gpt.extract)
        XCTAssertEqual(extract["stop"] as? Bool, true,
                       "\(extract)")
        XCTAssertEqual(extract["stopBtn"] as? Bool, true,
                       "\(extract)")
        XCTAssertEqual(
            extract["stopStrong"] as? Bool, true,
            "\(extract)")
        let hiddenStops = [
            "<div hidden>" + stopBtn + "</div>",
            "<div aria-hidden='true'>" + stopBtn + "</div>",
            "<div class='css-gone'>" + stopBtn + "</div>",
            "<div class='css-invis'>" + stopBtn + "</div>",
            "<button data-testid='stop-button'"
                + " class='css-gone'></button>",
            "<button data-testid='stop-button'"
                + " class='css-invis'></button>",
        ]
        for inner in hiddenStops {
            try await load(page(inner), into: web)
            extract = try await evalJSON(web, gpt.extract)
            XCTAssertEqual(extract["stop"] as? Bool, false,
                           "\(inner) \(extract)")
            XCTAssertEqual(
                extract["stopBtn"] as? Bool, false,
                "\(inner) \(extract)")
            XCTAssertEqual(
                extract["stopStrong"] as? Bool, false,
                "\(inner) \(extract)")
        }
        // CSS-hidden composer/send never picked.
        try await load(
            page("<div id='prompt-textarea'"
                + " contenteditable='true'"
                + " class='css-gone'></div>"
                + "<button id='send'"
                + " data-testid='send-button'"
                + " class='css-invis'></button>"
                + "<script>window.__clicks=0;"
                + "document.getElementById('send')"
                + ".addEventListener('click',"
                + "()=>{window.__clicks++;});</script>"),
            into: web)
        let probe = try await evalJSON(web, gpt.probe)
        XCTAssertEqual(
            probe["visComposer"] as? Bool, false, "\(probe)")
        let send = try await evalJSON(
            web,
            "JSON.stringify({r: (" + gpt.send
                + "), clicks: window.__clicks})")
        XCTAssertEqual(send["r"] as? String, "no-send-btn",
                       "\(send)")
        XCTAssertEqual(send["clicks"] as? Int, 0)
        // Any-size fallback must not click CSS-hidden.
        let doubao = SiteSeatScripts.scriptSet(
            providerId: "doubao")
        try await load(
            page("<button id='send'"
                + " class='bg-dbx-fill-highlight css-gone'"
                + " style='width:0;height:0'></button>"
                + "<script>window.__clicks=0;"
                + "document.getElementById('send')"
                + ".addEventListener('click',"
                + "()=>{window.__clicks++;});</script>"),
            into: web)
        let dSend = try await evalJSON(
            web,
            "JSON.stringify({r: (" + doubao.send
                + "), clicks: window.__clicks})")
        XCTAssertEqual(dSend["r"] as? String, "no-send-btn",
                       "\(dSend)")
        XCTAssertEqual(dSend["clicks"] as? Int, 0)
    }

    /// 357 diag only: Claude rejection counts per reason
    /// (overlap under each) + Gemini button inventory /
    /// visibilityState / rAF. Mirror Android
    /// diag357ClaudeRejAndGeminiButtons.
    @MainActor
    func testDiag357ClaudeRejAndGeminiButtons()
        async throws {
        let style = "<style>.css-gone{display:none}"
            + ".css-invis{visibility:hidden}</style>"
        let eds = "<div contenteditable='true'"
            + " aria-disabled='true'></div>"
            + "<div inert><div contenteditable='true'>"
            + "</div></div>"
            + "<div aria-hidden='true'>"
            + "<div contenteditable='true'></div></div>"
            + "<div contenteditable='true' hidden></div>"
            + "<div contenteditable='true'"
            + " style='display:none'></div>"
            + "<div contenteditable='true'"
            + " style='visibility:collapse'></div>"
            + "<div contenteditable='true'"
            + " class='css-gone'></div>"
            + "<div contenteditable='true'"
            + " class='css-invis'></div>"
            + "<div contenteditable='true'"
            + " aria-disabled='true' class='css-gone'></div>"
        let web = try await loadedWebView(
            "<html><head>" + style + "</head><body>"
                + eds + "</body></html>")
        let probe = try await evalJSON(
            web, ClaudeSeatScripts.probe)
        XCTAssertEqual(probe["composer"] as? Bool, false,
                       "\(probe)")
        XCTAssertEqual(probe["edsCount"] as? Int, 9)
        XCTAssertEqual(probe["usableCount"] as? Int, 0)
        XCTAssertEqual(probe["rejAriaDisabled"] as? Int, 2)
        XCTAssertEqual(probe["rejInert"] as? Int, 1)
        XCTAssertEqual(probe["rejAriaHidden"] as? Int, 1)
        XCTAssertEqual(probe["rejHidden"] as? Int, 1)
        XCTAssertEqual(probe["rejInlineDisplay"] as? Int, 1)
        XCTAssertEqual(
            probe["rejInlineVisibility"] as? Int, 1)
        // Real DOM: hidden/inline also compute hidden,
        // so computed counts include those editors.
        XCTAssertEqual(
            probe["rejComputedDisplay"] as? Int, 4)
        XCTAssertEqual(
            probe["rejComputedVisibility"] as? Int, 2)

        let gemini = SiteSeatScripts.scriptSet(
            providerId: "gemini")
        try await load(
            "<html><head>" + style + "</head><body>"
                + "<rich-textarea><div class='ql-editor'"
                + " contenteditable='true'>draft</div>"
                + "</rich-textarea>"
                + "<button aria-label='Send message'>"
                + "</button>"
                + "<button aria-label='Use microphone'>"
                + "</button>"
                + "<button type='submit' disabled></button>"
                + "<button hidden></button>"
                + "<button class='css-gone'></button>"
                + "</body></html>",
            into: web)
        let sendRaw = try await web.evaluateJavaScript(
            gemini.send) as? String ?? ""
        let sendData = Data(sendRaw.utf8)
        let send = try XCTUnwrap(
            JSONSerialization.jsonObject(with: sendData)
                as? [String: Any])
        XCTAssertEqual(send["r"] as? String, "no-send-btn",
                       "\(send)")
        XCTAssertEqual(send["btn_total"] as? Int, 5)
        XCTAssertEqual(send["btn_send_label"] as? Int, 1)
        XCTAssertEqual(send["btn_mic_label"] as? Int, 1)
        XCTAssertEqual(send["btn_disabled"] as? Int, 1)
        XCTAssertEqual(send["btn_hidden"] as? Int, 1)
        // hidden button also computes display:none.
        XCTAssertEqual(
            send["btn_computed_hidden"] as? Int, 2)
        XCTAssertEqual(send["btn_submit"] as? Int, 1)
        XCTAssertNotNil(send["visibility_state"] as? Int)
        XCTAssertNotNil(send["raf_count"] as? Int)
        let counts = WebSeatDiagPolicy
            .parseSendResult(sendRaw).counts
        XCTAssertEqual(counts["btn_total"], 5)
    }

    /// 357r B1: kicked latch is page-level. Consecutive
    /// wcGeminiBtnDiag calls schedule rAF only once, even
    /// after the callback completes; unavailable rAF is a
    /// no-op. Mirror Android diag357rGeminiRafKickPageLevelOnce.
    @MainActor
    func testDiag357rGeminiRafKickPageLevelOnce()
        async throws {
        let gemini = SiteSeatScripts.scriptSet(
            providerId: "gemini")
        let html = "<html><body><rich-textarea>"
            + "<div class='ql-editor' contenteditable='true'>"
            + "draft</div></rich-textarea>"
            + "<button aria-label='Send message'></button>"
            + "</body></html>"
        let web = try await loadedWebView(html)
        func schedules() async throws -> Int {
            try await web.evaluateJavaScript(
                "window.__rafSchedules || 0") as? Int ?? -1
        }

        // B1-1: callback stays pending across repeated
        // calls: schedules stay 1, pending 1, count 0, and
        // no second callback is ever registered. After the
        // callback runs, further calls still never schedule.
        _ = try await web.evaluateJavaScript(
            "window.__rafSchedules = 0;"
                + "window.__rafCbs = [];"
                + "window.requestAnimationFrame ="
                + " function (cb) { window.__rafSchedules++;"
                + " window.__rafCbs.push(cb); return 1; }; 0")
        let p1 = try await evalJSON(web, gemini.send)
        XCTAssertEqual(p1["raf_kicked"] as? Int, 0, "\(p1)")
        XCTAssertEqual(p1["raf_pending"] as? Int, 0)
        XCTAssertEqual(p1["raf_count"] as? Int, 0)
        for _ in 0..<3 {
            let diag = try await evalJSON(web, gemini.send)
            XCTAssertEqual(
                diag["raf_kicked"] as? Int, 1, "\(diag)")
            XCTAssertEqual(diag["raf_pending"] as? Int, 1)
            XCTAssertEqual(diag["raf_count"] as? Int, 0)
            let midSchedules = try await schedules()
            XCTAssertEqual(midSchedules, 1)
            let midCallbacks = try await web
                .evaluateJavaScript(
                    "window.__rafCbs.length") as? Int ?? -1
            XCTAssertEqual(midCallbacks, 1)
        }
        _ = try await web.evaluateJavaScript(
            "window.__rafCbs[0] && window.__rafCbs[0](); 0")
        for _ in 0..<2 {
            let diag = try await evalJSON(web, gemini.send)
            XCTAssertEqual(
                diag["raf_kicked"] as? Int, 1, "\(diag)")
            XCTAssertEqual(diag["raf_pending"] as? Int, 0)
            XCTAssertEqual(diag["raf_count"] as? Int, 1)
        }
        let totalSchedules = try await schedules()
        XCTAssertEqual(totalSchedules, 1)
        let totalCallbacks = try await web
            .evaluateJavaScript(
                "window.__rafCbs.length") as? Int ?? -1
        XCTAssertEqual(totalCallbacks, 1)
        XCTAssertEqual(
            WebSeatDiagPolicy.parseSendResult(
                "{\"raf_kicked\":1}").counts["raf_kicked"], 1)

        // Callback completes synchronously on first call.
        try await load(html, into: web)
        _ = try await web.evaluateJavaScript(
            "window.__rafSchedules = 0;"
                + "window.requestAnimationFrame ="
                + " function (cb) { window.__rafSchedules++;"
                + " cb(); return 1; }; 0")
        _ = try await evalJSON(web, gemini.send)
        let d2 = try await evalJSON(web, gemini.send)
        XCTAssertEqual(d2["raf_kicked"] as? Int, 1, "\(d2)")
        XCTAssertEqual(d2["raf_pending"] as? Int, 0)
        XCTAssertEqual(d2["raf_count"] as? Int, 1)
        let doneSchedules = try await schedules()
        XCTAssertEqual(doneSchedules, 1)

        // rAF unavailable: no throw, never kicked/pending.
        try await load(html, into: web)
        _ = try await web.evaluateJavaScript(
            "window.requestAnimationFrame = undefined; 0")
        for _ in 0..<2 {
            let diag = try await evalJSON(web, gemini.send)
            XCTAssertEqual(
                diag["r"] as? String, "no-send-btn", "\(diag)")
            XCTAssertEqual(diag["raf_kicked"] as? Int, 0)
            XCTAssertEqual(diag["raf_pending"] as? Int, 0)
            XCTAssertEqual(diag["raf_count"] as? Int, 0)
        }
    }

    /// Gemini Quill-shaped page: ql-blank + send state are the
    /// editor-internal signals; stale Quill text must fail insert.
    @MainActor
    func testGeminiDriverQuillStateInRealDOM() async throws {
        let html = """
        <html><body>
        <model-response><message-content>Gemini旧回复</message-content></model-response>
        <rich-textarea><div class="ql-editor ql-blank" contenteditable="true" style="width:300px;height:60px"><p><br></p></div></rich-textarea>
        <button aria-label="Send message" disabled style="width:60px;height:30px">Send</button>
        <script>
        const ce=document.querySelector('.ql-editor');
        const btn=document.querySelector('[aria-label="Send message"]');
        ce.__quill={getText:()=>ce.innerText};
        ce.addEventListener('input',()=>{
          const empty=ce.innerText.trim().length===0;
          ce.classList.toggle('ql-blank',empty); btn.disabled=empty;});
        </script></body></html>
        """
        let web = try await loadedWebView(html)
        let set = WebSeatScriptLibrary.builtinSet(driverId: "gemini-web")
        let question = "Gemini完整问题超过二十个字符逐字比对"
        let insert = try await evalJSON(web, set.insert(question: question))
        XCTAssertEqual(insert["ok"] as? Bool, true, "\(insert)")
        XCTAssertEqual(insert["editorOk"] as? Bool, true)
        // Internal state diverges from DOM text -> must not claim ok.
        _ = try await web.evaluateJavaScript(
            "document.querySelector('.ql-editor').__quill={getText:()=>'stale'}; true")
        let stale = try await evalJSON(web, set.insert(question: question))
        XCTAssertEqual(stale["exact"] as? Bool, true)
        XCTAssertEqual(stale["editorOk"] as? Bool, false)
        XCTAssertEqual(stale["ok"] as? Bool, false)
    }

    /// An editor that truncates to 20 chars must fail full compare.
    @MainActor
    func testInsertFailsWhenEditorTruncates() async throws {
        let html = """
        <html><body>
        <div id="prompt-textarea" contenteditable="true" style="width:300px;height:60px"></div>
        <button data-testid="send-button" disabled style="width:60px;height:30px">Send</button>
        <script>
        const ce=document.getElementById('prompt-textarea');
        const btn=document.querySelector('[data-testid="send-button"]');
        ce.addEventListener('input',()=>{
          if(ce.innerText.length>20) ce.innerText=ce.innerText.slice(0,20);
          btn.disabled=ce.innerText.trim().length===0;});
        </script></body></html>
        """
        let web = try await loadedWebView(html)
        let set = WebSeatScriptLibrary.builtinSet(driverId: "gpt-web")
        let insert = try await evalJSON(
            web, set.insert(question: "一二三四五六七八九十一二三四五六七八九十一二三四五"))
        XCTAssertEqual(insert["exact"] as? Bool, false, "\(insert)")
        XCTAssertEqual(insert["ok"] as? Bool, false)
    }

    @MainActor
    func testSharedFiveGoldenBehaviourMatchesBaseline358()
        async throws {
        // 358 返修阻断4：共享五家行为等价黄金夹具。
        // 期望值取拆分前基线 main
        // e0aa11a3cbf5e522ae7dd1c45a2d47537262bc9d
        // 在同一 DOM 夹具下执行五家 8 字段
        // (probe/focusProbe/insert/send/sendEnter/
        // confirm/extract/health) 的输出。删恒假死代码后
        // 生成脚本不再逐字相同；唯一已知惰性差异是 insert
        // 基线带 geminiDiag:null、现行共享模板省略该键
        // (解析端缺省与 null 等价，仅 Gemini 读它)。
        // iOS 基线 confirm 本就不带 rows 键，diag.rows
        // 仍断言；health.vis 随宿主窗口可见性变化
        // (SPM hidden / 模拟器 visible)，只断言取值域；
        // muse diag.rowTextLen 为 WebKit innerText
        // 长度 8（Android Rhino 夹具 innerText 为 7；
        // Android muse/qwen 夹具用 textarea 首选选择器）。
        // 真机 NOT_RUN。
        // 358返修B/C：每字段再断言输出对象键集合与基线
        // 完全一致（基线 8 字段返回对象键集合经对
        // e0aa11a3 构建代码核对：仅 insert 基线多
        // geminiDiag:null 一键，现行须严格 absent，
        // 不接受 NSNull；其余 7 字段键集合基线=现行，
        // iOS confirm 基线本就不带 rows），且键集合内
        // 每个确定性值都在下文逐项断言——即五家八字段
        // 完整输出（非抽样）对基线同夹具输出。宿主相关
        // 值（iw/ih 几何、focus、vis）断言类型/取值域
        // 并在此明示，不冒充黄金值；href/path 经夹具
        // baseURL 固定为与 Android 夹具同址后逐字断言。
        struct Golden {
            let msgsKnown: Bool
            let users: Int
            let diagRows: Int
            let diagReplies: Int
            let diagRowText: Int
            let visibleLen: Int
            let kids: Int
            let rowTextLen: Int
            let role: String
            let level: String
            let mainMd: Int
            let body: String
        }
        let counterScript = """
            <script>window.__clicks=0;window.__keys=[];
            document.addEventListener('DOMContentLoaded',
            function(){
            document.getElementById('sendBtn')
            .addEventListener('click',function(){
            window.__clicks++;});
            document.querySelector('[contenteditable="true"]')
            .addEventListener('keydown',function(e){
            window.__keys.push(e.type+':'+e.key);});});
            </script>
            """
        func page(_ main: String, _ composer: String,
                  _ sendLabel: String,
                  _ stopLabel: String,
                  sendClass: String = "") -> String {
            "<html><head><title>fixture</title>"
                + counterScript
                + "</head><body><main>" + main + "</main>"
                + composer
                + "<button id=\"sendBtn\" class=\"" + sendClass
                + "\" aria-label=\"" + sendLabel + "\"></button>"
                + "<button aria-label=\"" + stopLabel
                + "\"></button></body></html>"
        }
        let fixtures: [(String, String, Golden)] = [
            ("grok",
             page(
                "<div class=\"message-bubble\">"
                    + "<div class=\"markdown\">黄金回复358</div></div>",
                "<div class=\"ProseMirror\" "
                    + "contenteditable=\"true\" style=\"width:300px;height:60px\"></div>",
                "Submit", "Stop"),
             Golden(msgsKnown: false, users: 0, diagRows: 0,
                    diagReplies: 1, diagRowText: 1,
                    visibleLen: -1, kids: -1, rowTextLen: -1,
                    role: "", level: "replies", mainMd: 1,
                    body: "黄金回复358")),
            ("muse",
             page(
                "<div data-message-author-role=\"user\">"
                    + "<div class=\"markdown\">用户原话358</div></div>"
                    + "<div data-message-author-role=\"assistant\">"
                    + "<div class=\"markdown\">黄金回复358</div></div>",
                "<div contenteditable=\"true\" "
                    + "aria-label=\"message input\" style=\"width:300px;height:60px\"></div>",
                "Send", "Stop"),
             Golden(msgsKnown: true, users: 1, diagRows: 1,
                    diagReplies: 3, diagRowText: 2,
                    visibleLen: 7, kids: 1, rowTextLen: 8,
                    role: "assistant", level: "rows", mainMd: 2,
                    body: "用户原话358黄金回复358")),
            ("deepseek",
             page(
                "<div class=\"ds-markdown ds-markdown--block\">"
                    + "黄金回复358</div>",
                "<div id=\"chat-input\" "
                    + "contenteditable=\"true\" style=\"width:300px;height:60px\"></div>",
                "发送", "停止"),
             Golden(msgsKnown: false, users: 0, diagRows: 0,
                    diagReplies: 1, diagRowText: 0,
                    visibleLen: -1, kids: -1, rowTextLen: -1,
                    role: "", level: "replies", mainMd: 0,
                    body: "黄金回复358")),
            ("qwen",
             page(
                "<div data-role=\"assistant\">"
                    + "<div class=\"markdown\">黄金回复358</div></div>",
                "<div contenteditable=\"true\" "
                    + "aria-label=\"千问输入\" style=\"width:300px;height:60px\"></div>",
                "发送", "停止"),
             Golden(msgsKnown: false, users: 0, diagRows: 0,
                    diagReplies: 1, diagRowText: 1,
                    visibleLen: -1, kids: -1, rowTextLen: -1,
                    role: "", level: "replies", mainMd: 1,
                    body: "黄金回复358")),
            ("kimi",
             page(
                "<div class=\"segment-content-box\">"
                    + "<div class=\"markdown\">黄金回复358</div></div>",
                "<div class=\"chat-input-editor\" "
                    + "contenteditable=\"true\" style=\"width:300px;height:60px\"></div>",
                "发送", "停止", sendClass: "send-button"),
             Golden(msgsKnown: false, users: 0, diagRows: 0,
                    diagReplies: 1, diagRowText: 1,
                    visibleLen: -1, kids: -1, rowTextLen: -1,
                    role: "", level: "replies", mainMd: 1,
                    body: "黄金回复358")),
        ]
        func assertKeys(
            _ provider: String, _ field: String,
            _ obj: [String: Any], _ expected: Set<String>) {
            XCTAssertEqual(
                Set(obj.keys), expected,
                provider + " " + field + " key set")
        }
        func assertDiag(
            _ provider: String, _ exp: Golden,
            _ diag: [String: Any]?) {
            assertKeys(provider, "diag", diag ?? [:], [
                "composer", "send", "send_disabled", "stop",
                "users", "rows", "replies", "rowText",
                "strict", "fallback", "visibleLen", "kids",
                "rowTextLen", "role"])
            XCTAssertEqual(diag?["composer"] as? Int, 1,
                           provider + " diag.composer")
            XCTAssertEqual(diag?["send"] as? Int, 1,
                           provider + " diag.send")
            XCTAssertEqual(diag?["send_disabled"] as? Bool,
                           false, provider + " diag.send_disabled")
            XCTAssertEqual(diag?["stop"] as? Int, 1,
                           provider + " diag.stop")
            XCTAssertEqual(diag?["users"] as? Int, exp.users,
                           provider + " diag.users")
            XCTAssertEqual(diag?["rows"] as? Int, exp.diagRows,
                           provider + " diag.rows")
            XCTAssertEqual(diag?["replies"] as? Int,
                           exp.diagReplies,
                           provider + " diag.replies")
            XCTAssertEqual(diag?["rowText"] as? Int,
                           exp.diagRowText,
                           provider + " diag.rowText")
            XCTAssertEqual(diag?["strict"] as? Bool, false,
                           provider + " diag.strict")
            XCTAssertEqual(diag?["fallback"] as? Bool, false,
                           provider + " diag.fallback")
            XCTAssertEqual(diag?["visibleLen"] as? Int,
                           exp.visibleLen,
                           provider + " diag.visibleLen")
            XCTAssertEqual(diag?["kids"] as? Int, exp.kids,
                           provider + " diag.kids")
            XCTAssertEqual(diag?["rowTextLen"] as? Int,
                           exp.rowTextLen,
                           provider + " diag.rowTextLen")
            XCTAssertEqual(diag?["role"] as? String, exp.role,
                           provider + " diag.role")
        }
        let web = WKWebView(
            frame: CGRect(x: 0, y: 0, width: 390, height: 844))
        for (provider, html, exp) in fixtures {
            let set = SiteSeatScripts.scriptSet(
                providerId: provider)

            try await load(html, into: web,
                baseURL: URL(string:
                    "https://example.com/chat/fixture"))
            let probe = try await evalJSON(web, set.probe)
            assertKeys(provider, "probe", probe, [
                "href", "path", "composer", "visComposer",
                "sendPresent", "msgs", "msgsKnown", "tok",
                "iw", "ih"])
            XCTAssertEqual(
                probe["href"] as? String,
                "https://example.com/chat/fixture",
                provider + " probe.href")
            XCTAssertEqual(
                probe["path"] as? String, "/chat/fixture",
                provider + " probe.path")
            XCTAssertTrue(probe["iw"] is Int,
                          provider + " probe.iw host geometry")
            XCTAssertTrue(probe["ih"] is Int,
                          provider + " probe.ih host geometry")
            XCTAssertEqual(probe["composer"] as? Bool, true,
                           provider + " probe.composer \(probe)")
            XCTAssertEqual(probe["visComposer"] as? Bool, true,
                           provider + " probe.visComposer")
            XCTAssertEqual(probe["sendPresent"] as? Bool, true,
                           provider + " probe.sendPresent")
            XCTAssertEqual(probe["msgs"] as? Int, 1,
                           provider + " probe.msgs")
            XCTAssertEqual(probe["msgsKnown"] as? Bool,
                           exp.msgsKnown,
                           provider + " probe.msgsKnown")
            XCTAssertEqual(probe["tok"] as? String, "",
                           provider + " probe.tok")

            try await load(html, into: web,
                baseURL: URL(string:
                    "https://example.com/chat/fixture"))
            let focus = try await evalJSON(web, set.focusProbe)
            assertKeys(provider, "focusProbe", focus, ["ok"])
            XCTAssertEqual(focus["ok"] as? Bool, true,
                           provider + " focus.ok \(focus)")

            try await load(html, into: web,
                baseURL: URL(string:
                    "https://example.com/chat/fixture"))
            let insert = try await evalJSON(
                web, set.insert(question: "黄金问题358"))
            assertKeys(provider, "insert", insert, [
                "ok", "exact", "editorOk", "sendReady",
                "typed", "composer_len", "send_disabled",
                "quill_reachable", "quill_len", "actual",
                "diag"])
            XCTAssertEqual(insert["ok"] as? Bool, true,
                           provider + " insert.ok \(insert)")
            XCTAssertEqual(insert["exact"] as? Bool, true,
                           provider + " insert.exact")
            XCTAssertEqual(insert["editorOk"] as? Bool, true,
                           provider + " insert.editorOk")
            XCTAssertEqual(insert["sendReady"] as? Bool, true,
                           provider + " insert.sendReady")
            XCTAssertEqual(insert["typed"] as? Int, 7,
                           provider + " insert.typed")
            XCTAssertEqual(insert["composer_len"] as? Int, 7,
                           provider + " insert.composer_len")
            XCTAssertEqual(insert["send_disabled"] as? Bool,
                           false, provider + " insert.send_disabled")
            XCTAssertEqual(insert["quill_reachable"] as? Bool,
                           false,
                           provider + " insert.quill_reachable")
            XCTAssertEqual(insert["quill_len"] as? Int, -1,
                           provider + " insert.quill_len")
            XCTAssertEqual(insert["actual"] as? Int, 7,
                           provider + " insert.actual")
            // 358返修C：geminiDiag 严格 absent，
            // 基线 null/NSNull 不再接受。
            XCTAssertFalse(
                insert.keys.contains("geminiDiag"),
                provider + " insert.geminiDiag absent")
            XCTAssertNil(
                insert["geminiDiag"],
                provider + " insert.geminiDiag nil")
            assertDiag(provider, exp,
                       insert["diag"] as? [String: Any])

            try await load(html, into: web,
                baseURL: URL(string:
                    "https://example.com/chat/fixture"))
            let send = try await evalJSON(
                web,
                "JSON.stringify({r: (" + set.send
                    + "), clicks: window.__clicks})")
            assertKeys(provider, "send", send,
                       ["r", "clicks"])
            XCTAssertEqual(send["r"] as? String, "clicked",
                           provider + " send \(send)")
            XCTAssertEqual(send["clicks"] as? Int, 1,
                           provider + " send.clicks")

            try await load(html, into: web,
                baseURL: URL(string:
                    "https://example.com/chat/fixture"))
            let enter = try await evalJSON(
                web,
                "JSON.stringify({r: (" + set.sendEnter
                    + "), keys: window.__keys})")
            assertKeys(provider, "sendEnter", enter,
                       ["r", "keys"])
            XCTAssertEqual(enter["r"] as? String, "enter",
                           provider + " sendEnter \(enter)")
            XCTAssertEqual(enter["keys"] as? [String],
                           ["keydown:Enter"],
                           provider + " sendEnter.keys")

            try await load(html, into: web,
                baseURL: URL(string:
                    "https://example.com/chat/fixture"))
            let confirm = try await evalJSON(web, set.confirm)
            assertKeys(provider, "confirm", confirm, [
                "path", "blocks", "users",
                "composerPresent", "composerEmpty", "diag"])
            XCTAssertEqual(
                confirm["path"] as? String, "/chat/fixture",
                provider + " confirm.path")
            XCTAssertEqual(confirm["blocks"] as? Int, 1,
                           provider + " confirm.blocks \(confirm)")
            XCTAssertEqual(confirm["users"] as? Int, exp.users,
                           provider + " confirm.users")
            XCTAssertNil(confirm["rows"],
                         provider + " confirm.rows absent (iOS baseline)")
            XCTAssertEqual(confirm["composerPresent"] as? Bool,
                           true, provider + " confirm.composerPresent")
            XCTAssertEqual(confirm["composerEmpty"] as? Bool,
                           true, provider + " confirm.composerEmpty")
            assertDiag(provider, exp,
                       confirm["diag"] as? [String: Any])

            try await load(html, into: web,
                baseURL: URL(string:
                    "https://example.com/chat/fixture"))
            let extract = try await evalJSON(web, set.extract)
            assertKeys(provider, "extract", extract, [
                "stop", "stopStrong", "stopBtn",
                "generatingSr", "emptyPolls", "stallPolls",
                "candidates", "users", "rows", "level",
                "anchors", "diag", "path", "href"])
            XCTAssertEqual(
                extract["path"] as? String, "/chat/fixture",
                provider + " extract.path")
            XCTAssertEqual(
                extract["href"] as? String,
                "https://example.com/chat/fixture",
                provider + " extract.href")
            XCTAssertEqual(extract["stop"] as? Bool, true,
                           provider + " extract.stop \(extract)")
            XCTAssertEqual(extract["stopStrong"] as? Bool, true,
                           provider + " extract.stopStrong")
            XCTAssertEqual(extract["stopBtn"] as? Bool, true,
                           provider + " extract.stopBtn")
            XCTAssertEqual(extract["generatingSr"] as? Bool,
                           false, provider + " extract.generatingSr")
            XCTAssertEqual(extract["emptyPolls"] as? Int, 20,
                           provider + " extract.emptyPolls")
            XCTAssertEqual(extract["stallPolls"] as? Int,
                           2147483647,
                           provider + " extract.stallPolls")
            XCTAssertEqual(extract["candidates"] as? [String],
                           ["黄金回复358"],
                           provider + " extract.candidates")
            XCTAssertEqual(extract["users"] as? Int, exp.users,
                           provider + " extract.users")
            XCTAssertEqual(extract["rows"] as? Int, 1,
                           provider + " extract.rows")
            XCTAssertEqual(extract["level"] as? String,
                           exp.level, provider + " extract.level")
            let anchors = extract["anchors"] as? [String: Any]
            assertKeys(provider, "anchors", anchors ?? [:], [
                "turns", "dataTurn", "mainMd", "srOnly",
                "srAsst", "srUser", "segLens"])
            XCTAssertEqual(anchors?["turns"] as? Int, 0,
                           provider + " anchors.turns")
            XCTAssertEqual(anchors?["dataTurn"] as? Int, 0,
                           provider + " anchors.dataTurn")
            XCTAssertEqual(anchors?["mainMd"] as? Int,
                           exp.mainMd, provider + " anchors.mainMd")
            XCTAssertEqual(anchors?["srOnly"] as? Int, 0,
                           provider + " anchors.srOnly")
            XCTAssertEqual(anchors?["srAsst"] as? Int, 0,
                           provider + " anchors.srAsst")
            XCTAssertEqual(anchors?["srUser"] as? Int, 0,
                           provider + " anchors.srUser")
            XCTAssertEqual(
                (anchors?["segLens"] as? [Any])?.count, 0,
                provider + " anchors.segLens")
            assertDiag(provider, exp,
                       extract["diag"] as? [String: Any])

            try await load(html, into: web,
                baseURL: URL(string:
                    "https://example.com/chat/fixture"))
            let health = try await evalJSON(web, set.health)
            assertKeys(provider, "health", health, [
                "href", "title", "vis", "focus", "iw", "ih",
                "eds", "body"])
            XCTAssertEqual(
                health["href"] as? String,
                "https://example.com/chat/fixture",
                provider + " health.href")
            XCTAssertTrue(health["focus"] is Bool,
                          provider + " health.focus host")
            XCTAssertTrue(health["iw"] is Int,
                          provider + " health.iw host geometry")
            XCTAssertTrue(health["ih"] is Int,
                          provider + " health.ih host geometry")
            XCTAssertEqual(health["title"] as? String, "fixture",
                           provider + " health.title \(health)")
            XCTAssertTrue(
                health["vis"] as? String == "visible"
                    || health["vis"] as? String == "hidden",
                provider + " health.vis \(health)")
            XCTAssertEqual(health["eds"] as? Int, 1,
                           provider + " health.eds")
            XCTAssertEqual(health["body"] as? String, exp.body,
                           provider + " health.body")
        }
    }

    /// 359 GPT: health-gate composer is DOM evidence
    /// (enabled, no explicit hidden mark); a CSS-hidden
    /// (computed) ancestor only drops visComposer, it
    /// no longer false-kills the gate or the extract
    /// candidate. Visible login form / risk banner
    /// still close the gate; explicitly hidden
    /// assistant rows are never candidates.
    @MainActor
    func testGpt359DomHealthAndExtract() async throws {
        let gpt = SiteSeatScripts.scriptSet(providerId: "gpt")
        let style = "<style>.css-gone{display:none}"
            + ".vis-gone{visibility:hidden}</style>"
        func page(_ inner: String) -> String {
            "<html><head>" + style + "</head><body>"
                + inner + "</body></html>"
        }
        let composer = "<div id='prompt-textarea'"
            + " contenteditable='true'></div>"
        // Computed-hidden ancestor, DOM present.
        let web = try await loadedWebView(page(
            "<div class='vis-gone'>"
            + "<div data-message-author-role='user'>"
            + "<p>短口令问题</p></div>"
            + "<div data-message-author-role='assistant'>"
            + "<div class='markdown'>GPT359-OK</div></div>"
            + composer + "</div>"))
        var probe = try await evalJSON(web, gpt.probe)
        XCTAssertEqual(probe["composer"] as? Bool, true,
                       "\(probe)")
        XCTAssertEqual(probe["anyComposer"] as? Bool, true,
                       "\(probe)")
        XCTAssertEqual(probe["visComposer"] as? Bool, false,
                       "\(probe)")
        XCTAssertEqual(probe["loginForm"] as? Bool, false,
                       "\(probe)")
        var extract = try await evalJSON(web, gpt.extract)
        var cands = extract["candidates"] as? [String] ?? []
        XCTAssertTrue(
            cands.contains { $0.contains("GPT359-OK") },
            "\(extract)")
        // Visible login form closes the gate.
        try await load(page(
            "<form><span>Log in</span>"
            + "<input type='email'>"
            + "<input type='password'></form>"
            + composer), into: web)
        probe = try await evalJSON(web, gpt.probe)
        XCTAssertEqual(probe["composer"] as? Bool, false,
                       "\(probe)")
        XCTAssertEqual(probe["loginForm"] as? Bool, true,
                       "\(probe)")
        // Risk banner closes the gate.
        try await load(page(
            "<div role='alert'>Unusual activity detected</div>"
            + composer), into: web)
        probe = try await evalJSON(web, gpt.probe)
        XCTAssertEqual(probe["composer"] as? Bool, false,
                       "\(probe)")
        XCTAssertEqual(probe["risk"] as? Bool, true,
                       "\(probe)")
        // Explicitly hidden assistant: no candidate.
        try await load(page(
            "<div hidden>"
            + "<div data-message-author-role='assistant'>"
            + "<div class='markdown'>隐藏回复不应出现</div>"
            + "</div></div>" + composer), into: web)
        extract = try await evalJSON(web, gpt.extract)
        cands = extract["candidates"] as? [String] ?? []
        XCTAssertTrue(cands.isEmpty, "\(extract)")
        // User-only page: zero candidates, no guessing.
        try await load(page(
            "<div data-message-author-role='user'>"
            + "<p>只有用户行</p></div>" + composer),
            into: web)
        extract = try await evalJSON(web, gpt.extract)
        cands = extract["candidates"] as? [String] ?? []
        XCTAssertTrue(cands.isEmpty, "\(extract)")
        XCTAssertEqual(extract["users"] as? Int, 1,
                       "\(extract)")
        // 360r B2: stylesheet display:none !important on
        // the composer or an ancestor is never picked by
        // the explicit fallback.
        for inner in [
            "<div id='prompt-textarea' contenteditable='true'"
                + " class='css-gone'></div>",
            "<div class='css-gone'>" + composer + "</div>",
        ] {
            try await load(page(inner), into: web)
            probe = try await evalJSON(web, gpt.probe)
            XCTAssertEqual(probe["composer"] as? Bool, false,
                           "\(probe)")
            XCTAssertEqual(
                probe["composerEnabled"] as? Bool, false,
                "\(probe)")
            XCTAssertEqual(probe["anyComposer"] as? Bool, true,
                           "\(probe)")
            XCTAssertEqual(probe["gptCeDom"] as? Int, 0,
                           "\(probe)")
            XCTAssertTrue(
                (probe["gptRejCssHidden"] as? Int ?? 0) >= 1,
                "\(probe)")
        }
    }

    /// 359 Doubao confirm latch in a real DOM: TYPE exact
    /// arms the baseline, SEND marks clicked + installs the
    /// MutationObserver latch, CONFIRM accepts transition
    /// evidence only (cleared / generating newly present /
    /// new receive row), never an unsent draft with only an
    /// old assistant row or a never-typed empty composer.
    @MainActor
    func testDoubaoConfirmLatch359RealDOM() async throws {
        let doubao = SiteSeatScripts.scriptSet(providerId: "doubao")
        let head = "<html><body>"
            + "<div data-testid='receive_message'>"
            + "<div data-testid='message_text_content'>旧回复</div></div>"
            + "<div class='ProseMirror' contenteditable='true' "
            + "data-placeholder='发消息或按住说话'>359口令测试</div>"
        // Positive: stale draft, generating newly present.
        var web = try await loadedWebView(
            head
            + "<button aria-label='发送' onclick=\""
            + "var s=document.createElement('button');"
            + "s.setAttribute('aria-label','停止生成');"
            + "document.body.appendChild(s)\"></button>"
            + "</body></html>")
        var ins = try await evalJSON(
            web, doubao.insert(question: "359口令测试"))
        XCTAssertEqual(ins["ok"] as? Bool, true, "\(ins)")
        var sent = try await web.evaluateJavaScript(doubao.send)
            as? String
        XCTAssertEqual(sent, "clicked")
        var cf = try await evalJSON(web, doubao.confirm)
        XCTAssertEqual(cf["composerEmpty"] as? Bool, false, "\(cf)")
        XCTAssertEqual(cf["evidenceKind"] as? String,
                       "generating", "\(cf)")
        XCTAssertEqual(cf["users"] as? Int, 1, "\(cf)")
        XCTAssertEqual(cf["sentEvidence"] as? Bool, true, "\(cf)")
        // Positive: composer cleared, users lag 0.
        web = try await loadedWebView(
            head
            + "<button aria-label='发送' onclick=\""
            + "document.querySelector('.ProseMirror')"
            + ".textContent=''\">"
            + "</button></body></html>")
        ins = try await evalJSON(
            web, doubao.insert(question: "359口令测试"))
        XCTAssertEqual(ins["ok"] as? Bool, true, "\(ins)")
        sent = try await web.evaluateJavaScript(doubao.send)
            as? String
        XCTAssertEqual(sent, "clicked")
        cf = try await evalJSON(web, doubao.confirm)
        XCTAssertEqual(cf["composerEmpty"] as? Bool, true, "\(cf)")
        XCTAssertEqual(cf["users"] as? Int, 0, "\(cf)")
        XCTAssertEqual(cf["sentEvidence"] as? Bool, true, "\(cf)")
        // Negative: click does nothing, draft + old row only.
        web = try await loadedWebView(
            head
            + "<button aria-label='发送'></button>"
            + "</body></html>")
        ins = try await evalJSON(
            web, doubao.insert(question: "359口令测试"))
        XCTAssertEqual(ins["ok"] as? Bool, true, "\(ins)")
        sent = try await web.evaluateJavaScript(doubao.send)
            as? String
        XCTAssertEqual(sent, "clicked")
        cf = try await evalJSON(web, doubao.confirm)
        XCTAssertEqual(cf["composerEmpty"] as? Bool, false, "\(cf)")
        XCTAssertEqual(cf["sentEvidence"] as? Bool, false, "\(cf)")
        XCTAssertEqual(cf["users"] as? Int, 0, "\(cf)")
        XCTAssertEqual(cf["blocks"] as? Int, 1, "\(cf)")
        // Negative: never-typed empty composer (planted arm).
        web = try await loadedWebView(
            "<html><body>"
            + "<div class='ProseMirror' contenteditable='true'>"
            + "</div></body></html>")
        _ = try await web.evaluateJavaScript(
            "window.__wcDbArm = {typed: 0, qLen: 0, rows0: 0,"
            + " blocks0: 0, users0: 0, stop0: 0, clicked: 1,"
            + " latch: '', obs: null, at: Date.now()}")
        cf = try await evalJSON(web, doubao.confirm)
        XCTAssertEqual(cf["composerEmpty"] as? Bool, false, "\(cf)")
        XCTAssertEqual(cf["sentEvidence"] as? Bool, false, "\(cf)")
    }

    /// 361: provider truly sent/replied but confirm
    /// saw users=0/generating=0. A new prompt row
    /// outside composer/receive confirms even with a
    /// stale draft; an old identical prompt row alone
    /// never confirms.
    @MainActor
    func testDoubao361PromptRowConfirm() async throws {
        let doubao = SiteSeatScripts.scriptSet(providerId: "doubao")
        let head = "<html><body>"
            + "<div data-testid='receive_message'>"
            + "<div data-testid='message_text_content'>旧回复</div></div>"
            + "<div class='ProseMirror' contenteditable='true' "
            + "data-placeholder='发消息或按住说话'>361口令</div>"
        var web = try await loadedWebView(
            head
            + "<button aria-label='发送' onclick=\""
            + "var u=document.createElement('div');"
            + "u.setAttribute('data-testid','message_text_content');"
            + "u.textContent='361口令';document.body.appendChild(u);"
            + "var r=document.createElement('div');"
            + "r.setAttribute('data-testid','receive_message');"
            + "var t=document.createElement('div');"
            + "t.setAttribute('data-testid','message_text_content');"
            + "t.textContent='361回复';r.appendChild(t);"
            + "document.body.appendChild(r)\"></button>"
            + "</body></html>")
        var ins = try await evalJSON(
            web, doubao.insert(question: "361口令"))
        XCTAssertEqual(ins["ok"] as? Bool, true, "\(ins)")
        var sent = try await web.evaluateJavaScript(doubao.send)
            as? String
        XCTAssertEqual(sent, "clicked")
        var cf = try await evalJSON(web, doubao.confirm)
        XCTAssertEqual(cf["sentEvidence"] as? Bool, true, "\(cf)")
        let ex = try await evalJSON(web, doubao.extract)
        let cands = ex["candidates"] as? [String] ?? []
        XCTAssertTrue(cands.contains("361回复"), "\(ex)")
        // Negative: old identical prompt row, click no-op.
        web = try await loadedWebView(
            "<html><body>"
            + "<div><div data-testid='message_text_content'>361口令</div></div>"
            + "<div data-testid='receive_message'>"
            + "<div data-testid='message_text_content'>旧回复</div></div>"
            + "<div class='ProseMirror' contenteditable='true'>361口令</div>"
            + "<button aria-label='发送'></button>"
            + "</body></html>")
        ins = try await evalJSON(
            web, doubao.insert(question: "361口令"))
        XCTAssertEqual(ins["ok"] as? Bool, true, "\(ins)")
        sent = try await web.evaluateJavaScript(doubao.send)
            as? String
        XCTAssertEqual(sent, "clicked")
        cf = try await evalJSON(web, doubao.confirm)
        XCTAssertEqual(cf["sentEvidence"] as? Bool, false, "\(cf)")
    }

    /// 361: Gemini user row is a plain main line (no
    /// user-query node at poll time). New prompt line
    /// confirms (userMatch + users growth) and the
    /// reply after it extracts; old line alone never
    /// confirms.
    @MainActor
    func testGemini361MainPromptLineConfirm() async throws {
        let gemini = SiteSeatScripts.scriptSet(providerId: "gemini")
        func page(extra: String, onclick: String) -> String {
            "<html><body><main>" + extra + "</main>"
            + "<rich-textarea>"
            + "<div class='ql-editor' contenteditable='true'>"
            + "<p>NEW361Q</p></div></rich-textarea>"
            + "<button aria-label='Send message' onclick=\""
            + onclick + "\"></button>"
            + "<script>"
            + "const ce=document.querySelector('.ql-editor');"
            + "ce.__quill={getText:()=>'NEW361Q\\n',"
            + "setText:()=>{},getLength:()=>8,"
            + "insertText:()=>{},deleteText:()=>{},"
            + "setSelection:()=>{},focus:()=>{}};"
            + "</script></body></html>"
        }
        var web = try await loadedWebView(page(
            extra: "<div>OLD361</div>",
            onclick: "var m=document.querySelector('main');"
            + "var u=document.createElement('div');"
            + "u.textContent='NEW361Q';m.appendChild(u);"
            + "var r=document.createElement('div');"
            + "r.textContent='REPLY361';m.appendChild(r)"))
        var ins = try await evalJSON(
            web, gemini.insert(question: "NEW361Q"))
        XCTAssertEqual(ins["ok"] as? Bool, true, "\(ins)")
        _ = try await evalJSON(web, gemini.send)
        var cf = try await evalJSON(
            web, gemini.confirmFor(question: "NEW361Q", beforeUsers: 0))
        XCTAssertEqual(cf["userMatch"] as? Bool, true, "\(cf)")
        XCTAssertGreaterThan(
            (cf["users"] as? NSNumber)?.intValue ?? 0, 0, "\(cf)")
        let ex = try await evalJSON(web, gemini.extract)
        let cands = ex["candidates"] as? [String] ?? []
        XCTAssertTrue(
            cands.contains { $0.contains("REPLY361") }, "\(ex)")
        // Negative: old identical prompt line, click no-op.
        web = try await loadedWebView(page(
            extra: "<div>NEW361Q</div>", onclick: ""))
        ins = try await evalJSON(
            web, gemini.insert(question: "NEW361Q"))
        XCTAssertEqual(ins["ok"] as? Bool, true, "\(ins)")
        _ = try await evalJSON(web, gemini.send)
        cf = try await evalJSON(
            web, gemini.confirmFor(question: "NEW361Q", beforeUsers: 0))
        XCTAssertEqual(cf["userMatch"] as? Bool, false, "\(cf)")
    }

    /// 359: mic-only page (357 rAF-frozen shape, no
    /// send button in DOM) submits via editor Enter,
    /// escalates to host Enter with no evidence, and
    /// never clicks the mic or double-fires.
    @MainActor
    func testGemini359MicOnlyAltEnterEscalation() async throws {
        let gemini = SiteSeatScripts.scriptSet(providerId: "gemini")
        let web = try await loadedWebView(
            "<html><body><rich-textarea>"
            + "<div class='ql-editor' contenteditable='true'>"
            + "<p>GEMINI359-OFF-OK</p></div></rich-textarea>"
            + "<button aria-label='Use microphone'></button>"
            + "<script>"
            + "const ce=document.querySelector('.ql-editor');"
            + "const host=document.querySelector('rich-textarea');"
            + "let text='GEMINI359-OFF-OK\\n';"
            + "ce.__quill={getText:()=>text,"
            + "setText:(t)=>{text=t;},"
            + "getLength:()=>text.length,"
            + "insertText:(i,t)=>{text=text.slice(0,i)+t+text.slice(i);},"
            + "deleteText:(i,n)=>{text=text.slice(0,i)+text.slice(i+n);},"
            + "setSelection:()=>{},focus:()=>{}};"
            + "window.__micClicks=0;"
            + "document.querySelector('button')"
            + ".addEventListener('click',()=>{window.__micClicks++;});"
            + "window.__ceKeys=0;window.__hostKeys=0;"
            + "ce.addEventListener('keydown',e=>{"
            + "if(e.key==='Enter'&&e.target===ce)window.__ceKeys++;});"
            + "host.addEventListener('keydown',e=>{"
            + "if(e.key==='Enter'&&e.target===host)window.__hostKeys++;});"
            + "</script></body></html>")
        var rs: [String] = []
        var stages: [Int] = []
        for _ in 0..<10 {
            let diag = try await evalJSON(web, gemini.send)
            rs.append(diag["r"] as? String ?? "?")
            stages.append((diag["submit_stage"] as? NSNumber)?.intValue ?? -1)
        }
        XCTAssertEqual(rs, Array(repeating: "no-send-btn", count: 10))
        XCTAssertEqual(stages, [2, 2, 2, 2, 3, 3, 3, 8, 8, 8])
        let micClicks = try await web
            .evaluateJavaScript("window.__micClicks") as? Int
        XCTAssertEqual(micClicks, 0)
        let ceKeys = try await web
            .evaluateJavaScript("window.__ceKeys") as? Int
        let hostKeys = try await web
            .evaluateJavaScript("window.__hostKeys") as? Int
        XCTAssertEqual(ceKeys, 1)
        XCTAssertEqual(hostKeys, 1)
    }

    /// 359: send button clicked but nothing submits
    /// (356 shape) escalates to host Enter exactly
    /// once across the 10 send polls + sendEnter;
    /// empty draft and generating never fire.
    @MainActor
    func testGemini359ClickedNotSubmittedAndGuards() async throws {
        let gemini = SiteSeatScripts.scriptSet(providerId: "gemini")
        let web = try await loadedWebView(
            "<html><body><rich-textarea>"
            + "<div class='ql-editor' contenteditable='true'>"
            + "<p>hello359</p></div></rich-textarea>"
            + "<button aria-label='Send message'></button>"
            + "<script>"
            + "const ce=document.querySelector('.ql-editor');"
            + "const host=document.querySelector('rich-textarea');"
            + "ce.__quill={getText:()=>'hello359\\n',setText:()=>{}};"
            + "window.__clicks=0;window.__hostKeys=0;"
            + "document.querySelector('button')"
            + ".addEventListener('click',()=>{window.__clicks++;});"
            + "host.addEventListener('keydown',e=>{"
            + "if(e.key==='Enter'&&e.target===host)window.__hostKeys++;});"
            + "</script></body></html>")
        for _ in 0..<10 {
            let diag = try await evalJSON(web, gemini.send)
            XCTAssertEqual(diag["r"] as? String, "no-send-btn", "\(diag)")
        }
        let enterDiag = try await evalJSON(web, gemini.sendEnter)
        XCTAssertEqual(enterDiag["r"] as? String, "no-send-btn", "\(enterDiag)")
        let clicks = try await web
            .evaluateJavaScript("window.__clicks") as? Int
        let hostKeys = try await web
            .evaluateJavaScript("window.__hostKeys") as? Int
        XCTAssertEqual(clicks, 1)
        XCTAssertEqual(hostKeys, 1)

        // Empty draft: blocked, no click, no Enter.
        try await load(
            "<html><body><rich-textarea>"
            + "<div class='ql-editor ql-blank' contenteditable='true'>"
            + "<p><br></p></div></rich-textarea>"
            + "<button aria-label='Send message'></button>"
            + "<script>window.__clicks=0;"
            + "document.querySelector('button')"
            + ".addEventListener('click',()=>{window.__clicks++;});"
            + "</script></body></html>", into: web)
        var diag = try await evalJSON(web, gemini.send)
        XCTAssertEqual(diag["r"] as? String, "no-send-btn", "\(diag)")
        diag = try await evalJSON(web, gemini.sendEnter)
        XCTAssertEqual(diag["r"] as? String, "no-send-btn", "\(diag)")
        let emptyClicks = try await web
            .evaluateJavaScript("window.__clicks") as? Int
        XCTAssertEqual(emptyClicks, 0)

        // Generating (stop control present): blocked.
        try await load(
            "<html><body><rich-textarea>"
            + "<div class='ql-editor' contenteditable='true'>"
            + "<p>hello359</p></div></rich-textarea>"
            + "<button aria-label='Send message'></button>"
            + "<button aria-label='Stop response'></button>"
            + "<script>window.__clicks=0;"
            + "document.querySelectorAll('button')[0]"
            + ".addEventListener('click',()=>{window.__clicks++;});"
            + "</script></body></html>", into: web)
        diag = try await evalJSON(web, gemini.send)
        XCTAssertEqual(diag["r"] as? String, "no-send-btn", "\(diag)")
        let genClicks = try await web
            .evaluateJavaScript("window.__clicks") as? Int
        XCTAssertEqual(genClicks, 0)
    }


    /// 359 stage9 blocker: click, Enter and form
    /// submit all ineffective stays unconfirmed
    /// (stage 8), never clicked.
    @MainActor
    func testGemini359AllIneffectiveUnconfirmed() async throws {
        let gemini = SiteSeatScripts.scriptSet(providerId: "gemini")
        let web = try await loadedWebView(
            "<html><body><form><rich-textarea>"
            + "<div class='ql-editor' contenteditable='true'>"
            + "<p>hello359</p></div></rich-textarea></form>"
            + "<button aria-label='Send message'></button>"
            + "<script>"
            + "const ce=document.querySelector('.ql-editor');"
            + "ce.__quill={getText:()=>'hello359\\n',setText:()=>{}};"
            + "window.__clicks=0;window.__submits=0;"
            + "document.querySelector('button')"
            + ".addEventListener('click',()=>{window.__clicks++;});"
            + "document.querySelector('form')"
            + ".addEventListener('submit',e=>{e.preventDefault();"
            + "window.__submits++;});"
            + "</script></body></html>")
        var lastStage = -1
        for _ in 0..<14 {
            let diag = try await evalJSON(web, gemini.send)
            XCTAssertEqual(diag["r"] as? String, "no-send-btn", "\(diag)")
            XCTAssertEqual(
                (diag["submit_evidence"] as? NSNumber)?.intValue, 0)
            lastStage = (diag["submit_stage"] as? NSNumber)?.intValue ?? -1
        }
        XCTAssertEqual(lastStage, 8)
        let clicks = try await web
            .evaluateJavaScript("window.__clicks") as? Int
        XCTAssertEqual(clicks, 1)
        let submits = try await web
            .evaluateJavaScript("window.__submits") as? Int
        XCTAssertEqual(submits, 1)
    }

    /// 359 B1: composer removed after the click,
    /// with no other evidence, is unconfirmed
    /// (stage 8), never clicked.
    @MainActor
    func testGemini359ComposerRemovedUnconfirmed() async throws {
        let gemini = SiteSeatScripts.scriptSet(providerId: "gemini")
        let web = try await loadedWebView(
            "<html><body><rich-textarea>"
            + "<div class='ql-editor' contenteditable='true'>"
            + "<p>hello359</p></div></rich-textarea>"
            + "<button aria-label='Send message'></button>"
            + "<script>"
            + "const ce=document.querySelector('.ql-editor');"
            + "ce.__quill={getText:()=>'hello359\\n',setText:()=>{}};"
            + "window.__clicks=0;"
            + "document.querySelector('button')"
            + ".addEventListener('click',()=>{window.__clicks++;});"
            + "</script></body></html>")
        var stages: [Int] = []
        for i in 0..<4 {
            if i == 1 {
                _ = try await web.evaluateJavaScript(
                    "document.querySelector('rich-textarea').remove()")
            }
            let diag = try await evalJSON(web, gemini.send)
            XCTAssertEqual(diag["r"] as? String, "no-send-btn", "\(diag)")
            XCTAssertEqual(
                (diag["submit_evidence"] as? NSNumber)?.intValue, 0)
            stages.append(
                (diag["submit_stage"] as? NSNumber)?.intValue ?? -1)
        }
        XCTAssertEqual(stages, [1, 8, 8, 8])
        let clicks = try await web
            .evaluateJavaScript("window.__clicks") as? Int
        XCTAssertEqual(clicks, 1)
    }

    /// 359 B1-1: once evidence confirms the send
    /// (stage 9), the 5000ms latch expiry must not
    /// clear it. Age the latch far past the expiry
    /// and keep polling: still clicked/stage 9,
    /// with the composer emptied and then removed,
    /// and no re-trigger.
    @MainActor
    func testGemini359Stage9SurvivesTimeout() async throws {
        let gemini = SiteSeatScripts.scriptSet(providerId: "gemini")
        let web = try await loadedWebView(
            "<html><body><rich-textarea>"
            + "<div class='ql-editor' contenteditable='true'>"
            + "<p>hello359</p></div></rich-textarea>"
            + "<button aria-label='Send message'></button>"
            + "<script>"
            + "const ce=document.querySelector('.ql-editor');"
            + "ce.__quill={getText:()=>'hello359\\n',setText:()=>{}};"
            + "window.__clicks=0;"
            + "document.querySelector('button')"
            + ".addEventListener('click',()=>{window.__clicks++;});"
            + "</script></body></html>")
        var results: [String] = []
        var stages: [Int] = []
        var evidence: [Int] = []
        for i in 0..<5 {
            if i == 1 {
                _ = try await web.evaluateJavaScript(
                    "document.querySelector('.ql-editor')"
                    + ".innerHTML='<p><br></p>'")
            }
            if i == 2 || i == 4 {
                _ = try await web.evaluateJavaScript(
                    "window.__wcGeminiSubmit.at-=60000")
            }
            if i == 3 {
                _ = try await web.evaluateJavaScript(
                    "document.querySelector('rich-textarea')"
                    + ".remove();"
                    + "window.__wcGeminiSubmit.at-=60000")
            }
            let diag = try await evalJSON(web, gemini.send)
            results.append(diag["r"] as? String ?? "?")
            stages.append(
                (diag["submit_stage"] as? NSNumber)?.intValue ?? -1)
            evidence.append(
                (diag["submit_evidence"] as? NSNumber)?.intValue ?? -1)
        }
        XCTAssertEqual(
            results,
            ["no-send-btn", "clicked", "clicked",
             "clicked", "clicked"])
        XCTAssertEqual(stages, [1, 9, 9, 9, 9])
        XCTAssertEqual(evidence, [0, 1, 1, 1, 1])
        let clicks = try await web
            .evaluateJavaScript("window.__clicks") as? Int
        XCTAssertEqual(clicks, 1)
        let latchStage = try await web
            .evaluateJavaScript(
                "window.__wcGeminiSubmit.stage") as? Int
        XCTAssertEqual(latchStage, 9)
    }

    /// 359 Claude: ancestor computed-hidden editor is
    /// degraded-picked only in a hidden/unfocused
    /// document with strong identity and no hard
    /// marks; same DOM bright stays dead.
    @MainActor
    func testClaude359DegradedAncestorComputed() async throws {
        let body = "<div class='gone'>"
            + "<div class='ProseMirror' contenteditable='true' "
            + "aria-label='Write your prompt to Claude'>"
            + "</div></div>"
        let style = "<style>.gone{display:none}</style>"
        let web = try await loadedWebView(
            "<html><head>" + style + "</head><body>" + body
            + "<script>Object.defineProperty(document,"
            + "'visibilityState',{get:()=>'hidden'});"
            + "Object.defineProperty(document,'hasFocus',"
            + "{value:()=>false});</script></body></html>")
        var probe = try await evalJSON(
            web, ClaudeSeatScripts.probe)
        XCTAssertEqual(probe["composer"] as? Bool, true,
                       "\(probe)")
        XCTAssertEqual(
            probe["degradedComposer"] as? Bool, true,
            "\(probe)")
        XCTAssertEqual(probe["usableCount"] as? Int, 0,
                       "\(probe)")
        try await load(
            "<html><head>" + style + "</head><body>" + body
            + "<script>Object.defineProperty(document,"
            + "'visibilityState',{get:()=>'visible'});"
            + "Object.defineProperty(document,'hidden',"
            + "{get:()=>false});"
            + "Object.defineProperty(document,'hasFocus',"
            + "{value:()=>true});</script></body></html>",
            into: web)
        probe = try await evalJSON(
            web, ClaudeSeatScripts.probe)
        XCTAssertEqual(probe["composer"] as? Bool, false,
                       "\(probe)")
    }

    @MainActor
    private func loadedWebView(_ html: String) async throws -> WKWebView {
        let web = WKWebView(frame: CGRect(x: 0, y: 0, width: 390, height: 844))
        try await load(html, into: web)
        return web
    }

    /// 330r4: reuse one WebView across fixtures; every load is
    /// bounded so a wedged navigation fails fast instead of
    /// hanging the whole simulator suite.
    @MainActor
    private func load(
        _ html: String, into web: WKWebView,
        baseURL: URL? = nil) async throws {
        let delegate = LoadWaiter()
        web.navigationDelegate = delegate
        web.loadHTMLString(html, baseURL: baseURL)
        try await delegate.wait()
    }

    @MainActor
    private func evalJSON(_ web: WKWebView, _ js: String) async throws -> [String: Any] {
        let raw = try await withThrowingTaskGroup(of: String.self) { group in
            group.addTask { @MainActor in
                try await web.evaluateJavaScript(js) as? String ?? "{}"
            }
            group.addTask {
                try await Task.sleep(nanoseconds: 10_000_000_000)
                throw NSError(domain: "WebSeatTests.eval", code: -1,
                              userInfo: [NSLocalizedDescriptionKey: "evaluateJavaScript timed out after 10s"])
            }
            defer { group.cancelAll() }
            return try await group.next() ?? "{}"
        }
        let data = Data(raw.utf8)
        return (try JSONSerialization.jsonObject(with: data) as? [String: Any]) ?? [:]
    }

    @MainActor
    func testHiddenSeatWebViewForbidsKeyboardVisibleLoginAllows() {
        let webView = WebSeatWebView(frame: .zero)
        XCTAssertFalse(webView.keyboardAllowed)
        #if os(iOS)
        XCTAssertFalse(webView.canBecomeFirstResponder)
        XCTAssertNil(webView.inputAccessoryView)
        webView.keyboardAllowed = true
        XCTAssertTrue(webView.canBecomeFirstResponder)
        webView.keyboardAllowed = false
        XCTAssertFalse(webView.canBecomeFirstResponder)
        XCTAssertNil(webView.inputAccessoryView)
        #endif
    }

    func testBlurScriptActuallyBlursActiveElement() {
        // Run the real script against a fake DOM: after a
        // confirmed send the composer must lose DOM focus.
        let context = JSContext()!
        context.evaluateScript("""
            var document = { body: { tag: 'body' }, activeElement: null };
            document.activeElement = {
                tag: 'composer',
                blur: function() { document.activeElement = document.body; }
            };
            """)
        let result = context.evaluateScript(webSeatBlurScript)?.toString()
        XCTAssertEqual(result, "blurred")
        XCTAssertEqual(
            context.evaluateScript("document.activeElement.tag")?.toString(), "body")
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
}

// MARK: - Self-service add-a-site (custom catalog entries)

final class WebSeatCustomSiteTests: XCTestCase {

    func testCustomSiteValidation() {
        let blank = WebSeatCustomSite.validated(id: "c1", name: "  ", homeText: "https://example.com", loginText: "")
        XCTAssertNil(blank.site)
        XCTAssertNotNil(blank.error)

        let noScheme = WebSeatCustomSite.validated(id: "c1", name: "测试站", homeText: "example.com/chat", loginText: "")
        XCTAssertNil(noScheme.site)

        let badScheme = WebSeatCustomSite.validated(id: "c1", name: "测试站", homeText: "ftp://example.com/chat", loginText: "")
        XCTAssertNil(badScheme.site)

        let ok = WebSeatCustomSite.validated(id: "c1", name: " 测试站 ", homeText: " https://example.com/chat ", loginText: "")
        XCTAssertNotNil(ok.site)
        XCTAssertEqual(ok.site?.name, "测试站")
        XCTAssertEqual(ok.site?.homeURL.absoluteString, "https://example.com/chat")
        // Empty login URL falls back to the home URL.
        XCTAssertEqual(ok.site?.loginURL, ok.site?.homeURL)
        XCTAssertEqual(ok.site?.displayName, "测试站（网页版）")
    }

    func testCustomStoreCRUDAndSeparation() throws {
        let data = try LocalData.inMemory()
        let store = WebSeatStore(kv: data.kv)
        let builtin = WebSeatRecord(
            seatId: "claude-web-ab12", site: .claude, dataStoreId: "DS-1")
        try store.saveSeat(builtin)

        let (site, error) = WebSeatCustomSite.validated(
            id: "custom-1", name: "测试站",
            homeText: "https://example.com/chat", loginText: "https://example.com/login")
        XCTAssertNil(error)
        try store.saveCustomSite(site!)
        XCTAssertEqual(try store.listCustomSites().map { $0.id }, ["custom-1"])

        var customSeat = WebSeatRecord(
            seatId: "generic-web-cd34", customSite: site!,
            platformAgentId: "web-custom-0001", dataStoreId: "DS-2")
        customSeat.channelIds = ["chan-1"]
        try store.saveSeat(customSeat)
        XCTAssertEqual(try store.listSeats().count, 2)

        // The custom record resolves through the store to a
        // generic-driver resolved site; the built-in resolves to
        // its own driver, untouched.
        let resolved = store.resolvedSite(for: customSeat)
        XCTAssertEqual(resolved?.driverId, WebSeatDriverKind.generic)
        XCTAssertTrue(resolved?.usesGenericDriver ?? false)
        XCTAssertEqual(resolved?.displayName, "测试站（网页版）")
        XCTAssertEqual(resolved?.homeURL.absoluteString, "https://example.com/chat")
        XCTAssertTrue(resolved?.mentionHandles.contains("@测试站（网页版）") ?? false)
        XCTAssertEqual(store.resolvedSite(for: builtin)?.driverId, WebSeatSite.claude.driverId)

        // Deleting the seat leaves the catalog entry in place.
        try store.deleteSeat(seatId: customSeat.seatId)
        XCTAssertEqual(try store.listSeats().count, 1)
        XCTAssertEqual(try store.listCustomSites().count, 1)

        // Deleting the entry leaves the built-in seat in place,
        // and a custom record bound to it no longer resolves.
        try store.deleteCustomSite(id: "custom-1")
        XCTAssertEqual(try store.listCustomSites().count, 0)
        XCTAssertEqual(try store.listSeats().map { $0.seatId }, ["claude-web-ab12"])
        XCTAssertNil(store.resolvedSite(for: customSeat))
    }

    func testRecordWithoutSelfServiceFieldsDecodesWithDefaults() throws {
        // JSON as written by an older App version (no
        // customSiteId / verified* keys) must still decode.
        let legacy = """
        {"seatId":"claude-web-ab12","driverId":"claude-web","displayName":"Claude（网页版）","platformAgentId":"claude-web","dataStoreId":"DS-1","channelIds":["c1"],"enabled":true,"createdAtEpochSeconds":5}
        """
        let decoded = try JSONDecoder().decode(WebSeatRecord.self, from: Data(legacy.utf8))
        XCTAssertNil(decoded.customSiteId)
        XCTAssertFalse(decoded.verifiedSend)
        XCTAssertFalse(decoded.verifiedExtract)
        XCTAssertFalse(decoded.verifiedCompletion)
        // 内置驱动按构造已验证：verificationReady 对内置恒为 true。
        XCTAssertTrue(decoded.verificationReady)
        XCTAssertFalse(decoded.isGenericDriver)
    }

    func testGenericSeatVerificationGatesDerive() {
        var record = WebSeatRecord(
            seatId: "generic-web-1", customSite: WebSeatCustomSite(
                id: "custom-1", name: "测试站",
                homeURL: URL(string: "https://example.com")!,
                loginURL: URL(string: "https://example.com")!),
            platformAgentId: "web-custom-1", dataStoreId: "DS")
        XCTAssertTrue(record.isGenericDriver)
        XCTAssertFalse(record.verificationReady)
        record.verifiedSend = true
        record.verifiedExtract = true
        XCTAssertFalse(record.verificationReady)
        record.verifiedCompletion = true
        XCTAssertFalse(record.verificationReady)
        record.verifiedLogin = true
        XCTAssertTrue(record.verificationReady)
    }

    func testUnverifiedDedicatedSeatVerificationGatesDerive() {
        // Grok/Muse 专用驱动未实测前不接单；四门全过才晋升。
        for (provider, driver) in [("grok", "grok-web"), ("muse", "muse-web"),
            ("doubao", "doubao-web"), ("deepseek", "deepseek-web"),
            ("qwen", "qwen-web"), ("kimi", "kimi-web")] {
            var record = WebSeatRecord(
                seatId: "\(driver)-1", site: .claude,
                dataStoreId: UUID().uuidString)
            record.driverId = driver
            record.displayName = provider
            record.platformAgentId = driver
            record.providerId = provider
            XCTAssertFalse(record.isGenericDriver)
            XCTAssertTrue(record.requiresLiveVerification)
            XCTAssertFalse(record.verificationReady)
            record.verifiedLogin = true
            record.verifiedSend = true
            record.verifiedExtract = true
            XCTAssertFalse(record.verificationReady)
            record.verifiedCompletion = true
            XCTAssertTrue(record.verificationReady)
        }
        // 已验证预设（GPT）免实测。
        var gpt = WebSeatRecord(
            seatId: "gpt-web-1", site: .claude,
            dataStoreId: UUID().uuidString)
        gpt.driverId = "gpt-web"
        gpt.displayName = "GPT"
        gpt.platformAgentId = "gpt-web"
        gpt.providerId = "gpt"
        XCTAssertFalse(gpt.requiresLiveVerification)
        XCTAssertTrue(gpt.verificationReady)
    }

    func testUnifiedPresetsStableIdentityAndMetaUnverified() {
        let gemini = WebSeatCustomSite.validated(
            id: "pending", name: "",
            homeText: "https://gemini.google.com/app",
            loginText: "").site
        XCTAssertEqual(gemini?.name, "Gemini")
        XCTAssertEqual(gemini?.platformAgentId, "gemini")
        let labelled = WebSeatCustomSite.validated(
            id: "pending", name: "Gemini",
            homeText: "https://gemini.google.com/app",
            loginText: "", accountLabel: "主号").site
        XCTAssertNotEqual(labelled?.platformAgentId, "gemini")
        XCTAssertTrue(labelled?.platformAgentId.hasPrefix("gemini-web-") ?? false)
        let meta = WebSeatPresets.all.first { $0.providerId == "meta" }
        XCTAssertEqual(meta?.seatId, "meta-web")
        XCTAssertFalse(meta?.connectorVerified ?? true)
        XCTAssertNil(WebSeatPresets.identify(
            URL(string: "https://chatgpt.com.evil.example/")!))
        XCTAssertNil(WebSeatCustomSite.validated(
            id: "x", name: "x", homeText: "http://example.com",
            loginText: "").site)
        // global preset catalog: candidates are never marked usable
        XCTAssertEqual(WebSeatPresets.all.count, 27)
        XCTAssertTrue(WebSeatPresets.all.filter {
            !["claude", "gemini", "gpt"].contains($0.providerId)
        }.allSatisfy { $0.verificationLevel != "verified" })
        XCTAssertEqual(WebSeatPresets.identify(
            URL(string: "https://copilot.microsoft.com/")!)?.seatId,
            "copilot-web")
        XCTAssertEqual(WebSeatPresets.identify(
            URL(string: "https://yuanbao.tencent.com/")!)?.region, "中国")
    }

    func testPresetHostsUniqueAndIdentifyLongestHostWins() {
        XCTAssertEqual(WebSeatPresets.all.count, 27)
        XCTAssertEqual(Set(WebSeatPresets.all.map(\.providerId)).count, 27)
        let hosts = WebSeatPresets.all.flatMap(\.hosts)
        XCTAssertEqual(hosts.count, Set(hosts).count,
                       "duplicate declared host")
        for preset in WebSeatPresets.all {
            for host in preset.hosts {
                XCTAssertEqual(
                    WebSeatPresets.identify(
                        URL(string: "https://\(host)/")!)?.providerId,
                    preset.providerId, host)
            }
        }
        XCTAssertEqual(WebSeatPresets.identify(
            URL(string: "https://chat.z.ai/")!)?.providerId,
            "zhipu-global")
        XCTAssertEqual(WebSeatPresets.identify(
            URL(string: "https://z.ai/")!)?.providerId, "zhipu-global")
        XCTAssertEqual(WebSeatPresets.identify(
            URL(string: "https://sub.chat.z.ai/")!)?.providerId,
            "zhipu-global")
        XCTAssertEqual(WebSeatPresets.identify(
            URL(string: "https://chatglm.cn/")!)?.providerId, "zhipu")
        XCTAssertEqual(WebSeatPresets.identify(
            URL(string: "https://www.chatglm.cn/")!)?.providerId, "zhipu")
        XCTAssertEqual(WebSeatPresets.identify(
            URL(string: "https://chat.deepseek.com/")!)?.providerId,
            "deepseek")
        XCTAssertNil(WebSeatPresets.identify(
            URL(string: "https://chat.z.ai.evil.example/")!))
        XCTAssertEqual(WebSeatPresets.dedicatedProviderIds.count, 9)
        XCTAssertEqual(WebSeatPresets.genericProviderIds.count, 18)
        XCTAssertTrue(WebSeatPresets.all.filter {
            !["claude", "gemini", "gpt"].contains($0.providerId)
        }.allSatisfy { $0.verificationLevel != "verified" })
    }
}

// MARK: - Generic driver (picker + script contracts)

final class WebSeatGenericDriverTests: XCTestCase {

    func testPickerFindsNewReplyAfterQuestion() {
        let before = ["你好", "旧回复"]
        let after = ["你好", "旧回复", "在吗？", "新回复内容"]
        XCTAssertEqual(
            GenericReplyPicker.pickReply(before: before, after: after, question: "在吗？"),
            "新回复内容")
    }

    func testPickerReturnsNilWhileOnlyQuestionEchoed() {
        let before = ["你好"]
        let after = ["你好", "在吗？"]
        XCTAssertNil(GenericReplyPicker.pickReply(before: before, after: after, question: "在吗？"))
    }

    func testPickerCountsRepeatedBlocks() {
        // A reply identical to an older block is still new when
        // its occurrence count grew.
        let before = ["好的"]
        let after = ["好的", "问题", "好的"]
        XCTAssertEqual(
            GenericReplyPicker.pickReply(before: before, after: after, question: "问题"),
            "好的")
    }

    func testPickerIgnoresEmptyCandidates() {
        XCTAssertNil(GenericReplyPicker.pickReply(before: [], after: ["", "  "], question: "q"))
    }

    func testSettledRule() {
        XCTAssertTrue(GenericReplyPicker.isSettled(previous: "答", current: "答", stopVisible: false))
        XCTAssertFalse(GenericReplyPicker.isSettled(previous: "答", current: "答", stopVisible: true))
        XCTAssertFalse(GenericReplyPicker.isSettled(previous: "答", current: "答案", stopVisible: false))
        XCTAssertFalse(GenericReplyPicker.isSettled(previous: "", current: "答", stopVisible: false))
    }

    func testGenericScriptsCoverSamplePageShapes() {
        // The sample page contract: a textarea composer, a
        // contenteditable composer, a 发送/Submit send control and
        // message blocks must all be reachable by the heuristics.
        XCTAssertTrue(GenericSeatScripts.probe.contains("textarea"))
        XCTAssertTrue(GenericSeatScripts.probe.contains("contenteditable"))
        XCTAssertTrue(GenericSeatScripts.insertTemplate.contains("contenteditable"))
        XCTAssertTrue(GenericSeatScripts.insertTemplate.contains("execCommand"))
        XCTAssertTrue(GenericSeatScripts.send.contains("发送"))
        XCTAssertTrue(GenericSeatScripts.send.contains("send"))
        XCTAssertTrue(GenericSeatScripts.extract.contains("candidates"))
        XCTAssertTrue(GenericSeatScripts.extract.contains("message"))
    }

    func testGenericInsertEscapesQuestion() {
        let script = GenericSeatScripts.insert(question: "你好 \"世界\"")
        XCTAssertFalse(script.contains("__WC_QUESTION_JSON__"))
        XCTAssertTrue(script.contains("你好"))
        XCTAssertTrue(script.contains("\\\""))
    }
}

// MARK: - Driver script package (checksum + install/fallback)

final class WebSeatScriptPackageTests: XCTestCase {

    /// Fixed cross-platform test vector: both ends must produce
    /// exactly this checksum for this package body.
    private func vectorPackage(checksum: String) -> WebSeatScriptPackage {
        WebSeatScriptPackage(
            version: 7, checksum: checksum,
            drivers: [
                "claude-web": WebSeatScriptOverrides(extract: "E"),
                "generic-web": WebSeatScriptOverrides(probe: "P", send: "S"),
            ])
    }

    func testChecksumTestVector() {
        let package = vectorPackage(
            checksum: "9f3c3dc3efb99404fa0b28a94c65f61ffb9e29ea202d4c072b679c6728b3199e")
        XCTAssertTrue(WebSeatScriptPackageVerifier.isValid(package))
    }

    func testTamperedPackageFailsChecksum() {
        var package = vectorPackage(
            checksum: "9f3c3dc3efb99404fa0b28a94c65f61ffb9e29ea202d4c072b679c6728b3199e")
        package.drivers["generic-web"] = WebSeatScriptOverrides(probe: "PX", send: "S")
        XCTAssertFalse(WebSeatScriptPackageVerifier.isValid(package))
    }

    func testInstallGatingAndFallback() throws {
        let data = try LocalData.inMemory()
        let store = WebSeatStore(kv: data.kv)

        // Built-in fallback before any package is installed.
        XCTAssertEqual(store.scriptSet(driverId: WebSeatDriverKind.generic).probe,
                       GenericSeatScripts.probe)

        let v2 = WebSeatScriptPackage(
            version: 2, checksum: "",
            drivers: ["generic-web": WebSeatScriptOverrides(probe: "OVERRIDE-PROBE")])
        let signed = WebSeatScriptPackage(
            version: v2.version,
            checksum: WebSeatScriptPackageVerifier.checksum(version: v2.version, drivers: v2.drivers),
            drivers: v2.drivers)
        XCTAssertTrue(store.installDriverPackage(signed))
        let merged = store.scriptSet(driverId: WebSeatDriverKind.generic)
        XCTAssertEqual(merged.probe, "OVERRIDE-PROBE")
        // Fields the package does not override stay built-in.
        XCTAssertEqual(merged.send, GenericSeatScripts.send)
        XCTAssertEqual(merged.extract, GenericSeatScripts.extract)

        // Same or older version never replaces the active one.
        XCTAssertFalse(store.installDriverPackage(signed))
        // A tampered newer package is rejected wholesale.
        var v3 = signed
        v3.version = 3
        XCTAssertFalse(store.installDriverPackage(v3))
        XCTAssertEqual(store.scriptSet(driverId: WebSeatDriverKind.generic).probe, "OVERRIDE-PROBE")
        XCTAssertEqual(store.activeDriverPackage()?.version, 2)
    }

    func testChannelMessageThreadKeyParses() {
        let msg = ChannelMessage.from(dict: [
            "id": "m1", "agent_id": "app", "text": "在吗",
            "thread_key": "app-conversation:conv-1",
        ])
        XCTAssertEqual(msg?.threadKey, "app-conversation:conv-1")
        let plain = ChannelMessage.from(dict: ["id": "m2", "text": "hi"])
        XCTAssertNil(plain?.threadKey)
    }

    func testProviderThreadsPersistAndLegacyDecodes() throws {
        var record = WebSeatRecord(
            seatId: "claude-web-1", site: .claude, dataStoreId: "ds-1")
        record.providerThreads["app-conversation:conv-1"] =
            "https://claude.ai/chat/abc"
        record.failedAskDraft = "失败残留草稿"
        let data = try JSONEncoder().encode(record)
        let back = try JSONDecoder().decode(WebSeatRecord.self, from: data)
        XCTAssertEqual(back.providerThreads["app-conversation:conv-1"],
                       "https://claude.ai/chat/abc")
        XCTAssertEqual(back.failedAskDraft, "失败残留草稿")
        let legacy = "{\"seatId\":\"claude-web-1\",\"driverId\":\"claude-web\","
            + "\"displayName\":\"Claude\",\"platformAgentId\":\"claude-web\","
            + "\"dataStoreId\":\"ds-1\"}"
        let old = try JSONDecoder().decode(
            WebSeatRecord.self, from: Data(legacy.utf8))
        XCTAssertTrue(old.providerThreads.isEmpty)
        XCTAssertEqual(old.failedAskDraft, "")
    }

    func testUnknownDriverOverrideIsIgnored() throws {
        let data = try LocalData.inMemory()
        let store = WebSeatStore(kv: data.kv)
        let package = WebSeatScriptPackage(
            version: 5, checksum: "",
            drivers: ["no-such-driver": WebSeatScriptOverrides(probe: "X")])
        let signed = WebSeatScriptPackage(
            version: package.version,
            checksum: WebSeatScriptPackageVerifier.checksum(version: package.version, drivers: package.drivers),
            drivers: package.drivers)
        XCTAssertTrue(store.installDriverPackage(signed))
        XCTAssertEqual(store.scriptSet(driverId: WebSeatDriverKind.generic).probe,
                       GenericSeatScripts.probe)
    }
}


@MainActor
private final class LoadWaiter: NSObject, WKNavigationDelegate {
    private var continuation: CheckedContinuation<Void, Error>?
    private var timeoutTask: Task<Void, Never>?
    func wait() async throws {
        try await withCheckedThrowingContinuation { cont in
            continuation = cont
            timeoutTask = Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: 10_000_000_000)
                self?.finish(throwing: NSError(
                    domain: "WebSeatTests.load", code: -1,
                    userInfo: [NSLocalizedDescriptionKey: "WKWebView load timed out after 10s"]))
            }
        }
    }
    private func finish(throwing error: Error? = nil) {
        timeoutTask?.cancel(); timeoutTask = nil
        guard let cont = continuation else { return }
        continuation = nil
        if let error { cont.resume(throwing: error) } else { cont.resume() }
    }
    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        finish()
    }
    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        finish(throwing: error)
    }
    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        finish(throwing: error)
    }
}

final class ProbeLoginNoNavigateTests: XCTestCase {
    // GPT review P1: login probe judges the CURRENT page; a
    // conversation URL with a composer is logged-in, no navigation.
    func testConversationPageLooksLoggedIn() {
        XCTAssertTrue(GenericSeatScripts.probeLooksLoggedIn(
            href: "https://chatgpt.com/c/abc-123", composer: true))
        XCTAssertTrue(GenericSeatScripts.probeLooksLoggedIn(
            href: "https://gemini.google.com/app/abc123", composer: true))
        XCTAssertFalse(GenericSeatScripts.probeLooksLoggedIn(
            href: "https://chatgpt.com/auth/login", composer: true))
        XCTAssertFalse(GenericSeatScripts.probeLooksLoggedIn(
            href: "https://chatgpt.com/c/abc-123", composer: false))
    }
}

final class FirstLoadLifecycleTests: XCTestCase {
    // GPT round-2 P1: blank page is not logged-in (first load
    // must run); conversation page stays logged-in (no navigation).
    func testBlankPageNotLoggedIn() {
        XCTAssertFalse(GenericSeatScripts.probeLooksLoggedIn(href: "about:blank", composer: false))
        XCTAssertFalse(ClaudeSeatScripts.probeLooksLoggedIn(href: "about:blank", composer: false))
        XCTAssertTrue(ClaudeSeatScripts.probeLooksLoggedIn(href: "https://claude.ai/new", composer: true))
    }
}

final class NeedsInitialLoadTests: XCTestCase {
    func testLifecycleDecision() {
        XCTAssertTrue(WebSeatSession.needsInitialLoad(url: nil))
        XCTAssertTrue(WebSeatSession.needsInitialLoad(url: "about:blank"))
        XCTAssertFalse(WebSeatSession.needsInitialLoad(url: "https://chatgpt.com/c/abc"))
        XCTAssertFalse(WebSeatSession.needsInitialLoad(url: "https://gemini.google.com/app/abc"))
        XCTAssertFalse(WebSeatSession.needsInitialLoad(url: "https://claude.ai/new"))
    }
}

/// 内容进程终止隔离回归（2026-12-24 闪退单 iOS 侧）：
/// 终止只 reload 本腿（同一视图/数据仓）、他腿回调不误伤、
/// 60 秒内自动 reload 上限 3 次防崩溃循环、delegate 已接线。
final class ContentProcessTerminationTests: XCTestCase {
    func testAutoReloadPolicyCapAndWindow() {
        let now = Date(timeIntervalSince1970: 1_000_000)
        XCTAssertTrue(WebContentProcessTerminationPolicy
            .shouldAutoReload(previousReloads: [], now: now))
        XCTAssertTrue(WebContentProcessTerminationPolicy
            .shouldAutoReload(
                previousReloads: [now, now], now: now))
        XCTAssertFalse(WebContentProcessTerminationPolicy
            .shouldAutoReload(
                previousReloads: [now, now, now], now: now))
        // 窗口外的旧 reload 不计数：61 秒后重新允许。
        XCTAssertTrue(WebContentProcessTerminationPolicy
            .shouldAutoReload(
                previousReloads: [now, now, now],
                now: now.addingTimeInterval(61)))
    }

    func testRendererMemoryIdlePolicy() {
        let now = Date(timeIntervalSince1970: 1_000_000)
        let idle = WebSeatRendererMemoryPolicy.idleRecycleSeconds
        XCTAssertFalse(WebSeatRendererMemoryPolicy.shouldRecycleIdle(
            now: now, lastUseAt: nil, asking: false))
        XCTAssertFalse(WebSeatRendererMemoryPolicy.shouldRecycleIdle(
            now: now,
            lastUseAt: now.addingTimeInterval(-idle + 1),
            asking: false))
        XCTAssertTrue(WebSeatRendererMemoryPolicy.shouldRecycleIdle(
            now: now,
            lastUseAt: now.addingTimeInterval(-idle),
            asking: false))
        // 正在提问永不回收。
        XCTAssertFalse(WebSeatRendererMemoryPolicy.shouldRecycleIdle(
            now: now,
            lastUseAt: now.addingTimeInterval(-idle * 3),
            asking: true))
    }

    @MainActor
    private func makeSession(seatId: String) -> WebSeatSession {
        let record = WebSeatRecord(
            seatId: seatId, site: .claude,
            dataStoreId: UUID().uuidString)
        let resolved = WebSeatResolvedSite(
            driverId: "claude-web", displayName: "Claude",
            homeURL: URL(string: "about:blank")!,
            loginURL: URL(string: "about:blank")!,
            mentionHandles: ["@Claude"],
            platformAgentId: "claude", isCustom: false)
        return WebSeatSession(seat: record, resolved: resolved)
    }

    @MainActor
    func testTerminationReloadsOnlyOwnSeatWithinCap() {
        let seatA = makeSession(seatId: "claude-web-a")
        let seatB = makeSession(seatId: "claude-web-b")
        let viewA = seatA.webView
        let viewB = seatB.webView
        XCTAssertNotNil(viewA.navigationDelegate,
                        "termination delegate must be wired")

        // 他腿回调不误伤：A 不计数、不 reload。
        seatA.handleContentProcessTerminated(viewB)
        XCTAssertEqual(seatA.contentProcessTerminationCount, 0)
        XCTAssertEqual(seatA.contentProcessReloadCount, 0)

        // 本腿终止：计数并 reload，视图实例不变（同一
        // 数据仓/挂载），B 原样保留。
        let now = Date(timeIntervalSince1970: 1_000_000)
        seatA.handleContentProcessTerminated(viewA, now: now)
        XCTAssertEqual(seatA.contentProcessTerminationCount, 1)
        XCTAssertEqual(seatA.contentProcessReloadCount, 1)
        XCTAssertTrue(seatA.webView === viewA)
        XCTAssertTrue(seatB.webView === viewB)
        XCTAssertEqual(seatB.contentProcessTerminationCount, 0)

        // 窗口内第 4 次终止：只计数、停自动 reload。
        for _ in 0..<3 {
            seatA.handleContentProcessTerminated(viewA, now: now)
        }
        XCTAssertEqual(seatA.contentProcessTerminationCount, 4)
        XCTAssertEqual(seatA.contentProcessReloadCount, 3)

        // delegate 接线实测：经 navigationDelegate 回调
        // 同步达 session（窗口外时间由真实时钟判定，只
        // 断言终止计数增长）。
        let delegate = viewA.navigationDelegate
            as? WebContentProcessTerminationDelegate
        XCTAssertNotNil(delegate)
        delegate?.webViewWebContentProcessDidTerminate(viewA)
        XCTAssertEqual(seatA.contentProcessTerminationCount, 5)
        XCTAssertEqual(seatB.contentProcessTerminationCount, 0)
    }
}

/// 渲染内存守卫会话级集成回归（审查 daf896c6 第 4 项）：
/// 真实 WebSeatSession + WKWebView，覆盖闲置回收调用、
/// 回收后心跳拍不重建、真实需求恢复原站点、提问中
/// 永不回收。beatOnce 本身只发平台心跳不 probe/导航
/// （引擎代码），此处以连续 recycleIdlePage 拍模拟。
final class RendererMemoryLifecycleTests: XCTestCase {
    @MainActor
    private func makeSession(
        seatId: String, home: String = "https://example.com/"
    ) -> WebSeatSession {
        let record = WebSeatRecord(
            seatId: seatId, site: .claude,
            dataStoreId: UUID().uuidString)
        let resolved = WebSeatResolvedSite(
            driverId: "claude-web", displayName: "Claude",
            homeURL: URL(string: home)!,
            loginURL: URL(string: home)!,
            mentionHandles: ["@Claude"],
            platformAgentId: "claude", isCustom: false)
        return WebSeatSession(seat: record, resolved: resolved)
    }

    @MainActor
    func testIdleRecycleAndHeartbeatBeatsDoNotRebuild() {
        let session = makeSession(seatId: "claude-web-mem-a")
        // 创建加载主页即闲置基线：从未提问也回收。
        let base = session.lastUseAt
        XCTAssertNotNil(base)
        let idle = WebSeatRendererMemoryPolicy
            .idleRecycleSeconds
        XCTAssertFalse(session.recycleIdlePage(
            now: base!.addingTimeInterval(idle - 1)))
        XCTAssertEqual(session.memoryRecycleCount, 0)
        XCTAssertFalse(session.memoryRecycled)
        // 超限回收：卸页标记 + 计数 + 计时清零。
        XCTAssertTrue(session.recycleIdlePage(
            now: base!.addingTimeInterval(idle)))
        XCTAssertEqual(session.memoryRecycleCount, 1)
        XCTAssertTrue(session.memoryRecycled)
        XCTAssertNil(session.lastUseAt)
        // 后续心跳拍不重建、不重复回收，页面保持卸页。
        for multiple in [2.0, 3.0, 10.0] {
            XCTAssertFalse(session.recycleIdlePage(
                now: base!.addingTimeInterval(idle * multiple)))
        }
        XCTAssertEqual(session.memoryRecycleCount, 1)
        XCTAssertTrue(session.memoryRecycled)
    }

    @MainActor
    func testRestoreAfterRecycleOnlyWhenRecycled() {
        let session = makeSession(seatId: "claude-web-mem-b")
        // 非回收状态绝不导航（不打断对话页）。
        XCTAssertFalse(
            session.restoreAfterMemoryRecycleIfNeeded())
        let base = session.lastUseAt!
        let idle = WebSeatRendererMemoryPolicy
            .idleRecycleSeconds
        XCTAssertTrue(session.recycleIdlePage(
            now: base.addingTimeInterval(idle)))
        // 纯 probe 恢复原站点：清标记但不刷新闲置计时
        // （round3 缺口2），恢复不续命。
        XCTAssertTrue(
            session.restoreAfterMemoryRecycleIfNeeded())
        XCTAssertFalse(session.memoryRecycled)
        XCTAssertNil(session.lastUseAt)
        // 已恢复再调恢复不重复导航。
        XCTAssertFalse(
            session.restoreAfterMemoryRecycleIfNeeded())
    }

    @MainActor
    func testDeferredInitialLoadAndForceRecycle() {
        // 引擎会话延迟加载：创建不加载重型 SPA、无闲置
        // 基线；串行激活时才加载（withActivation）。
        let record = WebSeatRecord(
            seatId: "claude-web-mem-defer", site: .claude,
            dataStoreId: UUID().uuidString)
        let resolved = WebSeatResolvedSite(
            driverId: "claude-web", displayName: "Claude",
            homeURL: URL(string: "https://example.com/")!,
            loginURL: URL(string: "https://example.com/")!,
            mentionHandles: ["@Claude"],
            platformAgentId: "claude", isCustom: false)
        let session = WebSeatSession(
            seat: record, resolved: resolved,
            deferInitialLoad: true)
        XCTAssertNil(session.lastUseAt)
        XCTAssertTrue(WebSeatSession.needsInitialLoad(
            url: session.webView.url?.absoluteString))
        // 强制回收（存活上限/handoff）：卸页+计数，
        // 重复回收不重复计数。
        XCTAssertTrue(session.forceRecyclePage(
            reason: "serial_activation"))
        XCTAssertTrue(session.memoryRecycled)
        XCTAssertEqual(session.memoryRecycleCount, 1)
        XCTAssertFalse(session.forceRecyclePage(
            reason: "serial_activation"))
        XCTAssertEqual(session.memoryRecycleCount, 1)
    }

    @MainActor
    func testActivationGateSerializesHeavyLegs() async {
        // 共享闸门：四腿同时抢，任一时刻只一腿在内，
        // 答完释放下一腿。
        let gate = DirectDmSerialGate()
        var inside = 0
        var maxInside = 0
        await withTaskGroup(of: Void.self) { group in
            for _ in 1...4 {
                group.addTask { @MainActor in
                    try? await gate.run {
                        inside += 1
                        maxInside = max(maxInside, inside)
                        try? await Task.sleep(
                            nanoseconds: 20_000_000)
                        inside -= 1
                    }
                }
            }
        }
        XCTAssertEqual(maxInside, 1)
        XCTAssertEqual(gate.waitingCount, 0)
    }

    @MainActor
    func testAskingNeverRecycles() async {
        let session = makeSession(
            seatId: "claude-web-mem-c", home: "about:blank")
        let idle = WebSeatRendererMemoryPolicy
            .idleRecycleSeconds
        let ask = Task {
            try? await session.askGeneric(
                question: "hi", target: "new")
        }
        // 等提问真正进入 askingNow（有界轮询）。
        for _ in 0..<100 where !session.askingNow {
            try? await Task.sleep(nanoseconds: 50_000_000)
        }
        XCTAssertTrue(session.askingNow)
        XCTAssertFalse(session.recycleIdlePage(
            now: Date().addingTimeInterval(idle * 3)))
        XCTAssertEqual(session.memoryRecycleCount, 0)
        XCTAssertFalse(session.memoryRecycled)
        ask.cancel()
        _ = await ask.value
        XCTAssertFalse(session.askingNow)
    }

    // round3 缺口1：已回收/UI_HIDDEN 腿终止不复活。
    @MainActor
    func testTerminationDoesNotReviveRecycledOrHidden() {
        let session = makeSession(
            seatId: "claude-web-mem-term")
        XCTAssertTrue(session.forceRecyclePage(
            reason: "serial_activation"))
        session.handleContentProcessTerminated(session.webView)
        XCTAssertEqual(
            session.contentProcessTerminationCount, 1)
        XCTAssertEqual(session.contentProcessReloadCount, 0)
        XCTAssertTrue(session.memoryRecycled)
        XCTAssertNil(session.lastUseAt)
        // UI_HIDDEN 非回收腿同样不 reload。
        let hidden = makeSession(
            seatId: "claude-web-mem-hidden")
        hidden.setUiHidden(true)
        hidden.handleContentProcessTerminated(hidden.webView)
        XCTAssertEqual(hidden.contentProcessReloadCount, 0)
        // 纯策略：提问中/可见页照常 reload。
        XCTAssertTrue(WebSeatRendererMemoryPolicy
            .shouldReloadAfterTermination(
                memoryRecycled: true, uiHidden: true,
                asking: true, browserVisible: false))
        XCTAssertTrue(WebSeatRendererMemoryPolicy
            .shouldReloadAfterTermination(
                memoryRecycled: true, uiHidden: true,
                asking: false, browserVisible: true))
        XCTAssertFalse(WebSeatRendererMemoryPolicy
            .shouldReloadAfterTermination(
                memoryRecycled: false, uiHidden: true,
                asking: false, browserVisible: false))
    }

    // round3 缺口2：probe 恢复/loadHome 不刷新闲置。
    @MainActor
    func testProbeRestoreDoesNotRefreshIdle() {
        let session = makeSession(
            seatId: "claude-web-mem-probe")
        XCTAssertTrue(session.forceRecyclePage(
            reason: "idle"))
        XCTAssertTrue(
            session.restoreAfterMemoryRecycleIfNeeded())
        XCTAssertNil(session.lastUseAt)
        session.loadHome(countsAsUse: false)
        XCTAssertNil(session.lastUseAt)
        session.loadHome()
        XCTAssertNotNil(session.lastUseAt)
    }

    // round3 缺口3/6：退后台与内存警告扫掠、停用卸页。
    @MainActor
    func testBackgroundMemoryWarningDisableUnload() {
        let bg = makeSession(seatId: "claude-web-mem-bg")
        bg.setUiHidden(true)
        XCTAssertTrue(bg.forceRecyclePage(
            reason: "background"))
        XCTAssertTrue(bg.memoryRecycled)
        let warn = makeSession(
            seatId: "claude-web-mem-warn")
        XCTAssertTrue(warn.forceRecyclePage(
            reason: "memory_warning"))
        let dis = makeSession(
            seatId: "claude-web-mem-dis")
        XCTAssertTrue(dis.disableAndUnload(
            reason: "disabled"))
        XCTAssertTrue(dis.memoryRecycled)
        // 可见页豁免全部扫掠。
        let vis = makeSession(
            seatId: "claude-web-mem-vis")
        vis.browserVisible = true
        XCTAssertFalse(vis.forceRecyclePage(
            reason: "background"))
        XCTAssertFalse(vis.disableAndUnload(
            reason: "disabled"))
    }

    // 承接单审查缺陷：提问中停用不中断当前提问，
    // 提问结束自动卸页且不复活（Android sealedOff
    // 退出回收同口径）。
    @MainActor
    func testDisableDuringAskUnloadsAfterAskEnds() async {
        let session = makeSession(
            seatId: "claude-web-mem-sealed",
            home: "about:blank")
        let ask = Task {
            try? await session.askGeneric(
                question: "hi", target: "new")
        }
        for _ in 0..<100 where !session.askingNow {
            try? await Task.sleep(nanoseconds: 50_000_000)
        }
        XCTAssertTrue(session.askingNow)
        // 提问中停用：不卸页、不中断。
        XCTAssertFalse(session.disableAndUnload(
            reason: "disabled"))
        XCTAssertTrue(session.sealedOff)
        XCTAssertFalse(session.memoryRecycled)
        XCTAssertEqual(session.memoryRecycleCount, 0)
        ask.cancel()
        _ = await ask.value
        // 提问结束自动卸页。
        XCTAssertFalse(session.askingNow)
        XCTAssertTrue(session.memoryRecycled)
        XCTAssertEqual(session.memoryRecycleCount, 1)
        XCTAssertNil(session.lastUseAt)
        // 不复活：恢复/loadHome/终止回调都不带回页面。
        XCTAssertFalse(
            session.restoreAfterMemoryRecycleIfNeeded())
        session.loadHome()
        XCTAssertTrue(session.memoryRecycled)
        XCTAssertNil(session.lastUseAt)
        session.handleContentProcessTerminated(session.webView)
        XCTAssertEqual(session.contentProcessReloadCount, 0)
        XCTAssertTrue(session.memoryRecycled)
    }

    // round3 缺口4：闸门等待者取消/关闭/按席取消。
    @MainActor
    func testGateWaiterCancelCloseAndOwnerCancel() async {
        let gate = DirectDmSerialGate()
        let holder = Task { @MainActor in
            try? await gate.run {
                try? await Task.sleep(
                    nanoseconds: 300_000_000)
            }
        }
        try? await Task.sleep(nanoseconds: 20_000_000)
        let waiter = Task { @MainActor in
            try await gate.run(owner: "seat-a") { 1 }
        }
        for _ in 0..<100 where gate.waitingCount == 0 {
            try? await Task.sleep(nanoseconds: 5_000_000)
        }
        XCTAssertEqual(gate.waitingCount, 1)
        gate.cancelWaiters(owner: "seat-a")
        do {
            _ = try await waiter.value
            XCTFail("cancelled waiter must throw")
        } catch is CancellationError {
        } catch { XCTFail("wrong error \(error)") }
        XCTAssertEqual(gate.waitingCount, 0)
        // 关闸：新入队直接抛错；reopen 后可入。
        gate.close()
        XCTAssertTrue(gate.isClosed)
        do {
            _ = try await gate.run { 2 }
            XCTFail("closed gate must throw")
        } catch is CancellationError {
        } catch { XCTFail("wrong error \(error)") }
        _ = await holder.value
        gate.reopen()
        let value = try? await gate.run { 3 }
        XCTAssertEqual(value, 3)
        // 等待者任务取消摘除，不留僵尸。
        let gate2 = DirectDmSerialGate()
        let holder2 = Task { @MainActor in
            try? await gate2.run {
                try? await Task.sleep(
                    nanoseconds: 300_000_000)
            }
        }
        try? await Task.sleep(nanoseconds: 20_000_000)
        let waiter2 = Task { @MainActor in
            try await gate2.run(owner: "seat-b") { 1 }
        }
        for _ in 0..<100 where gate2.waitingCount == 0 {
            try? await Task.sleep(nanoseconds: 5_000_000)
        }
        waiter2.cancel()
        do {
            _ = try await waiter2.value
            XCTFail("task-cancelled waiter must throw")
        } catch is CancellationError {
        } catch { XCTFail("wrong error \(error)") }
        _ = await holder2.value
        XCTAssertEqual(gate2.waitingCount, 0)
    }

    // 闸门竞态回归：holder 释放 resume waiter 移交
    // 所有权后、operation 开始前取消/关闸，busy 必须
    // 释放或移交下一等待者，永不卡死。钩子在取得
    // 所有权后同步触发，时序确定、无睡眠竞猜。
    @MainActor
    func testGateGrantThenCancelOrCloseReleasesBusy() async {
        // 取消变体：waiter 移交后被取消，下一等待者接棒。
        let gate = DirectDmSerialGate()
        var grants = 0
        var waiter: Task<Int, Error>?
        gate.onOwnershipAcquiredForTest = {
            grants += 1
            if grants == 2 { waiter?.cancel() }
        }
        let holder = Task { @MainActor in
            try? await gate.run {
                try? await Task.sleep(
                    nanoseconds: 300_000_000)
            }
        }
        for _ in 0..<100 where grants == 0 {
            try? await Task.sleep(nanoseconds: 5_000_000)
        }
        XCTAssertTrue(gate.isBusy)
        waiter = Task { @MainActor in
            try await gate.run(owner: "seat-a") { 1 }
        }
        let next = Task { @MainActor in
            try await gate.run(owner: "seat-b") { 2 }
        }
        for _ in 0..<100 where gate.waitingCount < 2 {
            try? await Task.sleep(nanoseconds: 5_000_000)
        }
        XCTAssertEqual(gate.waitingCount, 2)
        _ = await holder.value
        do {
            _ = try await waiter!.value
            XCTFail("grant-then-cancel waiter must throw")
        } catch is CancellationError {
        } catch { XCTFail("wrong error \(error)") }
        // 所有权已移交 next 并跑完，busy 归零。
        let nextValue = try? await next.value
        XCTAssertEqual(nextValue, 2)
        XCTAssertEqual(gate.waitingCount, 0)
        XCTAssertFalse(gate.isBusy)
        gate.onOwnershipAcquiredForTest = nil
        let rerun = try? await gate.run { 3 }
        XCTAssertEqual(rerun, 3)
        XCTAssertFalse(gate.isBusy)

        // 关闸变体：waiter 移交后关闸抛错，排队者被
        // 关闸取消，busy 归零，reopen 后可跑。
        let gate2 = DirectDmSerialGate()
        var grants2 = 0
        gate2.onOwnershipAcquiredForTest = {
            grants2 += 1
            if grants2 == 2 { gate2.close() }
        }
        let holder2 = Task { @MainActor in
            try? await gate2.run {
                try? await Task.sleep(
                    nanoseconds: 300_000_000)
            }
        }
        for _ in 0..<100 where grants2 == 0 {
            try? await Task.sleep(nanoseconds: 5_000_000)
        }
        let waiter2 = Task { @MainActor in
            try await gate2.run(owner: "seat-a") { 1 }
        }
        let queued2 = Task { @MainActor in
            try await gate2.run(owner: "seat-b") { 2 }
        }
        for _ in 0..<100 where gate2.waitingCount < 2 {
            try? await Task.sleep(nanoseconds: 5_000_000)
        }
        XCTAssertEqual(gate2.waitingCount, 2)
        _ = await holder2.value
        do {
            _ = try await waiter2.value
            XCTFail("grant-then-close waiter must throw")
        } catch is CancellationError {
        } catch { XCTFail("wrong error \(error)") }
        do {
            _ = try await queued2.value
            XCTFail("queued waiter must throw on close")
        } catch is CancellationError {
        } catch { XCTFail("wrong error \(error)") }
        XCTAssertEqual(gate2.waitingCount, 0)
        XCTAssertFalse(gate2.isBusy)
        XCTAssertTrue(gate2.isClosed)
        gate2.onOwnershipAcquiredForTest = nil
        gate2.reopen()
        let rerun2 = try? await gate2.run { 3 }
        XCTAssertEqual(rerun2, 3)
        XCTAssertFalse(gate2.isBusy)
    }

    // round3 缺口5：已提交未知宽限策略。
    func testSubmittedUnknownGracePolicy() {
        let now = Date(timeIntervalSince1970: 1_000_000)
        XCTAssertFalse(WebSeatRendererMemoryPolicy
            .inSubmittedUnknownGrace(
                now: now, submittedUnknownAt: nil))
        XCTAssertTrue(WebSeatRendererMemoryPolicy
            .inSubmittedUnknownGrace(
                now: now,
                submittedUnknownAt:
                    now.addingTimeInterval(-59)))
        XCTAssertFalse(WebSeatRendererMemoryPolicy
            .inSubmittedUnknownGrace(
                now: now,
                submittedUnknownAt:
                    now.addingTimeInterval(-60)))
        // 宽限窗内硬回收理由仍可回收（asking 守卫另测）。
        for reason in ["background", "memory_warning",
                       "disabled", "deleted"] {
            XCTAssertTrue(WebSeatRendererMemoryPolicy
                .isHardRecycleReason(reason), reason)
        }
        for reason in ["idle", "activation_evict",
                       "after_ask_age"] {
            XCTAssertFalse(WebSeatRendererMemoryPolicy
                .isHardRecycleReason(reason), reason)
        }
    }
}

// MARK: - 322: dedicated site flow + canonical display names

final class WebSeat322Tests: XCTestCase {

    func testDedicatedProvidersShowCanonicalNameWithoutWebSuffix() {
        let expected: [String: String] = [
            "claude": "Claude", "gemini": "Gemini",
            "gpt": "ChatGPT", "grok": "Grok", "muse": "Muse",
            "doubao": "Doubao", "deepseek": "DeepSeek",
            "qwen": "千问", "kimi": "Kimi",
        ]
        XCTAssertEqual(
            Set(expected.keys), WebSeatPresets.dedicatedProviderIds)
        for (provider, name) in expected {
            XCTAssertEqual(
                WebSeatPresets.canonicalName(providerId: provider), name)
            let preset = WebSeatPresets.all
                .first { $0.providerId == provider }!
            XCTAssertEqual(preset.name, name)
            XCTAssertEqual(preset.displayName, name)
            XCTAssertFalse(preset.displayName.contains("网页版"))
            XCTAssertEqual(preset.mentionHandles.first, "@\(name)")
            XCTAssertTrue(
                preset.mentionHandles.contains { $0.contains("（网页版）") })
        }
        XCTAssertNil(WebSeatPresets.canonicalName(providerId: "meta"))
        XCTAssertNil(WebSeatPresets.canonicalName(providerId: "custom"))
        let meta = WebSeatPresets.all.first { $0.providerId == "meta" }!
        XCTAssertEqual(meta.displayName, "Meta AI（网页版）")
    }

    func testLegacyRecordDisplayNameNormalizesToCanonical() throws {
        var gpt = WebSeatRecord(
            seatId: "gpt-web-ab12",
            site: WebSeatSite.claude, dataStoreId: "DS-1")
        gpt.driverId = "gpt-web"
        gpt.displayName = "GPT Chat（网页版）"
        gpt.platformAgentId = "gpt-web"
        gpt.providerId = "gpt"
        XCTAssertEqual(gpt.effectiveDisplayName, "ChatGPT")

        var labelled = gpt
        labelled.displayName = "GPT Chat（网页版） · 工作号"
        labelled.accountLabel = "工作号"
        XCTAssertEqual(labelled.effectiveDisplayName, "ChatGPT · 工作号")
        var legacyLabelOnly = gpt
        legacyLabelOnly.displayName = "GPT Chat（网页版） · 旧备注"
        XCTAssertEqual(
            legacyLabelOnly.effectiveDisplayName, "ChatGPT · 旧备注")

        var custom = gpt
        custom.driverId = "generic-web"
        custom.displayName = "测试站（网页版）"
        custom.platformAgentId = "web-custom-1"
        custom.providerId = "custom"
        XCTAssertEqual(custom.effectiveDisplayName, "测试站（网页版）")

        let entry = WebSeatCustomSite(
            id: "c-gpt", name: "GPT Chat",
            homeURL: URL(string: "https://chatgpt.com/")!,
            loginURL: URL(string: "https://chatgpt.com/")!)
        XCTAssertEqual(entry.displayName, "ChatGPT")
    }

    func testAskFlowRoutesOnlyClaudeToClaudeRowFlow() {
        func resolved(_ driverId: String) -> WebSeatResolvedSite {
            WebSeatResolvedSite(
                driverId: driverId, displayName: driverId,
                homeURL: URL(string: "https://example.com/")!,
                loginURL: URL(string: "https://example.com/")!,
                mentionHandles: [], platformAgentId: driverId,
                isCustom: false)
        }
        XCTAssertEqual(resolved("claude-web").askFlow, .claude)
        for driver in [
            "gpt-web", "gemini-web", "grok-web", "muse-web",
            "doubao-web", "deepseek-web", "qwen-web", "kimi-web",
            "generic-web",
        ] {
            XCTAssertEqual(resolved(driver).askFlow, .site, driver)
        }
    }

    func testVerifyTargetOnlyClaudeDemandsEmptyNewPage() {
        XCTAssertFalse(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver: false, target: "new", path: "/",
            messageCount: 5, sameSite: true, composer: true,
            href: "https://chatgpt.com/"))
        XCTAssertFalse(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver: false, target: "new", path: "/app",
            messageCount: 3, sameSite: true, composer: true,
            href: "https://gemini.google.com/app"))
        XCTAssertFalse(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver: false, target: "new", path: "/",
            messageCount: 0, sameSite: false, composer: true,
            href: "https://example.com/"))
        XCTAssertFalse(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver: false, target: "new", path: "/",
            messageCount: 0, sameSite: true, composer: false,
            href: "https://chatgpt.com/"))
        XCTAssertTrue(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver: true, target: "new", path: "/new",
            messageCount: 0, sameSite: true, composer: true,
            href: "https://claude.ai/new"))
        XCTAssertFalse(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver: true, target: "new", path: "/",
            messageCount: 0, sameSite: true, composer: true,
            href: "https://claude.ai/"))
        XCTAssertFalse(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver: true, target: "new", path: "/new",
            messageCount: 2, sameSite: true, composer: true,
            href: "https://claude.ai/new"))
        XCTAssertTrue(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver: false,
            target: "https://chatgpt.com/c/abc", path: "/c/abc",
            messageCount: 2, sameSite: true, composer: true,
            href: "https://chatgpt.com/c/abc"))
        XCTAssertFalse(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver: false,
            target: "https://chatgpt.com/c/abc", path: "/",
            messageCount: 0, sameSite: true, composer: true,
            href: "https://chatgpt.com/"))
    }

    func testDedicatedScriptFormatsMatchCandidateFlow() {
        for driver in [
            "gpt-web", "gemini-web", "grok-web", "muse-web",
            "doubao-web", "deepseek-web", "qwen-web", "kimi-web",
        ] {
            let set = WebSeatScriptLibrary.builtinSet(driverId: driver)
            XCTAssertTrue(set.confirm.contains("blocks"), driver)
            XCTAssertTrue(set.extract.contains("candidates"), driver)
            XCTAssertTrue(set.confirm.contains("users:"), driver)
            XCTAssertTrue(set.confirm.contains("composerPresent"), driver)
            XCTAssertTrue(set.extract.contains("rows:"), driver)
            for script in [
                set.probe, set.focusProbe, set.insertTemplate,
                set.send, set.sendEnter, set.confirm, set.extract,
                set.health,
            ] {
                XCTAssertFalse(script.contains("assistant-message"), driver)
                XCTAssertFalse(script.contains("user-message"), driver)
                XCTAssertFalse(script.contains("standard-markdown"), driver)
            }
        }
        let claude = WebSeatScriptLibrary.builtinSet(driverId: "claude-web")
        XCTAssertTrue(claude.confirm.contains("users"))
        XCTAssertTrue(claude.extract.contains("assistant-message"))
        let unknown = WebSeatScriptLibrary.builtinSet(driverId: "nope-web")
        XCTAssertEqual(
            unknown.probe, WebSeatScriptLibrary.genericSet().probe)
        let unknownProvider = SiteSeatScripts.scriptSet(providerId: "nope")
        XCTAssertEqual(
            unknownProvider.probe,
            WebSeatScriptLibrary.genericSet().probe)
    }

    func testInsertDoesNotGateOnSynchronousSendReady() {
        let insert = SiteSeatScripts.scriptSet(providerId: "gpt").insertTemplate
        XCTAssertTrue(insert.contains("const ok = exact() && editorOk;"))
        XCTAssertFalse(insert.contains("editorOk && sendReady"))
        XCTAssertTrue(insert.contains("sendReady: sendReady"))
        XCTAssertTrue(SiteSeatScripts.scriptSet(providerId: "gpt").send.contains("querySelectorAll(sel)"))
    }
}

// MARK: - 326: GPT ask/confirm/extract chain

final class WebSeat326Tests: XCTestCase {

    func testPickReplyRowGrowthSeesRepeatedShortAnswer() {
        // Candidate lists dedupe identical text, so a repeated
        // short answer is invisible to occurrence counting; the
        // assistant-row growth is the evidence it is new.
        XCTAssertEqual(
            GenericReplyPicker.pickReply(
                before: ["好的"], after: ["好的"], question: "在吗？",
                beforeRows: 1, afterRows: 2),
            "好的")
        // No row growth: the same snapshot is not a new reply.
        XCTAssertNil(
            GenericReplyPicker.pickReply(
                before: ["好的"], after: ["好的"], question: "在吗？",
                beforeRows: 1, afterRows: 1))
        // Row growth but the last candidate is the question
        // echo itself: still no reply.
        XCTAssertNil(
            GenericReplyPicker.pickReply(
                before: [], after: ["在吗？"], question: "在吗？",
                beforeRows: 0, afterRows: 1))
    }

    func testConfirmOkBranches() {
        func ok(
            beforeBlocks: Int = 2, beforeUsers: Int = 1,
            blocks: Int = 2, users: Int = 1,
            composerEmpty: Bool = false, pathChanged: Bool = false
        ) -> Bool {
            WebSeatAskPolicy.confirmOk(
                beforeBlocks: beforeBlocks, beforeUsers: beforeUsers,
                blocks: blocks, users: users,
                composerEmpty: composerEmpty, pathChanged: pathChanged)
        }
        XCTAssertFalse(ok())
        XCTAssertTrue(ok(users: 2))
        XCTAssertTrue(ok(pathChanged: true))
        XCTAssertTrue(ok(composerEmpty: true))
        XCTAssertTrue(ok(blocks: 3))
        XCTAssertFalse(ok(blocks: 1, users: 0))
    }

    func testExtractDecideNormalSlowStructureTimeout() {
        func decide(
            pickEmpty: Bool = false, stop: Bool = false,
            stableCount: Int = 0, emptyStreak: Int = 0,
            poll: Int = 10, maxPolls: Int = 300
        ) -> WebSeatAskPolicy.ExtractDecision {
            WebSeatAskPolicy.decide(
                pickEmpty: pickEmpty, stop: stop,
                stableCount: stableCount, emptyStreak: emptyStreak,
                poll: poll, maxPolls: maxPolls)
        }
        // Normal: stable twice, no stop.
        XCTAssertEqual(decide(stableCount: 2), .settled)
        XCTAssertEqual(decide(stableCount: 1), .wait)
        // Slow generation: visible stop always waits, even with
        // a stable-looking pick or a long empty streak.
        XCTAssertEqual(decide(stop: true, stableCount: 2), .wait)
        // f9143f50 P2 mirror: empty pick never settles,
        // even with a stable count and no stop.
        XCTAssertEqual(
            decide(pickEmpty: true, stableCount: 2), .wait)
        XCTAssertEqual(
            decide(pickEmpty: true, stop: true, emptyStreak: 40), .wait)
        // Structure change: confirmed submit, no pick, no stop,
        // long empty streak.
        XCTAssertEqual(
            decide(pickEmpty: true, emptyStreak: 20), .structureChanged)
        XCTAssertEqual(decide(pickEmpty: true, emptyStreak: 19), .wait)
        // Timeout: never settled, whatever partial pick exists.
        XCTAssertEqual(
            decide(stop: true, poll: 300), .timeoutUnknown)
        XCTAssertEqual(
            decide(stableCount: 1, poll: 300), .timeoutUnknown)
        XCTAssertEqual(
            decide(pickEmpty: true, stop: true, emptyStreak: 5,
                   poll: 300),
            .timeoutUnknown)
        // 344 GPT opt-in: empty threshold 150 waits past the
        // shared 20-poll structure verdict; default unchanged.
        XCTAssertEqual(
            WebSeatAskPolicy.decide(
                pickEmpty: true, stop: false, stableCount: 0,
                emptyStreak: 20, poll: 20, maxPolls: 300,
                structureEmptyPolls: 150), .wait)
        XCTAssertEqual(
            WebSeatAskPolicy.decide(
                pickEmpty: true, stop: false, stableCount: 0,
                emptyStreak: 149, poll: 149, maxPolls: 300,
                structureEmptyPolls: 150), .wait)
        XCTAssertEqual(
            WebSeatAskPolicy.decide(
                pickEmpty: true, stop: false, stableCount: 0,
                emptyStreak: 150, poll: 150, maxPolls: 300,
                structureEmptyPolls: 150), .structureChanged)
        // Settled exactly at the last poll still settles.
        XCTAssertEqual(
            decide(stableCount: 2, poll: 300), .settled)
    }

    func testWeakStopAndStallWatchdog354() {
        XCTAssertEqual(
            WebSeatAskPolicy.decide(
                pickEmpty: true, stop: true, stableCount: 0,
                emptyStreak: 20, poll: 20, maxPolls: 300,
                stopStrong: false), .structureChanged)
        XCTAssertEqual(
            WebSeatAskPolicy.decide(
                pickEmpty: true, stop: true, stableCount: 0,
                emptyStreak: 20, poll: 20, maxPolls: 300,
                stopStrong: true), .wait)
        XCTAssertEqual(
            WebSeatAskPolicy.decide(
                pickEmpty: true, stop: true, stableCount: 0,
                emptyStreak: 0, poll: 90, maxPolls: 300,
                stopStrong: true, noProgressPolls: 90,
                stallPolls: 90),
            .stalledNoAssistant)
        let st = GeminiConfirmPolicy.decide(
            beforeUsers: 1, users: 1, userMatch: false,
            generating: false, composerPresent: true,
            composerEmptyNorm: false, pollsExhausted: true,
            streamGenerate: 1)
        XCTAssertEqual(st, .sentUncertain)
        XCTAssertFalse(GeminiConfirmPolicy.mayResend(st))
        // 354r watchdog default OFF without opt-in.
        XCTAssertEqual(
            WebSeatAskPolicy.decide(
                pickEmpty: true, stop: true, stableCount: 0,
                emptyStreak: 0, poll: 200, maxPolls: 300,
                stopStrong: true, noProgressPolls: 100000),
            .wait)
        // 354r B1 signature: progress quantities only.
        let sig = WebSeatAskPolicy.progressSignature(
            rows: 0, users: 1, anchors: "{\"turns\":1}",
            candidateLengths: [], convBytes: 10,
            convHeaders: 1)
        XCTAssertEqual(sig, WebSeatAskPolicy.progressSignature(
            rows: 0, users: 1, anchors: "{\"turns\":1}",
            candidateLengths: [], convBytes: 10,
            convHeaders: 1))
        XCTAssertNotEqual(
            sig, WebSeatAskPolicy.progressSignature(
                rows: 0, users: 1, anchors: "{\"turns\":1}",
                candidateLengths: [], convBytes: 11,
                convHeaders: 1))
        // 354r B2/N2 script-content assertions: probe is
        // opt-in only, stopStrong mirrors wcStop elsewhere.
        let gpt = SiteSeatScripts.scriptSet(providerId: "gpt")
        XCTAssertTrue(gpt.extract.contains(
            "stopStrong: wcStopStrong()"))
        XCTAssertTrue(gpt.extract.contains("__wcNet"))
        XCTAssertTrue(gpt.extract.contains("stallPolls: 90"))
        let gem = SiteSeatScripts.scriptSet(
            providerId: "gemini")
        XCTAssertTrue(gem.confirm.contains(
            "streamGenerate: wcNet.streamGenerate"))
        // 354 B2: passive counters only, no resident
        // RAF loop / interval on opt-in seats.
        for provider in ["gpt", "gemini"] {
            let set = SiteSeatScripts.scriptSet(
                providerId: provider)
            XCTAssertFalse(set.extract.contains(
                "requestAnimationFrame"), provider)
            XCTAssertFalse(set.extract.contains(
                "setInterval"), provider)
            XCTAssertFalse(set.confirm.contains(
                "requestAnimationFrame"), provider)
            XCTAssertFalse(set.confirm.contains(
                "setInterval"), provider)
        }
        // 354 B3: existing session rows=beforeRows=1
        // accumulates; a new row resets.
        XCTAssertEqual(WebSeatAskPolicy.noProgressPolls(
            pickEmpty: true, rows: 1, beforeRows: 1,
            signature: "s", lastSignature: "s", current: 0), 1)
        XCTAssertEqual(WebSeatAskPolicy.noProgressPolls(
            pickEmpty: true, rows: 2, beforeRows: 1,
            signature: "s", lastSignature: "s", current: 5), 0)
        // 354 B4: probe retired — zero net fields, no
        // wcNet reference (no ReferenceError path).
        let retired = SiteSeatScripts.scriptSet(
            providerId: "gemini", netProbeOverride: false)
        XCTAssertFalse(retired.confirm.contains("wcNet"))
        XCTAssertTrue(retired.confirm.contains(
            "streamGenerate: 0, hook: 0"))
        XCTAssertFalse(retired.extract.contains("__wcNet"))
        XCTAssertTrue(gem.extract.contains(
            "stallPolls: 2147483647"))
        for provider in ["doubao", "claude", "grok"] {
            let set = SiteSeatScripts.scriptSet(
                providerId: provider)
            XCTAssertFalse(set.extract.contains("__wcNet"),
                           provider)
            XCTAssertFalse(set.confirm.contains("__wcNet"),
                           provider)
            XCTAssertTrue(set.extract.contains(
                "const wcStopStrong = wcStop;"), provider)
            XCTAssertTrue(set.extract.contains(
                "stallPolls: 2147483647"), provider)
        }
        // 354r B3 cumulative baseline delta.
        let oldRound = GeminiConfirmPolicy.decide(
            beforeUsers: 1, users: 1, userMatch: false,
            generating: false, composerPresent: true,
            composerEmptyNorm: false, pollsExhausted: true,
            streamGenerate: 5, beforeStreamGenerate: 5)
        // 354r3: hook-invisible send + draft remains +
        // count flat is uncertain, never resend.
        XCTAssertEqual(oldRound, .sentUncertain)
        XCTAssertFalse(GeminiConfirmPolicy.mayResend(oldRound))
        let reliableUnsent = GeminiConfirmPolicy.decide(
            beforeUsers: 1, users: 1, userMatch: false,
            generating: false, composerPresent: true,
            composerEmptyNorm: false, pollsExhausted: true,
            streamGenerate: 5, beforeStreamGenerate: 5,
            reliableUnsentEvidence: true)
        XCTAssertEqual(reliableUnsent, .submitFailed)
        XCTAssertTrue(
            GeminiConfirmPolicy.mayResend(reliableUnsent))
        let grew = GeminiConfirmPolicy.decide(
            beforeUsers: 1, users: 1, userMatch: false,
            generating: false, composerPresent: true,
            composerEmptyNorm: false, pollsExhausted: true,
            streamGenerate: 6, beforeStreamGenerate: 5)
        XCTAssertEqual(grew, .sentUncertain)
        XCTAssertFalse(GeminiConfirmPolicy.mayResend(grew))
        let noBaseline = GeminiConfirmPolicy.decide(
            beforeUsers: 1, users: 1, userMatch: false,
            generating: false, composerPresent: true,
            composerEmptyNorm: false, pollsExhausted: true,
            streamGenerate: 5, beforeStreamGenerate: nil)
        XCTAssertEqual(noBaseline, .sentUncertain)
        // 354r soft-refresh identity per site.
        XCTAssertTrue(WebSeatAskPolicy.stallRefreshAllowed(
            providerId: "gpt",
            href: "https://chatgpt.com/c/abc123"))
        XCTAssertFalse(WebSeatAskPolicy.stallRefreshAllowed(
            providerId: "gpt", href: "https://chatgpt.com/"))
        XCTAssertFalse(WebSeatAskPolicy.stallRefreshAllowed(
            providerId: "gpt",
            href: "https://evil.example/c/abc123"))
        XCTAssertTrue(WebSeatAskPolicy.stallRefreshAllowed(
            providerId: "gemini",
            href: "https://gemini.google.com/app/abc123"))
        XCTAssertFalse(WebSeatAskPolicy.stallRefreshAllowed(
            providerId: "gemini",
            href: "https://gemini.google.com/app"))
        XCTAssertFalse(WebSeatAskPolicy.stallRefreshAllowed(
            providerId: "doubao",
            href: "https://chatgpt.com/c/abc123"))
        XCTAssertFalse(WebSeatAskPolicy.stallRefreshAllowed(
            providerId: "gpt", href: "not a url"))
        // 354r2 GPT B1: nil baseline at count 0.
        let nilZero = GeminiConfirmPolicy.decide(
            beforeUsers: 1, users: 1, userMatch: false,
            generating: false, composerPresent: true,
            composerEmptyNorm: false, pollsExhausted: true,
            streamGenerate: 0, beforeStreamGenerate: nil)
        XCTAssertEqual(nilZero, .sentUncertain)
        XCTAssertFalse(GeminiConfirmPolicy.mayResend(nilZero))
        // 354r2 Claude B1: counter regression.
        let regressed = GeminiConfirmPolicy.decide(
            beforeUsers: 1, users: 1, userMatch: false,
            generating: false, composerPresent: true,
            composerEmptyNorm: false, pollsExhausted: true,
            streamGenerate: 0, beforeStreamGenerate: 5)
        XCTAssertEqual(regressed, .sentUncertain)
        XCTAssertFalse(
            GeminiConfirmPolicy.mayResend(regressed))
        // 354r2 probe liveness + POST/prepare split.
        XCTAssertTrue(gpt.extract.contains("hook: window.fetch"))
        XCTAssertTrue(gpt.extract.contains("__wcWrapped"))
        XCTAssertTrue(gpt.extract.contains("xhrNative"))
        XCTAssertTrue(gpt.extract.contains("m === 'POST'"))
        XCTAssertTrue(gpt.extract.contains("convPrepareBytes"))
        XCTAssertTrue(gem.confirm.contains(
            "hook: wcNetDiag().hook"))
        XCTAssertTrue(gem.confirm.contains(
            "xhr: wcNetDiag().xhr"))
        // 354r3 pure counters + tightened conv endpoint.
        XCTAssertTrue(gpt.extract.contains("n.fetchTotal++"))
        XCTAssertTrue(gpt.extract.contains("n.xhrOpenTotal++"))
        XCTAssertTrue(gpt.extract.contains(
            "XMLHttpRequest.prototype.open = wo"))
        XCTAssertTrue(gpt.extract.contains(
            "fetchTotal: wcNet.fetchTotal"))
        XCTAssertTrue(gem.confirm.contains(
            "fetchTotal: wcNet.fetchTotal"))
        XCTAssertTrue(gem.confirm.contains(
            "xhrOpenTotal: wcNet.xhrOpenTotal"))
        XCTAssertFalse(gpt.extract.contains("isConvPost"))
        // 354 GPT B2: probe is request counting only;
        // never clone/read the response body.
        for script in [gpt.extract, gem.confirm,
                       SiteSeatScripts.scriptSet(providerId: "gemini")
                           .extract] {
            XCTAssertFalse(script.contains(".clone("))
            XCTAssertFalse(script.contains("getReader"))
        }
        // 354r2 signature strips srOnly; sortedJson stable.
        XCTAssertEqual(
            WebSeatAskPolicy.progressSignature(
                rows: 0, users: 1,
                anchors: "{\"srOnly\":5,\"turns\":1}",
                candidateLengths: [], convBytes: 10,
                convHeaders: 1),
            WebSeatAskPolicy.progressSignature(
                rows: 0, users: 1,
                anchors: "{\"srOnly\":9,\"turns\":1}",
                candidateLengths: [], convBytes: 10,
                convHeaders: 1))
        XCTAssertFalse(WebSeatAskPolicy.signatureAnchors(
            "{\"srOnly\":5,\"turns\":1}").contains("srOnly"))
        XCTAssertEqual(
            WebSeatAskPolicy.sortedJson(
                ["b": 1, "a": ["d": 4, "c": 3]]),
            WebSeatAskPolicy.sortedJson(
                ["a": ["c": 3, "d": 4], "b": 1]))
        XCTAssertEqual(
            WebSeatAskPolicy.sortedJson(
                ["b": 1, "a": ["d": 4, "c": 3]]),
            "{\"a\":{\"c\":3,\"d\":4},\"b\":1}")
        // 354r2 stall gate sequence (mirror Android).
        var gate = WebSeatAskPolicy.StallRefreshGate()
        gate.observe(providerId: "gpt",
                     href: "https://chatgpt.com/c/abc")
        XCTAssertEqual(
            gate.onStalled(providerId: "gpt",
                           href: "https://chatgpt.com/c/abc"),
            .refreshOnce)
        XCTAssertTrue(gate.refreshed)
        XCTAssertEqual(
            gate.onStalled(providerId: "gpt",
                           href: "https://chatgpt.com/c/abc"),
            .terminalUnknown)
        var changed = WebSeatAskPolicy.StallRefreshGate()
        changed.observe(providerId: "gpt",
                        href: "https://chatgpt.com/c/abc")
        XCTAssertEqual(
            changed.onStalled(
                providerId: "gpt",
                href: "https://chatgpt.com/c/other"),
            .terminalUnknown)
        XCTAssertFalse(changed.refreshed)
        var navFailed = WebSeatAskPolicy.StallRefreshGate()
        XCTAssertEqual(
            navFailed.onStalled(
                providerId: "gemini",
                href: "https://gemini.google.com/app/abc"),
            .refreshOnce)
        navFailed.markNavigationFailed()
        XCTAssertEqual(
            navFailed.onStalled(
                providerId: "gemini",
                href: "https://gemini.google.com/app/abc"),
            .terminalUnknown)
        var invalid = WebSeatAskPolicy.StallRefreshGate()
        XCTAssertEqual(
            invalid.onStalled(providerId: "gpt",
                              href: "https://chatgpt.com/"),
            .terminalUnknown)
        // 354r2 iOS confirm snapshot parity fields parse.
        let snap = GeminiConfirmLoop.parseSnapshot(
            "{\"users\":1,\"composerLenNorm\":7,"
                + "\"streamGenerate\":2,\"hook\":1,"
                + "\"xhr\":0,\"xhrNative\":1,"
                + "\"fetchTotal\":9,\"xhrOpenTotal\":3}")
        XCTAssertEqual(snap?.composerLen, 7)
        XCTAssertEqual(snap?.hook, 1)
        XCTAssertEqual(snap?.xhrNative, 1)
        XCTAssertEqual(snap?.fetchTotal, 9)
        XCTAssertEqual(snap?.xhrOpenTotal, 3)
        // 354r3 GPT B2 navigation verdicts: success only
        // token gone + same href + not loading; timeout
        // with token present (old doc alive) fails; a
        // settled wrong href fails; still loading waits.
        func nav(
            token: Bool, href: Bool, loading: Bool,
            poll: Int
        ) -> WebSeatAskPolicy.StallRefreshNavigation {
            WebSeatAskPolicy.stallRefreshNavigation(
                tokenPresent: token, hrefMatches: href,
                loading: loading, poll: poll, maxPolls: 25)
        }
        XCTAssertEqual(
            nav(token: false, href: true, loading: false,
                poll: 2), .succeeded)
        XCTAssertEqual(
            nav(token: true, href: true, loading: false,
                poll: 25), .failed)
        XCTAssertEqual(
            nav(token: true, href: true, loading: true,
                poll: 25), .failed)
        XCTAssertEqual(
            nav(token: false, href: false, loading: false,
                poll: 3), .failed)
        XCTAssertEqual(
            nav(token: false, href: true, loading: true,
                poll: 2), .pending)
        XCTAssertEqual(
            nav(token: true, href: true, loading: true,
                poll: 2), .pending)
    }

    func testExtractDiagFieldsNoText() {
        // 329 mirror of Android: all GPT fields, named
        // decision, lengths only (no reply text).
        XCTAssertEqual(
            WebSeatAskPolicy.extractDiag(
                poll: 7, rows: 0, candidates: 0,
                lastCandidateLength: 0, picked: false,
                stopVisible: true, stable: 0,
                href: "https://chatgpt.com/c/x", decision: .wait),
            "extractDiag poll=7 rows=0 candidates=0 "
                + "lastCandidateLength=0 picked=false "
                + "stopVisible=true stable=0 level= anchors= "
                + "href=https://chatgpt.com/c/x extractDecision=WAIT")
        XCTAssertTrue(WebSeatAskPolicy.extractDiag(
            poll: 20, rows: 3, candidates: 1,
            lastCandidateLength: 9, picked: true,
            stopVisible: false, stable: 2, href: "h",
            decision: .settled).hasSuffix("extractDecision=SETTLED"))
        XCTAssertTrue(WebSeatAskPolicy.extractDiag(
            poll: 300, rows: 1, candidates: 1,
            lastCandidateLength: 4, picked: true,
            stopVisible: true, stable: 0, href: "h",
            decision: .timeoutUnknown)
            .hasSuffix("extractDecision=TIMEOUT_UNKNOWN"))
    }

    func testVerifyPolicyDriverPaths() {
        func ok(
            _ driverId: String, path: String, messageCount: Int = 0,
            sameSite: Bool = true, composer: Bool = true,
            target: String = "new", href: String = ""
        ) -> Bool {
            WebSeatVerifyPolicy.targetOk(
                driverId: driverId,
                usesClaudeDriver: driverId == "claude-web",
                target: target, path: path,
                messageCount: messageCount, sameSite: sameSite,
                composer: composer, href: href)
        }
        // GPT fresh page is home only; an old /c/… thread is not.
        XCTAssertTrue(ok("gpt-web", path: "/"))
        XCTAssertTrue(ok("gpt-web", path: ""))
        XCTAssertFalse(ok("gpt-web", path: "/c/abc"))
        XCTAssertFalse(ok("gpt-web", path: "/", messageCount: 2))
        XCTAssertFalse(ok("gpt-web", path: "/", sameSite: false))
        XCTAssertFalse(ok("gpt-web", path: "/", composer: false))
        // Gemini fresh page lives under /app.
        XCTAssertTrue(ok("gemini-web", path: "/app"))
        XCTAssertFalse(ok("gemini-web", path: "/app/abc"))
        XCTAssertFalse(ok("gemini-web", path: "/app", messageCount: 2))
        // Doubao fresh page is /chat/ and must be empty.
        XCTAssertTrue(ok("doubao-web", path: "/chat/"))
        XCTAssertFalse(ok("doubao-web", path: "/chat/", messageCount: 1))
        XCTAssertFalse(ok("doubao-web", path: "/chat/3846"))
        XCTAssertFalse(ok("gemini-web", path: "/"))
        XCTAssertFalse(ok("gemini-web", path: "/app", composer: false))
        // Claude keeps the empty-/new rule.
        XCTAssertTrue(ok("claude-web", path: "/new"))
        XCTAssertFalse(ok("claude-web", path: "/new", messageCount: 2))
        XCTAssertFalse(ok("claude-web", path: "/"))
        // Generic layer: unreliable count fails closed.
        XCTAssertFalse(ok("grok-web", path: "/"))
        XCTAssertFalse(ok("grok-web", path: "/chat/1"))
        XCTAssertFalse(ok("grok-web", path: "/chat/1", sameSite: false))
        // Continuing a conversation still requires the href.
        XCTAssertTrue(ok(
            "gpt-web", path: "/c/abc",
            target: "https://chatgpt.com/c/abc",
            href: "https://chatgpt.com/c/abc"))
        XCTAssertFalse(ok(
            "gpt-web", path: "/",
            target: "https://chatgpt.com/c/abc",
            href: "https://chatgpt.com/"))
    }

    func testSkipNavigationOnlyWhenAlreadyOnFreshTarget() {
        // 332 regression: already on the fresh home page, the
        // nav token + same-URL load never swapped the document
        // and verifyPage refused all 30 + 30 polls. Skip only
        // when every fresh-target signal holds.
        XCTAssertTrue(WebSeatVerifyPolicy.canSkipNavigation(
            target: "new", targetOk: true,
            messageCount: 0, visibleComposer: true))
        XCTAssertFalse(WebSeatVerifyPolicy.canSkipNavigation(
            target: "new", targetOk: true,
            messageCount: 1, visibleComposer: true))
        XCTAssertFalse(WebSeatVerifyPolicy.canSkipNavigation(
            target: "new", targetOk: true,
            messageCount: 0, visibleComposer: false))
        XCTAssertFalse(WebSeatVerifyPolicy.canSkipNavigation(
            target: "new", targetOk: false,
            messageCount: 0, visibleComposer: true))
        // Continuing a conversation never skips navigation.
        XCTAssertFalse(WebSeatVerifyPolicy.canSkipNavigation(
            target: "https://chatgpt.com/c/abc", targetOk: true,
            messageCount: 0, visibleComposer: true))
        // Verify retry on the same URL must reload, not re-load.
        XCTAssertTrue(WebSeatVerifyPolicy.shouldReloadInsteadOfLoad(
            currentURL: "https://chatgpt.com/",
            want: "https://chatgpt.com/"))
        XCTAssertTrue(WebSeatVerifyPolicy.shouldReloadInsteadOfLoad(
            currentURL: "https://chatgpt.com",
            want: "https://chatgpt.com/"))
        XCTAssertFalse(WebSeatVerifyPolicy.shouldReloadInsteadOfLoad(
            currentURL: "https://chatgpt.com/c/abc",
            want: "https://chatgpt.com/"))
        XCTAssertFalse(WebSeatVerifyPolicy.shouldReloadInsteadOfLoad(
            currentURL: nil, want: "https://chatgpt.com/"))
        XCTAssertFalse(WebSeatVerifyPolicy.shouldReloadInsteadOfLoad(
            currentURL: "", want: "https://chatgpt.com/"))
        // Focus probe accepts focus landing on a descendant of
        // the composer element (Claude / site / generic alike).
        for set in [
            WebSeatScriptLibrary.builtinSet(driverId: "claude-web"),
            WebSeatScriptLibrary.builtinSet(driverId: "gpt-web"),
            WebSeatScriptLibrary.builtinSet(driverId: "gemini-web"),
            WebSeatScriptLibrary.genericSet(),
        ] {
            XCTAssertTrue(set.focusProbe.contains(
                "ce.contains(document.activeElement)"))
        }
    }

    func testLocalPseudoTargetVerifiesAsNewConversation() {
        // 333: a stored ChatGPT local pseudo-conversation target
        // (unsent-draft URL) lands on the fresh home page; it
        // must verify as "new", not as a continuation href.
        let pseudo = "https://chatgpt.com/c/local-chatgpt%3Aabc"
        XCTAssertTrue(WebSeatVerifyPolicy.isLocalPseudoTarget(pseudo))
        XCTAssertTrue(WebSeatVerifyPolicy.isLocalPseudoTarget(
            "https://chatgpt.com/c/local-chatgpt:abc"))
        XCTAssertEqual(WebSeatVerifyPolicy.effectiveTarget(pseudo), "new")
        XCTAssertEqual(WebSeatVerifyPolicy.effectiveTarget("new"), "new")
        // 333 log scenario: path=/ msgs=0 visible composer.
        XCTAssertTrue(WebSeatVerifyPolicy.targetOk(
            driverId: "gpt-web", usesClaudeDriver: false,
            target: pseudo, path: "/", messageCount: 0,
            sameSite: true, composer: true,
            href: "https://chatgpt.com/"))
        // Pseudo target on an old conversation page must not
        // pass: typing there would append to that thread.
        XCTAssertFalse(WebSeatVerifyPolicy.targetOk(
            driverId: "gpt-web", usesClaudeDriver: false,
            target: pseudo, path: "/c/old", messageCount: 0,
            sameSite: true, composer: true,
            href: "https://chatgpt.com/c/old"))
        XCTAssertFalse(WebSeatVerifyPolicy.targetOk(
            driverId: "gpt-web", usesClaudeDriver: false,
            target: pseudo, path: "/", messageCount: 0,
            sameSite: false, composer: true,
            href: "https://example.com/"))
        XCTAssertFalse(WebSeatVerifyPolicy.targetOk(
            driverId: "gpt-web", usesClaudeDriver: false,
            target: pseudo, path: "/", messageCount: 0,
            sameSite: true, composer: false,
            href: "https://chatgpt.com/"))
        // Already on the fresh home page: navigation may skip.
        XCTAssertTrue(WebSeatVerifyPolicy.canSkipNavigation(
            target: pseudo, targetOk: true,
            messageCount: 0, visibleComposer: true))
        XCTAssertFalse(WebSeatVerifyPolicy.canSkipNavigation(
            target: pseudo, targetOk: true,
            messageCount: 1, visibleComposer: true))
        XCTAssertFalse(WebSeatVerifyPolicy.canSkipNavigation(
            target: pseudo, targetOk: true,
            messageCount: 0, visibleComposer: false))
        // Negative: a real continuation target is not pseudo and
        // still requires its own href.
        let real = "https://chatgpt.com/c/abc"
        XCTAssertFalse(WebSeatVerifyPolicy.isLocalPseudoTarget(real))
        XCTAssertEqual(WebSeatVerifyPolicy.effectiveTarget(real), real)
        XCTAssertTrue(WebSeatVerifyPolicy.targetOk(
            driverId: "gpt-web", usesClaudeDriver: false,
            target: real, path: "/c/abc", messageCount: 2,
            sameSite: true, composer: true, href: real))
        XCTAssertFalse(WebSeatVerifyPolicy.targetOk(
            driverId: "gpt-web", usesClaudeDriver: false,
            target: real, path: "/", messageCount: 0,
            sameSite: true, composer: true,
            href: "https://chatgpt.com/"))
        XCTAssertFalse(WebSeatVerifyPolicy.canSkipNavigation(
            target: real, targetOk: true,
            messageCount: 0, visibleComposer: true))
    }

    func testGptScriptsRowSelectorsAndStopVisibility() {
        let gpt = SiteSeatScripts.scriptSet(providerId: "gpt")
        XCTAssertTrue(gpt.confirm.contains("data-message-author-role"))
        XCTAssertTrue(gpt.confirm.contains("user"))
        XCTAssertTrue(gpt.extract.contains("data-message-author-role"))
        XCTAssertTrue(gpt.extract.contains("assistant"))
        XCTAssertTrue(gpt.confirm.contains("users: wcUsers()"))
        XCTAssertTrue(gpt.confirm.contains("composerPresent: !!ce"))
        XCTAssertTrue(gpt.confirm.contains(
            "composerEmpty: !!ce && wcText(ce).length === 0"))
        XCTAssertTrue(gpt.extract.contains("rows: wcRows()"))
        XCTAssertTrue(gpt.extract.contains("users: wcUsers()"))
        // Replies match the markdown block only, never the row
        // container as a second duplicate candidate.
        XCTAssertTrue(gpt.extract.contains(".markdown"))
        XCTAssertFalse(gpt.extract.contains(
            ".markdown, [data-message-author-role"))
        // 356r: stop counts on DOM presence at zero
        // geometry; computed style + ancestor chain
        // exclude truly CSS-hidden, geometry never gates
        // (screen-off rendering must not hide it).
        for script in [gpt.extract, GenericSeatScripts.extract] {
            XCTAssertTrue(script.contains("getComputedStyle"))
            XCTAssertFalse(script.contains("offsetWidth > 0"))
            XCTAssertFalse(script.contains("getBoundingClientRect"))
            XCTAssertTrue(script.contains("aria-hidden"))
        }
        // Muse carries the same row selectors.
        let muse = SiteSeatScripts.scriptSet(providerId: "muse")
        XCTAssertTrue(muse.confirm.contains("data-message-author-role"))
        XCTAssertTrue(muse.extract.contains("rows: wcRows()"))
        // A site without row markers reports 0, not another
        // site's selectors.
        let gemini = SiteSeatScripts.scriptSet(providerId: "gemini")
        XCTAssertFalse(gemini.extract.contains("data-message-author-role"))
    }


    func testDoubaoScriptsCarryReceiveRowExtractCriteria() {
        // f9143f50 negative fixtures (script-shape level;
        // real-device DOM probe still NOT_RUN): user,
        // history, thinking/tool and footer markdown must
        // never become candidates, and a zero-candidate
        // page stays level=none instead of guessing.
        let doubao = SiteSeatScripts.scriptSet(providerId: "doubao")
        XCTAssertTrue(doubao.extract.contains("receive_message"))
        XCTAssertTrue(doubao.extract.contains("message_text_content"))
        XCTAssertFalse(doubao.extract.contains("send_message"))
        XCTAssertFalse(doubao.confirm.contains("send_message"))
        XCTAssertTrue(doubao.confirm.contains("receive_message"))
        XCTAssertTrue(doubao.extract.contains("users: wcUsers()"))
        XCTAssertTrue(doubao.extract.contains("rows: wcRows()"))
        XCTAssertTrue(doubao.extract.contains("wcStrictRowText"))
        XCTAssertTrue(doubao.extract.contains("wcRowTextSel"))
        // B3 muse1 strict mechanism mirror (see real-DOM
        // fixture): sr rescue guarded, users data-turn/SR
        // fallback only.
        XCTAssertTrue(doubao.extract.contains(
            "if (!(wcStrictRowText && wcRowsSel &&"))
        XCTAssertTrue(doubao.extract.contains(
            "if (n > 0) return n;"))
        XCTAssertTrue(doubao.extract.contains("停止生成"))
        XCTAssertFalse(doubao.extract.contains(
            "[class*=\"markdown-body\" i]"))
        XCTAssertFalse(doubao.extract.contains(
            "[data-testid*=\"message\" i]"))
        let gpt = SiteSeatScripts.scriptSet(providerId: "gpt")
        XCTAssertFalse(gpt.extract.contains("receive_message"))
        XCTAssertFalse(gpt.extract.contains("message_text_content"))
        let gemini = SiteSeatScripts.scriptSet(providerId: "gemini")
        XCTAssertFalse(gemini.extract.contains("receive_message"))
    }

    func testClaudeScriptsUnchanged() {
        let js = ClaudeSeatScripts.extractLast
        XCTAssertTrue(js.contains("[data-testid=\"assistant-message\"]"))
        XCTAssertTrue(js.contains("standard-markdown"))
        XCTAssertTrue(js.contains("count: asst.length"))
        XCTAssertFalse(js.contains("data-message-author-role"))
        XCTAssertTrue(ClaudeSeatScripts.confirm.contains(
            "[data-testid=\"user-message\"]"))
        let claude = WebSeatScriptLibrary.builtinSet(driverId: "claude-web")
        XCTAssertEqual(claude.extract, ClaudeSeatScripts.extractLast)
        XCTAssertEqual(claude.confirm, ClaudeSeatScripts.confirm)
    }

    // MARK: Seat heartbeat freshness (2026-12-18, mirror of Android)

    func testSeatHeartbeatIntervalInsideFreshWindow() {
        XCTAssertEqual(SeatHeartbeatPolicy.intervalMs, 15_000)
        XCTAssertEqual(SeatHeartbeatPolicy.freshWindowMs, 45_000)
        XCTAssertTrue(SeatHeartbeatPolicy.isFresh(lastSuccessMs: 1_000, nowMs: 46_000))
        XCTAssertFalse(SeatHeartbeatPolicy.isFresh(lastSuccessMs: 1_000, nowMs: 46_001))
        XCTAssertFalse(SeatHeartbeatPolicy.isFresh(lastSuccessMs: 0, nowMs: 1_000))
        XCTAssertEqual(SeatHeartbeatPolicy.nextDelayMs(consecutiveFailures: 0), 15_000)
        XCTAssertEqual(SeatHeartbeatPolicy.nextDelayMs(consecutiveFailures: 1), 3_000)
        XCTAssertEqual(SeatHeartbeatPolicy.nextDelayMs(consecutiveFailures: 2), 6_000)
        XCTAssertEqual(SeatHeartbeatPolicy.nextDelayMs(consecutiveFailures: 3), 12_000)
        XCTAssertEqual(SeatHeartbeatPolicy.nextDelayMs(consecutiveFailures: 99), 15_000)
    }

    func testSeatHeartbeatLoopBeatsEvery15s() async {
        let tracker = SeatHeartbeatTracker()
        var now: Int64 = 0
        var beatTimes: [Int64] = []
        var sleeps: [UInt64] = []
        await runSeatHeartbeatLoop(
            tracker: tracker,
            nowMs: { now },
            sleep: { ms in sleeps.append(ms); now += Int64(ms) },
            beat: { beatTimes.append(now) },
            maxBeats: 4)
        XCTAssertEqual(beatTimes, [0, 15_000, 30_000, 45_000])
        XCTAssertEqual(sleeps, [15_000, 15_000, 15_000])
        XCTAssertTrue(tracker.isFresh(nowMs: now))
    }

    func testSeatHeartbeatLoopFailureDiagnosedAndRetried() async {
        struct Boom: Error {}
        let tracker = SeatHeartbeatTracker()
        var now: Int64 = 0
        var attempts = 0
        var diagnostics: [String] = []
        var sleeps: [UInt64] = []
        await runSeatHeartbeatLoop(
            tracker: tracker,
            nowMs: { now },
            sleep: { ms in sleeps.append(ms); now += Int64(ms) },
            beat: {
                attempts += 1
                if attempts <= 2 { throw Boom() }
            },
            onDiagnostic: { diagnostics.append($0) },
            maxBeats: 3)
        XCTAssertEqual(diagnostics.count, 2)
        XCTAssertTrue(diagnostics[0].contains("heartbeat failed (#1)"))
        XCTAssertTrue(diagnostics[1].contains("heartbeat failed (#2)"))
        XCTAssertEqual(sleeps, [3_000, 6_000])
        XCTAssertEqual(tracker.consecutiveFailures, 0)
        XCTAssertTrue(tracker.isFresh(nowMs: now))
    }

    func testSeatHeartbeatBeforeReplyRetriesOnce() async {
        struct Boom: Error {}
        let tracker = SeatHeartbeatTracker()
        var attempts = 0
        var diagnostics: [String] = []
        let ok = await heartbeatBeforeReply(
            tracker: tracker,
            nowMs: { 100_000 },
            sleep: { _ in },
            beat: {
                attempts += 1
                if attempts == 1 { throw Boom() }
            },
            onDiagnostic: { diagnostics.append($0) })
        XCTAssertTrue(ok)
        XCTAssertEqual(attempts, 2)
        XCTAssertEqual(diagnostics.count, 1)
        XCTAssertTrue(diagnostics[0].hasPrefix("pre-reply heartbeat failed"))
        XCTAssertTrue(tracker.isFresh(nowMs: 100_000))
    }

    func testSeatHeartbeatBeforeReplyDoubleFailureDiagnosed() async {
        struct Boom: Error {}
        let tracker = SeatHeartbeatTracker()
        var diagnostics: [String] = []
        let ok = await heartbeatBeforeReply(
            tracker: tracker,
            nowMs: { 200_000 },
            sleep: { _ in },
            beat: { throw Boom() },
            onDiagnostic: { diagnostics.append($0) })
        XCTAssertFalse(ok)
        XCTAssertEqual(diagnostics.count, 2)
        XCTAssertEqual(tracker.consecutiveFailures, 2)
        XCTAssertFalse(tracker.isFresh(nowMs: 200_000))
    }
    func testConversationPolicyChannelAlwaysIndependent() {
        XCTAssertEqual(WebSeatConversationPolicy.target(
            isDM: false, storedThread: "https://chatgpt.com/c/1"), "new")
        XCTAssertEqual(WebSeatConversationPolicy.target(
            isDM: false, storedThread: nil), "new")
        XCTAssertFalse(WebSeatConversationPolicy.shouldRememberThread(isDM: false))
        XCTAssertEqual(WebSeatConversationPolicy.target(
            isDM: true, storedThread: "https://chatgpt.com/c/1"),
            "https://chatgpt.com/c/1")
        XCTAssertEqual(WebSeatConversationPolicy.target(
            isDM: true, storedThread: nil), "new")
        XCTAssertTrue(WebSeatConversationPolicy.shouldRememberThread(isDM: true))
    }

    func testGenericLayerDescriptorsFailClosed() {
        XCTAssertEqual(WebSeatIsolationDescriptors.all.count, 27)
        XCTAssertEqual(
            WebSeatIsolationDescriptors.genericLayerProviderIds.count, 23)
        XCTAssertEqual(
            Set(WebSeatIsolationDescriptors.all.map(\.providerId)),
            Set(WebSeatPresets.all.map(\.providerId)))
        func ok(_ provider: String, _ path: String,
                msgs: Int = 0, known: Bool = true) -> Bool {
            WebSeatVerifyPolicy.targetOk(
                usesClaudeDriver: false, target: "new", path: path,
                messageCount: msgs, sameSite: true, composer: true,
                href: "https://example.com/", providerId: provider,
                messagesKnown: known)
        }
        XCTAssertTrue(ok("muse", "/"))
        XCTAssertFalse(ok("muse", "/", msgs: 1))
        XCTAssertFalse(ok("muse", "/chat/1"))
        XCTAssertFalse(ok("muse", "/", known: false))
        for provider in [
            "grok", "deepseek", "qwen", "kimi", "meta", "copilot",
            "perplexity", "poe", "mistral", "huggingchat", "falcon",
            "sarvam", "sakana", "zhipu", "wenxin", "yuanbao",
            "minimax", "xinghuo", "stepfun", "qwen-global",
            "kimi-global", "zhipu-global",
        ] {
            let d = WebSeatIsolationDescriptors.forProvider(provider)!
            XCTAssertFalse(d.countReliable, provider)
            XCTAssertFalse(ok(provider, d.freshPaths[0]), provider)
        }
        XCTAssertFalse(ok("custom", "/"))
        XCTAssertTrue(WebSeatVerifyPolicy.targetOk(
            usesClaudeDriver: false,
            target: "https://www.meta.ai/chat/1", path: "/chat/1",
            messageCount: 2, sameSite: true, composer: true,
            href: "https://www.meta.ai/chat/1",
            providerId: "meta", messagesKnown: false))
        XCTAssertTrue(GenericSeatScripts.probe.contains("msgsKnown: false"))
        XCTAssertTrue(SiteSeatScripts.scriptSet(providerId: "muse")
            .probe.contains("msgsKnown: true"))
        XCTAssertTrue(SiteSeatScripts.scriptSet(providerId: "grok")
            .probe.contains("msgsKnown: false"))
    }


    // MARK: 四腿独立引擎隔离（358，mirror Android
    // WebSeatIndependentEnginesTest）

    private func independentAllScripts(
        _ set: WebSeatScriptSet) -> String {
        [set.probe, set.focusProbe, set.insertTemplate,
         set.send, set.sendEnter, set.confirm, set.extract,
         set.health].joined(separator: "\n")
    }

    private func fourIndependentEngines()
        -> [(String, WebSeatScriptSet)] {
        [("gpt", GptSeatScripts.scriptSet()),
         ("doubao", DoubaoSeatScripts.scriptSet()),
         ("gemini", GeminiSeatScripts.scriptSet()),
         ("claude", ClaudeSeatScripts.scriptSet())]
    }

    private func assertScriptSetsFieldEqual(
        _ lhs: WebSeatScriptSet, _ rhs: WebSeatScriptSet,
        _ label: String) {
        XCTAssertEqual(lhs.probe, rhs.probe, label + " probe")
        XCTAssertEqual(
            lhs.focusProbe, rhs.focusProbe, label + " focusProbe")
        XCTAssertEqual(
            lhs.insertTemplate, rhs.insertTemplate,
            label + " insertTemplate")
        XCTAssertEqual(lhs.send, rhs.send, label + " send")
        XCTAssertEqual(
            lhs.sendEnter, rhs.sendEnter, label + " sendEnter")
        XCTAssertEqual(lhs.confirm, rhs.confirm, label + " confirm")
        XCTAssertEqual(lhs.extract, rhs.extract, label + " extract")
        XCTAssertEqual(lhs.health, rhs.health, label + " health")
    }

    func testIndependentEnginesProduceDistinctScriptSets() {
        // 374: Gemini EXTRACT window widened to 150
        // polls (cold serial rebuild generation can
        // start after the old 20-poll fail-fast).
        XCTAssertTrue(
            GeminiSeatScripts.scriptSet().extract
                .contains("emptyPolls: 150"))
        let engines = fourIndependentEngines()
        for i in engines.indices {
            for j in engines.indices where j > i {
                XCTAssertNotEqual(
                    engines[i].1, engines[j].1,
                    engines[i].0 + " vs " + engines[j].0)
            }
        }
    }

    func testIndependentEngineDispatchAndLibraryRouting() {
        // 兼容入口 SiteSeatScripts.scriptSet(四家) 分发到
        // 各自独立引擎，含 netProbeOverride 转发，逐字段相等。
        assertScriptSetsFieldEqual(
            GptSeatScripts.scriptSet(),
            SiteSeatScripts.scriptSet(providerId: "gpt"), "gpt dispatch")
        assertScriptSetsFieldEqual(
            DoubaoSeatScripts.scriptSet(),
            SiteSeatScripts.scriptSet(providerId: "doubao"),
            "doubao dispatch")
        assertScriptSetsFieldEqual(
            GeminiSeatScripts.scriptSet(),
            SiteSeatScripts.scriptSet(providerId: "gemini"),
            "gemini dispatch")
        assertScriptSetsFieldEqual(
            ClaudeSeatScripts.scriptSet(),
            SiteSeatScripts.scriptSet(providerId: "claude"),
            "claude dispatch")
        assertScriptSetsFieldEqual(
            GptSeatScripts.scriptSet(netProbeOverride: false),
            SiteSeatScripts.scriptSet(
                providerId: "gpt", netProbeOverride: false),
            "gpt netProbeOverride")
        assertScriptSetsFieldEqual(
            DoubaoSeatScripts.scriptSet(netProbeOverride: true),
            SiteSeatScripts.scriptSet(
                providerId: "doubao", netProbeOverride: true),
            "doubao netProbeOverride")
        assertScriptSetsFieldEqual(
            GeminiSeatScripts.scriptSet(netProbeOverride: false),
            SiteSeatScripts.scriptSet(
                providerId: "gemini", netProbeOverride: false),
            "gemini netProbeOverride")
        assertScriptSetsFieldEqual(
            ClaudeSeatScripts.scriptSet(netProbeOverride: true),
            SiteSeatScripts.scriptSet(
                providerId: "claude", netProbeOverride: true),
            "claude netProbeOverride")
        // WebSeatScriptLibrary 三家直连独立引擎。
        assertScriptSetsFieldEqual(
            GptSeatScripts.scriptSet(),
            WebSeatScriptLibrary.builtinSet(driverId: "gpt-web"),
            "gpt library")
        assertScriptSetsFieldEqual(
            DoubaoSeatScripts.scriptSet(),
            WebSeatScriptLibrary.builtinSet(driverId: "doubao-web"),
            "doubao library")
        assertScriptSetsFieldEqual(
            GeminiSeatScripts.scriptSet(),
            WebSeatScriptLibrary.builtinSet(driverId: "gemini-web"),
            "gemini library")
        // 未知 provider 仍回落 generic，不借四家判定。
        assertScriptSetsFieldEqual(
            WebSeatScriptLibrary.genericSet(),
            SiteSeatScripts.scriptSet(providerId: "nope"),
            "unknown generic")
    }

    func testIndependentEngineSignaturesStayInOwnEngine() {
        let signatures: [(String, [String])] = [
            ("gpt", ["data-message-author-role", "prompt-textarea"]),
            ("doubao", ["receive_message", "message_text_content"]),
            ("gemini", ["ql-editor", "model-response", "user-query",
                        "rich-textarea"]),
            ("claude", ["assistant-message", "standard-markdown"]),
        ]
        let scripts = Dictionary(uniqueKeysWithValues:
            fourIndependentEngines().map {
                ($0.0, independentAllScripts($0.1))
            })
        for (owner, sigs) in signatures {
            for sig in sigs {
                XCTAssertTrue(
                    scripts[owner]?.contains(sig) == true,
                    owner + " owns " + sig)
                for (other, text) in scripts where other != owner {
                    XCTAssertFalse(
                        text.contains(sig),
                        sig + " leaked into " + other)
                }
            }
        }
    }

    func testSharedTemplateCarriesNoFourLegSignatures() {
        // GPT 签名取 prompt-textarea / composer-submit-button：
        // data-message-author-role 是 muse 自家 spec 也在用的
        // DOM 约定，不算 GPT 独占签名，故不在此列。
        let fourLegSignatures = [
            "prompt-textarea", "composer-submit-button",
            "receive_message", "message_text_content",
            "ql-editor", "model-response", "user-query",
            "rich-textarea",
            "assistant-message", "standard-markdown",
        ]
        for provider in ["grok", "muse", "deepseek", "qwen", "kimi"] {
            let set = SiteSeatScripts.scriptSet(providerId: provider)
            let text = independentAllScripts(set)
            for sig in fourLegSignatures {
                XCTAssertFalse(
                    text.contains(sig),
                    sig + " leaked into shared " + provider)
            }
            // 共享五家仍是各自 spec，不是 generic 回落。
            XCTAssertNotEqual(
                set.probe,
                WebSeatScriptLibrary.genericSet().probe,
                provider + " not generic")
        }
    }

    func testSharedTemplateSourceCarriesNoFourLegJudgement()
        throws {
        // 源码级隔离（358 GPT 返修）：不只看生成脚本，
        // 直接读 SharedSiteSeatScripts 源码段，断言四家
        // 专属 Spec 字段/判定分支/辅助逻辑已彻底移除。
        // SiteSeatScripts 只剩兼容分发，不在断言段内。
        let sourceURL = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appendingPathComponent(
                "WhereverCodeAgent/Services/WebSeat.swift")
        let text = try String(
            contentsOf: sourceURL, encoding: .utf8)
        let start = try XCTUnwrap(text.range(
            of: "private enum SharedSiteSeatScripts"))
        let end = try XCTUnwrap(text.range(
            of: "public enum GenericReplyPicker"))
        let shared = String(text[start.lowerBound..<end.lowerBound])
        let forbidden = [
            "riskCircuit", "sendBtnJs", "rowVisibleFallback",
            "netProbe", "wcRisk", "wcNet", "__wcNet",
            "StreamGenerate", "backend-api",
            "confirmNormalizedEmpty", "wcDoubaoConfirm",
            "sendAnySize", "confirmAnyComposer",
            "stopAnySize", "strictRowText",
            "structureEmptyPolls", "wcGemini", "geminiDiag",
            "wcStopAny", "wcGenerating", "wcFindQuill",
            "ql-editor", "ql-blank", "rich-textarea",
            "user-query", "prompt-textarea",
            "receive_message", "assistant-message",
            "standard-markdown", "gpt", "doubao",
            "gemini", "claude", "ChatGPT", "Claude", "Doubao"]
        for token in forbidden {
            XCTAssertFalse(
                shared.contains(token),
                token + " in shared template source")
        }
    }

    func testIndependentLegSpecFieldOwnership() throws {
        // 358 返修阻断3：逐腿 Spec 只保留本家真正使用的字段。
        // 直接读源码 Spec 段（声明到 jsList 前），断言其他腿
        // 专属字段名不出现；本家标志字段必须仍在。
        let services = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appendingPathComponent(
                "WhereverCodeAgent/Services")
        func specSegment(_ fileName: String) throws -> String {
            let text = try String(
                contentsOf: services.appendingPathComponent(
                    fileName),
                encoding: .utf8)
            let start = try XCTUnwrap(
                text.range(of: "private struct Spec {"))
            let end = try XCTUnwrap(text.range(
                of: "private static func jsList",
                range: start.lowerBound..<text.endIndex))
            return String(
                text[start.lowerBound..<end.lowerBound])
        }
        let legs: [(String, String, [String], String)] = [
            ("gpt", "GptSeatScripts.swift",
             ["gemini", "strictRowText", "sendAnySize",
              "confirmAnyComposer", "sendBtnJs",
              "confirmNormalizedEmpty", "rowVisibleFallback",
              "netProbe"],
             "riskCircuit"),
            ("doubao", "DoubaoSeatScripts.swift",
             ["gemini", "generatingSr", "sendBtnJs",
              "rowVisibleFallback", "netProbe", "stallPolls",
              "riskCircuit"],
             "confirmNormalizedEmpty"),
            ("gemini", "GeminiSeatScripts.swift",
             ["strictRowText", "stopAnySize", "generatingSr",
              "structureEmptyPolls", "confirmNormalizedEmpty",
              "rowVisibleFallback", "netProbe", "stallPolls",
              "riskCircuit"],
             "sendBtnJs"),
            ("claude", "ClaudeSeatScripts.swift",
             ["gemini", "stopAnySize", "generatingSr",
              "structureEmptyPolls", "sendAnySize",
              "confirmAnyComposer", "sendBtnJs",
              "confirmNormalizedEmpty", "netProbe",
              "stallPolls", "riskCircuit"],
             "rowVisibleFallback"),
        ]
        for (leg, fileName, forbidden, ownField) in legs {
            let segment = try specSegment(fileName)
            for field in forbidden {
                XCTAssertFalse(
                    segment.contains(field),
                    leg + " Spec must not declare " + field)
            }
            XCTAssertTrue(
                segment.contains(ownField),
                leg + " Spec keeps own " + ownField)
        }
    }

    func testClaudeChannelAndDmScriptSetsCoexist() {
        // 频道集（scriptSet）与 DM 组装集并存、互不等价：
        // 频道判定走 candidates/level/sr 构建体，DM 走
        // ClaudeSeatScripts 行流常量；拆分前后不变。
        let channel = ClaudeSeatScripts.scriptSet()
        let dm = WebSeatScriptLibrary.builtinSet(
            driverId: "claude-web")
        XCTAssertNotEqual(channel, dm)
        XCTAssertTrue(channel.extract.contains("candidates"))
        XCTAssertTrue(channel.extract.contains("assistant-message"))
        XCTAssertTrue(channel.extract.contains("standard-markdown"))
        XCTAssertEqual(dm.probe, ClaudeSeatScripts.probe)
        XCTAssertEqual(dm.focusProbe, ClaudeSeatScripts.focusProbe)
        XCTAssertEqual(
            dm.insertTemplate, ClaudeSeatScripts.insertTemplate)
        XCTAssertEqual(dm.send, ClaudeSeatScripts.send)
        XCTAssertEqual(dm.sendEnter, ClaudeSeatScripts.sendByEnter)
        XCTAssertEqual(dm.confirm, ClaudeSeatScripts.confirm)
        XCTAssertEqual(dm.extract, ClaudeSeatScripts.extractLast)
        XCTAssertEqual(dm.health, ClaudeSeatScripts.health)
    }

    func testIndependentLegSpecValuesMatchBaseline358()
        throws {
        // 358返修A（mirror Android
        // independentLegSpecValuesMatchBaseline358）：四家
        // 原有 Spec 字段值逐字段对基线 main
        // e0aa11a3cbf5e522ae7dd1c45a2d47537262bc9d
        // (ios WhereverCodeAgent/Services/WebSeat.swift
        // SiteSeatScripts Spec 声明默认值 + 各家实例赋值
        // 合并后的有效值；四家基线值与 Android 端一致)。
        // 下表为基线 21 字段全量有效值（列表以换行连接，
        // null/MAX 为字面标记）。本测试解析现行各腿源码
        // Spec 声明+实例，断言保留字段逐字段等于基线；
        // 删除字段恰为 dropped 集合且基线均为惰性默认
        // （false/null/20/MAX），唯一例外 netProbe 已迁
        // 为 scriptSet(netProbeOverride:) 本腿默认
        // （gpt/gemini=true，doubao/claude=false）；无新增
        // 字段。真机 NOT_RUN。
        let baseline: [String: [String: String]] = [
            "gpt": [
                "composer": "#prompt-textarea\n[data-testid=\"prompt-textarea\"]\ndiv[contenteditable=\"true\"]#prompt-textar" +
                    "ea\nform div[contenteditable=\"true\"]",
                "send": "button[data-testid=\"send-button\"]\n#composer-submit-button\nbutton[aria-label*=\"Send prompt\"" +
                    " i]\nbutton[aria-label*=\"Send\" i]\nbutton[aria-label*=\"发送\"]",
                "stop": "button[data-testid=\"stop-button\"]\nbutton[aria-label*=\"Stop generating\" i]\nbutton[aria-label*=\"停止生成\"]",
                "replies": "[data-message-author-role=\"assistant\"] .markdown",
                "gemini": "false",
                "users": "[data-message-author-role=\"user\"]",
                "rows": "[data-message-author-role=\"assistant\"]",
                "rowText": ".markdown, .prose",
                "strictRowText": "false",
                "countReliable": "true",
                "stopAnySize": "true",
                "generatingSr": "true",
                "structureEmptyPolls": "150",
                "sendAnySize": "false",
                "confirmAnyComposer": "false",
                "sendBtnJs": "null",
                "confirmNormalizedEmpty": "false",
                "rowVisibleFallback": "false",
                "netProbe": "true",
                "stallPolls": "90",
                "riskCircuit": "true",
            ],
            "doubao": [
                "composer": ".ProseMirror[contenteditable=\"true\"]\ndiv.ProseMirror\ntextarea[placeholder*=\"发消息\"]\ndiv[cont" +
                    "enteditable=\"true\"][aria-label*=\"发消息\"]",
                "send": "button.bg-dbx-fill-highlight\nbutton[aria-label*=\"发送\"]\nbutton[data-testid*=\"send\" i]",
                "stop": "button[aria-label*=\"停止生成\"]\nbutton[aria-label*=\"停止\"]\n[role=\"button\"][aria-label*=\"停止\"]\nbutt" +
                    "on[data-testid*=\"stop\" i]",
                "replies": "[data-testid=\"receive_message\"] [data-testid=\"message_text_content\"]",
                "gemini": "false",
                "users": "",
                "rows": "[data-testid=\"receive_message\"]",
                "rowText": "[data-testid=\"message_text_content\"]",
                "strictRowText": "true",
                "countReliable": "true",
                "stopAnySize": "true",
                "generatingSr": "false",
                "structureEmptyPolls": "75",
                "sendAnySize": "true",
                "confirmAnyComposer": "true",
                "sendBtnJs": "null",
                "confirmNormalizedEmpty": "true",
                "rowVisibleFallback": "false",
                "netProbe": "false",
                "stallPolls": "MAX",
                "riskCircuit": "false",
            ],
            "gemini": [
                "composer": "rich-textarea .ql-editor\n.ql-editor[contenteditable=\"true\"]",
                "send": "button[aria-label=\"Send message\"]\nbutton[aria-label*=\"发送消息\"]\nbutton[aria-label*=\"发送\"]\nbutt" +
                    "on.send-button\nbutton[data-test-id=\"send-button\"]",
                "stop": "button[aria-label*=\"Stop response\" i]\nbutton[aria-label*=\"停止生成\"]",
                "replies": "model-response message-content, model-response .model-response-text, .model-response-text",
                "gemini": "true",
                "users": "user-query",
                "rows": "model-response",
                "rowText": "message-content, .model-response-text",
                "strictRowText": "false",
                "countReliable": "true",
                "stopAnySize": "false",
                "generatingSr": "false",
                "structureEmptyPolls": "20",
                "sendAnySize": "true",
                "confirmAnyComposer": "true",
                "sendBtnJs": "const wcGeminiSendReady = el => { if (!el || el.disabled || el.readOnly || el.getAttribute('aria-disabled') === 'true' || el.getAttribute('aria-hidden') === 'true') return false; if (el.hasAttribute && el.hasAttribute('hidden')) return false; if (el.closest && el.closest('[hidden],[aria-hidden=\"true\"]')) return false; try { var n = el; var sized = !!(el.offsetWidth > 0 || el.offsetHeight > 0); while (n) { if ((n.hasAttribute && (n.hasAttribute('hidden') || n.hasAttribute('inert'))) || (n.getAttribute && n.getAttribute('aria-hidden') === 'true') || (n.style && (n.style.display === 'none' || n.style.visibility === 'hidden' || n.style.visibility === 'collapse')) || (typeof window !== 'undefined' && window.getComputedStyle && (function () { try { var cs = window.getComputedStyle(n); return !!cs && (cs.display === 'none' || (sized && (cs.visibility === 'hidden' || cs.visibility === 'collapse'))); } catch (err) { return false; } })())) return false; n = n.parentElement; } } catch (e) {} return true; }; const wcSendBtn = () => { const sels = __WC_SEND_SELS__; var fallback = null; for (var i = 0; i < sels.length; i++) { var els = document.querySelectorAll(sels[i]); for (var j = 0; j < els.length; j++) { var el = els[j]; if (!wcGeminiSendReady(el)) continue; if (wcVis(el)) return el; if (!fallback) fallback = el; } } return fallback; };",
                "confirmNormalizedEmpty": "false",
                "rowVisibleFallback": "false",
                "netProbe": "true",
                "stallPolls": "MAX",
                "riskCircuit": "false",
            ],
            "claude": [
                "composer": "div[contenteditable=\"true\"]",
                "send": "button[aria-label*=\"发送消息\"]\nbutton[aria-label*=\"Send message\" i]",
                "stop": "button[aria-label*=\"Stop\" i]\nbutton[aria-label*=\"停止\"]",
                "replies": "[data-testid=\"assistant-message\"] [class*=\"standard-markdown\"], [data-testid=\"assistant-message\"] .prose",
                "gemini": "false",
                "users": "[data-testid=\"user-message\"]",
                "rows": "[data-testid=\"assistant-message\"]",
                "rowText": "[class*=\"standard-markdown\"], .markdown, .prose",
                "strictRowText": "true",
                "countReliable": "true",
                "stopAnySize": "false",
                "generatingSr": "false",
                "structureEmptyPolls": "20",
                "sendAnySize": "false",
                "confirmAnyComposer": "false",
                "sendBtnJs": "null",
                "confirmNormalizedEmpty": "false",
                "rowVisibleFallback": "true",
                "netProbe": "false",
                "stallPolls": "MAX",
                "riskCircuit": "false",
            ],
        ]
        let dropped: [String: Set<String>] = [
            "gpt": ["gemini", "strictRowText", "sendAnySize",
                    "confirmAnyComposer", "sendBtnJs",
                    "confirmNormalizedEmpty",
                    "rowVisibleFallback", "netProbe"],
            "doubao": ["gemini", "generatingSr", "sendBtnJs",
                       "rowVisibleFallback", "netProbe",
                       "stallPolls", "riskCircuit"],
            "gemini": ["strictRowText", "stopAnySize",
                       "generatingSr", "structureEmptyPolls",
                       "confirmNormalizedEmpty",
                       "rowVisibleFallback", "netProbe",
                       "stallPolls", "riskCircuit"],
            "claude": ["gemini", "stopAnySize",
                       "generatingSr", "structureEmptyPolls",
                       "sendAnySize", "confirmAnyComposer",
                       "sendBtnJs", "confirmNormalizedEmpty",
                       "netProbe", "stallPolls", "riskCircuit"],
        ]
        let netProbeDefault = [
            "gpt": "true", "doubao": "false",
            "gemini": "true", "claude": "false"]
        let services = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent()
            .deletingLastPathComponent()
            .appendingPathComponent(
                "WhereverCodeAgent/Services")
        func stripComments(_ s: String) -> String {
            var out = ""
            let chars = Array(s)
            var i = 0
            var inStr = false
            while i < chars.count {
                let c = chars[i]
                if inStr {
                    out.append(c)
                    if c == "\\", i + 1 < chars.count {
                        out.append(chars[i + 1]); i += 1
                    } else if c == "\"" { inStr = false }
                    i += 1
                } else if c == "\"" {
                    inStr = true; out.append(c); i += 1
                } else if c == "/", i + 1 < chars.count,
                          chars[i + 1] == "/" {
                    while i < chars.count, chars[i] != "\n" {
                        i += 1
                    }
                } else {
                    out.append(c); i += 1
                }
            }
            return out
        }
        func balancedBody(
            _ s: String, _ openIdx: Int,
            _ open: Character, _ close: Character
        ) throws -> String {
            let chars = Array(s)
            var depth = 0
            var inStr = false
            var i = openIdx
            while i < chars.count {
                let c = chars[i]
                if inStr {
                    if c == "\\" { i += 1 }
                    else if c == "\"" { inStr = false }
                } else if c == "\"" { inStr = true }
                else if c == open { depth += 1 }
                else if c == close {
                    depth -= 1
                    if depth == 0 {
                        return String(
                            chars[(openIdx + 1)..<i])
                    }
                }
                i += 1
            }
            throw NSError(
                domain: "spec358", code: 1,
                userInfo: [NSLocalizedDescriptionKey:
                    "unbalanced Spec body"])
        }
        func splitTop(_ s: String, _ sep: Character)
            -> [String] {
            var parts: [String] = []
            var depth = 0
            var inStr = false
            var cur = ""
            let chars = Array(s)
            var i = 0
            while i < chars.count {
                let c = chars[i]
                if inStr {
                    cur.append(c)
                    if c == "\\", i + 1 < chars.count {
                        cur.append(chars[i + 1]); i += 1
                    } else if c == "\"" { inStr = false }
                } else if c == "\"" {
                    inStr = true; cur.append(c)
                } else if c == "(" || c == "[" || c == "{" {
                    depth += 1; cur.append(c)
                } else if c == ")" || c == "]" || c == "}" {
                    depth -= 1; cur.append(c)
                } else if c == sep, depth == 0 {
                    parts.append(cur); cur = ""
                } else { cur.append(c) }
                i += 1
            }
            if !cur.trimmingCharacters(
                in: .whitespacesAndNewlines).isEmpty {
                parts.append(cur)
            }
            return parts.map {
                $0.trimmingCharacters(
                    in: .whitespacesAndNewlines)
            }.filter { !$0.isEmpty }
        }
        func decodeString(_ lit: String) -> String {
            let t = lit.trimmingCharacters(
                in: .whitespacesAndNewlines)
            let chars = Array(t)
            guard chars.count >= 2, chars.first == "\"",
                  chars.last == "\"" else {
                XCTFail("string literal " + t)
                return t
            }
            var out = ""
            var i = 1
            while i < chars.count - 1 {
                let c = chars[i]
                if c == "\\", i + 1 < chars.count - 1 {
                    switch chars[i + 1] {
                    case "n": out.append("\n")
                    case "r": out.append("\r")
                    case "t": out.append("\t")
                    case "\"": out.append("\"")
                    case "\\": out.append("\\")
                    default: out.append(chars[i + 1])
                    }
                    i += 2
                } else {
                    out.append(c); i += 1
                }
            }
            return out
        }
        func canonValue(_ raw: String) throws -> String {
            let v = raw.trimmingCharacters(
                in: .whitespacesAndNewlines)
            if v.hasPrefix("[") {
                return try splitTop(
                    balancedBody(v, 0, "[", "]"), ",")
                    .map { decodeString($0) }
                    .joined(separator: "\n")
            }
            if v.hasPrefix("\"") {
                return splitTop(v, "+")
                    .map { decodeString($0) }.joined()
            }
            if v == "Int.max" { return "MAX" }
            if v == "nil" { return "null" }
            return v
        }
        let legFiles = [
            "gpt": "GptSeatScripts.swift",
            "doubao": "DoubaoSeatScripts.swift",
            "gemini": "GeminiSeatScripts.swift",
            "claude": "ClaudeSeatScripts.swift"]
        for (leg, fileName) in legFiles {
            let text = try String(
                contentsOf: services.appendingPathComponent(
                    fileName),
                encoding: .utf8)
            let declMarker = "private struct Spec {"
            let declRange = try XCTUnwrap(
                text.range(of: declMarker),
                leg + " Spec decl")
            let declOpen = text.distance(
                from: text.startIndex,
                to: declRange.upperBound) - 1
            let declBody = stripComments(try balancedBody(
                text, declOpen, "{", "}"))
            var defaults: [String: String] = [:]
            var declared: Set<String> = []
            for line in declBody.split(separator: "\n") {
                let t = line.trimmingCharacters(
                    in: .whitespaces)
                guard t.hasPrefix("let ")
                        || t.hasPrefix("var ") else {
                    continue
                }
                let rest = String(t.dropFirst(4))
                guard let colon = rest.firstIndex(of: ":")
                else {
                    XCTFail(leg + " decl parse " + t)
                    continue
                }
                let name = String(rest[..<colon])
                    .trimmingCharacters(in: .whitespaces)
                declared.insert(name)
                let after = String(
                    rest[rest.index(after: colon)...])
                if let eq = after.firstIndex(of: "=") {
                    defaults[name] = try canonValue(
                        String(after[after.index(
                            after: eq)...]))
                }
            }
            let instRange = try XCTUnwrap(
                text.range(
                    of: "return Spec(",
                    range: declRange.upperBound..<text.endIndex),
                leg + " Spec instance")
            let instOpen = text.distance(
                from: text.startIndex,
                to: instRange.upperBound) - 1
            let instBody = stripComments(try balancedBody(
                text, instOpen, "(", ")"))
            var effective = defaults
            for part in splitTop(instBody, ",") {
                guard let colon = part.firstIndex(of: ":")
                else {
                    XCTFail(leg + " inst parse " + part)
                    continue
                }
                let name = String(part[..<colon])
                    .trimmingCharacters(
                        in: .whitespacesAndNewlines)
                effective[name] = try canonValue(
                    String(part[part.index(
                        after: colon)...]))
            }
            let base = try XCTUnwrap(baseline[leg])
            XCTAssertEqual(base.count, 21,
                           leg + " baseline field count")
            XCTAssertEqual(
                declared.union(dropped[leg] ?? []),
                Set(base.keys),
                leg + " retained+dropped = baseline")
            XCTAssertTrue(
                declared.intersection(
                    dropped[leg] ?? []).isEmpty,
                leg + " retained/dropped disjoint")
            for field in declared {
                XCTAssertEqual(
                    effective[field], base[field],
                    leg + "." + field
                        + " vs baseline e0aa11a3")
            }
            for field in dropped[leg] ?? [] {
                if field == "netProbe" { continue }
                XCTAssertTrue(
                    ["false", "null", "20", "MAX"]
                        .contains(base[field] ?? "?"),
                    leg + "." + field
                        + " dropped inert, baseline="
                        + (base[field] ?? "?"))
            }
            XCTAssertEqual(
                base["netProbe"], netProbeDefault[leg],
                leg + ".netProbe baseline")
            XCTAssertTrue(
                text.contains(
                    "let netProbe = netProbeOverride ?? "
                        + (netProbeDefault[leg] ?? "?")),
                leg + " netProbe relocated default")
        }
    }
}
