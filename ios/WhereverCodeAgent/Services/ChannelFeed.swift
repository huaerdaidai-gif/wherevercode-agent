// WhereverCode Agent — iOS MVP
//
// WhereverCode channel message stream: WebSocket push first, polling fallback.
//
// Rules (mirroring the Android ChannelFeed, same numbers):
// - On start: pull one page of latest messages, then open the WS.
// - While the WS is live, new messages arrive as
//   `{"type":"message","message":{...}}`. `hello` / `ping` / unknown
//   types are ignored. A 20-second ping keeps the socket alive.
// - On disconnect: state becomes POLLING, poll every 15 seconds
//   (cursor = newest seen id, so a gap is picked back up), and try
//   the WS again after 45 seconds. On reconnect, back to LIVE.
// - Dedup by message id (WS push and polling can overlap); at most
//   1000 ids are remembered, oldest dropped first.
// - The token only ever goes in the `Authorization` header of the
//   WS upgrade request, never in a log or error string.

import Foundation

/// Parse one WS event frame. Returns a message only for
/// `{"type":"message","message":{...}}` with a non-empty id.
public func parseChannelWsEvent(_ text: String) -> ChannelMessage? {
    guard let data = text.data(using: .utf8),
          let json = try? JSONSerialization.jsonObject(with: data),
          let obj = json as? [String: Any],
          obj["type"] as? String == "message",
          let message = obj["message"] as? [String: Any] else {
        return nil
    }
    return ChannelMessage.from(dict: message)
}

/// Parse one WS event frame for typing signals (zero token, phase-3 orphan).
public func parseChannelTypingWsEvent(_ text: String) -> ChannelTypingEvent? {
    guard let data = text.data(using: .utf8),
          let json = try? JSONSerialization.jsonObject(with: data),
          let obj = json as? [String: Any],
          obj["type"] as? String == "typing" else {
        return nil
    }
    let senderId = (obj["sender_id"] as? String) ?? (obj["agent_id"] as? String) ?? ""
    guard !senderId.isEmpty else { return nil }
    let senderName = (obj["sender_name"] as? String) ?? (obj["agent_name"] as? String) ?? senderId
    let channelId = (obj["channel_id"] as? String) ?? ""
    let isTyping = (obj["is_typing"] as? Bool) ?? true
    return ChannelTypingEvent(channelId: channelId, senderId: senderId, senderName: senderName, isTyping: isTyping)
}

/// Id-based dedup for the feed. Pure value type, unit-tested.
public struct MessageDeduper {
    public static let maxSeenIDs = 1000
    private var seen: [String] = []
    private var seenSet: Set<String> = []

    public init() {}

    /// Returns only the messages not seen before, in arrival order.
    public mutating func filterFresh(_ messages: [ChannelMessage]) -> [ChannelMessage] {
        var fresh: [ChannelMessage] = []
        for message in messages where !message.id.isEmpty {
            if seenSet.insert(message.id).inserted {
                seen.append(message.id)
                fresh.append(message)
            }
        }
        if seen.count > Self.maxSeenIDs {
            let drop = seen.count - Self.maxSeenIDs
            let dropped = seen.prefix(drop)
            seen.removeFirst(drop)
            for id in dropped { seenSet.remove(id) }
        }
        return fresh
    }

    public var seenCount: Int { seen.count }

    /// Mark ids seen without delivering (Rust already delivered).
    public mutating func markSeen(_ ids: [String]) {
        for id in ids where !id.isEmpty && seenSet.insert(id).inserted { seen.append(id) }
        if seen.count > Self.maxSeenIDs {
            let drop = seen.count - Self.maxSeenIDs
            let dropped = seen.prefix(drop); seen.removeFirst(drop)
            for id in dropped { seenSet.remove(id) }
        }
    }
    public func hasSeen(_ id: String) -> Bool { seenSet.contains(id) }
    public mutating func filterFreshID(_ id: String) -> Bool {
        guard !id.isEmpty, !seenSet.contains(id) else { return false }
        markSeen([id]); return true
    }
}

