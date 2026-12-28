# Reproduction + regression tests for the Manus acceptance failures
# F1-F6 on feat/coordinator-p0. Each test encodes the REQUIRED behaviour;
# on the pre-fix code the F-tests fail (that is the reproduction).
import json
import threading
import unittest

import platform
from platform import Store
from test_platform import ServerMixin


class Base(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.coord_id, self.coord = self.make_agent(scope="coordinator",
                                                    name="coord")
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.rev_id, self.rev = self.make_agent(name="rev")
        self.bdev_id, self.bdev = self.make_agent(name="bdev")
        _, _, a = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "chan-a"})
        _, _, b = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "chan-b"})
        self.chan_a, self.chan_b = a["id"], b["id"]
        for cid, members in ((self.chan_a, (self.dev_id, self.rev_id)),
                             (self.chan_b, (self.bdev_id,))):
            for m in members:
                self.client.tool_text(
                    self.owner, "agent_channel_add_member",
                    {"channel_id": cid, "agent_id": m})
        # These suites exercise the App dispatch lane (their flows ack
        # dispatches): declare the member seats as App seats via a
        # native-platform seat registration, as the real App does.
        for aid in (self.dev_id, self.rev_id, self.bdev_id):
            self.store.seat_register(aid, aid + "-appinst", platform="ios")

    def tearDown(self):
        self.stop_server()

    def call(self, token, name, args=None):
        _, is_err, res = self.client.tool_text(token, name, args or {})
        return is_err, res

    @staticmethod
    def msg(res):
        return res if isinstance(res, str) else json.dumps(
            res, ensure_ascii=False)

    def grant(self, project="proj-x", channel=None):
        args = {"agent_id": self.coord_id, "project_id": project}
        if channel:
            args["cloud_channel_id"] = channel
        is_err, res = self.call(self.owner, "coordinator_grant", args)
        self.assertFalse(is_err, self.msg(res))
        return res

    def owner_task(self, project="proj-x", channel=None, agent=None,
                   **kw):
        args = {"project_id": project, "goal": kw.pop("goal", "build it"),
                "agent": agent or self.dev_id}
        if channel:
            args["channel_id"] = channel
        args.update(kw)
        is_err, res = self.call(self.owner, "start_task", args)
        self.assertFalse(is_err, self.msg(res))
        return res["task"]["task_id"]


class TestF1ChannelScopeLeak(Base):
    def test_channel_scoped_grant_cannot_read_other_channel_tasks(self):
        self.grant(channel=self.chan_a)
        t_b = self.owner_task(channel=self.chan_b, agent=self.bdev_id)
        t_none = self.owner_task()  # same project, no channel attribution
        # get_task must hide both
        for tid in (t_b, t_none):
            is_err, res = self.call(self.coord, "get_task",
                                    {"task_id": tid})
            self.assertTrue(is_err, f"leaked task {tid}")
            self.assertIn("任务不存在", self.msg(res))
        # list_tasks must hide both
        _, res = self.call(self.coord, "list_tasks",
                           {"project_id": "proj-x"})
        ids = [t["task_id"] for t in res["tasks"]]
        self.assertNotIn(t_b, ids)
        self.assertNotIn(t_none, ids)
        # supervision: tasks/events/instances/quotas must hide channel B
        _, snap = self.call(self.coord, "supervision_snapshot", {})
        self.assertNotIn(t_b, [t["task_id"] for t in snap["tasks"]])
        self.assertNotIn(t_b, [e["task_id"] for e in snap["events"]])
        inst_agents = {i["agent_id"] for i in snap["instances"]}
        self.assertNotIn(self.bdev_id, inst_agents)
        quota_agents = {q["agent_id"] for q in snap["quotas"]}
        self.assertNotIn(self.bdev_id, quota_agents)

    def test_channel_scoped_grant_reads_own_channel_task(self):
        self.grant(channel=self.chan_a)
        t_a = self.owner_task(channel=self.chan_a)
        is_err, res = self.call(self.coord, "get_task", {"task_id": t_a})
        self.assertFalse(is_err, self.msg(res))


