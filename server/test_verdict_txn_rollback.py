# Transaction rollback proof for submit_verdict (release task
# 02548fcc, ChatGPT evidence item): the method updates the review
# task first and writes events after, with two commits and no
# explicit rollback. Inject a failure at the verdict event write,
# then verify through an INDEPENDENT database connection that
# neither the parent task, the review task, the event stream nor
# the idempotency records show any partial commit - including
# after a later, unrelated successful commit on the same store
# connection (which would flush a lingering transaction).
import sqlite3
import unittest

from test_v5_platform import ServerMixin

SHA = "abc123abc123abc123abc123abc123abc123abcd"


class TestVerdictTxnRollback(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.rev_id, self.rev = self.make_agent(name="rev")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "txn-chan"})
        self.chan = created["id"]
        for member in (self.dev_id, self.rev_id):
            self.client.tool_text(self.owner, "agent_channel_add_member",
                                  {"channel_id": self.chan,
                                   "agent_id": member})

    def tearDown(self):
        self.stop_server()

    def call(self, token, name, args=None):
        _, is_err, res = self.client.tool_text(token, name, args or {})
        return is_err, res

    def independent(self, sql, values=()):
        conn = sqlite3.connect(self.store._conn.execute(
            "PRAGMA database_list").fetchone()[2])
        conn.row_factory = sqlite3.Row
        try:
            return [dict(r) for r in conn.execute(sql, values)]
        finally:
            conn.close()

    def test_verdict_event_failure_rolls_back_everything(self):
        err, res = self.call(self.owner, "start_task", {
            "project_id": "proj-x", "cloud_channel_id": self.chan,
            "goal": "txn proof", "agent": self.dev_id,
            "reviewer": self.rev_id})
        self.assertFalse(err, res)
        tid = res["task"]["task_id"]
        err, claimed = self.call(self.dev, "claim_task",
                                 {"task_id": tid, "attempt_id": "t1c"})
        self.assertFalse(err, claimed)
        err, res = self.call(self.dev, "submit_result", {
            "task_id": tid, "summary": "v1", "commit": SHA,
            "branch": "task/x", "attempt_id": "t1s"})
        self.assertFalse(err, res)
        err, mine = self.call(self.rev, "list_my_tasks")
        review_id = mine["tasks"][0]["task_id"]
        err, rclaimed = self.call(self.rev, "claim_task", {
            "task_id": review_id, "attempt_id": "t1rc"})
        self.assertFalse(err, rclaimed)
        gen = rclaimed["execution_generation"]
        nonce = rclaimed["execution_nonce"]
        before_work = self.independent(
            "SELECT state, verdict FROM tasks WHERE task_id=?", (tid,))
        before_review = self.independent(
            "SELECT state, verdict FROM tasks WHERE task_id=?",
            (review_id,))
        self.assertEqual(before_work[0]["state"], "reviewing")
        self.assertEqual(before_review[0]["state"], "claimed")

        store = self.store
        original_event = store._event

        def exploding_event(tid_, who, kind, text, **kwargs):
            if kind == "verdict":
                raise RuntimeError("simulated crash at verdict event")
            return original_event(tid_, who, kind, text, **kwargs)

        store._event = exploding_event
        try:
            with self.assertRaises(RuntimeError):
                store.submit_verdict(
                    review_id, self.rev_id, "rev", "approve", "ok",
                    attempt_id="t1rv", execution_generation=gen,
                    execution_nonce=nonce)
        finally:
            store._event = original_event

        def assert_unchanged(stage):
            work = self.independent(
                "SELECT state, verdict FROM tasks WHERE task_id=?",
                (tid,))
            review = self.independent(
                "SELECT state, verdict FROM tasks WHERE task_id=?",
                (review_id,))
            self.assertEqual(work, before_work, stage)
            self.assertEqual(review, before_review, stage)
            events = self.independent(
                "SELECT kind FROM task_events WHERE task_id IN (?,?)"
                " AND kind IN ('verdict','approved','changes_requested',"
                "'verdict_ignored','rounds_exceeded')",
                (tid, review_id))
            self.assertEqual(events, [], stage)
            idem = self.independent(
                "SELECT COUNT(*) AS n FROM idempotency"
                " WHERE task_id=? AND action='submit_result'",
                (review_id,))
            self.assertEqual(idem[0]["n"], 0, stage)

        assert_unchanged("immediately after failure")
        # An unrelated successful commit on the same connection must
        # not flush a lingering partial transaction either.
        store.post_message(self.dev_id, "dev", self.chan, "unrelated")
        store._conn.commit()
        assert_unchanged("after unrelated commit")

        # The same attempt then retries cleanly and takes effect.
        result = store.submit_verdict(
            review_id, self.rev_id, "rev", "approve", "ok",
            attempt_id="t1rv", execution_generation=gen,
            execution_nonce=nonce)
        self.assertTrue(result["ok"])
        work = self.independent(
            "SELECT state FROM tasks WHERE task_id=?", (tid,))
        self.assertEqual(work[0]["state"], "approved")
        events = self.independent(
            "SELECT kind FROM task_events WHERE task_id=?"
            " AND kind='verdict'", (review_id,))
        self.assertEqual(len(events), 1)


