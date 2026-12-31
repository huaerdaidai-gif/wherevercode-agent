"""Tests for local_model_triage (seat C). Run:
PYTHONPATH=server:. python -m unittest server.test_local_model_triage -v
"""
import json
import unittest

from server.local_model_triage import (
    SEAT_PROMPTS, judge_watchdog, patrol_tasks, seat_message,
    triage_message, validate_dispatch,
)

NOW = 1_800_000_000.0


def task(**kw):
    base = {"task_id": "abcdef0123456789", "title": "示例单",
            "state": "queued", "assignee": "muse3", "claimed_by": None,
            "version": 3, "queued_at": NOW - 20 * 60,
            "last_progress_at": None, "fetched_at": NOW}
    base.update(kw)
    return base


def judge_returning(obj):
    return lambda prompt: json.dumps(obj, ensure_ascii=False)


class WatchdogTest(unittest.TestCase):
    def test_stale_state_never_judged(self):
        d = judge_watchdog(task(fetched_at=NOW - 3600),
                           judge=judge_returning({"action": "nudge"}),
                           now=NOW)
        self.assertEqual((d.action, d.reason, d.text),
                         ("wait", "stale_state", ""))

    def test_within_threshold_waits_without_model(self):
        called = []
        d = judge_watchdog(task(queued_at=NOW - 60),
                           judge=lambda p: called.append(p) or "{}",
                           now=NOW)
        self.assertEqual(d.action, "wait")
        self.assertEqual(called, [])

    def test_model_unavailable_falls_back_silent(self):
        for judge in (None, lambda p: None, lambda p: "not json",
                      lambda p: (_ for _ in ()).throw(RuntimeError())):
            d = judge_watchdog(task(), judge=judge, now=NOW)
            self.assertEqual((d.action, d.text), ("wait", ""))

    def test_model_out_of_bounds_rejected(self):
        # queued 6 min: reassign not yet allowed.
        d = judge_watchdog(task(queued_at=NOW - 6 * 60),
                           judge=judge_returning({"action": "reassign"}),
                           now=NOW, idle_seats=["muse1"])
        self.assertEqual((d.action, d.reason),
                         ("wait", "model_out_of_bounds"))

    def test_nudge_carries_only_target_seat_prompt(self):
        d = judge_watchdog(task(), judge=judge_returning(
            {"action": "nudge", "reason": "超时未领"}), now=NOW)
        self.assertEqual(d.action, "nudge")
        self.assertEqual(d.mentions, ["muse3"])
        self.assertIn(SEAT_PROMPTS["muse3"], d.text)
        self.assertNotIn(SEAT_PROMPTS["gemini"], d.text)

    def test_reassign_needs_idle_candidate_else_escalates(self):
        d = judge_watchdog(task(), judge=judge_returning(
            {"action": "reassign"}), now=NOW, idle_seats=["muse3"])
        self.assertEqual(d.action, "escalate")
        d = judge_watchdog(task(), judge=judge_returning(
            {"action": "reassign"}), now=NOW, idle_seats=["muse1"])
        self.assertEqual((d.action, d.seat), ("reassign", "muse1"))
        self.assertIn(SEAT_PROMPTS["muse1"], d.text)

    def test_claimed_stuck_escalates_to_chair(self):
        d = judge_watchdog(
            task(state="claimed", claimed_by="muse2",
                 last_progress_at=NOW - 2 * 3600),
            judge=judge_returning({"action": "escalate", "reason": "卡死"}),
            now=NOW)
        self.assertEqual((d.action, d.mentions), ("escalate", ["muse"]))

    def test_claimed_stall_boundary(self):
        exact = judge_watchdog(
            task(state="claimed", claimed_by="muse2",
                 last_progress_at=NOW - 300),
            judge=judge_returning({"action": "nudge"}), now=NOW)
        self.assertEqual(exact.action, "wait")
        over = judge_watchdog(
            task(state="claimed", claimed_by="muse2",
                 last_progress_at=NOW - 301),
            judge=judge_returning({"action": "nudge", "reason": "停摆"}),
            now=NOW)
        self.assertEqual((over.action, over.mentions), ("nudge", ["muse2"]))

    def test_reviewing_never_acted_on(self):
        d = judge_watchdog(task(state="reviewing"),
                           judge=judge_returning({"action": "nudge"}),
                           now=NOW)
        self.assertEqual(d.action, "wait")