class TestF2RevocationResidue(Base):
    def _dispatch_rows(self, task_id):
        return self.store._conn.execute(
            "SELECT COUNT(*) c FROM app_seat_dispatches WHERE task_id=?",
            (task_id,)).fetchone()["c"]

    def test_revoked_residue_not_redispatched_by_sweep(self):
        self.grant(channel=self.chan_a)
        is_err, res = self.call(
            self.coord, "start_task",
            {"project_id": "proj-x", "goal": "g", "agent": self.dev_id,
             "cloud_channel_id": self.chan_a})
        self.assertFalse(is_err, self.msg(res))
        tid = res["task"]["task_id"]
        # simulate the revoke-race residue exactly as the old code left
        # it: task created (state queued), enqueue never ran / row gone
        with self.store._lock:
            self.store._conn.execute(
                "DELETE FROM app_seat_dispatches WHERE task_id=?", (tid,))
            self.store._conn.execute(
                "UPDATE tasks SET state='queued' WHERE task_id=?", (tid,))
            self.store._conn.commit()
        # owner revokes the grant
        is_err, _ = self.call(
            self.owner, "coordinator_revoke",
            {"agent_id": self.coord_id, "project_id": "proj-x",
             "cloud_channel_id": self.chan_a})
        self.assertFalse(is_err)
        # startup sweep must NOT re-dispatch the now-unauthorized task
        from seats import SeatRegistry
        SeatRegistry(self.store).sweep_pending_dispatches()
        self.assertEqual(self._dispatch_rows(tid), 0)

    def test_owner_task_still_sweeps(self):
        tid = self.owner_task(channel=self.chan_a)
        with self.store._lock:
            self.store._conn.execute(
                "DELETE FROM app_seat_dispatches WHERE task_id=?", (tid,))
            self.store._conn.execute(
                "UPDATE tasks SET state='queued' WHERE task_id=?", (tid,))
            self.store._conn.commit()
        from seats import SeatRegistry
        SeatRegistry(self.store).sweep_pending_dispatches()
        self.assertEqual(self._dispatch_rows(tid), 1)

    def test_revoked_before_start_creates_nothing(self):
        self.grant(channel=self.chan_a)
        is_err, _ = self.call(
            self.owner, "coordinator_revoke",
            {"agent_id": self.coord_id, "project_id": "proj-x",
             "cloud_channel_id": self.chan_a})
        self.assertFalse(is_err)
        before = self.store._conn.execute(
            "SELECT COUNT(*) c FROM tasks").fetchone()["c"]
        is_err, _ = self.call(
            self.coord, "start_task",
            {"project_id": "proj-x", "goal": "g", "agent": self.dev_id,
             "cloud_channel_id": self.chan_a})
        self.assertTrue(is_err)
        after = self.store._conn.execute(
            "SELECT COUNT(*) c FROM tasks").fetchone()["c"]
        self.assertEqual(before, after)


class TestF3IdempotencyRace(Base):
    def test_concurrent_same_key_same_task(self):
        barrier = threading.Barrier(2)
        results, errors = [], []

        def worker():
            store = Store(self.db, lease_seconds=7200)
            try:
                barrier.wait(timeout=10)
                row = store.create_task(
                    "proj-x", "goal", self.dev_id, "dev",
                    created_by=self.owner_id, idempotency_key="race-key-1")
                results.append(row["task_id"])
            except Exception as exc:  # noqa: BLE001
                errors.append(exc)
            finally:
                store._conn.close()

        threads = [threading.Thread(target=worker) for _ in range(2)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=30)
        self.assertEqual(errors, [])
        self.assertEqual(len(results), 2)
        self.assertEqual(results[0], results[1],
                         "same idempotency key produced two tasks")
        count = self.store._conn.execute(
            "SELECT COUNT(*) c FROM tasks WHERE project_id='proj-x'"
        ).fetchone()["c"]
        self.assertEqual(count, 1)

    def test_same_key_different_content_conflicts(self):
        self.store.create_task("proj-x", "goal A", self.dev_id, "dev",
                               created_by=self.owner_id,
                               idempotency_key="reuse-key")
        with self.assertRaises(platform.PlatformError):
            self.store.create_task("proj-x", "goal B", self.dev_id, "dev",
                                   created_by=self.owner_id,
                                   idempotency_key="reuse-key")


