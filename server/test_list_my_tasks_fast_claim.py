"""Regression tests for fast task discovery and claiming via list_my_tasks.

Covers the production bottleneck where a backlog of older / oversized tasks
caused list_my_tasks() to truncate after the first few oldest stubs, leaving
freshly dispatched tasks unreachable without scanning inbox_poll.
"""
import json
import time
import unittest

from test_platform import ServerMixin


class TestListMyTasksFastClaim(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.dev_id, self.dev = self.make_agent(name="agy")
        self.other_id, self.other = self.make_agent(name="other")
        _, _, ch = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "claim-fast-chan"}
        )
        self.chan = ch["id"]
        for aid in (self.dev_id, self.other_id):
            self.client.tool_text(
                self.owner,
                "agent_channel_add_member",
                {"channel_id": self.chan, "agent_id": aid},
            )

    def tearDown(self):
        self.stop_server()

    def call(self, token, name, args=None):
        _, is_err, res = self.client.tool_text(token, name, args or {})
        return is_err, res

    def _create_task(self, title, goal="short goal", assignee_id=None, assignee_name=None):
        aid = self.dev_id if assignee_id is None else assignee_id
        aname = "agy" if assignee_name is None else assignee_name
        t = self.store.create_task(
            "proj-fast",
            goal,
            aid,
            aname,
            title=title,
            channel_id=self.chan,
        )
        return t

    def test_backlog_with_oversized_tasks_fast_discovery_and_claim(self):
        # Create 8 older tasks, half of them oversized (>6500 chars goal)
        old_ids = []
        for i in range(8):
            goal = ("G" * 6500) if i % 2 == 0 else f"normal goal {i}"
            t = self._create_task(f"old-task-{i}", goal=goal)
            old_ids.append(t["task_id"])
            # Ensure strictly increasing created_at timestamps
            self.store._conn.execute(
                "UPDATE tasks SET created_at=? WHERE task_id=?",
                (1700000000.0 + i, t["task_id"]),
            )
        self.store._conn.commit()

        # Dispatch the brand new target task at the end of the queue
        target = self._create_task(
            "Hand领单慢修复-20261209-1957",
            goal="修 Hand/AGY 领单慢，派单后 1 分钟内领单",
        )
        self.store._conn.execute(
            "UPDATE tasks SET created_at=? WHERE task_id=?",
            (1700000100.0, target["task_id"]),
        )
        self.store._conn.commit()
        target_id = target["task_id"]

        # 1. Default list_my_tasks() truncates under 6000-char cap, but stubs keep title
        err, res = self.call(self.dev, "list_my_tasks", {})
        self.assertFalse(err, res)
        self.assertTrue(res.get("truncated"))
        stubs = [t for t in res["tasks"] if t.get("_oversized_record")]
        self.assertTrue(stubs)
        for st in stubs:
            self.assertIn("title", st)
            self.assertTrue(st["title"].startswith("old-task-"))

        # 2. Query by keyword q finds the brand new task in 1 call
        err, q_res = self.call(self.dev, "list_my_tasks", {"q": "Hand领单慢修复"})
        self.assertFalse(err, q_res)
        self.assertFalse(q_res.get("truncated", False))
        self.assertEqual([t["task_id"] for t in q_res["tasks"]], [target_id])

        # 3. Query by sort=desc + compact=True puts the newest task first with zero truncation
        err, desc_res = self.call(
            self.dev,
            "list_my_tasks",
            {"sort": "desc", "compact": True, "state": "queued"},
        )
        self.assertFalse(err, desc_res)
        self.assertFalse(desc_res.get("truncated", False))
        self.assertEqual(len(desc_res["tasks"]), 9)
        self.assertEqual(desc_res["tasks"][0]["task_id"], target_id)
        self.assertEqual(desc_res["tasks"][0]["title"], "Hand领单慢修复-20261209-1957")
        # Compact view never leaks execution_nonce and caps goal_preview
        for item in desc_res["tasks"]:
            self.assertNotIn("execution_nonce", item)
            if item.get("goal_preview") is not None:
                self.assertLessEqual(len(item["goal_preview"]), 200)

        # 4. Query by task_id prefix finds the target immediately
        err, pref_res = self.call(
            self.dev, "list_my_tasks", {"task_id": target_id[:8]}
        )
        self.assertFalse(err, pref_res)
        self.assertEqual([t["task_id"] for t in pref_res["tasks"]], [target_id])

        # 5. Claim immediately with the discovered task_id
        err, claimed = self.call(self.dev, "claim_task", {"task_id": target_id})
        self.assertFalse(err, claimed)
        self.assertEqual(claimed["task"]["task_id"], target_id)
        self.assertEqual(claimed["task"]["state"], "claimed")

        # 6. State filter reflects the claimed transition
        err, claimed_list = self.call(
            self.dev, "list_my_tasks", {"state": "claimed", "compact": True}
        )
        self.assertFalse(err, claimed_list)
        self.assertEqual([t["task_id"] for t in claimed_list["tasks"]], [target_id])

    def test_cursor_pagination_walks_all_tasks_without_loop(self):
        created_ids = []
        for i in range(12):
            # Mix oversized (>6500) and medium (~1200) tasks so pagination spans multiple pages
            goal = ("G" * 6500) if i < 2 else (f"medium-{i}-" + "M" * 1200)
            t = self._create_task(f"page-task-{i}", goal=goal)
            created_ids.append(t["task_id"])
            self.store._conn.execute(
                "UPDATE tasks SET created_at=? WHERE task_id=?",
                (1700001000.0 + i, t["task_id"]),
            )
        self.store._conn.commit()

        seen = []
        pages = 0
        cursor = None
        for _ in range(15):
            args = {"cursor": cursor} if cursor else {}
            err, res = self.call(self.dev, "list_my_tasks", args)
            self.assertFalse(err, res)
            page_ids = [t["task_id"] for t in res["tasks"]]
            if not page_ids:
                break
            pages += 1
            for pid in page_ids:
                self.assertNotIn(pid, seen, "cursor pagination repeated a task_id")
            seen.extend(page_ids)
            cursor = res.get("resume_cursor")
            if not cursor:
                break
        self.assertGreaterEqual(pages, 2)
        self.assertEqual(seen, created_ids)

        # Passing an unknown cursor safely returns empty instead of looping
        err, empty_res = self.call(
            self.dev, "list_my_tasks", {"resume_cursor": "nonexistent-task-id"}
        )
        self.assertFalse(err, empty_res)
        self.assertEqual(empty_res["tasks"], [])

    def test_acl_isolation_and_parameter_validation(self):
        secret = self._create_task(
            "OtherSeatPrivateTask",
            goal="secret-needle",
            assignee_id=self.other_id,
            assignee_name="other",
        )
        # dev cannot discover other's private task via q or task_id
        err, res_q = self.call(self.dev, "list_my_tasks", {"q": "secret-needle"})
        self.assertFalse(err, res_q)
        self.assertEqual(res_q["tasks"], [])

        err, res_id = self.call(
            self.dev, "list_my_tasks", {"task_id": secret["task_id"]}
        )
        self.assertFalse(err, res_id)
        self.assertEqual(res_id["tasks"], [])

        # Invalid arguments return 400 invalid_argument
        for bad_args in (
            {"sort": "random"},
            {"limit": 0},
            {"limit": 101},
            {"limit": True},
            {"compact": "true"},
            {"state": ""},
            {"task_id": ""},
            {"cursor": ""},
            {"q": 123},
        ):
            err, bad = self.call(self.dev, "list_my_tasks", bad_args)
            self.assertTrue(err, f"expected error for {bad_args!r}, got {bad!r}")
            self.assertEqual(bad.get("code"), "invalid_argument", bad)


if __name__ == "__main__":
    unittest.main()
