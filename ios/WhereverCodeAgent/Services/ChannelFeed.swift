// WhereverCode Agent — iOS MVP
//
// V5 channel message stream: WebSocket push first, polling fallback.
//
// Rules (mirroring the Android ChannelFeed, same numbers):
// - On start: render the on-disk cache (if any), pull one page of
//   latest messages, then open the WS.
// - While the WS is live, new messages arrive as
//   `{"type":"message","message":{...}}`. `hello` / `ping` / unknown
//   types are ignored. A 20-second ping keeps the socket alive.
// - Silence watchdog (2026-12-06): a socket can stay "live" while
//   delivering no message frame for hours. If nothing arrived for
//   60 seconds, poll once with the cursor; fresh messages prove the
//   WS missed them and the socket is dropped so the loop falls back
//   to polling and reconnects. A quiet channel just resets the
//   timer (one poll a minute, no reconnect).
// - On disconnect: state becomes POLLING, poll every 15 seconds
//   (cursor = newest seen id, so a gap is picked back up), and try
//   the WS again after 45 seconds. On reconnect, back to LIVE.
// - Dedup by message id (WS push and polling can overlap); at most
//   1000 ids are remembered, oldest dropped first.
// - Delivered messages are appended to a per-channel on-disk cache
//   (newest 200 kept); cold start renders the cache, then the
//   cursor poll picks up anything newer.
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
}

/// Decides when a "live" WS that has gone quiet must be verified
/// with a catch-up poll. Pure value type, unit-tested.
///
/// Failure it catches (2026-12-06, Funk 真机): the socket is
/// connected — hello received, pings answering — yet no message
/// frame arrives for hours, and the feed trusts the socket forever
/// because the polling fallback only runs after a socket error or
/// close. A connected-but-silent socket is indistinguishable from
/// a quiet channel without a poll, so the watchdog polls once per
/// silence threshold; the poll's fresh count tells the two apart.
public struct SilenceWatchdog {
    public static let defaultThreshold: TimeInterval = 60
    public let threshold: TimeInterval

    public init(threshold: TimeInterval = defaultThreshold) {
        self.threshold = threshold
    }

    /// True when the feed is live and no message frame arrived
    /// within the threshold. lastMessageAt is nil only before the
    /// first frame — a live socket that never delivered anything
    /// is worth checking too.
    public func shouldCatchUp(now: Date, lastMessageAt: Date?, isLive: Bool) -> Bool {
        guard isLive else { return false }
        guard let last = lastMessageAt else { return true }
        return now.timeIntervalSince(last) >= threshold
    }
}

/// Per-channel on-disk message cache (channel-push fix 2026-12-06).
/// Messages are JSON, oldest first, capped so the file stays small.
/// Cold start renders the cache immediately; the feed's cursor poll
/// then picks up anything newer. Pure file logic, unit-tested
/// against a temporary directory.
public struct ChannelMessageDiskStore {
    public static let maxStoredMessages = 200

    private let fileURL: URL

    public init?(channelID: String, directory: URL? = nil) {
        let dir: URL
        if let directory {
            dir = directory
        } else {
            guard let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first else { return nil }
            dir = base.appendingPathComponent("WhereverCodeAgent", isDirectory: true)
        }
        do {
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        } catch {
            return nil
        }
        let safe = channelID.filter { $0.isLetter || $0.isNumber }
        let name = safe.isEmpty ? "channel" : safe
        self.fileURL = dir.appendingPathComponent("channel-\(name).json")
    }

    /// Newest last. A corrupt or missing file reads as empty.
    public func load() -> [ChannelMessage] {
        guard let data = try? Data(contentsOf: fileURL),
              let messages = try? JSONDecoder().decode([ChannelMessage].self, from: data) else {
            return []
        }
        return messages
    }

