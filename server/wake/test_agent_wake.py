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
        # alpha concurrency is 1, so one pump leases the dispatch only;
        # the rework stays queued for the next round. The slot is
        # delivery-only: once the POST is recorded the event is pending
        # and the slot is free.
        results = self.engine.pump(now=NOW)
        targets = sorted(r["target_agent_id"] for r in results)
        self.assertEqual(targets, [ALPHA, BETA])
        self.assertTrue(all(r["state"] == "pending" for r in results))
        self.assertTrue(all(not r["slot_held"] and not r["execution_complete"] for r in results))
        self.assertEqual(self.engine.held_slots(ALPHA), 0)
        self.assertEqual(self.engine.held_slots(BETA), 0)
        queued = self.engine.list_events(ALPHA, ALPHA_SECRET, after_cursor=0)
        states = {e["kind"]: e["state"] for e in queued["events"]}
        self.assertEqual(states["dispatch"], "pending")
        self.assertEqual(states["rework"], "queued")
        # The freed slot lets the next pump deliver the rework.
        second = self.engine.pump(now=NOW + 1)
        self.assertEqual([r["event_id"] for r in second], [rework["event_id"]])
        self.assertEqual(second[0]["state"], "pending")
        self.assertFalse(second[0]["slot_held"])

    def test_http_success_releases_slot_receipt_completes(self):
        created = self.engine.ingest_task(
            task_id="task-9", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        sent = self._pump_one(ALPHA)
        self.assertEqual(sent["http_status"], 200)
        # Delivery-only slot: the POST is done, so the slot is free
        # already; the event waits in pending for a receipt.
        self.assertEqual(sent["state"], "pending")
        self.assertFalse(sent["slot_held"])
        self.assertFalse(sent["execution_complete"])
        self.assertEqual(self.engine.held_slots(ALPHA), 0)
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
        self.assertEqual(self.engine.event(created["event_id"])["state"], "pending")
        self.assertEqual(self.engine.held_slots(ALPHA), 0)

    def test_pending_before_timeout_is_not_resent(self):
        created = self.engine.ingest_task(
            task_id="task-t", target_agent_id=BETA, kind="dispatch", now=NOW)
        self._pump_one(BETA)
        # Transport is done, slot free, event pending. A sweep well
        # before the 150s pending timeout changes nothing and resends
        # nothing: a 2xx is not a stall yet.
        swept = self.engine.sweep(now=NOW + 31)
        self.assertEqual(swept["pending_timed_out"], [])
        self.assertEqual(swept["resent"], [])
        view = self.engine.event(created["event_id"])
        self.assertEqual(view["state"], "pending")
        self.assertFalse(view["slot_held"])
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
        # The sweep during the POST moved the leased row to pending
        # (transport timeout; slot released). The late 200 is ignored
        # and the state is kept.
        self.assertEqual(result["state"], "pending")
        self.assertFalse(result["slot_held"])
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
        # Crash recovery still marks the interrupted POST unknown and
        # never resends it. The slot is delivery-only, so the unknown
        # row holds no slot (it drains through lease expiry).
        self.assertEqual(events[0]["state"], "unknown")
        self.assertEqual(self.engine.held_slots(ALPHA), 0)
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

    def test_no_receipt_pending_timeout_resends_then_abandons(self):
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
        # The slot is delivery-only: both events are pending and hold
        # nothing, long before any lease would have expired.
        self.assertEqual(self.engine.held_slots(ALPHA), 0)
        self.assertEqual(self.engine.held_slots(BETA), 0)
        self.assertEqual(self.engine.event(alpha["event_id"])["state"], "pending")
        self.assertEqual(self.engine.event(beta["event_id"])["state"], "pending")
        early = self.engine.sweep(now=NOW + 31)
        self.assertEqual(early["pending_timed_out"], [])
        self.assertEqual(early["resent"], [])
        self.assertEqual(early["released"], [])
        held = self.engine.sweep(now=NOW + 44)
        self.assertEqual(held["pending_timed_out"], [])
        self.assertEqual(held["released"], [])
        # 150s with no receipt: both are auto-abandoned and re-sent as
        # attempt 1. The old events stay deduped by their original key.
        first = self.engine.sweep(now=NOW + 150)
        self.assertEqual(sorted(first["pending_timed_out"]),
                         sorted([alpha["event_id"], beta["event_id"]]))
        self.assertEqual(sorted(first["resent"]),
                         sorted([alpha["event_id"], beta["event_id"]]))
        self.assertEqual(self.engine.event(alpha["event_id"])["state"], "abandoned")
        self.assertEqual(self.engine.event(beta["event_id"])["state"], "abandoned")
        again = self.engine.pump(now=NOW + 150)
        self.assertEqual(len(again), 2)
        self.assertEqual(len(self.http.calls), 4)
        # Attempt 1 waits 300s, attempt 2 waits 600s, attempt 3 waits
        # 1200s and is then abandoned at the cap without resend.
        second = self.engine.sweep(now=NOW + 150 + 300)
        self.assertEqual(len(second["resent"]), 2)
        self.assertEqual(len(self.engine.pump(now=NOW + 150 + 300)), 2)
        self.assertEqual(len(self.http.calls), 6)
        third = self.engine.sweep(now=NOW + 150 + 300 + 600)
        self.assertEqual(len(third["resent"]), 2)
        self.assertEqual(len(self.engine.pump(now=NOW + 150 + 300 + 600)), 2)
        self.assertEqual(len(self.http.calls), 8)
        capped = self.engine.sweep(now=NOW + 150 + 300 + 600 + 1200)
        self.assertEqual(capped["resent"], [])
        self.assertEqual(len(capped["abandoned"]), 2)
        self.assertEqual(self.engine.pump(now=NOW + 150 + 300 + 600 + 1200), [])
        self.assertEqual(len(self.http.calls), 8)
        # A receipt for an abandoned wake is refused, not resurrected.
        body, ts, sig = receipt(ALPHA_SECRET, alpha["event_id"], now=NOW + 2250)
        with self.assertRaises(WakeStateError):
            self.engine.accept_receipt(ALPHA, body, ts, sig, now=NOW + 2250)
        # The original key still dedupes: no second event, no new POST.
        replay = self.engine.ingest_task(
            task_id="lease-a", target_agent_id=ALPHA, kind="dispatch",
            now=NOW + 2251)
        self.assertTrue(replay["duplicate"])
        self.assertEqual(replay["event_id"], alpha["event_id"])
        self.assertEqual(self.engine.pump(now=NOW + 2251), [])
        self.assertEqual(len(self.http.calls), 8)
        # A fresh task still wakes.
        nxt = self.engine.ingest_task(
            task_id="lease-a2", target_agent_id=ALPHA, kind="dispatch", now=NOW + 2252)
        self.assertFalse(nxt["duplicate"])
        sent2 = self.engine.pump(now=NOW + 2252)
        self.assertEqual([r["event_id"] for r in sent2], [nxt["event_id"]])
        self.assertEqual(len(self.http.calls), 9)
        audits = [row for row in self.engine.audit(100)
                  if row["action"] == "pending_timeout_abandon"]
        self.assertTrue(any(row["event_id"] == alpha["event_id"] for row in audits))
        self.assertEqual(self.engine.quota(ALPHA)["calls_started"], 5)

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
        self.assertNotIn(created["event_id"], swept["pending_timed_out"])
        self.assertEqual(self.engine.event(created["event_id"])["state"], "completed")
        self.assertFalse(any(
            row["action"] == "slot_lease_release" and row["event_id"] == created["event_id"]
            for row in self.engine.audit(40)))
        # The queued sibling was not delivered, so the lease must not consume it.
        self.assertEqual(self.engine.event(waiting["event_id"])["state"], "queued")
        sent = self.engine.pump(now=NOW + DEFAULT_SLOT_LEASE_SECONDS + 11)
        self.assertEqual([r["event_id"] for r in sent], [waiting["event_id"]])
        # Delivery-only slot: the sibling's POST also frees its slot at once.
        self.assertFalse(sent[0]["slot_held"])
        self.assertEqual(self.engine.event(created["event_id"])["state"], "completed")

    def test_duplicate_delivery_stays_deduped_after_pending_timeout(self):
        created = self.engine.ingest_task(
            task_id="lease-dup", target_agent_id=BETA, kind="dispatch", now=NOW)
        self._pump_one(BETA)
        self.assertEqual(len(self.http.calls), 1)
        # Pending timeout resends as a fresh attempt; the original key
        # still dedupes and the original event is abandoned, not lost.
        swept = self.engine.sweep(now=NOW + 150)
        self.assertEqual(swept["resent"], [created["event_id"]])
        self.assertEqual(self.engine.event(created["event_id"])["state"], "abandoned")
        self.assertEqual(self.engine.held_slots(BETA), 0)
        replay = self.engine.ingest_task(
            task_id="lease-dup", target_agent_id=BETA, kind="dispatch",
            now=NOW + 151)
        self.assertTrue(replay["duplicate"])
        self.assertEqual(replay["event_id"], created["event_id"])
        sent = self.engine.pump(now=NOW + 151)
        self.assertEqual(len(sent), 1)
        self.assertNotEqual(sent[0]["event_id"], created["event_id"])
        self.assertEqual(len(self.http.calls), 2)
        fresh = self.engine.ingest_task(
            task_id="lease-dup-2", target_agent_id=BETA, kind="dispatch",
            now=NOW + 152)
        self.assertFalse(fresh["duplicate"])
        sent2 = self.engine.pump(now=NOW + 152)
        self.assertEqual([r["event_id"] for r in sent2], [fresh["event_id"]])
        self.assertEqual(len(self.http.calls), 3)

    def test_schema_two_migrates_legacy_row_to_pending_then_abandon(self):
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
            self.assertEqual(stored, str(agent_wake.SCHEMA))
            lease = legacy._conn.execute(
                "SELECT slot_lease_seconds FROM agents WHERE agent_id=?",
                (BETA,)).fetchone()["slot_lease_seconds"]
            self.assertEqual(lease, DEFAULT_SLOT_LEASE_SECONDS)
            # A legacy transport_accepted row holds no slot under the
            # delivery-only rule; it drains through the transport
            # timeout into pending, then the pending timeout abandons
            # it (no task_id in its payload, so no resend).
            self.assertEqual(legacy.held_slots(BETA), 0)
            early = legacy.sweep(now=NOW + 31)
            self.assertEqual(early["released"], [])
            self.assertEqual(legacy.event("wev_legacy")["state"], "pending")
            self.assertEqual(legacy.held_slots(BETA), 0)
            done = legacy.sweep(now=NOW + DEFAULT_SLOT_LEASE_SECONDS)
            self.assertEqual(done["abandoned"], ["wev_legacy"])
            self.assertEqual(done["resent"], [])
            self.assertEqual(legacy.event("wev_legacy")["state"], "abandoned")
            self.assertEqual(legacy.held_slots(BETA), 0)
            replay = legacy.ingest_task(
                task_id="legacy", target_agent_id=BETA, kind="dispatch",
                now=NOW + DEFAULT_SLOT_LEASE_SECONDS + 1)
            self.assertTrue(replay["duplicate"])
        finally:
            legacy.close()

    def test_schema_three_migrates_keeps_pending_and_leased_rows(self):
        """3->current migration is purely additive.

        A schema-3 DB holding a pending and a leased wake upgrades to
        the current SCHEMA with both rows intact; the claim_resolutions
        table appears empty. (Claude review 2026-12-08.) Note the
        leased row is opened as 'unknown', not 'leased': the engine's
        crash recovery converts a mid-HTTP leased delivery to unknown
        on open, by design (unknown rows are never resent).
        """
        import agent_wake as _aw
        path = os.path.join(self.tmp, "v3.db")
        conn = sqlite3.connect(path)
        conn.executescript(_aw._SCHEMA)
        conn.execute("DROP TABLE claim_resolutions")
        conn.execute("UPDATE meta SET v='3' WHERE k='schema'")
        conn.execute(
            "INSERT INTO agents (agent_id, transport, webhook_url, secret, scopes,"
            " max_concurrency, max_calls, calls_started, credits_mode, credit_limit,"
            " credits_reported, credits_complete, revoked, trigger_authorized,"
            " timeout_seconds, created_at, updated_at)"
            " VALUES (?,?,?,?,?,1,10,0,'unavailable',NULL,0,1,0,1,30,?,?)",
            (BETA, "webhook", "http://beta.test/wake", BETA_SECRET,
             "dispatch,mention,review,rework", NOW, NOW))
        for event_id, state in (("wev_pend", "pending"),
                                ("wev_leased", "leased")):
            conn.execute(
                "INSERT INTO events (event_id, seq, idempotency_key, kind,"
                " target_agent_id, source_agent_id, source_ref, payload, state,"
                " created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                (event_id, 1 if event_id == "wev_pend" else 2,
                 "task:%s:%s:dispatch" % (event_id, BETA), "dispatch", BETA,
                 "system", "task:%s" % event_id,
                 json.dumps({"task_id": event_id}), state, NOW, NOW))
            conn.execute(
                "INSERT INTO deliveries (event_id, agent_id, state, http_status,"
                " attempt_count, leased_at, transport_at, detail)"
                " VALUES (?,?,?,202,1,?,?,?)",
                (event_id, BETA, state, NOW, NOW, "http_accepted_not_complete"))
        conn.commit()
        conn.close()
        upgraded = AgentWakeEngine(
            path, transport=WebhookTransport(poster=self.http), now=NOW + 1)
        try:
            stored = upgraded._conn.execute(
                "SELECT v FROM meta WHERE k='schema'").fetchone()["v"]
            self.assertEqual(stored, str(_aw.SCHEMA))
            tables = {r[0] for r in upgraded._conn.execute(
                "SELECT name FROM sqlite_master WHERE type='table'")}
            self.assertIn("claim_resolutions", tables)
            self.assertEqual(
                upgraded._conn.execute(
                    "SELECT COUNT(*) FROM claim_resolutions").fetchone()[0], 0)
            # Pending survives as pending; leased is recovered to
            # unknown on open (crash recovery, by design) - the row
            # itself is intact, only its state is resolved.
            self.assertEqual(upgraded.event("wev_pend")["state"], "pending")
            self.assertEqual(upgraded.event("wev_leased")["state"], "unknown")
        finally:
            upgraded.close()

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
        self.assertEqual(self.engine.event(created["event_id"])["state"], "pending")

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
        # Delivery-only slot: the POST is recorded, so nothing is held.
        self.assertEqual(self.engine.held_slots(ALPHA), 0)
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

    def test_hand_slot_released_on_transport_success(self):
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
        # Delivery-only slot: a 202 frees the slot at once; the event
        # waits in pending for a receipt.
        self.assertEqual(result["state"], "pending")
        self.assertFalse(result["slot_held"])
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
            self.assertEqual(sent["state"], "pending")
            self.assertFalse(sent["slot_held"])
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

    def test_secret_rotation_blocked_only_while_post_in_flight(self):
        # Delivery-only slot: rotation is blocked while a POST is in
        # flight (leased), but allowed once transport is recorded
        # (pending) — the old "blocked until receipt" rule is gone.
        blocked = []

        def poster(url, body, headers):
            try:
                self.engine.register_agent(
                    ALPHA, webhook_url="http://alpha.test/wake",
                    secret="alpha-rotated-secret-2", max_concurrency=1, max_calls=10,
                    timeout_seconds=30, now=NOW)
            except WakeConfigError as exc:
                blocked.append(str(exc))
            return 200, b"ok"

        self.engine.close()
        self.engine = AgentWakeEngine(
            os.path.join(self.tmp, "wake.db"),
            transport=WebhookTransport(poster=poster), now=NOW)
        created = self.engine.ingest_task(
            task_id="rot", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        self._pump_one(ALPHA)
        self.assertEqual(len(blocked), 1)
        self.assertIn("cannot rotate secret", blocked[0])
        self.assertEqual(self.engine.held_slots(ALPHA), 0)
        # After transport the rotation goes through.
        rotated = self.engine.register_agent(
            ALPHA, webhook_url="http://alpha.test/wake",
            secret="alpha-rotated-secret-2", max_concurrency=1, max_calls=10,
            timeout_seconds=30, now=NOW + 1)
        self.assertEqual(rotated["agent_id"], ALPHA)
        self.assertEqual(self.engine.held_slots(ALPHA), 0)

    def test_concurrent_pumps_deliver_each_event_once(self):
        for i in range(4):
            self.engine.ingest_task(
                task_id=f"race-{i}", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        lock = threading.Lock()
        seen = []

        def poster(url, body, headers):
            with lock:
                seen.append(json.loads(body.decode("utf-8"))["event_id"])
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
        # Pumps that race while another POST is in flight lease nothing
        # (max_concurrency=1 caps in-flight POSTs), so drain the queue
        # and then assert every event went out exactly once.
        while self.engine.pump(now=NOW):
            pass
        self.assertEqual(len(seen), 4)
        self.assertEqual(len(set(seen)), 4)
        self.assertEqual(self.engine.held_slots(ALPHA), 0)
        self.assertEqual(self.engine.quota(ALPHA)["calls_started"], 4)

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
        self.assertFalse(sent[0]["slot_held"])
        self.assertFalse(sent[0]["execution_complete"])
        self.assertNotIn("example.invalid", json.dumps(self.engine.audit(limit=30)))
        self.assertNotIn("https://trigger.example/wake", json.dumps(self.engine.audit(limit=30)))


if __name__ == "__main__":
    unittest.main()

class UrllibPostProxyTests(unittest.TestCase):
    def _run(self, opener_side, direct_side=None):
        from unittest import mock
        import urllib.error
        calls = {"direct": 0}
        class Resp:
            status = 200
            def __enter__(self): return self
            def __exit__(self, *a): return False
        def direct(req, timeout=None):
            calls["direct"] += 1
            if isinstance(direct_side, Exception): raise direct_side
            return Resp()
        opener = mock.Mock()
        opener.open.side_effect = opener_side
        with mock.patch("urllib.request.build_opener", return_value=opener), \
             mock.patch("urllib.request.urlopen", side_effect=direct):
            try:
                return agent_wake._urllib_post("https://example.invalid/x", b"{}", {}, 5), calls
            except Exception as e:
                return e, calls
    def test_proxy_success_no_direct(self):
        from unittest import mock
        r, c = self._run([mock.Mock(status=200, __enter__=lambda s: s, __exit__=lambda s, *a: False)])
        self.assertEqual(c["direct"], 0)
    def test_proxy_refused_falls_back_direct(self):
        import urllib.error
        r, c = self._run([urllib.error.URLError(ConnectionRefusedError())])
        self.assertEqual(r, 200); self.assertEqual(c["direct"], 1)
    def test_proxy_timeout_no_repost(self):
        import urllib.error
        r, c = self._run([urllib.error.URLError(TimeoutError())])
        self.assertIsInstance(r, urllib.error.URLError); self.assertEqual(c["direct"], 0)