class TriageTest(unittest.TestCase):
    def msg(self, **kw):
        base = {"id": "m1", "sender": "muse",
                "text": "x", "fetched_at": NOW}
        base.update(kw)
        return base

    def test_explicit_mention_wakes_exactly_those(self):
        d = triage_message(self.msg(mentions=["muse3", "muse"]),
                           judge=None, now=NOW)
        self.assertEqual(d.mentions, ["muse3"])  # sender excluded

    def test_no_mention_other_seat_wakes_nobody(self):
        d = triage_message(self.msg(sender="muse1"),
                           judge=judge_returning(
                               {"seat": "muse3", "confidence": 0.99}),
                           now=NOW)
        self.assertEqual(d.action, "wait")

    def test_no_mention_model_unavailable_wakes_nobody(self):
        d = triage_message(self.msg(), judge=None, now=NOW)
        self.assertEqual((d.action, d.mentions), ("wait", []))

    def test_no_mention_high_confidence_dispatch(self):
        d = triage_message(self.msg(sender="app"), judge=judge_returning(
            {"seat": "muse2", "confidence": 0.9}), now=NOW)
        self.assertEqual((d.action, d.mentions), ("wake", ["muse2"]))

    def test_low_confidence_or_unknown_seat_waits(self):
        for verdict in ({"seat": "muse2", "confidence": 0.5},
                        {"seat": "nobody", "confidence": 0.99},
                        {"seat": None, "confidence": 0.99}):
            d = triage_message(self.msg(), judge=judge_returning(verdict),
                               now=NOW)
            self.assertEqual(d.action, "wait")

    def test_platform_mention_gemini_only(self):
        self.assertTrue(validate_dispatch("v5-platform", "gemini"))
        self.assertFalse(validate_dispatch("v5-platform", "muse3"))
        d = triage_message(self.msg(mentions=["v5-platform", "muse3"]),
                           now=NOW)
        self.assertEqual(d.action, "wait")
        d = triage_message(self.msg(mentions=["v5-platform", "gemini"]),
                           now=NOW)
        self.assertEqual(d.mentions, ["gemini"])
        d = triage_message(
            self.msg(mentions=["v5-platform", "gemini", "muse3"]),
            now=NOW)
        self.assertEqual(d.mentions, ["gemini"])

    def test_platform_only_never_falls_through_to_model(self):
        # Regression (doubao review P1): platform-only mentions used to
        # empty the known-seat list and reach model triage, waking
        # whatever seat the model named.
        called = []
        d = triage_message(
            self.msg(sender="app", mentions=["v5-platform"]),
            judge=lambda p: called.append(p) or json.dumps(
                {"seat": "muse2", "confidence": 0.99}),
            now=NOW)
        self.assertEqual((d.action, d.reason, d.mentions),
                         ("wait", "platform_gemini_only", []))
        self.assertEqual(called, [])

    def test_platform_in_body_never_falls_through_to_model(self):
        # Regression (round2 P1-1): real channel messages carry
        # "@V5 Platform" in the body text with mentions=["gemini"] or
        # no mentions field at all; there is no v5-platform member.
        for text in ("@V5 Platform 请处理", "@v5  platform 请处理",
                     "@ V5 Platform 请处理"):
            called = []
            d = triage_message(
                self.msg(sender="muse", text=text),
                judge=lambda p: called.append(p) or json.dumps(
                    {"seat": "muse2", "confidence": 0.99}),
                now=NOW)
            self.assertEqual((d.action, d.reason, d.mentions),
                             ("wait", "platform_gemini_only", []), text)
            self.assertEqual(called, [], text)

    def test_platform_in_body_with_explicit_mentions_gemini_only(self):
        text = "@V5 Platform 请处理"
        d = triage_message(self.msg(mentions=["gemini"], text=text),
                           now=NOW)
        self.assertEqual(d.mentions, ["gemini"])
        d = triage_message(
            self.msg(mentions=["gemini", "muse3"], text=text), now=NOW)
        self.assertEqual(d.mentions, ["gemini"])
        for mentions in (["muse3"], []):
            called = []
            d = triage_message(
                self.msg(mentions=mentions, text=text),
                judge=lambda p: called.append(p) or json.dumps(
                    {"seat": "muse2", "confidence": 0.99}),
                now=NOW)
            self.assertEqual((d.action, d.reason, d.mentions),
                             ("wait", "platform_gemini_only", []))
            self.assertEqual(called, [])

    def test_platform_in_body_wakes_gemini_only_on_body_gemini(self):
        called = []
        d = triage_message(
            self.msg(sender="muse", text="@V5 Platform @gemini 请处理"),
            judge=lambda p: called.append(p) or "{}",
            now=NOW)
        self.assertEqual((d.action, d.mentions), ("wake", ["gemini"]))
        self.assertEqual(called, [])

    def test_explicit_mentions_empty_after_filter_waits(self):
        # Regression (round2 P1-2): a present mentions field is the
        # sole authority; [] / unknown-only / sender-only must wait,
        # never fall through to model triage.
        for mentions in ([], ["claude"], ["nobody"], ["muse"], None):
            called = []
            d = triage_message(
                self.msg(sender="muse", mentions=mentions),
                judge=lambda p: called.append(p) or json.dumps(
                    {"seat": "muse2", "confidence": 0.99}),
                now=NOW)
            self.assertEqual((d.action, d.reason, d.mentions),
                             ("wait", "explicit_mentions_no_wake", []),
                             repr(mentions))
            self.assertEqual(called, [], repr(mentions))

    def test_body_mentions_wake_exactly_those_without_model(self):
        called = []
        d = triage_message(
            self.msg(sender="muse1", text="@Muse3 @muse2 看一下"),
            judge=lambda p: called.append(p) or json.dumps(
                {"seat": "muse4", "confidence": 0.99}),
            now=NOW)
        self.assertEqual((d.action, d.mentions),
                         ("wake", ["muse3", "muse2"]))
        self.assertEqual(called, [])

    def test_agent_id_sender_field_compatible(self):
        # Raw channel/store records carry agent_id, not sender.
        d = triage_message(
            self.msg(sender=None, agent_id="muse3",
                     mentions=["muse3", "muse2"]),
            now=NOW)
        self.assertEqual(d.mentions, ["muse2"])  # sender excluded
        d = triage_message(
            self.msg(sender=None, agent_id="app"),
            judge=judge_returning({"seat": "muse2", "confidence": 0.9}),
            now=NOW)
        self.assertEqual((d.action, d.mentions), ("wake", ["muse2"]))
    def test_unknown_body_mention_waits_without_model(self):
        for kw in ({"text": "@claude 看一下"},
                   {"mentions": [], "text": "@muse3 看一下"}):
            called = []
            d = triage_message(
                self.msg(sender="muse", **kw),
                judge=lambda p: called.append(p) or json.dumps(
                    {"seat": "muse2", "confidence": 0.99}),
                now=NOW)
            self.assertEqual((d.action, d.reason, d.mentions),
                             ("wait", "explicit_mentions_no_wake", []),
                             repr(kw))
            self.assertEqual(called, [], repr(kw))

    def test_missing_or_stale_fetched_at_wakes_nobody(self):
        for kw in ({"fetched_at": NOW - 3600}, {"fetched_at": None}):
            d = triage_message(
                self.msg(mentions=["muse3"], **kw), now=NOW)
            self.assertEqual((d.action, d.reason, d.mentions),
                             ("wait", "stale_state", []))