class TestF4ReworkLoop(Base):
    def _ack(self, tid):
        # the App seat acknowledges the dispatch: task returns to queued
        from seats import SeatRegistry
        SeatRegistry(self.store).acknowledge(self.dev_id, tid)

    def _submitted_task(self):
        self.grant()
        is_err, res = self.call(
            self.coord, "start_task",
            {"project_id": "proj-x", "goal": "g", "agent": self.dev_id,
             "reviewer": self.rev_id, "cloud_channel_id": self.chan_a})
        self.assertFalse(is_err, self.msg(res))
        tid = res["task"]["task_id"]
        self._ack(tid)
        is_err, res = self.call(self.dev, "claim_task", {"task_id": tid})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(
            self.dev, "submit_result",
            {"task_id": tid, "summary": "done v1", "branch": "work/x"})
        self.assertFalse(is_err, self.msg(res))
        return tid

    def test_rework_executes_new_round_with_dispatch(self):
        tid = self._submitted_task()
        is_err, res = self.call(self.coord, "request_rework",
                                {"task_id": tid, "reason": "needs changes"})
        self.assertFalse(is_err, self.msg(res))
        task = res["task"]
        self.assertEqual(task["state"], "queued")
        self.assertEqual(task["round"], 2)
        self.assertFalse(task["rework_pending"])
        # persistent dispatch for the new round: row reset to pending
        row = self.store._conn.execute(
            "SELECT status FROM app_seat_dispatches WHERE task_id=?",
            (tid,)).fetchone()
        self.assertIsNotNone(row)
        self.assertEqual(row["status"], "pending")
        # auditable as a rework start, not as a reviewer verdict
        kinds = [e["kind"] for e in self.store.task_events(tid, limit=50)]
        self.assertIn("rework_started", kinds)
        self.assertNotIn("verdict", kinds)
        # the loop closes: dev re-claims, resubmits, reviewer approves,
        # owner still makes the final call
        self._ack(tid)
        is_err, res = self.call(self.dev, "claim_task", {"task_id": tid})
        self.assertFalse(is_err, self.msg(res))
        self.call(self.dev, "submit_result",
                  {"task_id": tid, "summary": "done v2", "branch": "work/x"})
        _, mine = self.call(self.rev, "list_my_tasks", {})
        review_id = mine["tasks"][0]["task_id"]
        self.call(self.rev, "claim_task", {"task_id": review_id})
        self.call(self.rev, "submit_result",
                  {"task_id": review_id, "summary": "ok",
                   "verdict": "approve"})
        _, res = self.call(self.owner, "get_task", {"task_id": tid})
        self.assertEqual(res["task"]["state"], "approved")
        # the coordinator cannot close it: decide_task is owner-only and
        # the rework never impersonated a verdict or a final decision
        is_err, _ = self.call(self.coord, "decide_task",
                              {"task_id": tid, "action": "done",
                               "reason": "coordinator trying to close"})
        self.assertTrue(is_err)


class TestF5ListAgents(Base):
    def test_coordinator_list_agents_scoped(self):
        self.grant(channel=self.chan_a)
        is_err, res = self.call(self.coord, "list_agents", {})
        self.assertFalse(is_err, self.msg(res))
        ids = {a["agent_id"] for a in res["agents"]}
        self.assertIn(self.dev_id, ids)
        self.assertIn(self.rev_id, ids)
        self.assertNotIn(self.bdev_id, ids)

    def test_owner_list_agents_all(self):
        is_err, res = self.call(self.owner, "list_agents", {})
        self.assertFalse(is_err, self.msg(res))
        ids = {a["agent_id"] for a in res["agents"]}
        self.assertIn(self.bdev_id, ids)


class TestF6SourceAndAggregates(Base):
    def test_source_message_must_belong_to_channel(self):
        self.grant()
        _, m = self.call(self.owner, "agent_channel_post",
                         {"channel_id": self.chan_b, "text": "in B"})
        is_err, res = self.call(
            self.coord, "start_task",
            {"project_id": "proj-x", "goal": "g", "agent": self.dev_id,
             "cloud_channel_id": self.chan_a,
             "source_message_id": m["id"]})
        self.assertTrue(is_err)
        self.assertIn("频道", self.msg(res))

    def test_project_grant_claim_aggregates_complete(self):
        self.grant()  # project-wide, no channel on the grant
        tid = self.owner_task(channel=self.chan_a)
        _, m = self.call(self.owner, "agent_channel_post",
                         {"channel_id": self.chan_a, "text": "please reply"})
        is_err, claim = self.call(
            self.dev, "agent_channel_claim",
            {"channel_id": self.chan_a, "message_id": m["id"],
             "instance": "i1", "origin": True})
        self.assertFalse(is_err, self.msg(claim))
        _, snap = self.call(self.coord, "supervision_snapshot", {})
        chan_ids = {c["channel_id"] for c in snap["claims"]}
        self.assertIn(self.chan_a, chan_ids)

    def test_cross_project_isolation(self):
        self.grant()
        t_y = self.owner_task(project="proj-y", channel=self.chan_a)
        _, snap = self.call(self.coord, "supervision_snapshot", {})
        self.assertNotIn(t_y, [t["task_id"] for t in snap["tasks"]])
        self.assertNotIn(t_y, [e["task_id"] for e in snap["events"]])
        is_err, _ = self.call(self.coord, "get_task", {"task_id": t_y})
        self.assertTrue(is_err)


if __name__ == "__main__":
    unittest.main()


