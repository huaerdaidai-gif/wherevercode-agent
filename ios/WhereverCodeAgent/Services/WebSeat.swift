// WhereverCode Agent — iOS
//
// 网页版 Agent 席位（chat 模式）：席位住在 App 内嵌浏览器里，用户在
// 官网页面里登录自己的账号（密码只输在官网页面，App 不经手），
// App 打开时席位在线、被 @ 即应声；App 关了席位休息，界面如实
// 标明状态。方案定版见方案便签 №21（2026-11-28 Funk 定标）。
//
// 本文件：站点目录、席位记录与存储、触发闸（纯函数）、Claude 驱动
// 的页面脚本与 WebView 会话。频道轮询与回帖在 WebSeatEngine.swift。
// 可插拔驱动框架（8 站目录、发送守卫、origin 规则）在
// WebSeatDriver.swift；云端 MCP 席位预设与配对载荷解析在
// SeatPairing.swift（与安卓实现等价，公开版席位住 App 本体）。
//
// 触发纪律与 Mac 上的网页腿桥一致（Funk 2026-11-28 立规）：席位
// 之间可以交流，但必须带 @——@ 相当于按门铃，谁按都算数；不带 @
// 的消息只有机主发的能触发（私聊与话题内跟进），其他席位不带 @
// 的发言永不触发，杜绝机器人互接话。

import Foundation
import UIKit
import WebKit

// MARK: - Site catalog

/// One web-seat site. Drivers are per-site and small; adding a site
/// is one catalog entry plus one driver implementation.
public struct WebSeatSite: Equatable, Sendable {
    public let driverId: String
    public let shortName: String
    public let displayName: String
    public let homeURL: URL
    /// The site's official origin (scheme + host), the root of the
    /// driver's origin allowlist.
    public let officialOrigin: String
    /// Handles that address this seat in channel text.
    public let mentionHandles: [String]
    /// Platform agent id the seat posts as. The agent must exist on
    /// the platform; the App issues its token with the owner's
    /// credential (PlatformTokenIssuer) and keeps it in the Keychain.
    public let platformAgentId: String

    public init(
        driverId: String,
        shortName: String,
        displayName: String,
        homeURL: URL,
        officialOrigin: String,
        mentionHandles: [String],
        platformAgentId: String
    ) {
        self.driverId = driverId
        self.shortName = shortName
        self.displayName = displayName
        self.homeURL = homeURL
        self.officialOrigin = officialOrigin
        self.mentionHandles = mentionHandles
        self.platformAgentId = platformAgentId
    }

    public static let claude = WebSeatSite(
        driverId: "claude-web",
        shortName: "Claude",
        displayName: "Claude（网页版）",
        homeURL: URL(string: "https://claude.ai/new")!,
        officialOrigin: "https://claude.ai",
        mentionHandles: ["@Claude（网页版）", "@Claude(网页版)", "@claude-web", "@所有人"],
        platformAgentId: "claude-web")

    public static let chatgpt = WebSeatSite(
        driverId: "chatgpt-web",
        shortName: "ChatGPT",
        displayName: "ChatGPT（网页版）",
        homeURL: URL(string: "https://chatgpt.com/")!,
        officialOrigin: "https://chatgpt.com",
        mentionHandles: ["@ChatGPT（网页版）", "@ChatGPT(网页版)", "@chatgpt-web", "@所有人"],
        platformAgentId: "chatgpt-web")

    public static let gemini = WebSeatSite(
        driverId: "gemini-web",
        shortName: "Gemini",
        displayName: "Gemini（网页版）",
        homeURL: URL(string: "https://gemini.google.com/")!,
        officialOrigin: "https://gemini.google.com",
        mentionHandles: ["@Gemini（网页版）", "@Gemini(网页版)", "@gemini-web", "@所有人"],
        platformAgentId: "gemini-web")

    public static let grok = WebSeatSite(
        driverId: "grok-web",
        shortName: "Grok",
        displayName: "Grok（网页版）",
        homeURL: URL(string: "https://grok.com/")!,
        officialOrigin: "https://grok.com",
        mentionHandles: ["@Grok（网页版）", "@Grok(网页版)", "@grok-web", "@所有人"],
        platformAgentId: "grok-web")

    public static let doubao = WebSeatSite(
        driverId: "doubao-web",
        shortName: "豆包",
        displayName: "豆包（网页版）",
        homeURL: URL(string: "https://www.doubao.com/")!,
        officialOrigin: "https://www.doubao.com",
        mentionHandles: ["@豆包（网页版）", "@豆包(网页版)", "@doubao-web", "@所有人"],
        platformAgentId: "doubao-web")

    public static let deepseek = WebSeatSite(
        driverId: "deepseek-web",
        shortName: "DeepSeek",
        displayName: "DeepSeek（网页版）",
        homeURL: URL(string: "https://chat.deepseek.com/")!,
        officialOrigin: "https://chat.deepseek.com",
        mentionHandles: ["@DeepSeek（网页版）", "@DeepSeek(网页版)", "@deepseek-web", "@所有人"],
        platformAgentId: "deepseek-web")

    public static let qianwen = WebSeatSite(
        driverId: "qianwen-web",
        shortName: "千问",
        displayName: "千问（网页版）",
        homeURL: URL(string: "https://tongyi.aliyun.com/")!,
        officialOrigin: "https://tongyi.aliyun.com",
        mentionHandles: ["@千问（网页版）", "@千问(网页版)", "@qianwen-web", "@所有人"],
        platformAgentId: "qianwen-web")

