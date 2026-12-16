# Approval identity P0 (2026-12-16): actual reviewer lands on task row.
import unittest
from platform import PlatformError
from test_public_pool import PoolBase, SHA_A

class TestReviewerIdentity(PoolBase):
    def flow(self, reviewer=None, verdict="approve", forge=False):
        dev_id, dev = self.make_seat(name="dev")
        kw = {"agent": dev_id}
        if reviewer: kw["reviewer"] = reviewer[0]
        tid = self.start(self.owner, **kw)
        self.call(dev, "claim_task", {"task_id": tid})
        self.call(dev, "submit_result", {"task_id": tid, "summary": "done",
                  "branch": "work/x", "commit": SHA_A})
        review = self.store.review_of(tid)
        return tid, review

    def verdict(self, tok, rid, verdict="approve", **extra):
        args = {"task_id": rid, "verdict": verdict, "summary": "ok"}
        args.update(extra)
        return self.call(tok, "submit_result", args)

    def test_designated_approve_records_actual(self):
        rev_id, rev = self.make_seat(name="rev")
        tid, review = self.flow(reviewer=(rev_id, rev))
        self.call(rev, "claim_task", {"task_id": review["task_id"]})
        # Forged identity params are rejected outright (unknown param).
        is_err, res = self.verdict(rev, review["task_id"],
                                   reviewer_id="forged", reviewer_name="forged")
        self.assertTrue(is_err)
        is_err, res = self.verdict(rev, review["task_id"])
        self.assertFalse(is_err, self.msg(res))
        row = self.store._row(tid)
        self.assertEqual((row["state"], row["reviewer_id"], row["reviewer_name"]),
                         ("approved", rev_id, "rev"))
        self.assertIsNotNone(row["reviewed_at"])
        ev = self.events(tid, "approved")[0]
        self.assertEqual(ev["actor_id"], row["reviewer_id"])
        rrow = self.store._row(review["task_id"])
        self.assertEqual(rrow["reviewer_id"], rev_id)

    def test_public_pool_self_claim_no_verdict_rights(self):
        # Pool claim (even coordinator scope+grant) is not approval
        # authorization: both verdicts rejected, state unchanged.
        coord_id, coord = self.make_seat(scopes=("agent", "coordinator"), name="coord")
        self.grant(coord_id)
        tid, review = self.flow()
        self.call(coord, "claim_task", {"task_id": review["task_id"]})
        for v in ("approve", "changes_requested"):
            is_err, res = self.verdict(coord, review["task_id"], v)
            self.assertTrue(is_err, (v, self.msg(res)))
        row = self.store._row(tid)
        self.assertEqual((row["state"], row["verdict"]), ("reviewing", None))
        # Coordinator formally dispatches this seat as reviewer:
        # assigned_reviewer set, then verdict lands verified.
        c = self.store._conn
        c.execute("UPDATE tasks SET assigned_reviewer_id=?,"
                  " assigned_reviewer_name='coord' WHERE task_id IN (?,?)",
                  (coord_id, tid, review["task_id"])); c.commit()
        is_err, res = self.verdict(coord, review["task_id"], "changes_requested")
        self.assertFalse(is_err, self.msg(res))
        row = self.store._row(tid)
        self.assertEqual((row["reviewer_id"], row["approval_validity"]),
                         (coord_id, "verified"))

    def test_missing_actor_fails_closed(self):
        rev_id, rev = self.make_seat(name="rev")
        tid, review = self.flow(reviewer=(rev_id, rev))
        self.call(rev, "claim_task", {"task_id": review["task_id"]})
        with self.assertRaises(PlatformError):
            self.store.submit_verdict(review["task_id"], "", "", "approve", "ok")
        self.assertEqual(self.store._row(tid)["state"], "reviewing")
        self.assertIsNone(self.store._row(tid)["verdict"])

    def test_rollback_on_event_failure(self):
        rev_id, rev = self.make_seat(name="rev")
        tid, review = self.flow(reviewer=(rev_id, rev))
        _, claim = self.call(rev, "claim_task", {"task_id": review["task_id"]})
        orig = self.store._event
        def boom(*a, **k):
            if len(a) > 2 and a[2] == "approved":
                raise RuntimeError("disk full")
            return orig(*a, **k)
        self.store._event = boom
        try:
            with self.assertRaises(RuntimeError):
                self.store.submit_verdict(
                    review["task_id"], rev_id, "rev", "approve", "ok",
                    execution_generation=claim.get("execution_generation"),
                    execution_nonce=claim.get("execution_nonce"))
        finally:
            self.store._event = orig
        row = self.store._row(tid)
        self.assertEqual(row["state"], "reviewing")
        self.assertIsNone(row["verdict"])
        self.assertEqual(self.store._row(review["task_id"])["state"], "claimed")

    def test_repeat_verdict_rejected(self):
        rev_id, rev = self.make_seat(name="rev")
        tid, review = self.flow(reviewer=(rev_id, rev))
        self.call(rev, "claim_task", {"task_id": review["task_id"]})
        self.verdict(rev, review["task_id"])
        is_err, _ = self.verdict(rev, review["task_id"])
        self.assertTrue(is_err)
        self.assertEqual(self.store._row(tid)["reviewer_id"], rev_id)

    def test_backfill_from_audit_and_unknown_stays_null(self):
        c = self.store._conn
        c.execute("UPDATE tasks SET reviewer_id=NULL, reviewer_name=NULL,"
                  " reviewed_at=NULL WHERE task_id IN"
                  " (SELECT task_id FROM tasks LIMIT 0)")
        now = 1000.0
        for tid, actor in (("hist-known", "xiaodou"), ("hist-unknown", None)):
            c.execute("INSERT INTO tasks (task_id, project_id, kind, title,"
                      " goal, state, verdict, created_at, updated_at)"
                      " VALUES (?,?,?,?,?,?,?,?,?)",
                      (tid, "p", "work", "t", "g", "approved", "approve", now, now))
            if actor:
                c.execute("INSERT INTO task_events (task_id, at, who, kind,"
                          " text, actor_id) VALUES (?,?,?,?,?,?)",
                          (tid, now + 5, "小豆", "approved", "ok", actor))
        c.commit()
        self.store._backfill_reviewer_identity()
        row = self.store._row("hist-known")
        self.assertEqual((row["reviewer_id"], row["reviewer_name"],
                          row["reviewed_at"]), ("xiaodou", "小豆", now + 5))
        self.assertIsNone(self.store._row("hist-unknown")["reviewer_id"])
        # Unauthorized historical approval flagged, events preserved.
        flagged = self.store._flag_unauthorized_approvals()
        self.assertIn("hist-known", flagged)
        row = self.store._row("hist-known")
        self.assertEqual((row["state"], row["approval_validity"]),
                         ("approved", "pending_verification"))
        self.assertEqual(len(self.events("hist-known", "approved")), 1)

    def test_historical_verdict_no_reviewer_no_actor_pending(self):
        # GPT P0-1: verdict present, reviewer NULL, no actor event =>
        # approval_validity pending_verification (approve + changes),
        # idempotent, events preserved.
        c = self.store._conn
        now = 2000.0
        for tid, state, verdict in (
                ("hist-noactor-approve", "approved", "approve"),
                ("hist-noactor-changes", "changes_requested",
                 "changes_requested")):
            c.execute("INSERT INTO tasks (task_id, project_id, kind, title,"
                      " goal, state, verdict, created_at, updated_at)"
                      " VALUES (?,?,?,?,?,?,?,?,?)",
                      (tid, "p", "work", "t", "g", state, verdict, now, now))
            c.execute("INSERT INTO task_events (task_id, at, who, kind,"
                      " text, actor_id) VALUES (?,?,?,?,?,NULL)",
                      (tid, now + 5, "unknown", state, "legacy"))
        c.commit()
        self.store._backfill_reviewer_identity()
        for _ in range(2):  # idempotent
            flagged = self.store._flag_unauthorized_approvals()
            for tid in ("hist-noactor-approve", "hist-noactor-changes"):
                self.assertIn(tid, flagged)
                row = self.store._row(tid)
                self.assertIsNone(row["reviewer_id"])
                self.assertEqual(row["approval_validity"],
                                 "pending_verification")
        self.assertEqual(len(self.events("hist-noactor-approve",
                                         "approved")), 1)
        self.assertEqual(len(self.events("hist-noactor-changes",
                                         "changes_requested")), 1)

if __name__ == "__main__":
    unittest.main()
