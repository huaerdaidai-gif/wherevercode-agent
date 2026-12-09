"""Claim resolves pending wakes (wake root fix, 2026-12-08).

P2-1 evidence: Manus claimed, then its first session ended; the wake
engine, having no signed receipt, resent twice. Each resend created a
fresh session that bounced off the claim fence (rotation_silent_period)
and burned ~1 minute for nothing. Root cause: the resend only looked
at the signed receipt, never at whether the target had already
claimed the task.

Fix: when the platform claims a task it resolves the live engine wakes
for that (task_id, target_agent_id) -- a claim proves the wake served.
These tests pin the engine side: resolve_claimed_task abandons live
wakes for the claimed task only, and the sweep then never resends them.
"""

from __future__ import annotations

import json
import os
import shutil
import sqlite3
import sys
import tempfile
import threading
import unittest

import agent_wake
from agent_wake import (
    AgentWakeEngine,
    WakeRouteError,
    WebhookTransport,
)

ALPHA = "agent-alpha"
BETA = "agent-beta"
ALPHA_SECRET = "alpha-secret-0123456789abcdef"
BETA_SECRET = "beta-secret-0123456789abcdef"
TASK_A = "a9a0d0afe024401ea4de6c1b24a9bb75"
TASK_B = "71a4a44772ac498c8e5b5bb64250d260"
NOW = 1_700_000_000.0


class Recorder:
    def __init__(self):
        self.calls = []

    def __call__(self, url, body, headers):
        self.calls.append({"url": url, "body": body, "headers": dict(headers)})
        return 200, b'{"ok":true}'

class BlockingPoster:
    """A webhook poster that blocks mid-POST until released.

    Used to pin the G1 interleaving: the event is leased (POST in
    flight) while the test calls resolve_claimed_task.
    """

    def __init__(self):
        self.calls = []
        self.entered = threading.Event()
        self.release = threading.Event()

    def __call__(self, url, body, headers):
        self.calls.append({"url": url, "body": body, "headers": dict(headers)})
        self.entered.set()
        self.release.wait(timeout=10)
        return 200, b'{"ok":true}'


class ClaimResolvesTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="wake-claim-resolve-")
        self.http = Recorder()
        self.engine = AgentWakeEngine(
            os.path.join(self.tmp, "wake.db"),
            transport=WebhookTransport(poster=self.http),
            now=NOW,
        )
        for agent_id, secret in ((ALPHA, ALPHA_SECRET), (BETA, BETA_SECRET)):
            self.engine.register_agent(
                agent_id, webhook_url="http://%s.test/wake" % agent_id,
                secret=secret, max_concurrency=1, max_calls=10,
                scopes=("dispatch", "mention", "review", "rework"),
                timeout_seconds=30, now=NOW)

    def tearDown(self):
        try:
            self.engine.close()
        except Exception:
            pass
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _ingest(self, task_id, agent_id, kind="dispatch"):
        return self.engine.ingest_task(
            task_id=task_id, target_agent_id=agent_id, kind=kind,
            payload={"goal": "do the work"}, now=NOW)

    def _state(self, event_id):
        return self.engine.event(event_id)["state"]

    def test_resolve_abandons_queued_wake(self):
        ev = self._ingest(TASK_A, ALPHA)
        self.assertEqual(self._state(ev["event_id"]), "queued")
        out = self.engine.resolve_claimed_task(TASK_A, ALPHA)
        self.assertEqual(out["resolved"], [ev["event_id"]])
        self.assertEqual(self._state(ev["event_id"]), "abandoned")

    def test_old_intent_does_not_resolve_new_round_wake(self):
        """r4 boundary (ChatGPT review): a lingering old intent must not
        hurt a later re-queued round's fresh wakes. The resolve only
        touches wakes created at or before the claim time (``before``)."""
        old = self._ingest(TASK_A, ALPHA)
        self.assertEqual(self._state(old["event_id"]), "queued")
        # New round: the same task is re-queued and re-waked AFTER the
        # claim (created_at NOW+100). A different kind makes a new event.
        new = self.engine.ingest_task(
            task_id=TASK_A, target_agent_id=ALPHA, kind="rework", round_no=2,
            payload={"goal": "do the work"}, now=NOW + 100)
        self.assertEqual(self._state(new["event_id"]), "queued")
        # Drain the OLD intent (cutoff = claim time NOW).
        out = self.engine.resolve_claimed_task(
            TASK_A, ALPHA, claim_attempt=1, before=NOW)
        self.assertEqual(out["resolved"], [old["event_id"]])
        self.assertEqual(self._state(old["event_id"]), "abandoned")
        self.assertEqual(self._state(new["event_id"]), "queued")

    def test_three_round_drain_resolves_old_wakes_keeps_new(self):
        """r5/r6 (ChatGPT review): the required multi-round scenario,
        driven through the PERSISTED retry path, not two direct
        resolve calls. Two intents are written to claim_resolutions
        (their first applies fail), a third-round wake is created,
        then ONE sweep() drains both intents. This truly verifies
        before_cutoff works on the durable-retry path: rounds 1 and 2
        are abandoned, round 3 stays queued, both intents are deleted."""
        w1 = self._ingest(TASK_A, ALPHA)
        w2 = self.engine.ingest_task(
            task_id=TASK_A, target_agent_id=ALPHA, kind="rework", round_no=2,
            payload={"goal": "do the work"}, now=NOW + 100)
        w3 = self.engine.ingest_task(
            task_id=TASK_A, target_agent_id=ALPHA, kind="rework", round_no=3,
            payload={"goal": "do the work"}, now=NOW + 200)
        for w in (w1, w2, w3):
            self.assertEqual(self._state(w["event_id"]), "queued")
        # Fail both applies so both intents stay persisted.
        orig = self.engine._resolve_live_wakes_locked

        def always_fail(task_id, agent_id, actor, stamp, **kwargs):
            raise RuntimeError("boom")

        self.engine._resolve_live_wakes_locked = always_fail
        try:
            with self.assertRaises(RuntimeError):
                self.engine.resolve_claimed_task(
                    TASK_A, ALPHA, claim_attempt=1, before=NOW)
            with self.assertRaises(RuntimeError):
                self.engine.resolve_claimed_task(
                    TASK_A, ALPHA, claim_attempt=2, before=NOW + 100)
        finally:
            self.engine._resolve_live_wakes_locked = orig
        db_path = os.path.join(self.tmp, "wake.db")
        conn = sqlite3.connect(db_path)
        try:
            pending = conn.execute(
                "SELECT claim_attempt, before_cutoff FROM claim_resolutions"
                " ORDER BY claim_attempt").fetchall()
        finally:
            conn.close()
        self.assertEqual(
            [(r[0], r[1]) for r in pending], [(1, NOW), (2, NOW + 100)])
        # ONE sweep drains both persisted intents.
        swept = self.engine.sweep(now=NOW + 201)
        self.assertEqual(self._state(w1["event_id"]), "abandoned")
        self.assertEqual(self._state(w2["event_id"]), "abandoned")
        self.assertEqual(self._state(w3["event_id"]), "queued")
        self.assertEqual(swept["resent"], [])
        conn = sqlite3.connect(db_path)
        try:
            remaining = conn.execute(
                "SELECT COUNT(*) FROM claim_resolutions").fetchone()[0]
        finally:
            conn.close()
        self.assertEqual(remaining, 0)

    def test_resolve_abandons_pending_wake_and_sweep_never_resends(self):
        ev = self._ingest(TASK_A, ALPHA)
        self.engine.pump(now=NOW)
        self.assertEqual(self._state(ev["event_id"]), "pending")
        out = self.engine.resolve_claimed_task(TASK_A, ALPHA)
        self.assertEqual(out["resolved"], [ev["event_id"]])
        # Past the 150s pending timeout: without the fix the sweep
        # would resend this wake into a fresh session.
        swept = self.engine.sweep(now=NOW + 1000.0)
        self.assertEqual(swept["resent"], [])
        self.assertEqual(swept["abandoned"], [])
        self.assertEqual(self._state(ev["event_id"]), "abandoned")
        self.assertEqual(len(self.http.calls), 1)

    def test_sweep_resends_when_not_resolved(self):
        # Baseline: without a claim resolve, the pending timeout does
        # resend -- this is the behaviour the fix suppresses.
        ev = self._ingest(TASK_A, ALPHA)
        self.engine.pump(now=NOW)
        swept = self.engine.sweep(now=NOW + 1000.0)
        self.assertEqual(swept["resent"], [ev["event_id"]])
        self.assertEqual(len(self.http.calls), 1)

    def test_resolve_leaves_other_task_untouched(self):
        ev_a = self._ingest(TASK_A, ALPHA)
        ev_b = self._ingest(TASK_B, ALPHA)
        out = self.engine.resolve_claimed_task(TASK_A, ALPHA)
        self.assertEqual(out["resolved"], [ev_a["event_id"]])
        self.assertEqual(self._state(ev_a["event_id"]), "abandoned")
        self.assertEqual(self._state(ev_b["event_id"]), "queued")

    def test_resolve_leaves_other_agent_untouched(self):
        ev_a = self._ingest(TASK_A, ALPHA)
        ev_b = self._ingest(TASK_A, BETA)
        out = self.engine.resolve_claimed_task(TASK_A, ALPHA)
        self.assertEqual(out["resolved"], [ev_a["event_id"]])
        self.assertEqual(self._state(ev_a["event_id"]), "abandoned")
        self.assertEqual(self._state(ev_b["event_id"]), "queued")

    def test_resolve_terminal_wake_is_noop(self):
        ev = self._ingest(TASK_A, ALPHA)
        self.engine.pump(now=NOW)
        self.engine.abandon(ev["event_id"], "operator", "test", now=NOW)
        self.assertEqual(self._state(ev["event_id"]), "abandoned")
        out = self.engine.resolve_claimed_task(TASK_A, ALPHA)
        self.assertEqual(out["resolved"], [])

    def test_resolve_unknown_task_is_noop(self):
        self._ingest(TASK_A, ALPHA)
        out = self.engine.resolve_claimed_task(TASK_B, ALPHA)
        self.assertEqual(out["resolved"], [])

    def test_resolve_rejects_bad_ids(self):
        with self.assertRaises(WakeRouteError):
            self.engine.resolve_claimed_task("", ALPHA)
        with self.assertRaises(WakeRouteError):
            self.engine.resolve_claimed_task(TASK_A, "")


    def test_resolve_abandons_leased_wake_and_late_transport_keeps_it(self):
        # G1: the POST is still in flight (leased) when the claim lands.
        # resolve must abandon the leased wake, and the late transport
        # completion must keep it abandoned instead of promoting it to
        # pending (which the sweep would resend).
        poster = BlockingPoster()
        eng = AgentWakeEngine(
            os.path.join(self.tmp, "wake-g1.db"),
            transport=WebhookTransport(poster=poster),
            now=NOW,
        )
        try:
            eng.register_agent(
                ALPHA, webhook_url="http://%s.test/wake" % ALPHA,
                secret=ALPHA_SECRET,
                scopes=("dispatch", "mention", "review", "rework"),
                timeout_seconds=30, now=NOW)
            ev = eng.ingest_task(
                task_id=TASK_A, target_agent_id=ALPHA, kind="dispatch",
                payload={"goal": "do the work"}, now=NOW)
            t = threading.Thread(target=lambda: eng.pump(now=NOW), daemon=True)
            t.start()
            self.assertTrue(poster.entered.wait(timeout=5))
            self.assertEqual(eng.event(ev["event_id"])["state"], "leased")
            out = eng.resolve_claimed_task(TASK_A, ALPHA)
            self.assertEqual(out["resolved"], [ev["event_id"]])
            poster.release.set()
            t.join(timeout=5)
            self.assertFalse(t.is_alive())
            # Late transport must not resurrect it to pending.
            self.assertEqual(eng.event(ev["event_id"])["state"], "abandoned")
            swept = eng.sweep(now=NOW + 1000.0)
            self.assertEqual(swept["resent"], [])
            self.assertEqual(len(poster.calls), 1)
        finally:
            try:
                eng.close()
            except Exception:
                pass

    def test_failed_resolve_is_retried_by_sweep(self):
        # G2: the first apply fails (transient engine error). The
        # resolve intent must stay pending, and the next sweep must
        # retry it and abandon the wake -- the "already claimed" fact
        # is not lost because the apply failed once.
        ev = self._ingest(TASK_A, ALPHA)
        self.engine.pump(now=NOW)
        self.assertEqual(self._state(ev["event_id"]), "pending")
        orig = self.engine._resolve_live_wakes_locked
        calls = {"n": 0}

        def flaky(task_id, agent_id, actor, stamp, **kwargs):
            calls["n"] += 1
            if calls["n"] == 1:
                raise RuntimeError("boom")
            return orig(task_id, agent_id, actor, stamp, **kwargs)

        self.engine._resolve_live_wakes_locked = flaky
        try:
            with self.assertRaises(RuntimeError):
                self.engine.resolve_claimed_task(TASK_A, ALPHA)
        finally:
            self.engine._resolve_live_wakes_locked = orig
        # The intent is durably pending even though the apply failed.
        db_path = os.path.join(self.tmp, "wake.db")
        conn = sqlite3.connect(db_path)
        try:
            row = conn.execute(
                "SELECT task_id FROM claim_resolutions WHERE task_id=?",
                (TASK_A,)).fetchone()
        finally:
            conn.close()
        self.assertIsNotNone(row)
        self.assertEqual(self._state(ev["event_id"]), "pending")
        # The sweep retries the pending resolve.
        swept = self.engine.sweep(now=NOW + 1000.0)
        self.assertEqual(self._state(ev["event_id"]), "abandoned")
        self.assertEqual(swept["resent"], [])
        conn = sqlite3.connect(db_path)
        try:
            row = conn.execute(
                "SELECT task_id FROM claim_resolutions WHERE task_id=?",
                (TASK_A,)).fetchone()
        finally:
            conn.close()
        self.assertIsNone(row)