class TestVerdictEdgeBranchRollback(ServerMixin, unittest.TestCase):
    """The two edge branches of submit_verdict that write a second
    event on the parent (verdict_ignored, rounds_exceeded) get the
    same rollback proof: explode on that branch's event and verify
    through an independent connection."""

    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.rev_id, self.rev = self.make_agent(name="rev")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "edge-chan"})
        self.chan = created["id"]
        for member in (self.dev_id, self.rev_id):
            self.client.tool_text(self.owner, "agent_channel_add_member",
                                  {"channel_id": self.chan,
                                   "agent_id": member})

    def tearDown(self):
        self.stop_server()

    def call(self, token, name, args=None):
        _, is_err, res = self.client.tool_text(token, name, args or {})
        return is_err, res

    def independent(self, sql, values=()):
        conn = sqlite3.connect(self.store._conn.execute(
            "PRAGMA database_list").fetchone()[2])
        conn.row_factory = sqlite3.Row
        try:
            return [dict(r) for r in conn.execute(sql, values)]
        finally:
            conn.close()

    def reviewing_pair(self):
        err, res = self.call(self.owner, "start_task", {
            "project_id": "proj-x", "cloud_channel_id": self.chan,
            "goal": "edge proof", "agent": self.dev_id,
            "reviewer": self.rev_id})
        self.assertFalse(err, res)
        tid = res["task"]["task_id"]
        self.call(self.dev, "claim_task", {"task_id": tid,
                                           "attempt_id": "e1c"})
        err, res = self.call(self.dev, "submit_result", {
            "task_id": tid, "summary": "v1", "commit": SHA,
            "branch": "task/x", "attempt_id": "e1s"})
        self.assertFalse(err, res)
        err, mine = self.call(self.rev, "list_my_tasks")
        review_id = mine["tasks"][0]["task_id"]
        err, rc = self.call(self.rev, "claim_task", {
            "task_id": review_id, "attempt_id": "e1rc"})
        self.assertFalse(err, rc)
        return tid, review_id, rc["execution_generation"], \
            rc["execution_nonce"]

    def explode_on(self, kind):
        store = self.store
        original = store._event

        def exploding(tid_, who, k, text, **kwargs):
            if k == kind:
                raise RuntimeError(f"simulated crash at {kind}")
            return original(tid_, who, k, text, **kwargs)

        store._event = exploding
        return original

    def test_verdict_ignored_failure_rolls_back(self):
        tid, review_id, gen, nonce = self.reviewing_pair()
        # Parent leaves REVIEWING before the verdict lands.
        self.store._update(tid, state="cancelled")
        self.store._conn.commit()
        original = self.explode_on("verdict_ignored")
        try:
            with self.assertRaises(RuntimeError):
                self.store.submit_verdict(
                    review_id, self.rev_id, "rev", "approve", "late",
                    attempt_id="e1rv", execution_generation=gen,
                    execution_nonce=nonce)
        finally:
            self.store._event = original
        review = self.independent(
            "SELECT state, verdict FROM tasks WHERE task_id=?",
            (review_id,))
        self.assertEqual(review, [{"state": "claimed", "verdict": None}])
        events = self.independent(
            "SELECT kind FROM task_events WHERE task_id IN (?,?)"
            " AND kind IN ('verdict','verdict_ignored')",
            (tid, review_id))
        self.assertEqual(events, [])
        result = self.store.submit_verdict(
            review_id, self.rev_id, "rev", "approve", "late",
            attempt_id="e1rv", execution_generation=gen,
            execution_nonce=nonce)
        self.assertTrue(result["ok"])
        review = self.independent(
            "SELECT state FROM tasks WHERE task_id=?", (review_id,))
        self.assertEqual(review[0]["state"], "done")

    def test_rounds_exceeded_failure_rolls_back(self):
        tid, review_id, gen, nonce = self.reviewing_pair()
        self.store._update(tid, round=3)
        self.store._conn.commit()
        original = self.explode_on("rounds_exceeded")
        try:
            with self.assertRaises(RuntimeError):
                self.store.submit_verdict(
                    review_id, self.rev_id, "rev", "changes_requested",
                    "still not right", attempt_id="e1rv",
                    execution_generation=gen, execution_nonce=nonce)
        finally:
            self.store._event = original
        work = self.independent(
            "SELECT state, verdict FROM tasks WHERE task_id=?", (tid,))
        self.assertEqual(work, [{"state": "reviewing", "verdict": None}])
        review = self.independent(
            "SELECT state FROM tasks WHERE task_id=?", (review_id,))
        self.assertEqual(review[0]["state"], "claimed")
        result = self.store.submit_verdict(
            review_id, self.rev_id, "rev", "changes_requested",
            "still not right", attempt_id="e1rv",
            execution_generation=gen, execution_nonce=nonce)
        self.assertTrue(result["ok"])
        work = self.independent(
            "SELECT state FROM tasks WHERE task_id=?", (tid,))
        self.assertEqual(work[0]["state"], "needs_decision")


if __name__ == "__main__":
    unittest.main()
