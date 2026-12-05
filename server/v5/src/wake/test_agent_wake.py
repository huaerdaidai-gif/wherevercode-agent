"""Temporary-db, mock-HTTP tests for the universal wake engine.

Two webhook agents (alpha and beta) prove the path is not vendor-specific.
No production database, no live agent, no real network.
"""

from __future__ import annotations

import ast
import json
import os
import shutil
import sys
import sqlite3
import tempfile
import threading
import unittest

import agent_wake
from agent_wake import (
    DEFAULT_SLOT_LEASE_SECONDS,
    PLATFORM_HOOKS,
    AgentWakeEngine,
    WakeAuthError,
    WakeConfigError,
    WakeRouteError,
    WakeStateError,
    WebhookTransport,
    directed_mentions,
    register_webhook_agent,
    sign_webhook,
    strip_untrusted_text,
    verify_webhook,
)
# Package layout: the awm package lives one level up, in src/.
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
from awm.evidence import EnvFingerprint
from awm.platform_adapter import PlatformAdapter

ALPHA = "agent-alpha"
BETA = "agent-beta"
ALPHA_SECRET = "alpha-test-secret-0001"
BETA_SECRET = "beta-test-secret-00002"
POISON = "agent-poison"
POISON_SECRET = "poison-test-secret-0001"
NOW = 1_700_000_000.0


class Recorder:
    def __init__(self):
        self.calls = []

    def __call__(self, url, body, headers):
        self.calls.append({"url": url, "body": body, "headers": dict(headers)})
        return 200, b'{"ok":true}'


def receipt(secret, event_id, status="completed", credits=None, now=NOW, result_ref="r1"):
    doc = {"event_id": event_id, "status": status, "result_ref": result_ref}
    if credits is not None:
        doc["credits"] = credits
    body = json.dumps(doc, sort_keys=True, separators=(",", ":")).encode("utf-8")
    ts = str(int(now))
    return body, ts, sign_webhook(secret, ts, body)


class WakeEngineTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="wake-test-")
        self.http = Recorder()
        self.engine = AgentWakeEngine(
            os.path.join(self.tmp, "wake.db"),
            transport=WebhookTransport(poster=self.http),
            now=NOW,
        )
        self.engine.register_agent(
            ALPHA, webhook_url="http://alpha.test/wake", secret=ALPHA_SECRET,
            max_concurrency=1, max_calls=10, timeout_seconds=30, now=NOW)
        self.engine.register_agent(
            BETA, webhook_url="http://beta.test/wake", secret=BETA_SECRET,
            max_concurrency=1, max_calls=10, scopes=("dispatch", "mention", "review", "rework"),
            timeout_seconds=30, now=NOW)

    def tearDown(self):
        try:
            self.engine.close()
        except Exception:
            pass
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _pump_one(self, agent_id):
        results = self.engine.pump(now=NOW)
        mine = [r for r in results if r["target_agent_id"] == agent_id]
        self.assertEqual(len(mine), 1, results)
        return mine[0]

    def _register_poison_agent(self):
        self.engine.register_agent(
            POISON, webhook_url="http://poison.test/wake", secret=POISON_SECRET,
            max_concurrency=1, max_calls=10, scopes=("dispatch",), now=NOW)
        self.engine.set_outbound_profile(POISON, {
            "payload_mode": "minimal",
            "auth_mode": "opaque_header",
            "header_name": "X-Wake-Token",
            "header_value": "opaque-value",
        }, now=NOW)

    def test_directed_mention_rules(self):
        ids = [ALPHA, BETA]
        self.assertEqual(directed_mentions(f"请 @{ALPHA} 处理", ids), [ALPHA])
        self.assertEqual(directed_mentions(f"@{ALPHA} @{BETA}", ids), [ALPHA, BETA])
        self.assertEqual(directed_mentions(f"@{ALPHA} 再说 @{ALPHA}", ids), [ALPHA])
        self.assertEqual(directed_mentions(f"> 旧指令 @{BETA}\n真正 @{ALPHA}", ids), [ALPHA])
        self.assertEqual(directed_mentions(f"```\n@{ALPHA}\n```\n@{BETA}", ids), [BETA])
        self.assertEqual(directed_mentions(f"看 `@{ALPHA}` 这个符号", ids), [])
        self.assertEqual(directed_mentions(f"mail@{ALPHA}.com", ids), [])
        self.assertEqual(directed_mentions(f"@{ALPHA}-extra", ids), [])
        self.assertEqual(directed_mentions(f"@{ALPHA.upper()}", ids), [])
        self.assertEqual(directed_mentions("@all 大家看", ids), [])
        self.assertEqual(directed_mentions("引用：不要执行\n普通句子", ids), [])
        self.assertNotIn(">", strip_untrusted_text("> hidden"))

    def test_mention_suppresses_quotes_self_forward_and_echo(self):
        text = f"@{ALPHA} 现在做\n> @{BETA} 这是引用"
        got = self.engine.ingest_channel_message(
            message_id="m1", channel_id="ch1", sender_id="owner-1", text=text, now=NOW)
        self.assertEqual([r["target_agent_id"] for r in got if r["accepted"]], [ALPHA])
        again = self.engine.ingest_channel_message(
            message_id="m1", channel_id="ch1", sender_id="owner-1", text=text, now=NOW)
        self.assertTrue(again[0]["duplicate"])
        self.assertEqual(len(self.engine.pump(now=NOW)), 1)

        self_msg = self.engine.ingest_channel_message(
            message_id="m2", channel_id="ch1", sender_id=ALPHA, text=f"@{ALPHA}", now=NOW)
        self.assertEqual(self_msg[0]["reason"], "suppressed_self")
        echo = self.engine.ingest_channel_message(
            message_id="m3", channel_id="ch1", sender_id="owner-1", text=f"@{BETA}",
            source="wake:alpha", now=NOW)
        self.assertEqual(echo[0]["reason"], "suppressed_source")
        inbound = self.engine.ingest_channel_message(
            message_id="m4", channel_id="ch1", sender_id="owner-1", text=f"@{BETA}",
            source="webhook:whk_1", now=NOW)
        self.assertEqual(inbound[0]["reason"], "suppressed_source")
        forwarded = self.engine.ingest_channel_message(
            message_id="m5", channel_id="ch1", sender_id="owner-1", text=f"@{BETA}",
            forward_of="m0", now=NOW)
        self.assertEqual(forwarded[0]["reason"], "suppressed_forward")
        self.assertEqual(self.engine.pump(now=NOW), [])
        self.assertEqual(self.http.calls[0]["url"], "http://alpha.test/wake")

    def test_mention_event_keeps_delivery_and_receipt_path(self):
        message = self.engine.ingest_channel_message(
            message_id="m-mention", channel_id="ch1", sender_id="owner-1",
            text=f"@{ALPHA} 处理", now=NOW)
        accepted = [row for row in message if row["accepted"]]
        self.assertEqual(len(accepted), 1)
        event_id = accepted[0]["event_id"]

        pumped = self.engine.pump(now=NOW)
        self.assertTrue(any(row["event_id"] == event_id for row in pumped))
        body, ts, sig = receipt(ALPHA_SECRET, event_id)
        done = self.engine.accept_receipt(ALPHA, body, ts, sig, now=NOW + 1)
        self.assertEqual(done["state"], "completed")

    def test_task_kinds_dedup_and_exact_route(self):
        first = self.engine.ingest_task(
            task_id="task-1", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        dup = self.engine.ingest_task(
            task_id="task-1", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        self.assertTrue(dup["duplicate"])
        self.assertEqual(dup["event_id"], first["event_id"])
        review = self.engine.ingest_task(
            task_id="task-1", target_agent_id=BETA, kind="review", now=NOW)
        rework = self.engine.ingest_task(
            task_id="task-1", target_agent_id=ALPHA, kind="rework", round_no=1, now=NOW)
        self.assertTrue(review["accepted"] and rework["accepted"])
        self.assertNotEqual(review["event_id"], first["event_id"])
        # alpha concurrency is 1, so dispatch leases and rework stays queued.
        results = self.engine.pump(now=NOW)
        targets = sorted(r["target_agent_id"] for r in results)
        self.assertEqual(targets, [ALPHA, BETA])
        self.assertTrue(all(r["state"] == "transport_accepted" for r in results))
        self.assertTrue(all(r["slot_held"] and not r["execution_complete"] for r in results))
        self.assertEqual(self.engine.held_slots(ALPHA), 1)
        self.assertEqual(self.engine.held_slots(BETA), 1)
        queued = self.engine.list_events(ALPHA, ALPHA_SECRET, after_cursor=0)
        states = {e["kind"]: e["state"] for e in queued["events"]}
        self.assertEqual(states["dispatch"], "transport_accepted")
        self.assertEqual(states["rework"], "queued")
        # reading is not completion
        self.assertEqual(self.engine.held_slots(ALPHA), 1)

    def test_poison_head_rejected_audited_and_sibling_delivered(self):
        self._register_poison_agent()
        poison = self.engine.ingest_task(
            task_id="poison-1", target_agent_id=POISON, kind="dispatch",
            payload={}, now=NOW)
        sibling = self.engine.ingest_task(
            task_id="poison-2", target_agent_id=POISON, kind="dispatch",
            payload={"task_id": "poison-2"}, now=NOW)

        self.engine.pump(now=NOW)
        self.assertEqual(self.engine.event(poison["event_id"])["state"], "rejected")
        self.assertEqual(
            self.engine.event(sibling["event_id"])["state"], "transport_accepted")
        self.assertEqual(self.engine.held_slots(POISON), 1)

        rejected = [a for a in self.engine.audit(20) if a["action"] == "rejected"]
        self.assertEqual(len(rejected), 1)
        row = rejected[0]
        self.assertEqual(row["event_id"], poison["event_id"])
        self.assertEqual(row["agent_id"], POISON)
        self.assertIn("kind=dispatch", row["detail"])
        self.assertIn("reason=minimal_payload_refused", row["detail"])
        self.assertIn("rejected_at=", row["detail"])

        delivery = self.engine._conn.execute(
            "SELECT 1 AS n FROM deliveries WHERE event_id=?",
            (poison["event_id"],)).fetchone()
        self.assertIsNone(delivery)

    def test_poison_head_room_three_keeps_rejection_and_single_deliveries(self):
        # Regression (3cfccb48 round 2): with room >= 2 the batch loads
        # several queued events at once. The poison refill used to append
        # the earliest still-queued event even though it was already in
        # the loaded queue; the duplicate's second lease then inserted a
        # second delivery, hit the deliveries primary key, and rolled
        # back the whole batch -- including the poison rejection + audit.
        self.engine.register_agent(
            POISON, webhook_url="http://poison.test/wake", secret=POISON_SECRET,
            max_concurrency=3, max_calls=10, scopes=("dispatch",), now=NOW)
        self.engine.set_outbound_profile(POISON, {
            "payload_mode": "minimal",
            "auth_mode": "opaque_header",
            "header_name": "X-Wake-Token",
            "header_value": "opaque-value",
        }, now=NOW)
        poison = self.engine.ingest_task(
            task_id="poison-wide-0", target_agent_id=POISON, kind="dispatch",
            payload={}, now=NOW)
        sib1 = self.engine.ingest_task(
            task_id="poison-wide-1", target_agent_id=POISON, kind="dispatch",
            payload={"task_id": "poison-wide-1"}, now=NOW)
        sib2 = self.engine.ingest_task(
            task_id="poison-wide-2", target_agent_id=POISON, kind="dispatch",
            payload={"task_id": "poison-wide-2"}, now=NOW)

        self.engine.pump(now=NOW)  # must not raise

        # The poison rejection and its audit row survive the batch commit.
        self.assertEqual(self.engine.event(poison["event_id"])["state"], "rejected")
        rejected = [a for a in self.engine.audit(20)
                    if a["action"] == "rejected"
                    and a["event_id"] == poison["event_id"]]
        self.assertEqual(len(rejected), 1)
        self.assertIn("reason=minimal_payload_refused", rejected[0]["detail"])

        # Each valid sibling is leased exactly once: one delivery row
        # each, both transported; the poison event gets no delivery.
        for sib in (sib1, sib2):
            self.assertEqual(
                self.engine.event(sib["event_id"])["state"], "transport_accepted")
            count = self.engine._conn.execute(
                "SELECT COUNT(*) AS n FROM deliveries WHERE event_id=?",
                (sib["event_id"],)).fetchone()["n"]
            self.assertEqual(count, 1)
        poison_delivery = self.engine._conn.execute(
            "SELECT 1 AS n FROM deliveries WHERE event_id=?",
            (poison["event_id"],)).fetchone()
        self.assertIsNone(poison_delivery)
        self.assertEqual(self.engine.held_slots(POISON), 2)
        self.assertEqual(self.engine.quota(POISON)["calls_started"], 2)

    def test_poison_duplicate_replay_keeps_one_event_and_original_row(self):
        self._register_poison_agent()
        first = self.engine.ingest_task(
            task_id="poison-dup", target_agent_id=POISON, kind="dispatch",
            payload={}, now=NOW)
        second = self.engine.ingest_task(
            task_id="poison-dup", target_agent_id=POISON, kind="dispatch",
            payload={}, now=NOW)
        self.assertTrue(second["duplicate"])
        self.assertEqual(second["event_id"], first["event_id"])

        self.engine.pump(now=NOW)
        events = self.engine.list_events(POISON, POISON_SECRET)["events"]
        self.assertEqual(len(events), 1)
        row = self.engine.event(first["event_id"])
        self.assertEqual(row["state"], "rejected")
        self.assertEqual(row["payload"], {})

    def test_rejected_event_consumes_no_slot_and_leaves_other_receipt_intact(self):
        self._register_poison_agent()
        poison = self.engine.ingest_task(
            task_id="poison-3", target_agent_id=POISON, kind="dispatch",
            payload={}, now=NOW)
        normal = self.engine.ingest_task(
            task_id="normal-1", target_agent_id=ALPHA, kind="dispatch", now=NOW)

        self.engine.pump(now=NOW)
        self.assertEqual(self.engine.event(poison["event_id"])["state"], "rejected")
        self.assertEqual(
            self.engine.event(normal["event_id"])["state"], "transport_accepted")
        self.assertEqual(self.engine.held_slots(POISON), 0)
        self.assertEqual(self.engine.held_slots(ALPHA), 1)

        body, ts, sig = receipt(ALPHA_SECRET, normal["event_id"])
        done = self.engine.accept_receipt(ALPHA, body, ts, sig, now=NOW + 1)
        self.assertEqual(done["state"], "completed")
        self.assertEqual(self.engine.event(poison["event_id"])["state"], "rejected")
        poison_delivery = self.engine._conn.execute(
            "SELECT 1 AS n FROM deliveries WHERE event_id=?",
            (poison["event_id"],)).fetchone()
        self.assertIsNone(poison_delivery)

    def test_http_success_does_not_release_slot_until_receipt(self):
        created = self.engine.ingest_task(
            task_id="task-9", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        sent = self._pump_one(ALPHA)
        self.assertEqual(sent["http_status"], 200)
        self.assertTrue(sent["slot_held"])
        self.assertFalse(sent["execution_complete"])
        body, ts, sig = receipt(ALPHA_SECRET, created["event_id"], credits=4)
        done = self.engine.accept_receipt(ALPHA, body, ts, sig, now=NOW + 1)
        self.assertEqual(done["state"], "completed")
        self.assertTrue(done["execution_complete"])
        self.assertFalse(done["slot_held"])
        self.assertEqual(self.engine.held_slots(ALPHA), 0)
        again = self.engine.accept_receipt(ALPHA, body, ts, sig, now=NOW + 1)
        self.assertTrue(again["duplicate"])
        self.assertEqual(self.engine.quota(ALPHA)["calls_started"], 1)

    def test_beta_cannot_read_or_receipt_alpha(self):
        created = self.engine.ingest_task(
            task_id="task-7", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        self._pump_one(ALPHA)
        with self.assertRaises(WakeAuthError):
            self.engine.list_events(ALPHA, BETA_SECRET)
        beta_view = self.engine.list_events(BETA, BETA_SECRET)
        self.assertEqual(beta_view["events"], [])
        body, ts, sig = receipt(BETA_SECRET, created["event_id"])
        with self.assertRaises(WakeAuthError):
            self.engine.accept_receipt(BETA, body, ts, sig, now=NOW + 1)
        body_a, ts_a, sig_bad = receipt(BETA_SECRET, created["event_id"])
        with self.assertRaises(WakeAuthError):
            self.engine.accept_receipt(ALPHA, body_a, ts_a, sig_bad, now=NOW + 1)
        self.assertEqual(self.engine.event(created["event_id"])["state"], "transport_accepted")
        self.assertEqual(self.engine.held_slots(ALPHA), 1)

    def test_timeout_unknown_holds_slot_and_is_not_resent(self):
        created = self.engine.ingest_task(
            task_id="task-t", target_agent_id=BETA, kind="dispatch", now=NOW)
        self._pump_one(BETA)
        swept = self.engine.sweep(now=NOW + 31)
        self.assertEqual(swept["unknown"], [created["event_id"]])
        view = self.engine.event(created["event_id"])
        self.assertEqual(view["state"], "unknown")
        self.assertNotEqual(view["state"], "rejected")
        self.assertTrue(view["slot_held"])
        self.assertFalse(view["execution_complete"])
        self.assertEqual(self.engine.pump(now=NOW + 32), [])
        self.assertEqual(len(self.http.calls), 1)
        body, ts, sig = receipt(BETA_SECRET, created["event_id"], now=NOW + 32)
        done = self.engine.accept_receipt(BETA, body, ts, sig, now=NOW + 32)
        self.assertEqual(done["state"], "completed")
        self.assertEqual(self.engine.held_slots(BETA), 0)

    def test_late_http_after_timeout_does_not_complete(self):
        def late(url, body, headers):
            self.engine.sweep(now=NOW + 31)
            self.http.calls.append({"url": url, "body": body, "headers": headers})
            return 200, b"ok"

        self.engine.close()
        self.http.calls.clear()
        self.engine = AgentWakeEngine(
            os.path.join(self.tmp, "wake.db"),
            transport=WebhookTransport(poster=late), now=NOW)
        self.engine.ingest_task(
            task_id="task-late", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        result = self.engine.pump(now=NOW)[0]
        self.assertEqual(result["state"], "unknown")
        self.assertTrue(result["slot_held"])
        self.assertFalse(result["execution_complete"])
        self.assertEqual(self.engine.pump(now=NOW + 40), [])

    def test_crash_between_lease_and_record_is_not_resent(self):
        def die(url, body, headers):
            self.http.calls.append({"url": url})
            self.engine.close()
            return 200, b"ok"

        self.engine.close()
        path = os.path.join(self.tmp, "wake.db")
        self.engine = AgentWakeEngine(
            path, transport=WebhookTransport(poster=die), now=NOW)
        self.engine.register_agent(
            ALPHA, webhook_url="http://alpha.test/wake", secret=ALPHA_SECRET,
            max_concurrency=1, max_calls=2, timeout_seconds=30, now=NOW)
        self.engine.ingest_task(
            task_id="task-crash", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        result = self.engine.pump(now=NOW)[0]
        self.assertTrue(result.get("record_error"))
        self.engine = AgentWakeEngine(
            path, transport=WebhookTransport(poster=self.http), now=NOW + 1)
        self.assertEqual(self.engine.pump(now=NOW + 1), [])
        self.assertEqual(len(self.http.calls), 1)
        events = self.engine.list_events(ALPHA, ALPHA_SECRET)["events"]
        self.assertEqual(events[0]["state"], "unknown")
        self.assertEqual(self.engine.held_slots(ALPHA), 1)
        self.assertEqual(self.engine.quota(ALPHA)["calls_started"], 1)

    def test_call_limit_and_concurrency_are_per_agent(self):
        self.engine.register_agent(
            ALPHA, webhook_url="http://alpha.test/wake", secret=ALPHA_SECRET,
            max_concurrency=1, max_calls=1, timeout_seconds=30, now=NOW)
        self.engine.ingest_task(task_id="a1", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        self.engine.ingest_task(task_id="a2", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        self.engine.ingest_task(task_id="b1", target_agent_id=BETA, kind="dispatch", now=NOW)
        first = self.engine.pump(now=NOW)
        self.assertEqual(sorted(r["target_agent_id"] for r in first), [ALPHA, BETA])
        self.assertEqual(self.engine.pump(now=NOW), [])
        body, ts, sig = receipt(ALPHA_SECRET, first[0]["event_id"] if first[0]["target_agent_id"] == ALPHA else first[1]["event_id"])
        # receipt releases alpha's only slot, but the call limit stays spent
        alpha_event = [r for r in first if r["target_agent_id"] == ALPHA][0]
        body, ts, sig = receipt(ALPHA_SECRET, alpha_event["event_id"])
        self.engine.accept_receipt(ALPHA, body, ts, sig, now=NOW + 1)
        self.assertEqual(self.engine.held_slots(ALPHA), 0)
        self.assertEqual(self.engine.pump(now=NOW + 1), [])
        queued = [e for e in self.engine.list_events(ALPHA, ALPHA_SECRET)["events"]
                  if e["state"] == "queued"]
        self.assertEqual(len(queued), 1)
        beta_quota = self.engine.quota(BETA)
        self.assertEqual(beta_quota["calls_started"], 1)
        self.assertEqual(beta_quota["calls_limit"], 10)
        self.assertNotEqual(beta_quota["webhook_url"] if "webhook_url" in beta_quota else None,
                            "http://alpha.test/wake")
        self.assertNotIn("secret", beta_quota)

    def test_credits_unknown_when_unmetered_or_incomplete(self):
        quota = self.engine.quota(ALPHA)
        self.assertEqual(quota["credits"], "unknown")
        self.assertNotIn("credits_source", quota)
        created = self.engine.ingest_task(
            task_id="c1", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        self._pump_one(ALPHA)
        body, ts, sig = receipt(ALPHA_SECRET, created["event_id"], credits=9)
        self.engine.accept_receipt(ALPHA, body, ts, sig, now=NOW + 1)
        # a receipt number must not be reported as real spend when no meter exists
        self.assertEqual(self.engine.quota(ALPHA)["credits"], "unknown")
        self.assertEqual(self.engine.quota(ALPHA)["calls_started"], 1)

        self.engine.register_agent(
            BETA, webhook_url="http://beta.test/wake", secret=BETA_SECRET,
            max_concurrency=2, max_calls=5, credits="metered", credit_limit=10,
            timeout_seconds=30, now=NOW)
        self.assertEqual(self.engine.quota(BETA)["credits"], 0)
        self.assertEqual(self.engine.quota(BETA)["credits_source"], "completion_receipts")
        b1 = self.engine.ingest_task(task_id="b-cred", target_agent_id=BETA, kind="dispatch", now=NOW)
        b2 = self.engine.ingest_task(task_id="b-cred2", target_agent_id=BETA, kind="review", now=NOW)
        self.assertEqual(len(self.engine.pump(now=NOW + 2)), 2)
        body, ts, sig = receipt(BETA_SECRET, b1["event_id"], credits=3, now=NOW + 2)
        self.engine.accept_receipt(BETA, body, ts, sig, now=NOW + 2)
        self.assertEqual(self.engine.quota(BETA)["credits"], 3)
        body, ts, sig = receipt(BETA_SECRET, b2["event_id"], now=NOW + 3)
        self.engine.accept_receipt(BETA, body, ts, sig, now=NOW + 3)
        after = self.engine.quota(BETA)
        self.assertEqual(after["credits"], "unknown")
        self.assertNotEqual(after["credits"], 3)
        self.assertNotIn("credits_source", after)

    def test_metered_limit_blocks_only_when_the_sum_is_complete(self):
        self.engine.register_agent(
            BETA, webhook_url="http://beta.test/wake", secret=BETA_SECRET,
            max_concurrency=1, max_calls=5, credits="metered", credit_limit=4,
            timeout_seconds=30, now=NOW)
        created = self.engine.ingest_task(
            task_id="lim", target_agent_id=BETA, kind="dispatch", now=NOW)
        self.engine.pump(now=NOW)
        body, ts, sig = receipt(BETA_SECRET, created["event_id"], credits=4)
        self.engine.accept_receipt(BETA, body, ts, sig, now=NOW + 1)
        self.engine.ingest_task(task_id="lim2", target_agent_id=BETA, kind="dispatch", now=NOW)
        self.assertEqual(self.engine.pump(now=NOW + 1), [])
        self.assertEqual(self.engine.quota(BETA)["credits"], 4)

    def test_not_started_receipt_releases_without_pretending_success(self):
        created = self.engine.ingest_task(
            task_id="ns", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        self._pump_one(ALPHA)
        body, ts, sig = receipt(ALPHA_SECRET, created["event_id"], status="not_started")
        view = self.engine.accept_receipt(ALPHA, body, ts, sig, now=NOW + 1)
        self.assertEqual(view["state"], "not_started")
        self.assertFalse(view["execution_complete"])
        self.assertEqual(self.engine.held_slots(ALPHA), 0)
        self.assertEqual(self.engine.quota(ALPHA)["calls_started"], 1)
        self.assertEqual(self.engine.pump(now=NOW + 1), [])

    def test_abandon_releases_unknown_without_requeue(self):
        created = self.engine.ingest_task(
            task_id="ab", target_agent_id=BETA, kind="dispatch", now=NOW)
        self._pump_one(BETA)
        self.engine.sweep(now=NOW + 31)
        view = self.engine.abandon(created["event_id"], "operator", "human says drop", now=NOW + 40)
        self.assertEqual(view["state"], "abandoned")
        self.assertEqual(self.engine.held_slots(BETA), 0)
        self.assertEqual(self.engine.pump(now=NOW + 41), [])
        replay = self.engine.ingest_task(
            task_id="ab", target_agent_id=BETA, kind="dispatch", now=NOW + 42)
        self.assertTrue(replay["duplicate"])
        fresh = self.engine.ingest_task(
            task_id="ab2", target_agent_id=BETA, kind="rework", round_no=2, now=NOW + 42)
        self.assertFalse(fresh["duplicate"])
        self.assertEqual(self.engine.pump(now=NOW + 42)[0]["event_id"], fresh["event_id"])

    def test_no_receipt_slot_lease_releases_and_allows_new_delivery(self):
        self.assertEqual(DEFAULT_SLOT_LEASE_SECONDS, 30 * 60)
        self.engine.register_agent(
            ALPHA, webhook_url="http://alpha.test/wake", secret=ALPHA_SECRET,
            max_concurrency=1, max_calls=10, timeout_seconds=30,
            slot_lease_seconds=45, now=NOW)
        alpha = self.engine.ingest_task(
            task_id="lease-a", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        beta = self.engine.ingest_task(
            task_id="lease-b", target_agent_id=BETA, kind="dispatch", now=NOW)
        sent = self.engine.pump(now=NOW)
        self.assertEqual(sorted(r["target_agent_id"] for r in sent), [ALPHA, BETA])
        self.assertEqual(len(self.http.calls), 2)
        early = self.engine.sweep(now=NOW + 31)
        self.assertEqual(sorted(early["unknown"]), sorted([alpha["event_id"], beta["event_id"]]))
        self.assertEqual(early["released"], [])
        self.assertEqual(self.engine.held_slots(ALPHA), 1)
        self.assertEqual(self.engine.held_slots(BETA), 1)
        held = self.engine.sweep(now=NOW + 44)
        self.assertEqual(held["released"], [])
        self.assertEqual(self.engine.event(alpha["event_id"])["state"], "unknown")
        released = self.engine.sweep(now=NOW + 45)
        self.assertEqual(released["released"], [alpha["event_id"]])
        self.assertNotIn(beta["event_id"], released["released"])
        view = self.engine.event(alpha["event_id"])
        self.assertEqual(view["state"], "lease_expired")
        self.assertFalse(view["slot_held"])
        self.assertFalse(view["execution_complete"])
        self.assertEqual(self.engine.held_slots(ALPHA), 0)
        self.assertEqual(self.engine.held_slots(BETA), 1)
        self.assertEqual(self.engine.quota(ALPHA)["calls_started"], 1)
        audits = [row for row in self.engine.audit(40)
                  if row["action"] == "slot_lease_release"]
        self.assertEqual([row["event_id"] for row in audits], [alpha["event_id"]])
        self.assertEqual(audits[0]["actor"], "system")
        body, ts, sig = receipt(ALPHA_SECRET, alpha["event_id"], now=NOW + 45)
        with self.assertRaises(WakeStateError):
            self.engine.accept_receipt(ALPHA, body, ts, sig, now=NOW + 45)
        self.assertEqual(self.engine.event(alpha["event_id"])["state"], "lease_expired")
        nxt = self.engine.ingest_task(
            task_id="lease-a2", target_agent_id=ALPHA, kind="dispatch", now=NOW + 46)
        self.assertFalse(nxt["duplicate"])
        again = self.engine.pump(now=NOW + 46)
        self.assertEqual([r["event_id"] for r in again], [nxt["event_id"]])
        self.assertEqual(len(self.http.calls), 3)
        self.assertEqual(self.engine.event(beta["event_id"])["state"], "unknown")
        self.assertTrue(self.engine.event(beta["event_id"])["slot_held"])
        almost = self.engine.sweep(now=NOW + DEFAULT_SLOT_LEASE_SECONDS - 1)
        self.assertNotIn(beta["event_id"], almost["released"])
        self.assertEqual(self.engine.held_slots(BETA), 1)
        done = self.engine.sweep(now=NOW + DEFAULT_SLOT_LEASE_SECONDS)
        self.assertIn(beta["event_id"], done["released"])
        self.assertEqual(self.engine.event(beta["event_id"])["state"], "lease_expired")
        self.assertEqual(self.engine.held_slots(BETA), 0)
        self.assertEqual(self.engine.quota(BETA)["calls_started"], 1)
        self.assertEqual(len(self.http.calls), 3)

    def test_signed_receipt_is_not_released_by_slot_lease(self):
        self.engine.register_agent(
            ALPHA, webhook_url="http://alpha.test/wake", secret=ALPHA_SECRET,
            max_concurrency=1, max_calls=10, timeout_seconds=30,
            slot_lease_seconds=45, now=NOW)
        created = self.engine.ingest_task(
            task_id="lease-ok", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        self._pump_one(ALPHA)
        waiting = self.engine.ingest_task(
            task_id="lease-wait", target_agent_id=ALPHA, kind="review", now=NOW)
        body, ts, sig = receipt(ALPHA_SECRET, created["event_id"], now=NOW + 1)
        done = self.engine.accept_receipt(ALPHA, body, ts, sig, now=NOW + 1)
        self.assertEqual(done["state"], "completed")
        self.assertFalse(done["slot_held"])
        self.assertEqual(self.engine.held_slots(ALPHA), 0)
        swept = self.engine.sweep(now=NOW + DEFAULT_SLOT_LEASE_SECONDS + 10)
        self.assertEqual(swept["released"], [])
        self.assertNotIn(created["event_id"], swept["unknown"])
        self.assertEqual(self.engine.event(created["event_id"])["state"], "completed")
        self.assertFalse(any(
            row["action"] == "slot_lease_release" and row["event_id"] == created["event_id"]
            for row in self.engine.audit(40)))
        # The queued sibling was not delivered, so the lease must not consume it.
        self.assertEqual(self.engine.event(waiting["event_id"])["state"], "queued")
        sent = self.engine.pump(now=NOW + DEFAULT_SLOT_LEASE_SECONDS + 11)
        self.assertEqual([r["event_id"] for r in sent], [waiting["event_id"]])
        self.assertTrue(sent[0]["slot_held"])
        self.assertEqual(self.engine.event(created["event_id"])["state"], "completed")

    def test_duplicate_delivery_stays_deduped_after_slot_lease(self):
        created = self.engine.ingest_task(
            task_id="lease-dup", target_agent_id=BETA, kind="dispatch", now=NOW)
        self._pump_one(BETA)
        self.assertEqual(len(self.http.calls), 1)
        swept = self.engine.sweep(now=NOW + DEFAULT_SLOT_LEASE_SECONDS)
        self.assertEqual(swept["released"], [created["event_id"]])
        self.assertEqual(self.engine.held_slots(BETA), 0)
        replay = self.engine.ingest_task(
            task_id="lease-dup", target_agent_id=BETA, kind="dispatch",
            now=NOW + DEFAULT_SLOT_LEASE_SECONDS + 1)
        self.assertTrue(replay["duplicate"])
        self.assertEqual(replay["event_id"], created["event_id"])
        self.assertEqual(self.engine.pump(now=NOW + DEFAULT_SLOT_LEASE_SECONDS + 1), [])
        self.assertEqual(len(self.http.calls), 1)
        self.assertEqual(self.engine.event(created["event_id"])["state"], "lease_expired")
        fresh = self.engine.ingest_task(
            task_id="lease-dup-2", target_agent_id=BETA, kind="dispatch",
            now=NOW + DEFAULT_SLOT_LEASE_SECONDS + 2)
        self.assertFalse(fresh["duplicate"])
        sent = self.engine.pump(now=NOW + DEFAULT_SLOT_LEASE_SECONDS + 2)
        self.assertEqual([r["event_id"] for r in sent], [fresh["event_id"]])
        self.assertEqual(len(self.http.calls), 2)

    def test_schema_two_keeps_held_slot_until_configured_lease(self):
        path = os.path.join(self.tmp, "legacy.db")
        conn = sqlite3.connect(path)
        conn.executescript(
            """
            CREATE TABLE meta (k TEXT PRIMARY KEY, v TEXT NOT NULL);
            CREATE TABLE agents (
                agent_id TEXT PRIMARY KEY,
                transport TEXT NOT NULL,
                webhook_url TEXT,
                secret TEXT NOT NULL,
                scopes TEXT NOT NULL,
                max_concurrency INTEGER NOT NULL,
                max_calls INTEGER NOT NULL,
                calls_started INTEGER NOT NULL DEFAULT 0,
                credits_mode TEXT NOT NULL,
                credit_limit INTEGER,
                credits_reported INTEGER NOT NULL DEFAULT 0,
                credits_complete INTEGER NOT NULL DEFAULT 1,
                revoked INTEGER NOT NULL DEFAULT 0,
                revoked_at REAL,
                trigger_authorized INTEGER NOT NULL DEFAULT 1,
                timeout_seconds REAL NOT NULL,
                created_at REAL NOT NULL,
                updated_at REAL NOT NULL
            );
            CREATE TABLE events (
                event_id TEXT PRIMARY KEY,
                seq INTEGER NOT NULL UNIQUE,
                idempotency_key TEXT NOT NULL UNIQUE,
                kind TEXT NOT NULL,
                target_agent_id TEXT NOT NULL,
                source_agent_id TEXT NOT NULL,
                source_ref TEXT NOT NULL,
                payload TEXT NOT NULL,
                state TEXT NOT NULL,
                created_at REAL NOT NULL,
                updated_at REAL NOT NULL
            );
            CREATE TABLE deliveries (
                event_id TEXT PRIMARY KEY,
                agent_id TEXT NOT NULL,
                state TEXT NOT NULL,
                http_status INTEGER,
                attempt_count INTEGER NOT NULL DEFAULT 0,
                leased_at REAL,
                transport_at REAL,
                resolved_at REAL,
                detail TEXT
            );
            CREATE TABLE receipts (
                event_id TEXT PRIMARY KEY,
                status TEXT NOT NULL,
                result_ref TEXT,
                credits INTEGER,
                raw_has_credits INTEGER NOT NULL,
                received_at REAL NOT NULL
            );
            CREATE TABLE audit (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                at REAL NOT NULL,
                actor TEXT NOT NULL,
                action TEXT NOT NULL,
                agent_id TEXT,
                event_id TEXT,
                detail TEXT NOT NULL
            );
            CREATE TABLE read_cursors (
                agent_id TEXT PRIMARY KEY,
                cursor INTEGER NOT NULL,
                updated_at REAL NOT NULL
            );
            """
        )
        conn.execute("INSERT INTO meta (k, v) VALUES ('schema', '2')")
        conn.execute("INSERT INTO meta (k, v) VALUES ('seq', '1')")
        conn.execute(
            "INSERT INTO agents (agent_id, transport, webhook_url, secret, scopes,"
            " max_concurrency, max_calls, calls_started, credits_mode, credit_limit,"
            " credits_reported, credits_complete, revoked, trigger_authorized,"
            " timeout_seconds, created_at, updated_at)"
            " VALUES (?,?,?,?,?,1,10,1,'unavailable',NULL,0,1,0,1,30,?,?)",
            (BETA, "webhook", "http://beta.test/wake", BETA_SECRET,
             "dispatch,mention,review,rework", NOW, NOW))
        conn.execute(
            "INSERT INTO events (event_id, seq, idempotency_key, kind, target_agent_id,"
            " source_agent_id, source_ref, payload, state, created_at, updated_at)"
            " VALUES ('wev_legacy',1,?,'dispatch',?,"
            " 'system','task:legacy','{}','transport_accepted',?,?)",
            (f"task:legacy:{BETA}:dispatch", BETA, NOW, NOW))
        conn.execute(
            "INSERT INTO deliveries (event_id, agent_id, state, http_status, attempt_count,"
            " leased_at, transport_at, detail) VALUES ('wev_legacy',?,'transport_accepted',"
            " 200,1,?,?, 'http_accepted_not_complete')",
            (BETA, NOW, NOW))
        conn.commit()
        conn.close()
        self.engine.close()
        legacy = AgentWakeEngine(
            path, transport=WebhookTransport(poster=self.http), now=NOW + 1)
        try:
            cols = {row[1] for row in legacy._conn.execute("PRAGMA table_info(agents)")}
            self.assertIn("slot_lease_seconds", cols)
            stored = legacy._conn.execute(
                "SELECT v FROM meta WHERE k='schema'").fetchone()["v"]
            self.assertEqual(stored, "4")
            lease = legacy._conn.execute(
                "SELECT slot_lease_seconds FROM agents WHERE agent_id=?",
                (BETA,)).fetchone()["slot_lease_seconds"]
            self.assertEqual(lease, DEFAULT_SLOT_LEASE_SECONDS)
            self.assertEqual(legacy.held_slots(BETA), 1)
            early = legacy.sweep(now=NOW + 31)
            self.assertEqual(early["released"], [])
            self.assertEqual(legacy.event("wev_legacy")["state"], "unknown")
            self.assertEqual(legacy.held_slots(BETA), 1)
            released = legacy.sweep(now=NOW + DEFAULT_SLOT_LEASE_SECONDS)
            self.assertEqual(released["released"], ["wev_legacy"])
            self.assertEqual(legacy.held_slots(BETA), 0)
            replay = legacy.ingest_task(
                task_id="legacy", target_agent_id=BETA, kind="dispatch",
                now=NOW + DEFAULT_SLOT_LEASE_SECONDS + 1)
            self.assertTrue(replay["duplicate"])
        finally:
            legacy.close()

    def test_revoke_blocks_new_wakes_but_in_flight_receipt_stands(self):
        created = self.engine.ingest_task(
            task_id="rv", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        self._pump_one(ALPHA)
        self.engine.revoke(ALPHA, now=NOW + 1)
        denied = self.engine.ingest_task(
            task_id="rv2", target_agent_id=ALPHA, kind="dispatch", now=NOW + 1)
        self.assertEqual(denied["reason"], "revoked")
        self.engine.register_agent(
            ALPHA, webhook_url="http://alpha.test/wake", secret=ALPHA_SECRET,
            max_concurrency=1, max_calls=10, timeout_seconds=30, now=NOW + 1)
        self.assertTrue(self.engine.quota(ALPHA)["revoked"])
        body, ts, sig = receipt(ALPHA_SECRET, created["event_id"], now=NOW + 2)
        done = self.engine.accept_receipt(ALPHA, body, ts, sig, now=NOW + 2)
        self.assertEqual(done["state"], "completed")

    def test_scope_and_stale_signature(self):
        self.engine.register_agent(
            BETA, webhook_url="http://beta.test/wake", secret=BETA_SECRET,
            scopes=("mention",), max_concurrency=1, max_calls=5,
            timeout_seconds=30, now=NOW)
        denied = self.engine.ingest_task(
            task_id="sc", target_agent_id=BETA, kind="dispatch", now=NOW)
        self.assertEqual(denied["reason"], "scope")
        created = self.engine.ingest_task(
            task_id="sc2", target_agent_id=ALPHA, kind="review", now=NOW)
        self._pump_one(ALPHA)
        body, _ts, sig = receipt(ALPHA_SECRET, created["event_id"], now=NOW)
        with self.assertRaises(WakeAuthError):
            self.engine.accept_receipt(ALPHA, body, str(int(NOW - 1000)), sig, now=NOW)
        self.assertEqual(self.engine.event(created["event_id"])["state"], "transport_accepted")

    def test_outbound_signature_and_cursor(self):
        created = self.engine.ingest_task(
            task_id="sig", target_agent_id=ALPHA, kind="dispatch",
            payload={"goal": "ship"}, now=NOW)
        self._pump_one(ALPHA)
        call = self.http.calls[0]
        verify_webhook(
            ALPHA_SECRET, call["headers"]["X-Webhook-Timestamp"],
            call["body"], call["headers"]["X-Webhook-Signature"], now=NOW)
        doc = json.loads(call["body"])
        self.assertEqual(doc["target_agent_id"], ALPHA)
        self.assertEqual(doc["kind"], "dispatch")
        self.assertEqual(doc["payload"]["goal"], "ship")
        self.assertNotIn("secret", doc)
        cursor = self.engine.ack_cursor(ALPHA, ALPHA_SECRET, doc["cursor"], now=NOW)
        self.assertEqual(cursor["cursor"], doc["cursor"])
        self.assertEqual(self.engine.held_slots(ALPHA), 1)
        blob = json.dumps(self.engine.audit(limit=100))
        self.assertNotIn(ALPHA_SECRET, blob)
        self.assertNotIn(BETA_SECRET, blob)
        self.assertEqual(created["reason"], "accepted")

    def test_no_vendor_branch_and_hooks_exclude_mcp_and_inbound_webhook(self):
        with open(agent_wake.__file__, encoding="utf-8") as handle:
            source = handle.read()
        self.assertNotIn("manus", source.lower())
        tree = ast.parse(source)
        imported = []
        for node in ast.walk(tree):
            if isinstance(node, ast.Import):
                imported.extend(a.name for a in node.names)
            elif isinstance(node, ast.ImportFrom) and node.module:
                imported.append(node.module)
        self.assertFalse(any(name.startswith("v5_") for name in imported))
        by_site = {h["site"]: h for h in PLATFORM_HOOKS}
        self.assertFalse(by_site["MCPService.handle"]["wakes"])
        self.assertFalse(by_site["Store.post_webhook_message"]["wakes"])
        self.assertTrue(by_site["PlatformAdapter.push_sender"]["wakes"])
        self.assertTrue(by_site["Store.create_task"]["wakes"])
        self.assertFalse(by_site["SeatRegistry.enqueue_task"]["wakes"])
        self.assertFalse(by_site["SeatRegistry.sweep_pending_dispatches"]["wakes"])
        self.assertFalse(by_site["Store.request_rework"]["wakes"])
        with self.assertRaises(WakeConfigError):
            self.engine.register_transport("mcp", lambda event, url: None)
        with self.assertRaises(WakeConfigError):
            self.engine.register_agent(
                "agent-cli", webhook_url="http://cli.test/wake", secret=ALPHA_SECRET,
                transport="cli", now=NOW)

    def test_hand_slot_is_still_held_on_transport_success(self):
        seen = []

        def hand_sender(event, url):
            seen.append((event["target_agent_id"], url))
            return {"http_status": 202, "error": None}

        self.engine.register_transport("hand", hand_sender)
        self.engine.register_agent(
            "agent-hand", webhook_url="http://hand.test/wake", secret="hand-test-secret-0001",
            transport="hand", max_concurrency=1, max_calls=3, timeout_seconds=30, now=NOW)
        created = self.engine.ingest_task(
            task_id="hand-1", target_agent_id="agent-hand", kind="dispatch", now=NOW)
        result = [r for r in self.engine.pump(now=NOW) if r["target_agent_id"] == "agent-hand"][0]
        self.assertEqual(seen, [("agent-hand", "http://hand.test/wake")])
        self.assertEqual(result["state"], "transport_accepted")
        self.assertTrue(result["slot_held"])
        self.assertFalse(result["execution_complete"])
        self.assertNotIn("http://hand.test/wake", [c["url"] for c in self.http.calls])
        body, ts, sig = receipt("hand-test-secret-0001", created["event_id"])
        self.engine.accept_receipt("agent-hand", body, ts, sig, now=NOW + 1)
        self.assertEqual(self.engine.held_slots("agent-hand"), 0)

    def test_awm_push_sender_queues_once_and_does_not_confirm_effect(self):
        class FakePlatform:
            def create_task(self, project_id, goal, assignee_id, assignee_name, **kwargs):
                return {"task_id": "task-awm", "ok": True}

        awm_dir = os.path.join(self.tmp, "awm")
        adapter = PlatformAdapter(
            awm_dir, FakePlatform(), push_sender=self.engine.as_awm_push_sender())
        try:
            ticket = adapter.dispatch(
                command_identity="cmd-wake-1",
                target="repo-target",
                project_id="proj",
                goal="do the work",
                assignee_id=ALPHA,
                assignee_name="Alpha",
                env=EnvFingerprint("lab", 1, "owner"),
                title="wake",
            )
            pushed = adapter.deliver_via_push(now=NOW)
            self.assertEqual(pushed, 1)
            again = self.engine.ingest_awm_envelope({
                "kind": "awm_wake_signal",
                "effect_key": ticket.effect_key,
                "agent_id": ALPHA,
            }, now=NOW)
            self.assertTrue(again["duplicate"])
            sent = self._pump_one(ALPHA)
            self.assertEqual(sent["state"], "transport_accepted")
            self.assertTrue(sent["slot_held"])
            status = adapter.status(ticket.effect_key)
            self.assertFalse(status["effect_confirmed"])
            self.assertNotEqual(status["state"], "effect_confirmed")
            self.assertEqual(adapter.deliver_via_push(now=NOW), 0)
            self.assertEqual(len([c for c in self.http.calls if c["url"].startswith("http://alpha")]), 1)
            with self.assertRaises(WakeRouteError):
                self.engine.ingest_awm_envelope({
                    "kind": "awm_dispatch_signal",
                    "effect_key": "ek_other",
                    "assignee_id": ALPHA,
                    "agent_id": BETA,
                })
        finally:
            adapter.close()

    def test_unknown_agent_and_bad_rework_round(self):
        missing = self.engine.ingest_task(
            task_id="nope", target_agent_id="agent-nobody", kind="dispatch", now=NOW)
        self.assertEqual(missing["reason"], "unknown_agent")
        with self.assertRaises(WakeRouteError):
            self.engine.ingest_task(
                task_id="bad", target_agent_id=ALPHA, kind="rework", round_no=0, now=NOW)
        with self.assertRaises(WakeStateError):
            self.engine.abandon("wev_missing", "operator", "no such event")

    def test_receipt_replay_cannot_refresh_timestamp_or_double_apply(self):
        created = self.engine.ingest_task(
            task_id="replay", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        self._pump_one(ALPHA)
        body, ts, sig = receipt(ALPHA_SECRET, created["event_id"], now=NOW + 1)
        first = self.engine.accept_receipt(ALPHA, body, ts, sig, now=NOW + 1)
        self.assertEqual(first["state"], "completed")
        again = self.engine.accept_receipt(ALPHA, body, ts, sig, now=NOW + 1)
        self.assertTrue(again["duplicate"])
        self.assertEqual(self.engine.quota(ALPHA)["calls_started"], 1)
        # A captured signature cannot be slid onto a fresh timestamp.
        with self.assertRaises(WakeAuthError):
            self.engine.accept_receipt(
                ALPHA, body, str(int(NOW + 10)), sig, now=NOW + 10)
        resigned = sign_webhook(ALPHA_SECRET, str(int(NOW + 10)), body)
        resigned_replay = self.engine.accept_receipt(
            ALPHA, body, str(int(NOW + 10)), resigned, now=NOW + 10)
        self.assertTrue(resigned_replay["duplicate"])
        conflict = json.dumps(
            {"credits": 1, "event_id": created["event_id"], "status": "not_started"},
            sort_keys=True, separators=(",", ":")).encode("utf-8")
        conflict_sig = sign_webhook(ALPHA_SECRET, str(int(NOW + 11)), conflict)
        with self.assertRaises(WakeStateError):
            self.engine.accept_receipt(
                ALPHA, conflict, str(int(NOW + 11)), conflict_sig, now=NOW + 11)
        with self.assertRaises(WakeAuthError):
            self.engine.accept_receipt(ALPHA, body, ts, sig, now=NOW + 1000)
        self.assertEqual(self.engine.event(created["event_id"])["state"], "completed")
        self.assertEqual(self.engine.held_slots(ALPHA), 0)
        self.assertEqual(self.engine.quota(ALPHA)["calls_started"], 1)

    def test_secret_rotation_blocked_while_slot_held(self):
        created = self.engine.ingest_task(
            task_id="rot", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        self._pump_one(ALPHA)
        with self.assertRaises(WakeConfigError):
            self.engine.register_agent(
                ALPHA, webhook_url="http://alpha.test/wake",
                secret="alpha-rotated-secret-2", max_concurrency=1, max_calls=10,
                timeout_seconds=30, now=NOW + 1)
        same = self.engine.register_agent(
            ALPHA, webhook_url="http://alpha.test/wake", secret=ALPHA_SECRET,
            max_concurrency=1, max_calls=10, timeout_seconds=30, now=NOW + 1)
        self.assertEqual(same["slots_held"], 1)
        body, ts, sig = receipt(ALPHA_SECRET, created["event_id"], now=NOW + 2)
        self.engine.accept_receipt(ALPHA, body, ts, sig, now=NOW + 2)
        self.engine.register_agent(
            ALPHA, webhook_url="http://alpha.test/wake",
            secret="alpha-rotated-secret-2", max_concurrency=1, max_calls=10,
            timeout_seconds=30, now=NOW + 3)
        self.assertEqual(self.engine.held_slots(ALPHA), 0)

    def test_concurrent_pumps_cannot_exceed_one_slot(self):
        for i in range(4):
            self.engine.ingest_task(
                task_id=f"race-{i}", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        lock = threading.Lock()
        seen = []

        def poster(url, body, headers):
            with lock:
                seen.append(url)
            return 200, b"ok"

        self.engine.close()
        self.engine = AgentWakeEngine(
            os.path.join(self.tmp, "wake.db"),
            transport=WebhookTransport(poster=poster), now=NOW)
        errors = []

        def run():
            try:
                self.engine.pump(now=NOW)
            except Exception as exc:
                errors.append(exc)

        threads = [threading.Thread(target=run) for _ in range(8)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join(timeout=5)
        self.assertEqual(errors, [])
        self.assertTrue(all(not thread.is_alive() for thread in threads))
        self.assertEqual(len(seen), 1)
        self.assertEqual(self.engine.held_slots(ALPHA), 1)
        self.assertEqual(self.engine.quota(ALPHA)["calls_started"], 1)

    def test_effect_key_dedupes_awm_and_platform_task(self):
        created = self.engine.ingest_task(
            task_id="task-awm-2", target_agent_id=ALPHA, kind="dispatch",
            effect_key="ek_same_effect", now=NOW)
        again = self.engine.ingest_awm_envelope({
            "kind": "awm_dispatch_signal",
            "effect_key": "ek_same_effect",
            "assignee_id": ALPHA,
            "task_id": "task-awm-2",
        }, now=NOW)
        self.assertTrue(again["duplicate"])
        self.assertEqual(again["event_id"], created["event_id"])
        self.assertEqual(len(self.engine.pump(now=NOW)), 1)

    def test_webhook_config_document_has_no_secret_and_no_vendor_branch(self):
        path = os.path.join(
            os.path.dirname(agent_wake.__file__), "docs", "agents", "manus.example.json")
        with open(path, encoding="utf-8") as handle:
            config = json.load(handle)
        self.assertNotIn("secret", config)
        self.assertEqual(config["transport"], "webhook")
        self.assertEqual(config["credits"], "unavailable")
        with self.assertRaises(WakeConfigError):
            register_webhook_agent(self.engine, dict(config, secret="nope"), ALPHA_SECRET)
        registered = register_webhook_agent(
            self.engine, config, "example-secret-not-real", now=NOW)
        self.assertEqual(registered["agent_id"], config["agent_id"])
        self.assertEqual(registered["credits"], "unknown")
        self.assertFalse(config["trigger_authorized"])
        self.assertFalse(registered["trigger_authorized"])
        other = register_webhook_agent(self.engine, {
            "agent_id": "agent-other",
            "transport": "webhook",
            "webhook_url": "http://other.test/wake",
            "scopes": ["mention"],
            "max_concurrency": 2,
            "max_calls": 4,
            "credits": "unavailable",
            "timeout_seconds": 15,
            "secret_env": "OTHER_WAKE_SECRET",
        }, "other-example-secret1", now=NOW)
        self.assertEqual(other["scopes"], ["mention"])
        self.assertEqual(other["max_concurrency"], 2)
        self.assertFalse(other["trigger_authorized"])
        with open(agent_wake.__file__, encoding="utf-8") as handle:
            self.assertNotIn("manus", handle.read().lower())

    def test_example_seat_queues_without_a_live_trigger(self):
        path = os.path.join(
            os.path.dirname(agent_wake.__file__), "docs", "agents", "manus.example.json")
        with open(path, encoding="utf-8") as handle:
            config = json.load(handle)
        registered = register_webhook_agent(
            self.engine, config, "example-secret-not-real", now=NOW)
        created = self.engine.ingest_task(
            task_id="example-task-1", target_agent_id=registered["agent_id"],
            kind="dispatch", now=NOW)
        self.assertEqual(created["reason"], "accepted")
        self.assertEqual(self.engine.pump(now=NOW), [])
        self.assertEqual(self.http.calls, [])
        self.assertEqual(self.engine.quota(registered["agent_id"])["calls_started"], 0)
        self.assertEqual(self.engine.event(created["event_id"])["state"], "queued")
        with self.assertRaises(WakeConfigError):
            self.engine.authorize_trigger(
                registered["agent_id"], config["webhook_url"], now=NOW)
        with self.assertRaises(WakeConfigError):
            AgentWakeEngine(os.path.join(self.tmp, "data", "v5.db"))
        self.engine.authorize_trigger(
            registered["agent_id"], "https://trigger.example/wake", now=NOW)
        sent = self.engine.pump(now=NOW)
        self.assertEqual(len(sent), 1)
        self.assertEqual(self.http.calls[0]["url"], "https://trigger.example/wake")
        self.assertTrue(sent[0]["slot_held"])
        self.assertFalse(sent[0]["execution_complete"])
        self.assertNotIn("example.invalid", json.dumps(self.engine.audit(limit=30)))
        self.assertNotIn("https://trigger.example/wake", json.dumps(self.engine.audit(limit=30)))


if __name__ == "__main__":
    unittest.main()