if __name__ == "__main__":
    unittest.main()


class ResendAssignmentGateTests(unittest.TestCase):
    """2026-12-08 Manus-2 evidence: a rework wake was intercepted by
    reassigning the task to another seat two minutes after delivery.
    The seat could never claim it, so the pending-timeout sweep resent
    three times (07:15/07:20/07:31), each burning a fresh session
    that found an empty task list. The sweep must abandon without
    resend when the task is no longer assigned to the target."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="wake-resend-gate-")
        self.http = Recorder()
        self.assigned = {(TASK_A, ALPHA): True}
        self.engine = AgentWakeEngine(
            os.path.join(self.tmp, "wake.db"),
            transport=WebhookTransport(poster=self.http),
            now=NOW,
            task_still_assigned=lambda t, a: self.assigned.get((t, a), False),
        )
        self.engine.register_agent(
            ALPHA, webhook_url="http://%s.test/wake" % ALPHA,
            secret=ALPHA_SECRET,
            scopes=("dispatch", "mention", "review", "rework"),
            timeout_seconds=30, now=NOW)

    def tearDown(self):
        try:
            self.engine.close()
        except Exception:
            pass
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _pending_wake(self):
        ev = self.engine.ingest_task(
            task_id=TASK_A, target_agent_id=ALPHA, kind="rework", round_no=3,
            payload={"goal": "do the work"}, now=NOW)
        self.engine.pump(now=NOW)
        self.assertEqual(self.engine.event(ev["event_id"])["state"], "pending")
        return ev

    def test_reassigned_task_abandoned_without_resend(self):
        ev = self._pending_wake()
        self.assigned[(TASK_A, ALPHA)] = False  # intercepted by reassign
        swept = self.engine.sweep(now=NOW + 1000.0)
        self.assertEqual(swept["resent"], [])
        self.assertEqual(swept["abandoned"], [ev["event_id"]])
        self.assertEqual(self.engine.event(ev["event_id"])["state"], "abandoned")
        self.assertEqual(len(self.http.calls), 1)

    def test_still_assigned_task_resends(self):
        ev = self._pending_wake()
        swept = self.engine.sweep(now=NOW + 1000.0)
        self.assertEqual(swept["resent"], [ev["event_id"]])

    def test_probe_failure_falls_back_to_resend(self):
        ev = self._pending_wake()

        def boom(task_id, agent_id):
            raise RuntimeError("store unavailable")

        self.engine._task_still_assigned = boom
        swept = self.engine.sweep(now=NOW + 1000.0)
        self.assertEqual(swept["resent"], [ev["event_id"]])
