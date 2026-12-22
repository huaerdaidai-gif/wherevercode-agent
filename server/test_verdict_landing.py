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

    def test_parent_flip_before_begin_atomic_refused_atomically(self):
        # Deterministic race (review 2026-12-23 r2 blocker 1): the
        # parent leaves REVIEWING between the pre-checks and
        # BEGIN IMMEDIATE. The verdict must 409 from inside the write
        # transaction: child stays claimed, no verdict/verdict_ignored
        # event, parent untouched apart from the flip itself.
        rev_id, rev = self.make_seat(name="rev")
        _, _, tid = self.work_in_review()
        rid = self.dispatch_review(tid, rev_id)
        self.call(rev, "claim_task", {"task_id": rid})
        orig_begin = self.store._begin_atomic
        flipped = []

        def flipping_begin():
            if not flipped:
                flipped.append(True)
                self.store._conn.execute(
                    "UPDATE tasks SET state='approved' WHERE task_id=?",
                    (tid,))
                self.store._conn.commit()
            return orig_begin()

        self.store._begin_atomic = flipping_begin
        try:
            is_err, res = self.call(rev, "submit_result", {
                "task_id": rid, "verdict": "changes_requested",
                "summary": "race"})
        finally:
            self.store._begin_atomic = orig_begin
        self.assertTrue(flipped)
        self.assertTrue(is_err, self.msg(res))
        child = self.store._row(rid)
        self.assertEqual(child["state"], "claimed")
        self.assertIsNone(child["verdict"])
        parent = self.store._row(tid)
        self.assertEqual(parent["state"], "approved")
        self.assertIsNone(parent["verdict"])
        self.assertEqual(len(self.events(rid, "verdict")), 0)
        self.assertEqual(len(self.events(tid, "verdict_ignored")), 0)
        self.assertEqual(len(self.events(rid, "verdict_refused")), 1)

    def test_public_pool_changes_requested_wakes_original_claimer(self):
        # Review 2026-12-23 r2 blocker 2: an unassigned public-pool
        # parent (assignee_id NULL) must still wake the original
        # claimer saved in reserved_for_id on changes_requested.
        from awm.webhook_wake_outbox import WebhookWakeOutbox

        class FakeEngine:
            def __init__(self, registered):
                self.registered = set(registered)
                self.task_calls = []

            def is_registered(self, agent_id):
                return agent_id in self.registered

            def ingest_task(self, *, task, kind="dispatch", round_no=0):
                self.task_calls.append((task, kind, round_no))
                return {"accepted": True,
                        "event_id": "ev-" + task["task_id"],
                        "duplicate": False}

        rev_id, rev = self.make_seat(name="rev")
        dev_id, _, tid = self.work_in_review()
        self.store._conn.execute(
            "UPDATE tasks SET assignee_id=NULL, assignee_name=NULL"
            " WHERE task_id=?", (tid,))
        self.store._conn.commit()
        engine = FakeEngine(registered=(dev_id,))
        self.store.attach_wake_outbox(
            WebhookWakeOutbox(self.store, engine))
        rid = self.dispatch_review(tid, rev_id)
        self.call(rev, "claim_task", {"task_id": rid})
        is_err, res = self.call(rev, "submit_result", {
            "task_id": rid, "verdict": "changes_requested",
            "summary": "fix it"})
        self.assertFalse(is_err, self.msg(res))
        parent = self.store._row(tid)
        self.assertEqual((parent["state"], parent["round"]),
                         ("queued", 2))
        self.assertEqual(parent["reserved_for_id"], dev_id)
        rows = [dict(r) for r in self.store._conn.execute(
            "SELECT * FROM webhook_wake_dispatches WHERE ref_id=?",
            (tid,)).fetchall()]
        self.assertEqual(len(rows), 1, rows)
        self.assertEqual(rows[0]["target_agent_id"], dev_id)
        self.assertEqual(rows[0]["kind"], "rework")
        self.assertEqual(len(engine.task_calls), 1)
        payload, kind, round_no = engine.task_calls[0]
        self.assertEqual((kind, round_no), ("rework", 2))
        self.assertEqual(payload["reserved_for_id"], dev_id)

    def test_coordinator_dispatch_review_kind_and_validation(self):
        # Coordinator path (create_task_coordinated) must carry
        # kind/parent/assigned_reviewer/bound_generation too, and
        # refuse without a grant or for the executor (non-blocking
        # observation, review 2026-12-23 r2).
        rev_id, rev = self.make_seat(name="rev")
        dev_id, _, tid = self.work_in_review()
        coord_id, coord = self.make_seat(
            scopes=("agent", "coordinator"), name="coord")
        # No grant yet: coordinator dispatch is refused.
        is_err, res = self.call(coord, "start_task", {
            "project_id": "proj-pool", "goal": "正式审查",
            "kind": "review", "parent_task_id": tid, "agent": rev_id})
        self.assertTrue(is_err, self.msg(res))
        self.grant(coord_id)
        is_err, res = self.call(coord, "start_task", {
            "project_id": "proj-pool", "goal": "正式审查",
            "kind": "review", "parent_task_id": tid, "agent": rev_id})
        self.assertFalse(is_err, self.msg(res))
        rid = res["task"]["task_id"]
        row = self.store._row(rid)
        self.assertEqual(row["kind"], "review")
        self.assertEqual(row["parent_id"], tid)
        self.assertEqual(row["assignee_id"], rev_id)
        self.assertEqual(row["assigned_reviewer_id"], rev_id)
        self.assertEqual(row["bound_generation"],
                         self.store._row(tid)["attempt"])
        # Executor cannot be dispatched to review own work.
        is_err, res = self.call(coord, "start_task", {
            "project_id": "proj-pool", "goal": "自审",
            "kind": "review", "parent_task_id": tid, "agent": dev_id})
        self.assertTrue(is_err, self.msg(res))
        # Parent not in reviewing: dispatch fails closed.
        queued_id = self.start(self.owner, agent=dev_id)
        is_err, res = self.call(coord, "start_task", {
            "project_id": "proj-pool", "goal": "早审",
            "kind": "review", "parent_task_id": queued_id,
            "agent": rev_id})
        self.assertTrue(is_err, self.msg(res))


if __name__ == "__main__":
    unittest.main()
