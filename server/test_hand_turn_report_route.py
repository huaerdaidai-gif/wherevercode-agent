"""REST receive route for Hand turn reports.

AGY's Hand posts the design envelope to
POST /api/open/v1/hand/turn-reports with a device bearer token,
X-Device-Id, and X-Idempotency-Key. The route authenticates that token
and forwards to device_turn_report.apply. These tests use the envelope
shape Hand actually sends (feat/hand-turn-report-20261202).
"""
import json
import unittest
import urllib.error
import urllib.request

import v5_platform as vp
from test_device_turn_report import NOW, _single
from test_v5_platform import ServerMixin

DEVICE_ID = "xiaomi-12-hand"
REPORT_ID = "urn:uuid:11111111-2222-4333-8444-555555555555"


def _agy_item(agent_id, name, kind, state, progress, task_id=None,
              attempt_id=None, stage=None, claimed_at=None, lease_until=None,
              paused=False):
    return {
        "schema_version": 1,
        "report_id": REPORT_ID + ":" + agent_id,
        "reported_at": NOW,
        "sequence": 7,
        "device": {
            "device_id": DEVICE_ID,
            "device_name": "Xiaomi 12 Hand",
            "agent_runtime_version": "hand-1",
        },
        "agent": {"agent_id": agent_id, "agent_name": name, "agent_kind": kind},
        "task": {"task_id": task_id, "attempt_id": attempt_id, "turn_id": None},
        "turn": {
            "state": state,
            "stage": stage,
            "paused": paused,
            "last_activity_at": NOW - 5,
            "claimed_at": claimed_at,
            "lease_until": lease_until,
        },
        "progress": progress,
        "health": {"online": True, "healthy": True},
    }


def agy_envelope(agent_a, agent_b):
    """Batch body matching HandTurnReporter._build_device_report_locked."""
    running = _agy_item(
        agent_a, "Agent A", "cli", "running",
        {"steps_total": 8, "steps_done": 5, "current_step": "运行测试",
         "percent": 62, "message": "已完成 5/8 个步骤"},
        task_id="task-1", attempt_id="att-1", stage="executing",
        claimed_at=NOW - 100, lease_until=NOW + 7000)
    idle = _agy_item(
        agent_b, "Agent B", "webhook", "idle",
        {"steps_total": None, "steps_done": None, "current_step": None,
         "percent": None, "message": None})
    return {
        "schema_version": 1,
        "report_id": REPORT_ID,
        "reported_at": NOW,
        "sequence": 7,
        "trigger": "step_done",
        "device": {
            "device_id": DEVICE_ID,
            "device_name": "Xiaomi 12 Hand",
            "agent_runtime_version": "hand-1",
        },
        "device_summary": {
            "device_id": DEVICE_ID,
            "device_name": "Xiaomi 12 Hand",
            "online": True,
            "healthy": True,
            "agent_count": 2,
            "active_agent_count": 1,
            "last_report_at": NOW,
        },
        "reports": [running, idle],
    }