/// Exactly-once dedup across Rust/legacy switch (verdict A).
/// Rust is consulted FIRST; legacy deduper advances only on
/// unavailable/failed, or when Rust delivered fresh (markSeen so a
/// later fallback redelivery dedups). Rust duplicates are remembered
/// so fallback neither drops a never-delivered message nor
/// redelivers a Rust-seen one.
public struct FeedDedupCoordinator {
    public private(set) var deduper = MessageDeduper()
    private var rustSeen: [String] = []
    private var rustSeenSet: Set<String> = []
    public init() {}
    public mutating func decide(id: String, rust: RustBridgeResult<Bool>?) -> Bool {
        guard !id.isEmpty else { return false }
        switch rust {
        case .rust(true):
            rememberRust(id); deduper.markSeen([id]); return true
        case .rust(false):
            rememberRust(id); return false
        case .unavailable, .failed, nil:
            if rustSeenSet.contains(id) { deduper.markSeen([id]); return false }
            return deduper.filterFreshID(id)
        }
    }
    private mutating func rememberRust(_ id: String) {
        if rustSeenSet.insert(id).inserted { rustSeen.append(id) }
        if rustSeen.count > MessageDeduper.maxSeenIDs {
            let drop = rustSeen.count - MessageDeduper.maxSeenIDs
            let dropped = rustSeen.prefix(drop); rustSeen.removeFirst(drop)
            for d in dropped { rustSeenSet.remove(d) }
        }
    }
}


/// Outcome of a Rust-runtime bridge call. `unavailable` = Rust not
/// started (legacy path is authoritative); `failed` = Rust was active
/// but the operation failed, so the caller MUST run its legacy path
/// and the failure is counted in diagnostics — never silently
/// swallowed as an empty/nil Rust result.
public enum RustBridgeResult<Value> {
    case rust(Value)
    case unavailable
    case failed(code: String)
}

/// Injection point between SwiftPM production code and the
/// Xcode-only Rust FFI wiring (`RustRuntimeWiring`, excluded from
/// SwiftPM). Production call sites consult these hooks first and
/// fall back to the legacy Swift implementation on
/// `.unavailable`/`.failed`; the wiring registers hooks only after
/// a successful runtime startup.
public enum RustRuntimeBridge {
    public typealias InboxHook = (String, String, String) -> RustBridgeResult<Bool>
    public typealias AuditHook = (String) -> RustBridgeResult<UInt64>
    public typealias HandHook = () -> RustBridgeResult<Bool>
    public typealias TaskHook = (String, String, String) -> RustBridgeResult<Bool>
    public typealias GatewayHook = (String) -> RustBridgeResult<String>
    public typealias JobHook = (String, String) -> RustBridgeResult<Bool>
    public typealias FrameHook = (Data) -> RustBridgeResult<Bool>
    public typealias TcpProbeHook = (String) -> RustBridgeResult<Bool>
    /// Approved Hand command through the Rust persistent Hand
    /// service: (commandId, actionKind, x, y, text, targetPackage,
    /// passwordField, dangerous, userConfirmed) -> outcome string
    /// (`executed:<detail>` / `needs_confirmation` / `denied:<r>`).
    public typealias HandSubmitHook = (String, String, UInt32, UInt32, String, String, Bool, Bool, Bool) -> RustBridgeResult<String>