    public static let kimi = WebSeatSite(
        driverId: "kimi-web",
        shortName: "Kimi",
        displayName: "Kimi（网页版）",
        homeURL: URL(string: "https://www.kimi.com/")!,
        officialOrigin: "https://www.kimi.com",
        mentionHandles: ["@Kimi（网页版）", "@Kimi(网页版)", "@kimi-web", "@所有人"],
        platformAgentId: "kimi-web")

    /// The built-in catalog: 8 sites, each with a pluggable driver
    /// in WebSeatDriverRegistry. Order matches Android's catalog.
    public static let all: [WebSeatSite] = [
        .claude, .chatgpt, .gemini, .grok, .doubao, .deepseek, .qianwen, .kimi,
    ]

    public static func site(driverId: String) -> WebSeatSite? {
        WebSeatDriverRegistry.shared.driverFor(driverId)?.site
            ?? all.first { $0.driverId == driverId }
    }

    /// Handles of every other known seat (web seats plus the
    /// channel's other regulars), for the gate's "addressed
    /// elsewhere" check. Mirrors the Mac bridges' OTHER_HANDLES.
    public static let knownHandles: [String] = [
        "@GPT Chat", "@gpt-chat", "@ChatGPT", "@GPT",
        "@Gemini Chat", "@gemini-chat", "@Gemini",
        "@Grok Chat", "@grok-chat", "@Grok",
        "@Claude Chat", "@claude-chat", "@Claude",
        "@Codex", "@Muse", "@Kimi", "@AGY", "@Manus", "@LeChat",
        "@千问", "@Qwen", "@豆包", "@Kiro", "@Cursor", "@DeepSeek",
    ]

    public func otherHandles() -> [String] {
        let own = Set(mentionHandles)
        return WebSeatSite.knownHandles.filter { !own.contains($0) && $0 != "@所有人" }
    }
}

// MARK: - Seat record & store

public struct WebSeatRecord: Codable, Equatable, Identifiable, Sendable {
    public var id: String { seatId }
    public var seatId: String
    public var driverId: String
    public var displayName: String
    public var platformAgentId: String
    /// WKWebsiteDataStore identifier (UUID string): the seat's
    /// private, persistent browser profile — its login lives here
    /// and nowhere else.
    public var dataStoreId: String
    public var channelIds: [String] = []
    public var enabled: Bool = true
    public var createdAtEpochSeconds: Int64 = 0
    /// Driver release gate for this seat (persisted as the wire
    /// string, e.g. "observe_only"); defaults to observe-only.
    public var driverGate: DriverGate = .observeOnly
    /// Emergency stop: when on, the seat never auto-sends.
    public var killSwitch: Bool = false
    /// The owner took over manually in the browser; auto-send pauses
    /// until they hand it back.
    public var manualHandoff: Bool = false
    /// The owner's consent grant for this seat (id + scope). Sending
    /// requires scope == allowSend; see WebSeatSendGuard.
    public var consentGrantId: String? = nil
    public var consentScope: WebSeatConsentScope = .observeOnly
    /// Thread keys whose send outcome is unknown (SUBMISSION_UNKNOWN):
    /// locked against auto-resend until the owner confirms manually.
    public var submissionUnknownThreads: [String] = []

    public init(seatId: String, site: WebSeatSite, dataStoreId: String) {
        self.seatId = seatId
        self.driverId = site.driverId
        self.displayName = site.displayName
        self.platformAgentId = site.platformAgentId
        self.dataStoreId = dataStoreId
    }

    public var site: WebSeatSite? { WebSeatSite.site(driverId: driverId) }

    private enum CodingKeys: String, CodingKey {
        case seatId, driverId, displayName, platformAgentId, dataStoreId
        case channelIds, enabled, createdAtEpochSeconds
        case driverGate, killSwitch, manualHandoff
        case consentGrantId, consentScope, submissionUnknownThreads
    }

    /// Lenient decoding: records written before the driver/consent
    /// fields existed decode with safe defaults (observe-only, no
    /// grant, no locks) — same contract as Android's fromJson.
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        seatId = try c.decode(String.self, forKey: .seatId)
        driverId = try c.decode(String.self, forKey: .driverId)
        displayName = try c.decode(String.self, forKey: .displayName)
        platformAgentId = try c.decode(String.self, forKey: .platformAgentId)
        dataStoreId = try c.decode(String.self, forKey: .dataStoreId)
        channelIds = try c.decodeIfPresent([String].self, forKey: .channelIds) ?? []
        enabled = try c.decodeIfPresent(Bool.self, forKey: .enabled) ?? true
        createdAtEpochSeconds = try c.decodeIfPresent(Int64.self, forKey: .createdAtEpochSeconds) ?? 0
        driverGate = DriverGate.fromWire(try c.decodeIfPresent(String.self, forKey: .driverGate))
        killSwitch = try c.decodeIfPresent(Bool.self, forKey: .killSwitch) ?? false
        manualHandoff = try c.decodeIfPresent(Bool.self, forKey: .manualHandoff) ?? false
        consentGrantId = try c.decodeIfPresent(String.self, forKey: .consentGrantId)
        consentScope = WebSeatConsentScope.fromWire(try c.decodeIfPresent(String.self, forKey: .consentScope))
        submissionUnknownThreads = try c.decodeIfPresent([String].self, forKey: .submissionUnknownThreads) ?? []
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(seatId, forKey: .seatId)
        try c.encode(driverId, forKey: .driverId)
        try c.encode(displayName, forKey: .displayName)
        try c.encode(platformAgentId, forKey: .platformAgentId)
        try c.encode(dataStoreId, forKey: .dataStoreId)
        try c.encode(channelIds, forKey: .channelIds)
        try c.encode(enabled, forKey: .enabled)
        try c.encode(createdAtEpochSeconds, forKey: .createdAtEpochSeconds)
        try c.encode(driverGate.wireValue, forKey: .driverGate)
        try c.encode(killSwitch, forKey: .killSwitch)
        try c.encode(manualHandoff, forKey: .manualHandoff)
        try c.encodeIfPresent(consentGrantId, forKey: .consentGrantId)
        try c.encode(consentScope.wireValue, forKey: .consentScope)
        try c.encode(submissionUnknownThreads, forKey: .submissionUnknownThreads)
    }
}

