"""Defect fixes from the 2026-11-30 production coordinator live test.

Defect 1 - pure-token seat routing: start_task parked every channel
task in the App dispatch lane (state 'dispatched' + outbox row),
which only an App instance can acknowledge. A pure token / bridge
seat (no declared App seat) could never see the task in its queue.
Fix: the dispatch lane is chosen by the assignee's declared seat
route - a native App platform registration means App-routed; any
other seat is claim-routed and its tasks stay queued.

Defect 2 - rework state gate: request_rework rejected QUEUED tasks
as not started but let DISPATCHED ones through, flagging
rework_pending and bumping the version of a task that had never
been worked on. Fix: DISPATCHED is rejected like QUEUED, before any
event or update is written (zero side effects). The seat event path
never had a rework kind; a forged one must stay rejected.
"""

import unittest

from v5_seats import SeatRegistry, SeatError
from test_coordinator_rework import Base


class TestDefectFixes(Base):
    def setUp(self):
        super().setUp()
        # tok: a pure token seat (bridge-style platform declaration)
        self.tok_id, self.tok = self.make_agent(name="tok")
        # stale: an App seat whose instance went offline long ago
        self.stale_id, self.stale = self.make_agent(name="stale")
        for m in (self.tok_id, self.stale_id):
            self.client.tool_text(
                self.owner, "agent_channel_add_member",
                {"channel_id": self.chan_a, "agent_id": m})
        self.store.seat_register(self.tok_id, "tok-bridge",
                                 platform="server")
        self.store.seat_register(self.stale_id, "stale-app",
                                 platform="ios")
        with self.store._lock:
            self.store._conn.execute(
                "UPDATE seat_instances SET last_seen=0, state='offline'"
                " WHERE agent_id=?", (self.stale_id,))
            self.store._conn.commit()
        self.grant()

    # -- helpers ------------------------------------------------------
    def _start(self, agent_id, reviewer=None):
        args = {"project_id": "proj-x", "goal": "g", "agent": agent_id,
                "cloud_channel_id": self.chan_a}
        if reviewer:
            args["reviewer"] = reviewer
        is_err, res = self.call(self.coord, "start_task", args)
        self.assertFalse(is_err, self.msg(res))
        return res["task"]

    def _dispatch_rows(self, tid):
        return self.store._conn.execute(
            "SELECT COUNT(*) c FROM app_seat_dispatches WHERE task_id=?",
            (tid,)).fetchone()["c"]

    def _task(self, tid):
        return self.store.get_task(tid)

    def _event_kinds(self, tid):
        return [e["kind"] for e in self.store.task_events(tid, limit=100)]

    # -- defect 1: routing ---------------------------------------------
    def test_claim_lane_task_reaches_agent_queue(self):
        task = self._start(self.tok_id)
        tid = task["task_id"]
        self.assertEqual(task["state"], "queued")
        self.assertEqual(self._dispatch_rows(tid), 0)
        is_err, res = self.call(self.tok, "list_my_tasks", {})
        self.assertFalse(is_err, self.msg(res))
        self.assertIn(tid, [t["task_id"] for t in res["tasks"]])
        is_err, res = self.call(self.tok, "claim_task", {"task_id": tid})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(res["task"]["state"], "claimed")

    def test_app_lane_still_dispatches(self):
        task = self._start(self.dev_id)
        tid = task["task_id"]
        self.assertEqual(task["state"], "dispatched")
        self.assertEqual(self._dispatch_rows(tid), 1)
        SeatRegistry(self.store).acknowledge(self.dev_id, tid)
        self.assertEqual(self._task(tid)["state"], "queued")

    def test_stale_app_declaration_still_app_lane(self):
        # Routing keys off the declared route, not liveness: an App
        # seat that is currently offline still owns the dispatch lane.
        task = self._start(self.stale_id)
        self.assertEqual(task["state"], "dispatched")
        self.assertEqual(self._dispatch_rows(task["task_id"]), 1)

    def test_sweep_never_lanes_claim_tasks(self):
        task = self.store.create_task(
            "proj-x", "orphan", self.tok_id, "tok",
            channel_id=self.chan_a)
        tid = task["task_id"]
        swept = SeatRegistry(self.store).sweep_pending_dispatches()
        self.assertEqual(self._dispatch_rows(tid), 0)
        self.assertEqual(self._task(tid)["state"], "queued")
        # and it is still claimable afterwards
        is_err, res = self.call(self.tok, "claim_task", {"task_id": tid})
        self.assertFalse(is_err, self.msg(res))

    # -- defect 2: rework gate ------------------------------------------
    def _assert_rework_rejected_clean(self, tid):
        before = self._task(tid)
        kinds_before = self._event_kinds(tid)
        is_err, res = self.call(
            self.coord, "request_rework",
            {"task_id": tid, "reason": "too early",
             "expected_version": before["version"]})
        self.assertTrue(is_err, self.msg(res))
        self.assertIn("尚未开始", self.msg(res))
        after = self._task(tid)
        self.assertEqual(after["version"], before["version"])
        self.assertEqual(after["state"], before["state"])
        self.assertFalse(after["rework_pending"])
        self.assertEqual(self._event_kinds(tid), kinds_before)

    def test_rework_rejected_on_queued_task(self):
        task = self._start(self.tok_id)
        self.assertEqual(task["state"], "queued")
        self._assert_rework_rejected_clean(task["task_id"])

    def test_rework_rejected_on_dispatched_task(self):
        # The exact production case: dispatched, never claimed,
        # correct expected_version - must still be refused.
        task = self._start(self.dev_id)
        self.assertEqual(task["state"], "dispatched")
        self._assert_rework_rejected_clean(task["task_id"])

    def test_event_path_cannot_request_rework(self):
        task = self._start(self.tok_id)
        tid = task["task_id"]
        with self.assertRaises(SeatError):
            SeatRegistry(self.store).apply_task_event(
                self.tok_id,
                {"task_id": tid, "seq": 1, "kind": "rework",
                 "actor": self.tok_id, "payload": {}})
        self.assertFalse(self._task(tid)["rework_pending"])

    # -- defect 1+2: claim-lane rework loop ------------------------------
    def test_claim_lane_rework_loop(self):
        # a reviewer puts the submitted work into REVIEWING, the state
        # where a rework request executes a new round
        task = self._start(self.tok_id, reviewer=self.rev_id)
        tid = task["task_id"]
        is_err, res = self.call(self.tok, "claim_task", {"task_id": tid})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(
            self.tok, "submit_result",
            {"task_id": tid, "summary": "v1", "branch": "work/x"})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(
            self.coord, "request_rework",
            {"task_id": tid, "reason": "needs changes"})
        self.assertFalse(is_err, self.msg(res))
        task = res["task"]
        self.assertEqual(task["state"], "queued")
        self.assertEqual(task["round"], 2)
        # no dispatch row was ever created for the claim lane
        self.assertEqual(self._dispatch_rows(tid), 0)
        # and the assignee can pick the new round straight up
        is_err, res = self.call(self.tok, "claim_task", {"task_id": tid})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(res["task"]["state"], "claimed")


if __name__ == "__main__":
    unittest.main()
