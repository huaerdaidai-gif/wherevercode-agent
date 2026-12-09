"""Auto-wake outbox for wake-engine-registered webhook seats.

Covers the four required behaviours:

1. A formal dispatch to a registered webhook seat produces one wake
   delivery; a structured mention of one produces a mention delivery.
2. Replaying the same event is idempotent: one row, one engine call.
3. The App-seat dispatch outbox keeps its existing behaviour: an App
   seat the engine does not register gets no wake row and no wake call.
4. A seat the engine does not register produces neither a row nor a
   call.

A fifth case pins the failure contract: a transport failure leaves a
retryable failed row, and a retry pass recovers it to dispatched.
"""

import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from v5_platform import Store  # noqa: E402
from awm.webhook_wake_outbox import WebhookWakeOutbox  # noqa: E402


class FakeEngine:
    """Stand-in for the pinned wake engine. Registration is the engine's
    own fact; the platform never mirrors webhook URLs or secrets here."""

    def __init__(self, registered=(), fail_next=0):
        self._registered = set(registered)
        self.fail_next = fail_next
        self.task_calls = []
        self.mention_calls = []

    def is_registered(self, agent_id):
        return agent_id in self._registered

    def ingest_task(self, *, task, kind="dispatch", round_no=0):
        self.task_calls.append((task, kind, round_no))
        if self.fail_next > 0:
            self.fail_next -= 1
            raise TimeoutError("wake engine transport timed out")
        return {"accepted": True,
                "event_id": "ev-task-" + task["task_id"],
                "duplicate": False}

    def ingest_structured_mention(self, *, message_id, channel_id, sender_id,
                                  target_agent_id, mentions):
        self.mention_calls.append(
            (message_id, channel_id, sender_id, target_agent_id, mentions))
        if self.fail_next > 0:
            self.fail_next -= 1
            raise TimeoutError("wake engine transport timed out")
        return {"accepted": True, "event_id": "ev-" + message_id,
                "target_agent_id": target_agent_id, "duplicate": False}

