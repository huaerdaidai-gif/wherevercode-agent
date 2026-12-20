"""350: WebSeat diagnostic events + dual-leg reply dedup.

Diagnostics: allowlist-only stage codes (cookie/token/raw-text/DOM
fields rejected whole), UNKNOWN stored literally and never inferred,
SQLite persistence, idempotent event_id, read-only query scoped to the
own seat (owner/coordinator any seat), HTTP endpoint.

Dedup: one logical request (channel + source message + target seat)
gets one completed reply per seat whichever leg posts first; the
second leg is intercepted 409 duplicate_reply. Auto replies carry a
forced reply_to; server timeout notices reply to the source message
but never count as the completed reply.
"""
import json
import os
import tempfile
import unittest
import urllib.error
import urllib.request
import uuid

import platform as vp
from test_platform import ServerMixin


class Base(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = vp.Store(os.path.join(self.tmp.name, "v5.db"))
        self.store.create_agent("app", "App", "owner-cred",
                                ["agent", "owner"], [])
        self.channel = self.store.create_channel(
            "app", "App", "WhereverCode", "open")
        self.cid = self.channel["id"]
        self.store.upsert_web_seat_site("app", {
            "entry_url": "https://chatgpt.com/",
            "duty_role": "review"}, channel_ids=[self.cid])
        self.store.seat_register(
            "gpt-web", "gpt-web-cb42", alias="Android", platform="android",
            healthy=True, accepting=True)
        self.store.set_active_instance("gpt-web", "gpt-web-cb42", "app")
        self.msg = self.store.post_message(
            "app", "App", self.cid, "@ChatGPT 在吗")
        self.logical = f"{self.cid}:{self.msg['id']}:gpt-web"

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()

    def event(self, **over):
        payload = {"schema_version": 1, "event_id": "evt-1",
                   "logical_request_id": self.logical,
                   "seat": "gpt-web", "leg": "embedded",
                   "stage": "ask", "result": "timeout",
                   "reason_code": "no_reply", "screen_state": "off",
                   "app_version": "0.5.9-350", "elapsed_ms": 143000}
        payload.update(over)
        return payload

    def claim(self):
        claim = self.store.claim_message(
            "gpt-web", self.cid, self.msg["id"],
            instance="gpt-web-cb42", origin=True)
        self.assertEqual(claim["state"], "claimed")
        return claim


class DiagnosticTests(Base):
    def test_report_query_idempotent_and_conflict(self):
        first = self.store.report_webseat_diagnostic(
            "gpt-web", ["agent"], self.event())
        self.assertFalse(first["duplicate"])
        self.assertEqual(first["logical_request_id"], self.logical)
        self.assertEqual(first["result"], "timeout")
        again = self.store.report_webseat_diagnostic(
            "gpt-web", ["agent"], self.event())
        self.assertTrue(again["duplicate"])
        self.assertEqual(again["received_at"], first["received_at"])
        with self.assertRaises(vp.PlatformError) as ctx:
            self.store.report_webseat_diagnostic(
                "gpt-web", ["agent"], self.event(stage="extract"))
        self.assertEqual(ctx.exception.http_status, 409)
        self.assertEqual(ctx.exception.code, "diagnostic_event_conflict")
        listed = self.store.list_webseat_diagnostics(
            "gpt-web", ["agent"], logical_request_id=self.logical)
        self.assertEqual([e["event_id"] for e in listed["events"]],
                         ["evt-1"])
        self.assertNotIn("payload_hash", listed["events"][0])

    def test_sensitive_and_raw_fields_rejected_whole(self):
        for field in ("cookie", "token", "text", "dom", "html",
                      "prompt", "authorization", "raw_reply"):
            with self.assertRaises(vp.PlatformError) as ctx:
                self.store.report_webseat_diagnostic(
                    "gpt-web", ["agent"],
                    self.event(**{field: "whatever"}))
            self.assertEqual(ctx.exception.code,
                             "diagnostic_field_rejected", field)
        # Raw prose cannot hide inside a code field either.
        with self.assertRaises(vp.PlatformError):
            self.store.report_webseat_diagnostic(
                "gpt-web", ["agent"],
                self.event(reason_code="the user said hello world"))
        with self.assertRaises(vp.PlatformError):
            self.store.report_webseat_diagnostic(
                "gpt-web", ["agent"], self.event(stage="cookie_read"))
        count = self.store._conn.execute(
            "SELECT COUNT(*) AS n FROM webseat_diagnostic_events"
        ).fetchone()["n"]
        self.assertEqual(count, 0)

    def test_unknown_is_literal_never_inferred(self):
        payload = self.event(event_id="evt-unknown", stage="timeout")
        for field in ("result", "reason_code", "screen_state",
                      "app_version", "elapsed_ms"):
            payload.pop(field)
        stored = self.store.report_webseat_diagnostic(
            "app", ["agent", "owner"], payload)
        self.assertEqual(stored["result"], "UNKNOWN")
        self.assertEqual(stored["reason_code"], "UNKNOWN")
        self.assertEqual(stored["screen_state"], "UNKNOWN")
        self.assertEqual(stored["app_version"], "UNKNOWN")
        self.assertIsNone(stored["elapsed_ms"])

    def test_components_form_and_mismatch_rejected(self):
        payload = self.event(event_id="evt-parts")
        payload.pop("logical_request_id")
        payload.update({"channel_id": self.cid,
                        "source_message_id": self.msg["id"],
                        "target_seat_id": "gpt-web"})
        stored = self.store.report_webseat_diagnostic(
            "gpt-web", ["agent"], payload)
        self.assertEqual(stored["logical_request_id"], self.logical)
        with self.assertRaises(vp.PlatformError) as ctx:
            self.store.report_webseat_diagnostic(
                "gpt-web", ["agent"],
                self.event(event_id="evt-bad",
                           logical_request_id=f"{self.cid}:"
                                              f"{self.msg['id']}:other"))
        self.assertEqual(ctx.exception.code, "logical_request_mismatch")

    def test_report_and_query_scoped_to_own_seat(self):
        self.store.create_agent("other", "Other", "other-cred",
                                ["agent"], [])
        with self.assertRaises(vp.PlatformError) as ctx:
            self.store.report_webseat_diagnostic(
                "other", ["agent"], self.event())
        self.assertEqual(ctx.exception.http_status, 403)
        self.store.report_webseat_diagnostic(
            "gpt-web", ["agent"], self.event())
        with self.assertRaises(vp.PlatformError):
            self.store.list_webseat_diagnostics(
                "other", ["agent"], seat_id="gpt-web")
        own = self.store.list_webseat_diagnostics("other", ["agent"])
        self.assertEqual(own["events"], [])
        owner = self.store.list_webseat_diagnostics(
            "app", ["agent", "owner"], seat_id="gpt-web")
        self.assertEqual(len(owner["events"]), 1)


class DedupTests(Base):
    def test_embedded_first_connector_second_intercepted(self):
        claim = self.claim()
        # No reply_to sent: the server forces it from the claim.
        first = self.store.post_message(
            "gpt-web", "ChatGPT", self.cid, "在。",
            claim_message_id=self.msg["id"],
            claim_version=claim["claim_version"],
            instance="gpt-web-cb42")
        self.assertEqual(first["reply_to"], self.msg["id"])
        with self.assertRaises(vp.PlatformError) as ctx:
            self.store.post_message(
                "gpt-web", "ChatGPT", self.cid, "在（连接器腿）。",
                reply_to=self.msg["id"])
        self.assertEqual(ctx.exception.http_status, 409)
        self.assertEqual(ctx.exception.code, "duplicate_reply")
        with self.assertRaises(vp.PlatformError) as ctx:
            self.store.post_message(
                "gpt-web", "ChatGPT", self.cid, "再答一次。",
                logical_request_id=self.logical)
        self.assertEqual(ctx.exception.code, "duplicate_reply")

    def test_connector_first_embedded_second_intercepted(self):
        claim = self.claim()
        first = self.store.post_message(
            "gpt-web", "ChatGPT", self.cid, "在（连接器腿）。",
            logical_request_id=self.logical)
        self.assertEqual(first["reply_to"], self.msg["id"])
        row = self.store._claim_row(self.cid, self.msg["id"], "gpt-web")
        self.assertEqual(row["state"], "completed")
        with self.assertRaises(vp.PlatformError) as ctx:
            self.store.post_message(
                "gpt-web", "ChatGPT", self.cid, "在（内嵌腿）。",
                reply_to=self.msg["id"],
                claim_message_id=self.msg["id"],
                claim_version=claim["claim_version"],
                instance="gpt-web-cb42")
        self.assertEqual(ctx.exception.http_status, 409)
        self.assertEqual(ctx.exception.code, "duplicate_reply")

    def test_logical_request_mismatch_rejected(self):
        for kwargs in (
                {"logical_request_id": f"{self.cid}:{self.msg['id']}:app"},
                {"logical_request_id": f"nope:{self.msg['id']}:gpt-web"},
                {"logical_request_id": self.logical,
                 "reply_to": "some-other-message"},
                {"claim_message_id": self.msg["id"], "claim_version": 1,
                 "reply_to": "some-other-message"}):
            with self.assertRaises(vp.PlatformError):
                self.store.post_message(
                    "gpt-web", "ChatGPT", self.cid, "在。", **kwargs)

    def test_timeout_notice_replies_to_source_but_does_not_block(self):
        claim = self.claim()
        self.store.release_claim(
            "gpt-web", "ChatGPT", self.cid, self.msg["id"],
            claim["claim_version"], "failed_final")
        notices = [m for m in self.store.list_messages(
            "app", self.cid, limit=10)
            if m.get("source") == "claim_notice"]
        self.assertEqual(len(notices), 1)
        self.assertEqual(notices[0]["reply_to"], self.msg["id"])
        # A real reply afterwards is not a duplicate of the notice.
        reply = self.store.post_message(
            "gpt-web", "ChatGPT", self.cid, "迟到了，在。",
            reply_to=self.msg["id"])
        self.assertEqual(reply["reply_to"], self.msg["id"])

    def test_owner_manual_double_reply_exempt(self):
        self.store.post_message("app", "App", self.cid, "补充一",
                                reply_to=self.msg["id"])
        second = self.store.post_message("app", "App", self.cid, "补充二",
                                         reply_to=self.msg["id"])
        self.assertEqual(second["reply_to"], self.msg["id"])


class DiagnosticHttpTests(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.seat_id, self.seat = self.make_agent(name="seat")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "diag-chan"})
        self.chan = created["id"]
        self.client.tool_text(
            self.owner, "agent_channel_add_member",
            {"channel_id": self.chan, "agent_id": self.seat_id})
        _, _, posted = self.client.tool_text(
            self.owner, "agent_channel_post",
            {"channel_id": self.chan, "text": "在吗"})
        self.source = posted["id"]
        self.logical = f"{self.chan}:{self.source}:{self.seat_id}"

    def tearDown(self):
        self.stop_server()

    def http(self, method, path, token=None, payload=None):
        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port}{path}",
            data=json.dumps(payload).encode() if payload is not None
            else None, method=method)
        if payload is not None:
            req.add_header("Content-Type", "application/json")
        if token:
            req.add_header("Authorization", "Bearer " + token)
        try:
            with urllib.request.urlopen(req, timeout=10) as resp:
                return resp.status, json.loads(resp.read().decode())
        except urllib.error.HTTPError as exc:
            return exc.code, json.loads(exc.read().decode())

    def test_post_then_readonly_query(self):
        payload = {"schema_version": 1,
                   "event_id": "evt-" + uuid.uuid4().hex[:8],
                   "logical_request_id": self.logical,
                   "seat": self.seat_id, "leg": "embedded",
                   "stage": "claim", "result": "ok", "elapsed_ms": 12}
        status, body = self.http("POST", vp.WEBSEAT_DIAGNOSTIC_PATH,
                                 self.seat, payload)
        self.assertEqual(status, 200, body)
        self.assertFalse(body["event"]["duplicate"])
        status, body = self.http("POST", vp.WEBSEAT_DIAGNOSTIC_PATH,
                                 self.seat, payload)
        self.assertEqual(status, 200, body)
        self.assertTrue(body["event"]["duplicate"])
        status, body = self.http(
            "GET", vp.WEBSEAT_DIAGNOSTIC_PATH
            + f"?logical_request_id={self.logical}", self.owner)
        self.assertEqual(status, 200, body)
        self.assertEqual(len(body["events"]), 1)
        # Desensitization and auth at the endpoint too.
        status, body = self.http(
            "POST", vp.WEBSEAT_DIAGNOSTIC_PATH, self.seat,
            {**payload, "event_id": "evt-bad", "cookie": "x"})
        self.assertEqual(status, 400)
        self.assertEqual(body["error"], "diagnostic_field_rejected")
        status, _ = self.http("GET", vp.WEBSEAT_DIAGNOSTIC_PATH)
        self.assertEqual(status, 401)



