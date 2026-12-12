import unittest
from test_platform import ServerMixin

SHA = "a" * 40

class TestTodoBugs(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.rev_id, self.rev = self.make_agent(name="rev")
        self.other_id, self.other = self.make_agent(name="other")

    def tearDown(self):
        self.stop_server()

    def test_assignee_alias_designates_and_reviewer_alias(self):
        status, err, res = self.client.tool_text(self.owner, "start_task", {
            "project_id": "p", "goal": "g", "title": "t",
            "assignee_id": self.dev_id, "reviewer_id": self.rev_id})
        self.assertFalse(err, res)
        task = res["task"]
        self.assertEqual(task["assignee_id"], self.dev_id)
        self.assertEqual(task["reviewer_id"], self.rev_id)
        # designated: only dev sees it, other cannot claim
        self.assertEqual([t["task_id"] for t in self.store.for_assignee(self.dev_id)],
                         [task["task_id"]])
        self.assertEqual(self.store.for_assignee(self.other_id), [])
        with self.assertRaises(Exception):
            self.store.claim_task(task["task_id"], self.other_id, "other")

    def test_review_child_and_supervision_reviewing(self):
        task = self.store.create_task("p", "g", self.dev_id, "dev",
                                      reviewer_id=self.rev_id, reviewer_name="rev",
                                      title="work")
        claimed = self.store.claim_task(task["task_id"], self.dev_id, "dev")
        self.store.submit_work(task["task_id"], self.dev_id, "dev", "done",
                               branch="b", commit=SHA,
                               execution_generation=claimed["execution_generation"],
                               execution_nonce=claimed["execution_nonce"])
        child = self.store.review_of(task["task_id"])
        self.assertIsNotNone(child)
        self.assertEqual(child["assignee_id"], self.rev_id)
        self.assertIn(child["task_id"],
                      [t["task_id"] for t in self.store.for_assignee(self.rev_id)])
        cards = self.store.supervision_cards(
            [{"id": self.dev_id, "name": "dev"}, {"id": self.rev_id, "name": "rev"}])
        self.assertEqual(cards["reviewing_count"], 1)
        by = {c["agent_id"]: c for c in cards["cards"]}
        self.assertEqual(by[self.rev_id]["reviewing_count"], 1)
        self.assertEqual(by[self.rev_id]["reviewing_tasks"][0]["role"], "reviewer")
        self.assertEqual(by[self.dev_id]["reviewing_tasks"][0]["role"], "executor")

    def test_legacy_reviewing_without_child_repaired_on_list(self):
        task = self.store.create_task("p", "g", self.dev_id, "dev",
                                      reviewer_id=self.rev_id, reviewer_name="rev",
                                      title="legacy")
        self.store._update(task["task_id"], state="reviewing", summary="s",
                           branch="b", commit_sha=SHA)
        self.store._conn.commit()
        mine = self.store.for_assignee(self.rev_id)
        self.assertEqual(len(mine), 1)
        self.assertEqual(mine[0]["kind"], "review")
        self.assertEqual(mine[0]["parent_id"], task["task_id"])
        # idempotent
        self.assertEqual(len(self.store.for_assignee(self.rev_id)), 1)

if __name__ == "__main__":
    unittest.main()
