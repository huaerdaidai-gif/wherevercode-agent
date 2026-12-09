# End-to-end event-binding consumption (release task 02548fcc,
# contract unification after ChatGPT's reconciliation catch).
#
# The unified read contract is ONE shape: task_events rows carry
# actor_id + generation (never a second "attempt" column). This
# test drives a real two-generation lifecycle over HTTP, pulls the
# events back through the real supervision_snapshot read path,
# feeds them into the candidate's actual consumption module
# (awm.mcp_event_inbox.EventInbox), and applies the reconciliation
# predicate the supervision side uses:
#   - executor events (claimed/progress/submitted) are current
#     evidence iff generation == the task's current attempt;
#     an older generation is stale and rejected as current;
#   - verdict events carry the generation their review was opened
#     under (reviews.bound_generation), so they join 1:1.
# Re-consuming the same snapshot page must be a no-op (the inbox
# raises on an identity conflict, so a second contract shape
# would explode here, not pass silently).
import os
import tempfile
import unittest

from test_v5_platform import ServerMixin
from awm.mcp_event_inbox import EventInbox

SHA = "abc123abc123abc123abc123abc123abc123abcd"
EXECUTOR_KINDS = ("claimed", "progress", "submitted")


class TestEventConsumptionE2E(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.rev_id, self.rev = self.make_agent(name="rev")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "e2e-chan"})
        self.chan = created["id"]
        for member in (self.dev_id, self.rev_id):
            self.client.tool_text(self.owner, "agent_channel_add_member",
                                  {"channel_id": self.chan, "agent_id": member})

    def tearDown(self):
        self.stop_server()

    def call(self, token, name, args=None):
        _, is_err, res = self.client.tool_text(token, name, args or {})
        return is_err, res

    def snapshot_events(self, tid):
        out, after = [], 0
        while True:
            err, res = self.call(self.owner, "supervision_snapshot",
                                 {"after_seq": after})
            self.assertFalse(err, res)
            out.extend(e for e in res["events"] if e["task_id"] == tid)
            nxt = res["next_after_seq"]
            if nxt == after or not res["events"]:
                return out
            after = nxt

    def test_two_generations_snapshot_to_inbox(self):
        err, res = self.call(self.owner, "start_task", {
            "project_id": "proj-x", "cloud_channel_id": self.chan,
            "goal": "e2e binding", "agent": self.dev_id,
            "reviewer": self.rev_id})
        self.assertFalse(err, res)
        tid = res["task"]["task_id"]

        # Generation 1: claim, submit, changes requested.
        err, claimed = self.call(self.dev, "claim_task",
                                 {"task_id": tid, "attempt_id": "g1c"})
        self.assertFalse(err, claimed)
        self.assertEqual(claimed["execution_generation"], 1)
        err, res = self.call(self.dev, "submit_result", {
            "task_id": tid, "summary": "v1", "commit": SHA,
            "branch": "task/x", "attempt_id": "g1s"})
        self.assertFalse(err, res)
        err, mine = self.call(self.rev, "list_my_tasks")
        review1 = mine["tasks"][0]["task_id"]
        err, _ = self.call(self.rev, "claim_task",
                           {"task_id": review1, "attempt_id": "g1rc"})
        self.assertFalse(err)
        err, res = self.call(self.rev, "submit_result", {
            "task_id": review1, "summary": "redo", "attempt_id": "g1rv",
            "verdict": "changes_requested"})
        self.assertFalse(err, res)

        # Generation 2: rework claim, progress, submit, approved.
        err, claimed = self.call(self.dev, "claim_task",
                                 {"task_id": tid, "attempt_id": "g2c"})
        self.assertFalse(err, claimed)
        self.assertEqual(claimed["execution_generation"], 2)
        err, res = self.call(self.dev, "report_progress", {
            "task_id": tid, "text": "fixing", "attempt_id": "g2p"})
        self.assertFalse(err, res)
        err, res = self.call(self.dev, "submit_result", {
            "task_id": tid, "summary": "v2", "commit": SHA,
            "branch": "task/x", "attempt_id": "g2s"})
        self.assertFalse(err, res)
        err, mine = self.call(self.rev, "list_my_tasks")
        review2 = mine["tasks"][0]["task_id"]
        err, _ = self.call(self.rev, "claim_task",
                           {"task_id": review2, "attempt_id": "g2rc"})
        self.assertFalse(err)
        err, res = self.call(self.rev, "submit_result", {
            "task_id": review2, "summary": "ok", "attempt_id": "g2rv",
            "verdict": "approve"})
        self.assertFalse(err, res)

        events = self.snapshot_events(tid)
        self.assertTrue(events)
        # One contract shape only: no event may carry an "attempt"
        # key; bound events carry actor_id + generation.
        for e in events:
            self.assertNotIn("attempt", e)
        by_kind = {}
        for e in events:
            by_kind.setdefault(e["kind"], []).append(e)

        created = by_kind["created"][0]
        self.assertEqual(created["actor_id"], self.owner_id)
        self.assertEqual(created["generation"], 0)

        current_attempt = 2
        executor = [e for e in events if e["kind"] in EXECUTOR_KINDS]
        accepted = [e for e in executor
                    if e["generation"] == current_attempt]
        stale = [e for e in executor
                 if e["generation"] is not None
                 and e["generation"] < current_attempt]
        # New generation accepted, old generation rejected as stale.
        self.assertEqual({e["kind"] for e in accepted},
                         {"claimed", "progress", "submitted"})
        self.assertTrue(all(e["actor_id"] == self.dev_id for e in accepted))
        self.assertEqual({e["kind"] for e in stale},
                         {"claimed", "submitted"})
        self.assertTrue(all(e["generation"] == 1 for e in stale))

        # Each task's events carry that task's own generation: the
        # second review is on its round 1 while the parent work is
        # on generation 2 - the review's verdict event says 1, the
        # parent's adjudication events say what they adjudicated.
        review2_events = self.snapshot_events(review2)
        r2_by_kind = {}
        for e in review2_events:
            r2_by_kind.setdefault(e["kind"], []).append(e)
        self.assertEqual(r2_by_kind["claimed"][0]["generation"], 1)
        self.assertEqual(r2_by_kind["verdict"][0]["generation"], 1)
        self.assertEqual(r2_by_kind["verdict"][0]["actor_id"], self.rev_id)
        review1_events = self.snapshot_events(review1)
        r1_verdict = [e for e in review1_events if e["kind"] == "verdict"]
        self.assertEqual(r1_verdict[0]["generation"], 1)

        # Verdict events join on bound_generation.
        self.assertEqual(by_kind["changes_requested"][0]["generation"], 1)
        self.assertEqual(by_kind["changes_requested"][0]["actor_id"],
                         self.rev_id)
        self.assertEqual(by_kind["approved"][0]["generation"], 2)
        self.assertEqual(by_kind["approved"][0]["actor_id"], self.rev_id)

        # The actual consumption module takes the snapshot shape
        # as-is, and a duplicate pass is a no-op.
        path = os.path.join(tempfile.mkdtemp(), "inbox.db")
        inbox = EventInbox(path)
        try:
            for e in events:
                inbox.consume("proj-x", e)
            stored = inbox.read("proj-x", after=0, limit=200)
            self.assertEqual(len(stored), len(events))
            for e in events:
                inbox.consume("proj-x", e)  # must not raise
            self.assertEqual(len(inbox.read("proj-x", after=0, limit=200)),
                             len(events))
        finally:
            inbox.close()


if __name__ == "__main__":
    unittest.main()
