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
        hs._dc_clear_probe_cache()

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
                             ("app_activate", {"app": "Finder"}),
                             ("screen_rotate", {"direction": "landscape"}),
                             ("screen_lock", {}),
                             ("screen_wake", {})]:
                             ("app_force_stop", {"package": "com.termux"}),
                             ("app_uninstall", {"package": "com.termux"}),
                             ("wifi_toggle", {"enabled": False}),
                             ("bluetooth_toggle", {"enabled": True})]:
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

        def fake_run(argv, timeout=20.0, stdin_text=None):
            calls.append(list(argv))
            return subprocess.CompletedProcess(argv, 0, "", "")

        with self._android_backend(), \
                patch.object(hs, "_dc_run", side_effect=fake_run):
            self.call("screen_click", {"x": 10, "y": 20, "clicks": 1},
                      confirmed=True)
            self.assertEqual(calls, [["/system/bin/input", "tap", "10", "20"]])
            calls.clear()
            self.call("screen_click", {"x": 10, "y": 20, "clicks": 2},
                      confirmed=True)
            self.assertEqual(calls, [["/system/bin/input", "tap", "10", "20"]] * 2)

    def test_android_rotate_lock_wake_argv(self):
    def test_android_app_manage_and_radio_argv(self):
        calls = []
        state = {"wifi_on": "1", "bluetooth_on": "0"}

        def fake_run(argv, timeout=20.0, stdin_text=None):
            calls.append(list(argv))
            out = ""
            if argv[0:3] == ["/system/bin/pm", "list", "packages"]:
                out = "package:com.termux\npackage:com.example.app\nbad\n"
            elif argv[0:2] == ["/system/bin/pm", "uninstall"]:
                out = "Success\n"
            elif argv[0:3] == ["/system/bin/settings", "get", "global"]:
                out = state[argv[3]] + "\n"
            elif argv[0] == "/system/bin/svc":
                state[argv[1] + "_on"] = "1" if argv[2] == "enable" else "0"
            return subprocess.CompletedProcess(argv, 0, out, "")

        with self._android_backend(), \
                patch.object(hs, "_dc_run", side_effect=fake_run):
            listed = self.call("app_list")
            self.assertEqual(listed["packages"],
                             ["com.example.app", "com.termux"])
            self.assertEqual(calls[-1], ["/system/bin/pm", "list",
                                         "packages", "-3"])
            stopped = self.call("app_force_stop", {"package": "com.termux"},
                                confirmed=True)
            self.assertEqual(stopped["outcome"], "FORCE_STOPPED")
            self.assertEqual(stopped["semantics"], "force_stop")
            self.assertEqual(calls[-1], ["/system/bin/am", "force-stop",
                                         "com.termux"])
            gone = self.call("app_uninstall", {"package": "com.termux"},
                             confirmed=True)
            self.assertEqual(gone["outcome"], "UNINSTALLED")
            self.assertTrue(self.call("wifi_status")["enabled"])
            off = self.call("wifi_toggle", {"enabled": False},
                            confirmed=True)
            self.assertEqual((off["outcome"], off["enabled"]),
                             ("DONE", False))
            on = self.call("bluetooth_toggle", {"enabled": True},
                           confirmed=True)
            self.assertEqual((on["outcome"], on["enabled"]), ("DONE", True))
            again = self.call("bluetooth_toggle", {"enabled": True},
                              confirmed=True)
            self.assertEqual(again["outcome"], "DONE_ALREADY")

    def test_stop_semantics_split_and_manifest_queries(self):
        # Review f321f6b2 round 3: Hand force-stop and screen-leg
        # kill-background are different operations and must not
        # share a name; the ambiguous app_stop is gone from the
        # Hand surface, and the manifest declares the API 30+
        # MAIN/LAUNCHER <queries> scope (no QUERY_ALL_PACKAGES).
        self.assertIn("app_force_stop", hs.DEVICE_CONTROL_ACTIONS)
        self.assertNotIn("app_stop", hs.DEVICE_CONTROL_ACTIONS)
        self.assertIn("app_force_stop",
                      hs.DEVICE_CONTROL_GUI_MUTATING)
        manifest = os.path.normpath(os.path.join(
            os.path.dirname(os.path.abspath(__file__)), "..",
            "android", "app", "src", "main", "AndroidManifest.xml"))
        with open(manifest, encoding="utf-8") as fh:
            text = fh.read()
        self.assertIn("<queries>", text)
        self.assertIn(
            'android:name="android.intent.action.MAIN"', text)
        self.assertIn(
            'android:name="android.intent.category.LAUNCHER"', text)
        self.assertNotIn(
            "android.permission.QUERY_ALL_PACKAGES", text)

    def test_android_app_manage_rejections(self):
        calls = []

        def fake_run(argv, timeout=20.0, stdin_text=None):
            calls.append(list(argv))
            return subprocess.CompletedProcess(argv, 0, "", "")

        with self._android_backend(), \
                patch.object(hs, "_dc_run", side_effect=fake_run):
            self.call("screen_rotate", {"direction": "landscape"},
                      confirmed=True)
            self.assertEqual(calls, [
                ["/system/bin/settings", "put", "system",
                 "accelerometer_rotation", "0"],
                ["/system/bin/settings", "put", "system",
                 "user_rotation", "1"]])
            calls.clear()
            self.call("screen_lock", {}, confirmed=True)
            self.assertEqual(calls,
                             [["/system/bin/input", "keyevent", "26"]])
            calls.clear()
            self.call("screen_wake", {}, confirmed=True)
            self.assertEqual(calls,
                             [["/system/bin/input", "keyevent", "224"]])

    def test_android_rotate_bad_direction_and_security_failure(self):
        calls = []

        def fake_run(argv, timeout=20.0, stdin_text=None):
            calls.append(list(argv))
            return subprocess.CompletedProcess(argv, 0, "", "")

        with self._android_backend(), \
                patch.object(hs, "_dc_run", side_effect=fake_run):
            with self.assertRaises(hs.DeviceControlError) as cm:
                self.call("screen_rotate", {"direction": "diagonal"},
                          confirmed=True)
            self.assertEqual(cm.exception.code, "invalid")
            self.assertEqual(calls, [])  # 非法方向绝不下发任何命令

        def deny_run(argv, timeout=20.0, stdin_text=None):
            return subprocess.CompletedProcess(
                argv, 1, "", "java.lang.SecurityException: x")

        with self._android_backend(), \
                patch.object(hs, "_dc_run", side_effect=deny_run):
            with self.assertRaises(hs.DeviceControlError) as cm:
                self.call("screen_rotate", {"direction": "portrait"},
            return subprocess.CompletedProcess(argv, 0, "Failure\n", "")

        with self._android_backend(), \
                patch.object(hs, "_dc_run", side_effect=fake_run):
            for action, args in [
                    ("app_force_stop", {"package": "wherevercode.agent"}),
                    ("app_uninstall", {"package": "wherevercode.agent"}),
                    ("app_force_stop", {"package": "com.termux;rm"}),
                    ("wifi_toggle", {"enabled": "toggle"})]:
                with self.assertRaises(hs.DeviceControlError) as cm:
                    self.call(action, args, confirmed=True)
                self.assertEqual(cm.exception.code, "invalid", action)
            self.assertEqual(calls, [])  # 非法入参绝不下发命令
            with self.assertRaises(hs.DeviceControlError) as cm:
                self.call("app_uninstall", {"package": "com.termux"},
                          confirmed=True)
            self.assertEqual(cm.exception.code, "execution_failed")

    def test_android_double_click_stops_on_first_failure(self):
        calls = []

        def fake_run(argv, timeout=20.0, stdin_text=None):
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

    # --- 无线 adb 自连（小米12 Termux App uid 直连被拒的正路） ---
    def _adb_backend(self):
        return patch.object(hs, "_dc_backend", return_value={
            "platform": "android", "screenshot": "adb-screencap",
            "gui": "adb-input", "windows": "adb-dumpsys",
            "available": True, "adb": "/data/data/com.termux/files/usr/bin/adb",
            "adb_target": "192.0.2.10:37123", "note": ""})

    def test_android_adb_click_and_screenshot_argv(self):
        calls = []

        def fake_run(argv, timeout=20.0, stdin_text=None):
            calls.append(list(argv))
            return subprocess.CompletedProcess(argv, 0, "", "")

        def fake_binary(argv, timeout=20.0):
            calls.append(list(argv))
            return subprocess.CompletedProcess(argv, 0, b"\x89PNGdata", b"")

        with self._adb_backend(), \
                patch.object(hs, "_dc_run", side_effect=fake_run), \
                patch.object(hs, "_dc_run_binary", side_effect=fake_binary):
            self.call("screen_click", {"x": 10, "y": 20}, confirmed=True)
            self.assertEqual(calls[-1], [
                "/data/data/com.termux/files/usr/bin/adb", "-s",
                "192.0.2.10:37123", "shell", "/system/bin/input",
                "tap", "10", "20"])
            shot = self.call("screen_capture")
            self.assertEqual(shot["backend"], "adb-screencap")
            self.assertEqual(calls[-1][-3:],
                             ["exec-out", "/system/bin/screencap", "-p"])

    def test_android_adb_screenshot_rejects_non_png(self):
        def fake_binary(argv, timeout=20.0):
            return subprocess.CompletedProcess(
                argv, 0, b"Capturing failed", b"")

        with self._adb_backend(), \
                patch.object(hs, "_dc_run_binary", side_effect=fake_binary):
            with self.assertRaises(hs.DeviceControlError):
                self.call("screen_capture")

    def test_capabilities_android_denied_is_honest(self):
        backend = {"platform": "android", "screenshot": None, "gui": None,
                   "windows": None, "available": False, "adb": None,
                   "adb_target": None,
                   "note": "直连 screencap 被拒；未找到 adb 客户端"}
        with patch.object(hs, "_dc_backend", return_value=backend), \
                patch.object(hs, "_dc_adb_binary", return_value=None):
            caps = self.call("device_capabilities")
        for name in ("screen_capture", "screen_click", "adb_pair"):
            self.assertFalse(caps["tools"][name]["available"], name)
            self.assertIsNone(caps["tools"][name]["backend"], name)
            self.assertIn("note", caps["tools"][name], name)

    def test_adb_probe_serial_mismatch_refused(self):
        def fake_run(argv, timeout=20.0, stdin_text=None):
            joined = " ".join(argv)
            if argv[1:] == ["devices"]:
                return subprocess.CompletedProcess(
                    argv, 0, "List of devices attached\n"
                    "192.0.2.99:37123\tdevice\n", "")
            if "get-state" in joined:
                return subprocess.CompletedProcess(argv, 0, "device\n", "")
            if joined.endswith("/system/bin/id"):
                return subprocess.CompletedProcess(
                    argv, 0, "uid=2000(shell) gid=2000(shell)", "")
            if "ro.serialno" in joined:
                return subprocess.CompletedProcess(argv, 0, "OTHER\n", "")
            return subprocess.CompletedProcess(argv, 0, "", "")

        with patch.object(hs, "_dc_adb_binary", return_value="/usr/bin/adb"), \
                patch.object(hs, "_dc_local_serial", return_value="MINE"), \
                patch.object(hs, "_dc_run", side_effect=fake_run), \
                patch.dict(os.environ, {}, clear=False):
            os.environ.pop("WHEREVERCODE_HAND_ADB_TARGET", None)
            probe = hs._dc_adb_probe_uncached(self.hand)
        self.assertFalse(probe["ok"])
        self.assertIn("序列号", probe["note"])

    def test_adb_probe_shell_uid_and_serial_ok(self):
        def fake_run(argv, timeout=20.0, stdin_text=None):
            joined = " ".join(argv)
            if argv[1:] == ["devices"]:
                return subprocess.CompletedProcess(
                    argv, 0, "List of devices attached\n"
                    "192.0.2.10:37123\tdevice\n", "")
            if "get-state" in joined:
                return subprocess.CompletedProcess(argv, 0, "device\n", "")
            if joined.endswith("/system/bin/id"):
                return subprocess.CompletedProcess(
                    argv, 0, "uid=2000(shell) gid=2000(shell)", "")
            if "ro.serialno" in joined:
                return subprocess.CompletedProcess(argv, 0, "MINE\n", "")
            return subprocess.CompletedProcess(argv, 0, "", "")

        with patch.object(hs, "_dc_adb_binary", return_value="/usr/bin/adb"), \
                patch.object(hs, "_dc_local_serial", return_value="MINE"), \
                patch.object(hs, "_dc_run", side_effect=fake_run):
            os.environ.pop("WHEREVERCODE_HAND_ADB_TARGET", None)
            probe = hs._dc_adb_probe_uncached(self.hand)
        self.assertTrue(probe["ok"])
        self.assertEqual(probe["target"], "192.0.2.10:37123")

    def test_direct_probe_app_uid_denied(self):
        def fake_run(argv, timeout=20.0, stdin_text=None):
            if "screencap" in argv[0]:
                return subprocess.CompletedProcess(
                    argv, 1, "", "Capturing failed")
            return subprocess.CompletedProcess(
                argv, 1, "", "SecurityException: INJECT_EVENTS")

        with patch.object(hs.os, "getuid", return_value=10153), \
                patch.object(hs.os.path, "exists", return_value=True), \
                patch.object(hs, "_dc_run", side_effect=fake_run):
            probe = hs._dc_android_direct_probe_uncached()
        self.assertFalse(probe["shot_ok"])
        self.assertFalse(probe["gui_ok"])

    def test_adb_pair_code_via_stdin_not_argv_or_audit(self):
        calls = []

        def fake_run(argv, timeout=20.0, stdin_text=None):
            calls.append((list(argv), stdin_text))
            if "pair" in argv:
                return subprocess.CompletedProcess(
                    argv, 0, "Successfully paired to 192.0.2.10:40001", "")
            if "connect" in argv:
                return subprocess.CompletedProcess(
                    argv, 0, "connected to 192.0.2.10:37123", "")
            return subprocess.CompletedProcess(argv, 0, "", "")

        with patch.object(hs, "_dc_platform", return_value="android"), \
                patch.object(hs, "_dc_adb_binary", return_value="/usr/bin/adb"), \
                patch.object(hs, "_dc_run", side_effect=fake_run), \
                patch.object(hs, "_dc_adb_probe", return_value={
                    "ok": True, "adb": "/usr/bin/adb",
                    "target": "192.0.2.10:37123", "note": ""}):
            result = self.call("adb_pair", {
                "pair_target": "192.0.2.10:40001",
                "connect_target": "192.0.2.10:37123",
                "code": "123456"}, confirmed=True)
        self.assertTrue(result["ok"])
        pair_call = [c for c in calls if "pair" in c[0]][0]
        self.assertNotIn("123456", pair_call[0])
        self.assertEqual(pair_call[1], "123456\n")
        saved = self.hand.state.load_json(hs._DC_ADB_FILE, {})
        self.assertEqual(saved, {"target": "192.0.2.10:37123"})
        with open(os.path.join(self.tmp.name, "audit.jsonl"),
                  encoding="utf-8") as f:
            self.assertNotIn("123456", f.read())

    def test_adb_pair_validation(self):
        with patch.object(hs, "_dc_platform", return_value="android"), \
                patch.object(hs, "_dc_adb_binary", return_value="/usr/bin/adb"):
            for args in ({"pair_target": "x;rm -rf", "code": "123456"},
                         {"pair_target": "192.0.2.10:40001", "code": "12"},
                         {"pair_target": "192.0.2.10:99999",
                          "code": "123456"}):
                with self.assertRaises(hs.DeviceControlError):
                    self.call("adb_pair", args, confirmed=True)
            with self.assertRaises(hs.DeviceControlError) as cm:
                self.call("adb_pair", {
                    "pair_target": "192.0.2.10:40001", "code": "123456"},
                    confirmed=False)
            self.assertEqual(cm.exception.code, "confirm_required")

    # --- GPT 返修：身份绑定 / hello 非阻塞 / 分别实测 ---
    def _adb_fake(self, connected, serial="MINE", fingerprint="FP",
                  android_id="AID", shot=b"\x89PNGdata", input_rc=0):
        def fake_run(argv, timeout=20.0, stdin_text=None):
            joined = " ".join(argv)
            if argv[1:] == ["devices"]:
                lines = "".join(f"{t}\tdevice\n" for t in connected)
                return subprocess.CompletedProcess(
                    argv, 0, "List of devices attached\n" + lines, "")
            if "get-state" in joined:
                return subprocess.CompletedProcess(argv, 0, "device\n", "")
            if joined.endswith("/system/bin/id"):
                return subprocess.CompletedProcess(
                    argv, 0, "uid=2000(shell) gid=2000(shell)", "")
            if "ro.serialno" in joined or "ro.boot.serialno" in joined:
                return subprocess.CompletedProcess(argv, 0, serial + "\n", "")
            if "ro.build.fingerprint" in joined:
                return subprocess.CompletedProcess(
                    argv, 0, fingerprint + "\n", "")
            if "android_id" in joined:
                return subprocess.CompletedProcess(
                    argv, 0, android_id + "\n", "")
            if "/system/bin/input" in joined:
                return subprocess.CompletedProcess(
                    argv, input_rc, "",
                    "SecurityException: INJECT_EVENTS" if input_rc else "")
            return subprocess.CompletedProcess(argv, 0, "", "")

        def fake_binary(argv, timeout=20.0):
            return subprocess.CompletedProcess(argv, 0, shot, b"")

        return fake_run, fake_binary

    def test_adb_loopback_serial_missing_identity_insufficient_refused(self):
        fake_run, fake_binary = self._adb_fake(
            ["127.0.0.1:37123"], serial="", fingerprint="", android_id="")
        with patch.object(hs, "_dc_adb_binary", return_value="/usr/bin/adb"), \
                patch.object(hs, "_dc_local_identity", return_value={
                    "serial": "", "fingerprint": "", "android_id": ""}), \
                patch.object(hs, "_dc_run", side_effect=fake_run), \
                patch.object(hs, "_dc_run_binary", side_effect=fake_binary):
            os.environ.pop("WHEREVERCODE_HAND_ADB_TARGET", None)
            probe = hs._dc_adb_probe_uncached(self.hand)
        self.assertFalse(probe["ok"])
        self.assertIn("身份证据不足", probe["note"])

    def test_adb_serial_missing_fingerprint_android_id_match_ok(self):
        fake_run, fake_binary = self._adb_fake(
            ["127.0.0.1:37123"], serial="")
        with patch.object(hs, "_dc_adb_binary", return_value="/usr/bin/adb"), \
                patch.object(hs, "_dc_local_identity", return_value={
                    "serial": "", "fingerprint": "FP", "android_id": "AID"}), \
                patch.object(hs, "_dc_run", side_effect=fake_run), \
                patch.object(hs, "_dc_run_binary", side_effect=fake_binary):
            os.environ.pop("WHEREVERCODE_HAND_ADB_TARGET", None)
            probe = hs._dc_adb_probe_uncached(self.hand)
        self.assertTrue(probe["ok"])
        self.assertTrue(probe["shot_ok"])
        self.assertTrue(probe["gui_ok"])

    def test_adb_auto_multiple_candidates_refused_declared_only(self):
        fake_run, fake_binary = self._adb_fake(
            ["192.0.2.10:37123", "192.0.2.11:37123"])
        with patch.object(hs, "_dc_adb_binary", return_value="/usr/bin/adb"), \
                patch.object(hs, "_dc_local_identity", return_value={
                    "serial": "MINE", "fingerprint": "FP",
                    "android_id": "AID"}), \
                patch.object(hs, "_dc_run", side_effect=fake_run), \
                patch.object(hs, "_dc_run_binary", side_effect=fake_binary):
            os.environ.pop("WHEREVERCODE_HAND_ADB_TARGET", None)
            probe = hs._dc_adb_probe_uncached(self.hand)
            self.assertFalse(probe["ok"])
            self.assertIn("多个设备", probe["note"])
            probe = hs._dc_adb_probe_uncached(
                self.hand, only_target="192.0.2.11:37123")
            self.assertTrue(probe["ok"])
            self.assertEqual(probe["target"], "192.0.2.11:37123")

    def test_adb_shot_and_input_measured_separately(self):
        fake_run, fake_binary = self._adb_fake(
            ["192.0.2.10:37123"], shot=b"Capturing failed", input_rc=0)
        with patch.object(hs, "_dc_adb_binary", return_value="/usr/bin/adb"), \
                patch.object(hs, "_dc_local_identity", return_value={
                    "serial": "MINE", "fingerprint": "FP",
                    "android_id": "AID"}), \
                patch.object(hs, "_dc_run", side_effect=fake_run), \
                patch.object(hs, "_dc_run_binary", side_effect=fake_binary):
            os.environ.pop("WHEREVERCODE_HAND_ADB_TARGET", None)
            probe = hs._dc_adb_probe_uncached(self.hand)
        self.assertTrue(probe["ok"])  # 身份已自证
        self.assertFalse(probe["shot_ok"])
        self.assertTrue(probe["gui_ok"])

    def test_direct_probe_root_also_real_probe(self):
        def fake_run(argv, timeout=20.0, stdin_text=None):
            if "screencap" in argv[0]:
                return subprocess.CompletedProcess(
                    argv, 1, "", "Capturing failed")
            return subprocess.CompletedProcess(
                argv, 1, "", "SecurityException: INJECT_EVENTS")

        with patch.object(hs.os, "getuid", return_value=0), \
                patch.object(hs.os.path, "exists", return_value=True), \
                patch.object(hs, "_dc_run", side_effect=fake_run):
            probe = hs._dc_android_direct_probe_uncached()
        self.assertFalse(probe["shot_ok"])
        self.assertFalse(probe["gui_ok"])

    def test_hello_probe_wait_false_returns_placeholder(self):
        started = threading.Event()
        release = threading.Event()

        def slow():
            started.set()
            release.wait(5)
            return {"ok": True, "note": ""}

        try:
            result = hs._dc_cached_probe(
                "test-hello", 60.0, slow, wait=False,
                placeholder={"ok": False, "note": "探针进行中"})
            self.assertFalse(result["ok"])
            self.assertTrue(started.wait(2))
        finally:
            release.set()

    def test_adb_pair_connect_required_same_host(self):
        with patch.object(hs, "_dc_platform", return_value="android"), \
                patch.object(hs, "_dc_adb_binary", return_value="/usr/bin/adb"):
            for args in ({"pair_target": "192.0.2.10:40001",
                          "code": "123456"},
                         {"pair_target": "192.0.2.10:40001",
                          "connect_target": "192.0.2.11:37123",
                          "code": "123456"}):
                with self.assertRaises(hs.DeviceControlError):
                    self.call("adb_pair", args, confirmed=True)

    def test_adb_pair_self_proof_only_connect_target(self):
        calls = []

        def fake_run(argv, timeout=20.0, stdin_text=None):
            calls.append(list(argv))
            if "pair" in argv:
                return subprocess.CompletedProcess(
                    argv, 0, "Successfully paired to 192.0.2.10:40001", "")
            if "connect" in argv:
                return subprocess.CompletedProcess(
                    argv, 0, "connected to 192.0.2.10:37123", "")
            return subprocess.CompletedProcess(argv, 0, "", "")

        seen = {}

        def fake_probe(hand, wait=True, only_target=""):
            seen["only_target"] = only_target
            return {"ok": False, "adb": "/usr/bin/adb", "target": None,
                    "shot_ok": False, "gui_ok": False,
                    "note": "序列号与本机不一致，拒绝控制"}

        with patch.object(hs, "_dc_platform", return_value="android"), \
                patch.object(hs, "_dc_adb_binary", return_value="/usr/bin/adb"), \
                patch.object(hs, "_dc_run", side_effect=fake_run), \
                patch.object(hs, "_dc_adb_probe", side_effect=fake_probe):
            with self.assertRaises(hs.DeviceControlError):
                self.call("adb_pair", {
                    "pair_target": "192.0.2.10:40001",
                    "connect_target": "192.0.2.10:37123",
                    "code": "123456"}, confirmed=True)
        self.assertEqual(seen["only_target"], "192.0.2.10:37123")
        self.assertIn(["/usr/bin/adb", "disconnect", "192.0.2.10:37123"],
                      calls)
        self.assertEqual(self.hand.state.load_json(hs._DC_ADB_FILE, {}), {})

    def test_workflow_runs_device_control_tests(self):
        wf = os.path.join(os.path.dirname(os.path.abspath(__file__)),
                          "..", ".github", "workflows", "server.yml")
        with open(wf, encoding="utf-8") as f:
            self.assertIn("server.test_hand_device_control", f.read())



if __name__ == "__main__":
    unittest.main()
