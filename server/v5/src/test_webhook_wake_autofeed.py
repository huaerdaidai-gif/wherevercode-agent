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

    def ingest_task(self, *, task):
        self.task_calls.append(task)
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
        self.assertEqual(self.engine.task_calls[0]["task_id"], task["task_id"])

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


if __name__ == "__main__":
    unittest.main(verbosity=2)
