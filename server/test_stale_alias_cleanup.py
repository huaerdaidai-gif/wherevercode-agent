from __future__ import annotations

import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from platform import Store  # noqa: E402
from stale_alias_cleanup import (  # noqa: E402
    apply_alias_convergence,
    classify_queued_task,
    plan_alias_convergence,
    rollback_alias_convergence,
)


class StaleAliasCleanupTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="stale-alias-")
        self.store = Store(os.path.join(self.tmp.name, "platform.db"))
        for agent_id in ("gpt-web", "chatgpt", "claude-web", "claude"):
            self.store.create_agent(agent_id, agent_id, "v5_" + agent_id + "x" * 40,
                                    ["agent"], [])

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()

    def add_task(self, task_id, kind, state, stamp, assignee=None):
        self.store._conn.execute(
            "INSERT INTO tasks(task_id,project_id,kind,title,goal,state,assignee_id,"
            "created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?)",
            (task_id, "p", kind, task_id, "goal", state, assignee, stamp, stamp))
        self.store._conn.commit()

    def test_review_and_work_thresholds_are_staged_not_auto_close(self):
        now = 1_000_000.0
        review = classify_queued_task(
            {"task_id": "r", "kind": "review", "state": "queued",
             "created_at": now - 4 * 3600, "updated_at": now - 4 * 3600}, now=now)
        self.assertEqual(review.action, "prompt")
        work = classify_queued_task(
            {"task_id": "w", "kind": "work", "state": "queued",
             "created_at": now - 7 * 24 * 3600, "updated_at": now - 7 * 24 * 3600}, now=now)
        self.assertEqual(work.action, "close_candidate")
        self.assertNotEqual(work.action, "close")

    def test_plan_is_read_only_and_active_alias_is_blocked(self):
        self.add_task("active", "work", "claimed", 10, "gpt-web")
        before = self.store._conn.execute(
            "SELECT assignee_id,state FROM tasks WHERE task_id='active'").fetchone()[:]
        plan = plan_alias_convergence(
            self.store, {"gpt-web": "chatgpt", "claude-web": "claude"})
        item = next(x for x in plan["items"] if x["old_id"] == "gpt-web")
        self.assertEqual(item["status"], "blocked")
        self.assertEqual(self.store._conn.execute(
            "SELECT assignee_id,state FROM tasks WHERE task_id='active'").fetchone()[:], before)

    def test_apply_is_explicit_and_rollback_restores_structured_references(self):
        self.add_task("queued", "work", "queued", 10, "gpt-web")
        dry = apply_alias_convergence(self.store, {"gpt-web": "chatgpt"})
        self.assertTrue(dry["dry_run"])
        self.assertEqual(self.store._conn.execute(
            "SELECT assignee_id FROM tasks WHERE task_id='queued'").fetchone()[0], "gpt-web")

        result = apply_alias_convergence(self.store, {"gpt-web": "chatgpt"}, apply=True,
                                         actor="test", now=100.0)
        self.assertFalse(result["dry_run"])
        self.assertEqual(self.store._conn.execute(
            "SELECT assignee_id FROM tasks WHERE task_id='queued'").fetchone()[0], "chatgpt")
        self.assertEqual(self.store._conn.execute(
            "SELECT enabled FROM agents WHERE id='gpt-web'").fetchone()[0], 0)
        self.assertEqual(self.store.resolve_seat_id("gpt-web", now=101.0), "chatgpt")

        rollback = rollback_alias_convergence(self.store, result["run_id"])
        self.assertTrue(rollback["rolled_back"])
        self.assertEqual(self.store._conn.execute(
            "SELECT assignee_id FROM tasks WHERE task_id='queued'").fetchone()[0], "gpt-web")
        self.assertEqual(self.store._conn.execute(
            "SELECT enabled FROM agents WHERE id='gpt-web'").fetchone()[0], 1)
        self.assertEqual(self.store.resolve_seat_id("gpt-web", now=101.0), "gpt-web")
        self.assertTrue(rollback_alias_convergence(self.store, result["run_id"])["idempotent"])

    def test_second_apply_is_idempotent_plan(self):
        self.add_task("queued", "work", "queued", 10, "gpt-web")
        apply_alias_convergence(self.store, {"gpt-web": "chatgpt"}, apply=True, now=100.0)
        plan = plan_alias_convergence(self.store, {"gpt-web": "chatgpt"})
        self.assertEqual(plan["items"][0]["status"], "noop")


if __name__ == "__main__":
    unittest.main()
