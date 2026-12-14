"""Remediation round for the two-defect fix (ChatGPT review 0120dbdb).

1. The dispatch route is a task-level persisted declaration:
   registering an App seat AFTER creation must not re-lane a
   claim-routed task, unregistering must not strand an App-routed
   one, and enqueue carries an atomic queued-only state fence.
2. Stranded claim-routed dispatches get a formal, owner-invoked
   recovery operation - never an automatic sweep behaviour.
3. (Documented, not changed: flag-only rework on claimed / approved /
   needs_decision is the pre-existing coordinator contract.)
4. The rework outbox reset no longer swallows storage errors - a
   failure rolls the whole rework back - and revocation is judged
   by the grant record: stripping the creator's coordinator scope
   after revoking the grant must not resurrect the task.
"""

import sqlite3
import time
import unittest

from seats import SeatRegistry
from test_coordinator_rework import Base


class TestRemediation(Base):
    def setUp(self):
        super().setUp()
        self.tok_id, self.tok = self.make_agent(name="tok")
        self.client.tool_text(
            self.owner, "agent_channel_add_member",
            {"channel_id": self.chan_a, "agent_id": self.tok_id})
        self.store.seat_register(self.tok_id, "tok-bridge",
                                 platform="server")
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

    def _rows(self, tid):
        return self.store._conn.execute(
            "SELECT COUNT(*) c FROM app_seat_dispatches WHERE task_id=?",
            (tid,)).fetchone()["c"]

    def _row_status(self, tid):
        r = self.store._conn.execute(
            "SELECT status FROM app_seat_dispatches WHERE task_id=?",
            (tid,)).fetchone()
        return r["status"] if r else None

    def _task(self, tid):
        return self.store.get_task(tid)

    def _kinds(self, tid):
        return [e["kind"] for e in self.store.task_events(tid, limit=100)]

    def _sql(self, q, args=()):
        with self.store._lock:
            self.store._conn.execute(q, args)
            self.store._conn.commit()

    # -- point 1: persisted route --------------------------------------
    def test_late_app_registration_does_not_relane_claim_task(self):
        task = self._start(self.tok_id)
        tid = task["task_id"]
        self.assertEqual(self._task(tid)["dispatch_route"], "claim")
        # the assignee declares an App seat only AFTER creation
        self.store.seat_register(self.tok_id, "tok-app", platform="ios")
        swept = SeatRegistry(self.store).sweep_pending_dispatches()
        self.assertEqual(self._task(tid)["state"], "queued")
        self.assertEqual(self._rows(tid), 0)
        is_err, res = self.call(self.tok, "claim_task", {"task_id": tid})
        self.assertFalse(is_err, self.msg(res))

    def test_unregister_does_not_change_app_route(self):
        task = self._start(self.dev_id)  # dev declared ios in Base
        tid = task["task_id"]
        self.assertEqual(self._task(tid)["dispatch_route"], "app")
        self.assertEqual(task["state"], "dispatched")
        self.store.seat_unregister(self.dev_id, "dev-app")
        self.assertEqual(self._task(tid)["dispatch_route"], "app")
        self.assertEqual(self._task(tid)["state"], "dispatched")

    def test_enqueue_fence_never_flips_claimed_task(self):
        task = self._start(self.dev_id)
        tid = task["task_id"]
        SeatRegistry(self.store).acknowledge(self.dev_id, tid)
        is_err, res = self.call(self.dev, "claim_task", {"task_id": tid})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self._task(tid)["state"], "claimed")
        ok = SeatRegistry(self.store).enqueue_task(
            dict(self._task(tid)), cloud_channel_id=self.chan_a)
        self.assertFalse(ok)
        self.assertEqual(self._task(tid)["state"], "claimed")
        self.assertEqual(self._row_status(tid), "acked")

    def test_grant_id_stamped_on_coordinated_task(self):
        grants = self.store.active_grants(self.coord_id)
        self.assertEqual(len(grants), 1)
        task = self._start(self.tok_id)
        self.assertEqual(self._task(task["task_id"])["grant_id"],
                         grants[0]["grant_id"])

    # -- point 4a: revocation judged by the grant record ---------------
    def test_scope_stripping_does_not_resurrect_revoked_task(self):
        for stamp in (True, False):
            task = self._start(self.dev_id)
            tid = task["task_id"]
            # crash window: queued again, dispatch row lost
            self._sql("DELETE FROM app_seat_dispatches WHERE task_id=?",
                      (tid,))
            self._sql("UPDATE tasks SET state='queued' WHERE task_id=?",
                      (tid,))
            if not stamp:
                self._sql("UPDATE tasks SET grant_id=NULL WHERE task_id=?",
                          (tid,))
            is_err, res = self.call(
                self.owner, "coordinator_revoke",
                {"agent_id": self.coord_id, "project_id": "proj-x"})
            self.assertFalse(is_err, self.msg(res))
            # strip the coordinator scope as well: the old sweep gate
            # keyed on current scopes and would now dispatch anyway
            self._sql("UPDATE agents SET scopes='agent' WHERE id=?",
                      (self.coord_id,))
            SeatRegistry(self.store).sweep_pending_dispatches()
            self.assertEqual(self._task(tid)["state"], "queued")
            self.assertEqual(self._rows(tid), 0)
            self.assertIn("dispatch_blocked", self._kinds(tid))
            # restore for the second pass
            self._sql(
                "UPDATE agents SET scopes='agent,coordinator' WHERE id=?",
                (self.coord_id,))
            self.grant()

    # -- point 4b: rework outbox failure rolls everything back ---------
    def test_rework_outbox_failure_rolls_back(self):
        task = self._start(self.dev_id, reviewer=self.rev_id)
        tid = task["task_id"]
        SeatRegistry(self.store).acknowledge(self.dev_id, tid)
        is_err, res = self.call(self.dev, "claim_task", {"task_id": tid})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(
            self.dev, "submit_result",
            {"task_id": tid, "summary": "s", "branch": "work/x"})
        self.assertFalse(is_err, self.msg(res))
        before = self._task(tid)
        self.assertEqual(before["state"], "reviewing")
        self._sql("ALTER TABLE app_seat_dispatches"
                  " RENAME TO app_seat_dispatches_gone")
        try:
            with self.assertRaises(sqlite3.OperationalError):
                self.store.request_rework(tid, self.coord_id, "redo")
        finally:
            self._sql("ALTER TABLE app_seat_dispatches_gone"
                      " RENAME TO app_seat_dispatches")
        after = self._task(tid)
        self.assertEqual(after["state"], "reviewing")
        self.assertEqual(after["version"], before["version"])
        self.assertEqual(after["round"], before["round"])
        self.assertNotIn("rework_started", self._kinds(tid))
        self.assertNotIn("rework_requested", self._kinds(tid))

    # -- point 2: formal recovery of stranded claim dispatches ---------
    def test_recover_orphaned_dispatches(self):
        # a claim-routed task stranded by the pre-fix path
        task = self._start(self.tok_id)
        tid = task["task_id"]
        old = time.time() - 7200
        self._sql(
            "INSERT INTO app_seat_dispatches (task_id, agent_id,"
            " cloud_channel_id, status, created_at) VALUES (?,?,?,"
            "'pending',?)", (tid, self.tok_id, self.chan_a, old))
        self._sql("UPDATE tasks SET state='dispatched' WHERE task_id=?",
                  (tid,))
        # an App-routed dispatch, equally old: not recovery business
        app_task = self._start(self.dev_id)
        atid = app_task["task_id"]
        self._sql("UPDATE app_seat_dispatches SET created_at=?"
                  " WHERE task_id=?", (old, atid))
        # a young claim-routed strand: still within the grace window
        young = self._start(self.tok_id)
        yid = young["task_id"]
        self._sql(
            "INSERT INTO app_seat_dispatches (task_id, agent_id,"
            " cloud_channel_id, status, created_at) VALUES (?,?,?,"
            "'pending',?)", (yid, self.tok_id, self.chan_a, time.time()))
        self._sql("UPDATE tasks SET state='dispatched' WHERE task_id=?",
                  (yid,))

        out = self.store.recover_orphaned_dispatches()
        self.assertEqual(out["recovered"], [tid])
        self.assertEqual(self._task(tid)["state"], "queued")
        self.assertEqual(self._row_status(tid), "superseded")
        self.assertIn("dispatch_recovered", self._kinds(tid))
        self.assertEqual(self._task(atid)["state"], "dispatched")
        self.assertEqual(self._task(yid)["state"], "dispatched")
        # and the recovered task is claimable again
        is_err, res = self.call(self.tok, "claim_task", {"task_id": tid})
        self.assertFalse(is_err, self.msg(res))



