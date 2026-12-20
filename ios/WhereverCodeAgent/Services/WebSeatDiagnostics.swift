// WhereverCode Agent — iOS
//
// WebSeat diagnostic reporting (mirror of the Android contract):
// structured stage events for every embedded-seat round — ask
// phases (NAV/READY/TYPE/SEND/CONFIRM/EXTRACT), Claude/site
// extract polls, claim/health/post outcomes — reported to the
// platform through the same HTTP endpoint and allowlisted
// field names Android uses
// (POST /api/open/v1/webseat/diagnostic-events,
// schema_version 1). The server rejects any non-allowlisted
// field, so counts/detail stay on device; only code-shaped
// stage/result/reason fields go on the wire.
//
// Privacy: events carry ids, enums and counts only. Free text
// (detail) is allowlist-sanitised: secrets redacted, URL
// query/fragment stripped, e-mail addresses removed, length
// capped. Question/reply text, page text, cookies and tokens
// never enter an event. Anything unrecognised (phase, status,
// outcome) is reported as UNKNOWN, never guessed.
//
// Delivery: events land in a persistent on-disk queue first
// (Application Support JSON, capped, de-duplicated by
// event_id) and are flushed best-effort; a failed flush keeps
// the events for the next flush / next app start (续传), so a
// diagnostic is never silently dropped just because the
// platform was unreachable when it happened.

import Foundation

/// One structured WebSeat diagnostic event. Field names on the
/// wire are the snake_case CodingKeys below — identical to the
/// Android payload.
public struct WebSeatDiagnosticEvent: Codable, Equatable, Sendable {
    public var eventId: String
    public var seatId: String
    public var instanceId: String
    public var providerId: String
    public var driverId: String
    public var platform: String
    public var channelId: String?
    public var messageId: String?
    /// NAV/READY/TYPE/SEND/CONFIRM/EXTRACT/CLAIM/HEALTH/POLL/
    /// POST, or UNKNOWN for anything unrecognised.
    public var phase: String
    /// phase_started/phase_succeeded/phase_failed/poll/claim/
    /// health/post/heartbeat, or "unknown".
    public var event: String
    /// OK/FAILED/SKIPPED/UNKNOWN. A submitted-but-unconfirmed
    /// outcome is UNKNOWN, never FAILED or OK.
    public var status: String
    /// Machine outcome code (claimed, submitted_unknown,
    /// duplicate_skipped, ...); UNKNOWN when unrecognised.
    public var outcome: String?
    /// Sanitised free text (see WebSeatDiagnosticSanitizer).
    public var detail: String?
    public var poll: Int?
    public var rows: Int?
    public var candidates: Int?
    public var stopVisible: Bool?
    public var stable: Int?
    public var submitted: Bool?
    public var elapsedMs: Int?
    /// Epoch milliseconds when the event happened on device.
    public var createdAt: Int64

    enum CodingKeys: String, CodingKey {
        case eventId = "event_id"
        case seatId = "seat_id"
        case instanceId = "instance_id"
        case providerId = "provider_id"
        case driverId = "driver_id"
        case platform
        case channelId = "channel_id"
        case messageId = "message_id"
        case phase, event, status, outcome, detail
        case poll, rows, candidates
        case stopVisible = "stop_visible"
        case stable, submitted
        case elapsedMs = "elapsed_ms"
        case createdAt = "created_at"
    }

    public init(
        eventId: String = UUID().uuidString,
        seatId: String, instanceId: String,
        providerId: String, driverId: String,
        platform: String = "ios",
        channelId: String? = nil, messageId: String? = nil,
        phase: String, event: String, status: String,
        outcome: String? = nil, detail: String? = nil,
        poll: Int? = nil, rows: Int? = nil, candidates: Int? = nil,
        stopVisible: Bool? = nil, stable: Int? = nil,
        submitted: Bool? = nil, elapsedMs: Int? = nil,
        createdAt: Int64 = Int64(Date().timeIntervalSince1970 * 1000)
    ) {
        self.eventId = WebSeatDiagnosticSanitizer.id(eventId)
        self.seatId = WebSeatDiagnosticSanitizer.id(seatId)
        self.instanceId = WebSeatDiagnosticSanitizer.id(instanceId)
        self.providerId = WebSeatDiagnosticSanitizer.id(providerId)
        self.driverId = WebSeatDiagnosticSanitizer.id(driverId)
        self.platform = WebSeatDiagnosticSanitizer.id(platform)
        self.channelId = channelId.map(WebSeatDiagnosticSanitizer.id)
        self.messageId = messageId.map(WebSeatDiagnosticSanitizer.id)
        self.phase = WebSeatDiagnosticSanitizer.phase(phase)
        self.event = WebSeatDiagnosticSanitizer.event(event)
        self.status = WebSeatDiagnosticSanitizer.status(status)
        self.outcome = outcome.map(WebSeatDiagnosticSanitizer.outcome)
        self.detail = detail.map(WebSeatDiagnosticSanitizer.detail)
        self.poll = poll
        self.rows = rows
        self.candidates = candidates
        self.stopVisible = stopVisible
        self.stable = stable
        self.submitted = submitted
        self.elapsedMs = elapsedMs
        self.createdAt = createdAt
    }

