"""Connector claim of App-routed (dispatched) tasks.

Unified web seats register App instances, so coordinator dispatch
parks their tasks in state 'dispatched'. The same seat's MCP
connector must still see and claim its own dispatched task;
otherwise identity unification breaks the claim loop.
"""

import unittest

from seats import SeatRegistry
from test_coordinator_rework import Base


class TestDispatchedConnectorClaim(Base):
    def setUp(self):
        super().setUp()
        self.grant()

    def _start(self, agent_id=None):
        is_err, res = self.call(self.coord, "start_task", {
            "project_id": "proj-x", "goal": "review it",
            "agent": agent_id or self.dev_id,
            "cloud_channel_id": self.chan_a})
        self.assertFalse(is_err, self.msg(res))
        return res["task"]

    def _dispatch_status(self, tid):
        row = self.store._conn.execute(
            "SELECT status FROM app_seat_dispatches WHERE task_id=?",
            (tid,)).fetchone()
        return row["status"] if row else None

    def test_connector_sees_and_claims_own_dispatched(self):
        task = self._start()
        tid = task["task_id"]
        self.assertEqual(task["state"], "dispatched")
        is_err, res = self.call(self.dev, "list_my_tasks", {})
        self.assertFalse(is_err, self.msg(res))
        self.assertIn(tid, [t["task_id"] for t in res["tasks"]])
        summary = self.store.summary_for_assignee(self.dev_id)
        self.assertGreaterEqual(summary["actionable"], 1)
        is_err, res = self.call(self.dev, "claim_task", {"task_id": tid})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(res["task"]["state"], "claimed")
        self.assertEqual(self._dispatch_status(tid), "superseded")

    def test_other_seat_cannot_see_or_claim_dispatched(self):
        task = self._start()
        tid = task["task_id"]
        is_err, res = self.call(self.rev, "list_my_tasks", {})
        self.assertFalse(is_err, self.msg(res))
        self.assertNotIn(tid, [t["task_id"] for t in res["tasks"]])
        is_err, res = self.call(self.rev, "claim_task", {"task_id": tid})
        self.assertTrue(is_err, self.msg(res))
        self.assertEqual(self.store.get_task(tid)["state"], "dispatched")

    def test_ack_then_claim_still_works(self):
        task = self._start()
        tid = task["task_id"]
        SeatRegistry(self.store).acknowledge(self.dev_id, tid)
        self.assertEqual(self.store.get_task(tid)["state"], "queued")
        is_err, res = self.call(self.dev, "claim_task", {"task_id": tid})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(res["task"]["state"], "claimed")

    def test_claim_then_ack_does_not_roll_back(self):
        task = self._start()
        tid = task["task_id"]
        is_err, res = self.call(self.dev, "claim_task", {"task_id": tid})
        self.assertFalse(is_err, self.msg(res))
        SeatRegistry(self.store).acknowledge(self.dev_id, tid)
        self.assertEqual(self.store.get_task(tid)["state"], "claimed")

    def test_repeat_claim_is_idempotent_for_owner(self):
        # Same-seat re-claim inside the nonce silent period is refused
        # (409 rotation_silent_period) so a stale session cannot keep
        # itself alive; state and generation stay untouched.
        task = self._start()
        tid = task["task_id"]
        is_err, first = self.call(self.dev, "claim_task", {"task_id": tid})
        self.assertFalse(is_err, self.msg(first))
        is_err, second = self.call(self.dev, "claim_task", {"task_id": tid})
        self.assertTrue(is_err, self.msg(second))
        self.assertIn("rotation_silent_period", self.msg(second))
        row = self.store.get_task(tid)
        self.assertEqual(row["state"], "claimed")
        self.assertEqual(row["execution_generation"],
                         first["execution_generation"])


if __name__ == "__main__":
    unittest.main()