/// Seat persistence: records as one JSON list in the kv table
/// (same shape as AgentRegistryStore); tokens ONLY in the Keychain,
/// one item per seat.
public final class WebSeatStore {
    private let kv: KeyValueStore
    private let storageKey = "webseats.records.v1"

    public init(kv: KeyValueStore) {
        self.kv = kv
    }

    public func listSeats() throws -> [WebSeatRecord] {
        try kv.getJSON(storageKey, as: [WebSeatRecord].self) ?? []
    }

    public func saveSeat(_ record: WebSeatRecord) throws {
        var record = record
        if record.createdAtEpochSeconds == 0 {
            record.createdAtEpochSeconds = Int64(Date().timeIntervalSince1970)
        }
        var seats = try listSeats()
        if let index = seats.firstIndex(where: { $0.seatId == record.seatId }) {
            seats[index] = record
        } else {
            seats.append(record)
        }
        try kv.setJSON(storageKey, seats)
    }

    public func deleteSeat(seatId: String) throws {
        var seats = try listSeats()
        seats.removeAll { $0.seatId == seatId }
        try kv.setJSON(storageKey, seats)
        try? tokenStore(seatId: seatId).deleteToken()
    }

    // MARK: Token (Keychain only)

    private func tokenStore(seatId: String) -> KeychainStore {
        KeychainStore(service: "wherevercode.agent", account: "webseat-token-\(seatId)")
    }

    public func saveToken(_ token: String, seatId: String) throws {
        try tokenStore(seatId: seatId).saveToken(token)
    }

    public func loadToken(seatId: String) -> String? {
        try? tokenStore(seatId: seatId).loadToken()
    }

    public func hasToken(seatId: String) -> Bool {
        tokenStore(seatId: seatId).hasToken
    }
}

// MARK: - Trigger gate (pure; unit-tested)

public enum WebSeatGate {
    /// A valid structured recipients array takes precedence over body
    /// text; the platform broadcast marker is explicit. When both
    /// structured fields are absent/null, use the legacy rules below:
    /// seats may talk to each other, but an inter-seat message must carry
    /// an explicit @ of this seat. A message without an @ triggers only
    /// from the owner (the App's own platform agent id): his DMs always
    /// count, and his reply inside a thread the seat is part of continues
    /// unless it @s only someone else. @-less messages from other seats
    /// never trigger — no chain-talking.
    public static func shouldRespond(
        senderId: String,
        ownerAgentId: String,
        seatAgentId: String,
        text: String,
        threadRoot: String?,
        isDM: Bool,
        handles: [String],
        otherHandles: [String],
        mentions: [String]? = nil,
        mentionsInvalidReason: String? = nil,
        mentionsAll: Bool = false,
        channelMemberIds: Set<String>? = nil,
        diagnostic: ((String) -> Void)? = nil
    ) -> Bool {
        if senderId == seatAgentId { return false }
        if let mentionsInvalidReason {
            diagnostic?("invalid_mentions:\(mentionsInvalidReason)")
            return false
        }
        if let mentions {
            if mentions.contains(where: {
                $0.isEmpty || $0 != $0.trimmingCharacters(in: .whitespacesAndNewlines)
            }) {
                diagnostic?("invalid_mentions:invalid_member_id")
                return false
            }
            if !mentions.isEmpty {
                guard let channelMemberIds else {
                    diagnostic?("invalid_mentions:member_snapshot_unavailable")
                    return false
                }
                if mentions.contains(where: { !channelMemberIds.contains($0) }) {
                    diagnostic?("invalid_mentions:non_member_id")
                    return false
                }
            }
            // A server-authorized broadcast is explicit and independent of
            // the individual recipient array; otherwise the array wins over text.
            return mentionsAll || mentions.contains(seatAgentId)
        }
        if mentionsAll { return true }
        let mentioned = handles.contains { handle in
            if handle == "@所有人" { return text.contains(handle) }
            return containsExactHandle(text, handle: handle)
        }
        if mentioned { return true }
        if senderId != ownerAgentId { return false }
        if isDM { return true }
        let otherOnly = otherHandles.contains { text.contains($0) }
        return threadRoot != nil && !otherOnly
    }

    private static func containsExactHandle(_ text: String, handle: String) -> Bool {
        var searchRange = text.startIndex..<text.endIndex
        while let range = text.range(of: handle, options: [.caseInsensitive], range: searchRange) {
            let before = range.lowerBound == text.startIndex
                ? nil : text[text.index(before: range.lowerBound)]
            let after = range.upperBound == text.endIndex ? nil : text[range.upperBound]
            let beforeIsBoundary = before.map { $0 != "@" && !isNameCharacter($0) } ?? true
            let parenthesized = handle.hasSuffix(")") || handle.hasSuffix("）")
            let afterIsBoundary = after.map {
                parenthesized ? !isASCIINameCharacter($0) : !isNameCharacter($0)
            } ?? true
            if beforeIsBoundary && afterIsBoundary { return true }
            searchRange = text.index(after: range.lowerBound)..<text.endIndex
        }
        return false
    }