    /// Immutable snapshot taken under lock (verdict E): production
    /// readers never touch mutable statics directly.
    public struct Hooks {
        public var inboxOffer: InboxHook?
        public var auditAppend: AuditHook?
        public var handIsStopped: HandHook?
        public var taskMirror: TaskHook?
        public var gatewayDecide: GatewayHook?
        public var jobSubmit: JobHook?
        public var jobComplete: JobHook?
        public var frameRoundTrip: FrameHook?
        public var handSubmit: HandSubmitHook?
        public var tcpProbe: TcpProbeHook?
    }
    private static let lock = NSLock()
    private static var _hooks = Hooks()
    private static var _fallbackCount = 0
    private static var _lastFailureCode: String?
    public static var hooks: Hooks { lock.lock(); defer { lock.unlock() }; return _hooks }
    public static func install(_ hooks: Hooks) { lock.lock(); _hooks = hooks; lock.unlock() }
    // Locked accessors kept for existing call sites/tests.
    public static var inboxOfferHook: InboxHook? { get { hooks.inboxOffer } set { lock.lock(); _hooks.inboxOffer = newValue; lock.unlock() } }
    public static var auditAppendHook: AuditHook? { get { hooks.auditAppend } set { lock.lock(); _hooks.auditAppend = newValue; lock.unlock() } }
    public static var handIsStoppedHook: HandHook? { get { hooks.handIsStopped } set { lock.lock(); _hooks.handIsStopped = newValue; lock.unlock() } }
    public static var taskMirrorHook: TaskHook? { get { hooks.taskMirror } set { lock.lock(); _hooks.taskMirror = newValue; lock.unlock() } }
    public static var gatewayDecideHook: GatewayHook? { get { hooks.gatewayDecide } set { lock.lock(); _hooks.gatewayDecide = newValue; lock.unlock() } }
    /// Diagnostic code recorded when frame encode/decode
    /// validation returns `.rust(false)` (round-trip mismatch):
    /// a validation failure, not a successful Rust delivery.
    public static let frameValidationFailureCode = "RUST_FRAME_VALIDATION_FAILED"
    /// Fallback diagnostic for a frame round-trip result, or nil
    /// when Rust validated the frame (`.rust(true)`) or Rust is
    /// not started (`.unavailable`/no hook: legacy is the normal
    /// path, not a fallback). `.rust(false)` and `.failed` both
    /// mean validation did not pass: the caller records the
    /// fallback and delivers through the legacy path.
    public static func frameFallbackCode(
        for result: RustBridgeResult<Bool>?
    ) -> String? {
        switch result {
        case .failed(let code): return code
        case .rust(false): return frameValidationFailureCode
        case .rust(true), .unavailable, nil: return nil
        }
    }
    public static var fallbackCount: Int { lock.lock(); defer { lock.unlock() }; return _fallbackCount }
    public static var lastFailureCode: String? { lock.lock(); defer { lock.unlock() }; return _lastFailureCode }
    public static func recordFallback(code: String) {
        lock.lock(); _fallbackCount += 1; _lastFailureCode = code; lock.unlock()
    }
    public static func resetForTests() {
        lock.lock(); _fallbackCount = 0; _lastFailureCode = nil; _hooks = Hooks(); lock.unlock()
    }
}

/// Feed connection state machine. Pure transitions, unit-tested.
public struct FeedStateMachine {
    public enum Event {
        case started
        case wsOpened
        case wsClosed
        case reconnectDue
        case stopped
    }

    public private(set) var state: ChannelConnectionState = .stopped

    public init() {}

    public mutating func apply(_ event: Event) {
        switch (state, event) {
        case (_, .stopped):
            state = .stopped
        case (.stopped, .started):
            state = .connecting
        case (.connecting, .wsOpened), (.polling, .wsOpened):
            state = .live
        case (.live, .wsClosed), (.connecting, .wsClosed):
            state = .polling
        case (.polling, .reconnectDue):
            state = .connecting
        case (.live, .started), (.polling, .started), (.connecting, .started):
            break // already running; start is idempotent
        case (.stopped, .wsOpened), (.stopped, .wsClosed), (.stopped, .reconnectDue),
             (.live, .reconnectDue), (.live, .wsOpened),
             (.polling, .wsClosed), (.connecting, .reconnectDue):
            break // no transition for these combinations
        }
    }
}

/// Live channel feed: owns the WS task, the ping timer and the
/// polling-fallback loop. Callbacks are delivered on the main actor.
public final class ChannelFeed {
    public static let pollIntervalSeconds: TimeInterval = 15
    public static let reconnectAfterSeconds: TimeInterval = 45
    public static let pingIntervalSeconds: TimeInterval = 20
    public static let liveCatchUpIntervalSeconds: TimeInterval = 5

    private let channelID: String
    private let transport: ChannelTransport
    private let webSocketURL: URL
    private let tokenProvider: () -> String?
    private let session: URLSession
    /// 本地平台模式（频道三层一期·本地层）：非空时不建套接字，
    /// 订阅本地消息总线——事件文本与平台 WS 帧同形状，解析/去重
    /// 路径与远程一视同仁。远程模式恒为 nil。
    private let localSubscribe: ((String, @escaping (String) -> Void) -> () -> Void)?

