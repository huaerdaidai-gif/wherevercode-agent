"""Autopilot tests, including the 5-minute claimed-stall boundary."""
import unittest
from task_autopilot import Snap, plan

NOW = 1_000_000.0
OLD = NOW - 3600


class AutopilotTest(unittest.TestCase):
    def kinds(self, snaps, **kw):
        kw.setdefault("judge", lambda a, s: "go")
        return [(a.kind, a.task_id, a.cause)
                for a in plan(snaps, NOW, **kw)]

    def test_zombie_parent_terminal_and_duplicate(self):
        snaps = [Snap("p", state="approved", updated_at=OLD),
                 Snap("r1", state="dispatched", kind="review",
                      parent_id="p", updated_at=OLD),
                 Snap("p2", state="reviewing", updated_at=OLD),
                 Snap("r2", state="queued", kind="review", parent_id="p2",
                      updated_at=OLD),
                 Snap("r3", state="dispatched", kind="review",
                      parent_id="p2", updated_at=OLD + 10)]
        got = self.kinds(snaps)
        self.assertIn(("cancel_zombie", "r1", "parent_terminal"), got)
        self.assertIn(("cancel_zombie", "r2", "duplicate_review"), got)
        self.assertNotIn("r3", [t for _, t, _ in got
                                if _ == "cancel_zombie"])

    def test_busy_reviewer_reassigned_not_executor(self):
        snaps = [Snap("p", state="reviewing", assignee="muse1",
                      updated_at=OLD),
                 Snap("r", state="queued", kind="review", parent_id="p",
                      assignee="chatgpt", updated_at=NOW - 60),
                 Snap("w", state="claimed", claimed_by="chatgpt",
                      updated_at=NOW - 60, lease_until=NOW + 3600)]
        acts = plan(snaps, NOW, idle_review=["muse1", "gemini"], judge=lambda a, s: "go")
        self.assertEqual([(a.kind, a.new_seat, a.cause) for a in acts],
                         [("reassign", "gemini", "reviewer_busy")])

    def test_lease_expired_factual_judge_cannot_veto(self):
        snaps = [Snap("w", state="claimed", claimed_by="muse2",
                      updated_at=OLD, lease_until=NOW - 1)]
        acts = plan(snaps, NOW, judge=lambda a, s: "wait")
        self.assertEqual([a.kind for a in acts], ["expire_lease"])

    def test_judge_wait_blocks_ambiguous_and_bad_output_waits(self):
        snaps = [Snap("w", state="queued", assignee="muse1",
                      updated_at=OLD)]
        self.assertEqual(plan(snaps, NOW, idle_work=["muse2"],
                              judge=lambda a, s: "wait"), [])
        def boom(a, s):
            raise ValueError("bad model output")
        self.assertEqual(plan(snaps, NOW, idle_work=["muse2"],
                              judge=boom), [])

    def test_decision_blocked_reviewing_no_child_escalate(self):
        snaps = [Snap("d", state="needs_decision", updated_at=OLD),
                 Snap("b", state="blocked", updated_at=OLD),
                 Snap("p", state="reviewing", updated_at=OLD)]
        got = self.kinds(snaps)
        self.assertEqual(sorted(got), [
            ("escalate", "b", "blocked"),
            ("escalate", "d", "needs_decision"),
            ("escalate", "p", "reviewing_no_child")])

    def test_per_task_candidate_pool_and_fallbacks(self):
        # Host passes a callable pool filtered per task channel;
        # planner must use it and carry ordered fallbacks.
        snaps = [Snap("p", state="reviewing", assignee="muse1",
                      updated_at=OLD),
                 Snap("r", state="queued", kind="review", parent_id="p",
                      assignee="chatgpt", updated_at=OLD,
                      channel_id="chan1")]
        seen = []
        def pool(snap):
            seen.append((snap.task_id, snap.channel_id))
            return ["gemini", "doubao"]
        acts = plan(snaps, NOW, idle_review=pool, judge=lambda a, s: "go")
        self.assertEqual(seen, [("r", "chan1")])
        self.assertEqual([(a.new_seat, a.candidates) for a in acts],
                         [("gemini", ("gemini", "doubao"))])

    def test_no_judge_ambiguous_fail_closed_factual_runs(self):
        # 无 judge：模糊动作等待，事实清理照跑。
        snaps = [Snap("w", state="queued", assignee="muse1",
                      updated_at=OLD),
                 Snap("p", state="approved", updated_at=OLD),
                 Snap("r", state="queued", kind="review", parent_id="p",
                      updated_at=OLD)]
        acts = plan(snaps, NOW, idle_work=["muse2"])
        self.assertEqual([(a.kind, a.task_id) for a in acts],
                         [("cancel_zombie", "r")])

    def test_claimed_stall_boundary_and_minutes(self):
        exact = [Snap("c", state="claimed", claimed_by="muse2",
                      updated_at=NOW - 300, lease_until=NOW + 3600)]
        self.assertEqual(plan(exact, NOW, judge=lambda a, s: "go"), [])
        over = [Snap("c", title="示例单", state="claimed", claimed_by="muse2",
                     updated_at=NOW - 301, lease_until=NOW + 3600)]
        acts = plan(over, NOW, judge=lambda a, s: "go")
        self.assertEqual([(a.kind, a.cause, a.mentions) for a in acts],
                         [("nudge", "claimed_silent", ("muse2",))])
        self.assertIn("停摆 5 分钟", acts[0].text)

    def test_fresh_tasks_untouched(self):
        snaps = [Snap("w", state="queued", assignee="muse1",
                      updated_at=NOW - 60),
                 Snap("c", state="claimed", claimed_by="muse2",
                      updated_at=NOW - 60, lease_until=NOW + 3600)]
        self.assertEqual(plan(snaps, NOW, idle_work=["muse3"]), [])


if __name__ == "__main__":
    unittest.main()
