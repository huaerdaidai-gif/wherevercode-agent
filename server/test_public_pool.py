# Public task pool (Funk ruling 2026-12-06, task c616dda3):
# start_task's agent/reviewer become optional - an omitted agent puts
# the task in the public queue (any seat, first come first served), an
# omitted reviewer puts its review child in the public review pool
# (coordinator-scope seats only, never the executor). Plus the
# one-active-task-per-seat hard rule: a seat holding a claimed,
# unfinished task is refused any further claim until it submits or
# releases. Reuses the live-server harness from test_platform.
import json
import sqlite3
import threading
import unittest
import uuid

import platform
from platform import Store, PlatformError
from test_platform import ServerMixin

SHA_A = "a" * 40


def _uid(prefix):
    return prefix + "-" + uuid.uuid4().hex[:12]


class PoolBase(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()

    def tearDown(self):
        self.stop_server()

    def make_seat(self, scopes=("agent",), name=None):
        agent_id = _uid("agent")
        token = "v5_" + uuid.uuid4().hex + uuid.uuid4().hex[:11]
        self.store.create_agent(agent_id, name or agent_id, token,
                                list(scopes), [])
        return agent_id, token

    def call(self, tok, name, args=None):
        _, is_err, res = self.client.tool_text(tok, name, args or {})
        return is_err, res

    @staticmethod
    def msg(res):
        return res if isinstance(res, str) else json.dumps(
            res, ensure_ascii=False)

    def start(self, tok, **kw):
        args = {"project_id": "proj-pool", "goal": "do the thing"}
        args.update(kw)
        is_err, res = self.call(tok, "start_task", args)
        self.assertFalse(is_err, self.msg(res))
        return res["task"]["task_id"]

    def grant(self, agent_id, project_id="proj-pool", chan=None):
        # Project grant (r2/r3 contract): a channel-less pool task
        # is visible/claimable only to project-wide grant holders,
        # so tests whose intent is the pool flow itself grant the
        # claiming seats first. The seat must hold coordinator scope
        # to receive a grant (coordinator_grant enforces that).
        args = {"agent_id": agent_id, "project_id": project_id}
        if chan is not None:
            args["cloud_channel_id"] = chan
        is_err, res = self.call(self.owner, "coordinator_grant", args)
        self.assertFalse(is_err, self.msg(res))

    def my_tasks(self, tok):
        is_err, res = self.call(tok, "list_my_tasks")
        self.assertFalse(is_err, self.msg(res))
        return res["tasks"]

    def events(self, task_id, kind=None):
        rows = self.store.task_events(task_id, limit=200)
        if kind:
            rows = [r for r in rows if r["kind"] == kind]
        return rows

    def snap(self, task_id):
        # Full-row snapshot: version, assignee/assigned_reviewer/
        # claimed_by, state/dispatch fields, pool_claimed - a
        # rejected operation must leave every column untouched.
        row = self.store._row(task_id)
        return None if row is None else dict(row)

    def dispatch_snap(self):
        # Whole app_seat_dispatches table: a rejected reassign must
        # not create, supersede, cancel or re-pend any dispatch row.
        rows = self.store._conn.execute(
            "SELECT * FROM app_seat_dispatches ORDER BY task_id"
        ).fetchall()
        return [dict(r) for r in rows]


class TestPublicWorkPool(PoolBase):
    def test_public_task_claimed_by_undesignated_seat_full_flow(self):
        rev_id, rev = self.make_seat(name="rev")
        task_id = self.start(self.owner, reviewer=rev_id)   # no agent
        row = self.store._row(task_id)
        self.assertIsNone(row["assignee_id"])
        self.assertEqual(row["state"], "queued")
        # r3 channel-less fail-closed: the pool task carries no
        # channel, so only project-wide grant holders see/claim it -
        # the two racing seats are granted for proj-pool first.
        seat_a_id, seat_a = self.make_seat(
            scopes=("agent", "coordinator"), name="seat-a")
        seat_b_id, seat_b = self.make_seat(
            scopes=("agent", "coordinator"), name="seat-b")
        self.grant(seat_a_id)
        self.grant(seat_b_id)
        # Visible to in-scope seats, marked as a pool task.
        for tok in (seat_a, seat_b):
            mine = [t for t in self.my_tasks(tok)
                    if t["task_id"] == task_id]
            self.assertEqual(len(mine), 1)
            self.assertTrue(mine[0]["public_pool"])
        # First come first served: seat B (nobody's designee) claims.
        is_err, res = self.call(seat_b, "claim_task", {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))
        row = self.store._row(task_id)
        self.assertEqual(row["assignee_id"], seat_b_id)   # claim binds
        self.assertEqual(row["claimed_by_id"], seat_b_id)
        # The loser gets an explicit already-claimed error.
        is_err, res = self.call(seat_a, "claim_task", {"task_id": task_id})
        self.assertTrue(is_err)
        self.assertIn("领走", self.msg(res))
        # The flow completes through the designated reviewer as usual.
        is_err, res = self.call(seat_b, "submit_result", {
            "task_id": task_id, "summary": "done", "branch": "work/x",
            "commit": SHA_A})
        self.assertFalse(is_err, self.msg(res))
        review = self.store.review_of(task_id)
        self.assertEqual(review["assignee_id"], rev_id)
        is_err, res = self.call(rev, "claim_task",
                                {"task_id": review["task_id"]})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(rev, "submit_result", {
            "task_id": review["task_id"], "verdict": "approve",
            "summary": "ok"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(task_id)["state"], "approved")

    def test_designated_task_not_visible_to_other_seats(self):
        dev_id, dev = self.make_seat(name="dev")
        other_id, other = self.make_seat(name="other")
        task_id = self.start(self.owner, agent=dev_id)
        self.assertIn(task_id, [t["task_id"] for t in self.my_tasks(dev)])
        self.assertNotIn(task_id,
                         [t["task_id"] for t in self.my_tasks(other)])

    def test_coordinator_dispatches_public_task(self):
        coord_id, coord = self.make_seat(scopes=("agent", "coordinator"),
                                         name="coord")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "pool-chan"})
        chan = created["id"]
        is_err, res = self.call(self.owner, "coordinator_grant", {
            "agent_id": coord_id, "project_id": "proj-pool",
            "cloud_channel_id": chan})
        self.assertFalse(is_err, self.msg(res))
        # No agent, no reviewer, and the (nonexistent) assignee cannot
        # be a channel member: the coordinated create must still land.
        task_id = self.start(coord, cloud_channel_id=chan)
        row = self.store._row(task_id)
        self.assertIsNone(row["assignee_id"])
        self.assertEqual(row["state"], "queued")