class TestF2ExecutionGates(Base):
    def test_revocation_blocks_ack_and_claim(self):
        self.grant(channel=self.chan_a)
        is_err, res = self.call(
            self.coord, "start_task",
            {"project_id": "proj-x", "goal": "g", "agent": self.dev_id,
             "cloud_channel_id": self.chan_a})
        self.assertFalse(is_err, self.msg(res))
        tid = res["task"]["task_id"]
        is_err, _ = self.call(
            self.owner, "coordinator_revoke",
            {"agent_id": self.coord_id, "project_id": "proj-x",
             "cloud_channel_id": self.chan_a})
        self.assertFalse(is_err)
        # seat ack is blocked and the outbox row is marked blocked
        from seats import SeatRegistry, SeatError
        with self.assertRaises(SeatError):
            SeatRegistry(self.store).acknowledge(self.dev_id, tid)
        row = self.store._conn.execute(
            "SELECT status FROM app_seat_dispatches WHERE task_id=?",
            (tid,)).fetchone()
        self.assertEqual(row["status"], "blocked")
        # claim is blocked too (task is queued again after the ack path)
        is_err, res = self.call(self.dev, "claim_task", {"task_id": tid})
        self.assertTrue(is_err)
        self.assertIn("撤销", self.msg(res))


class TestF3PrincipalIsolation(Base):
    def test_same_key_different_principals_isolated(self):
        a = self.store.create_task("proj-x", "goal", self.dev_id, "dev",
                                   created_by="principal-a",
                                   idempotency_key="shared-key")
        b = self.store.create_task("proj-x", "goal", self.dev_id, "dev",
                                   created_by="principal-b",
                                   idempotency_key="shared-key")
        self.assertNotEqual(a["task_id"], b["task_id"])
        again = self.store.create_task("proj-x", "goal", self.dev_id,
                                       "dev", created_by="principal-a",
                                       idempotency_key="shared-key")
        self.assertEqual(again["task_id"], a["task_id"])


class TestF4ReviewInvalidation(Base):
    def _reviewing_task(self):
        self.grant()
        is_err, res = self.call(
            self.coord, "start_task",
            {"project_id": "proj-x", "goal": "g", "agent": self.dev_id,
             "reviewer": self.rev_id, "cloud_channel_id": self.chan_a})
        self.assertFalse(is_err, self.msg(res))
        tid = res["task"]["task_id"]
        from seats import SeatRegistry
        SeatRegistry(self.store).acknowledge(self.dev_id, tid)
        self.call(self.dev, "claim_task", {"task_id": tid})
        self.call(self.dev, "submit_result",
                  {"task_id": tid, "summary": "v1", "branch": "work/x"})
        _, mine = self.call(self.rev, "list_my_tasks", {})
        review_id = mine["tasks"][0]["task_id"]
        return tid, review_id

    def test_rework_cancels_open_review(self):
        tid, review_id = self._reviewing_task()
        is_err, res = self.call(self.coord, "request_rework",
                                {"task_id": tid, "reason": "redo"})
        self.assertFalse(is_err, self.msg(res))
        review = self.store._row(review_id)
        self.assertEqual(review["state"], "cancelled")
        kinds = [e["kind"]
                 for e in self.store.task_events(review_id, limit=20)]
        self.assertIn("review_invalidated", kinds)
        # the reviewer no longer sees it and cannot act on it
        _, mine = self.call(self.rev, "list_my_tasks", {})
        self.assertEqual(mine["tasks"], [])
        is_err, _ = self.call(self.rev, "claim_task",
                              {"task_id": review_id})
        self.assertTrue(is_err)

    def test_cancel_review_child_moves_parent_to_needs_decision(self):
        tid, review_id = self._reviewing_task()
        self.assertEqual(self.store._row(tid)["state"], "reviewing")
        is_err, res = self.call(self.coord, "cancel_task",
                                {"task_id": review_id, "reason": "drop review"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(review_id)["state"], "cancelled")
        self.assertEqual(self.store._row(tid)["state"], "needs_decision")
        is_err, res = self.call(self.coord, "decide_task",
                                {"task_id": tid, "action": "done",
                                 "reason": "test close"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(tid)["state"], "done")

    def test_cancel_one_of_two_reviews_keeps_parent_reviewing(self):
        tid, review_id = self._reviewing_task()
        self.store._conn.execute(
            "INSERT INTO tasks(task_id,project_id,kind,parent_id,assignee_id,"
            "reviewer_id,title,goal,state,version,attempt,created_at,updated_at)"
            " VALUES('review2','proj-x','review',?,? ,?,'Review2','g','queued',1,0,0,0)",
            (tid, self.rev_id, self.rev_id))
        self.store._conn.commit()
        is_err, res = self.call(self.coord, "cancel_task",
                                {"task_id": review_id, "reason": "drop one"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(tid)["state"], "reviewing")
        is_err, res = self.call(self.coord, "cancel_task",
                                {"task_id": "review2", "reason": "drop last"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(tid)["state"], "needs_decision")
