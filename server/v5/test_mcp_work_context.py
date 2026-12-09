# Tests for the read-only get_work_context composite MCP tool.
import unittest

import v5_platform as vp
from test_mcp_composite_tools import CompositeToolsBase

TASK_KEYS = {
    "task_id", "project_id", "kind", "title", "state", "state_label",
    "round", "max_rounds", "version", "rework_pending", "lease_until",
    "lease_remaining_seconds", "updated_at",
}
EVENT_KEYS = {
    "seq", "task_id", "at", "who", "kind", "text_preview", "actor_id",
    "generation",
}
FORBIDDEN_KEYS = {
    "goal", "feedback", "verdict", "decision_reason", "branch", "commit",
    "commit_sha", "pr_url", "delivery_files", "summary", "claimed_by_id",
    "assignee_id", "reviewer_id",
}


def _all_task_items(context):
    items = []
    for group in context["my_tasks"]["groups"].values():
        items.extend(group)
    items.extend(context["review_tasks"]["items"])
    return items


def _assert_clean_keys(self, value):
    if isinstance(value, dict):
        self.assertFalse(FORBIDDEN_KEYS.intersection(value.keys()))
        for child in value.values():
            _assert_clean_keys(self, child)
    elif isinstance(value, list):
        for child in value:
            _assert_clean_keys(self, child)


class TestWorkContext(CompositeToolsBase):
    def test_tool_registered_and_read_only(self):
        names = {d["name"] for d in vp.AGENT_TOOL_DEFS}
        self.assertIn("get_work_context", names)
        self.assertNotIn("get_work_context", vp._GITHUB_WRITE_TOOLS)
        _, listing = self.client.rpc("tools/list", token=self.seat_tok)
        listed = {t["name"] for t in listing["result"]["tools"]}
        self.assertIn("get_work_context", listed)

    def test_empty_context_returns_whitelisted_empty_groups(self):
        is_err, res = self.call("get_work_context", {})
        self.assertFalse(is_err, res)
        self.assertEqual(res["agent_id"], self.seat_id)
        self.assertEqual(res["my_tasks"]["total"], 0)
        self.assertEqual(res["review_tasks"]["count"], 0)
        self.assertEqual(res["recent_events"]["count"], 0)
        self.assertEqual(res["recent_events"]["limit"], 10)
        _assert_clean_keys(self, res)

    def test_returns_own_task_lease_reviewer_task_and_recent_event(self):
        work_task = self._start_task(
            "proj-context", "Work Task", reviewer_id=self.seat_id)
        review_task = self._start_task(
            "proj-context", "Review Task", agent_id=self.seat_id,
            reviewer_id=self.other_id)
        is_err, _ = self.call("claim_task", {"task_id": work_task})
        self.assertFalse(is_err)

        self.store._conn.execute(
            "INSERT INTO task_events (task_id, at, who, kind, text, actor_id,"
            " generation) VALUES (?,?,?,?,?,?,?)",
            (work_task, 1796680000.0, "owner", "input",
             "Work context event", None, 1))
        self.store._conn.commit()

        is_err, own = self.call("get_work_context", {"agent_id": self.seat_id})
        self.assertFalse(is_err, own)
        own_items = {item["task_id"]: item
                     for item in _all_task_items(own)}
        self.assertIn(work_task, own_items)
        claimed = own_items[work_task]
        self.assertEqual(claimed["state"], "claimed")
        self.assertIsNotNone(claimed["lease_until"])
        self.assertGreater(claimed["lease_remaining_seconds"], 0)
        # The first task also reviews to the seat; only the second task is
        # queued for the reviewer seat.
        self.assertIn(review_task, own_items)
        self.assertEqual(own["review_tasks"]["count"], 1)
        self.assertEqual(own["review_tasks"]["items"][0]["task_id"], work_task)
        self.assertGreaterEqual(own["recent_events"]["count"], 1)
        matched = [e for e in own["recent_events"]["items"]
                   if e["task_id"] == work_task
                   and e["text_preview"] == "Work context event"]
        self.assertEqual(len(matched), 1)

        is_err, reviewer = self.call(
            "get_work_context", {"agent_id": self.other_id}, token=self.other_tok)
        self.assertFalse(is_err, reviewer)
        reviewer_items = {item["task_id"]: item
                          for item in _all_task_items(reviewer)}
        self.assertIn(review_task, reviewer_items)
        self.assertEqual(reviewer["review_tasks"]["count"], 1)
        _assert_clean_keys(self, own)
        _assert_clean_keys(self, reviewer)

    def test_task_and_event_payloads_use_fixed_whitelist(self):
        task_id = self._start_task("proj-whitelist", "Whitelist Task")
        self.store._conn.execute(
            "INSERT INTO task_events (task_id, at, who, kind, text, actor_id,"
            " generation) VALUES (?,?,?,?,?,?,?)",
            (task_id, 1796680001.0, "owner", "input", "Second event", None, 1))
        self.store._conn.commit()

        is_err, res = self.call("get_work_context", {})
        self.assertFalse(is_err, res)
        for item in _all_task_items(res):
            self.assertEqual(set(item.keys()), TASK_KEYS)
        for event in res["recent_events"]["items"]:
            self.assertEqual(set(event.keys()), EVENT_KEYS)

    def test_seat_cannot_read_another_seat_context(self):
        is_err, msg = self.call(
            "get_work_context", {"agent_id": self.other_id})
        self.assertTrue(is_err)
        self.assertIn("只能查看自己", msg)

    def test_invalid_event_limit_rejected(self):
        for bad in (0, 21, True, "5"):
            is_err, msg = self.call(
                "get_work_context", {"event_limit": bad})
            self.assertTrue(is_err, f"expected error for {bad!r}")
            self.assertIn("event_limit", msg)

    def test_get_work_context_has_no_side_effects(self):
        # An expired claim must stay untouched: no sweep, no state change,
        # no new events. The expired claim reads as queued with no lease.
        work_task = self._start_task("proj-noop", "Noop Task")
        is_err, _ = self.call("claim_task", {"task_id": work_task})
        self.assertFalse(is_err)
        # Expire the lease directly, bypassing any sweep.
        self.store._conn.execute(
            "UPDATE tasks SET lease_until=? WHERE task_id=?",
            (1796680000.0, work_task))
        self.store._conn.commit()
        tasks_before = [dict(r) for r in self.store._conn.execute(
            "SELECT * FROM tasks ORDER BY task_id").fetchall()]
        events_before = [dict(r) for r in self.store._conn.execute(
            "SELECT * FROM task_events ORDER BY seq").fetchall()]
        is_err, res = self.call("get_work_context", {})
        self.assertFalse(is_err, res)
        tasks_after = [dict(r) for r in self.store._conn.execute(
            "SELECT * FROM tasks ORDER BY task_id").fetchall()]
        events_after = [dict(r) for r in self.store._conn.execute(
            "SELECT * FROM task_events ORDER BY seq").fetchall()]
        self.assertEqual(tasks_after, tasks_before)
        self.assertEqual(events_after, events_before)
        own_items = {item["task_id"]: item
                     for item in _all_task_items(res)}
        self.assertIn(work_task, own_items)
        expired = own_items[work_task]
        self.assertEqual(expired["state"], "queued")
        self.assertIsNone(expired["lease_until"])
        self.assertIsNone(expired["lease_remaining_seconds"])


if __name__ == "__main__":
    unittest.main()