    private var stateMachine = FeedStateMachine()
    private var dedupCoordinator = FeedDedupCoordinator()
    private var lastSeenID: String?
    private let feedLock = NSLock()
    private var webSocketTask: URLSessionWebSocketTask?
    private var catchUpTask: Task<Void, Never>?
    private var runTask: Task<Void, Never>?
    private var running = false
    /// Set by `reconnectNow()` to cut the polling fallback short.
    private var fallbackDeadlineOverride: Date?

    public var onMessages: (([ChannelMessage]) -> Void)?
    public var onStateChange: ((ChannelConnectionState, String?) -> Void)?
    public var onTyping: ((ChannelTypingEvent) -> Void)?
    /// Fired exactly once, after the first history poll completes:
    /// nil on success, the real error text on failure. Lets the UI
    /// stop its "loading history" indicator and surface poll errors.
    public var onInitialPoll: ((String?) -> Void)?

    public private(set) var lastError: String?

    public init(
        channelID: String,
        transport: ChannelTransport,
        webSocketURL: URL,
        tokenProvider: @escaping () -> String?,
        session: URLSession = .shared,
        localSubscribe: ((String, @escaping (String) -> Void) -> () -> Void)? = nil
    ) {
        self.channelID = channelID
        self.transport = transport
        self.webSocketURL = webSocketURL
        self.tokenProvider = tokenProvider
        self.session = session
        self.localSubscribe = localSubscribe
    }

    public var connectionState: ChannelConnectionState { stateMachine.state }

    /// Idempotent start.
    public func start() {
        guard !running else { return }
        running = true
        setState(.started)
        runTask = Task { [weak self] in await self?.loop() }
    }

    public func stop() {
        running = false
        runTask?.cancel()
        runTask = nil
        catchUpTask?.cancel()
        catchUpTask = nil
        webSocketTask?.cancel(with: .goingAway, reason: nil)
        webSocketTask = nil
        setState(.stopped)
    }

    /// Foreground reconnect (№12): while polling fallback is waiting
    /// out its 45-second deadline, pull the deadline to now so the
    /// loop retries the WebSocket immediately, and poll once right
    /// away so anything missed shows up without waiting. No-op when
    /// the feed is not running.
    public func reconnectNow() {
        guard running else { return }
        fallbackDeadlineOverride = Date()
        Task { [weak self] in await self?.pollOnce() }
    }

    // MARK: - Loop

    private func loop() async {
        let firstPollError = await pollOnce()
        let callback = onInitialPoll
        Task { @MainActor in callback?(firstPollError) }
        while running && !Task.isCancelled {
            if stateMachine.state == .polling {
                setState(.reconnectDue) // polling -> connecting
            } else {
                setState(.started) // stopped -> connecting; no-op otherwise
            }
            _ = await runWebSocket()
            if !running || Task.isCancelled { break }
            // Socket closed or failed: fall back to polling.
            setState(.wsClosed)
            await pollFallback()
        }
        setState(.stopped)
    }

    /// Poll until the reconnect deadline, then return so the WS is retried.
    /// The sleep runs in half-second slices so `reconnectNow()` (which
    /// pulls the deadline to now) takes effect at once.
    private func pollFallback() async {
        let deadline = Date().addingTimeInterval(Self.reconnectAfterSeconds)
        while running && !Task.isCancelled {
            let effective = fallbackDeadlineOverride ?? deadline
            if Date() >= effective { break }
            await pollOnce()
            var waited: TimeInterval = 0
            while running && !Task.isCancelled && waited < Self.pollIntervalSeconds {
                let current = fallbackDeadlineOverride ?? deadline
                if Date() >= current { break }
                try? await Task.sleep(nanoseconds: 500_000_000)
                waited += 0.5
            }
        }
        fallbackDeadlineOverride = nil
    }

