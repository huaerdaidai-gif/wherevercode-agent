// WhereverCode Agent — iOS tests
//
// WebSeat diagnostic reporting: sanitisation (脱敏/UNKNOWN),
// persistent queue + resume flush (持久队列续传), wire field
// names, and the pre-post duplicate-reply decision
// (内嵌回帖前查防重复). Pure logic + temp files; no network.

import Foundation
import XCTest
@testable import WhereverCodeAgent

final class WebSeatDiagnosticsTests: XCTestCase {

    private func tempQueueURL() -> URL {
        FileManager.default.temporaryDirectory
            .appendingPathComponent(
                "webseat-diag-\(UUID().uuidString).json")
    }

    private func event(
        id: String = UUID().uuidString,
        phase: String = "EXTRACT", event: String = "poll",
        status: String = "UNKNOWN", outcome: String? = "wait",
        detail: String? = nil
    ) -> WebSeatDiagnosticEvent {
        WebSeatDiagnosticEvent(
            eventId: id, seatId: "claude-web",
            instanceId: "claude-web", providerId: "claude",
            driverId: "claude", channelId: "chan1",
            messageId: "msg1", phase: phase, event: event,
            status: status, outcome: outcome, detail: detail,
            poll: 3, rows: 5, candidates: 1, stopVisible: false,
            stable: 1, submitted: true, elapsedMs: 9000,
            createdAt: 1_700_000_000_000)
    }

    // MARK: - Sanitisation / UNKNOWN

    func testUnknownEnumsBecomeUNKNOWN() {
        let e = event(phase: "BOGUS", event: "bogus",
                      status: "maybe", outcome: "whatever")
        XCTAssertEqual(e.phase, "UNKNOWN")
        XCTAssertEqual(e.event, "unknown")
        XCTAssertEqual(e.status, "UNKNOWN")
        XCTAssertEqual(e.outcome, "UNKNOWN")
    }

    func testKnownEnumsPassThroughCaseInsensitively() {
        let e = event(phase: "extract", event: "POLL",
                      status: "ok", outcome: "SETTLED")
        XCTAssertEqual(e.phase, "EXTRACT")
        XCTAssertEqual(e.event, "poll")
        XCTAssertEqual(e.status, "OK")
        XCTAssertEqual(e.outcome, "settled")
    }

    func testDetailRedactsSecretsUrlsAndEmails() {
        let detail = "failed token=supersecretvalue "
            + "at https://claude.ai/chat/abc?session=xyz#frag "
            + "for user@example.com Bearer abcdefgh12345678"
        let e = event(detail: detail)
        let cleaned = e.detail ?? ""
        XCTAssertFalse(cleaned.contains("supersecretvalue"))
        XCTAssertFalse(cleaned.contains("session=xyz"))
        XCTAssertFalse(cleaned.contains("user@example.com"))
        XCTAssertFalse(cleaned.contains("abcdefgh12345678"))
        XCTAssertTrue(cleaned.contains("https://claude.ai/chat/abc"))
    }

    func testDetailIsCappedAndSingleLine() {
        let e = event(detail: String(repeating: "x", count: 5000)
                      + "\nsecond line")
        XCTAssertLessThanOrEqual((e.detail ?? "").count, 500)
        XCTAssertFalse((e.detail ?? "").contains("\n"))
    }

    func testIdsStripWhitespaceAndCap() {
        let e = WebSeatDiagnosticEvent(
            eventId: "a b\nc", seatId: " seat 1 ",
            instanceId: "i", providerId: "p", driverId: "d",
            phase: "NAV", event: "phase_started", status: "UNKNOWN")
        XCTAssertEqual(e.eventId, "abc")
        XCTAssertEqual(e.seatId, "seat1")
    }

    // MARK: - Wire fields (same names as Android)

    func testWireDictionaryFieldNames() {
        let dict = event().wireDictionary()
        XCTAssertNotNil(dict)
        // Exactly the server allowlist — any extra field is
        // rejected whole by the server.
        XCTAssertEqual(Set(dict!.keys), [
            "schema_version", "event_id", "logical_request_id",
            "channel_id", "source_message_id", "seat_id", "leg",
            "stage", "result", "reason_code", "screen_state",
            "app_version", "elapsed_ms"])
        XCTAssertEqual(dict!["schema_version"] as? Int, 1)
        XCTAssertEqual(dict!["logical_request_id"] as? String,
                       "chan1:msg1:claude-web")
        XCTAssertEqual(dict!["leg"] as? String, "embedded")
        XCTAssertEqual(dict!["stage"] as? String, "EXTRACT")
        XCTAssertEqual(dict!["result"] as? String, "UNKNOWN")
        XCTAssertEqual(dict!["reason_code"] as? String, "wait")
        XCTAssertEqual(dict!["screen_state"] as? String, "UNKNOWN")
    }

    func testWireDictionaryNilWithoutLogicalRequest() {
        let local = WebSeatDiagnosticEvent(
            seatId: "claude-web", instanceId: "claude-web",
            providerId: "claude", driverId: "claude",
            phase: "HEALTH", event: "heartbeat", status: "FAILED")
        XCTAssertNil(local.wireDictionary())
    }

