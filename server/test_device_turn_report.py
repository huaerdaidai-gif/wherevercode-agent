"""Device turn ingest: idempotency, sequence, normalization.

Turn state is a supervision overlay. These tests prove a report does
not write the task table, percent comes only from a step list, and
two agents on one device are not averaged.
"""
import unittest

import device_turn_report as dtr
import v5_platform as vp
from test_v5_platform import ServerMixin

NOW = 1_700_000_000.0


def _agent(agent_id, state="running", steps_done=5, steps_total=8,
           percent=99, task_id="task-1", kind="cli", message="已完成 5/8 个步骤"):
    progress = {
        "steps_total": steps_total,
        "steps_done": steps_done,
        "current_step": "运行测试",
        "percent": percent,
        "message": message,
    }
    if steps_total is None and steps_done is None:
        progress = {"percent": percent, "message": message}
    body = {
        "agent": {"agent_id": agent_id, "agent_name": agent_id,
                  "agent_kind": kind},
        "turn": {
            "state": state,
            "stage": "executing",
            "last_activity_at": NOW - 5,
            "claimed_at": NOW - 100,
            "lease_until": NOW + 7000,
        },
        "progress": progress,
        "health": {"online": True, "healthy": True},
    }
    if task_id is not None:
        body["task"] = {"task_id": task_id, "attempt_id": "att-1",
                        "turn_id": "turn-1"}
    return body


def _single(device_id, agent_id, report_id="rpt-1", sequence=1, **kw):
    item = _agent(agent_id, **kw)
    return {
        "schema_version": 1,
        "report_id": report_id,
        "reported_at": NOW,
        "sequence": sequence,
        "device": {"device_id": device_id, "device_name": "hand",
                   "agent_runtime_version": "1"},
        "agent": item["agent"],
        "task": item.get("task"),
        "turn": item["turn"],
        "progress": item["progress"],
        "health": item["health"],
    }


def _batch(device_id, agents, report_id="batch-1", sequence=1,
           reported_at=NOW):
    return {
        "schema_version": 1,
        "report_id": report_id,
        "reported_at": reported_at,
        "sequence": sequence,
        "device_summary": {
            "device_id": device_id,
            "device_name": "hand",
            "online": True,
            "healthy": True,
            "agent_count": 0,
            "active_agent_count": 99,
            "last_report_at": reported_at - 10,
        },
        "reports": agents,
    }


class TestNormalize(unittest.TestCase):
    def test_step_percent_matches_design_example(self):
        header, agents = dtr.normalize(
            _single("dev", "agent-a", percent=99))
        self.assertEqual(agents[0]["percent"], 62)
        self.assertTrue(agents[0]["percent_replaced"])
        self.assertEqual(header["sequence"], 1)

    def test_unverifiable_percent_is_null(self):
        report = _single("dev", "agent-a", steps_done=None, steps_total=None,
                         percent=40)
        _, agents = dtr.normalize(report)
        self.assertIsNone(agents[0]["percent"])
        self.assertTrue(agents[0]["percent_replaced"])

    def test_overlay_state_and_bad_version_rejected(self):
        paused = _single("dev", "agent-a")
        paused["turn"]["state"] = "paused"
        with self.assertRaises(dtr.DeviceTurnError):
            dtr.normalize(paused)
        stale = _single("dev", "agent-a")
        stale["turn"]["state"] = "stale"
        with self.assertRaises(dtr.DeviceTurnError):
            dtr.normalize(stale)
        bad = _single("dev", "agent-a")
        bad["schema_version"] = 2
        with self.assertRaises(dtr.DeviceTurnError):
            dtr.normalize(bad)

    def test_active_turn_requires_task_id(self):
        report = _single("dev", "agent-a", state="running", task_id=None)
        with self.assertRaises(dtr.DeviceTurnError) as caught:
            dtr.normalize(report)
        self.assertIn("task.task_id", str(caught.exception))

    def test_empty_batch_does_not_normalize(self):
        report = _batch("dev", [])
        with self.assertRaises(dtr.DeviceTurnError) as caught:
            dtr.normalize(report)
        self.assertEqual(caught.exception.code, "empty_report")


