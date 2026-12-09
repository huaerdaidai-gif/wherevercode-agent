# Evidence-binding tests (task 3a688455 / ledger L15, 2026-12-01):
# strict argument validation, the submit-side SHA binding gate, the
# assignee-only rebind_submission correction entry, and the
# stale-review guard. Reuses the live-server harness from
# test_v5_platform (isolated temp DB).
import hashlib
import json
import threading
import unittest

from test_v5_platform import ServerMixin

SHA_A = "a" * 40
SHA_B = "b" * 40
SHA_C = "c" * 40
SUMMARY = "做完了，测试通过"


def summary_anchor(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


class Base(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.coord_id, self.coord = self.make_agent(scope="coordinator",
                                                    name="coord")
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.rev_id, self.rev = self.make_agent(name="rev")
        self.other_id, self.other = self.make_agent(name="other")

    def tearDown(self):
        self.stop_server()

    def call(self, tok, name, args=None):
        _, is_err, res = self.client.tool_text(tok, name, args or {})
        return is_err, res

    @staticmethod
    def msg(res):
        return res if isinstance(res, str) else json.dumps(
            res, ensure_ascii=False)

    # -- flow helpers -----------------------------------------------------
    def start_task(self, reviewer=True):
        args = {"project_id": "proj-x", "goal": "do the thing",
                "agent": self.dev_id}
        if reviewer:
            args["reviewer"] = self.rev_id
        is_err, res = self.call(self.owner, "start_task", args)
        self.assertFalse(is_err, self.msg(res))
        return res["task"]["task_id"]

    def claimed_task(self, reviewer=True):
        task_id = self.start_task(reviewer=reviewer)
        is_err, res = self.call(self.dev, "claim_task", {"task_id": task_id})
        self.assertFalse(is_err, self.msg(res))
        return task_id

    def unbound_reviewing_task(self):
        """The L15 shape: branch-only submit, row commit_sha stays NULL,
        task sits in reviewing and cannot be bound-closed."""
        task_id = self.claimed_task()
        is_err, res = self.call(self.dev, "submit_result", {
            "task_id": task_id, "summary": SUMMARY, "branch": "task/x"})
        self.assertFalse(is_err, self.msg(res))
        row = self.store._row(task_id)
        self.assertEqual(row["state"], "reviewing")
        self.assertIsNone(row["commit_sha"])
        return task_id

    def rebind_args(self, task_id, sha=SHA_B, attempt="rb-1", **over):
        row = self.store._row(task_id)
        args = {"task_id": task_id, "expected_version": row["version"],
                "commit": sha, "reason": "提交时参数名写错，SHA 没落行",
                "evidence_anchor": summary_anchor(row["summary"]),
                "attempt_id": attempt}
        args.update(over)
        return args

    def corrections(self, task_id):
        rows = self.store._conn.execute(
            "SELECT * FROM submission_corrections WHERE task_id=?"
            " ORDER BY at", (task_id,)).fetchall()
        return [dict(r) for r in rows]


class TestStrictArguments(Base):
    def test_submit_with_commit_sha_key_rejected(self):
        task_id = self.claimed_task()
        is_err, res = self.call(self.dev, "submit_result", {
            "task_id": task_id, "summary": SUMMARY, "branch": "task/x",
            "commit_sha": SHA_A})
        self.assertTrue(is_err)
        text = self.msg(res)
        self.assertIn("commit_sha", text)       # names the unknown key
        self.assertIn("commit", text)           # names the legal key
        row = self.store._row(task_id)
        self.assertEqual(row["state"], "claimed")   # state untouched
        self.assertIsNone(row["commit_sha"])

    def test_unknown_key_rejected_on_other_task_tools(self):
        task_id = self.claimed_task()
        for name, args in (
                ("claim_task", {"task_id": task_id, "bogus": 1}),
                ("report_progress", {"task_id": task_id, "text": "hi",
                                     "bogus": 1}),
                ("start_rework", {"task_id": task_id, "expected_version": 1,
                                  "attempt_id": "x", "bogus": 1}),
                ("decide_task", {"task_id": task_id, "action": "done",
                                 "reason": "r", "bogus": 1})):
            tok = self.owner if name == "decide_task" else self.dev
            is_err, res = self.call(tok, name, args)
            self.assertTrue(is_err, (name, res))
            self.assertIn("bogus", self.msg(res), name)


class TestSubmitGate(Base):
    def test_short_commit_rejected_for_reviewed_task(self):
        task_id = self.claimed_task()
        is_err, res = self.call(self.dev, "submit_result", {
            "task_id": task_id, "summary": SUMMARY,
            "commit": "abcdef1234567"})
        self.assertTrue(is_err)
        self.assertIn("40", self.msg(res))
        row = self.store._row(task_id)
        self.assertEqual(row["state"], "claimed")   # never entered review
        self.assertIsNone(row["commit_sha"])

    def test_pr_url_cannot_substitute_for_commit(self):
        task_id = self.claimed_task()
        is_err, res = self.call(self.dev, "submit_result", {
            "task_id": task_id, "summary": SUMMARY, "branch": "task/x",
            "pr_url": "https://example.com/pr/1"})
        self.assertTrue(is_err)
        self.assertIn("pr_url", self.msg(res))
        self.assertEqual(self.store._row(task_id)["state"], "claimed")

    def test_full_sha_submit_still_works(self):
        task_id = self.claimed_task()
        is_err, res = self.call(self.dev, "submit_result", {
            "task_id": task_id, "summary": SUMMARY, "branch": "task/x",
            "commit": SHA_A})
        self.assertFalse(is_err, self.msg(res))
        row = self.store._row(task_id)
        self.assertEqual(row["state"], "reviewing")
        self.assertEqual(row["commit_sha"], SHA_A)

    def test_no_reviewer_lane_unaffected(self):
        # Branch-only evidence stays legal with no designated
        # reviewer: the binding gate only refuses a short commit or a
        # pr_url substitution, never the legacy branch-only form. The
        # landing state changed under the public-pool ruling (Funk
        # 2026-12-06, task c616dda3): the submission opens an unbound
        # review in the public pool instead of needs_decision.
        task_id = self.claimed_task(reviewer=False)
        is_err, res = self.call(self.dev, "submit_result", {
            "task_id": task_id, "summary": "调查报告写完了",
            "branch": "notes/report"})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(task_id)["state"], "reviewing")
        review = self.store.review_of(task_id)
        self.assertIsNotNone(review)
        self.assertIsNone(review["assignee_id"])


class TestRebind(Base):
    def test_non_assignee_rejected(self):
        task_id = self.unbound_reviewing_task()
        is_err, res = self.call(self.other, "rebind_submission",
                                self.rebind_args(task_id))
        self.assertTrue(is_err)
        self.assertIsNone(self.store._row(task_id)["commit_sha"])
        self.assertEqual(self.corrections(task_id), [])

    def test_coordinator_cannot_rebind_for_assignee(self):
        task_id = self.unbound_reviewing_task()
        is_err, res = self.call(self.coord, "rebind_submission",
                                self.rebind_args(task_id))
        self.assertTrue(is_err)
        self.assertIsNone(self.store._row(task_id)["commit_sha"])

    def test_wrong_anchor_rejected(self):
        task_id = self.unbound_reviewing_task()
        is_err, res = self.call(self.dev, "rebind_submission",
                                self.rebind_args(
                                    task_id,
                                    evidence_anchor="0" * 64))
        self.assertTrue(is_err)
        self.assertIn("锚点", self.msg(res))
        self.assertIsNone(self.store._row(task_id)["commit_sha"])
        self.assertEqual(self.corrections(task_id), [])

    def test_non40_sha_rejected(self):
        task_id = self.unbound_reviewing_task()
        is_err, res = self.call(self.dev, "rebind_submission",
                                self.rebind_args(task_id,
                                                 sha="abcdef1234567"))
        self.assertTrue(is_err)
        self.assertIn("40", self.msg(res))
        self.assertIsNone(self.store._row(task_id)["commit_sha"])

    def test_version_cas_conflict(self):
        task_id = self.unbound_reviewing_task()
        is_err, res = self.call(self.dev, "rebind_submission",
                                self.rebind_args(task_id,
                                                 expected_version=999))
        self.assertTrue(is_err)
        self.assertIn("版本已变", self.msg(res))
        self.assertEqual(self.corrections(task_id), [])

    def test_concurrent_same_version_only_one_wins(self):
        task_id = self.unbound_reviewing_task()
        version = self.store._row(task_id)["version"]
        barrier = threading.Barrier(2)
        results = {}

        def worker(tag, sha):
            args = self.rebind_args(task_id, sha=sha, attempt=f"rb-{tag}",
                                    expected_version=version)
            barrier.wait(timeout=10)
            results[tag] = self.call(self.dev, "rebind_submission", args)

        threads = [threading.Thread(target=worker, args=("one", SHA_B)),
                   threading.Thread(target=worker, args=("two", SHA_C))]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=30)
        oks = [tag for tag, (is_err, _) in results.items() if not is_err]
        self.assertEqual(len(oks), 1, results)
        self.assertEqual(len(self.corrections(task_id)), 1)

    def test_idempotent_replay_writes_once(self):
        task_id = self.unbound_reviewing_task()
        args = self.rebind_args(task_id)
        is_err, res = self.call(self.dev, "rebind_submission", args)
        self.assertFalse(is_err, self.msg(res))
        is_err, res2 = self.call(self.dev, "rebind_submission", args)
        self.assertFalse(is_err, self.msg(res2))   # same attempt replayed
        # a fresh attempt naming the now-current version + same SHA is
        # also a no-write success
        is_err, res3 = self.call(self.dev, "rebind_submission",
                                 self.rebind_args(task_id, attempt="rb-2"))
        self.assertFalse(is_err, self.msg(res3))
        self.assertEqual(len(self.corrections(task_id)), 1)

    def test_second_rebind_rejected(self):
        task_id = self.unbound_reviewing_task()
        is_err, res = self.call(self.dev, "rebind_submission",
                                self.rebind_args(task_id))
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(self.dev, "rebind_submission",
                                self.rebind_args(task_id, sha=SHA_C,
                                                 attempt="rb-2"))
        self.assertTrue(is_err)
        self.assertIn("最多一次", self.msg(res))
        self.assertEqual(self.store._row(task_id)["commit_sha"], SHA_B)
        self.assertEqual(len(self.corrections(task_id)), 1)

    def test_event_anchor_form(self):
        task_id = self.claimed_task(reviewer=False)
        is_err, res = self.call(self.dev, "submit_result", {
            "task_id": task_id, "summary": "报告", "branch": "notes/x"})
        self.assertFalse(is_err, self.msg(res))
        seq = self.store._conn.execute(
            "SELECT seq FROM task_events WHERE task_id=? AND kind='submitted'"
            " ORDER BY seq LIMIT 1", (task_id,)).fetchone()["seq"]
        is_err, res = self.call(self.dev, "rebind_submission",
                                self.rebind_args(
                                    task_id,
                                    evidence_anchor=f"event:{seq}"))
        self.assertFalse(is_err, self.msg(res))
        row = self.store._row(task_id)
        self.assertEqual(row["commit_sha"], SHA_B)
        # No designated reviewer: since the public-pool ruling (Funk
        # 2026-12-06, task c616dda3) the task sits in the pool review
        # lane (state reviewing, unbound review child), not the old
        # needs_decision owner lane.
        self.assertEqual(row["state"], "reviewing")

    def test_rebind_success_invalidates_review_and_close_binds_new_sha(self):
        task_id = self.unbound_reviewing_task()
        old_review = self.store.review_of(task_id)
        self.assertIsNotNone(old_review)
        round_before = self.store._row(task_id)["round"]
        is_err, res = self.call(self.dev, "rebind_submission",
                                self.rebind_args(task_id))
        self.assertFalse(is_err, self.msg(res))
        row = self.store._row(task_id)
        self.assertEqual(row["commit_sha"], SHA_B)
        self.assertEqual(row["state"], "reviewing")
        self.assertEqual(row["round"], round_before)   # no round consumed
        self.assertIsNone(row["verdict"])
        # old review invalidated, not deleted; new review queued on SHA_B
        old = self.store._row(old_review["task_id"])
        self.assertEqual(old["state"], "cancelled")
        new_review = self.store.review_of(task_id)
        self.assertNotEqual(new_review["task_id"], old_review["task_id"])
        self.assertEqual(new_review["state"], "queued")
        self.assertEqual(new_review["commit_sha"], SHA_B)
        self.assertEqual(len(self.corrections(task_id)), 1)
        # reviewer approves the fresh review
        is_err, res = self.call(self.rev, "claim_task",
                                {"task_id": new_review["task_id"]})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(self.rev, "submit_result", {
            "task_id": new_review["task_id"], "verdict": "approve",
            "summary": "按新 SHA 复审通过"})
        self.assertFalse(is_err, self.msg(res))
        row = self.store._row(task_id)
        self.assertEqual(row["state"], "approved")
        # close with the WRONG sha is fenced; with the new SHA it closes
        is_err, res = self.call(self.owner, "decide_task", {
            "task_id": task_id, "action": "close", "reason": "收口",
            "expected_version": row["version"],
            "expected_commit_sha": SHA_A})
        self.assertTrue(is_err)
        row = self.store._row(task_id)
        is_err, res = self.call(self.owner, "decide_task", {
            "task_id": task_id, "action": "close", "reason": "收口",
            "expected_version": row["version"],
            "expected_commit_sha": SHA_B})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store._row(task_id)["state"], "done")

    def test_old_review_verdict_after_rebind_cannot_take_effect(self):
        task_id = self.unbound_reviewing_task()
        old_review = self.store.review_of(task_id)
        is_err, res = self.call(self.rev, "claim_task",
                                {"task_id": old_review["task_id"]})
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(self.dev, "rebind_submission",
                                self.rebind_args(task_id))
        self.assertFalse(is_err, self.msg(res))
        is_err, res = self.call(self.rev, "submit_result", {
            "task_id": old_review["task_id"], "verdict": "approve",
            "summary": "迟到结论"})
        self.assertTrue(is_err)
        self.assertNotEqual(self.store._row(task_id)["state"], "approved")

    def test_stale_review_guard(self):
        # Review bound to SHA_A; the work row's binding moves to SHA_B
        # behind its back -> the late verdict must be refused as stale.
        task_id = self.claimed_task()
        is_err, res = self.call(self.dev, "submit_result", {
            "task_id": task_id, "summary": SUMMARY, "branch": "task/x",
            "commit": SHA_A})
        self.assertFalse(is_err, self.msg(res))
        review = self.store.review_of(task_id)
        self.assertEqual(review["commit_sha"], SHA_A)
        is_err, res = self.call(self.rev, "claim_task",
                                {"task_id": review["task_id"]})
        self.assertFalse(is_err, self.msg(res))
        self.store._update(task_id, commit_sha=SHA_B)
        self.store._conn.commit()
        is_err, res = self.call(self.rev, "submit_result", {
            "task_id": review["task_id"], "verdict": "approve",
            "summary": "迟到结论"})
        self.assertTrue(is_err)
        self.assertIn("失效", self.msg(res))
        self.assertEqual(self.store._row(task_id)["state"], "reviewing")
        self.assertEqual(self.store._row(review["task_id"])["state"],
                         "claimed")


if __name__ == "__main__":
    unittest.main()