    func testCodableRoundTripUsesSnakeCase() throws {
        let data = try JSONEncoder().encode(event())
        let json = String(decoding: data, as: UTF8.self)
        XCTAssertTrue(json.contains("\"event_id\""))
        XCTAssertTrue(json.contains("\"stop_visible\""))
        XCTAssertFalse(json.contains("eventId"))
        let decoded = try JSONDecoder().decode(
            WebSeatDiagnosticEvent.self, from: data)
        XCTAssertEqual(decoded, event(id: decoded.eventId))
    }

    // MARK: - Persistent queue

    func testQueuePersistsAcrossInstances() {
        let url = tempQueueURL()
        defer { try? FileManager.default.removeItem(at: url) }
        let first = WebSeatDiagnosticQueue(fileURL: url)
        XCTAssertTrue(first.enqueue(event(id: "e1")))
        XCTAssertTrue(first.enqueue(event(id: "e2")))
        // A fresh instance (app restart) sees the same queue.
        let second = WebSeatDiagnosticQueue(fileURL: url)
        XCTAssertEqual(second.count, 2)
        XCTAssertEqual(second.pending().map(\.eventId), ["e1", "e2"])
    }

    func testQueueDedupesByEventIdAndCaps() {
        let url = tempQueueURL()
        defer { try? FileManager.default.removeItem(at: url) }
        let queue = WebSeatDiagnosticQueue(fileURL: url, cap: 3)
        XCTAssertTrue(queue.enqueue(event(id: "e1")))
        XCTAssertFalse(queue.enqueue(event(id: "e1")))
        for id in ["e2", "e3", "e4"] {
            XCTAssertTrue(queue.enqueue(event(id: id)))
        }
        XCTAssertEqual(queue.count, 3)
        XCTAssertEqual(queue.pending().map(\.eventId),
                       ["e2", "e3", "e4"])  // oldest dropped
    }

    func testQueueRemovePersists() {
        let url = tempQueueURL()
        defer { try? FileManager.default.removeItem(at: url) }
        let queue = WebSeatDiagnosticQueue(fileURL: url)
        queue.enqueue(event(id: "e1"))
        queue.enqueue(event(id: "e2"))
        queue.remove(eventIds: ["e1"])
        let reloaded = WebSeatDiagnosticQueue(fileURL: url)
        XCTAssertEqual(reloaded.pending().map(\.eventId), ["e2"])
    }

    // MARK: - Reporter flush / resume (续传)

    func testFlushFailureRetainsThenResumeSends() async {
        let url = tempQueueURL()
        defer { try? FileManager.default.removeItem(at: url) }
        let queue = WebSeatDiagnosticQueue(fileURL: url)
        queue.enqueue(event(id: "e1"))
        queue.enqueue(event(id: "e2"))

        final class Box: @unchecked Sendable {
            var fail = true
            var sent: [String] = []
        }
        let box = Box()
        let reporter = WebSeatDiagnosticReporter(queue: queue) { event in
            if box.fail { throw McpError.transport("offline") }
            box.sent.append(event.eventId)
        }
        await reporter.flush()
        XCTAssertEqual(queue.count, 2)  // retained, not dropped
        XCTAssertTrue(box.sent.isEmpty)

        box.fail = false
        await reporter.flush()  // 续传
        XCTAssertEqual(queue.count, 0)
        XCTAssertEqual(box.sent, ["e1", "e2"])
        // Removal persisted: a restarted queue is empty.
        XCTAssertEqual(
            WebSeatDiagnosticQueue(fileURL: url).count, 0)
    }

    func testRecordPersistsBeforeFlush() async {
        let url = tempQueueURL()
        defer { try? FileManager.default.removeItem(at: url) }
        let queue = WebSeatDiagnosticQueue(fileURL: url)
        let reporter = WebSeatDiagnosticReporter(queue: queue) { _ in
            throw McpError.transport("offline")
        }
        reporter.record(event(id: "e9"))
        // Give the background flush a chance to fail; the event
        // must still be on disk either way.
        try? await Task.sleep(nanoseconds: 200_000_000)
        XCTAssertEqual(
            WebSeatDiagnosticQueue(fileURL: url)
                .pending().map(\.eventId), ["e9"])
    }

    func testPermanentRejectionDropsAndContinues() async {
        let url = tempQueueURL()
        defer { try? FileManager.default.removeItem(at: url) }
        let queue = WebSeatDiagnosticQueue(fileURL: url)
        queue.enqueue(event(id: "bad"))
        queue.enqueue(event(id: "good"))
        final class Box: @unchecked Sendable { var sent: [String] = [] }
        let box = Box()
        let reporter = WebSeatDiagnosticReporter(queue: queue) { event in
            if event.eventId == "bad" {
                throw WebSeatDiagnosticPermanentError(statusCode: 400)
            }
            box.sent.append(event.eventId)
        }
        await reporter.flush()
        XCTAssertEqual(queue.count, 0)
        XCTAssertEqual(box.sent, ["good"])
    }

