# Verdict landing (2026-12-23): dispatched review tasks must be built
# kind='review' bound to their parent (start_task previously had no
# kind at all and create_task hardcoded kind='work', so a formally
# dispatched review could never land a verdict), verdicts from the
# assigned reviewer land on the parent both ways (approve ->
# approved, changes_requested -> queued with lease cleared), and a
# non-designated verdict is refused with an audit event.
import unittest

from test_public_pool import PoolBase, SHA_A


class TestVerdictLanding(PoolBase):
    def work_in_review(self, reviewer=None):
        dev_id, dev = self.make_seat(name="dev")
        kw = {"agent": dev_id}
        if reviewer:
            kw["reviewer"] = reviewer[0]
        tid = self.start(self.owner, **kw)
        self.call(dev, "claim_task", {"task_id": tid})
        is_err, res = self.call(dev, "submit_result", {
            "task_id": tid, "summary": "done", "branch": "work/x",
            "commit": SHA_A})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(tid)["state"], "reviewing")
        return dev_id, dev, tid

    def dispatch_review(self, tid, rev_id):
        is_err, res = self.call(self.owner, "start_task", {
            "project_id": "proj-pool", "goal": "正式审查",
            "kind": "review", "parent_task_id": tid, "agent": rev_id})
        self.assertFalse(is_err, self.msg(res))
        return res["task"]["task_id"]

    def test_dispatched_review_kind_and_approve_lands(self):
        rev_id, rev = self.make_seat(name="rev")
        _, _, tid = self.work_in_review()
        rid = self.dispatch_review(tid, rev_id)
        row = self.store._row(rid)
        self.assertEqual(row["kind"], "review")
        self.assertEqual(row["parent_id"], tid)
        self.assertEqual(row["assignee_id"], rev_id)
        self.assertEqual(row["assigned_reviewer_id"], rev_id)
        self.assertEqual(row["commit_sha"], SHA_A)
        self.assertIsNotNone(row["bound_generation"])
        is_err, res = self.call(rev, "claim_task", {"task_id": rid})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(rev, "submit_result", {
            "task_id": rid, "verdict": "approve", "summary": "ok"})
        self.assertFalse(is_err, self.msg(res))
        parent = self.store._row(tid)
        self.assertEqual((parent["state"], parent["verdict"]),
                         ("approved", "approve"))
        self.assertIsNone(parent["lease_until"])
        self.assertEqual(self.store._row(rid)["state"], "done")

    def test_changes_requested_requeues_clears_lease(self):
        rev_id, rev = self.make_seat(name="rev")
        dev_id, _, tid = self.work_in_review()
        rid = self.dispatch_review(tid, rev_id)
        self.call(rev, "claim_task", {"task_id": rid})
        is_err, res = self.call(rev, "submit_result", {
            "task_id": rid, "verdict": "changes_requested",
            "summary": "fix it"})
        self.assertFalse(is_err, self.msg(res))
        parent = self.store._row(tid)
        self.assertEqual((parent["state"], parent["verdict"]),
                         ("queued", "changes_requested"))
        self.assertEqual(parent["round"], 2)
        self.assertIsNone(parent["lease_until"])
        self.assertIsNone(parent["claimed_by_id"])
        self.assertEqual(parent["assignee_id"], dev_id)
        self.assertEqual(len(self.events(tid, "rework_requeued")), 1)

    def test_spawned_review_child_carries_assigned_reviewer(self):
        rev_id, rev = self.make_seat(name="rev")
        _, _, tid = self.work_in_review(reviewer=(rev_id, rev))
        review = self.store.review_of(tid)
        self.assertEqual(review["kind"], "review")
        self.assertEqual(review["assigned_reviewer_id"], rev_id)
        self.assertEqual(review["reviewer_id"], rev_id)

    def test_non_designated_verdict_refused_and_audited(self):
        rev_id, rev = self.make_seat(name="rev")
        _, _, tid = self.work_in_review()
        rid = self.dispatch_review(tid, rev_id)
        _, intruder = self.make_seat(name="intruder")
        is_err, res = self.call(intruder, "submit_result", {
            "task_id": rid, "verdict": "approve", "summary": "me too"})
        self.assertTrue(is_err, self.msg(res))
        self.assertEqual(len(self.events(rid, "verdict_refused")), 1)
        parent = self.store._row(tid)
        self.assertEqual(parent["state"], "reviewing")
        self.assertIsNone(parent["verdict"])

    def test_review_dispatch_validation(self):
        rev_id, _ = self.make_seat(name="rev")
        dev_id, _, tid = self.work_in_review()
        # kind=review without parent
        is_err, _ = self.call(self.owner, "start_task", {
            "project_id": "proj-pool", "goal": "x", "kind": "review",
            "agent": rev_id})
        self.assertTrue(is_err)
        # parent that does not exist
        is_err, _ = self.call(self.owner, "start_task", {
            "project_id": "proj-pool", "goal": "x", "kind": "review",
            "parent_task_id": "nope", "agent": rev_id})
        self.assertTrue(is_err)
        # executor cannot review own work
        is_err, _ = self.call(self.owner, "start_task", {
            "project_id": "proj-pool", "goal": "x", "kind": "review",
            "parent_task_id": tid, "agent": dev_id})
        self.assertTrue(is_err)
        # unknown kind
        is_err, _ = self.call(self.owner, "start_task", {
            "project_id": "proj-pool", "goal": "x", "kind": "pack",
            "agent": rev_id})
        self.assertTrue(is_err)

    def test_verdict_on_non_reviewing_parent_refused(self):
        rev_id, rev = self.make_seat(name="rev")
        _, _, tid = self.work_in_review(reviewer=(rev_id, rev))
        rid = self.dispatch_review(tid, rev_id)
        # Parent leaves reviewing via the spawned child approve.
        rows = self.store._conn.execute(
            "SELECT * FROM tasks WHERE parent_id=? AND kind='review'"
            " AND task_id!=?", (tid, rid)).fetchall()
        spawned = dict(rows[0]) if rows else None
        if spawned:
            self.call(rev, "claim_task", {"task_id": spawned["task_id"]})
            is_err, res = self.call(rev, "submit_result", {
                "task_id": spawned["task_id"], "verdict": "approve",
                "summary": "ok"})
            self.assertFalse(is_err, self.msg(res))
            self.call(rev, "claim_task", {"task_id": rid})
        is_err, res = self.call(rev, "submit_result", {
            "task_id": rid, "verdict": "changes_requested",
            "summary": "late"})
        self.assertTrue(is_err, self.msg(res))
        self.assertEqual(self.store._row(tid)["verdict"], "approve")


if __name__ == "__main__":
    unittest.main()