    private static func isNameCharacter(_ character: Character) -> Bool {
        if character == "_" || character == "-" { return true }
        return character.unicodeScalars.allSatisfy { CharacterSet.alphanumerics.contains($0) }
    }

    private static func isASCIINameCharacter(_ character: Character) -> Bool {
        guard character.unicodeScalars.count == 1,
              let scalar = character.unicodeScalars.first,
              scalar.value < 128 else { return false }
        let value = scalar.value
        return (48...57).contains(value) || (65...90).contains(value)
            || (97...122).contains(value) || value == 45 || value == 95
    }

    /// Remove this seat's @ handles from the question text before it
    /// is handed to the web page (mirrors the Mac bridges).
    public static func stripMentions(_ text: String, handles: [String]) -> String {
        var out = text
        for handle in handles { out = out.replacingOccurrences(of: handle, with: "") }
        return out.trimmingCharacters(in: .whitespacesAndNewlines)
    }
}

// MARK: - Driver scripts (Claude)

/// The claude.ai page contract, ported from the Mac claude-chat
/// bridge's verified driver (ask_webclaude.js, v2.2): composer is
/// `div[contenteditable="true"]`, message rows carry
/// `data-testid="assistant-message"`, reply text lives in the
/// `.standard-markdown` block of the NEW assistant row.
public enum ClaudeSeatScripts {
    /// Page probe — same contract as Android: identity (href/path),
    /// composer presence + visibility, message count, the navigation
    /// stamp, and the page viewport size (a 0 viewport means the
    /// hosting view has no real size; see WebSeatHostView).
    public static let probe = """
        (() => { const eds = Array.from(document.querySelectorAll('div[contenteditable="true"]')); \
        const vis = eds.some(e => e.offsetWidth > 0 && e.offsetHeight > 0); \
        const msgs = document.querySelectorAll('[data-testid="assistant-message"], [data-testid="user-message"]').length; \
        return JSON.stringify({href: location.href, path: location.pathname, composer: eds.length > 0, visComposer: vis, msgs: msgs, tok: window.__wcNavTok || '', iw: window.innerWidth, ih: window.innerHeight}); })()
        """

    public static let assistantCount = """
        document.querySelectorAll('[data-testid="assistant-message"]').length
        """

    public static let userCount = """
        document.querySelectorAll('[data-testid="user-message"]').length
        """

    /// Navigation stamp: evaluated on the OLD document before a
    /// load; the new document does not carry it, so the probe can
    /// tell "still looking at the old page" apart from "arrived".
    public static func navToken(stamp: String) -> String {
        "window.__wcNavTok = '\(stamp)'; 'ok'"
    }

    /// Capability probe: the composer must actually take focus,
    /// otherwise typing later is guaranteed to fail — judge it
    /// here, during verification, not after "sending".
    public static let focusProbe = """
        (() => { const eds = Array.from(document.querySelectorAll('div[contenteditable="true"]')); \
        const ce = eds.find(e => e.offsetWidth > 0 && e.offsetHeight > 0) || eds[0]; \
        if (!ce) return JSON.stringify({ok: false, err: 'no-ce'}); \
        ce.focus(); \
        return JSON.stringify({ok: document.activeElement === ce}); })()
        """

    /// Send confirmation: path moved / user rows grew / composer
    /// cleared — any one of the three means the question left.
    public static let confirm = """
        (() => { const ce = document.querySelector('div[contenteditable="true"]'); \
        const txt = ce ? (ce.innerText || '').trim() : ''; \
        const users = document.querySelectorAll('[data-testid="user-message"]').length; \
        return JSON.stringify({path: location.pathname, users: users, composerEmpty: txt.length === 0}); })()
        """

    /// Failure health dump: where the page is, its viewport, how
    /// many editors it has, and the start of its visible text.
    public static let health = """
        (() => { try { return JSON.stringify({href: location.href, title: document.title, \
        vis: document.visibilityState, focus: document.hasFocus(), iw: window.innerWidth, ih: window.innerHeight, \
        eds: document.querySelectorAll('div[contenteditable="true"]').length, \
        body: (document.body ? document.body.innerText : '').slice(0, 200)}); } \
        catch (e) { return JSON.stringify({err: '' + e}); } })()
        """

    /// Type the question: pick the VISIBLE composer (the page can
    /// hold several contenteditables), focus it and put the
    /// selection at the end — without a selection insertText
    /// returns false (the old iOS/Android code only focused, the
    /// top fast-failure suspect). Fall back to a paste event
    /// (ProseMirror handles it), then read the text back and
    /// report honestly instead of pretending it landed.
    public static func insert(question: String) -> String {
        let json = jsonStringLiteral(question)
        return """
            (() => { const eds = Array.from(document.querySelectorAll('div[contenteditable="true"]')); \
            const ce = eds.find(e => e.offsetWidth > 0 && e.offsetHeight > 0) || eds[0]; \
            if (!ce) return JSON.stringify({ok: false, err: 'no-ce'}); \
            ce.focus(); \
            const sel = window.getSelection(); const range = document.createRange(); \
            range.selectNodeContents(ce); range.collapse(false); \
            sel.removeAllRanges(); sel.addRange(range); \
            let ok = false; try { ok = document.execCommand('insertText', false, \(json)); } catch (e) { ok = false; } \
            let got = (ce.innerText || ''); \
            if (!ok || got.trim().length === 0) { \
            try { const dt = new DataTransfer(); dt.setData('text/plain', \(json)); \
            ce.dispatchEvent(new ClipboardEvent('paste', {clipboardData: dt, bubbles: true, cancelable: true})); } catch (e) {} \
            got = (ce.innerText || ''); } \
            return JSON.stringify({ok: got.trim().length > 0, typed: got.length}); })()
            """
    }