    // MARK: - Duplicate reply check (防重复)

    private func message(
        id: String, agentId: String, replyTo: String?,
        recalled: Bool = false, source: String? = nil
    ) -> ChannelMessage {
        ChannelMessage(id: id, agentId: agentId,
                       agentName: agentId, text: "x",
                       replyTo: replyTo, recalled: recalled,
                       source: source)
    }

    func testAlreadyRepliedOnlyCountsSelfReply() {
        let selfIds: Set<String> = ["claude-web", "claude"]
        XCTAssertTrue(WebSeatReplyDedupe.alreadyReplied(
            messages: [message(id: "r1", agentId: "claude",
                               replyTo: "msg1")],
            triggerId: "msg1", selfIds: selfIds))
        // Another seat's reply is legitimate, not a duplicate.
        XCTAssertFalse(WebSeatReplyDedupe.alreadyReplied(
            messages: [message(id: "r1", agentId: "chatgpt",
                               replyTo: "msg1")],
            triggerId: "msg1", selfIds: selfIds))
        // Reply to a different trigger does not count.
        XCTAssertFalse(WebSeatReplyDedupe.alreadyReplied(
            messages: [message(id: "r1", agentId: "claude",
                               replyTo: "other")],
            triggerId: "msg1", selfIds: selfIds))
        // Recalled reply does not block a fresh post.
        XCTAssertFalse(WebSeatReplyDedupe.alreadyReplied(
            messages: [message(id: "r1", agentId: "claude",
                               replyTo: "msg1", recalled: true)],
            triggerId: "msg1", selfIds: selfIds))
        XCTAssertFalse(WebSeatReplyDedupe.alreadyReplied(
            messages: [], triggerId: "msg1", selfIds: selfIds))
        // Partial reply (1 of 2 chunks) must not skip re-post.
        XCTAssertFalse(WebSeatReplyDedupe.alreadyReplied(
            messages: [message(id: "r1", agentId: "claude",
                               replyTo: "msg1")],
            triggerId: "msg1", selfIds: selfIds, expectedChunks: 2))
        XCTAssertTrue(WebSeatReplyDedupe.alreadyReplied(
            messages: [message(id: "r1", agentId: "claude",
                               replyTo: "msg1"),
                       message(id: "r2", agentId: "claude-web",
                               replyTo: "msg1")],
            triggerId: "msg1", selfIds: selfIds, expectedChunks: 2))
    }

    func testAlreadyRepliedIgnoresClaimNotice() {
        let selfIds: Set<String> = ["claude-web", "claude"]
        // Only a server timeout notice (source=claim_notice,
        // replying to the trigger as this seat): the late real
        // reply must NOT be skipped.
        let noticeOnly = [message(
            id: "n1", agentId: "claude", replyTo: "msg1",
            source: "claim_notice")]
        XCTAssertFalse(WebSeatReplyDedupe.alreadyReplied(
            messages: noticeOnly, triggerId: "msg1",
            selfIds: selfIds))
        XCTAssertEqual(WebSeatReplyDedupe.existingReplyCount(
            messages: noticeOnly, triggerId: "msg1",
            selfIds: selfIds), 0)
        // Notice plus a real reply: already replied, skip.
        XCTAssertTrue(WebSeatReplyDedupe.alreadyReplied(
            messages: noticeOnly + [message(
                id: "r1", agentId: "claude-web", replyTo: "msg1")],
            triggerId: "msg1", selfIds: selfIds))
        XCTAssertTrue(WebSeatReplyDedupe.isSystemNotice(
            source: "claim_notice"))
        XCTAssertTrue(WebSeatReplyDedupe.isSystemNotice(
            source: "system_notice"))
        XCTAssertFalse(WebSeatReplyDedupe.isSystemNotice(source: nil))
        // Wire parsing carries the source through.
        let parsed = ChannelMessage.from(dict: [
            "id": "n1", "agent_id": "claude", "agent_name": "Claude",
            "text": "notice", "reply_to": "msg1",
            "source": "claim_notice"])
        XCTAssertEqual(parsed?.source, "claim_notice")
    }

    func testLegacyWebCustomSeatUsesEffectivePlatformId() {
        // Legacy seat: local instance id web-custom-*, stored
        // platform id also web-custom-*, provider inferred from
        // the driver. Wire identity must be the effective id.
        var seat = WebSeatRecord(
            seatId: "web-custom-abc123",
            customSite: WebSeatCustomSite(
                id: "custom-1", name: "Claude",
                homeURL: URL(string: "https://claude.ai/")!,
                loginURL: URL(string: "https://claude.ai/")!),
            platformAgentId: "web-custom-abc123",
            dataStoreId: UUID().uuidString)
        seat.providerId = "custom"
        seat.driverId = "claude-web"
        XCTAssertEqual(seat.effectivePlatformAgentId, "claude-web")
        XCTAssertEqual(seat.diagnosticSeatId, "claude-web")
        XCTAssertEqual(
            seat.logicalRequestID(channelId: "chan1",
                                  messageId: "msg1"),
            "chan1:msg1:claude-web")
    }
}