    /// Wire dictionary: exactly the server allowlist
    /// (schema_version/event_id/logical_request_id/channel_id/
    /// source_message_id/seat_id/leg/stage/result/reason_code/
    /// screen_state/app_version/elapsed_ms). Nil when the
    /// event has no channel+source message — the server keys
    /// every event to a logical request, so such events are
    /// local-only and never queued for upload.
    public func wireDictionary() -> [String: Any]? {
        guard let channelId, !channelId.isEmpty,
              let messageId, !messageId.isEmpty else { return nil }
        var dict: [String: Any] = [
            "schema_version": 1,
            "event_id": eventId,
            "logical_request_id": "\(channelId):\(messageId):\(seatId)",
            "channel_id": channelId,
            "source_message_id": messageId,
            "seat_id": seatId,
            "leg": "embedded",
            "stage": Self.wireStage(phase: phase, event: event),
            "result": status,
            "reason_code": outcome ?? "UNKNOWN",
            // Screen state is not observed on iOS; report the
            // literal UNKNOWN, never infer it.
            "screen_state": "UNKNOWN",
            "app_version": Self.appVersion,
        ]
        if let elapsedMs { dict["elapsed_ms"] = elapsedMs }
        return dict
    }

    /// Stage taxonomy shared with Android
    /// (POLL/CLAIM/TYPE/SEND/CONFIRM/EXTRACT/REPLY); NAV/READY
    /// keep their own stage code, POST maps to REPLY and the
    /// health gate maps to CLAIM.
    static func wireStage(phase: String, event: String) -> String {
        if event.hasPrefix("poll_") { return "POLL" }
        if event.hasPrefix("claim_") { return "CLAIM" }
        switch phase {
        case "POST": return "REPLY"
        case "HEALTH": return "CLAIM"
        default: return phase
        }
    }

    static var appVersion: String {
        let version = Bundle.main.object(
            forInfoDictionaryKey: "CFBundleShortVersionString")
            as? String
        guard let version, !version.isEmpty else { return "UNKNOWN" }
        return version
    }
}

/// Allowlist sanitisation for diagnostic events. Unknown enum
/// values become UNKNOWN (phase/status/outcome) or "unknown"
/// (event); free text is secret-redacted, stripped of URL
/// query/fragment and e-mail addresses, and length-capped.
public enum WebSeatDiagnosticSanitizer {
    public static let unknown = "UNKNOWN"
    public static let detailLimit = 500

    static let phases: Set<String> = [
        "NAV", "READY", "TYPE", "SEND", "CONFIRM", "EXTRACT",
        "CLAIM", "HEALTH", "POLL", "POST",
    ]
    static let events: Set<String> = [
        "phase_started", "phase_succeeded", "phase_failed",
        "poll", "claim", "health", "post", "heartbeat",
        // Claude poll chain (same taxonomy as Android):
        "poll_scheduled", "poll_started", "poll_response",
        "claim_submitted", "claim_result",
    ]
    static let statuses: Set<String> = [
        "OK", "FAILED", "SKIPPED", "UNKNOWN",
    ]
    static let outcomes: Set<String> = [
        "claimed", "completed", "held", "priority_wait",
        "exhausted", "standby", "duty_offline",
        "instance_required", "instance_not_registered",
        "not_submitted", "submitted_unknown", "failed_final",
        "duplicate_skipped", "posted", "post_failed",
        "health_ok", "health_soft", "health_hard_login",
        "unverified_skip", "standby_skip", "poll_failed",
        "discover_failed", "heartbeat_failed", "timeout",
        "structure_changed", "settled", "wait",
    ]

    public static func phase(_ raw: String) -> String {
        let value = raw.uppercased()
        return phases.contains(value) ? value : unknown
    }

    public static func event(_ raw: String) -> String {
        let value = raw.lowercased()
        return events.contains(value) ? value : "unknown"
    }

    public static func status(_ raw: String) -> String {
        let value = raw.uppercased()
        return statuses.contains(value) ? value : unknown
    }

    public static func outcome(_ raw: String) -> String {
        let value = raw.lowercased()
        return outcomes.contains(value) ? value : unknown
    }

    /// Ids are correlation keys, not content: keep them, but
    /// strip whitespace/control characters and cap the length
    /// so a malformed id cannot smuggle text into the report.
    public static func id(_ raw: String) -> String {
        let cleaned = raw.unicodeScalars.filter {
            !CharacterSet.whitespacesAndNewlines.contains($0)
                && !CharacterSet.controlCharacters.contains($0)
        }
        return String(String.UnicodeScalarView(cleaned).prefix(128))
    }