class TestLegacyGrantSemantics(Base):
    """Review cb316483: legacy (grant_id IS NULL) tasks must not be
    resurrected by a later re-grant, must not be false-blocked while
    their original grant survives, and a revocation committed through
    another Store instance must be honoured immediately."""

    def setUp(self):
        super().setUp()
        self.grant()

    def _sql(self, q, args=()):
        with self.store._lock:
            self.store._conn.execute(q, args)
            self.store._conn.commit()

    def _legacy_crash_window_task(self):
        is_err, res = self.call(
            self.coord, "start_task",
            {"project_id": "proj-x", "goal": "g", "agent": self.dev_id,
             "cloud_channel_id": self.chan_a})
        self.assertFalse(is_err, self.msg(res))
        tid = res["task"]["task_id"]
        self._sql("DELETE FROM app_seat_dispatches WHERE task_id=?",
                  (tid,))
        self._sql("UPDATE tasks SET state='queued', grant_id=NULL"
                  " WHERE task_id=?", (tid,))
        return tid

    def test_new_grant_does_not_resurrect_legacy_task(self):
        tid = self._legacy_crash_window_task()
        is_err, res = self.call(
            self.owner, "coordinator_revoke",
            {"agent_id": self.coord_id, "project_id": "proj-x"})
        self.assertFalse(is_err, self.msg(res))
        # a brand-new grant for the same project must not revive it
        is_err, res = self.call(
            self.owner, "coordinator_grant",
            {"agent_id": self.coord_id, "project_id": "proj-x"})
        self.assertFalse(is_err, self.msg(res))
        SeatRegistry(self.store).sweep_pending_dispatches()
        task = self.store.get_task(tid)
        self.assertEqual(task["state"], "queued")
        rows = self.store._conn.execute(
            "SELECT COUNT(*) c FROM app_seat_dispatches WHERE task_id=?",
            (tid,)).fetchone()["c"]
        self.assertEqual(rows, 0)

    def test_surviving_original_grant_still_dispatches_legacy_task(self):
        tid = self._legacy_crash_window_task()
        SeatRegistry(self.store).sweep_pending_dispatches()
        task = self.store.get_task(tid)
        self.assertEqual(task["state"], "dispatched")

    def test_revocation_propagates_across_store_instances(self):
        from platform import Store, PlatformError
        tid = self._legacy_crash_window_task()
        other = Store(self.store.db_path)
        try:
            self.assertTrue(other.creator_grant_active(
                other.get_task(tid)))
            other.revoke_coordinator(self.coord_id, project_id="proj-x")
            # this instance reads the grant record fresh: no caching
            self.assertFalse(self.store.creator_grant_active(
                self.store.get_task(tid)))
            with self.assertRaises(PlatformError) as cm:
                self.store.claim_task(tid, self.dev_id, "dev")
            self.assertEqual(cm.exception.code, "grant_revoked")
        finally:
            other._conn.close()

if __name__ == "__main__":
    unittest.main()