class AndroidBatchTests(Base):
    def test_batch_aliases_poll_event_and_poison_rejected(self):
        batch = {"schema_version": 1, "batch_id": "batch-1",
                 "sent_at_ms": 1794500000000, "dropped_count": 0,
                 "events": [
                     {"event_id": "evt-poll", "ts_ms": 1794500000000,
                      "stage": "POLL", "event": "POLL_STARTED",
                      "seat_id": "gpt-web", "provider_id": "chatgpt",
                      "driver_id": "chatgpt-web", "outcome": "ok",
                      "screen_state": "off", "counts": {"polls": 3}},
                     {"event_id": "evt-ask", "ts_ms": 1794500001000,
                      "stage": "ASK", "event": "ASK_TIMEOUT",
                      "seat_id": "gpt-web", "provider_id": "chatgpt",
                      "driver_id": "chatgpt-web",
                      "channel_id": self.cid,
                      "message_id": self.msg["id"],
                      "outcome": "timeout", "error_code": "no_reply",
                      "duration_ms": 143000, "screen_state": "off",
                      "counts": {}},
                     {"event_id": "evt-poison", "stage": "ASK",
                      "seat_id": "gpt-web", "cookie": "x"}]}
        result = self.store.report_webseat_diagnostic_batch(
            "gpt-web", ["agent"], batch)
        self.assertEqual(result["accepted"], 2)
        self.assertEqual(result["duplicates"], 0)
        self.assertEqual([r["event_id"] for r in result["rejected"]],
                         ["evt-poison"])
        # Replaying the batch is idempotent, poison still rejected.
        replay = self.store.report_webseat_diagnostic_batch(
            "gpt-web", ["agent"], batch)
        self.assertEqual(replay["duplicates"], 2)
        listed = self.store.list_webseat_diagnostics(
            "app", ["agent", "owner"], seat_id="gpt-web")
        by_id = {e["event_id"]: e for e in listed["events"]}
        self.assertEqual(by_id["evt-poll"]["logical_request_id"],
                         "-:-:gpt-web")
        self.assertEqual(by_id["evt-poll"]["leg"], "embedded")
        self.assertEqual(by_id["evt-ask"]["logical_request_id"],
                         self.logical)
        self.assertEqual(by_id["evt-ask"]["result"], "timeout")
        self.assertEqual(by_id["evt-ask"]["reason_code"], "no_reply")
        self.assertEqual(by_id["evt-ask"]["elapsed_ms"], 143000)


if __name__ == "__main__":
    unittest.main()