class PatrolTest(unittest.TestCase):
    def test_findings_are_report_only(self):
        tasks = [
            task(task_id="a" * 32, state="claimed", claimed_by="muse1",
                 last_progress_at=NOW - 3 * 3600),
            task(task_id="b" * 32, title="重复单"),
            task(task_id="c" * 32, title="重复单"),
            task(task_id="d" * 32, title="过期预留",
                 reserved_until=NOW - 60),
            task(task_id="e" * 32, title="前置完成",
                 prerequisite_state="done"),
            task(task_id="f" * 32, fetched_at=NOW - 9999),
        ]
        findings = patrol_tasks(tasks, now=NOW)
        reasons = {f.reason for f in findings}
        self.assertTrue({"stuck_claimed", "duplicate_queued",
                         "expired_reservation", "prerequisite_done"}
                        <= reasons)
        self.assertTrue(any(r.startswith("stale_snapshots_skipped")
                            for r in reasons))
        self.assertTrue(all(f.action == "report" for f in findings))
        self.assertTrue(all(f.mentions == ["muse"] for f in findings))
        stale = [f for f in findings
                 if f.reason.startswith("stale_snapshots_skipped")]
        self.assertEqual(len(stale), 1)
        self.assertIn("1 个任务快照过期", stale[0].text)

    def test_healthy_tasks_no_findings(self):
        self.assertEqual(patrol_tasks(
            [task(queued_at=NOW - 60)], now=NOW), [])


class SeatMessageTest(unittest.TestCase):
    def test_unknown_seat_no_prompt(self):
        self.assertIsNone(seat_message("nobody", "hi"))

    def test_gemini_message_mentions_platform_exactly_once(self):
        text = seat_message("gemini", "任务 abc 改派给你。")
        self.assertEqual(text.count("@V5 Platform"), 1)
        self.assertNotIn("@gemini", text)
        self.assertIn(SEAT_PROMPTS["gemini"], text)


if __name__ == "__main__":
    unittest.main()