class TestHandTurnReportRoute(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.hand_id, self.hand = self.make_agent(name="hand")
        self.agent_a, _ = self.make_agent(name="agent-a")
        self.agent_b, _ = self.make_agent(name="agent-b")
        self.store.seat_register(self.hand_id, DEVICE_ID, alias="xiaomi12")

    def tearDown(self):
        self.stop_server()

    def _post(self, body, token=None, device_id=DEVICE_ID, idem=None,
              send_auth=True):
        raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
        req = urllib.request.Request(
            "http://127.0.0.1:%d%s" % (self.port, vp.HAND_TURN_REPORT_PATH),
            data=raw, method="POST")
        req.add_header("Content-Type", "application/json; charset=utf-8")
        if send_auth and token is not None:
            req.add_header("Authorization", "Bearer " + token)
        if device_id is not None:
            req.add_header("X-Device-Id", device_id)
        if idem is not None:
            req.add_header("X-Idempotency-Key", idem)
        try:
            with urllib.request.urlopen(req, timeout=10) as resp:
                text = resp.read().decode()
                return resp.status, json.loads(text)
        except urllib.error.HTTPError as exc:
            text = exc.read().decode()
            return exc.code, (json.loads(text) if text.strip() else None)

    def test_agy_envelope_posts_replays_and_shows_on_card(self):
        body = agy_envelope(self.agent_a, self.agent_b)
        before_tasks = self.store._conn.execute(
            "SELECT task_id, state, version FROM tasks").fetchall()
        status, result = self._post(body, token=self.hand, idem=REPORT_ID)
        self.assertEqual(status, 200, result)
        self.assertTrue(result["ok"])
        self.assertFalse(result["idempotent_replay"])
        self.assertEqual(result["device_id"], DEVICE_ID)
        applied = {row["agent_id"]: row for row in result["applied"]}
        self.assertEqual(applied[self.agent_a]["percent"], 62)
        self.assertIsNone(applied[self.agent_b]["percent"])
        self.assertEqual(applied[self.agent_b]["turn_state"], "idle")
        stored = self.store._conn.execute(
            "SELECT runtime_version FROM device_turn_devices WHERE device_id=?",
            (DEVICE_ID,)).fetchone()
        self.assertEqual(stored["runtime_version"], "hand-1")

        status, again = self._post(body, token=self.hand, idem=REPORT_ID)
        self.assertEqual(status, 200, again)
        self.assertTrue(again["idempotent_replay"])
        self.assertEqual(self.store._conn.execute(
            "SELECT COUNT(*) AS n FROM device_turn_reports").fetchone()["n"], 1)
        self.assertEqual(self.store._conn.execute(
            "SELECT COUNT(*) AS n FROM device_agent_turns").fetchone()["n"], 2)
        self.assertEqual(
            self.store._conn.execute(
                "SELECT task_id, state, version FROM tasks").fetchall(),
            before_tasks)

        _, is_error, cards = self.client.tool_text(
            self.owner, "supervision_card", {})
        self.assertFalse(is_error, cards)
        by_agent = {card["agent_id"]: card for card in cards["cards"]}
        turn = by_agent[self.agent_a]["turn"]
        self.assertEqual(turn["state"], "running")
        self.assertEqual(turn["percent"], 62)
        self.assertEqual(turn["device_id"], DEVICE_ID)
        self.assertEqual(turn["steps_done"], 5)
        self.assertEqual(turn["steps_total"], 8)
        self.assertFalse(turn["paused"])
        idle = by_agent[self.agent_b]["turn"]
        self.assertEqual(idle["state"], "idle")
        self.assertIsNone(idle["percent"])

    def test_design_single_envelope_posts(self):
        body = _single(DEVICE_ID, self.agent_a, report_id="single-1", sequence=1)
        status, result = self._post(body, token=self.hand, idem="single-1")
        self.assertEqual(status, 200, result)
        self.assertFalse(result["idempotent_replay"])
        self.assertEqual(result["applied"][0]["percent"], 62)
        self.assertTrue(result["applied"][0]["percent_replaced"])

    def test_missing_and_wrong_token_rejected(self):
        body = agy_envelope(self.agent_a, self.agent_b)
        status, missing = self._post(body, send_auth=False)
        self.assertEqual(status, 401, missing)
        self.assertEqual(missing["error"], "invalid_token")
        self.assertIn("令牌", missing["message"])
        status, wrong = self._post(body, token="v5_not-a-device-token")
        self.assertEqual(status, 401, wrong)
        self.assertEqual(wrong["error"], "invalid_token")
        self.assertEqual(self.store._conn.execute(
            "SELECT COUNT(*) AS n FROM device_turn_reports").fetchone()["n"], 0)

    def test_route_errors_match_the_tool(self):
        empty = agy_envelope(self.agent_a, self.agent_b)
        empty["reports"] = []
        empty["device_summary"] = dict(empty["device_summary"])
        empty["device_summary"]["agent_count"] = 0
        empty["device_summary"]["active_agent_count"] = 0
        empty["report_id"] = "urn:uuid:empty-report"
        status, route_err = self._post(
            empty, token=self.hand, idem=empty["report_id"])
        _, is_error, tool_err = self.client.tool_text(
            self.hand, "submit_device_turn_report",
            {"report": vp.project_hand_turn_report(empty)})
        self.assertEqual(status, 409, route_err)
        self.assertTrue(is_error, tool_err)
        self.assertEqual(route_err["error"], "empty_report")
        # P0-1: the MCP tool error is a structured payload; the route
        # error is a plain string. Both carry the same code and message.
        self.assertEqual(tool_err["code"], "empty_report")
        self.assertEqual(route_err["message"], tool_err["message"])
        self.assertEqual(self.store._conn.execute(
            "SELECT COUNT(*) AS n FROM device_agent_turns").fetchone()["n"], 0)

        stray = agy_envelope(self.agent_a, self.agent_b)
        stray["report_id"] = "urn:uuid:stray-field"
        stray["note"] = "not-in-contract"
        status, rejected = self._post(
            stray, token=self.hand, idem=stray["report_id"])
        self.assertEqual(status, 409, rejected)
        self.assertIn("未定义字段", rejected["message"])


if __name__ == "__main__":
    unittest.main()