    public static let send = """
        (() => { const b = Array.from(document.querySelectorAll('button'))\
        .find(x => /发送消息|send message/i.test(x.getAttribute('aria-label') || '')); \
        if (b && !b.disabled) { b.click(); return 'clicked'; } return 'no-send-btn'; })()
        """

    public static let sendByEnter = """
        (() => { const ce = document.querySelector('div[contenteditable="true"]'); \
        if (!ce) return 'no-ce'; ce.focus(); \
        ce.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', code: 'Enter', keyCode: 13, bubbles: true})); \
        return 'enter'; })()
        """

    /// Read the LAST assistant row: returns the row count and the
    /// last row's body text. Locating the reply by index breaks
    /// while a fresh-conversation navigation is still settling
    /// (row counts flicker); the engine instead compares the last
    /// row's text against a pre-send snapshot.
    public static let extractLast = """
        (() => { const stop = Array.from(document.querySelectorAll('button'))\
        .some(x => /stop|停止/i.test(x.getAttribute('aria-label') || '')); \
        const asst = document.querySelectorAll('[data-testid="assistant-message"]'); \
        let last = ''; \
        if (asst.length > 0) { const row = asst[asst.length - 1]; \
        const md = row.querySelector('[class*="standard-markdown"]') || row.querySelector('.prose'); \
        last = ((md ? md.innerText : '') || '').trim(); } \
        return JSON.stringify({stop: stop, count: asst.length, text: last, href: location.href}); })()
        """

    /// Logged-in heuristic on the /new page: a composer is present
    /// and we were not bounced to a login URL.
    public static func probeLooksLoggedIn(href: String, composer: Bool) -> Bool {
        composer && !href.contains("/login") && !href.contains("auth")
    }

    private static func jsonStringLiteral(_ value: String) -> String {
        let data = try! JSONSerialization.data(withJSONObject: [value], options: [])
        let text = String(data: data, encoding: .utf8) ?? "[\"\"]"
        return String(text.dropFirst().dropLast())
    }
}

public struct WebSeatProbe: Equatable {
    public var href: String
    public var composer: Bool
    public var messageCount: Int
    public var path: String = ""
    public var navTok: String = ""
    public var visibleComposer: Bool = false
    public var innerWidth: Int = 0
    public var innerHeight: Int = 0
}

public enum WebSeatError: Error, Equatable {
    case pageNotVerified
    case insertFailed(String)
    case timeoutNoReply
    case notLoggedIn
    /// A phased ask failure: which phase died, why, and the page
    /// health dump at that moment — the same triple Android posts
    /// in its failure notice, so a failure names its cause instead
    /// of the old generic "temporarily unavailable".
    case phaseFailed(phase: String, reason: String, health: String)
    /// The send guard refused before anything was typed (kill
    /// switch, handoff, observe-only gate, missing consent, locked
    /// thread): nothing was submitted, retrying later is safe.
    case guardBlocked(code: DriverErrorCode, reason: String)
    /// The send may or may not have landed (confirm phase could not
    /// prove it): the thread is locked against auto-resend and the
    /// owner must check manually — never auto-retry.
    case submissionUnknown(phase: String, reason: String, health: String)

    public var message: String {
        switch self {
        case .pageNotVerified: return "页面未就绪（新对话校验未通过）。"
        case .insertFailed(let why): return "输入问题失败（\(why)）。"
        case .timeoutNoReply: return "等待回复超时。"
        case .notLoggedIn: return "尚未登录。"
        case .phaseFailed(let phase, let reason, let health):
            return "[\(phase)] \(reason)｜页面：\(health)"
        case .guardBlocked(let code, let reason):
            return "[GUARD:\(code.rawValue)] \(reason)"
        case .submissionUnknown(let phase, let reason, let health):
            return "[\(phase)] \(reason)｜页面：\(health)"
        }
    }
}

// MARK: - WebView session (one seat, one browser profile)

/// Owns the seat's WKWebView. The view must live in the app's view
/// hierarchy while the seat works (the management UI attaches it,
/// hidden, for background operation and visible for login); the
/// session itself is pure logic over the page.
///
/// The ask flow mirrors the Mac bridge's verified v2.2 discipline:
/// navigate, then VERIFY the page is really the intended
/// conversation before typing (blank message list for a new
/// conversation, href match to continue one — two consecutive
/// probes), and accept the reply only from the NEW assistant row
/// that appears after sending.
@MainActor
public final class WebSeatSession: NSObject {
    /// Mutable: the engine syncs gate/kill-switch/handoff/consent
    /// changes into the live session so the send guard in ask()
    /// always judges the current record.
    public var seat: WebSeatRecord
    public let webView: WKWebView
    /// The site's pluggable driver (scripts, origin policy, login
    /// classification). Nil only for a driverId nobody registered.
    public let driver: (any WebSeatDriver)?