class TestPublicReviewPool(PoolBase):
    def _pool_review(self, executor_scopes=("agent", "coordinator")):
        """A submitted no-reviewer task and its unbound review child."""
        lead_id, lead = self.make_seat(scopes=executor_scopes, name="lead")
        task_id = self.start(self.owner, agent=lead_id)   # no reviewer
        is_err, res = self.call(lead, "claim_task", {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(lead, "submit_result", {
            "task_id": task_id, "summary": "done", "branch": "work/x",
            "commit": SHA_A})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(task_id)["state"], "reviewing")
        review = self.store.review_of(task_id)
        self.assertIsNotNone(review)
        self.assertIsNone(review["assignee_id"])
        return task_id, review["task_id"], (lead_id, lead)

    def test_unbound_review_visible_in_lists(self):
        _, review_id, (lead_id, lead) = self._pool_review()
        plain_id, plain = self.make_seat(
            scopes=("agent", "coordinator"), name="plain")
        # r3 channel-less fail-closed: the unbound review carries no
        # channel, so only project-wide grant holders see it in lists.
        self.grant(lead_id)
        self.grant(plain_id)
        for tok in (lead, plain):
            self.assertIn(review_id,
                          [t["task_id"] for t in self.my_tasks(tok)])

    def test_pool_review_self_claim_rejected_assigned_can(self):
        task_id, review_id, (lead_id, lead) = self._pool_review()
        # The executor holds coordinator scope, so only the self-review
        # fence can be what refuses this claim.
        is_err, res = self.call(lead, "claim_task", {"task_id": review_id})
        self.assertTrue(is_err)
        self.assertIn("防自审", self.msg(res))
        self.assertEqual(
            len(self.events(review_id, "claim_refused_self_review")), 1)
        # Ordinary seat self-claim rejected (xiaodou a124c11e).
        _, plain = self.make_seat(name="plain")
        is_err, res = self.call(plain, "claim_task", {"task_id": review_id})
        self.assertTrue(is_err)
        self.assertIn("自领", self.msg(res))
        # Coordinator controlled claim via real API: scope+grant
        # formally self-assigns, then verdict is authorized.
        coord2_id, coord2 = self.make_seat(scopes=("agent", "coordinator"),
                                           name="coord2")
        self.grant(coord2_id)
        is_err, res = self.call(coord2, "claim_task",
                                {"task_id": review_id})
        self.assertFalse(is_err, self.msg(res))
        row = self.store._row(review_id)
        self.assertEqual(row["assigned_reviewer_id"], coord2_id)
        self.assertEqual(row["pool_claimed"], 0)
        is_err, res = self.call(coord2, "submit_result", {
            "task_id": review_id, "verdict": "approve", "summary": "协调领取审查通过"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(task_id)["state"], "approved")
        self.assertEqual(self.store._row(task_id)["reviewer_id"], coord2_id)

    def test_coordinator_reassign_review_formal_assign_e2e(self):
        # Formal assign entry, real API only (no DB patching):
        # coordinator reassigns pool review to a plain reviewer,
        # who then claims and rules.
        task_id, review_id, _ = self._pool_review()
        coord_id, coord = self.make_seat(scopes=("agent", "coordinator"),
                                         name="coord3")
        self.grant(coord_id)
        rev_id, rev = self.make_seat(name="rev2")
        is_err, res = self.call(rev, "claim_task", {"task_id": review_id})
        self.assertTrue(is_err)
        is_err, res = self.call(coord, "reassign_task", {
            "task_id": review_id, "agent": rev_id, "reason": "正式指派审查"})
        self.assertFalse(is_err, self.msg(res))
        row = self.store._row(review_id)
        self.assertEqual(row["assigned_reviewer_id"], rev_id)
        self.assertEqual(row["pool_claimed"], 0)
        is_err, res = self.call(rev, "claim_task", {"task_id": review_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(rev, "submit_result", {
            "task_id": review_id, "verdict": "changes_requested",
            "summary": "指派审查打回"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(task_id)["reviewer_id"], rev_id)
        ev = self.events(review_id, "reassigned")
        self.assertEqual(len(ev), 1)
        self.assertEqual(ev[0]["actor_id"], coord_id)

    def test_reassign_review_to_executor_rejected(self):
        task_id, review_id, (lead_id, lead) = self._pool_review()
        coord_id, coord = self.make_seat(scopes=("agent", "coordinator"),
                                         name="coord4")
        self.grant(coord_id)
        before_parent, before_review = self.snap(task_id), self.snap(review_id)
        before_dispatch = self.dispatch_snap()
        is_err, res = self.call(coord, "reassign_task", {
            "task_id": review_id, "agent": lead_id, "reason": "指派原执行者"})
        self.assertTrue(is_err)
        self.assertIn("原执行者", self.msg(res))
        row = self.store._row(review_id)
        self.assertIsNone(row["assignee_id"])
        self.assertIsNone(row["assigned_reviewer_id"])
        self.assertEqual(self.events(review_id, "reassigned"), [])
        self.assertEqual(self.snap(task_id), before_parent)
        self.assertEqual(self.snap(review_id), before_review)
        self.assertEqual(self.dispatch_snap(), before_dispatch)

    def test_reassign_review_to_claimed_by_executor_rejected(self):
        # Pool work claimed (not designated): parent assignee stays
        # empty, claimed_by is the executor. Assigning the review
        # to that executor must be rejected, not create a dead task.
        lead_id, lead = self.make_seat(
            scopes=("agent", "coordinator"), name="claim-lead")
        self.grant(lead_id)
        task_id = self.start(self.owner)  # pool, no designated agent
        is_err, res = self.call(lead, "claim_task", {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(lead, "submit_result", {
            "task_id": task_id, "summary": "done", "branch": "work/x",
            "commit": SHA_A})
        self.assertFalse(is_err, self.msg(res))
        # Simulate assignee later changed away from the executor;
        # claimed_by still names who actually delivered.
        other_id, _other = self.make_seat(name="later-assignee")
        self.store._conn.execute(
            "UPDATE tasks SET assignee_id=? WHERE task_id=?",
            (other_id, task_id))
        self.store._conn.commit()
        parent = self.store._row(task_id)
        self.assertEqual(parent["claimed_by_id"], lead_id)
        self.assertNotEqual(parent["assignee_id"], lead_id)
        review_id = self.store.review_of(task_id)["task_id"]
        coord_id, coord = self.make_seat(
            scopes=("agent", "coordinator"), name="coord5")
        self.grant(coord_id)
        before_parent, before_review = self.snap(task_id), self.snap(review_id)
        before_dispatch = self.dispatch_snap()
        is_err, res = self.call(coord, "reassign_task", {
            "task_id": review_id, "agent": lead_id,
            "reason": "指派原领取者"})
        self.assertTrue(is_err)
        self.assertIn("原执行者", self.msg(res))
        row = self.store._row(review_id)
        self.assertIsNone(row["assignee_id"])
        self.assertIsNone(row["assigned_reviewer_id"])
        self.assertEqual(self.events(review_id, "reassigned"), [])
        self.assertEqual(self.snap(task_id), before_parent)
        self.assertEqual(self.snap(review_id), before_review)
        self.assertEqual(self.dispatch_snap(), before_dispatch)

    def test_reassign_orphan_review_rejected(self):
        task_id, review_id, _ = self._pool_review()
        # Orphan setup only: parent row gone, self-review can no
        # longer be disproven, assignment must fail closed.
        self.store._conn.execute(
            "DELETE FROM tasks WHERE task_id=?", (task_id,))
        self.store._conn.commit()
        rev_id, _rev = self.make_seat(name="orphan-rev")
        coord_id, coord = self.make_seat(
            scopes=("agent", "coordinator"), name="coord6")
        self.grant(coord_id)
        before_review = self.snap(review_id)
        before_dispatch = self.dispatch_snap()
        is_err, res = self.call(coord, "reassign_task", {
            "task_id": review_id, "agent": rev_id,
            "reason": "指派孤儿审查单"})
        self.assertTrue(is_err)
        self.assertIn("父任务", self.msg(res))
        row = self.store._row(review_id)
        self.assertIsNone(row["assignee_id"])
        self.assertIsNone(row["assigned_reviewer_id"])
        self.assertEqual(self.events(review_id, "reassigned"), [])
        self.assertEqual(self.snap(review_id), before_review)
        self.assertIsNone(self.snap(task_id))
        self.assertEqual(self.dispatch_snap(), before_dispatch)

class TestOneActiveTaskRule(PoolBase):
    def test_busy_seat_refused_public_and_designated(self):
        dev_id, dev = self.make_seat(scopes=("agent", "coordinator"),
                                     name="dev")
        # r3 channel-less fail-closed: the pool task below carries
        # no channel, so the seat needs a project-wide grant for
        # the scope gate to pass and the busy gate to be the one
        # that fires.
        self.grant(dev_id)
        held_id = self.start(self.owner, agent=dev_id)
        is_err, res = self.call(dev, "claim_task", {
            "task_id": held_id, "attempt_id": "busy-first"})
        self.assertFalse(is_err, self.msg(res))
        public_id = self.start(self.owner)                    # pool task
        is_err, res = self.call(dev, "claim_task", {"task_id": public_id})
        self.assertTrue(is_err)
        self.assertIn("在办单", self.msg(res))
        self.assertEqual(
            len(self.events(public_id, "claim_refused_busy")), 1)
        designated_id = self.start(self.owner, agent=dev_id)  # designated
        is_err, res = self.call(dev, "claim_task",
                                {"task_id": designated_id})
        self.assertTrue(is_err)
        self.assertIn("在办单", self.msg(res))
        self.assertEqual(
            len(self.events(designated_id, "claim_refused_busy")), 1)
        # Re-claiming the held task itself is NOT a new claim: the
        # idempotent replay of the first claim returns, no busy refusal.
        is_err, res = self.call(dev, "claim_task", {
            "task_id": held_id, "attempt_id": "busy-first"})
        self.assertFalse(is_err, self.msg(res))

    def test_release_then_can_claim(self):
        dev_id, dev = self.make_seat(scopes=("agent", "coordinator"),
                                     name="dev")
        # r3: the pool task below is channel-less; grant first.
        self.grant(dev_id)
        held_id = self.start(self.owner, agent=dev_id)
        is_err, res = self.call(dev, "claim_task", {"task_id": held_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(dev, "release_task", {
            "task_id": held_id, "reason": "先放下"})
        self.assertFalse(is_err, self.msg(res))
        nxt_id = self.start(self.owner)                       # pool task
        is_err, res = self.call(dev, "claim_task", {"task_id": nxt_id})
        self.assertFalse(is_err, self.msg(res))

    def test_submit_then_can_claim(self):
        dev_id, dev = self.make_seat(scopes=("agent", "coordinator"),
                                     name="dev")
        # r3: the pool task below is channel-less; grant first.
        self.grant(dev_id)
        rev_id, _ = self.make_seat(name="rev")
        held_id = self.start(self.owner, agent=dev_id, reviewer=rev_id)
        is_err, res = self.call(dev, "claim_task", {"task_id": held_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(dev, "submit_result", {
            "task_id": held_id, "summary": "done", "branch": "work/x",
            "commit": SHA_A})
        self.assertFalse(is_err, self.msg(res))
        nxt_id = self.start(self.owner)
        is_err, res = self.call(dev, "claim_task", {"task_id": nxt_id})
        self.assertFalse(is_err, self.msg(res))

    def test_held_review_also_blocks(self):
        # Holding a claimed REVIEW counts as the one active task too.
        dev_id, dev = self.make_seat(name="dev")
        coord_id, coord = self.make_seat(scopes=("agent", "coordinator"),
                                         name="coord")
        # r3: the pool task below is channel-less; grant first so
        # the scope gate passes and the busy gate is what fires.
        self.grant(coord_id)
        task_id = self.start(self.owner, agent=dev_id, reviewer=coord_id)
        is_err, res = self.call(dev, "claim_task", {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(dev, "submit_result", {
            "task_id": task_id, "summary": "done", "branch": "work/x",
            "commit": SHA_A})
        self.assertFalse(is_err, self.msg(res))
        review = self.store.review_of(task_id)
        is_err, res = self.call(coord, "claim_task",
                                {"task_id": review["task_id"]})
        self.assertFalse(is_err, self.msg(res))
        nxt_id = self.start(self.owner)
        is_err, res = self.call(coord, "claim_task", {"task_id": nxt_id})
        self.assertTrue(is_err)
        self.assertIn("在办单", self.msg(res))


class TestConcurrentPoolClaim(unittest.TestCase):
    def test_two_seats_race_one_public_task_exactly_one_wins(self):
        import os
        import tempfile
        tmp = tempfile.TemporaryDirectory()
        db = os.path.join(tmp.name, "race.db")
        s1 = Store(db)
        s2 = Store(db)
        try:
            for store, aid in ((s1, "seat-1"), (s2, "seat-2")):
                store.create_agent(aid, aid, "v5_" + uuid.uuid4().hex,
                                   ["agent", "coordinator"], [])
                # r3 channel-less fail-closed: the raced pool task
                # carries no channel, so both racers need a
                # project-wide grant for "proj" or neither could
                # claim at all.
                store.grant_coordinator("owner", aid, "proj")
            task = s1.create_task("proj", "race me", None, None,
                                  created_by="owner")
            barrier = threading.Barrier(2)
            results = {}

            def race(store, aid, name):
                barrier.wait(timeout=10)
                try:
                    out = store.claim_task(task["task_id"], aid, name,
                                           attempt_id="race-" + aid)
                    results[aid] = ("ok", out)
                except PlatformError as exc:
                    results[aid] = ("err", exc)

            threads = [threading.Thread(target=race, args=(s1, "seat-1", "one")),
                       threading.Thread(target=race, args=(s2, "seat-2", "two"))]
            for t in threads:
                t.start()
            for t in threads:
                t.join(timeout=30)
            outcomes = sorted(v[0] for v in results.values())
            self.assertEqual(outcomes, ["err", "ok"], results)
            loser = [v[1] for v in results.values() if v[0] == "err"][0]
            self.assertEqual(loser.code, "task_state_claimed")
            row = s1._row(task["task_id"])
            self.assertEqual(row["state"], "claimed")
            self.assertEqual(row["attempt"], 1)
            self.assertIn(row["claimed_by_id"], ("seat-1", "seat-2"))
        finally:
            s1.close()
            s2.close()
            tmp.cleanup()


OLD_TASKS_DDL = """
CREATE TABLE tasks (
  task_id TEXT PRIMARY KEY, project_id TEXT NOT NULL,
  kind TEXT NOT NULL, parent_id TEXT,
  assignee_id TEXT NOT NULL, assignee_name TEXT NOT NULL,
  reviewer_id TEXT, reviewer_name TEXT,
  title TEXT NOT NULL, goal TEXT NOT NULL, state TEXT NOT NULL,
  round INTEGER NOT NULL DEFAULT 1, max_rounds INTEGER NOT NULL DEFAULT 3,
  lease_until REAL,
  summary TEXT, branch TEXT, commit_sha TEXT, pr_url TEXT,
  verdict TEXT, feedback TEXT, decision_reason TEXT,
  claimed_by_id TEXT, claimed_by_name TEXT,
  reserved_for_id TEXT, reserved_until REAL,
  delivery_total_pages INTEGER NOT NULL DEFAULT 0,
  delivery_pages INTEGER NOT NULL DEFAULT 0,
  delivery_truncated INTEGER NOT NULL DEFAULT 0,
  delivery_files TEXT,
  version INTEGER NOT NULL DEFAULT 1,
  attempt INTEGER NOT NULL DEFAULT 0, attempt_id TEXT,
  bound_generation INTEGER,
  generation_nonce TEXT,
  last_nonce_activity_at REAL,
  last_nonce_rotation_at REAL,
  nonce_epoch INTEGER NOT NULL DEFAULT 0,
  cancel_pending INTEGER NOT NULL DEFAULT 0,
  created_at REAL NOT NULL, updated_at REAL NOT NULL);
CREATE INDEX idx_tasks_state ON tasks(state, created_at);
CREATE INDEX idx_tasks_assignee ON tasks(assignee_id, state);
"""


class TestAssigneeNullableMigration(unittest.TestCase):
    def test_pre_pool_database_migrates(self):
        import os
        import tempfile
        tmp = tempfile.TemporaryDirectory()
        db = os.path.join(tmp.name, "old.db")
        raw = sqlite3.connect(db)
        raw.executescript(OLD_TASKS_DDL)
        raw.execute(
            "INSERT INTO tasks (task_id, project_id, kind, assignee_id,"
            " assignee_name, title, goal, state, created_at, updated_at)"
            " VALUES ('oldtask1', 'proj', 'work', 'dev', 'Dev', 't', 'g',"
            " 'queued', 1.0, 1.0)")
        raw.commit()
        raw.close()
        store = Store(db)
        try:
            info = {r[1]: r[3] for r in store._conn.execute(
                "PRAGMA table_info(tasks)").fetchall()}
            self.assertEqual(info["assignee_id"], 0)     # NOT NULL relaxed
            self.assertEqual(info["assignee_name"], 0)
            row = store._row("oldtask1")                  # data preserved
            self.assertEqual(row["assignee_id"], "dev")
            idx = {r[1] for r in store._conn.execute(
                "PRAGMA index_list(tasks)").fetchall()}
            self.assertIn("idx_tasks_state", idx)         # indexes rebuilt
            self.assertIn("idx_tasks_assignee", idx)
            task = store.create_task("proj", "pool me", None, None,
                                     created_by="owner")
            self.assertIsNone(task["assignee_id"])
            self.assertEqual(task["state"], "queued")
        finally:
            store.close()
            tmp.cleanup()


class TestPoolScopeR2(PoolBase):
    """r2 scope gates (ChatGPT c7042996 changes_requested) + Funk
    '多路' principle (2026-12-06): every path that puts a task into
    CLAIMED passes the same three gates - one active task per seat,
    project/channel scope, self-review - through the shared
    _claim_gates / _rework_gates, never a per-path copy."""

    def setUp(self):
        super().setUp()
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "pool-chan"})
        self.chan = created["id"]
        _, _, created2 = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "other-chan"})
        self.other_chan = created2["id"]

    def add_member(self, chan, agent_id):
        is_err, res = self.call(self.owner, "agent_channel_add_member",
                                {"channel_id": chan, "agent_id": agent_id})
        self.assertFalse(is_err, self.msg(res))

    def grant(self, agent_id, project_id="proj-pool", chan=None):
        args = {"agent_id": agent_id, "project_id": project_id}
        if chan is not None:
            args["cloud_channel_id"] = chan
        is_err, res = self.call(self.owner, "coordinator_grant", args)
        self.assertFalse(is_err, self.msg(res))

    def start_channeled(self, tok, **kw):
        args = {"project_id": "proj-pool", "goal": "do the thing",
                "cloud_channel_id": self.chan}
        args.update(kw)
        is_err, res = self.call(tok, "start_task", args)
        self.assertFalse(is_err, self.msg(res))
        return res["task"]["task_id"]

    def flag_rework(self, task_id):
        self.store._update(task_id, state="needs_decision",
                           rework_pending=1)
        self.store._conn.commit()
        return self.store._row(task_id)["version"]

    def test_pool_hidden_from_other_channel_and_claim_refused(self):
        # Items 1+2: cross-project/channel pool metadata never leaks
        # into another scope's list, and the claim is refused + audited.
        member_id, member = self.make_seat(name="member")
        outsider_id, outsider = self.make_seat(name="outsider")
        self.add_member(self.chan, member_id)
        self.add_member(self.other_chan, outsider_id)
        task_id = self.start_channeled(self.owner)  # pool work, channeled
        self.assertNotIn(
            task_id, [t["task_id"] for t in self.my_tasks(outsider)])
        self.assertIn(
            task_id, [t["task_id"] for t in self.my_tasks(member)])
        coord_id, coord = self.make_seat(
            scopes=("agent", "coordinator"), name="coord")
        self.grant(coord_id, chan=self.chan)
        self.assertIn(
            task_id, [t["task_id"] for t in self.my_tasks(coord)])
        is_err, res = self.call(outsider, "claim_task",
                                {"task_id": task_id})
        self.assertTrue(is_err)
        self.assertIn("授权范围", self.msg(res))
        self.assertEqual(
            len(self.events(task_id, "claim_refused_scope")), 1)
        is_err, res = self.call(member, "claim_task",
                                {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))

    def test_pool_review_cross_project_coordinator_refused(self):
        # Item 3, via the auto-created review child: only a
        # coordinator granted for THIS project+channel may claim it.
        lead_id, lead = self.make_seat(name="lead")
        self.add_member(self.chan, lead_id)
        task_id = self.start_channeled(self.owner, agent=lead_id)
        is_err, res = self.call(lead, "claim_task", {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(lead, "submit_result", {
            "task_id": task_id, "summary": "done", "branch": "work/x",
            "commit": SHA_A})
        self.assertFalse(is_err, self.msg(res))
        review = self.store.review_of(task_id)
        self.assertIsNotNone(review)
        self.assertIsNone(review["assignee_id"])
        self.assertEqual(review["channel_id"], self.chan)
        other_id, other = self.make_seat(
            scopes=("agent", "coordinator"), name="other-coord")
        self.grant(other_id, project_id="proj-other")
        is_err, res = self.call(other, "claim_task",
                                {"task_id": review["task_id"]})
        self.assertTrue(is_err)
        self.assertIn("自领", self.msg(res))
        self.assertEqual(
            len(self.events(review["task_id"],
                            "claim_refused_review_not_authorized")), 1)
        coord_id, coord = self.make_seat(
            scopes=("agent", "coordinator"), name="coord")
        self.grant(coord_id, chan=self.chan)
        # In-scope coordinator controlled claim succeeds (formal).
        is_err, res = self.call(coord, "claim_task",
                                {"task_id": review["task_id"]})
        self.assertFalse(is_err, self.msg(res))

    def _legacy_claimed_review(self, claimant_id, claimant):
        # Simulate a pre-gate public-pool claim: coordinator/ordinary
        # seat holds the review, pool_claimed=1, no assigned
        # reviewer stamped on review or parent.
        lead_id, lead = self.make_seat(name="lead")
        self.add_member(self.chan, lead_id)
        task_id = self.start_channeled(self.owner, agent=lead_id)
        is_err, res = self.call(lead, "claim_task", {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(lead, "submit_result", {
            "task_id": task_id, "summary": "done", "branch": "work/x",
            "commit": SHA_A})
        self.assertFalse(is_err, self.msg(res))
        review = self.store.review_of(task_id)
        with self.store._lock:
            self.store._conn.execute(
                "UPDATE tasks SET state='claimed', assignee_id=?,"
                " claimed_by_id=?, pool_claimed=1,"
                " assigned_reviewer_id=NULL, assigned_reviewer_name=NULL,"
                " lease_until=strftime('%s','now')+7200,"
                " last_nonce_activity_at=strftime('%s','now')-3600"
                " WHERE task_id=?",
                (claimant_id, claimant_id, review["task_id"]))
            self.store._conn.execute(
                "UPDATE tasks SET assigned_reviewer_id=NULL,"
                " assigned_reviewer_name=NULL WHERE task_id=?",
                (task_id,))
            self.store._conn.commit()
        return task_id, review["task_id"]

    def test_legacy_coordinator_review_rotation_self_assigns(self):
        # a6b09fb7: claimed before the gate, verdict was rejected
        # review_not_authorized. Rotation claim self-assigns.
        coord_id, coord = self.make_seat(
            scopes=("agent", "coordinator"), name="coord")
        self.grant(coord_id, chan=self.chan)
        task_id, review_id = self._legacy_claimed_review(coord_id, coord)
        is_err, res = self.call(coord, "claim_task",
                                {"task_id": review_id,
                                 "attempt_id": "legacy-rotate-1"})
        self.assertFalse(is_err, self.msg(res))
        self.assertTrue(res.get("nonce_rotated"), self.msg(res))
        row = self.store._row(review_id)
        self.assertEqual(row["assigned_reviewer_id"], coord_id)
        self.assertEqual(row["pool_claimed"], 0)
        self.assertEqual(
            self.store._row(task_id)["assigned_reviewer_id"], coord_id)
        self.assertEqual(len(self.events(
            review_id, "review_legacy_self_assigned")), 1)
        is_err, res = self.call(coord, "submit_result", {
            "task_id": review_id, "verdict": "approve",
            "summary": "ok", "attempt_id": "legacy-verdict-1",
            "execution_generation": res["execution_generation"],
            "execution_nonce": res["execution_nonce"]})
        self.assertFalse(is_err, self.msg(res))

    def test_legacy_ordinary_review_rotation_no_self_assign(self):
        seat_id, seat = self.make_seat(name="ordinary")
        task_id, review_id = self._legacy_claimed_review(seat_id, seat)
        is_err, res = self.call(seat, "claim_task",
                                {"task_id": review_id,
                                 "attempt_id": "legacy-rotate-2"})
        self.assertFalse(is_err, self.msg(res))
        row = self.store._row(review_id)
        self.assertIsNone(row["assigned_reviewer_id"])
        self.assertEqual(row["pool_claimed"], 1)
        is_err, res2 = self.call(seat, "submit_result", {
            "task_id": review_id, "verdict": "approve",
            "summary": "ok", "attempt_id": "legacy-verdict-2",
            "execution_generation": res["execution_generation"],
            "execution_nonce": res["execution_nonce"]})
        self.assertTrue(is_err)
        self.assertIn("审查授权", self.msg(res2))

    def test_start_rework_refused_when_busy_no_round_consumed(self):
        # Item 4: start_rework runs the same one-active-task gate in
        # its transaction; a refusal consumes no round / rework flag.
        dev_id, dev = self.make_seat(name="dev")
        rev_id, rev = self.make_seat(name="rev")
        self.add_member(self.chan, dev_id)
        self.add_member(self.chan, rev_id)
        task_id = self.start_channeled(self.owner, agent=dev_id,
                                       reviewer=rev_id)
        is_err, res = self.call(dev, "claim_task", {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(dev, "submit_result", {
            "task_id": task_id, "summary": "v1", "branch": "work/x",
            "commit": SHA_A})
        self.assertFalse(is_err, self.msg(res))
        version = self.flag_rework(task_id)
        held_id = self.start_channeled(self.owner, agent=dev_id)
        is_err, res = self.call(dev, "claim_task", {"task_id": held_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(dev, "start_rework", {
            "task_id": task_id, "expected_version": version,
            "attempt_id": "r2-busy"})
        self.assertTrue(is_err)
        self.assertIn("在办单", self.msg(res))
        self.assertEqual(
            len(self.events(task_id, "claim_refused_busy")), 1)
        row = self.store._row(task_id)
        self.assertEqual(row["round"], 1)
        self.assertEqual(row["rework_pending"], 1)
        self.assertEqual(row["state"], "needs_decision")
        is_err, res = self.call(dev, "release_task", {
            "task_id": held_id, "reason": "先放下"})
        self.assertFalse(is_err, self.msg(res))
        version = self.store._row(task_id)["version"]
        is_err, res = self.call(dev, "start_rework", {
            "task_id": task_id, "expected_version": version,
            "attempt_id": "r2-busy-2"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(res["round"], 2)

    def test_orphan_review_claim_fail_closed(self):
        # Item 5: a review whose parent is gone fails closed, even
        # for a fully authorized coordinator.
        coord_id, coord = self.make_seat(
            scopes=("agent", "coordinator"), name="coord")
        self.grant(coord_id, chan=self.chan)
        self.store._conn.execute(
            "INSERT INTO tasks (task_id, project_id, kind, parent_id,"
            " assignee_id, assignee_name, title, goal, state, round,"
            " max_rounds, channel_id, created_at, updated_at)"
            " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            ("orphan-review-1", "proj-pool", "review", "missing-parent",
             None, None, "审查：孤儿", "g", "queued", 1, 3, self.chan,
             1.0, 1.0))
        self.store._conn.commit()
        is_err, res = self.call(coord, "claim_task",
                                {"task_id": "orphan-review-1"})
        self.assertTrue(is_err)
        self.assertIn("找不到父任务", self.msg(res))
        self.assertEqual(
            len(self.events("orphan-review-1",
                            "claim_refused_orphan_review")), 1)

    def test_designated_dispatch_claim_not_blocked_by_new_gates(self):
        # 可派可领 (Funk 2026-12-06): dispatch and pool-claim are
        # parallel modes. A coordinator/owner designates a seat, that
        # seat claims its own designated task - the new pool gates
        # must never refuse the legitimate designee, even when the
        # designee is NOT a member of the task's channel and holds no
        # project grant. Same for a designated review by a plain seat.
        dev_id, dev = self.make_seat(name="dev")
        task_id = self.start_channeled(self.owner, agent=dev_id)
        is_err, res = self.call(dev, "claim_task", {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(task_id)["state"], "claimed")
        dev2_id, dev2 = self.make_seat(name="dev2")
        rev_id, rev = self.make_seat(name="rev")
        work_id = self.start_channeled(self.owner, agent=dev2_id,
                                       reviewer=rev_id)
        is_err, res = self.call(dev2, "claim_task", {"task_id": work_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(dev2, "submit_result", {
            "task_id": work_id, "summary": "done", "branch": "work/x",
            "commit": SHA_A})
        self.assertFalse(is_err, self.msg(res))
        review = self.store.review_of(work_id)
        is_err, res = self.call(rev, "claim_task",
                                {"task_id": review["task_id"]})
        self.assertFalse(is_err, self.msg(res))

    def test_replay_after_grant_revoked_refused(self):
        # Replay path: authorization precedes the idempotent replay,
        # so a claim cached before the creator grant was revoked is
        # never replayed after it (same rule as start_rework).
        coord_id, coord = self.make_seat(
            scopes=("agent", "coordinator"), name="coord")
        self.grant(coord_id, chan=self.chan)
        dev_id, dev = self.make_seat(name="dev")
        self.add_member(self.chan, dev_id)
        is_err, res = self.call(coord, "start_task", {
            "project_id": "proj-pool", "cloud_channel_id": self.chan,
            "goal": "do the thing", "agent": dev_id})
        self.assertFalse(is_err, self.msg(res))
        task_id = res["task"]["task_id"]
        is_err, res = self.call(dev, "claim_task", {
            "task_id": task_id, "attempt_id": "replay-1"})
        self.assertFalse(is_err, self.msg(res))
        self.store.revoke_coordinator(coord_id, "proj-pool", self.chan)
        is_err, res = self.call(dev, "claim_task", {
            "task_id": task_id, "attempt_id": "replay-1"})
        self.assertTrue(is_err)
        self.assertIn("授权已撤销", self.msg(res))

    def test_reassign_to_busy_seat_then_rework_refused(self):
        # Reassign path: reassign only rebinds; the rework start
        # still hits gate A in its own transaction.
        coord_id, coord = self.make_seat(
            scopes=("agent", "coordinator"), name="coord")
        self.grant(coord_id, chan=self.chan)
        dev1_id, dev1 = self.make_seat(name="dev1")
        dev2_id, dev2 = self.make_seat(name="dev2")
        self.add_member(self.chan, dev1_id)
        self.add_member(self.chan, dev2_id)
        task_id = self.start_channeled(self.owner, agent=dev1_id)
        is_err, res = self.call(dev1, "claim_task", {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(dev1, "submit_result", {
            "task_id": task_id, "summary": "v1", "branch": "work/x",
            "commit": SHA_A})
        self.assertFalse(is_err, self.msg(res))
        self.flag_rework(task_id)
        held_id = self.start_channeled(self.owner, agent=dev2_id)
        is_err, res = self.call(dev2, "claim_task", {"task_id": held_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(coord, "reassign_task", {
            "task_id": task_id, "agent": dev2_id, "reason": "转给 dev2 返工"})
        self.assertFalse(is_err, self.msg(res))
        version = self.store._row(task_id)["version"]
        is_err, res = self.call(dev2, "start_rework", {
            "task_id": task_id, "expected_version": version,
            "attempt_id": "reassign-busy"})
        self.assertTrue(is_err)
        self.assertIn("在办单", self.msg(res))
        row = self.store._row(task_id)
        self.assertEqual(row["round"], 1)
        self.assertEqual(row["rework_pending"], 1)

    def test_requeue_then_reclaim_still_gated(self):
        # Requeue path: after release + requeue the re-claim passes
        # the same gates - the outsider is still refused, the member
        # re-claims.
        member_id, member = self.make_seat(name="member")
        outsider_id, outsider = self.make_seat(name="outsider")
        self.add_member(self.chan, member_id)
        coord_id, coord = self.make_seat(
            scopes=("agent", "coordinator"), name="coord")
        self.grant(coord_id, chan=self.chan)
        task_id = self.start_channeled(self.owner, agent=member_id)
        is_err, res = self.call(member, "claim_task", {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(member, "release_task", {
            "task_id": task_id, "reason": "先放下"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(task_id)["state"],
                         "needs_decision")
        version = self.store._row(task_id)["version"]
        is_err, res = self.call(coord, "requeue_task", {
            "task_id": task_id, "reason": "重排",
            "expected_version": version})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(task_id)["state"], "queued")
        is_err, res = self.call(outsider, "claim_task",
                                {"task_id": task_id})
        self.assertTrue(is_err)
        is_err, res = self.call(member, "claim_task", {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))


class TestPoolScopeR3(PoolBase):
    """r3 scope gates (ChatGPT e11b0d02 changes_requested): the two
    remaining blockers - channel-less pool tasks fail closed, and
    the rework gate must not contradict designated dispatch."""

    def setUp(self):
        super().setUp()
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "pool-chan"})
        self.chan = created["id"]
        _, _, created2 = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "other-chan"})
        self.other_chan = created2["id"]

    def add_member(self, chan, agent_id):
        is_err, res = self.call(self.owner, "agent_channel_add_member",
                                {"channel_id": chan, "agent_id": agent_id})
        self.assertFalse(is_err, self.msg(res))

    def start_channeled(self, tok, **kw):
        args = {"project_id": "proj-pool", "goal": "do the thing",
                "cloud_channel_id": self.chan}
        args.update(kw)
        is_err, res = self.call(tok, "start_task", args)
        self.assertFalse(is_err, self.msg(res))
        return res["task"]["task_id"]

    def flag_rework(self, task_id):
        self.store._update(task_id, state="needs_decision",
                           rework_pending=1)
        self.store._conn.commit()
        return self.store._row(task_id)["version"]

    def test_channelless_pool_requires_project_grant(self):
        # Item 1: a pool task with no effective channel fails
        # closed - only a seat holding an explicit project-level
        # grant for its project may see or claim it.
        task_id = self.start(self.owner)  # no channel, no agent
        other_id, other = self.make_seat(
            scopes=("agent", "coordinator"), name="other-proj")
        self.grant(other_id, project_id="proj-other")
        self.assertNotIn(
            task_id, [t["task_id"] for t in self.my_tasks(other)])
        _, plain = self.make_seat(name="plain")
        self.assertNotIn(
            task_id, [t["task_id"] for t in self.my_tasks(plain)])
        is_err, res = self.call(other, "claim_task",
                                {"task_id": task_id})
        self.assertTrue(is_err)
        self.assertIn("授权范围", self.msg(res))
        self.assertEqual(
            len(self.events(task_id, "claim_refused_scope")), 1)
        is_err, res = self.call(plain, "claim_task",
                                {"task_id": task_id})
        self.assertTrue(is_err)
        self.assertIn("授权范围", self.msg(res))
        self.assertEqual(
            len(self.events(task_id, "claim_refused_scope")), 2)
        coord_id, coord = self.make_seat(
            scopes=("agent", "coordinator"), name="coord")
        self.grant(coord_id)  # project-wide grant for proj-pool
        self.assertIn(
            task_id, [t["task_id"] for t in self.my_tasks(coord)])
        is_err, res = self.call(coord, "claim_task",
                                {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))

    def test_designated_full_chain_claim_submit_rework_succeeds(self):
        # Item 2: a designated designee who is NOT a channel member
        # and holds no grant can claim (gate B skipped at claim) AND
        # can start rework (gate B skipped at rework) - the two
        # paths must agree, or the designee is stranded after
        # round 1. Full chain: claim -> submit -> changes_requested
        # (real verdict) -> round 2 -> approve -> request_rework ->
        # start_rework.
        dev_id, dev = self.make_seat(name="dev")
        rev_id, rev = self.make_seat(name="rev")
        task_id = self.start_channeled(self.owner, agent=dev_id,
                                       reviewer=rev_id)
        is_err, res = self.call(dev, "claim_task", {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(dev, "submit_result", {
            "task_id": task_id, "summary": "v1", "branch": "work/x",
            "commit": SHA_A})
        self.assertFalse(is_err, self.msg(res))
        review = self.store.review_of(task_id)
        is_err, res = self.call(rev, "claim_task",
                                {"task_id": review["task_id"]})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(rev, "submit_result", {
            "task_id": review["task_id"], "verdict": "changes_requested",
            "summary": "改一下"})
        self.assertFalse(is_err, self.msg(res))
        row = self.store._row(task_id)
        self.assertEqual(row["state"], "queued")
        self.assertEqual(row["round"], 2)
        self.assertEqual(row["reserved_for_id"], dev_id)
        is_err, res = self.call(dev, "claim_task", {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(dev, "submit_result", {
            "task_id": task_id, "summary": "v2", "branch": "work/x",
            "commit": SHA_A})
        self.assertFalse(is_err, self.msg(res))
        review2 = self.store.review_of(task_id)
        is_err, res = self.call(rev, "claim_task",
                                {"task_id": review2["task_id"]})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(rev, "submit_result", {
            "task_id": review2["task_id"], "verdict": "approve",
            "summary": "通过"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(task_id)["state"], "approved")
        is_err, res = self.call(self.owner, "request_rework", {
            "task_id": task_id, "reason": "再打磨一轮"})
        self.assertFalse(is_err, self.msg(res))
        row = self.store._row(task_id)
        self.assertEqual(row["rework_pending"], 1)
        self.assertEqual(row["state"], "approved")
        is_err, res = self.call(dev, "start_rework", {
            "task_id": task_id,
            "expected_version": row["version"],
            "attempt_id": "r3-designated-chain"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(res["round"], 3)
        row = self.store._row(task_id)
        self.assertEqual(row["state"], "claimed")
        self.assertEqual(row["rework_pending"], 0)

    def test_pool_origin_rework_refused_after_grant_revoked(self):
        # Item 2, pool side: a pool-origin task keeps the scope
        # re-check on rework - losing the grant between claim and
        # rework refuses it, and the refusal consumes no round
        # or rework flag.
        coord_id, coord = self.make_seat(
            scopes=("agent", "coordinator"), name="coord")
        self.grant(coord_id, chan=self.chan)
        task_id = self.start_channeled(self.owner)  # pool work
        is_err, res = self.call(coord, "claim_task",
                                {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(coord, "submit_result", {
            "task_id": task_id, "summary": "v1", "branch": "work/x",
            "commit": SHA_A})
        self.assertFalse(is_err, self.msg(res))
        version = self.flag_rework(task_id)
        self.store.revoke_coordinator(coord_id, "proj-pool", self.chan)
        is_err, res = self.call(coord, "start_rework", {
            "task_id": task_id, "expected_version": version,
            "attempt_id": "r3-pool-scope"})
        self.assertTrue(is_err)
        self.assertIn("授权范围", self.msg(res))
        self.assertEqual(
            len(self.events(task_id, "claim_refused_scope")), 1)
        row = self.store._row(task_id)
        self.assertEqual(row["round"], 1)
        self.assertEqual(row["rework_pending"], 1)
        self.assertEqual(row["state"], "needs_decision")

    def test_pool_origin_busy_seat_rework_refused_no_round_consumed(self):
        # Gate A applies to both origins: a pool-origin holder who
        # has since taken another task is refused rework, and the
        # refusal consumes no round or rework flag.
        member_id, member = self.make_seat(name="member")
        self.add_member(self.chan, member_id)
        task_id = self.start_channeled(self.owner)  # pool work
        is_err, res = self.call(member, "claim_task",
                                {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(member, "submit_result", {
            "task_id": task_id, "summary": "v1", "branch": "work/x",
            "commit": SHA_A})
        self.assertFalse(is_err, self.msg(res))
        version = self.flag_rework(task_id)
        held_id = self.start_channeled(self.owner, agent=member_id)
        is_err, res = self.call(member, "claim_task",
                                {"task_id": held_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(member, "start_rework", {
            "task_id": task_id, "expected_version": version,
            "attempt_id": "r3-pool-busy"})
        self.assertTrue(is_err)
        self.assertIn("在办单", self.msg(res))
        self.assertEqual(
            len(self.events(task_id, "claim_refused_busy")), 1)
        row = self.store._row(task_id)
        self.assertEqual(row["round"], 1)
        self.assertEqual(row["rework_pending"], 1)
        self.assertEqual(row["state"], "needs_decision")
        is_err, res = self.call(member, "release_task", {
            "task_id": held_id, "reason": "先放下"})
        self.assertFalse(is_err, self.msg(res))
        version = self.store._row(task_id)["version"]
        is_err, res = self.call(member, "start_rework", {
            "task_id": task_id, "expected_version": version,
            "attempt_id": "r3-pool-busy-2"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(res["round"], 2)


if __name__ == "__main__":
    unittest.main()
