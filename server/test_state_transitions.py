# State-transition control plane tests (task 3b590987, 2026-12-01):
# start_rework (assignee-side, fenced, same-transaction idempotency)
# and the approved -> done "close" transition on decide_task.
# Reuses the live-server harness from test_platform (isolated temp DB).
import json
import unittest

from test_platform import ServerMixin


class TestStateTransitions(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.coord_id, self.coord = self.make_agent(scope="coordinator",
                                                    name="coord")
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.rev_id, self.rev = self.make_agent(name="rev")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "st-chan"})
        self.chan = created["id"]
        for member in (self.dev_id, self.rev_id, self.coord_id):
            self.client.tool_text(self.owner, "agent_channel_add_member",
                                  {"channel_id": self.chan, "agent_id": member})
        is_err, res = self.call(self.owner, "coordinator_grant",
                                {"agent_id": self.coord_id,
                                 "project_id": "proj-x",
                                 "cloud_channel_id": self.chan})
        self.assertFalse(is_err, self.msg(res))

    def tearDown(self):
        self.stop_server()

    def call(self, token, name, args=None):
        _, is_err, res = self.client.tool_text(token, name, args or {})
        return is_err, res

    @staticmethod
    def msg(res):
        return res if isinstance(res, str) else json.dumps(res, ensure_ascii=False)

    # -- flow helpers -----------------------------------------------------
    def start_task(self):
        is_err, res = self.call(self.owner, "start_task", {
            "project_id": "proj-x", "cloud_channel_id": self.chan,
            "goal": "do the thing", "agent": self.dev_id,
            "reviewer": self.rev_id})
        self.assertFalse(is_err, self.msg(res))
        return res["task"]["task_id"]

    def claimed_task(self):
        task_id = self.start_task()
        is_err, res = self.call(self.dev, "claim_task", {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))
        return task_id

    def submitted_task(self):
        task_id = self.claimed_task()
        is_err, res = self.call(self.dev, "submit_result", {
            "task_id": task_id, "summary": "v1 done",
            "branch": "task/x", "commit": "abc123abc123abc123abc123abc123abc123abcd"})
        self.assertFalse(is_err, self.msg(res))
        return task_id

    def approved_task(self):
        task_id = self.submitted_task()
        _, _, mine = self.client.tool_text(self.rev, "list_my_tasks", {})
        review_id = mine["tasks"][0]["task_id"]
        is_err, res = self.call(self.rev, "claim_task", {"task_id": review_id})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(self.rev, "submit_result", {
            "task_id": review_id, "verdict": "approve", "summary": "ok"})
        self.assertFalse(is_err, self.msg(res))
        row = self.store._row(task_id)
        self.assertEqual(row["state"], "approved")
        return task_id

    def flag(self, task_id, state):
        self.store._update(task_id, state=state, rework_pending=1)
        self.store._conn.commit()
        return self.store._row(task_id)["version"]

    def events(self, task_id, kind=None):
        rows = self.store._conn.execute(
            "SELECT kind, who, text FROM task_events WHERE task_id=?"
            " ORDER BY seq", (task_id,)).fetchall()
        out = [dict(r) for r in rows]
        return [e for e in out if kind is None or e["kind"] == kind]

    # -- start_rework ------------------------------------------------------
    def test_pending_rework_discoverable_only_by_assignee(self):
        tid = self.submitted_task()
        version = self.flag(tid, "needs_decision")
        err, mine = self.call(self.dev, "list_my_tasks")
        self.assertFalse(err)
        row = next(t for t in mine["tasks"] if t["task_id"] == tid)
        self.assertTrue(row["rework_pending"])
        self.assertEqual(row["version"], version)
        err, other = self.call(self.rev, "list_my_tasks")
        self.assertFalse(err)
        self.assertNotIn(tid, [t["task_id"] for t in other["tasks"]])
        err, result = self.call(self.dev, "start_rework", {
            "task_id": tid, "expected_version": version, "attempt_id": "discover-r2"})
        self.assertFalse(err, result)
        err, mine = self.call(self.dev, "list_my_tasks")
        row = next(t for t in mine["tasks"] if t["task_id"] == tid)
        self.assertEqual(row["state"], "claimed")
        self.assertFalse(row["rework_pending"])

    def test_exhausted_or_unflagged_rework_not_discoverable(self):
        tid = self.submitted_task()
        self.flag(tid, "approved")
        self.store._update(tid, round=self.store._row(tid)["max_rounds"])
        self.store._conn.commit()
        err, mine = self.call(self.dev, "list_my_tasks")
        self.assertFalse(err)
        self.assertNotIn(tid, [t["task_id"] for t in mine["tasks"]])
        self.store._update(tid, round=1, rework_pending=0)
        self.store._conn.commit()
        err, mine = self.call(self.dev, "list_my_tasks")
        self.assertFalse(err)
        self.assertNotIn(tid, [t["task_id"] for t in mine["tasks"]])

    def test_execution_generation_changes_only_on_new_claim(self):
        tid = self.start_task()
        err, result = self.call(self.dev, "claim_task", {
            "task_id": tid, "attempt_id": "first"})
        self.assertFalse(err, result)
        self.assertEqual(result["task"]["attempt"], 1)
        self.assertEqual(result["execution_generation"], 1)
        self.assertEqual(result["task"]["attempt_id"], "first")
        err, result = self.call(self.dev, "heartbeat", {
            "task_id": tid, "execution_generation": 1})
        self.assertFalse(err, result)
        self.assertEqual(self.store._row(tid)["attempt"], 1)
        self.store._update(tid, state="queued", claimed_by_id=None, lease_until=None)
        self.store._conn.commit()
        err, result = self.call(self.dev, "claim_task", {
            "task_id": tid, "attempt_id": "second"})
        self.assertFalse(err, result)
        self.assertEqual(result["task"]["attempt"], 2)
        self.assertEqual(result["execution_generation"], 2)
        self.assertEqual(result["task"]["attempt_id"], "second")
        version = self.flag(tid, "needs_decision")
        err, result = self.call(self.dev, "start_rework", {
            "task_id": tid, "expected_version": version, "attempt_id": "third"})
        self.assertFalse(err, result)
        self.assertEqual(result["task"]["attempt"], 3)
        self.assertEqual(result["execution_generation"], 3)
        self.assertEqual(result["task"]["attempt_id"], "third")

    def test_start_rework_from_needs_decision(self):
        task_id = self.submitted_task()
        version = self.flag(task_id, "needs_decision")
        is_err, res = self.call(self.dev, "start_rework", {
            "task_id": task_id, "expected_version": version,
            "attempt_id": "att-1"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(res["state"], "claimed")
        self.assertEqual(res["round"], 2)
        row = self.store._row(task_id)
        self.assertEqual(row["rework_pending"], 0)
        self.assertEqual(row["claimed_by_id"], self.dev_id)
        self.assertIsNotNone(row["lease_until"])
        ev = self.events(task_id, "rework_started")
        self.assertEqual(len(ev), 1)
        self.assertIn("branch=task/x", ev[0]["text"])
        self.assertIn("commit_sha=abc123abc123abc123abc123abc123abc123abcd", ev[0]["text"])

    def test_start_rework_replay_same_attempt_returns_first_result(self):
        task_id = self.submitted_task()
        version = self.flag(task_id, "needs_decision")
        args = {"task_id": task_id, "expected_version": version,
                "attempt_id": "att-dup"}
        is_err, first = self.call(self.dev, "start_rework", args)
        self.assertFalse(is_err, self.msg(first))
        # Replay with the SAME (now stale) version must still return the
        # first result: the idempotency check precedes the version fence.
        is_err, second = self.call(self.dev, "start_rework", args)
        self.assertFalse(is_err, self.msg(second))
        self.assertEqual(second["round"], first["round"])
        self.assertEqual(len(self.events(task_id, "rework_started")), 1)
        self.assertEqual(self.store._row(task_id)["round"], 2)

    def test_start_rework_second_attempt_after_consumed_rejected(self):
        task_id = self.submitted_task()
        version = self.flag(task_id, "needs_decision")
        is_err, _ = self.call(self.dev, "start_rework", {
            "task_id": task_id, "expected_version": version,
            "attempt_id": "att-1"})
        self.assertFalse(is_err)
        current = self.store._row(task_id)["version"]
        is_err, res = self.call(self.dev, "start_rework", {
            "task_id": task_id, "expected_version": current,
            "attempt_id": "att-2"})
        self.assertTrue(is_err)
        self.assertIn("返工标记", self.msg(res))

    def test_start_rework_stale_version_rejected(self):
        task_id = self.submitted_task()
        version = self.flag(task_id, "needs_decision")
        is_err, res = self.call(self.dev, "start_rework", {
            "task_id": task_id, "expected_version": version + 9,
            "attempt_id": "att-stale"})
        self.assertTrue(is_err)
        self.assertIn("版本已变", self.msg(res))
        self.assertEqual(self.store._row(task_id)["rework_pending"], 1)

    def test_start_rework_non_assignee_rejected(self):
        task_id = self.submitted_task()
        version = self.flag(task_id, "needs_decision")
        is_err, res = self.call(self.rev, "start_rework", {
            "task_id": task_id, "expected_version": version,
            "attempt_id": "att-other"})
        self.assertTrue(is_err)
        self.assertIn("任务不存在", self.msg(res))

    def test_start_rework_requires_fencing_args(self):
        task_id = self.submitted_task()
        self.flag(task_id, "needs_decision")
        is_err, res = self.call(self.dev, "start_rework", {"task_id": task_id})
        self.assertTrue(is_err)
        self.assertIn("attempt_id", self.msg(res))

    def test_start_rework_from_approved(self):
        task_id = self.approved_task()
        version = self.flag(task_id, "approved")
        is_err, res = self.call(self.dev, "start_rework", {
            "task_id": task_id, "expected_version": version,
            "attempt_id": "att-appr"})
        self.assertFalse(is_err, self.msg(res))
        row = self.store._row(task_id)
        self.assertEqual(row["state"], "claimed")
        self.assertIsNone(row["verdict"])

    def test_start_rework_claimed_state_rejected(self):
        task_id = self.claimed_task()
        version = self.flag(task_id, "claimed")
        is_err, res = self.call(self.dev, "start_rework", {
            "task_id": task_id, "expected_version": version,
            "attempt_id": "att-claimed"})
        self.assertTrue(is_err)
        self.assertIn("不能开启返工轮", self.msg(res))

    def test_start_rework_crash_rolls_back(self):
        task_id = self.submitted_task()
        version = self.flag(task_id, "needs_decision")
        store = self.store
        original_event = store._event

        def exploding_event(tid, who, kind, text, **kwargs):
            if kind == "rework_started":
                raise RuntimeError("simulated crash mid-transition")
            return original_event(tid, who, kind, text, **kwargs)

        store._event = exploding_event
        try:
            with self.assertRaises(RuntimeError):
                store.start_rework(task_id, self.dev_id, "dev",
                                   expected_version=version,
                                   attempt_id="att-crash")
        finally:
            store._event = original_event
        row = store._row(task_id)
        self.assertEqual(row["state"], "needs_decision")
        self.assertEqual(row["rework_pending"], 1)
        self.assertEqual(row["version"], version)
        self.assertEqual(row["round"], 1)
        idem = store._conn.execute(
            "SELECT COUNT(*) AS n FROM idempotency WHERE task_id=?"
            " AND action='start_rework'", (task_id,)).fetchone()
        self.assertEqual(idem["n"], 0)
        # And the same attempt can be retried cleanly afterwards.
        result = store.start_rework(task_id, self.dev_id, "dev",
                                    expected_version=version,
                                    attempt_id="att-crash")
        self.assertEqual(result["round"], 2)

    # -- decide close ------------------------------------------------------
    def test_close_by_coordinator(self):
        task_id = self.approved_task()
        version = self.store._row(task_id)["version"]
        is_err, res = self.call(self.coord, "decide_task", {
            "task_id": task_id, "action": "close", "reason": "收口",
            "expected_version": version,
            "expected_commit_sha":
                "abc123abc123abc123abc123abc123abc123abcd"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(res["state"], "done")
        row = self.store._row(task_id)
        self.assertEqual(row["state"], "done")
        self.assertEqual(row["verdict"], "approve")
        ev = self.events(task_id, "task_closed")
        self.assertEqual(len(ev), 1)
        self.assertEqual(ev[0]["who"], self.coord_id)

    def test_close_by_owner(self):
        task_id = self.approved_task()
        version = self.store._row(task_id)["version"]
        is_err, res = self.call(self.owner, "decide_task", {
            "task_id": task_id, "action": "close", "reason": "收口",
            "expected_version": version,
            "expected_commit_sha":
                "abc123abc123abc123abc123abc123abc123abcd"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(task_id)["state"], "done")

    def test_close_rejected_from_reviewing(self):
        task_id = self.submitted_task()
        is_err, res = self.call(self.coord, "decide_task", {
            "task_id": task_id, "action": "close", "reason": "too early"})
        self.assertTrue(is_err)
        self.assertIn("approved", self.msg(res))

    def test_close_rejected_from_needs_decision(self):
        task_id = self.submitted_task()
        self.flag(task_id, "needs_decision")
        is_err, res = self.call(self.coord, "decide_task", {
            "task_id": task_id, "action": "close", "reason": "nope"})
        self.assertTrue(is_err)

    def test_close_without_grant_not_visible(self):
        task_id = self.approved_task()
        _, other = self.make_agent(scope="coordinator", name="coord2")
        is_err, res = self.call(other, "decide_task", {
            "task_id": task_id, "action": "close", "reason": "no grant"})
        self.assertTrue(is_err)
        self.assertIn("任务不存在", self.msg(res))

    def test_decide_done_still_works(self):
        task_id = self.submitted_task()
        self.flag(task_id, "needs_decision")
        is_err, res = self.call(self.coord, "decide_task", {
            "task_id": task_id, "action": "done", "reason": "确认完成"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(task_id)["state"], "done")

    # -- rework round 2 (review 2026-12-01: four blockers) -----------------
    def test_close_requires_version_fence(self):
        task_id = self.approved_task()
        is_err, res = self.call(self.owner, "decide_task", {
            "task_id": task_id, "action": "close", "reason": "no fence",
            "expected_commit_sha":
                "abc123abc123abc123abc123abc123abc123abcd"})
        self.assertTrue(is_err)
        self.assertIn("expected_version", self.msg(res))
        self.assertEqual(self.store._row(task_id)["state"], "approved")

    def test_close_wrong_commit_sha_rejected(self):
        task_id = self.approved_task()
        version = self.store._row(task_id)["version"]
        is_err, res = self.call(self.coord, "decide_task", {
            "task_id": task_id, "action": "close", "reason": "wrong sha",
            "expected_version": version,
            "expected_commit_sha":
                "0000000000000000000000000000000000000000"})
        self.assertTrue(is_err)
        self.assertIn("不一致", self.msg(res))
        self.assertEqual(self.store._row(task_id)["state"], "approved")

    def test_close_blocked_by_rework_pending(self):
        task_id = self.approved_task()
        version = self.flag(task_id, "approved")
        is_err, res = self.call(self.coord, "decide_task", {
            "task_id": task_id, "action": "close", "reason": "swallow?",
            "expected_version": version,
            "expected_commit_sha":
                "abc123abc123abc123abc123abc123abc123abcd"})
        self.assertTrue(is_err)
        self.assertIn("返工标记", self.msg(res))
        row = self.store._row(task_id)
        self.assertEqual(row["state"], "approved")
        self.assertEqual(row["rework_pending"], 1)

    def test_start_rework_round_limit(self):
        task_id = self.submitted_task()
        row = self.store._row(task_id)
        self.store._update(task_id, round=row["max_rounds"])
        self.store._conn.commit()
        version = self.flag(task_id, "needs_decision")
        is_err, res = self.call(self.dev, "start_rework", {
            "task_id": task_id, "expected_version": version,
            "attempt_id": "att-limit"})
        self.assertTrue(is_err)
        self.assertIn("上限", self.msg(res))
        self.assertEqual(self.store._row(task_id)["state"], "needs_decision")
        self.assertEqual(self.store._row(task_id)["rework_pending"], 1)

    def test_start_rework_replay_blocked_after_grant_revoked(self):
        task_id = self.submitted_task()
        grant = self.store._conn.execute(
            "SELECT grant_id FROM coordinator_grants WHERE agent_id=?",
            (self.coord_id,)).fetchone()
        self.assertIsNotNone(grant)
        self.store._update(task_id, created_by=self.coord_id,
                           grant_id=grant["grant_id"])
        self.store._conn.commit()
        version = self.flag(task_id, "needs_decision")
        args = {"task_id": task_id, "expected_version": version,
                "attempt_id": "att-revoke"}
        is_err, res = self.call(self.dev, "start_rework", args)
        self.assertFalse(is_err, self.msg(res))
        self.flag(task_id, "needs_decision")
        self.store.revoke_coordinator(self.coord_id, "proj-x")
        is_err, res = self.call(self.dev, "start_rework", args)
        self.assertTrue(is_err)
        self.assertIn("撤销", self.msg(res))
        args2 = dict(args, attempt_id="att-revoke-2",
                     expected_version=self.store._row(task_id)["version"])
        is_err, res = self.call(self.dev, "start_rework", args2)
        self.assertTrue(is_err)
        self.assertIn("撤销", self.msg(res))

    def test_start_rework_concurrent_attempts_open_one_round(self):
        import threading
        from platform import PlatformError
        task_id = self.submitted_task()
        version = self.flag(task_id, "needs_decision")
        results = {}

        def run(key, attempt):
            try:
                results[key] = self.store.start_rework(
                    task_id, self.dev_id, "dev",
                    expected_version=version, attempt_id=attempt)
            except PlatformError as exc:
                results[key] = exc

        threads = [threading.Thread(target=run, args=("a", "att-cc-a")),
                   threading.Thread(target=run, args=("b", "att-cc-b"))]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        oks = [v for v in results.values() if not isinstance(v, Exception)]
        errs = [v for v in results.values() if isinstance(v, Exception)]
        self.assertEqual(len(oks), 1)
        self.assertEqual(len(errs), 1)
        self.assertEqual(self.store._row(task_id)["round"], 2)
        self.assertEqual(len(self.events(task_id, "rework_started")), 1)

    def test_start_rework_duplicate_publish_same_attempt(self):
        import threading
        task_id = self.submitted_task()
        version = self.flag(task_id, "needs_decision")
        args = {"task_id": task_id, "expected_version": version,
                "attempt_id": "att-dup-publish"}
        outcomes = {}

        def run(key):
            outcomes[key] = self.call(self.dev, "start_rework", args)

        threads = [threading.Thread(target=run, args=("a",)),
                   threading.Thread(target=run, args=("b",))]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        for key in ("a", "b"):
            is_err, res = outcomes[key]
            self.assertFalse(is_err, self.msg(res))
            self.assertEqual(res["round"], 2)
        self.assertEqual(self.store._row(task_id)["round"], 2)
        self.assertEqual(len(self.events(task_id, "rework_started")), 1)

    def test_cancel_task_review_child_requeues_parent(self):
        # Direct cancel_task on a review child (not cancel_review)
        # must not orphan the parent in reviewing.
        task_id = self.submitted_task()
        _, _, mine = self.client.tool_text(self.rev, "list_my_tasks", {})
        review_id = mine["tasks"][0]["task_id"]
        self.store._update(task_id, state="reviewing")
        self.store._conn.commit()
        is_err, res = self.call(self.coord, "cancel_task", {
            "task_id": review_id, "reason": "redundant review cleanup"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(review_id)["state"], "cancelled")
        parent = self.store._row(task_id)
        self.assertEqual(parent["state"], "queued")
        self.assertIsNone(parent["reviewer_id"])
        self.assertEqual(len(self.events(task_id, "review_requeued")), 1)
        # Parent is cancellable again (no orphan reviewing deadlock).
        is_err, res = self.call(self.coord, "cancel_task", {
            "task_id": task_id, "reason": "redundant cleanup"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(task_id)["state"], "cancelled")


if __name__ == "__main__":
    unittest.main()
