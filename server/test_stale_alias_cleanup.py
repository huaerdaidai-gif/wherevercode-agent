from __future__ import annotations

import os
import sqlite3
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from platform import Store  # noqa: E402
from stale_alias_cleanup import (  # noqa: E402
    apply_alias_convergence,
    classify_queued_task,
    filter_watchdog_candidates,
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

    def add_task(self, task_id, kind, state, stamp, assignee=None,
                 assigned_reviewer=None):
        self.store._conn.execute(
            "INSERT INTO tasks(task_id,project_id,kind,title,goal,state,assignee_id,"
            "assigned_reviewer_id,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?)",
            (task_id, "p", kind, task_id, "goal", state, assignee,
             assigned_reviewer, stamp, stamp))
        self.store._conn.commit()

    def add_agent(self, agent_id, scopes=("agent",), roles=(), enabled=1,
                  deleted_at=None):
        self.store.create_agent(agent_id, agent_id, "v5_" + agent_id + "y" * 40,
                                list(scopes), list(roles))
        self.store._conn.execute(
            "UPDATE agents SET enabled=?,deleted_at=? WHERE id=?",
            (enabled, deleted_at, agent_id))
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

    def test_repeat_rollback_releases_write_lock(self):
        # Idempotent early return must end its BEGIN IMMEDIATE txn:
        # a second connection must be able to write immediately after.
        self.add_task("queued", "work", "queued", 10, "gpt-web")
        result = apply_alias_convergence(self.store, {"gpt-web": "chatgpt"},
                                         apply=True, actor="test", now=100.0)
        self.assertTrue(rollback_alias_convergence(
            self.store, result["run_id"])["rolled_back"])
        again = rollback_alias_convergence(self.store, result["run_id"])
        self.assertFalse(again["rolled_back"])
        self.assertTrue(again["idempotent"])
        self.assertFalse(self.store._conn.in_transaction)
        other = sqlite3.connect(
            os.path.join(self.tmp.name, "platform.db"), timeout=0)
        try:
            other.execute("BEGIN IMMEDIATE")
            other.execute(
                "UPDATE agents SET enabled=enabled WHERE id='gpt-web'")
            other.commit()
        finally:
            other.close()

    def test_second_apply_is_idempotent_plan(self):
        self.add_task("queued", "work", "queued", 10, "gpt-web")
        apply_alias_convergence(self.store, {"gpt-web": "chatgpt"}, apply=True, now=100.0)
        plan = plan_alias_convergence(self.store, {"gpt-web": "chatgpt"})
        self.assertEqual(plan["items"][0]["status"], "noop")


    def test_active_assigned_reviewer_blocks_convergence(self):
        # In-flight review referencing the old seat only via
        # assigned_reviewer_id must still block convergence.
        self.add_task("reviewing", "review", "reviewing", 10,
                      assignee="chatgpt", assigned_reviewer="gpt-web")
        plan = plan_alias_convergence(self.store, {"gpt-web": "chatgpt"})
        self.assertEqual(plan["items"][0]["status"], "blocked")
        self.assertTrue(plan["items"][0]["reason"].startswith("active_task:"))
        with self.assertRaises(ValueError):
            apply_alias_convergence(self.store, {"gpt-web": "chatgpt"},
                                    apply=True, now=100.0)

    def test_rollback_restores_preexisting_alias_rows(self):
        self.add_task("queued", "work", "queued", 10, "gpt-web")
        self.store._conn.execute(
            "INSERT INTO web_seat_aliases(old_id,target_id,created_by,created_at,reason)"
            " VALUES('gpt-web','claude','seed',1.0,'preexisting')")
        self.store._conn.execute(
            "INSERT INTO seat_id_aliases(old_id,new_id,created_at,expires_at)"
            " VALUES('gpt-web','claude',1.0,9999999999.0)")
        self.store._conn.commit()
        result = apply_alias_convergence(self.store, {"gpt-web": "chatgpt"},
                                         apply=True, actor="test", now=100.0)
        self.assertEqual(self.store._conn.execute(
            "SELECT target_id FROM web_seat_aliases WHERE old_id='gpt-web'"
        ).fetchone()[0], "chatgpt")
        rollback_alias_convergence(self.store, result["run_id"])
        self.assertEqual(tuple(self.store._conn.execute(
            "SELECT target_id,created_by,created_at,reason FROM web_seat_aliases"
            " WHERE old_id='gpt-web'").fetchone()),
            ("claude", "seed", 1.0, "preexisting"))
        self.assertEqual(tuple(self.store._conn.execute(
            "SELECT new_id,created_at,expires_at FROM seat_id_aliases"
            " WHERE old_id='gpt-web'").fetchone()),
            ("claude", 1.0, 9999999999.0))

    def test_protected_and_disabled_mapping_rejected(self):
        for agent_id in ("owner", "app", "muse", "local-app", "grok-chat"):
            self.add_agent(agent_id)
        self.add_agent("boss", scopes=("owner",))
        self.add_agent("gone", deleted_at=5.0)
        self.add_agent("disabled-target", enabled=0)
        cases = [
            ({"owner": "chatgpt"}, "protected_identity"),
            ({"app": "chatgpt"}, "protected_identity"),
            ({"muse": "chatgpt"}, "protected_identity"),
            ({"local-app": "app"}, "protected_identity"),
            ({"grok-chat": "chatgpt"}, "protected_identity"),
            ({"boss": "chatgpt"}, "protected_identity"),
            ({"gpt-web": "app"}, "protected_identity"),
            ({"gone": "chatgpt"}, "old_identity_deleted"),
            ({"gpt-web": "disabled-target"}, "disabled_canonical_target"),
        ]
        for mapping, reason in cases:
            plan = plan_alias_convergence(self.store, mapping)
            self.assertEqual(plan["items"][0]["status"], "blocked", mapping)
            self.assertEqual(plan["items"][0]["reason"], reason, mapping)
            with self.assertRaises(ValueError, msg=str(mapping)):
                apply_alias_convergence(self.store, mapping, apply=True, now=100.0)
        # The owner/app chair seat itself is untouched by the refusals.
        self.assertEqual(self.store._conn.execute(
            "SELECT enabled FROM agents WHERE id='app'").fetchone()[0], 1)

    def test_watchdog_candidate_filter_hard_excludes(self):
        for agent_id in ("app", "muse", "local-app", "grok-chat"):
            self.add_agent(agent_id)
        self.add_agent("boss", scopes=("coordinator",))
        self.add_agent("seat-test", roles=("dev",))
        self.add_agent("gone", deleted_at=5.0)
        self.add_agent("off", enabled=0)
        self.add_agent("reviewer-only", roles=("review",))
        self.add_agent("worker", roles=("dev", "review"))
        result = filter_watchdog_candidates(
            self.store,
            ["app", "muse", "local-app", "grok-chat", "boss", "seat-test",
             "gone", "off", "missing", "reviewer-only", "worker"],
            kind="work")
        self.assertEqual(result["eligible"], ["worker"])
        reasons = {item["id"]: item["reason"] for item in result["excluded"]}
        self.assertEqual(reasons["app"], "protected_identity")
        self.assertEqual(reasons["seat-test"], "test_seat")
        self.assertEqual(reasons["gone"], "identity_deleted")
        self.assertEqual(reasons["off"], "identity_disabled")
        self.assertEqual(reasons["reviewer-only"], "review_only_for_work")
        # Review-only seats may still take review work.
        review = filter_watchdog_candidates(
            self.store, ["reviewer-only"], kind="review")
        self.assertEqual(review["eligible"], ["reviewer-only"])


if __name__ == "__main__":
    unittest.main()
