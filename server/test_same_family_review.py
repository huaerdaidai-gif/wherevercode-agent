# Same-family review ban (Funk 2026-12-24, task 4e09bf7c):
# muse/muse1/muse2/muse3/muse4 are one family and may not review
# each other's deliveries. Platform hard guards at review dispatch
# (create_task), claim, and coordinator reassign; non-family
# reviewers (chatgpt/gemini/doubao) unaffected.
import unittest
import uuid

from test_public_pool import PoolBase, SHA_A


class TestSameFamilyReview(PoolBase):
    def make_named_seat(self, agent_id, scopes=("agent",)):
        token = "tok-" + uuid.uuid4().hex
        self.store.create_agent(agent_id, agent_id, token,
                                list(scopes), [])
        return agent_id, token

    def work_in_review(self, dev_id="muse4"):
        _, dev = self.make_named_seat(dev_id)
        tid = self.start(self.owner, agent=dev_id)
        self.call(dev, "claim_task", {"task_id": tid})
        is_err, res = self.call(dev, "submit_result", {
            "task_id": tid, "summary": "done", "branch": "work/x",
            "commit": SHA_A})
        self.assertFalse(is_err, self.msg(res))
        return tid

    def test_dispatch_review_same_family_refused(self):
        tid = self.work_in_review("muse4")
        self.make_named_seat("muse1")
        is_err, res = self.call(self.owner, "start_task", {
            "project_id": "proj-pool", "goal": "审查",
            "kind": "review", "parent_task_id": tid, "agent": "muse1"})
        self.assertTrue(is_err, self.msg(res))
        self.assertIn("self_review_forbidden", self.msg(res))

    def test_dispatch_review_non_family_ok(self):
        tid = self.work_in_review("muse4")
        self.make_named_seat("chatgpt")
        is_err, res = self.call(self.owner, "start_task", {
            "project_id": "proj-pool", "goal": "审查",
            "kind": "review", "parent_task_id": tid, "agent": "chatgpt"})
        self.assertFalse(is_err, self.msg(res))

    def test_work_create_same_family_reviewer_refused(self):
        self.make_named_seat("muse2")
        self.make_named_seat("muse3")
        is_err, res = self.call(self.owner, "start_task", {
            "project_id": "proj-pool", "goal": "x",
            "agent": "muse2", "reviewer": "muse3"})
        self.assertTrue(is_err, self.msg(res))
        self.assertIn("self_review_forbidden", self.msg(res))

    def test_claim_same_family_refused(self):
        # Review child designated to chatgpt, then row patched to a
        # muse-family assignee (legacy/misdispatch): claim refuses.
        tid = self.work_in_review("muse4")
        self.make_named_seat("chatgpt")
        _, muse1 = self.make_named_seat("muse1")
        is_err, res = self.call(self.owner, "start_task", {
            "project_id": "proj-pool", "goal": "审查",
            "kind": "review", "parent_task_id": tid, "agent": "chatgpt"})
        self.assertFalse(is_err, self.msg(res))
        rid = res["task"]["task_id"]
        self.store._conn.execute(
            "UPDATE tasks SET assignee_id='muse1',"
            " assigned_reviewer_id='muse1' WHERE task_id=?", (rid,))
        self.store._conn.commit()
        is_err, res = self.call(muse1, "claim_task", {"task_id": rid})
        self.assertTrue(is_err, self.msg(res))
        self.assertIn("self_review_forbidden", self.msg(res))

    def test_reassign_review_same_family_refused(self):
        tid = self.work_in_review("muse4")
        self.make_named_seat("chatgpt")
        self.make_named_seat("muse")
        is_err, res = self.call(self.owner, "start_task", {
            "project_id": "proj-pool", "goal": "审查",
            "kind": "review", "parent_task_id": tid, "agent": "chatgpt"})
        self.assertFalse(is_err, self.msg(res))
        rid = res["task"]["task_id"]
        is_err, res = self.call(self.owner, "reassign_task", {
            "task_id": rid, "agent": "muse", "reason": "改派"})
        self.assertTrue(is_err, self.msg(res))
        self.assertIn("self_review_forbidden", self.msg(res))
        self.assertEqual(self.store._row(rid)["assignee_id"], "chatgpt")


if __name__ == "__main__":
    unittest.main()
