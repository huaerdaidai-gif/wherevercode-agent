#!/usr/bin/env python3
"""Device-control absorption tests (power-king unique capabilities in Hand).

Covers: capability self-report honesty, confirm gate on GUI writes,
events queue + heartbeat lifecycle, MCP tool surface, audit redaction.
No real GUI is touched: backend probes are mocked where needed.
"""
import json
import os
import subprocess
import sys
import tempfile
import threading
import unittest
from unittest.mock import patch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import hand_server as hs


class DeviceControlTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.hand = hs.HandServer(self.tmp.name, "test-device", "Test")

    def tearDown(self):
        self.tmp.cleanup()

    def call(self, action, args=None, confirmed=False):
        return hs.device_control_call(self.hand, action, args or {},
                                      confirmed=confirmed, via="test")

    def test_capabilities_report_every_action(self):
        caps = self.call("device_capabilities")
        self.assertEqual(set(caps["tools"]), set(hs.DEVICE_CONTROL_ACTIONS))
        self.assertTrue(caps["gui_mutating_requires_confirm"])
        for tool in caps["tools"].values():
            self.assertIn("available", tool)
            if not tool["available"]:
                self.assertIsNone(tool["backend"])

    def test_status_shape(self):
        st = self.call("device_status")
        self.assertEqual(st["device_id"], "test-device")
        self.assertEqual(st["events_pending"], 0)

    def test_gui_write_requires_confirm(self):
        for action, args in [("screen_click", {"x": 1, "y": 2}),
                             ("screen_type", {"text": "hi"}),
                             ("screen_key", {"key": "return"}),
                             ("app_activate", {"app": "Finder"})]:
            with self.assertRaises(hs.DeviceControlError) as cm:
                self.call(action, args, confirmed=False)
            self.assertEqual(cm.exception.code, "confirm_required")

    def test_gui_unavailable_is_honest(self):
        with patch.object(hs, "_dc_backend", return_value={
                "platform": "windows", "screenshot": None, "gui": None,
                "windows": None, "available": False}):
            with self.assertRaises(hs.DeviceControlError) as cm:
                self.call("screen_click", {"x": 1, "y": 2}, confirmed=True)
            self.assertEqual(cm.exception.code, "unavailable")
            with self.assertRaises(hs.DeviceControlError):
                self.call("screen_capture")
            with self.assertRaises(hs.DeviceControlError):
                self.call("window_list")

    def test_events_and_heartbeat_lifecycle(self):
        ev = self.call("events_test", {"message": "hello"})["event"]
        listed = self.call("events_list")
        self.assertEqual(listed["pending"], 1)
        self.assertEqual(listed["events"][0]["id"], ev["id"])
        acked = self.call("events_ack", {"ids": [ev["id"]]})
        self.assertEqual(acked["acked"], 1)
        self.assertEqual(self.call("events_list")["pending"], 0)

        beat = self.call("agent_heartbeat", {"agent_id": "muse"})
        self.assertTrue(beat["ok"])
        st = self.call("device_status")
        self.assertIn("muse", st["heartbeats"])

    def test_stale_heartbeat_generates_event_once(self):
        self.call("agent_heartbeat", {"agent_id": "muse"})
        beats = self.hand.state.load_json(hs._DC_HEARTBEATS_FILE, {})
        beats["muse"]["last_seen"] -= hs._DC_HEARTBEAT_STALE_SECONDS + 10
        self.hand.state.save_json(hs._DC_HEARTBEATS_FILE, beats)
        self.call("events_list")
        self.call("events_list")  # second pass must not duplicate
        missed = [e for e in self.call("events_list")["events"]
                  if e["type"] == "heartbeat_missed"]
        self.assertEqual(len(missed), 1)

    def _android_backend(self):
        return patch.object(hs, "_dc_backend", return_value={
            "platform": "android", "screenshot": "screencap",
            "gui": "input", "windows": "dumpsys", "available": True})

    def test_android_click_tap_count(self):
        # 回归：clicks=1 恰好一次 tap、clicks=2 恰好两次 tap，
        # 不多不少（旧写法分支内先跑一次 + 尾部再跑一次）。
        calls = []

        def fake_run(argv, timeout=20.0):
            calls.append(list(argv))
            return subprocess.CompletedProcess(argv, 0, "", "")

        with self._android_backend(), \
                patch.object(hs, "_dc_run", side_effect=fake_run):
            self.call("screen_click", {"x": 10, "y": 20, "clicks": 1},
                      confirmed=True)
            self.assertEqual(calls, [["input", "tap", "10", "20"]])
            calls.clear()
            self.call("screen_click", {"x": 10, "y": 20, "clicks": 2},
                      confirmed=True)
            self.assertEqual(calls, [["input", "tap", "10", "20"]] * 2)

    def test_android_double_click_stops_on_first_failure(self):
        calls = []

        def fake_run(argv, timeout=20.0):
            calls.append(list(argv))
            return subprocess.CompletedProcess(argv, 1, "", "boom")

        with self._android_backend(), \
                patch.object(hs, "_dc_run", side_effect=fake_run):
            with self.assertRaises(hs.DeviceControlError) as cm:
                self.call("screen_click", {"x": 10, "y": 20, "clicks": 2},
                          confirmed=True)
            self.assertEqual(cm.exception.code, "execution_failed")
            self.assertEqual(len(calls), 1)  # 首击失败不补第二击

    def _make_stale(self, agent_id="muse"):
        self.call("agent_heartbeat", {"agent_id": agent_id})
        beats = self.hand.state.load_json(hs._DC_HEARTBEATS_FILE, {})
        beats[agent_id]["last_seen"] -= hs._DC_HEARTBEAT_STALE_SECONDS + 10
        self.hand.state.save_json(hs._DC_HEARTBEATS_FILE, beats)

    def test_heartbeat_missed_published_outside_state_lock(self):
        # 回归：过期检测持 state.lock 时不得在锁内发布事件
        # （发布自己要取锁写队列 + WS 投递，长持锁堵全部 state 操作）。
        self._make_stale()
        owned_at_publish = []
        real_publish = hs._dc_publish_event

        def spy(hand, event_type, data):
            owned_at_publish.append(hand.state.lock._is_owned())
            return real_publish(hand, event_type, data)

        with patch.object(hs, "_dc_publish_event", side_effect=spy):
            hs._dc_check_heartbeats(self.hand)
        self.assertEqual(owned_at_publish, [False])

    def test_concurrent_heartbeat_checks_publish_once(self):
        self._make_stale()
        barrier = threading.Barrier(8)
        errors = []

        def check():
            try:
                barrier.wait(timeout=10)
                hs._dc_check_heartbeats(self.hand)
            except Exception as e:  # noqa: BLE001 - surfaced below
                errors.append(e)

        threads = [threading.Thread(target=check) for _ in range(8)]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=30)
        self.assertFalse(any(t.is_alive() for t in threads),
                         "heartbeat check deadlocked")
        self.assertEqual(errors, [])
        missed = [e for e in hs._dc_events(self.hand)
                  if e["type"] == "heartbeat_missed"]
        self.assertEqual(len(missed), 1)

    def test_audit_never_records_typed_text(self):
        with patch.object(hs, "_dc_backend", return_value={
                "platform": "windows", "screenshot": None, "gui": None,
                "windows": None, "available": False}):
            with self.assertRaises(hs.DeviceControlError):
                self.call("screen_type", {"text": "secret-text-123"},
                          confirmed=True)
        with open(os.path.join(self.tmp.name, "audit.jsonl"),
                  encoding="utf-8") as f:
            self.assertNotIn("secret-text-123", f.read())

    def test_mcp_surface(self):
        names = [t["name"] for t in hs.mcp_tool_defs()]
        for action in hs.DEVICE_CONTROL_ACTIONS:
            self.assertIn(action, names)
        for legacy in ("list", "read", "write", "run"):
            self.assertIn(legacy, names)
        out = hs._mcp_call_tool(self.hand, "device_status", {})
        self.assertFalse(out["isError"])
        self.assertEqual(json.loads(out["content"][0]["text"])["device_id"],
                         "test-device")
        denied = hs._mcp_call_tool(self.hand, "screen_click",
                                   {"x": 1, "y": 2})
        self.assertTrue(denied["isError"])
        self.assertIn("confirm_required", denied["content"][0]["text"])

    def test_unknown_action_rejected(self):
        with self.assertRaises(hs.DeviceControlError):
            self.call("device_exec", {"command": "rm -rf /"}, confirmed=True)


if __name__ == "__main__":
    unittest.main()