    public static func detail(_ raw: String) -> String {
        var value = SecretRedactor.redact(raw, limit: detailLimit * 2)
        value = replace(value,
            pattern: "(https?://[^/\\s?#]+/[^\\s?#]*)[?#]\\S*",
            template: "$1")
        value = replace(value,
            pattern: "[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}",
            template: "[REDACTED]")
        value = value.replacingOccurrences(of: "\n", with: " ")
        if value.count > detailLimit {
            value = String(value.prefix(detailLimit))
        }
        return value
    }

    private static func replace(
        _ text: String, pattern: String, template: String
    ) -> String {
        guard let regex = try? NSRegularExpression(pattern: pattern)
        else { return text }
        return regex.stringByReplacingMatches(
            in: text, range: NSRange(text.startIndex..., in: text),
            withTemplate: template)
    }
}

/// Persistent diagnostic queue: JSON array on disk, capped,
/// de-duplicated by event_id, oldest dropped past the cap.
/// Survives app restart; the reporter flushes (续传) whatever
/// is still queued on the next start / next record.
public final class WebSeatDiagnosticQueue: @unchecked Sendable {
    public static let defaultCap = 500

    private let fileURL: URL
    private let cap: Int
    private let lock = NSLock()
    private var events: [WebSeatDiagnosticEvent]

    public init(fileURL: URL? = nil, cap: Int = defaultCap) {
        self.fileURL = fileURL ?? Self.defaultFileURL()
        self.cap = max(1, cap)
        self.events = Self.load(from: self.fileURL)
    }

    public static func defaultFileURL() -> URL {
        let manager = FileManager.default
        let base = manager.urls(
            for: .applicationSupportDirectory, in: .userDomainMask
        ).first ?? manager.temporaryDirectory
        try? manager.createDirectory(
            at: base, withIntermediateDirectories: true)
        return base.appendingPathComponent("webseat_diagnostics.json")
    }

    private static func load(from url: URL) -> [WebSeatDiagnosticEvent] {
        guard let data = try? Data(contentsOf: url),
              let decoded = try? JSONDecoder().decode(
                [WebSeatDiagnosticEvent].self, from: data)
        else { return [] }
        // Re-sanitise on load: a queue file written by an older
        // build must not resurrect unsanitised text.
        return decoded.map { event in
            WebSeatDiagnosticEvent(
                eventId: event.eventId, seatId: event.seatId,
                instanceId: event.instanceId,
                providerId: event.providerId, driverId: event.driverId,
                platform: event.platform, channelId: event.channelId,
                messageId: event.messageId, phase: event.phase,
                event: event.event, status: event.status,
                outcome: event.outcome, detail: event.detail,
                poll: event.poll, rows: event.rows,
                candidates: event.candidates,
                stopVisible: event.stopVisible, stable: event.stable,
                submitted: event.submitted, elapsedMs: event.elapsedMs,
                createdAt: event.createdAt)
        }
    }

    private func persistLocked() {
        guard let data = try? JSONEncoder().encode(events) else { return }
        try? data.write(to: fileURL, options: [.atomic])
    }

    /// Enqueue one event. Returns false when the same event_id
    /// is already queued (idempotent re-record).
    @discardableResult
    public func enqueue(_ event: WebSeatDiagnosticEvent) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if events.contains(where: { $0.eventId == event.eventId }) {
            return false
        }
        events.append(event)
        if events.count > cap {
            events.removeFirst(events.count - cap)
        }
        persistLocked()
        return true
    }

    public func pending(limit: Int = 50) -> [WebSeatDiagnosticEvent] {
        lock.lock()
        defer { lock.unlock() }
        return Array(events.prefix(max(0, limit)))
    }

    public var count: Int {
        lock.lock()
        defer { lock.unlock() }
        return events.count
    }

    public func remove(eventIds: Set<String>) {
        lock.lock()
        defer { lock.unlock() }
        events.removeAll { eventIds.contains($0.eventId) }
        persistLocked()
    }
}

/// A permanently rejected event (server 4xx other than 429):
/// retrying can never succeed, so the reporter drops it
/// instead of letting it poison the queue head forever.
public struct WebSeatDiagnosticPermanentError: Error {
    public var statusCode: Int
    public init(statusCode: Int) { self.statusCode = statusCode }
}

/// Records events into the persistent queue and flushes them
/// to the platform best-effort, one POST per event (the
/// server contract). A transient failure leaves the rest of
/// the queue untouched for the next attempt (续传); only a
/// successful send (or a permanent rejection) removes an
/// event.
public final class WebSeatDiagnosticReporter: @unchecked Sendable {
    public typealias Sender = @Sendable (WebSeatDiagnosticEvent) async throws -> Void

