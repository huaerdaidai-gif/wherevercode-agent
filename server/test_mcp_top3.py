import sqlite3
import threading
import unittest

from mcp_top3 import cancel_review, inbox_poll, onboard


class Store:
    def __init__(self):
        self._lock = threading.RLock()
        self._conn = sqlite3.connect(":memory:", check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self._conn.executescript("""
        CREATE TABLE tasks(task_id TEXT PRIMARY KEY, kind TEXT, parent_id TEXT,
          assignee_id TEXT, reviewer_id TEXT, claimed_by_id TEXT, title TEXT,
          state TEXT, version INTEGER, attempt INTEGER, cancel_pending INTEGER,
          lease_until REAL, reviewer_name TEXT, claimed_by_name TEXT, updated_at REAL);
        CREATE TABLE task_events(seq INTEGER PRIMARY KEY AUTOINCREMENT, task_id TEXT,
          at REAL, who TEXT, kind TEXT, text TEXT, actor_id TEXT, generation INTEGER);
        """)

    def for_assignee(self, aid):
        return self._conn.execute("SELECT * FROM tasks WHERE assignee_id=?", (aid,)).fetchall()


class TopThreeTests(unittest.TestCase):
    def setUp(self):
        self.store = Store()
        self.agent = {"id": "dev", "name": "Dev", "scopes": ["wherevercode"], "roles": ["dev"]}
        self.store._conn.execute("INSERT INTO tasks VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            ("work", "work", None, "dev", "reviewer", None, "Build", "queued", 1, 0, 0, None, "Rev", None, 0))
        self.store._conn.execute("INSERT INTO tasks VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            ("review", "review", "work", "reviewer", "reviewer", "reviewer", "Review", "reviewing", 1, 1, 0, 99, "Rev", "Rev", 0))
        self.store._conn.commit()

    def test_onboard_is_role_filtered_and_read_only(self):
        before = self.store._conn.execute("SELECT state FROM tasks WHERE task_id='work'").fetchone()[0]
        result = onboard(self.store, self.agent)
        self.assertEqual(result["agent"]["id"], "dev")
        self.assertIn("claim_task", result["recommended_tools"])
        self.assertEqual(before, self.store._conn.execute("SELECT state FROM tasks WHERE task_id='work'").fetchone()[0])

    def test_inbox_cursor_and_visibility(self):
        self.store._conn.execute("INSERT INTO task_events(task_id,at,who,kind,text,actor_id,generation) VALUES ('work',0,'x','assigned','x','x',1)")
        self.store._conn.commit()
        result = inbox_poll(self.store, self.agent, 0, 0)
        self.assertEqual(result["next_cursor"], 1)
        self.assertEqual(result["events"][0]["kind"], "assigned")
        self.assertEqual(inbox_poll(self.store, self.agent, 1, 0)["timed_out"], True)

    def test_inbox_long_poll_timeout_is_bounded(self):
        result = inbox_poll(self.store, self.agent, 0, 0.01)
        self.assertEqual(result["events"], [])
        self.assertTrue(result["timed_out"])

    def test_cancel_review_requeues_parent_and_cleans_review(self):
        reviewer = {"id": "reviewer", "name": "Rev", "scopes": ["wherevercode"], "roles": ["review"]}
        result = cancel_review(self.store, reviewer, "review", "reviewer unavailable")
        self.assertEqual(result["state"], "queued")
        parent = self.store._conn.execute("SELECT state,reviewer_id,lease_until FROM tasks WHERE task_id='work'").fetchone()
        child = self.store._conn.execute("SELECT state,reviewer_id,lease_until FROM tasks WHERE task_id='review'").fetchone()
        self.assertEqual(tuple(parent), ("queued", None, None))
        self.assertEqual(tuple(child), ("cancelled", None, None))
        kinds = [r[0] for r in self.store._conn.execute("SELECT kind FROM task_events ORDER BY seq")]
        self.assertEqual(kinds, ["review_cancelled", "review_requeued"])


if __name__ == "__main__":
    unittest.main()
