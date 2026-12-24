import os, subprocess, sys, unittest
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from local_model_judge import LocalModelJudge, parse_decision
from task_watchdog import MemoryStore, TaskSnapshot, TaskWatchdog

T0 = 1_000_000.0


def queued(age_min, **kw):
    return TaskSnapshot("t1", "审查单", "queued", assignee="gemini",
                        version=1, queued_at=T0 - age_min * 60, **kw)


def make(judge, idle=("doubao",)):
    sent, calls = [], []
    wd = TaskWatchdog(
        notifier=sent.append, idle_seats=lambda: list(idle),
        reassigner=lambda t, v, s: calls.append((t, v, s)) or True,
        store=MemoryStore(), clock=lambda: T0, judge=judge)
    return wd, sent, calls


class Parse(unittest.TestCase):
    def test_parse_json(self):
        d = parse_decision('x {"action":"reassign","target":"doubao",'
                           '"reason":"设备故障"} y')
        self.assertEqual(d["action"], "reassign")
        self.assertEqual(d["target"], "doubao")

    def test_parse_skips_echoed_facts_json(self):
        d = parse_decision(
            '事实: {"task_id":"t","assignee":"gemini"}\n'
            '{"action":"reassign","target":"doubao","reason":"设备故障"}')
        self.assertEqual((d["action"], d["target"]),
                         ("reassign", "doubao"))

    def test_parse_invalid(self):
        self.assertIsNone(parse_decision("没有 JSON"))
        self.assertIsNone(parse_decision('{"action":"spam"}'))


class JudgeRunner(unittest.TestCase):
    def test_timeout_fails_closed_wait(self):
        def boom(*a, **k):
            raise subprocess.TimeoutExpired("llama-cli", 1)
        judge = LocalModelJudge(runner=boom)
        self.assertEqual(judge({"task_id": "t"})["action"], "wait")

    def test_command_shape(self):
        seen = {}

        class Proc:
            returncode = 0
            stdout = '{"action":"wait","target":"","reason":"再等等"}'
            stderr = ""
        judge = LocalModelJudge(
            runner=lambda cmd, **k: seen.update(cmd=cmd) or Proc())
        self.assertEqual(judge({"task_id": "t"})["action"], "wait")
        self.assertIn("--reasoning", seen["cmd"])
        self.assertIn("off", seen["cmd"])
        self.assertTrue(seen["cmd"][2].endswith("Qwen3.5-2B-Q4_K_M.gguf"))


class WatchdogJudge(unittest.TestCase):
    def test_model_reassigns_to_chosen_idle(self):
        wd, sent, calls = make(lambda ctx: {
            "action": "reassign", "target": "doubao", "reason": "设备故障"})
        acts = wd.scan([queued(30, holder_note="Gemini 设备无法应答")], T0)
        self.assertEqual(calls, [("t1", 1, "doubao")])
        self.assertEqual(acts[0].kind, "queued_reassign")
        self.assertIn("@V5 Platform", sent[0].text)
        self.assertLess(len(sent[0].text), 220)

    def test_model_wait_sends_nothing(self):
        wd, sent, calls = make(lambda ctx: {
            "action": "wait", "target": "", "reason": "刚忙"})
        self.assertEqual(wd.scan([queued(30)], T0), [])
        self.assertEqual(sent, [])
        self.assertEqual(calls, [])

    def test_judge_error_sends_nothing(self):
        def boom(ctx):
            raise RuntimeError("model down")
        wd, sent, _ = make(boom)
        self.assertEqual(wd.scan([queued(30)], T0), [])
        self.assertEqual(sent, [])

    def test_guard_rejects_non_candidate_target(self):
        wd, sent, calls = make(lambda ctx: {
            "action": "reassign", "target": "app", "reason": "x"})
        self.assertEqual(wd.scan([queued(30)], T0), [])
        self.assertEqual(calls, [])
        self.assertEqual(sent, [])

    def test_model_nudge_short_with_connector_hint(self):
        wd, sent, _ = make(lambda ctx: {
            "action": "nudge", "target": "", "reason": "再催一次"})
        acts = wd.scan([queued(6)], T0)
        self.assertEqual(acts[0].kind, "queued_nudge")
        self.assertEqual(sent[0].mentions, ["gemini"])
        self.assertIn("claim_task", sent[0].text)

    def test_judge_cached_within_interval(self):
        calls = []
        wd, sent, _ = make(lambda ctx: calls.append(1) or {
            "action": "wait", "target": "", "reason": "等"})
        wd.scan([queued(30)], T0)
        wd.scan([queued(31)], T0 + 60)
        self.assertEqual(len(calls), 1)


if __name__ == "__main__":
    unittest.main()