    /// One poll. Returns nil on success, the real error text on failure.
    @discardableResult
    private func pollOnce() async -> String? {
        let cursor: String?
        feedLock.lock()
        cursor = lastSeenID
        feedLock.unlock()
        do {
            let messages = try await transport.pollMessages(channelID: channelID, afterID: cursor)
            deliver(messages)
            return nil
        } catch {
            let text = (error as? McpError)?.message ?? "轮询失败。"
            lastError = text
            publishState()
            return text
        }
    }

    /// Open the WS and run the receive loop until it closes or errors.
    /// Returns true when a socket was opened at all.
    private func runWebSocket() async -> Bool {
        if let localSubscribe {
            return await runLocalEventStream(localSubscribe)
        }
        guard let token = tokenProvider(), !token.isEmpty else {
            lastError = "未配置平台 Agent 凭证。"
            publishState()
            return false
        }
        var request = URLRequest(url: webSocketURL)
        request.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        request.setValue(McpClient.userAgent, forHTTPHeaderField: "User-Agent")
        request.timeoutInterval = 30
        let task = session.webSocketTask(with: request)
        webSocketTask = task
        task.resume()
        // The first successful receive proves the socket is live; until
        // then the state stays CONNECTING.
        let pingTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: UInt64(Self.pingIntervalSeconds * 1_000_000_000))
                guard let self, self.running else { return }
                task.sendPing { error in
                    // 半开套接字（服务器已悄悄断开、receive 永远
                    // 等不到帧）靠 ping 失败现形：主动关掉套接字，
                    // 让 receive 抛错、主循环落回轮询兜底，而不是
                    // 永久卡在「连接中」再也不拉新消息（2026-11-28
                    // Funk 真机反馈：自己发的消息要切走再切回才
                    // 看得到）。
                    if error != nil {
                        task.cancel(with: .abnormalClosure, reason: nil)
                    }
                }
            }
        }
        catchUpTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: UInt64(Self.liveCatchUpIntervalSeconds * 1_000_000_000))
                guard let self, self.running else { return }
                guard self.stateMachine.state == .live else { continue }
                await self.pollOnce()
            }
        }
        defer {
            pingTask.cancel()
            catchUpTask?.cancel()
            catchUpTask = nil
            webSocketTask = nil
        }
        while running && !Task.isCancelled {
            do {
                let message = try await task.receive()
                switch message {
                case .string(let text):
                    if stateMachine.state != .live { setState(.wsOpened) }
                    if let typing = parseChannelTypingWsEvent(text) {
                        onTyping?(typing)
                    } else if let parsed = parseChannelWsEvent(text) {
                        deliver([parsed])
                    }
                case .data:
                    break // channel protocol carries text frames only
                @unknown default:
                    break
                }
            } catch {
                if running && !Task.isCancelled {
                    // Surface the real socket error (domain/code and
                    // the system description), never a generic line.
                    // The token is in a header, never in an error.
                    let detail = (error as NSError).localizedDescription
                    lastError = "频道实时连接断开：\(String(detail.prefix(200)))"
                }
                return true
            }
        }
        return true
    }

    /// 本地平台模式：不建任何套接字。事件经进程内消息总线以与
    /// 平台 WS 完全相同的帧文本到达，解析/去重与远程共用同一条
    /// 路径；流保持「已连接」直到 feed 停止或任务被取消。
    private func runLocalEventStream(
        _ subscribe: (String, @escaping (String) -> Void) -> () -> Void
    ) async -> Bool {
        let unsubscribe = subscribe(channelID) { [weak self] text in
            guard let self else { return }
            if self.stateMachine.state != .live { self.setState(.wsOpened) }
            if let typing = parseChannelTypingWsEvent(text) {
                self.onTyping?(typing)
            } else if let parsed = parseChannelWsEvent(text) {
                self.deliver([parsed])
            }
        }
        defer { unsubscribe() }
        while running && !Task.isCancelled {
            try? await Task.sleep(nanoseconds: 500_000_000)
        }
        return true
    }

    private func deliver(_ messages: [ChannelMessage]) {
        let fresh: [ChannelMessage]
        let newestID: String?
        feedLock.lock()
        // Rust persistent inbox is authoritative when active;
        // unavailable/failed falls back to the legacy deduper and
        // records the fallback instead of swallowing the error.
        var rustFresh: [ChannelMessage] = []
        let hooks = RustRuntimeBridge.hooks
        for message in messages where !message.id.isEmpty {
            let rustResult = hooks.inboxOffer?(channelID, message.id, "ios-shell")
            if case .failed(let code) = rustResult {
                RustRuntimeBridge.recordFallback(code: code)
            }
            if dedupCoordinator.decide(id: message.id, rust: rustResult) {
                // Frame block in production path: encode/decode
                // round-trip validation. `.failed` and
                // `.rust(false)` (validation mismatch) both fall
                // back to legacy delivery with the fallback
                // recorded; the message is never dropped.
                if let frame = hooks.frameRoundTrip,
                   let code = RustRuntimeBridge.frameFallbackCode(
                       for: frame(Data(message.id.utf8))) {
                    RustRuntimeBridge.recordFallback(code: code)
                }
                rustFresh.append(message)
            }
        }
        fresh = rustFresh
        newestID = fresh.max(by: { lhs, rhs in
            lhs.createdAtSeconds < rhs.createdAtSeconds
                || (lhs.createdAtSeconds == rhs.createdAtSeconds && lhs.id < rhs.id)
        })?.id
        if let newestID { lastSeenID = newestID }
        feedLock.unlock()
        guard !fresh.isEmpty else { return }
        let copy = fresh
        Task { @MainActor in self.onMessages?(copy) }
    }

    private func setState(_ event: FeedStateMachine.Event) {
        stateMachine.apply(event)
        publishState()
    }

    private func publishState() {
        let state = stateMachine.state
        let error = lastError
        Task { @MainActor in self.onStateChange?(state, error) }
    }
}

