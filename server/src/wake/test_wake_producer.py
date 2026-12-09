"""Producer outbox, pump lifecycle, and two mock transports.

Temporary files only. No platform database, no live socket, no real trigger.
"""

from __future__ import annotations

import ast
import json
import os
import shutil
import sqlite3
import tempfile
import unittest
from unittest import mock

from agent_wake import (
    AgentWakeEngine,
    WakeConfigError,
    WebhookTransport,
    recover_independent_store,
    register_webhook_agent,
    sign_webhook,
)
from wake_adapters.manus_sample import configure_manus_target, manus_live_arm_blockers
from wake_adapters.mock_http import MockHttpAdapter
from wake_adapters.mock_poll import MockPollAdapter
from wake_call_contract import loss_window
from wake_producer import ProducerError, ProducerStore, append_outbox

ROOT = os.path.dirname(os.path.abspath(__file__))
NOW = 1_700_000_000.0
SECRET = "producer-test-secret"
HTTP_SECRET = "http-mock-secret-0001"
POLL_SECRET = "poll-mock-secret-0001"


class Recorder:
    def __init__(self):
        self.calls = []

    def __call__(self, url, body, headers):
        self.calls.append({"url": url, "body": body, "headers": dict(headers)})
        return 204, b""


def _record(task_id, assignee, key=None):
    return {
        "op": "task",
        "idempotency_key": key or ("task:" + task_id),
        "inserted": True,
        "task": {
            "task_id": task_id,
            "assignee_id": assignee,
            "dispatch_route": "claim",
            "kind": "work",
            "title": "queued",
        },
    }


def _receipt(secret, event_id, now=NOW):
    body = ('{"event_id":"%s","status":"completed"}' % event_id).encode("utf-8")
    stamp = str(int(now))
    return body, stamp, sign_webhook(secret, stamp, body)


class ProducerBridgeTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="wake-producer-")
        self.store = ProducerStore(os.path.join(self.tmp, "producer.db"))
        self.store.bootstrap(
            "CREATE TABLE IF NOT EXISTS work_items (work_id TEXT PRIMARY KEY, note TEXT)")
        self.poster = Recorder()
        self.engine = AgentWakeEngine(
            os.path.join(self.tmp, "wake.db"),
            transport=WebhookTransport(poster=self.poster), now=NOW)

    def tearDown(self):
        for closer in (self.store, self.engine):
            try:
                closer.close()
            except Exception:
                pass
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _commit(self, *records):
        with self.store.transaction() as txn:
            for record in records:
                task_id = record["task"]["task_id"]
                txn.execute(
                    "INSERT INTO work_items (work_id, note) VALUES (?, ?)",
                    (task_id, "same-transaction"))
                txn.append(record, now=NOW)

    def test_rollback_removes_business_row_and_outbox_row(self):
        class Boom(Exception):
            pass

        try:
            with self.store.transaction() as txn:
                txn.execute(
                    "INSERT INTO work_items (work_id, note) VALUES (?, ?)",
                    ("w-roll", "gone"))
                txn.append(_record("w-roll", "agent-http"), now=NOW)
                other = sqlite3.connect(self.store.path, isolation_level=None)
                try:
                    seen = other.execute("SELECT COUNT(*) FROM work_items").fetchone()[0]
                    queued = other.execute(
                        "SELECT COUNT(*) FROM wake_producer_outbox").fetchone()[0]
                finally:
                    other.close()
                self.assertEqual(seen, 0)
                self.assertEqual(queued, 0)
                inside = txn.query("SELECT COUNT(*) AS n FROM work_items")
                self.assertEqual(inside[0]["n"], 1)
                raise Boom()
        except Boom:
            pass
        self.assertEqual(self.store.count_table("work_items"), 0)
        self.assertEqual(self.store.pending()["unpublished"], 0)
        with self.assertRaises(ProducerError):
            append_outbox(self.store._conn, _record("w-outside", "agent-http"), now=NOW)

    def test_committed_row_survives_reopen_and_unknown_agent_is_held(self):
        self._commit(_record("task-held", "agent-http"))
        self.store.close()
        reopened = ProducerStore(self.store.path)
        self.store = reopened
        self.assertEqual(reopened.count_table("work_items"), 1)
        self.assertEqual(reopened.pending()["unpublished"], 1)
        first = reopened.drain(self.engine, now=NOW)
        self.assertIs(first["zero_loss"], True)
        self.assertFalse(first["posted"])
        self.assertEqual(first["enqueued"], 0)
        self.assertEqual(first["held"], 1)
        self.assertEqual(first["unpublished"], 1)
        self.engine.register_agent(
            "agent-http", webhook_url="http://mock-http.test/wake",
            secret=HTTP_SECRET, trigger_authorized=False, now=NOW)
        second = reopened.drain(self.engine, now=NOW)
        self.assertEqual(second["enqueued"], 1)
        self.assertEqual(second["unpublished"], 0)
        self.assertEqual(self.poster.calls, [])
        third = reopened.drain(self.engine, now=NOW + 1)
        self.assertEqual(third["enqueued"], 0)
        self.assertEqual(third["duplicates"], 0)
        self.assertEqual(third["unpublished"], 0)
        self.assertEqual(
            self.engine._conn.execute("SELECT COUNT(*) AS n FROM events").fetchone()["n"], 1)

    def test_crash_before_publish_mark_does_not_send_twice(self):
        self.engine.register_agent(
            "agent-http", webhook_url="https://trigger.test/wake",
            secret=HTTP_SECRET, trigger_authorized=False, now=NOW)
        self._commit(_record("task-mark", "agent-http"))

        def boom(row_id, now):
            raise RuntimeError("crash before publish mark")

        self.store._mark_published = boom
        with self.assertRaises(RuntimeError):
            self.drain_guarded()
        self.assertEqual(self.store.pending()["unpublished"], 1)
        self.assertEqual(
            self.engine._conn.execute("SELECT COUNT(*) AS n FROM events").fetchone()["n"], 1)
        del self.store._mark_published
        again = self.store.drain(self.engine, now=NOW + 1)
        self.assertEqual(again["duplicates"], 1)
        self.assertEqual(again["enqueued"], 0)
        self.engine.authorize_trigger("agent-http", "https://trigger.test/wake", now=NOW)
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            sent = self.engine.pump(now=NOW)
            self.assertEqual(self.engine.pump(now=NOW + 1), [])
        self.assertEqual(len(sent), 1)
        self.assertEqual(len(self.poster.calls), 1)
        self.assertEqual(self.engine.event(sent[0]["event_id"])["state"], "transport_accepted")

    def drain_guarded(self):
        return self.store.drain(self.engine, now=NOW)

    def test_two_mock_transports_register_deliver_and_receipt(self):
        http = MockHttpAdapter()
        poll = MockPollAdapter()
        http.register_target(self.engine, "agent-http", HTTP_SECRET, now=NOW)
        poll.register_target(self.engine, "agent-poll", POLL_SECRET, now=NOW)
        self._commit(
            _record("task-http", "agent-http"),
            _record("task-poll", "agent-poll"))
        report = self.store.drain(self.engine, now=NOW)
        self.assertEqual(report["enqueued"], 2)
        self.assertFalse(report["posted"])
        self.assertIs(loss_window()["zero_loss"], False)
        self.assertIn("wake_producer", loss_window()["closed_path"])
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            self.assertEqual(self.engine.pump(now=NOW), [])
        self.assertEqual(http.attempts, [])
        self.assertEqual(poll.claims, [])
        self.engine.authorize_trigger("agent-http", "http://mock-http.test/wake", now=NOW)
        self.engine.authorize_trigger("agent-poll", "http://mock-poll.test/claim", now=NOW)
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            pumped = self.engine.pump(now=NOW + 1)
        by_target = {row["target_agent_id"]: row for row in pumped}
        self.assertEqual(set(by_target), {"agent-http", "agent-poll"})
        self.assertEqual(http.attempts[0]["shape"], "http")
        self.assertEqual(poll.claims[0]["shape"], "poll_claim")
        self.assertEqual(self.engine.pump_status()["phase"], "idle")
        for agent_id, secret in (("agent-http", HTTP_SECRET), ("agent-poll", POLL_SECRET)):
            body, stamp, signature = _receipt(secret, by_target[agent_id]["event_id"], now=NOW + 2)
            done = self.engine.accept_receipt(agent_id, body, stamp, signature, now=NOW + 2)
            self.assertEqual(done["state"], "completed")
            self.assertFalse(done["slot_held"])
        again = self.store.drain(self.engine, now=NOW + 3)
        self.assertEqual(again["duplicates"], 0)
        self.assertEqual(again["enqueued"], 0)
        self.assertEqual(again["unpublished"], 0)
        self.assertEqual(len(http.attempts), 1)
        self.assertEqual(len(poll.claims), 1)

    def test_hmac_and_opaque_header_are_not_mixed(self):
        self.engine.register_agent(
            "agent-hmac", webhook_url="https://trigger.test/hmac",
            secret=SECRET, trigger_authorized=False, now=NOW)
        self.engine.register_agent(
            "agent-opaque", webhook_url="https://trigger.test/opaque",
            secret=SECRET, trigger_authorized=False, now=NOW)
        with self.assertRaises(WakeConfigError):
            self.engine.set_outbound_profile("agent-hmac", {
                "header_name": "X-Wake-Auth",
                "header_value": "opaque-value",
            }, now=NOW)
        with self.assertRaises(WakeConfigError):
            self.engine.set_outbound_profile("agent-hmac", {
                "payload_mode": "minimal",
                "auth_mode": "hmac",
            }, now=NOW)
        with self.assertRaises(WakeConfigError):
            self.engine.set_outbound_profile("agent-opaque", {
                "header_name": "X-Webhook-Signature",
                "header_value": "sha256=nope",
            }, now=NOW)
        self.engine.set_outbound_profile("agent-opaque", {
            "payload_mode": "minimal",
            "auth_mode": "opaque_header",
            "header_name": "X-Wake-Auth",
            "header_value": "opaque-value",
        }, now=NOW)
        self.engine.ingest_task(
            task_id="task-hmac", target_agent_id="agent-hmac", kind="dispatch", now=NOW)
        self.engine.ingest_task(
            task_id="task-opaque", target_agent_id="agent-opaque", kind="dispatch",
            payload={"task_id": "task-opaque", "channel_id": "chan-1"}, now=NOW)
        self.engine.authorize_trigger("agent-hmac", "https://trigger.test/hmac", now=NOW)
        self.engine.authorize_trigger("agent-opaque", "https://trigger.test/opaque", now=NOW)
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            self.engine.pump(now=NOW)
        by_url = {call["url"]: call for call in self.poster.calls}
        hmac_headers = by_url["https://trigger.test/hmac"]["headers"]
        opaque_headers = by_url["https://trigger.test/opaque"]["headers"]
        self.assertTrue(hmac_headers["X-Webhook-Signature"].startswith("sha256="))
        self.assertNotIn("Authorization", hmac_headers)
        self.assertNotIn("X-Wake-Auth", hmac_headers)
        self.assertEqual(opaque_headers["X-Wake-Auth"], "opaque-value")
        self.assertNotIn("X-Webhook-Signature", opaque_headers)
        self.assertNotIn("Authorization", opaque_headers)
        mixed = WebhookTransport(poster=self.poster)
        refused = mixed.send(
            "https://trigger.test/hmac", SECRET,
            {"event_id": "wev_x", "kind": "dispatch", "target_agent_id": "agent-hmac",
             "source_agent_id": "system", "source_ref": "task:x", "seq": 1,
             "created_at": NOW, "payload": "{}"},
            NOW,
            {"payload_mode": "signed", "auth_mode": "hmac",
             "header_name": "Authorization", "header_value": "Bearer secret-value"})
        self.assertEqual(refused["error"], "auth_mode_mismatch")
        leaked = " ".join(
            call["body"].decode("utf-8") + json.dumps(call["headers"])
            for call in self.poster.calls)
        self.assertNotIn("Bearer secret-value", leaked)

    def test_claimed_daily_figure_is_not_a_verified_balance(self):
        self.engine.register_agent(
            "agent-cap", webhook_url="https://trigger.test/cap",
            secret=SECRET, trigger_authorized=False, now=NOW)
        status = self.engine.set_outbound_profile(
            "agent-cap", {"daily_budget": 300}, now=NOW)
        self.assertEqual(status["daily_budget"], 300)
        self.assertIs(status["budget_is_verified_balance"], False)
        self.assertEqual(self.engine.quota("agent-cap")["credits"], "unknown")
        self.assertIs(self.engine.quota("agent-cap")["budget_is_verified_balance"], False)
        with open(os.path.join(ROOT, "docs", "agents", "manus.example.json"),
                  encoding="utf-8") as handle:
            config = json.load(handle)
        register_webhook_agent(self.engine, config, SECRET, now=NOW)
        shown = configure_manus_target(self.engine, daily_budget=300, now=NOW)
        self.assertEqual(shown["daily_budget"], 300)
        self.assertIs(shown["budget_is_verified_balance"], False)
        self.assertEqual(self.engine.quota("manus")["credits"], "unknown")
        blockers = manus_live_arm_blockers(self.engine)
        self.assertIn("vendor_quota_unknown", blockers)
        self.assertIn("receiver_report_unverified", blockers)
        self.assertFalse(self.engine.quota("manus")["trigger_authorized"])

    def test_pump_lifecycle_and_independent_recovery(self):
        path = os.path.join(self.tmp, "wake.db")
        phases = []

        def poster(url, body, headers):
            self.poster.calls.append({"url": url, "body": body, "headers": dict(headers)})
            if len(self.poster.calls) == 2:
                con = sqlite3.connect(path)
                try:
                    phases.append(con.execute(
                        "SELECT v FROM meta WHERE k='pump_phase'").fetchone()[0])
                finally:
                    con.close()
                self.engine.close()
            return 204, b""

        self.engine.close()
        self.engine = AgentWakeEngine(
            path, transport=WebhookTransport(poster=poster), now=NOW)
        self.engine.register_agent(
            "agent-hmac", webhook_url="https://trigger.test/hmac",
            secret=SECRET, trigger_authorized=True, now=NOW)
        status = self.engine.pump_status()
        self.assertEqual(status["phase"], "idle")
        self.assertTrue(status["accepting"])
        self.assertFalse(status["posted"])
        self.engine.ingest_task(
            task_id="task-stop", target_agent_id="agent-hmac", kind="dispatch", now=NOW)
        stopped = self.engine.stop_pump(now=NOW)
        self.assertEqual(stopped["phase"], "stopped")
        self.assertFalse(stopped["accepting"])
        self.assertEqual(self.engine.pump(now=NOW), [])
        self.assertEqual(self.poster.calls, [])
        resumed = self.engine.resume_pump(now=NOW)
        self.assertTrue(resumed["accepting"])
        self.assertEqual(resumed["phase"], "idle")
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            first = self.engine.pump(now=NOW)
        self.assertEqual(len(first), 1)
        self.assertEqual(self.engine.pump_status()["phase"], "idle")
        self.assertGreaterEqual(self.engine.pump_status()["generation"], 1)
        body, stamp, signature = _receipt(SECRET, first[0]["event_id"], now=NOW)
        self.engine.accept_receipt("agent-hmac", body, stamp, signature, now=NOW)
        self.engine.ingest_task(
            task_id="task-crash", target_agent_id="agent-hmac", kind="dispatch", now=NOW)
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            crashed = self.engine.pump(now=NOW + 1)
        self.assertTrue(crashed[0].get("record_error"))
        self.assertEqual(phases, ["running"])
        report = recover_independent_store(path, now=NOW + 2)
        self.assertEqual(report["recovered_unknown"], 1)
        self.assertEqual(report["leased"], 0)
        self.assertEqual(report["pump"]["phase"], "idle")
        self.assertFalse(report["posted"])
        self.assertFalse(report["platform_database"])
        self.engine = AgentWakeEngine(
            path, transport=WebhookTransport(poster=self.poster), now=NOW + 3)
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            self.assertEqual(self.engine.pump(now=NOW + 3), [])
        self.assertEqual(len(self.poster.calls), 2)
        states = {
            row["state"] for row in self.engine.list_events("agent-hmac", SECRET)["events"]
        }
        self.assertIn("unknown", states)
        self.assertNotIn("leased", states)

    def test_copied_database_recovers_queued_rows_without_posting(self):
        path = os.path.join(self.tmp, "wake.db")
        self.engine.register_agent(
            "agent-hmac", webhook_url="https://trigger.test/hmac",
            secret=SECRET, trigger_authorized=False, now=NOW)
        self.engine.ingest_task(
            task_id="task-copy", target_agent_id="agent-hmac", kind="dispatch", now=NOW)
        self.engine.close()
        copied = os.path.join(self.tmp, "copy", "wake.db")
        os.makedirs(os.path.dirname(copied))
        shutil.copy(path, copied)
        report = recover_independent_store(copied, now=NOW + 1)
        self.assertEqual(report["queued"], 1)
        self.assertEqual(report["recovered_unknown"], 0)
        self.assertFalse(report["posted"])
        revived = AgentWakeEngine(
            copied, transport=WebhookTransport(poster=self.poster), now=NOW + 2)
        self.engine = revived
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            self.assertEqual(revived.pump(now=NOW + 2), [])
        self.assertEqual(self.poster.calls, [])
        refused = os.path.join(self.tmp, "v5.db")
        with self.assertRaises(ProducerError):
            ProducerStore(refused)
        with self.assertRaises(WakeConfigError):
            recover_independent_store(refused)

    def test_sources_stay_generic(self):
        for name in ("wake_producer.py", "agent_wake.py", "wake_call_contract.py"):
            with open(os.path.join(ROOT, name), encoding="utf-8") as handle:
                source = handle.read()
            lowered = source.lower()
            self.assertNotIn("manus", lowered, name)
            self.assertNotIn("bearer", lowered, name)
            self.assertNotIn("catch hook", lowered, name)
            self.assertNotIn("catch_hook", lowered, name)
            tree = ast.parse(source)
            imported = []
            for node in ast.walk(tree):
                if isinstance(node, ast.Import):
                    imported.extend(alias.name for alias in node.names)
                elif isinstance(node, ast.ImportFrom) and node.module:
                    imported.append(node.module)
            self.assertFalse(any(item.split(".")[0] in ("v5_platform", "v5_seats")
                                 for item in imported), name)
        with open(os.path.join(ROOT, "wake_call_contract.py"), encoding="utf-8") as handle:
            self.assertNotIn("zero_loss=True", handle.read())


if __name__ == "__main__":
    unittest.main()