class WebhookWakeAutofeedTests(unittest.TestCase):
    CHANNEL = "chan-1"

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = Store(os.path.join(self.tmp.name, "v5.db"))
        self.engine = FakeEngine(registered=("manus",))
        self.outbox = WebhookWakeOutbox(self.store, self.engine)
        self.store.attach_wake_outbox(self.outbox)
        self._seed_agent("owner", ["owner"])
        self._seed_agent("manus", ["agent"])
        self._seed_agent("appseat", ["agent"])
        self._seed_agent("ghost", ["agent"])
        self.store._conn.execute(
            "INSERT INTO channels (id, name, created_at, join_policy)"
            " VALUES (?,?,0,'open')", (self.CHANNEL, "c"))
        for agent_id in ("owner", "manus", "appseat", "ghost"):
            self.store._conn.execute(
                "INSERT INTO channel_members (channel_id, agent_id, agent_name,"
                " joined_at, role) VALUES (?,?,?,0,'member')",
                (self.CHANNEL, agent_id, agent_id))
        self.store._conn.commit()

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()

    def _seed_agent(self, agent_id, scopes):
        self.store._conn.execute(
            "INSERT INTO agents (id, name, scopes, enabled, token_hash,"
            " created_at) VALUES (?,?,?,?, ?,0)",
            (agent_id, agent_id, ",".join(scopes), 1, "hash-" + agent_id))

    def _wake_rows(self, target=None, status=None):
        sql = "SELECT * FROM webhook_wake_dispatches WHERE 1=1"
        params = []
        if target is not None:
            sql += " AND target_agent_id=?"
            params.append(target)
        if status is not None:
            sql += " AND status=?"
            params.append(status)
        return [dict(row) for row in self.store._conn.execute(sql, params).fetchall()]

    def _start_task(self, assignee):
        return self.store.create_task(
            "proj", "do the dispatched work", assignee, assignee,
            channel_id=self.CHANNEL, created_by="owner")

    def test_delivery_matches_keyword_only_engine_contract(self):
        """Mirror the wake engine's keyword-only ingest API exactly."""
        class KeywordOnlyEngine:
            def is_registered(self, agent_id):
                return agent_id == "manus"

            def ingest_task(self, *, task):
                return {"accepted": True, "event_id": task["task_id"]}

            def ingest_structured_mention(
                    self, *, message_id, channel_id, sender_id,
                    target_agent_id, mentions):
                return {"accepted": True, "event_id": message_id}

        outbox = WebhookWakeOutbox(self.store, KeywordOnlyEngine())
        task_result = outbox.wake_for_task(
            {"task_id": "contract-task", "assignee_id": "manus"})
        mention_result = outbox.wake_for_message(
            {"id": "contract-message", "channel_id": self.CHANNEL,
             "agent_id": "owner", "mentions": ["manus"]}, "manus")

        self.assertEqual(task_result["state"], "dispatched")
        self.assertEqual(mention_result["state"], "dispatched")

    # 1. Registered webhook seat: dispatch + mention both wake it.
    def test_registered_webhook_seat_gets_dispatch_and_mention_wake(self):
        task = self._start_task("manus")
        rows = self._wake_rows(target="manus")
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["status"], "dispatched")
        self.assertEqual(rows[0]["kind"], "dispatch")
        self.assertEqual(len(self.engine.task_calls), 1)
        self.assertEqual(self.engine.task_calls[0][0]["task_id"], task["task_id"])
        self.assertEqual(self.engine.task_calls[0][1], "dispatch")

        message = self.store.post_message(
            "owner", "owner", self.CHANNEL, "ping @manus", mentions=["manus"])
        mention_rows = self._wake_rows(target="manus", status="dispatched")
        self.assertEqual(len(mention_rows), 2)
        self.assertEqual(len(self.engine.mention_calls), 1)
        (message_id, channel_id, sender, target, mentions) = self.engine.mention_calls[0]
        self.assertEqual(message_id, message["id"])
        self.assertEqual(channel_id, self.CHANNEL)
        self.assertEqual(sender, "owner")
        self.assertEqual(target, "manus")
        self.assertEqual(mentions, ["manus"])

    # 2. Same event twice: one row, one engine call, second report duplicate.
    def test_repeat_event_is_idempotent(self):
        task = self._start_task("manus")
        report = self.outbox.wake_for_task(task, source_agent_id="owner")
        self.assertEqual(report["state"], "duplicate")
        self.assertEqual(len(self.engine.task_calls), 1)
        self.assertEqual(len(self._wake_rows(target="manus")), 1)

    # 3. App-seat lane unchanged: engine-unregistered App seat gets no wake.
    def test_app_seat_behavior_is_unchanged(self):
        # The App-seat dispatch table still exists on the Store schema.
        app_rows = self.store._conn.execute(
            "SELECT name FROM sqlite_master WHERE type='table'"
            " AND name='app_seat_dispatches'").fetchall()
        self.assertEqual(len(app_rows), 1)

        task = self._start_task("appseat")
        self.assertEqual(len(self._wake_rows(target="appseat")), 0)
        self.assertEqual(len(self.engine.task_calls), 0)
        # Existing route decision still lands on the claim lane for a
        # seat with no native App seat instance; wake code did not re-route.
        self.assertEqual(task["dispatch_route"], "claim")

    # 4. Unregistered seat: no row, no engine call.
    def test_unregistered_seat_is_not_woken(self):
        report = self._start_task("ghost")
        row = self.outbox.wake_for_task(report, source_agent_id="owner")
        self.assertEqual(row["state"], "skipped_unregistered")
        self.assertEqual(len(self._wake_rows(target="ghost")), 0)
        self.assertEqual(len(self.engine.task_calls), 0)
        self.assertEqual(len(self.engine.mention_calls), 0)

    # 5. Failure contract: failed row keeps attempts/error; retry recovers.
    def test_failure_is_recorded_and_retryable(self):
        flaky = FakeEngine(registered=("manus",), fail_next=1)
        retry_outbox = WebhookWakeOutbox(self.store, flaky)
        report = retry_outbox.wake_for_message(
            {"id": "msg-fail-1", "channel_id": self.CHANNEL, "agent_id": "owner",
             "text": "@manus", "mentions": ["manus"]}, "manus",
            source_agent_id="owner")
        self.assertEqual(report["state"], "failed")
        failed = self._wake_rows(target="manus", status="failed")
        self.assertEqual(len(failed), 1)
        self.assertEqual(failed[0]["attempts"], 1)
        self.assertTrue(failed[0]["last_error"])

        reports = retry_outbox.retry_failed()
        self.assertEqual(len(reports), 1)
        self.assertEqual(reports[0]["state"], "dispatched")
        dispatched = self._wake_rows(target="manus", status="dispatched")
        self.assertEqual(len(dispatched), 1)
        self.assertEqual(dispatched[0]["kind"], "mention")
        self.assertEqual(flaky.mention_calls[0][3], "manus")

    def test_engine_rejection_is_recorded_and_retryable(self):
        class RejectOnceEngine(FakeEngine):
            def __init__(self):
                super().__init__(registered=("manus",))
                self.reject_once = True

            def ingest_task(self, *, task):
                self.task_calls.append(task)
                if self.reject_once:
                    self.reject_once = False
                    return {"accepted": False, "error": "invalid payload"}
                return {"accepted": True, "event_id": "ev-retried"}

        engine = RejectOnceEngine()
        retry_outbox = WebhookWakeOutbox(self.store, engine)
        report = retry_outbox.wake_for_task(
            {"task_id": "task-rejected", "assignee_id": "manus"})
        self.assertEqual(report["state"], "rejected")
        failed = self._wake_rows(target="manus", status="failed")
        self.assertEqual(len(failed), 1)
        self.assertEqual(failed[0]["last_error"], "engine rejected the wake")
        self.assertEqual(failed[0]["attempts"], 1)

        retried = retry_outbox.retry_failed()
        self.assertEqual(len(retried), 1)
        self.assertEqual(retried[0]["state"], "dispatched")
        done = self._wake_rows(target="manus", status="dispatched")
        self.assertEqual(len(done), 1)
        self.assertEqual(done[0]["engine_event_id"], "ev-retried")

    # 6. Rework wake: round > 1 is keyed separately from the dispatch,
    # so the engine never judges it a duplicate of round 1.
    def test_rework_wake_is_keyed_separately_from_dispatch(self):
        task = {"task_id": "task-rw", "assignee_id": "manus",
                "kind": "work", "round": 1, "channel_id": self.CHANNEL}
        first = self.outbox.wake_for_task(task, source_agent_id="owner")
        self.assertEqual(first["state"], "dispatched")
        rework = dict(task, round=2)
        second = self.outbox.wake_for_task(rework, source_agent_id="owner")
        self.assertEqual(second["state"], "dispatched")
        rows = self._wake_rows(target="manus")
        self.assertEqual(len(rows), 2)
        self.assertEqual({row["kind"] for row in rows},
                         {"dispatch", "rework"})
        self.assertEqual({row["idempotency_key"] for row in rows},
                         {"dispatch:manus:task-rw", "rework:manus:task-rw:2"})
        self.assertEqual(len(self.engine.task_calls), 2)
        self.assertEqual(self.engine.task_calls[0][1], "dispatch")
        self.assertEqual(self.engine.task_calls[1][1], "rework")
        self.assertEqual(self.engine.task_calls[1][2], 2)
        # A replay of the rework is a duplicate, not a second engine call.
        again = self.outbox.wake_for_task(rework, source_agent_id="owner")
        self.assertEqual(again["state"], "duplicate")
        self.assertEqual(len(self.engine.task_calls), 2)

    # 8. Full rework flow: changes_requested re-queues the work task
    # and records + delivers a rework wake (kind rework, round 2).
    def test_changes_requested_records_and_delivers_rework_wake(self):
        task = self.store.create_task(
            "proj", "do the dispatched work", "manus", "manus",
            reviewer_id="owner", reviewer_name="owner",
            channel_id=self.CHANNEL, created_by="owner")
        # Round-1 dispatch wake already delivered.
        self.assertEqual(len(self.engine.task_calls), 1)
        self.assertEqual(self.engine.task_calls[0][1], "dispatch")
        claimed = self.store.claim_task(
            task["task_id"], "manus", "manus", attempt_id="rw-c1")
        self.store.submit_work(
            task["task_id"], "manus", "manus", "done", branch="work/x",
            attempt_id="rw-s1",
            execution_generation=claimed["execution_generation"],
            execution_nonce=claimed["execution_nonce"])
        work = self.store._row(task["task_id"])
        self.assertEqual(work["state"], "reviewing")
        review = self.store._conn.execute(
            "SELECT task_id FROM tasks WHERE parent_id=? AND kind='review'",
            (task["task_id"],)).fetchone()
        self.assertIsNotNone(review)
        review_id = review["task_id"]
        rclaimed = self.store.claim_task(
            review_id, "owner", "owner", attempt_id="rw-c2")
        result = self.store.submit_verdict(
            review_id, "owner", "owner", "changes_requested", "needs tests",
            attempt_id="rw-v1",
            execution_generation=rclaimed["execution_generation"],
            execution_nonce=rclaimed["execution_nonce"])
        self.assertTrue(result["ok"])
        work = self.store._row(task["task_id"])
        self.assertEqual(work["state"], "queued")
        self.assertEqual(work["round"], 2)
        rows = self._wake_rows(target="manus")
        self.assertEqual(len(rows), 2)
        rework_rows = [row for row in rows if row["kind"] == "rework"]
        self.assertEqual(len(rework_rows), 1)
        self.assertEqual(rework_rows[0]["status"], "dispatched")
        self.assertEqual(rework_rows[0]["idempotency_key"],
                         "rework:manus:" + task["task_id"] + ":2")
        self.assertEqual(len(self.engine.task_calls), 2)
        self.assertEqual(self.engine.task_calls[1][1], "rework")
        self.assertEqual(self.engine.task_calls[1][2], 2)

    # 7. record_pending for a rework records kind rework and delivers
    # it with kind + round_no to the engine.
    def test_record_pending_rework_delivers_with_round(self):
        task = {"task_id": "task-rw3", "assignee_id": "manus",
                "kind": "work", "round": 3, "channel_id": self.CHANNEL}
        report = self.outbox.record_pending_for_task(
            task, source_agent_id="owner")
        self.assertEqual(report["state"], "pending")
        self.assertTrue(report["recorded"])
        rows = self._wake_rows(target="manus", status="pending")
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["kind"], "rework")
        self.assertEqual(rows[0]["idempotency_key"],
                         "rework:manus:task-rw3:3")
        delivered = self.outbox.deliver_pending()
        self.assertEqual(len(delivered), 1)
        self.assertEqual(delivered[0]["state"], "dispatched")
        self.assertEqual(self.engine.task_calls[0][1], "rework")
        self.assertEqual(self.engine.task_calls[0][2], 3)

    # 9. G1 (round 2 review): consecutive rework rounds are distinct
    # wakes. Round 2 and round 3 of the same task each produce one
    # row and one engine call; neither is judged a duplicate of the
    # other, and a replay of the same round stays idempotent.
    def test_consecutive_rework_rounds_each_produce_one_wake(self):
        base = {"task_id": "task-rw23", "assignee_id": "manus",
                "kind": "work", "channel_id": self.CHANNEL}
        first = self.outbox.wake_for_task(
            dict(base, round=1), source_agent_id="owner")
        self.assertEqual(first["state"], "dispatched")
        second = self.outbox.wake_for_task(
            dict(base, round=2), source_agent_id="owner")
        self.assertEqual(second["state"], "dispatched")
        third = self.outbox.wake_for_task(
            dict(base, round=3), source_agent_id="owner")
        self.assertEqual(third["state"], "dispatched")
        rows = self._wake_rows(target="manus")
        self.assertEqual(len(rows), 3)
        self.assertEqual(
            {row["idempotency_key"] for row in rows},
            {"dispatch:manus:task-rw23", "rework:manus:task-rw23:2",
             "rework:manus:task-rw23:3"})
        self.assertEqual(len(self.engine.task_calls), 3)
        self.assertEqual(
            [(call[1], call[2]) for call in self.engine.task_calls],
            [("dispatch", 0), ("rework", 2), ("rework", 3)])
        # Replaying either rework round is a duplicate, not a new wake.
        again2 = self.outbox.wake_for_task(
            dict(base, round=2), source_agent_id="owner")
        self.assertEqual(again2["state"], "duplicate")
        again3 = self.outbox.wake_for_task(
            dict(base, round=3), source_agent_id="owner")
        self.assertEqual(again3["state"], "duplicate")
        self.assertEqual(len(self.engine.task_calls), 3)
        self.assertEqual(len(self._wake_rows(target="manus")), 3)

    # 10. G1 via the transactional path: record_pending_for_task for
    # round 2 and round 3 each records and delivers one wake.
    def test_record_pending_consecutive_rework_rounds(self):
        base = {"task_id": "task-rw23p", "assignee_id": "manus",
                "kind": "work", "channel_id": self.CHANNEL}
        for round_no in (2, 3):
            report = self.outbox.record_pending_for_task(
                dict(base, round=round_no), source_agent_id="owner")
            self.assertEqual(report["state"], "pending")
            self.assertTrue(report["recorded"])
        rows = self._wake_rows(target="manus", status="pending")
        self.assertEqual(len(rows), 2)
        self.assertEqual(
            {row["idempotency_key"] for row in rows},
            {"rework:manus:task-rw23p:2", "rework:manus:task-rw23p:3"})
        delivered = self.outbox.deliver_pending()
        self.assertEqual(len(delivered), 2)
        self.assertTrue(all(d["state"] == "dispatched" for d in delivered))
        self.assertEqual(
            [(call[1], call[2]) for call in self.engine.task_calls],
            [("rework", 2), ("rework", 3)])
        # A same-round replay records nothing new.
        replay = self.outbox.record_pending_for_task(
            dict(base, round=3), source_agent_id="owner")
        self.assertTrue(replay["recorded"])
        self.assertEqual(len(self._wake_rows(target="manus")), 2)
        self.assertEqual(len(self.engine.task_calls), 2)

    # 11. G1 end to end: two changes_requested verdicts (round 1->2,
    # round 2->3) produce two distinct rework wakes, one per round.
    def test_changes_requested_twice_produces_round_2_and_round_3_wakes(self):
        task = self.store.create_task(
            "proj", "do the dispatched work", "manus", "manus",
            reviewer_id="owner", reviewer_name="owner",
            channel_id=self.CHANNEL, created_by="owner")
        self.assertEqual(len(self.engine.task_calls), 1)
        self.assertEqual(self.engine.task_calls[0][1], "dispatch")
        for cycle, attempt in ((1, "rw2"), (2, "rw3")):
            claimed = self.store.claim_task(
                task["task_id"], "manus", "manus", attempt_id=attempt + "-c")
            self.store.submit_work(
                task["task_id"], "manus", "manus", "done", branch="work/x",
                attempt_id=attempt + "-s",
                execution_generation=claimed["execution_generation"],
                execution_nonce=claimed["execution_nonce"])
            work = self.store._row(task["task_id"])
            self.assertEqual(work["state"], "reviewing")
            review = self.store._conn.execute(
                "SELECT task_id FROM tasks WHERE parent_id=? AND kind='review'"
                " AND state='queued' ORDER BY created_at DESC LIMIT 1",
                (task["task_id"],)).fetchone()
            self.assertIsNotNone(review)
            review_id = review["task_id"]
            rclaimed = self.store.claim_task(
                review_id, "owner", "owner", attempt_id=attempt + "-rc")
            result = self.store.submit_verdict(
                review_id, "owner", "owner", "changes_requested",
                "needs tests", attempt_id=attempt + "-v",
                execution_generation=rclaimed["execution_generation"],
                execution_nonce=rclaimed["execution_nonce"])
            self.assertTrue(result["ok"])
            work = self.store._row(task["task_id"])
            self.assertEqual(work["state"], "queued")
            self.assertEqual(work["round"], cycle + 1)
        rows = self._wake_rows(target="manus")
        rework_rows = [row for row in rows if row["kind"] == "rework"]
        self.assertEqual(len(rework_rows), 2)
        self.assertEqual(
            {row["idempotency_key"] for row in rework_rows},
            {"rework:manus:" + task["task_id"] + ":2",
             "rework:manus:" + task["task_id"] + ":3"})
        self.assertTrue(all(row["status"] == "dispatched"
                            for row in rework_rows))
        self.assertEqual(len(self.engine.task_calls), 3)
        self.assertEqual(
            [(call[1], call[2]) for call in self.engine.task_calls],
            [("dispatch", 0), ("rework", 2), ("rework", 3)])


if __name__ == "__main__":
    unittest.main(verbosity=2)