    public let queue: WebSeatDiagnosticQueue
    private let sender: Sender
    private let lock = NSLock()
    private var flushing = false

    public init(queue: WebSeatDiagnosticQueue, sender: @escaping Sender) {
        self.queue = queue
        self.sender = sender
    }

    /// Persist first, then flush in the background: recording
    /// never blocks the ask/post path on the network. Events
    /// without a channel+source message are local-only (the
    /// server keys events to a logical request) and are not
    /// queued.
    public func record(_ event: WebSeatDiagnosticEvent) {
        guard event.wireDictionary() != nil else { return }
        guard queue.enqueue(event) else { return }
        Task { await self.flush() }
    }

    /// Send queued events oldest-first until the queue is
    /// empty or a transient send fails (remaining events stay
    /// queued for 续传).
    public func flush() async {
        lock.lock()
        if flushing { lock.unlock(); return }
        flushing = true
        lock.unlock()
        defer {
            lock.lock()
            flushing = false
            lock.unlock()
        }
        while let event = queue.pending(limit: 1).first {
            do {
                try await sender(event)
            } catch let error as WebSeatDiagnosticPermanentError {
                NSLog("WebSeatDiagnostics: event %@ permanently "
                      + "rejected (%d), dropped",
                      event.eventId, error.statusCode)
            } catch {
                NSLog("WebSeatDiagnostics: flush failed, %d "
                      + "event(s) retained: %@",
                      queue.count, "\(error)")
                return
            }
            queue.remove(eventIds: [event.eventId])
        }
    }
}

/// HTTP sender for POST /api/open/v1/webseat/diagnostic-events
/// (same endpoint/fields as Android), authenticated with the
/// seat token. The MCP endpoint URL is rebased to the
/// diagnostic path, mirroring the driver-package fetch.
public enum WebSeatDiagnosticHTTPSender {
    public static let path = "/api/open/v1/webseat/diagnostic-events"

    public static func send(
        mcpEndpoint: URL, token: String,
        event: WebSeatDiagnosticEvent,
        session: URLSession = .shared
    ) async throws {
        guard let payload = event.wireDictionary() else {
            throw WebSeatDiagnosticPermanentError(statusCode: 400)
        }
        var components = URLComponents(
            url: mcpEndpoint, resolvingAgainstBaseURL: false)
        components?.path = path
        components?.query = nil
        guard let url = components?.url else {
            throw WebSeatDiagnosticPermanentError(statusCode: 400)
        }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.httpBody = try JSONSerialization.data(
            withJSONObject: payload)
        request.setValue("application/json",
                         forHTTPHeaderField: "Content-Type")
        request.setValue("Bearer \(token)",
                         forHTTPHeaderField: "Authorization")
        request.timeoutInterval = 15
        let (_, response) = try await session.data(for: request)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        if (200..<300).contains(status) { return }
        if (400..<500).contains(status) && status != 429 {
            throw WebSeatDiagnosticPermanentError(statusCode: status)
        }
        throw McpError.transport(
            "diagnostic upload HTTP \(status)")
    }
}

/// Pure duplicate-reply decision (内嵌回帖前查防重复): a reply
/// to the trigger message from this seat identity already in
/// the channel means the embedded reply already landed (lost
/// response / another instance / connector leg) — posting
/// again would duplicate it. Other seats' replies do not
/// count; a recalled reply does not count.
public enum WebSeatReplyDedupe {
    /// System notices (server timeout `claim_notice` and any
    /// `*_notice` source) reply to the trigger but are not the
    /// seat's real reply: counting one would swallow a late
    /// real reply in the pre-post check.
    public static func isSystemNotice(source: String?) -> Bool {
        guard let value = source?
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased(), !value.isEmpty else { return false }
        return value == "claim_notice" || value.hasSuffix("_notice")
    }

    public static func existingReplyCount(
        messages: [ChannelMessage], triggerId: String,
        selfIds: Set<String>
    ) -> Int {
        messages.filter {
            $0.replyTo == triggerId
                && selfIds.contains($0.agentId)
                && !$0.recalled
                && !isSystemNotice(source: $0.source)
        }.count
    }

    /// True only when at least `expectedChunks` self replies
    /// already exist: a partial reply (crashed mid-post) must
    /// not skip the re-post — effectKey idempotency fills the
    /// missing chunks and the server dedupes landed ones.
    public static func alreadyReplied(
        messages: [ChannelMessage], triggerId: String,
        selfIds: Set<String>, expectedChunks: Int = 1
    ) -> Bool {
        expectedChunks >= 1 && existingReplyCount(
            messages: messages, triggerId: triggerId,
            selfIds: selfIds) >= expectedChunks
    }
}
