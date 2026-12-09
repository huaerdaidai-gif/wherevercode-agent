# Event-level actor/generation binding (release task 02548fcc).
# task_events rows written by lifecycle actions carry the acting
# agent's id and the execution generation the action ran under, so
# supervision reconciliation never infers either from display names
# or free text. Events written before the contract keep NULL in both
# columns (pre-contract) and are never backfilled.
import unittest

from test_v5_platform import ServerMixin

SHA = "abc123abc123abc123abc123abc123abc123abcd"


class TestEventBinding(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.rev_id, self.rev = self.make_agent(name="rev")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "bind-chan"})
        self.chan = created["id"]
        for member in (self.dev_id, self.rev_id):
            self.client.tool_text(self.owner, "agent_channel_add_member",
                                  {"channel_id": self.chan, "agent_id": member})

    def tearDown(self):
        self.stop_server()

    def call(self, token, name, args=None):
        _, is_err, res = self.client.tool_text(token, name, args or {})
        return is_err, res

    def start_task(self):
        err, res = self.call(self.owner, "start_task", {
            "project_id": "proj-x", "cloud_channel_id": self.chan,
            "goal": "event binding", "agent": self.dev_id,
            "reviewer": self.rev_id})
        self.assertFalse(err, res)
        return res["task"]["task_id"]

    def events(self, tid):
        return self.store.task_events(tid, limit=200)

    def by_kind(self, tid, kind):
        return [e for e in self.events(tid) if e["kind"] == kind]

    def test_chain_binds_actor_and_generation(self):
        tid = self.start_task()
        err, claimed = self.call(self.dev, "claim_task",
                                 {"task_id": tid, "attempt_id": "c1"})
        self.assertFalse(err, claimed)
        self.assertEqual(claimed["execution_generation"], 1)
        err, res = self.call(self.dev, "report_progress", {
            "task_id": tid, "text": "working", "attempt_id": "p1"})
        self.assertFalse(err, res)
        err, res = self.call(self.dev, "submit_result", {
            "task_id": tid, "summary": "done", "commit": SHA,
            "branch": "task/x", "attempt_id": "s1"})
        self.assertFalse(err, res)

        claimed_ev = self.by_kind(tid, "claimed")
        self.assertEqual(len(claimed_ev), 1)
        self.assertEqual(claimed_ev[0]["actor_id"], self.dev_id)
        self.assertEqual(claimed_ev[0]["generation"], 1)
        progress_ev = self.by_kind(tid, "progress")
        self.assertEqual(progress_ev[0]["actor_id"], self.dev_id)
        self.assertEqual(progress_ev[0]["generation"], 1)
        submitted_ev = self.by_kind(tid, "submitted")
        self.assertEqual(submitted_ev[0]["actor_id"], self.dev_id)
        self.assertEqual(submitted_ev[0]["generation"], 1)

        # Review leg: the verdict binds the reviewer's id and the
        # generation the review was opened under.
        err, mine = self.call(self.rev, "list_my_tasks")
        self.assertFalse(err)
        review_id = mine["tasks"][0]["task_id"]
        err, _ = self.call(self.rev, "claim_task",
                           {"task_id": review_id, "attempt_id": "rc1"})
        self.assertFalse(err)
        err, res = self.call(self.rev, "submit_result", {
            "task_id": review_id, "summary": "looks good",
            "verdict": "approve", "attempt_id": "rv1"})
        self.assertFalse(err, res)
        verdict_ev = self.by_kind(review_id, "verdict")
        self.assertEqual(verdict_ev[0]["actor_id"], self.rev_id)
        self.assertEqual(verdict_ev[0]["generation"], 1)
        approved_ev = self.by_kind(tid, "approved")
        self.assertEqual(approved_ev[0]["actor_id"], self.rev_id)
        self.assertEqual(approved_ev[0]["generation"], 1)

    def test_rejected_stale_submit_writes_no_event(self):
        tid = self.start_task()
        err, _ = self.call(self.dev, "claim_task",
                           {"task_id": tid, "attempt_id": "c1"})
        self.assertFalse(err)
        before = len(self.events(tid))
        err, res = self.call(self.dev, "submit_result", {
            "task_id": tid, "summary": "stale", "commit": SHA,
            "execution_generation": 0, "attempt_id": "s-stale"})
        self.assertTrue(err)
        self.assertEqual(len(self.events(tid)), before)
        self.assertEqual(self.by_kind(tid, "submitted"), [])

    def test_legacy_event_reads_with_null_binding(self):
        tid = self.start_task()
        self.store._conn.execute(
            "INSERT INTO task_events (task_id, at, who, kind, text)"
            " VALUES (?,?,?,?,?)",
            (tid, 1.0, "旧系统", "created", "pre-contract event"))
        self.store._conn.commit()
        legacy = [e for e in self.events(tid)
                  if e["text"] == "pre-contract event"]
        self.assertEqual(len(legacy), 1)
        self.assertIsNone(legacy[0]["actor_id"])
        self.assertIsNone(legacy[0]["generation"])
        one = self.store.event_by_seq(legacy[0]["seq"])
        self.assertIsNone(one["actor_id"])
        self.assertIsNone(one["generation"])

    def test_events_after_exposes_binding(self):
        tid = self.start_task()
        err, _ = self.call(self.dev, "claim_task",
                           {"task_id": tid, "attempt_id": "c1"})
        self.assertFalse(err)
        rows = self.store.events_after(0, limit=200)
        claimed = [e for e in rows if e["kind"] == "claimed"]
        self.assertEqual(claimed[0]["actor_id"], self.dev_id)
        self.assertEqual(claimed[0]["generation"], 1)


if __name__ == "__main__":
    unittest.main()
