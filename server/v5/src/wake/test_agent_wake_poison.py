"""Poison-event regression tests split from test_agent_wake.py.

These cases cover terminal rejected isolation, idempotency/receipt
invariants, slot preservation, transient-failure classification, and
non-dispatch payload/ack behavior.
"""

from __future__ import annotations

import os

import test_agent_wake as base
from test_agent_wake import (
    ALPHA,
    ALPHA_SECRET,
    BETA,
    NOW,
    AgentWakeEngine,
    WebhookTransport,
)


class WakePoisonEventTest(base.WakeEngineTest):
    def _minimal_profile(self, header_name="X-Test-Id"):
        return {
            "payload_mode": "minimal",
            "auth_mode": "opaque_header",
            "header_name": header_name,
            "header_value": "test-header-value",
        }

    def test_poison_dispatch_rejected_terminal_and_does_not_block_next_event(self):
        # Plan regression 1: invalid minimal dispatch reaches terminal rejected,
        # one audit entry exists, and the later valid event is delivered.
        self.engine.set_outbound_profile(ALPHA, self._minimal_profile(), now=NOW)
        poison = self.engine.ingest_task(
            task_id="poison-no-task-id", target_agent_id=ALPHA, kind="dispatch",
            now=NOW)
        valid = self.engine.ingest_task(
            task_id="valid-after-poison", target_agent_id=ALPHA, kind="dispatch",
            payload={"task_id": "valid-after-poison"}, now=NOW)

        self.engine.pump(now=NOW)
        results = self.engine.pump(now=NOW)
        self.assertEqual([r["event_id"] for r in results], [valid["event_id"]])
        poison_view = self.engine.event(poison["event_id"])
        valid_view = self.engine.event(valid["event_id"])
        self.assertEqual(poison_view["state"], "rejected")
        self.assertFalse(poison_view["slot_held"])
        self.assertEqual(valid_view["state"], "transport_accepted")
        self.assertTrue(valid_view["slot_held"])
        reject_audits = [
            row for row in self.engine.audit(40)
            if row["event_id"] == poison["event_id"] and row["action"] == "reject"]
        self.assertEqual(len(reject_audits), 1)
        self.assertTrue(reject_audits[0]["at"] > 0)
        self.assertIn("minimal_payload", reject_audits[0]["detail"])

    def test_rejected_event_replay_keeps_original_event_and_receipt_unchanged(self):
        # Plan regression 2: the original idempotency key replay must not insert
        # a second event or alter the original receipt row.
        self.engine.set_outbound_profile(ALPHA, self._minimal_profile(), now=NOW)
        poison = self.engine.ingest_task(
            task_id="poison-dedup", target_agent_id=ALPHA, kind="dispatch",
            payload={"task_id": ""}, now=NOW)
        self.engine.pump(now=NOW)
        replay = self.engine.ingest_task(
            task_id="poison-dedup", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        self.assertTrue(replay["duplicate"])
        self.assertEqual(replay["event_id"], poison["event_id"])
        self.assertEqual(replay["state"], "rejected")

        conn = self.engine._conn
        event_rows = conn.execute(
            "SELECT COUNT(*) AS n FROM events WHERE idempotency_key=?",
            (f"task:poison-dedup:{ALPHA}:dispatch",)).fetchone()
        self.assertEqual(event_rows["n"], 1)
        receipt_rows = conn.execute(
            "SELECT COUNT(*) AS n FROM receipts WHERE event_id=?",
            (poison["event_id"],)).fetchone()
        self.assertEqual(receipt_rows["n"], 0)

    def test_rejected_event_consumes_no_slot_and_leaves_sibling_slot_receipt_intact(self):
        # Plan regression 3: rejection must not insert a delivery row, increment
        # calls_started, or mutate another event's delivery/receipt row.
        healthy = self.engine.ingest_task(
            task_id="healthy-before-poison", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        healthy_result = self._pump_one(ALPHA)
        self.assertEqual(healthy_result["event_id"], healthy["event_id"])
        baseline_calls = self.engine.quota(ALPHA)["calls_started"]

        self.engine.set_outbound_profile(ALPHA, self._minimal_profile(), now=NOW)
        poison = self.engine.ingest_task(
            task_id="poison-no-slot", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        self.engine.pump(now=NOW)

        conn = self.engine._conn
        poison_delivery = conn.execute(
            "SELECT COUNT(*) AS n FROM deliveries WHERE event_id=?",
            (poison["event_id"],)).fetchone()
        self.assertEqual(poison_delivery["n"], 0)
        self.assertEqual(self.engine.quota(ALPHA)["calls_started"], baseline_calls)
        healthy_delivery = conn.execute(
            "SELECT state, detail FROM deliveries WHERE event_id=?",
            (healthy["event_id"],)).fetchone()
        self.assertEqual(healthy_delivery["state"], "transport_accepted")
        self.assertEqual(healthy_delivery["detail"], "http_accepted_not_complete")
        healthy_receipts = conn.execute(
            "SELECT COUNT(*) AS n FROM receipts WHERE event_id=?",
            (healthy["event_id"],)).fetchone()
        self.assertEqual(healthy_receipts["n"], 0)

    def test_transient_failure_is_not_marked_permanent_rejected(self):
        # Plan regression 4: a transient transport error keeps the existing held
        # unknown state and is not classified as terminal rejected.
        class FlakyPoster:
            def __init__(self):
                self.calls = []

            def __call__(self, url, body, headers):
                self.calls.append(url)
                return 503, b'{"ok":false}'

        poster = FlakyPoster()
        self.engine.close()
        self.engine = AgentWakeEngine(
            os.path.join(self.tmp, "wake.db"),
            transport=WebhookTransport(poster=poster), now=NOW)
        self.engine.register_agent(
            ALPHA, webhook_url="http://alpha.test/wake", secret=ALPHA_SECRET,
            max_concurrency=1, max_calls=10, timeout_seconds=30, now=NOW)
        transient = self.engine.ingest_task(
            task_id="transient-failure", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        result = self._pump_one(ALPHA)
        self.assertEqual(result["event_id"], transient["event_id"])
        self.assertEqual(result["state"], "unknown")
        self.assertTrue(result["slot_held"])
        self.assertNotEqual(self.engine.event(transient["event_id"])["state"], "rejected")
        reject_rows = self.engine._conn.execute(
            "SELECT COUNT(*) AS n FROM events WHERE event_id=? AND state='rejected'",
            (transient["event_id"],)).fetchone()
        self.assertEqual(reject_rows["n"], 0)

    def test_non_dispatch_kinds_keep_existing_payload_and_ack_behavior(self):
        # Plan regression 5: review and rework are unaffected by dispatch minimal
        # validation; their queued payloads and routes retain the current contract.
        review = self.engine.ingest_task(
            task_id="review-kind", target_agent_id=BETA, kind="review", now=NOW)
        mention = self.engine.ingest_task(
            task_id="mention-kind", target_agent_id=ALPHA, kind="rework", round_no=1, now=NOW)
        review_view = self.engine.event(review["event_id"])
        mention_view = self.engine.event(mention["event_id"])
        self.assertEqual(review_view["kind"], "review")
        self.assertEqual(review_view["payload"], {})
        self.assertEqual(mention_view["kind"], "rework")
        self.assertEqual(mention_view["payload"], {})
        first = self.engine.pump(now=NOW)
        second = self.engine.pump(now=NOW)
        delivered = {r["event_id"]: r for r in first + second}
        self.assertEqual(sorted([review["event_id"], mention["event_id"]]), sorted(delivered))
        self.assertTrue(all(
            r["state"] == "transport_accepted" for r in delivered.values()))