/// The trailing @token of `text` when the @ starts a word (start of
/// text or after whitespace) and the token has no whitespace yet;
/// nil otherwise (e.g. an email address, or the mention is done).
public func mentionToken(in text: String) -> String? {
    guard let at = text.lastIndex(of: "@") else { return nil }
    let before = text[..<at]
    if let last = before.last, last != " ", last != "\n" { return nil }
    let token = text[text.index(after: at)...]
    if token.contains(" ") || token.contains("\n") { return nil }
    return String(token)
}

/// Members matching the trailing @token (all seats, no truncation).
/// @ 候选 chip 布局：字号16、内边距16/10（渲染处引用同一常量，测试可验证）。
public let mentionChipFontSize: Double = 16
public let mentionChipPaddingHorizontal: Double = 16
public let mentionChipPaddingVertical: Double = 10

public func mentionMatches(in text: String, memberNames: [String]) -> [String] {
    guard let token = mentionToken(in: text) else { return [] }
    // 只打了「@」还没输名字时列全员（与安卓 updateMentionBar 同口径；
    // localizedCaseInsensitiveContains("") 恒为 false，必须特判）。
    if token.isEmpty {
        return memberNames.filter { !$0.isEmpty }
    }
    return memberNames.filter {
        $0.localizedCaseInsensitiveContains(token) &&
            $0.caseInsensitiveCompare(token) != .orderedSame
    }
}

/// 输入框防抖口径（双端一致）：正在输入/@候选/话题提示等易变辅助行
/// 悬浮叠在消息列表底部，不排进输入区纵向布局，显隐不许顶动输入框；
/// 三类全隐时悬浮层整层不渲染——零高、不画背景、不抢点按。
/// 纯逻辑放本文件（SPM 可见），Views 里的悬浮容器只按此口径显隐。
public enum ComposerAuxiliaryOverlayPolicy {
    public static func isVisible(
        hasMentionCandidates: Bool,
        hasTopicHint: Bool,
        isTyping: Bool
    ) -> Bool {
        hasMentionCandidates || hasTopicHint || isTyping
    }
}

/// Replace the trailing @token with `@<name> `.
public func applyingMention(_ name: String, to text: String) -> String {
    guard let at = text.lastIndex(of: "@"), mentionToken(in: text) != nil else { return text }
    return String(text[..<at]) + "@" + name + " "
}