class TestDeviceTurnIngest(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.dev_id, self.dev = self.make_agent(name="hand")
        self.other_id, self.other = self.make_agent(name="other")
        self.agent_a, _ = self.make_agent(name="agent-a")
        self.agent_b, _ = self.make_agent(name="agent-b")

    def tearDown(self):
        self.stop_server()

    def _rows(self, sql, args=()):
        return [dict(r) for r in self.store._conn.execute(sql, args).fetchall()]

    def _submit(self, token, report):
        return self.client.tool_text(
            token, "submit_device_turn_report", {"report": report})

    def test_idempotent_replay_sequence_and_no_task_write(self):
        task = self.store.create_task(
            "proj-x", "goal", self.agent_a, "agent-a", title="活")
        claimed = self.store.claim_task(task["task_id"], self.agent_a, "agent-a")
        self.store.report_progress(
            task["task_id"], self.agent_a, "agent-a", "working",
            execution_generation=claimed["execution_generation"],
            execution_nonce=claimed["execution_nonce"])
        before_tasks = self._rows(
            "SELECT task_id, state, version, lease_until FROM tasks")
        before_events = self._rows(
            "SELECT seq, task_id, kind FROM task_events")
        report = _single(self.dev_id, self.agent_a, task_id=task["task_id"])
        status, is_error, res = self._submit(self.dev, report)
        self.assertEqual(status, 200, res)
        self.assertFalse(is_error, res)
        self.assertFalse(res["idempotent_replay"])
        self.assertEqual(res["applied"][0]["percent"], 62)
        self.assertTrue(res["applied"][0]["percent_replaced"])
        status, is_error, again = self._submit(self.dev, report)
        self.assertEqual(status, 200, again)
        self.assertFalse(is_error, again)
        self.assertTrue(again["idempotent_replay"])
        self.assertEqual(len(self._rows("SELECT report_id FROM device_turn_reports")), 1)
        self.assertEqual(len(self._rows("SELECT agent_id FROM device_agent_turns")), 1)
        changed = dict(report)
        changed["progress"] = dict(report["progress"])
        changed["progress"]["steps_done"] = 6
        status, is_error, conflict = self._submit(self.dev, changed)
        self.assertTrue(is_error, conflict)
        self.assertIn("report_id", conflict if isinstance(conflict, str) else str(conflict))
        self.assertEqual(self._rows(
            "SELECT task_id, state, version, lease_until FROM tasks"), before_tasks)
        self.assertEqual(self._rows(
            "SELECT seq, task_id, kind FROM task_events"), before_events)
        low = _single(self.dev_id, self.agent_a, report_id="rpt-old",
                      sequence=0, task_id=task["task_id"])
        status, is_error, rejected = self._submit(self.dev, low)
        self.assertTrue(is_error, rejected)
        self.assertIn("回退", rejected if isinstance(rejected, str) else str(rejected))
        self.assertEqual(self._rows(
            "SELECT sequence, turn_state FROM device_agent_turns")[0]["sequence"], 1)
        gap = _single(self.dev_id, self.agent_a, report_id="rpt-gap",
                      sequence=4, task_id=task["task_id"], steps_done=8,
                      percent=1)
        status, is_error, gapped = self._submit(self.dev, gap)
        self.assertFalse(is_error, gapped)
        self.assertEqual(gapped["applied"][0]["percent"], 100)
        dup = _single(self.dev_id, self.agent_a, report_id="rpt-dup",
                      sequence=4, task_id=task["task_id"])
        _, is_error, duplicated = self._submit(self.dev, dup)
        self.assertTrue(is_error, duplicated)
        self.assertIn("重复", duplicated if isinstance(duplicated, str) else str(duplicated))
        # Replaying the first report must not roll the snapshot back.
        _, is_error, replay = self._submit(self.dev, report)
        self.assertFalse(is_error, replay)
        self.assertTrue(replay["idempotent_replay"])
        self.assertEqual(self._rows(
            "SELECT sequence, steps_done, percent FROM device_agent_turns")[0]["percent"],
            100)
        row = self.store.get_task(task["task_id"])
        self.assertEqual(row["state"], "claimed")

    def test_batch_keeps_agents_separate_and_empty_does_not_clear(self):
        first = _batch(self.dev_id, [
            _agent(self.agent_a, state="running", steps_done=5, steps_total=8,
                   percent=10, task_id="t-a"),
            _agent(self.agent_b, state="idle", steps_done=None, steps_total=None,
                   percent=80, task_id=None),
        ], report_id="batch-1", sequence=3)
        status, is_error, res = self._submit(self.dev, first)
        self.assertEqual(status, 200, res)
        self.assertFalse(is_error, res)
        by_agent = {row["agent_id"]: row for row in res["applied"]}
        self.assertEqual(by_agent[self.agent_a]["percent"], 62)
        self.assertIsNone(by_agent[self.agent_b]["percent"])
        self.assertEqual(res["device_summary"]["agent_count"], 2)
        self.assertEqual(res["device_summary"]["active_agent_count"], 1)
        self.assertNotIn("percent", res["device_summary"])
        empty = _batch(self.dev_id, [], report_id="batch-empty", sequence=4)
        _, is_error, rejected = self._submit(self.dev, empty)
        self.assertTrue(is_error, rejected)
        self.assertEqual(len(self._rows("SELECT agent_id FROM device_agent_turns")), 2)
        # A later report about only one agent must not delete the other.
        later = _batch(self.dev_id, [
            _agent(self.agent_a, state="waiting_blocked", steps_done=5,
                   steps_total=8, percent=62, task_id="t-a"),
        ], report_id="batch-2", sequence=5)
        _, is_error, updated = self._submit(self.dev, later)
        self.assertFalse(is_error, updated)
        states = {r["agent_id"]: r["turn_state"] for r in self._rows(
            "SELECT agent_id, turn_state FROM device_agent_turns")}
        self.assertEqual(states[self.agent_a], "waiting_blocked")
        self.assertEqual(states[self.agent_b], "idle")
        self.assertEqual(updated["device_summary"]["agent_count"], 2)
        self.assertEqual(updated["device_summary"]["active_agent_count"], 1)

    def test_card_and_snapshot_do_not_average_or_move_stall_thresholds(self):
        report = _batch(
            self.dev_id,
            [_agent(self.agent_a, state="running", steps_done=5, steps_total=8,
                    percent=1, task_id="t-a"),
             _agent(self.agent_b, state="running", steps_done=1, steps_total=8,
                    percent=99, task_id="t-b")],
            report_id="batch-card", sequence=2, reported_at=NOW - 10)
        self.store.submit_device_turn_report(self.dev_id, report, now=NOW)
        cards = self.store.supervision_cards(self.store.list_agents(), now=NOW)
        self.assertEqual(cards["stall_after_seconds"], 900)
        self.assertEqual(cards["lease_expiring_within_seconds"], 600)
        by_id = {c["agent_id"]: c for c in cards["cards"]}
        self.assertEqual(by_id[self.agent_a]["turn"]["percent"], 62)
        self.assertEqual(by_id[self.agent_b]["turn"]["percent"], 12)
        self.assertEqual(by_id[self.agent_a]["turn"]["state"], "running")
        self.assertFalse(by_id[self.agent_a]["turn"]["paused"])
        self.assertFalse(by_id[self.agent_a]["turn"]["stale"])
        self.assertIsNone(by_id[self.owner_id]["turn"]["state"])
        self.assertEqual(len(cards["device_groups"]), 1)
        group = cards["device_groups"][0]
        self.assertNotIn("percent", group)
        self.assertEqual(group["agent_count"], 2)
        self.assertEqual(group["active_agent_count"], 2)
        percents = sorted(a["percent"] for a in group["agents"])
        self.assertEqual(percents, [12, 62])
        self.assertFalse(any("average" in a for a in group))
        stale_cards = self.store.supervision_cards(
            self.store.list_agents(), now=NOW - 10 + vp.PRESENCE_ONLINE_SECONDS + 1)
        stale = {c["agent_id"]: c for c in stale_cards["cards"]}
        self.assertTrue(stale[self.agent_a]["turn"]["stale"])
        self.assertEqual(stale[self.agent_a]["turn"]["state"], "running")
        _, is_error, snap = self.client.tool_text(
            self.owner, "supervision_snapshot", {})
        self.assertFalse(is_error, snap)
        turns = {(r["device_id"], r["agent_id"]): r for r in snap["device_turns"]}
        self.assertEqual(turns[(self.dev_id, self.agent_a)]["percent"], 62)
        self.assertEqual(turns[(self.dev_id, self.agent_b)]["percent"], 12)
        self.assertNotIn("average_percent", snap)
        _, is_error, hidden = self.client.tool_text(
            self.dev, "supervision_snapshot", {})
        self.assertTrue(is_error, hidden)

    def test_stranger_cannot_report_and_registered_instance_can(self):
        foreign = _single(self.dev_id, self.agent_a, report_id="foreign")
        _, is_error, rejected = self._submit(self.other, foreign)
        self.assertTrue(is_error, rejected)
        self.assertEqual(self._rows("SELECT report_id FROM device_turn_reports"), [])
        self.store.seat_register(self.other_id, "phone-9", alias="phone")
        owned = _single("phone-9", self.agent_b, report_id="inst-1",
                        sequence=1, state="idle", task_id=None,
                        steps_done=None, steps_total=None, percent=None)
        status, is_error, res = self._submit(self.other, owned)
        self.assertEqual(status, 200, res)
        self.assertFalse(is_error, res)
        self.assertEqual(res["device_id"], "phone-9")
        self.assertIsNone(res["applied"][0]["percent"])


if __name__ == "__main__":
    unittest.main()
