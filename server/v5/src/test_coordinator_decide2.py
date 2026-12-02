# Coordinator adjudication, round 2 (owner-requested pre-deployment
# checks 2026-11-30): concurrency, replay safety, cross-project
# rejection, and post-cancel submit interception for the old assignee.
import json
import threading
import time
import unittest

from test_v5_platform import Client, ServerMixin


class TestCoordinatorDecideSafety(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.coord_id, self.coord = self.make_agent(scope="coordinator",
                                                    name="coord")
        self.coord2_id, self.coord2 = self.make_agent(scope="coordinator",
                                                      name="coord2")
        self.dev_id, self.dev = self.make_agent(name="dev")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "safe-chan"})
        self.chan = created["id"]
        self.client.tool_text(self.owner, "agent_channel_add_member",
                              {"channel_id": self.chan,
                               "agent_id": self.dev_id})
        for tok_args in ({"agent_id": self.coord_id},
                         {"agent_id": self.coord2_id}):
            tok_args.update({"project_id": "proj-x",
                             "cloud_channel_id": self.chan})
            _, is_err, res = self.client.tool_text(
                self.owner, "coordinator_grant", tok_args)
            self.assertFalse(is_err, res)

    def tearDown(self):
        self.stop_server()

    def call(self, token, name, args=None):
        _, is_err, res = self.client.tool_text(token, name, args or {})
        return is_err, res

    @staticmethod
    def msg(res):
        return res if isinstance(res, str) else json.dumps(
            res, ensure_ascii=False)

    def start(self, project="proj-x", agent=None):
        args = {"project_id": project, "goal": "do the thing",
                "agent": agent or self.dev_id}
        if project == "proj-x":
            args["cloud_channel_id"] = self.chan
        is_err, res = self.call(self.coord, "start_task", args)
        self.assertFalse(is_err, self.msg(res))
        return res["task"]["task_id"]

    def test_concurrent_decide_exactly_one_wins(self):
        tid = self.start()
        self.store._update(tid, state="needs_decision")
        barrier = threading.Barrier(2)
        results = {}

        def fire(key, token, action):
            client = Client(self.port)
            barrier.wait(timeout=10)
            _, is_err, res = client.tool_text(
                token, "decide_task",
                {"task_id": tid, "action": action, "reason": key})
            results[key] = (is_err, res)

        threads = [threading.Thread(target=fire,
                                     args=("a", self.coord, "done")),
                   threading.Thread(target=fire,
                                     args=("b", self.coord2, "cancel"))]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=30)
        wins = [k for k, (err, _) in results.items() if not err]
        self.assertEqual(len(wins), 1, results)
        state = self.store.get_task(tid)["state"]
        self.assertIn(state, ("done", "cancelled"))
        decided = [e for e in self.store.task_events(tid, limit=50)
                   if e["kind"] == "decided"]
        self.assertEqual(len(decided), 1)

    def test_replay_is_rejected_without_side_effects(self):
        tid = self.start()
        self.store._update(tid, state="needs_decision")
        is_err, res = self.call(self.coord, "decide_task",
                                {"task_id": tid, "action": "done",
                                 "reason": "first"})
        self.assertFalse(is_err, self.msg(res))
        version = self.store.get_task(tid)["version"]
        is_err, _ = self.call(self.coord, "decide_task",
                              {"task_id": tid, "action": "done",
                               "reason": "replay"})
        self.assertTrue(is_err)
        row = self.store.get_task(tid)
        self.assertEqual(row["state"], "done")
        self.assertEqual(row["version"], version)
        # cancel replay on a cancelled task likewise
        tid2 = self.start()
        is_err, _ = self.call(self.coord, "cancel_task",
                              {"task_id": tid2, "reason": "dup"})
        self.assertFalse(is_err)
        version2 = self.store.get_task(tid2)["version"]
        is_err, _ = self.call(self.coord, "cancel_task",
                              {"task_id": tid2, "reason": "dup replay"})
        self.assertTrue(is_err)
        self.assertEqual(self.store.get_task(tid2)["version"], version2)

    def test_cross_project_rejected_for_all_four_tools(self):
        is_err, res = self.call(self.owner, "start_task",
                                {"project_id": "proj-y", "goal": "hidden",
                                 "agent": self.dev_id})
        self.assertFalse(is_err, self.msg(res))
        tid = res["task"]["task_id"]
        self.store._update(tid, state="needs_decision")
        for name, args in (
                ("decide_task", {"action": "done", "reason": "x"}),
                ("cancel_task", {"reason": "x"}),
                ("reassign_task", {"agent": self.dev_id, "reason": "x"}),
                ("requeue_task", {"reason": "x"})):
            args = dict(args, task_id=tid)
            is_err, res = self.call(self.coord, name, args)
            self.assertTrue(is_err, (name, res))
            self.assertIn("任务不存在", self.msg(res), name)
        self.assertEqual(self.store.get_task(tid)["state"],
                         "needs_decision")

    def test_cancel_claimed_blocks_old_assignee_submit(self):
        tid = self.start()
        is_err, res = self.call(self.dev, "claim_task",
                                {"task_id": tid})
        self.assertFalse(is_err, self.msg(res))
        self.assertEqual(self.store.get_task(tid)["state"], "claimed")
        is_err, res = self.call(self.coord, "cancel_task",
                                {"task_id": tid, "reason": "误派，关闭"})
        self.assertFalse(is_err, self.msg(res))
        # old assignee: progress and submit are both intercepted
        is_err, _ = self.call(self.dev, "report_progress",
                              {"task_id": tid, "text": "still working"})
        self.assertTrue(is_err)
        is_err, _ = self.call(self.dev, "submit_result",
                              {"task_id": tid, "summary": "done anyway",
                               "branch": "b", "commit_sha": "c" * 40})
        self.assertTrue(is_err)
        row = self.store.get_task(tid)
        self.assertEqual(row["state"], "cancelled")
        self.assertIsNone(row["claimed_by_id"])

    def test_revoke_blocks_cancel_too(self):
        tid = self.start()
        is_err, _ = self.call(self.owner, "coordinator_revoke",
                              {"agent_id": self.coord_id,
                               "project_id": "proj-x"})
        self.assertFalse(is_err)
        is_err, res = self.call(self.coord, "cancel_task",
                                {"task_id": tid, "reason": "after revoke"})
        self.assertTrue(is_err)
        self.assertIn("任务不存在", self.msg(res))
        self.assertEqual(self.store.get_task(tid)["state"], "queued")


if __name__ == "__main__":
    unittest.main()