    public init(seat: WebSeatRecord, registry: WebSeatDriverRegistry = .shared) {
        self.seat = seat
        self.driver = registry.driverFor(seat.driverId)
        let config = WKWebViewConfiguration()
        config.websiteDataStore = WKWebsiteDataStore(
            forIdentifier: UUID(uuidString: seat.dataStoreId) ?? UUID())
        self.webView = WKWebView(
            frame: CGRect(x: 0, y: 0, width: 390, height: 844), configuration: config)
        super.init()
        self.webView.navigationDelegate = self
    }

    public func loadHome() {
        webView.load(URLRequest(url: seat.site?.homeURL ?? URL(string: "https://claude.ai/new")!))
    }

    private func load(_ urlString: String) {
        guard let url = URL(string: urlString) else { return }
        webView.load(URLRequest(url: url))
    }

    private func evalRaw(_ js: String) async throws -> Any? {
        try await webView.evaluateJavaScript(js)
    }

    private func evalString(_ js: String) async -> String? {
        (try? await webView.evaluateJavaScript(js)) as? String
    }

    public func probe() async -> WebSeatProbe? {
        guard let raw = await evalString(driver?.probeScript() ?? ObserveOnlyScripts.probe),
              let data = raw.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data),
              let dict = obj as? [String: Any] else { return nil }
        return WebSeatProbe(
            href: dict["href"] as? String ?? "",
            composer: dict["composer"] as? Bool ?? false,
            messageCount: (dict["msgs"] as? NSNumber)?.intValue ?? 0,
            path: dict["path"] as? String ?? "",
            navTok: dict["tok"] as? String ?? "",
            visibleComposer: dict["visComposer"] as? Bool ?? false,
            innerWidth: (dict["iw"] as? NSNumber)?.intValue ?? 0,
            innerHeight: (dict["ih"] as? NSNumber)?.intValue ?? 0)
    }

    private func focusOK() async -> Bool {
        // Drivers without a focus probe (observe-only) do not gate
        // on focus — same contract as Android's verifyPage.
        guard let script = driver?.focusProbeScript() else { return true }
        guard let raw = await evalString(script),
              let data = raw.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data),
              let dict = obj as? [String: Any] else { return false }
        return dict["ok"] as? Bool ?? false
    }

    private func evalCount(_ script: String?) async -> Int {
        guard let script else { return 0 }
        let value = try? await evalRaw(script)
        return (value as? NSNumber)?.intValue ?? 0
    }

    private func userCountNow() async -> Int {
        await evalCount(driver?.userCountScript())
    }

    /// One-line page health summary for failure messages: href is
    /// sanitized (scheme/host/path only — never query or userinfo),
    /// and no page body text is ever included. Same shape as Android.
    public func healthSummary() async -> String {
        guard let raw = await evalString(driver?.healthScript() ?? ObserveOnlyScripts.health),
              let data = raw.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data),
              let dict = obj as? [String: Any] else { return "体检无回值" }
        let href = SafeUrl.sanitize(dict["href"] as? String)
        let vis = dict["vis"] as? String ?? "?"
        let focus = dict["focus"] as? Bool ?? false
        let iw = (dict["iw"] as? NSNumber)?.intValue ?? 0
        let ih = (dict["ih"] as? NSNumber)?.intValue ?? 0
        let eds = (dict["eds"] as? NSNumber)?.intValue ?? 0
        return "href=\(href) vis=\(vis) focus=\(focus) \(iw)x\(ih) eds=\(eds)"
    }

    private func assistantCount() async -> Int {
        await evalCount(driver?.assistantCountScript())
    }

    /// Body text of the last assistant row ("" when there is none).
    private func lastAssistantText() async -> String {
        guard let script = driver?.extractLastScript(),
              let raw = await evalString(script),
              let data = raw.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: data),
              let dict = obj as? [String: Any] else { return "" }
        return dict["text"] as? String ?? ""
    }

    /// True when the seat's browser profile is logged in at the
    /// site (the driver classifies the home page as authenticated;
    /// login/challenge/restricted pages settle it as false).
    public func probeLogin() async -> Bool {
        loadHome()
        for _ in 0..<10 {
            try? await Task.sleep(nanoseconds: 2_000_000_000)
            guard let st = await probe() else { continue }
            let state = driver?.classifyLoginState(
                href: st.href, composerPresent: st.composer, bodyHint: "") ?? .unknown
            switch state {
            case .loginRequired, .challenge, .restricted: return false
            case .authenticated: return true
            case .unknown: continue
            }
        }
        return false
    }

    public enum Health: Equatable {
        case ok, soft, hardLogin, hardBlocked
    }

    /// Health gate (pre-answer self-check; probes the current
    /// page, never navigates): an unhealthy seat must not grab a
    /// message and answer with a failure. ok = site reachable,
    /// logged in, viewport has a real size; soft = transient
    /// (page not loaded yet, probe unanswered) — the caller waits
    /// briefly and re-checks; hard* = login page / region-blocked
    /// page / zero viewport — yield immediately.
    public func healthGate() async -> Health {
        guard let d = driver else { return .hardBlocked }
        guard var st = await probe() else { return .soft }
        // A zero viewport can be a transient state (just unfrozen,
        // split-view change, keyboard up): sample again after
        // 1.5 s before calling it a hard failure, so slow devices
        // are not falsely gated out (Claude review point).
        if d.isUrlAllowed(st.href)
            && d.classifyLoginState(href: st.href, composerPresent: st.composer, bodyHint: "") == .authenticated
            && (st.innerWidth <= 0 || st.innerHeight <= 0) {
            try? await Task.sleep(nanoseconds: 1_500_000_000)
            guard let again = await probe() else { return .soft }
            st = again
        }
        switch d.classifyLoginState(href: st.href, composerPresent: st.composer, bodyHint: "") {
        case .restricted, .challenge: return .hardBlocked
        case .loginRequired: return .hardLogin
        case .authenticated:
            return (st.innerWidth <= 0 || st.innerHeight <= 0) ? .hardBlocked : .ok
        case .unknown: return .soft
        }
    }

    /// Verify the page really is the intended conversation — same
    /// contract as Android: the navigation stamp must be gone (we
    /// are looking at the NEW document), identity must match twice
    /// in a row (empty /new, or the target href), and the composer
    /// must actually take focus. A 0-size viewport can never pass:
    /// fail fast after 3 such probes instead of grinding through
    /// the full loop (Android 246 ground for ~10 minutes).
    private func verifyPage(target: String, navStamp: String) async -> Bool {
        var streak = 0
        var zeroSizePolls = 0
        for attempt in 0..<15 {
            try? await Task.sleep(nanoseconds: 1_200_000_000)
            guard let st = await probe(), st.composer else { streak = 0; continue }
            if st.innerWidth == 0 || st.innerHeight == 0 {
                zeroSizePolls += 1
                if zeroSizePolls >= 3 {
                    NSLog("WebSeatAsk: verifyPage viewport is 0x0 — web view host has no real size")
                    return false
                }
                streak = 0
                continue
            }
            zeroSizePolls = 0
            if attempt % 5 == 4 {
                NSLog("WebSeatAsk: verifyPage poll \(attempt): path=\(st.path) msgs=\(st.messageCount) visComposer=\(st.visibleComposer) iw=\(st.innerWidth) ih=\(st.innerHeight)")
            }
            if st.navTok == navStamp { streak = 0; continue }
            let ok = (target == "new")
                ? (st.path == "/new" && st.messageCount == 0)
                : st.href.hasPrefix(target)
            if ok {
                streak += 1
                if streak >= 2 {
                    if await focusOK() { return true }
                    streak = 0
                }
            } else {
                streak = 0
            }
        }
        return false
    }

    /// Ask one question, in the same six phases as Android
    /// (NAV / READY / TYPE / SEND / CONFIRM / EXTRACT), each phase
    /// traced, and any failure thrown with its phase + the page
    /// health dump — the pre-247 iOS flow failed silently or with
    /// a generic error, and typed without a selection into the
    /// first contenteditable it found.
    /// `target` is "new" for a fresh conversation or an existing
    /// conversation URL to continue it. Returns the reply text and
    /// the conversation URL it belongs to.
    public func ask(
        question: String, target: String, threadKey: String? = nil,
        onSubmitted: (() async -> Void)? = nil
    ) async throws -> (text: String, href: String) {
        guard let d = driver else {
            throw WebSeatError.phaseFailed(
                phase: "NAV", reason: "未找到对应站点驱动：\(seat.driverId)",
                health: await healthSummary())
        }
        // Send guard first: a blocked seat (kill switch, handoff,
        // observe-only gate, missing consent, locked thread) must
        // not even navigate, let alone type.
        if case .blocked(let code, let reason) = WebSeatSendGuard.evaluate(
            seat: seat, driver: d, threadKey: threadKey) {
            throw WebSeatError.guardBlocked(code: code, reason: reason)
        }
        let want = (target == "new") ? d.site.homeURL.absoluteString : target
        if target != "new" && !d.isUrlAllowed(want) {
            throw WebSeatError.phaseFailed(
                phase: "NAV",
                reason: "[\(DriverErrorCode.invalidOrigin.rawValue)] 目标地址不在该站点的允许 origin 白名单内：\(SafeUrl.sanitize(want))",
                health: await healthSummary())
        }
        let started = Date()
        func trace(_ phase: String, _ what: String) {
            let ms = Int(Date().timeIntervalSince(started) * 1000)
            NSLog("WebSeatAsk: ask[\(phase)] \(what) (+\(ms)ms)")
        }
        // NAV — stamp the old document, then load.
        let stamp = "n\(Int(Date().timeIntervalSince1970 * 1000))"
        _ = await evalString(d.navTokenScript(stamp: stamp))
        load(want)
        trace("NAV", "loaded \(want)")
        // READY — one reload-and-retry, then give up with health.
        if await verifyPage(target: target, navStamp: stamp) == false {
            load(want)
            if await verifyPage(target: target, navStamp: stamp) == false {
                throw WebSeatError.phaseFailed(
                    phase: "READY", reason: "页面未就绪（新文档/目标页/焦点校验未通过）。",
                    health: await healthSummary())
            }
        }
        trace("READY", "page verified")
        let beforeCount = await assistantCount()
        // Snapshot of the last reply before sending: the new reply
        // is recognised by "the last row changed", not by index —
        // row counts flicker while a fresh-conversation navigation
        // settles, and index-based extraction can read the wrong
        // row or no row at all (the silent-DM root cause).
        let beforeLast = await lastAssistantText()
        let usersBefore = await userCountNow()
        // TYPE
        guard let insertScript = d.insertScript(question: question) else {
            throw WebSeatError.phaseFailed(
                phase: "TYPE", reason: "驱动处于仅观察模式，未提供已验证输入脚本。",
                health: await healthSummary())
        }
        let insertRaw = await evalString(insertScript)
        let insertOK: Bool = {
            guard let raw = insertRaw, let data = raw.data(using: .utf8),
                  let obj = try? JSONSerialization.jsonObject(with: data),
                  let dict = obj as? [String: Any] else { return false }
            return dict["ok"] as? Bool ?? false
        }()
        guard insertOK else {
            throw WebSeatError.phaseFailed(
                phase: "TYPE", reason: "输入问题失败（\(insertRaw ?? "nil")）。",
                health: await healthSummary())
        }
        trace("TYPE", "typed \(question.count) chars")
        // SEND — poll for an enabled send button; the synthetic
        // Enter event is only the fallback (iOS has no native key
        // dispatch into a WKWebView page; CONFIRM judges honestly
        // whether anything actually left).
        guard let sendScript = d.sendScript() else {
            throw WebSeatError.phaseFailed(
                phase: "SEND", reason: "驱动处于仅观察模式，未提供已验证发送脚本。",
                health: await healthSummary())
        }
        var clicked = false
        for _ in 0..<10 {
            let result = await evalString(sendScript)
            if result == "clicked" || (result?.contains("\"ok\":true") ?? false) {
                clicked = true
                break
            }
            try? await Task.sleep(nanoseconds: 600_000_000)
        }
        if !clicked, let enterScript = d.enterFallbackScript() {
            _ = await evalString(enterScript)
            trace("SEND", "no send button — fell back to synthetic Enter")
        }
        // CONFIRM — the question must visibly leave: the path moves
        // off /new (new conversations only), a user row appears,
        // or the composer clears.
        let confirmScript = d.confirmScript()
        var confirmed = false
        for _ in 0..<6 {
            try? await Task.sleep(nanoseconds: 1_500_000_000)
            guard let confirmScript, let raw = await evalString(confirmScript),
                  let data = raw.data(using: .utf8),
                  let obj = try? JSONSerialization.jsonObject(with: data),
                  let dict = obj as? [String: Any] else { continue }
            let path = dict["path"] as? String ?? ""
            let users = (dict["users"] as? NSNumber)?.intValue ?? 0
            let cleared = dict["composerEmpty"] as? Bool ?? false
            if (target == "new" && path != "/new" && !path.isEmpty) || users > usersBefore || cleared {
                confirmed = true
                break
            }
        }
        guard confirmed else {
            // The question may or may not have left: this is not a
            // plain failure — the thread locks as SUBMISSION_UNKNOWN
            // and the owner checks manually. Never auto-resend.
            throw WebSeatError.submissionUnknown(
                phase: "CONFIRM",
                reason: "发送结果不确定（SUBMISSION_UNKNOWN）：已冻结该话题线自动发送，禁止自动重发，请人工核对。",
                health: await healthSummary())
        }
        trace("CONFIRM", "send confirmed")
        // Send is confirmed: tell the platform right away, so the
        // claim is marked submitted — after that, even if this
        // device freezes and the lease expires, no other device
        // may take over and ask the same question twice.
        await onSubmitted?()
        // EXTRACT — the new reply, from the last row, once the
        // stop button is gone and the text is stable twice.
        guard let extractScript = d.extractLastScript() else {
            throw WebSeatError.phaseFailed(
                phase: "EXTRACT", reason: "驱动未提供已验证回复抽取脚本。",
                health: await healthSummary())
        }
        var lastText = ""
        var stable = 0
        var href = want
        for _ in 0..<80 {
            try? await Task.sleep(nanoseconds: 3_000_000_000)
            guard let raw = await evalString(extractScript),
                  let data = raw.data(using: .utf8),
                  let obj = try? JSONSerialization.jsonObject(with: data),
                  let dict = obj as? [String: Any] else { continue }
            let count = (dict["count"] as? NSNumber)?.intValue ?? 0
            let rowText = dict["text"] as? String ?? ""
            let stop = dict["stop"] as? Bool ?? false
            if let h = dict["href"] as? String, !h.isEmpty, d.isUrlAllowed(h) {
                href = SafeUrl.sanitize(h)
            }
            let candidate =
                (!rowText.isEmpty && (count > beforeCount || rowText != beforeLast)) ? rowText : ""
            if !candidate.isEmpty && candidate == lastText && !stop {
                stable += 1
                if stable >= 2 {
                    trace("EXTRACT", "reply ready")
                    return (candidate, href)
                }
            } else {
                stable = 0
            }
            if !candidate.isEmpty { lastText = candidate }
        }
        if !lastText.isEmpty { return (lastText, href) }
        throw WebSeatError.phaseFailed(
            phase: "EXTRACT", reason: "等待回复超时。", health: await healthSummary())
    }
}

// MARK: - Navigation policy

/// Origin policy at navigation time (same rules as Android's
/// WebViewClient): Google OAuth hosts leave the embedded WebView
/// for the system browser (Google blocks embedded sign-in), and
/// main-frame navigations must stay on https. The one iOS-specific
/// exception is about:blank, which WKWebView uses internally.
extension WebSeatSession: WKNavigationDelegate {
    nonisolated public func webView(
        _ webView: WKWebView,
        decidePolicyFor navigationAction: WKNavigationAction,
        decisionHandler: @escaping (WKNavigationActionPolicy) -> Void
    ) {
        guard let url = navigationAction.request.url else {
            decisionHandler(.allow)
            return
        }
        if SiteOriginPolicy.isExternalGoogleOAuthURL(url.absoluteString) {
            decisionHandler(.cancel)
            Task { @MainActor in UIApplication.shared.open(url) }
            return
        }
        let isMainFrame = navigationAction.targetFrame?.isMainFrame ?? true
        let scheme = url.scheme?.lowercased() ?? ""
        if isMainFrame && scheme != "https" && scheme != "about" {
            decisionHandler(.cancel)
            return
        }
        decisionHandler(.allow)
    }
}