    /// Append fresh messages (deduped by id), keep only the newest
    /// `maxStoredMessages`, write atomically.
    public func append(_ messages: [ChannelMessage]) {
        guard !messages.isEmpty else { return }
        var all = load()
        var seen = Set(all.map { $0.id })
        for message in messages where !message.id.isEmpty && seen.insert(message.id).inserted {
            all.append(message)
        }
        if all.count > Self.maxStoredMessages {
            all.removeFirst(all.count - Self.maxStoredMessages)
        }
        guard let data = try? JSONEncoder().encode(all) else { return }
        try? data.write(to: fileURL, options: .atomic)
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
    private var deduper = MessageDeduper()
    private var lastSeenID: String?
    /// Last time a channel message frame was delivered (WS or poll).
    /// The silence watchdog compares it against now while live.
    private var lastMessageAt: Date?
    private let silenceWatchdog = SilenceWatchdog()
    /// On-disk cache for this channel (nil only when the store could
    /// not be created — the feed still works, it just has no
    /// cold-start history).
    private let diskStore: ChannelMessageDiskStore?
    private var webSocketTask: URLSessionWebSocketTask?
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
        localSubscribe: ((String, @escaping (String) -> Void) -> () -> Void)? = nil,
        diskStore: ChannelMessageDiskStore? = nil
    ) {
        self.channelID = channelID
        self.transport = transport
        self.webSocketURL = webSocketURL
        self.tokenProvider = tokenProvider
        self.session = session
        self.localSubscribe = localSubscribe
        self.diskStore = diskStore ?? ChannelMessageDiskStore(channelID: channelID)
    }

    public var connectionState: ChannelConnectionState { stateMachine.state }

    /// Idempotent start.
    public func start() {
        guard !running else { return }
        running = true
        // Cold start: render the on-disk cache immediately so the
        // channel is never empty while the first poll runs. The
        // cursor poll then picks up anything newer; dedup drops
        // the overlap.
        deliverPersisted()
        setState(.started)
        runTask = Task { [weak self] in await self?.loop() }
    }

    /// Load the persisted cache, seed cursor + dedup, and hand the
    /// messages to the UI. Does not re-persist (they are already
    /// on disk).
    private func deliverPersisted() {
        guard let cached = diskStore?.load(), !cached.isEmpty else { return }
        let fresh = deduper.filterFresh(cached)
        guard !fresh.isEmpty else { return }
        lastSeenID = fresh.last?.id ?? lastSeenID
        lastMessageAt = Date()
        Task { @MainActor in self.onMessages?(fresh) }
    }

    public func stop() {
        running = false
        runTask?.cancel()
        runTask = nil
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
        let (firstPollError, _) = await pollOnce()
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

    /// One poll. Returns the real error text (nil on success) and the
    /// number of fresh messages delivered. The watchdog needs the
    /// count: fresh > 0 after a silent WS proves the socket missed
    /// messages and must be reconnected.
    @discardableResult
    private func pollOnce() async -> (error: String?, fresh: Int) {
        do {
            let messages = try await transport.pollMessages(channelID: channelID, afterID: lastSeenID)
            return (nil, deliver(messages))
        } catch {
            let text = (error as? McpError)?.message ?? "轮询失败。"
            lastError = text
            publishState()
            return (text, 0)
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
        // Silence watchdog (channel-push fix 2026-12-06): a socket
        // can stay "live" — hello received, pings answering — while
        // delivering no message frame for hours. Every 15 s, if the
        // feed is live and nothing arrived within the threshold,
        // verify with a cursor poll. Fresh messages prove the WS
        // missed them: drop the socket so the loop falls back to
        // polling and reconnects. A quiet channel just resets the
        // timer (one poll a minute, no reconnect).
        let watchdogTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 15_000_000_000)
                guard let self, self.running else { return }
                guard self.stateMachine.state == .live else { continue }
                guard self.silenceWatchdog.shouldCatchUp(now: Date(), lastMessageAt: self.lastMessageAt, isLive: self.stateMachine.state == .live) else { continue }
                let (_, fresh) = await self.pollOnce()
                if fresh > 0 {
                    task.cancel(with: .abnormalClosure, reason: nil)
                    return
                }
                self.lastMessageAt = Date()
            }
        }
        defer {
            pingTask.cancel()
            watchdogTask.cancel()
            webSocketTask = nil
        }
        while running && !Task.isCancelled {
            do {
                let message = try await task.receive()
                switch message {
                case .string(let text):
                    // Any frame proves the socket is talking; the
                    // watchdog's clock restarts here, and again in
                    // deliver() when a real message lands.
                    lastMessageAt = Date()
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

    @discardableResult
    private func deliver(_ messages: [ChannelMessage]) -> Int {
        let fresh = deduper.filterFresh(messages)
        guard !fresh.isEmpty else { return 0 }
        lastSeenID = fresh.last?.id ?? lastSeenID
        // A delivered message proves the feed is alive — including
        // poll deliveries, so a quiet WS plus a working poll does
        // not trip the watchdog.
        lastMessageAt = Date()
        diskStore?.append(fresh)
        let copy = fresh
        Task { @MainActor in self.onMessages?(copy) }
        return fresh.count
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
