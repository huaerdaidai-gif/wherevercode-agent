"""P0 Native Tool Bridge command queue (shade/volume/brightness, clipboard/file and gesture/key actions included)."""
import os, sys, tempfile, threading, time, unittest
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import platform as pf

class ScreenCommandTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = pf.Store(os.path.join(self.tmp.name, "v5.db"))
        # Trusted platform gate: queueing requires a fresh Android
        # registration for the device seat.
        self.store.seat_register("app", "inst-1", platform="android")
    def tearDown(self): self.tmp.cleanup()
    def test_roundtrip(self):
        out = {}
        def create():
            out.update(self.store.screen_command_create(
                "muse", "screen_observe", {}, wait_seconds=10))
        t = threading.Thread(target=create); t.start()
        time.sleep(0.3)
        claimed = self.store.screen_command_claim("app", "inst-1")["command"]
        self.assertEqual(claimed["action"], "screen_observe")
        self.store.screen_command_result(
            "app", claimed["command_id"], {"elements": 3}, instance_id="inst-1")
        t.join(5)
        self.assertEqual(out["state"], "done")
        self.assertEqual(out["result"], {"elements": 3})
    def test_only_app_claims(self):
        with self.assertRaises(pf.PlatformError):
            self.store.screen_command_claim("muse", "inst-1")
    def test_bad_action(self):
        with self.assertRaises(pf.PlatformError):
            self.store.screen_command_create("muse", "rm_rf", {})
    def test_idempotent(self):
        r1 = self.store.screen_command_create(
            "muse", "screen_status", {}, idempotency_key="k1",
            wait_seconds=0)
        r2 = self.store.screen_command_create(
            "muse", "screen_status", {}, idempotency_key="k1",
            wait_seconds=0)
        self.assertEqual(r1["command_id"], r2["command_id"])
        self.assertTrue(r2["deduplicated"])
    def test_wake_front_alias_and_claimed_by(self):
        r = self.store.screen_command_create(
            "muse", "wake_front", {}, wait_seconds=0)
        claimed = self.store.screen_command_claim("app", "inst-1")["command"]
        self.assertEqual(claimed["action"], "screen_global")
        self.assertEqual(claimed["args"], {"name": "wake_front"})
        with self.assertRaises(pf.PlatformError):
            self.store.screen_command_result(
                "local-app", claimed["command_id"], {}, instance_id="inst-1")
        ok = self.store.screen_command_result(
            "app", claimed["command_id"], {"outcome": "DONE"}, instance_id="inst-1")
        self.assertEqual(ok["state"], "done")
    def test_dispatch_requires_coordinator(self):
        with self.assertRaises(pf.PlatformError):
            self.store.screen_command_create(
                "muse1", "screen_observe", {}, wait_seconds=0)
    def test_project_grant_is_not_screen_authorization(self):
        # An active project/channel coordinator grant must not be
        # promoted to global screen control.
        self.store._conn.execute(
            "INSERT INTO coordinator_grants (grant_id, agent_id,"
            " project_id, cloud_channel_id, granted_by, created_at,"
            " revoked_at) VALUES ('g1','muse1','proj-1',NULL,'owner',0,NULL)")
        self.store._conn.commit()
        self.assertTrue(self.store.active_grants("muse1"))
        for action in ("screen_observe", "screen_click", "screen_input",
                       "screen_global", "screen_stop"):
            with self.assertRaises(pf.PlatformError):
                self.store.screen_command_create(
                    "muse1", action, {}, wait_seconds=0)
        # Explicit coordinator identities still work.
        r = self.store.screen_command_create(
            "owner", "screen_status", {}, wait_seconds=0)
        self.assertEqual(r["state"], "queued")
    def test_instance_binding(self):
        self.store.screen_command_create(
            "muse", "screen_observe", {}, wait_seconds=0)
        c = self.store.screen_command_claim(
            "app", instance_id="inst-a")["command"]
        with self.assertRaises(pf.PlatformError):
            self.store.screen_command_result(
                "app", c["command_id"], {}, instance_id="inst-b")
        ok = self.store.screen_command_result(
            "app", c["command_id"], {"outcome": "DONE"},
            instance_id="inst-a")
        self.assertEqual(ok["state"], "done")
    def test_release_requeues_claimed(self):
        self.store.screen_command_create(
            "muse", "screen_observe", {}, wait_seconds=0)
        c = self.store.screen_command_claim(
            "app", instance_id="inst-a")["command"]
        with self.assertRaises(pf.PlatformError):
            self.store.screen_command_release(
                "app", c["command_id"], instance_id="inst-b")
        ok = self.store.screen_command_release(
            "app", c["command_id"], instance_id="inst-a")
        self.assertEqual(ok["state"], "queued")
        again = self.store.screen_command_claim(
            "app", instance_id="inst-c")["command"]
        self.assertEqual(again["command_id"], c["command_id"])
    def test_display_aliases_map_to_screen_global(self):
        cases = [("screen_rotate", {"direction": "landscape"},
                  {"name": "rotate:landscape"}),
                 ("screen_lock", {}, {"name": "lock"}),
                 ("screen_wake", {}, {"name": "wake_screen"})]
        for action, args, want_args in cases:
            self.store.screen_command_create(
                "muse", action, args, wait_seconds=0)
            claimed = self.store.screen_command_claim(
                "app", "inst-1")["command"]
            self.assertEqual(claimed["action"], "screen_global", action)
            self.assertEqual(claimed["args"], want_args, action)
            self.store.screen_command_result(
                "app", claimed["command_id"], {"outcome": "DONE"},
                instance_id="inst-1")
    def test_app_manage_actions_allowed(self):
        cases = [("screen_app_list", {"limit": 50}, {"limit": 50}),
                 ("screen_app_kill_background", {"package": "com.termux"},
                  {"package": "com.termux"}),
                 ("screen_app_uninstall", {"package": "com.termux"},
                  {"package": "com.termux"}),
                 ("screen_wifi", {"state": "off"}, {"state": "off"}),
                 ("screen_bluetooth", {}, {"state": "status"}),
                 ("screen_airplane_mode", {"state": "on"},
                  {"state": "on"}),
                 ("screen_airplane_mode", {}, {"state": "status"}),
                 ("screen_dnd", {"state": "on", "mode": "none"},
                  {"state": "on", "mode": "none"}),
                 ("screen_dnd", {}, {"state": "status", "mode": ""})]
        for action, args, want_args in cases:
            self.store.screen_command_create(
                "muse", action, args, wait_seconds=0)
            claimed = self.store.screen_command_claim(
                "app", "inst-1")["command"]
            self.assertEqual(claimed["action"], action)
            self.assertEqual(claimed["args"], want_args, action)
            self.store.screen_command_result(
                "app", claimed["command_id"], {"outcome": "DONE"},
                instance_id="inst-1")
    def test_rotate_requires_direction(self):
        with self.assertRaises(pf.PlatformError):
            self.store.screen_command_create(
                "muse", "screen_rotate", {}, wait_seconds=0)
    def test_device_control_actions_allowed(self):
        for action, args in (
                ("screen_volume", {"op": "set", "percent": 40}),
                ("screen_brightness", {"op": "get"}),
                ("screen_torch", {"state": "on"}),
                ("screen_vibrate", {"duration_ms": 300}),
                ("screen_device_status", {}),
                ("screen_global", {"name": "quick_settings"})):
            r = self.store.screen_command_create(
                "muse", action, args, wait_seconds=0)
            self.assertEqual(r["state"], "queued")
            claimed = self.store.screen_command_claim(
                "app", instance_id="inst-1")["command"]
            self.assertEqual(claimed["action"], action)
            self.assertEqual(claimed["args"], args, action)
            self.store.screen_command_result(
                "app", claimed["command_id"], {"outcome": "DONE"},
                instance_id="inst-1")
    def test_device_status_sections_strict(self):
        cases = [({}, {}),
                 ({"sections": ["battery", "memory"]},
                  {"sections": ["battery", "memory"]}),
                 # Canonical order, case/space normalized.
                 ({"sections": ["location", " CPU "]},
                  {"sections": ["cpu", "location"]})]
        for args, want in cases:
            self.store.screen_command_create(
                "muse", "screen_device_status", args,
                wait_seconds=0)
            claimed = self.store.screen_command_claim(
                "app", instance_id="inst-1")["command"]
            self.assertEqual(claimed["args"], want, args)
            self.store.screen_command_result(
                "app", claimed["command_id"], {"outcome": "DONE"},
                instance_id="inst-1")
        for args in ({"sections": []},
                     {"sections": ["battery", "gps"]},
                     {"sections": ["battery", "BATTERY"]},
                     {"sections": ["battery", 3]},
                     {"sections": "battery"},
                     {"sections": [""]},
                     {"junk": 1},
                     {"sections": ["battery"], "junk": 1}):
            with self.assertRaises(pf.PlatformError, msg=str(args)):
                self.store.screen_command_create(
                    "muse", "screen_device_status", args,
                    wait_seconds=0)
    def test_app_manage_bad_args_rejected(self):
        for action, args in [
                ("screen_app_kill_background", {"package": "termux"}),
                ("screen_app_kill_background", {"package": "com.termux;rm -rf"}),
                ("screen_app_uninstall", {}),
                ("screen_wifi", {"state": "toggle"}),
                ("screen_bluetooth", {"state": "on:off"}),
                ("screen_airplane_mode", {"state": "toggle"}),
                ("screen_dnd", {"state": "toggle"}),
                ("screen_dnd", {"state": "on", "mode": "loud"}),
                ("screen_dnd", {"state": "off", "mode": "none"}),
                ("screen_dnd", {"state": "status", "mode": "none"}),
                ("screen_app_list", {"limit": 0}),
                ("screen_app_list", {"limit": True}),
                ("screen_app_list", {"limit": 501}),
                ("screen_torch", {"state": "toggle"}),
                ("screen_torch", {}),
                # Contract is on/off only (review 1d3ef13c item 3).
                ("screen_torch", {"state": "true"}),
                ("screen_torch", {"state": "false"}),
                ("screen_torch", {"state": "1"}),
                ("screen_torch", {"state": "0"}),
                ("screen_vibrate", {"duration_ms": 0}),
                ("screen_vibrate", {"duration_ms": 10001}),
                ("screen_vibrate", {"duration_ms": True}),
                ("screen_vibrate", {"duration_ms": "300"})]:
            with self.assertRaises(pf.PlatformError, msg=f"{action} {args}"):
                self.store.screen_command_create(
                    "muse", action, args, wait_seconds=0)
    def test_clipboard_file_actions_whitelisted_coordinator_only(self):
        cases = {
            "screen_clipboard_get": {},
            "screen_clipboard_set": {"text": "hi"},
            "screen_file_list": {"path": ""},
            "screen_file_read": {"path": "a.txt"},
            "screen_file_write": {"path": "a.txt",
                                  "content_base64": "aGk="},
            "screen_file_mkdir": {"path": "d"},
            "screen_file_delete": {"path": "a.txt", "confirm": True},
            "screen_file_move": {"path": "a.txt",
                                 "dest_path": "b.txt"},
            "screen_file_share": {"path": "a.txt", "confirm": True},
        }
        for action, valid_args in cases.items():
            r = self.store.screen_command_create(
                "muse", action, valid_args, wait_seconds=0)
            self.assertEqual(r["state"], "queued", action)
            with self.assertRaises(pf.PlatformError):
                self.store.screen_command_create(
                    "muse1", action, {}, wait_seconds=0)
    def test_recording_actions_allowed_and_sanitized(self):
        cases = [
            ("screen_record_start", {},
             {"max_dimension": 1280, "fps": 15,
              "max_duration_ms": 30000}),
            ("screen_record_start",
             {"max_dimension": 720, "fps": 30,
              "max_duration_ms": 120000},
             {"max_dimension": 720, "fps": 30,
              "max_duration_ms": 120000}),
            ("screen_screenshot", {"max_dimension": 320},
             {"max_dimension": 320}),
            ("screen_record_stop", {"include_base64": True},
             {"include_base64": True}),
            ("screen_record_stop", {}, {"include_base64": False}),
            ("screen_capture_status", {}, {}),
            ("screen_capture_release", {}, {}),
        ]
        for action, args, want in cases:
            self.store.screen_command_create(
                "muse", action, args, wait_seconds=0)
            claimed = self.store.screen_command_claim(
                "app", instance_id="inst-1")["command"]
            self.assertEqual(claimed["action"], action)
            self.assertEqual(claimed["args"], want, action)
            self.store.screen_command_result(
                "app", claimed["command_id"], {"outcome": "DONE"},
                instance_id="inst-1")
        # Coordinator-only, same as every other screen action.
        with self.assertRaises(pf.PlatformError):
            self.store.screen_command_create(
                "muse1", "screen_record_start", {}, wait_seconds=0)
    def test_recording_bad_args_rejected(self):
        for action, args in [
                ("screen_record_start", {"fps": 4}),
                ("screen_record_start", {"fps": 31}),
                ("screen_record_start", {"fps": True}),
                ("screen_record_start", {"fps": "15"}),
                ("screen_record_start", {"max_duration_ms": 999}),
                ("screen_record_start", {"max_duration_ms": 120001}),
                ("screen_record_start", {"max_dimension": 319}),
                ("screen_screenshot", {"max_dimension": 2561}),
                ("screen_record_stop", {"include_base64": "yes"}),
                ("screen_record_stop", {"include_base64": 1})]:
            with self.assertRaises(pf.PlatformError,
                                   msg=f"{action} {args}"):
                self.store.screen_command_create(
                    "muse", action, args, wait_seconds=0)
    def test_oversized_capture_result_keeps_metadata(self):
        # mp4/png Base64 over the 60000-char cap: payload dropped,
        # file/bytes/duration/valid stay visible (not a bare error).
        import json as _json
        self.store.screen_command_create(
            "muse", "screen_record_stop",
            {"include_base64": True}, wait_seconds=0)
        claimed = self.store.screen_command_claim(
            "app", instance_id="inst-1")["command"]
        self.store.screen_command_result(
            "app", claimed["command_id"],
            {"recording": False, "file": "/x/screen-recordings/a.mp4",
             "bytes": 123456, "duration_ms": 30000, "format": "mp4",
             "valid": True, "mp4_base64": "A" * 70000},
            instance_id="inst-1")
        row = self.store._conn.execute(
            "SELECT result_json FROM screen_commands WHERE id=?",
            (claimed["command_id"],)).fetchone()
        result = _json.loads(row["result_json"])
        self.assertNotIn("mp4_base64", result)
        self.assertIn("base64_omitted", result)
        self.assertEqual(result["file"],
                         "/x/screen-recordings/a.mp4")
        self.assertEqual(result["duration_ms"], 30000)
        self.assertTrue(result["valid"])
    def test_screenshot_alias_allowed(self):
        self.store.screen_command_create(
            "muse", "screen_capture", {}, wait_seconds=0)
        claimed = self.store.screen_command_claim(
            "app", instance_id="inst-1")["command"]
        self.assertEqual(claimed["action"], "screen_capture")
        self.assertEqual(claimed["args"], {"max_dimension": 1280})
    def test_volume_brightness_valid_args_normalized(self):
        # Review 5fde round2: server validator must be exercised by
        # real tests, not only the Hand gate evaluator.
        cases = [
            ("screen_volume", {"op": " SET ", "stream": "Ring",
                               "percent": 0},
             {"op": "set", "stream": "ring", "percent": 0}),
            ("screen_volume", {"op": "up", "steps": 20},
             {"op": "up", "steps": 20}),
            ("screen_volume", {"op": "mute", "stream": "alarm"},
             {"op": "mute", "stream": "alarm"}),
            ("screen_volume", {}, {}),
            ("screen_brightness", {"op": "set", "percent": 100},
             {"op": "set", "percent": 100}),
            ("screen_brightness", {"op": "UP", "delta_percent": 10},
             {"op": "up", "delta_percent": 10}),
            ("screen_brightness", {"op": "down", "delta_percent": 1},
             {"op": "down", "delta_percent": 1}),
            ("screen_brightness", {"op": "auto_on"}, {"op": "auto_on"}),
            ("screen_brightness", {}, {}),
        ]
        for action, args, want_args in cases:
            r = self.store.screen_command_create(
                "muse", action, args, wait_seconds=0)
            self.assertEqual(r["state"], "queued", f"{action} {args}")
            claimed = self.store.screen_command_claim(
                "app", instance_id="inst-1")["command"]
            self.assertEqual(claimed["action"], action)
            self.assertEqual(claimed["args"], want_args,
                             f"{action} {args}")
            self.store.screen_command_result(
                "app", claimed["command_id"], {"outcome": "DONE"},
                instance_id="inst-1")
    def test_volume_brightness_bad_args_rejected(self):
        cases = [
            # Unknown keys / non-object args.
            ("screen_volume", {"op": "get", "level": 3}),
            ("screen_brightness", {"op": "get", "steps": 1}),
            ("screen_volume", ["op", "get"]),
            ("screen_brightness", "set"),
            ("screen_volume", 40),
            # bool is an int subclass in Python: must still reject.
            ("screen_volume", {"op": "set", "percent": True}),
            ("screen_volume", {"op": "up", "steps": False}),
            ("screen_brightness", {"op": "set", "percent": False}),
            ("screen_brightness", {"op": "up", "delta_percent": True}),
            # String / float numbers are not ints.
            ("screen_volume", {"op": "set", "percent": "40"}),
            ("screen_volume", {"op": "up", "steps": 1.5}),
            ("screen_brightness", {"op": "set", "percent": 40.0}),
            ("screen_brightness", {"op": "down",
                                   "delta_percent": "10"}),
            # Out of range.
            ("screen_volume", {"op": "set", "percent": -1}),
            ("screen_volume", {"op": "set", "percent": 101}),
            ("screen_volume", {"op": "up", "steps": 0}),
            ("screen_volume", {"op": "down", "steps": 21}),
            ("screen_brightness", {"op": "set", "percent": -1}),
            ("screen_brightness", {"op": "set", "percent": 101}),
            ("screen_brightness", {"op": "up", "delta_percent": 0}),
            ("screen_brightness", {"op": "down",
                                   "delta_percent": 101}),
            # Illegal op / stream (including non-string values).
            ("screen_volume", {"op": "toggle"}),
            ("screen_volume", {"op": 123}),
            ("screen_volume", {"op": "get", "stream": "speaker"}),
            ("screen_volume", {"op": "get", "stream": 123}),
            ("screen_brightness", {"op": "mute"}),
            ("screen_brightness", {"op": "auto"}),
            # set requires percent on both actions.
            ("screen_volume", {"op": "set"}),
            ("screen_volume", {"op": "set", "stream": "music"}),
            ("screen_brightness", {"op": "set"}),
            ("screen_brightness", {"op": "set", "delta_percent": 10}),
        ]
        for action, args in cases:
            with self.assertRaises(pf.PlatformError,
                                   msg=f"{action} {args}"):
                self.store.screen_command_create(
                    "muse", action, args, wait_seconds=0)
    def test_device_toggles2_allowed_and_normalized(self):
        cases = [
            ("screen_location", {"state": "on", "confirm": True},
             {"state": "on", "confirm": True}),
            ("screen_location", {}, {"state": "status",
                                     "confirm": False}),
            ("screen_hotspot", {"state": " OFF "},
             {"state": "off", "confirm": False}),
            ("screen_nfc", {"state": "on"}, {"state": "on"}),
            ("screen_auto_rotate", {}, {"state": "status"}),
            ("screen_screen_timeout", {"op": "set", "seconds": 5},
             {"op": "set", "seconds": 5}),
            ("screen_screen_timeout", {"op": "set", "seconds": 7200},
             {"op": "set", "seconds": 7200}),
            ("screen_screen_timeout", {}, {"op": "get"}),
            ("screen_font_scale", {"op": "set", "scale": 1.15},
             {"op": "set", "scale": 1.15}),
            ("screen_font_scale", {"op": "set", "scale": 2},
             {"op": "set", "scale": 2}),
            ("screen_font_scale", {"op": "get"}, {"op": "get"}),
        ]
        for action, args, want_args in cases:
            r = self.store.screen_command_create(
                "muse", action, args, wait_seconds=0)
            self.assertEqual(r["state"], "queued", f"{action} {args}")
            claimed = self.store.screen_command_claim(
                "app", instance_id="inst-1")["command"]
            self.assertEqual(claimed["action"], action)
            self.assertEqual(claimed["args"], want_args,
                             f"{action} {args}")
            self.store.screen_command_result(
                "app", claimed["command_id"], {"outcome": "DONE"},
                instance_id="inst-1")
        # Coordinator-only, same as every other screen action.
        for action in ("screen_location", "screen_hotspot",
                       "screen_nfc", "screen_auto_rotate",
                       "screen_screen_timeout", "screen_font_scale"):
            with self.assertRaises(pf.PlatformError, msg=action):
                self.store.screen_command_create(
                    "muse1", action, {}, wait_seconds=0)
    def test_device_toggles2_bad_args_rejected(self):
        cases = [
            ("screen_location", {"state": "toggle"}),
            ("screen_location", {"state": "on", "confirm": "yes"}),
            ("screen_location", {"state": "on", "confirm": 1}),
            ("screen_hotspot", {"state": "on", "mode": "x"}),
            ("screen_nfc", {"state": "on", "confirm": True}),
            ("screen_auto_rotate", {"state": "flip"}),
            ("screen_location", ["state", "on"]),
            ("screen_screen_timeout", {"op": "toggle", "seconds": 60}),
            ("screen_screen_timeout", {"op": "set"}),
            ("screen_screen_timeout", {"op": "set", "seconds": 0}),
            ("screen_screen_timeout",
             {"op": "set", "seconds": 86401}),
            ("screen_screen_timeout",
             {"op": "set", "seconds": True}),
            ("screen_screen_timeout",
             {"op": "set", "seconds": "60"}),
            ("screen_screen_timeout",
             {"op": "set", "seconds": 60.0}),
            ("screen_screen_timeout", {"op": "get", "seconds": 60}),
            ("screen_screen_timeout",
             {"op": "set", "seconds": 60, "extra": 1}),
            ("screen_font_scale", {"op": "set"}),
            ("screen_font_scale", {"op": "set", "scale": 0.4}),
            ("screen_font_scale", {"op": "set", "scale": 2.1}),
            ("screen_font_scale", {"op": "set", "scale": True}),
            ("screen_font_scale", {"op": "set", "scale": "1.15"}),
            ("screen_font_scale",
             {"op": "set", "scale": float("nan")}),
            ("screen_font_scale",
             {"op": "set", "scale": float("inf")}),
            ("screen_font_scale", {"op": "get", "scale": 1.0}),
            ("screen_font_scale", {"op": "auto", "scale": 1.0}),
            ("screen_location", {"state": 1, "confirm": True}),
            ("screen_nfc", {"state": True}),
            ("screen_auto_rotate", {"state": None}),
            ("screen_screen_timeout", {"op": 1, "seconds": 60}),
            ("screen_font_scale", {"op": None, "scale": 1.0}),
        ]
        for action, args in cases:
            with self.assertRaises(pf.PlatformError,
                                   msg=f"{action} {args}"):
                self.store.screen_command_create(
                    "muse", action, args, wait_seconds=0)

    def test_gesture_key_actions_allowed_and_normalized(self):
        cases = [
            ("screen_multi_swipe",
             {"strokes": [[100, 100, 100, 500], [300, 100, 300, 500]]},
             {"strokes": [[100, 100, 100, 500], [300, 100, 300, 500]],
              "duration_ms": 300}),
            # Durations clamp, they do not reject.
            ("screen_multi_swipe",
             {"strokes": [[0, 0, 1, 1]] * 10, "duration_ms": 99999},
             {"strokes": [[0, 0, 1, 1]] * 10, "duration_ms": 3000}),
            ("screen_gesture",
             {"op": " Long_Press ", "x": 100, "y": 200,
              "duration_ms": 10},
             {"op": "long_press", "x": 100, "y": 200,
              "duration_ms": 400}),
            ("screen_gesture",
             {"op": "double_tap", "x": 100.5, "y": 200},
             {"op": "double_tap", "x": 100.5, "y": 200,
              "duration_ms": 120}),
            ("screen_gesture",
             {"op": "drag", "x": 100, "y": 200, "x2": 500,
              "y2": 900, "duration_ms": 99999},
             {"op": "drag", "x": 100, "y": 200, "x2": 500,
              "y2": 900, "duration_ms": 5000}),
            ("screen_gesture",
             {"op": "pinch", "x": 540, "y": 1200, "scale": 2},
             {"op": "pinch", "x": 540, "y": 1200,
              "duration_ms": 500, "scale": 2, "span_px": 200}),
            ("screen_gesture",
             {"op": "pinch", "x": 540, "y": 1200, "scale": 0.5,
              "span_px": 300, "duration_ms": 1},
             {"op": "pinch", "x": 540, "y": 1200,
              "duration_ms": 100, "scale": 0.5, "span_px": 300}),
        ] + [("screen_key", {"op": op}, {"op": op}) for op in
             ("enter", "backspace", "tab", "delete", "space")]
        for action, args, want in cases:
            r = self.store.screen_command_create(
                "muse", action, args, wait_seconds=0)
            self.assertEqual(r["state"], "queued", f"{action} {args}")
            claimed = self.store.screen_command_claim(
                "app", instance_id="inst-1")["command"]
            self.assertEqual(claimed["action"], action)
            self.assertEqual(claimed["args"], want, f"{action} {args}")
            self.store.screen_command_result(
                "app", claimed["command_id"], {"outcome": "DONE"},
                instance_id="inst-1")
        # Coordinator-only, same as every other screen action.
        for action in ("screen_multi_swipe", "screen_gesture",
                       "screen_key"):
            with self.assertRaises(pf.PlatformError):
                self.store.screen_command_create(
                    "muse1", action, {}, wait_seconds=0)
    def test_gesture_key_bad_args_rejected(self):
        nan, inf = float("nan"), float("inf")
        cases = [
            ("screen_multi_swipe", {}),
            ("screen_multi_swipe", {"strokes": [[0, 0, 1, 1]]}),
            ("screen_multi_swipe", {"strokes": [[0, 0, 1, 1]] * 11}),
            ("screen_multi_swipe",
             {"strokes": [[0, 0, 1], [0, 0, 1, 1]]}),
            ("screen_multi_swipe",
             {"strokes": [[0, 0, 1, nan], [0, 0, 1, 1]]}),
            ("screen_multi_swipe",
             {"strokes": [[0, 0, 1, inf], [0, 0, 1, 1]]}),
            ("screen_multi_swipe",
             {"strokes": [[-1, 0, 1, 1], [0, 0, 1, 1]]}),
            ("screen_multi_swipe",
             {"strokes": [[0, 0, 10001, 1], [0, 0, 1, 1]]}),
            ("screen_multi_swipe",
             {"strokes": [["0", 0, 1, 1], [0, 0, 1, 1]]}),
            ("screen_multi_swipe",
             {"strokes": [[True, 0, 1, 1], [0, 0, 1, 1]]}),
            ("screen_multi_swipe",
             {"strokes": [[0, 0, 1, 1]] * 2, "duration_ms": "300"}),
            ("screen_multi_swipe",
             {"strokes": [[0, 0, 1, 1]] * 2, "evil": 1}),
            ("screen_gesture", {"op": "tap", "x": 1, "y": 1}),
            ("screen_gesture", {"op": 123, "x": 1, "y": 1}),
            ("screen_gesture", {"op": "long_press", "y": 1}),
            ("screen_gesture",
             {"op": "long_press", "x": nan, "y": 1}),
            ("screen_gesture",
             {"op": "long_press", "x": -1, "y": 1}),
            ("screen_gesture",
             {"op": "long_press", "x": "100", "y": 1}),
            ("screen_gesture",
             {"op": "long_press", "x": True, "y": 1}),
            ("screen_gesture",
             {"op": "long_press", "x": 1, "y": 1, "x2": 2}),
            ("screen_gesture",
             {"op": "long_press", "x": 1, "y": 1,
              "duration_ms": 600.0}),
            ("screen_gesture", {"op": "drag", "x": 1, "y": 1}),
            ("screen_gesture",
             {"op": "drag", "x": 1, "y": 1, "x2": 1, "y2": 1}),
            ("screen_gesture", {"op": "pinch", "x": 1, "y": 1}),
            ("screen_gesture",
             {"op": "pinch", "x": 1, "y": 1, "scale": 1}),
            ("screen_gesture",
             {"op": "pinch", "x": 1, "y": 1, "scale": 0.05}),
            ("screen_gesture",
             {"op": "pinch", "x": 1, "y": 1, "scale": inf}),
            ("screen_gesture",
             {"op": "pinch", "x": 1, "y": 1, "scale": 2,
              "span_px": 10}),
            ("screen_gesture", "long_press"),
            ("screen_key", {}),
            ("screen_key", {"op": "escape"}),
            ("screen_key", {"op": 13}),
            ("screen_key", {"op": "enter", "text": "x"}),
        ]
        for action, args in cases:
            with self.assertRaises(pf.PlatformError,
                                   msg=f"{action} {args}"):
                self.store.screen_command_create(
                    "muse", action, args, wait_seconds=0)
    def test_media_keep_awake_allowed(self):
        cases = [
            ("screen_media", {}, {"op": "status"}),
            ("screen_media", {"op": "status"}, {"op": "status"}),
            ("screen_media", {"op": " Play "}, {"op": "play"}),
            ("screen_media", {"op": "play_pause"},
             {"op": "play_pause"}),
            ("screen_media", {"op": "next"}, {"op": "next"}),
            ("screen_media", {"op": "previous"},
             {"op": "previous"}),
            ("screen_media", {"op": "fast_forward"},
             {"op": "fast_forward"}),
            ("screen_media", {"op": "rewind"}, {"op": "rewind"}),
            ("screen_media", {"op": "stop"}, {"op": "stop"}),
            ("screen_media", {"op": "pause"}, {"op": "pause"}),
            ("screen_keep_awake", {}, {"op": "status"}),
            ("screen_keep_awake", {"op": "on"},
             {"op": "on", "minutes": 30}),
            ("screen_keep_awake", {"op": "on", "minutes": 1},
             {"op": "on", "minutes": 1}),
            ("screen_keep_awake", {"op": "on", "minutes": 240},
             {"op": "on", "minutes": 240}),
            ("screen_keep_awake", {"op": "on", "minutes": 15},
             {"op": "on", "minutes": 15}),
            ("screen_keep_awake", {"op": "off"}, {"op": "off"}),
        ]
        for action, args, want in cases:
            self.store.screen_command_create(
                "muse", action, args, wait_seconds=0)
            claimed = self.store.screen_command_claim(
                "app", instance_id="inst-1")["command"]
            self.assertEqual(claimed["action"], action)
            self.assertEqual(claimed["args"], want,
                             f"{action} {args}")
            self.store.screen_command_result(
                "app", claimed["command_id"], {"outcome": "DONE"},
                instance_id="inst-1")
        # Coordinator-only, same as every other screen action.
        for action in ("screen_media", "screen_keep_awake"):
            with self.assertRaises(pf.PlatformError):
                self.store.screen_command_create(
                    "muse1", action, {}, wait_seconds=0)
    def test_media_keep_awake_bad_args_rejected(self):
        cases = [
            # Unknown op / unknown key / non-object / non-string.
            ("screen_media", {"op": "toggle"}),
            ("screen_media", {"op": "volume_up"}),
            ("screen_media", {"op": "play", "track": "x"}),
            ("screen_media", {"state": "on"}),
            ("screen_media", ["op", "play"]),
            ("screen_media", "play"),
            ("screen_media", {"op": 123}),
            ("screen_media", {"op": None}),
            ("screen_keep_awake", {"op": "toggle"}),
            ("screen_keep_awake", {"op": "on", "screen": True}),
            ("screen_keep_awake", ["op", "on"]),
            ("screen_keep_awake", {"op": 1}),
            # minutes: only with op=on, int 1..240, never clamped.
            ("screen_keep_awake", {"op": "on", "minutes": 0}),
            ("screen_keep_awake", {"op": "on", "minutes": 241}),
            ("screen_keep_awake", {"op": "on", "minutes": -5}),
            ("screen_keep_awake", {"op": "on", "minutes": True}),
            ("screen_keep_awake", {"op": "on", "minutes": "30"}),
            ("screen_keep_awake", {"op": "on", "minutes": 30.0}),
            ("screen_keep_awake", {"op": "off", "minutes": 30}),
            ("screen_keep_awake",
             {"op": "status", "minutes": 30}),
            ("screen_keep_awake", {"minutes": 30}),
        ]
        for action, args in cases:
            with self.assertRaises(pf.PlatformError,
                                   msg=f"{action} {args}"):
                self.store.screen_command_create(
                    "muse", action, args, wait_seconds=0)
    def test_notification_actions_allowed_and_normalized(self):
        cases = [
            ("screen_notification_list", {}, {}),
            ("screen_notification_list", {"limit": 100},
             {"limit": 100}),
            ("screen_notification_action",
             {"op": " Click ", "key": " 0|com.a|1|null|1000 ",
              "confirm": True},
             {"op": "click", "confirm": True,
              "key": "0|com.a|1|null|1000"}),
            ("screen_notification_action",
             {"op": "dismiss", "key": "k1"},
             {"op": "dismiss", "confirm": False, "key": "k1"}),
            ("screen_notification_action",
             {"op": "dismiss_all", "confirm": True},
             {"op": "dismiss_all", "confirm": True}),
        ]
        for action, args, want in cases:
            r = self.store.screen_command_create(
                "muse", action, args, wait_seconds=0)
            self.assertEqual(r["state"], "queued", f"{action} {args}")
            claimed = self.store.screen_command_claim(
                "app", instance_id="inst-1")["command"]
            self.assertEqual(claimed["action"], action)
            self.assertEqual(claimed["args"], want,
                             f"{action} {args}")
            self.store.screen_command_result(
                "app", claimed["command_id"], {"outcome": "DONE"},
                instance_id="inst-1")
        # Coordinator-only, same as every other screen action.
        for action in ("screen_notification_list",
                       "screen_notification_action"):
            with self.assertRaises(pf.PlatformError):
                self.store.screen_command_create(
                    "muse1", action, {}, wait_seconds=0)

    def test_notification_bad_args_rejected(self):
        cases = [
            ("screen_notification_list", {"limit": 0}),
            ("screen_notification_list", {"limit": 101}),
            ("screen_notification_list", {"limit": True}),
            ("screen_notification_list", {"limit": "10"}),
            ("screen_notification_list", {"package": "com.a"}),
            ("screen_notification_list", ["limit"]),
            ("screen_notification_action", {}),
            ("screen_notification_action", {"op": "clear"}),
            ("screen_notification_action", {"op": 123}),
            # click/dismiss need a bounded, control-free key.
            ("screen_notification_action",
             {"op": "click", "confirm": True}),
            ("screen_notification_action",
             {"op": "click", "key": "  ", "confirm": True}),
            ("screen_notification_action",
             {"op": "dismiss", "key": "a\nb"}),
            ("screen_notification_action",
             {"op": "dismiss", "key": "x" * 513}),
            ("screen_notification_action",
             {"op": "dismiss", "key": 123}),
            # dismiss_all must not carry a key.
            ("screen_notification_action",
             {"op": "dismiss_all", "key": "k1", "confirm": True}),
            # click/dismiss_all need confirm=true, as a bool.
            ("screen_notification_action",
             {"op": "click", "key": "k1"}),
            ("screen_notification_action",
             {"op": "click", "key": "k1", "confirm": False}),
            ("screen_notification_action",
             {"op": "dismiss_all"}),
            ("screen_notification_action",
             {"op": "dismiss_all", "confirm": "yes"}),
            ("screen_notification_action",
             {"op": "dismiss", "key": "k1", "confirm": 1}),
            ("screen_notification_action",
             {"op": "dismiss", "key": "k1", "extra": 1}),
            ("screen_notification_action", "dismiss"),
        ]
        for action, args in cases:
            with self.assertRaises(pf.PlatformError,
                                   msg=f"{action} {args}"):
                self.store.screen_command_create(
                    "muse", action, args, wait_seconds=0)
    def test_global_app_actions_allowed_and_sanitized(self):
        cases = [
            ("screen_global", {"name": "power_menu"},
             {"name": "power_menu"}),
            ("screen_global", {"name": " Split_Screen "},
             {"name": "split_screen"}),
            ("screen_global", {"name": "take_screenshot"},
             {"name": "take_screenshot"}),
            ("screen_global", {"name": "accessibility_button"},
             {"name": "accessibility_button"}),
            # Pre-existing global names/prefixes still pass.
            ("screen_global", {"name": "back"}, {"name": "back"}),
            ("screen_global", {"name": "launch:com.termux"},
             {"name": "launch:com.termux"}),
            ("screen_global", {"name": "tap:10,20"},
             {"name": "tap:10,20"}),
            ("screen_app_info", {"package": "com.termux"},
             {"package": "com.termux"}),
            ("screen_app_open_settings", {"package": "com.termux"},
             {"package": "com.termux"}),
            ("screen_app_clear_cache",
             {"package": "com.termux", "confirm": True},
             {"package": "com.termux", "confirm": True,
              "mode": "cache"}),
            ("screen_app_clear_cache",
             {"package": "com.termux", "confirm": True,
              "mode": "storage"},
             {"package": "com.termux", "confirm": True,
              "mode": "data"}),
            # No confirm is queued as confirm=false; the device
            # gate refuses it (REJECTED_CONFIRMATION_REQUIRED).
            ("screen_app_clear_cache", {"package": "com.termux"},
             {"package": "com.termux", "confirm": False,
              "mode": "cache"}),
        ]
        for action, args, want in cases:
            self.store.screen_command_create(
                "muse", action, args, wait_seconds=0)
            claimed = self.store.screen_command_claim(
                "app", instance_id="inst-1")["command"]
            self.assertEqual(claimed["action"], action)
            self.assertEqual(claimed["args"], want, f"{action} {args}")
            self.store.screen_command_result(
                "app", claimed["command_id"], {"outcome": "DONE"},
                instance_id="inst-1")
        # Coordinator-only, same as every other screen action.
        for action in ("screen_app_info", "screen_app_clear_cache",
                       "screen_app_open_settings"):
            with self.assertRaises(pf.PlatformError):
                self.store.screen_command_create(
                    "muse1", action, {"package": "com.termux"},
                    wait_seconds=0)
    def test_global_app_bad_args_rejected(self):
        cases = [
            ("screen_global", {"name": "power"}),
            ("screen_global", {"name": "screenshot"}),
            ("screen_global", {"name": "rm_rf"}),
            ("screen_global", {"name": ""}),
            ("screen_global", {}),
            ("screen_global", {"name": "launch:"}),
            ("screen_global", {"name": 123}),
            ("screen_app_info", {"package": "termux"}),
            ("screen_app_info", {}),
            ("screen_app_open_settings",
             {"package": "com.termux;rm -rf"}),
            ("screen_app_clear_cache", {"package": "termux",
                                        "confirm": True}),
            ("screen_app_clear_cache", {"package": "com.termux",
                                        "confirm": "yes"}),
            ("screen_app_clear_cache", {"package": "com.termux",
                                        "confirm": 1}),
            ("screen_app_clear_cache", {"package": "com.termux",
                                        "confirm": True,
                                        "mode": "everything"}),
            # Unknown keys rejected server-side for all three
            # app-detail actions, never silently dropped.
            ("screen_app_info", {"package": "com.termux",
                                 "junk": 1}),
            ("screen_app_open_settings", {"package": "com.termux",
                                          "junk": 1}),
            ("screen_app_clear_cache", {"package": "com.termux",
                                        "confirm": True,
                                        "junk": 1}),
        ]
        for action, args in cases:
            with self.assertRaises(pf.PlatformError,
                                   msg=f"{action} {args}"):
                self.store.screen_command_create(
                    "muse", action, args, wait_seconds=0)
        # None of the rejected commands was queued.
        self.assertIsNone(self.store.screen_command_claim(
            "app", instance_id="inst-1")["command"])

    def test_strict_sweep_bad_args_rejected(self):
        cases = [
            ("screen_status", {"junk": 1}), ("screen_status", []),
            ("screen_observe", {"junk": 1}),
            ("screen_stop", {"junk": 1}), ("screen_reset", "x"),
            ("screen_device_status", {"junk": 1}),
            ("screen_set_target", {"package": 123}),
            ("screen_set_target", {"package": "not a pkg"}),
            ("screen_set_target", {"package": "com.x", "junk": 1}),
            ("screen_click", {}), ("screen_click", {"element": "1"}),
            ("screen_click", {"element": 1.9}),
            ("screen_click", {"element": True}),
            ("screen_click", {"element": 0}),
            ("screen_click", {"element": 501}),
            ("screen_swipe", {"element": 1, "direction": "diagonal"}),
            ("screen_swipe", {"element": 1, "direction": 1}),
            ("screen_input", {"element": 1}),
            ("screen_input", {"element": 1, "text": 5}),
            ("screen_input", {"element": 1, "text": "x" * 4001}),
            ("screen_ocr_locate", {}),
            ("screen_ocr_locate", {"text": "a", "query": "b"}),
            ("screen_ocr_locate", {"text": "a", "exact": "true"}),
            ("screen_clipboard_get", {"junk": 1}),
            ("screen_clipboard_set", {}),
            ("screen_clipboard_set", {"text": 5}),
            ("screen_file_list", {"path": "", "limit": "5"}),
            ("screen_file_read", {"path": "a", "offset": -1}),
            ("screen_file_write", {"path": "a"}),
            ("screen_file_write", {"path": "a", "content_base64": "eA==",
                                   "confirm": "true"}),
            ("screen_file_delete", {"path": "a", "recursive": "true"}),
            ("screen_file_move", {"path": "a"}),
            ("screen_file_share", {"path": "a", "junk": 1}),
            ("screen_file_mkdir", {"root": "etc", "path": "d"}),
            ("screen_app_kill_background",
             {"package": "com.x", "junk": 1}),
            ("screen_app_uninstall", {"package": True}),
            ("screen_wifi", {"state": True}),
            ("screen_bluetooth", {"state": "on", "junk": 1}),
            ("screen_airplane_mode", []),
            ("screen_dnd", {"state": "on", "mode": 1}),
            ("screen_torch", {"state": True}),
            ("screen_dialog", {"op": True}),
            ("screen_vibrate", {"duration_ms": 100, "junk": 1}),
            ("screen_app_list", {"limit": 10, "junk": 1}),
            ("screen_screenshot", {"max_dimension": 720, "junk": 1}),
            ("screen_record_start", {"fps": 15, "evil": "x"}),
            ("screen_record_stop", {"junk": 1}),
            ("screen_capture_status", {"junk": 1}),
            ("screen_capture_release", {"junk": 1}),
            ("screen_volume", {"op": True}),
            ("screen_volume", {"stream": 1}),
            ("screen_brightness", []),
            ("screen_media", []), ("screen_keep_awake", ""),
            ("screen_global", []),
            ("screen_app_info", []),
            ("wake_front", {"junk": 1}),
            ("screen_rotate", {"direction": "diagonal"}),
            ("screen_rotate", {"direction": 1}),
            ("screen_lock", {"junk": 1}),
            ("screen_wake", []),
        ]
        for action, args in cases:
            with self.assertRaises(pf.PlatformError,
                                   msg=f"{action} {args!r}"):
                self.store.screen_command_create(
                    "muse", action, args, wait_seconds=0)
        self.assertIsNone(self.store.screen_command_claim(
            "app", instance_id="inst-1")["command"])
    def test_strict_sweep_valid_args_normalized(self):
        cases = [
            ("screen_set_target", {"package": " com.termux "},
             {"package": "com.termux"}),
            ("screen_click", {"element": 3}, {"element": 3}),
            ("screen_swipe", {"element": 3},
             {"element": 3, "direction": "up"}),
            ("screen_ocr_locate", {"query": " 设置 ", "exact": True},
             {"text": "设置", "exact": True}),
            ("screen_clipboard_set", {"text": ""}, {"text": ""}),
            ("screen_file_list", {}, {"root": "app", "path": ""}),
            ("screen_file_read", {"path": "a.txt", "offset": 0,
                                  "limit": 10},
             {"root": "app", "path": "a.txt", "offset": 0,
              "limit": 10}),
        ]
        for action, args, want in cases:
            self.store.screen_command_create(
                "muse", action, args, wait_seconds=0)
            claimed = self.store.screen_command_claim(
                "app", instance_id="inst-1")["command"]
            self.assertEqual(claimed["args"], want, action)
            self.store.screen_command_result(
                "app", claimed["command_id"], {"outcome": "DONE"},
                instance_id="inst-1")

    def test_no_server_side_raw_arm_action(self):
        # Raw-control arm is App-internal human-only (diagnostics
        # page always-on switch, emergency stop clears). The server
        # must offer no action -- direct or via screen_global --
        # that arms raw control on the device.
        for action, args in [
                ("screen_arm", {}),
                ("screen_raw_arm", {}),
                ("screen_arm_raw_control", {}),
                ("screen_global", {"name": "arm"}),
                ("screen_global", {"name": "raw_arm"}),
                ("screen_global", {"name": "arm:1"}),
                ("screen_global", {"name": "arm_raw_control"})]:
            with self.assertRaises(pf.PlatformError,
                                   msg=f"{action} {args}"):
                self.store.screen_command_create(
                    "muse", action, args, wait_seconds=0)
        # None of the rejected arm attempts was queued.
        self.assertIsNone(self.store.screen_command_claim(
            "app", instance_id="inst-1")["command"])
        # Emergency stop stays dispatchable by the coordinator;
        # clearing the arm happens inside the App.
        r = self.store.screen_command_create(
            "muse", "screen_stop", {}, wait_seconds=0)
        self.assertEqual(r["state"], "queued")

    def test_input_system_allowed_and_normalized(self):
        cases = [
            ("screen_input", {"element": 3, "text": "hi"},
             {"element": 3, "text": "hi", "mode": "set",
              "confirm": False}),
            ("screen_input",
             {"element": 3, "text": "!", "mode": " Append "},
             {"element": 3, "text": "!", "mode": "append",
              "confirm": False}),
            ("screen_input",
             {"element": 3, "text": "x", "mode": "insert"},
             {"element": 3, "text": "x",
              "mode": "insert_at_cursor", "confirm": False}),
            # Clear without confirm queues as confirm=false; the
            # device gate refuses it.
            ("screen_input", {"element": 3, "mode": "clear"},
             {"element": 3, "mode": "clear", "confirm": False}),
            ("screen_input",
             {"element": 3, "mode": "clear", "confirm": True},
             {"element": 3, "mode": "clear", "confirm": True}),
            ("screen_text_action", {"op": " Paste "},
             {"op": "paste"}),
            ("screen_text_action", {"op": "select_all"},
             {"op": "select_all"}),
            ("screen_ime", {}, {"op": "status"}),
            ("screen_ime", {"op": "hide"}, {"op": "hide"}),
        ] + [("screen_key", {"op": op}, {"op": op}) for op in
             ("cursor_left", "cursor_right", "line_home",
              "line_end", "select_all", "paste", "copy", "cut",
              "dpad_up", "dpad_down", "dpad_left", "dpad_right",
              "dpad_center")]
        for action, args, want in cases:
            self.store.screen_command_create(
                "muse", action, args, wait_seconds=0)
            claimed = self.store.screen_command_claim(
                "app", instance_id="inst-1")["command"]
            self.assertEqual(claimed["action"], action)
            self.assertEqual(claimed["args"], want,
                             f"{action} {args}")
            self.store.screen_command_result(
                "app", claimed["command_id"], {"outcome": "DONE"},
                instance_id="inst-1")
        for action in ("screen_input", "screen_text_action",
                       "screen_ime"):
            with self.assertRaises(pf.PlatformError, msg=action):
                self.store.screen_command_create(
                    "muse1", action, {}, wait_seconds=0)
    def test_input_system_bad_args_rejected(self):
        cases = [
            ("screen_input", {}),
            ("screen_input", {"element": 0, "text": "x"}),
            ("screen_input", {"element": True, "text": "x"}),
            ("screen_input", {"element": "3", "text": "x"}),
            ("screen_input", {"element": 3.0, "text": "x"}),
            ("screen_input", {"element": 3}),
            ("screen_input", {"element": 3, "text": ""}),
            ("screen_input", {"element": 3, "text": 123}),
            ("screen_input",
             {"element": 3, "text": "x", "mode": "replace"}),
            ("screen_input",
             {"element": 3, "text": "x", "mode": 1}),
            ("screen_input",
             {"element": 3, "text": "x", "confirm": "yes"}),
            ("screen_input",
             {"element": 3, "text": "x", "evil": 1}),
            ("screen_input",
             {"element": 3, "mode": "clear", "text": "x",
              "confirm": True}),
            ("screen_input",
             {"element": 3, "text": "x" * 4001}),
            ("screen_input", {"element": 3, "text": "a\x00b"}),
            ("screen_input", ["element", 3]),
            ("screen_text_action", {}),
            ("screen_text_action", {"op": "delete"}),
            ("screen_text_action", {"op": "copy", "text": "x"}),
            ("screen_ime", {"op": "toggle"}),
            ("screen_ime", {"op": 1}),
            ("screen_ime", {"op": "show", "package": "com.a"}),
            ("screen_key", {"op": "volume_up"}),
            ("screen_key", {"op": "escape"}),
        ]
        for action, args in cases:
            with self.assertRaises(pf.PlatformError,
                                   msg=f"{action} {args}"):
                self.store.screen_command_create(
                    "muse", action, args, wait_seconds=0)
        self.assertIsNone(self.store.screen_command_claim(
            "app", instance_id="inst-1")["command"])
    def test_global_input_names_whitelisted(self):
        for name in ("accessibility_shortcut",
                     "accessibility_button_chooser",
                     "button_chooser", "accessibility_all_apps",
                     "all_apps", "dpad_up", "dpad_center",
                     "back", "home"):
            self.store.screen_command_create(
                "muse", "screen_global", {"name": name},
                wait_seconds=0)
            claimed = self.store.screen_command_claim(
                "app", instance_id="inst-1")["command"]
            self.assertEqual(claimed["args"], {"name": name})
            self.store.screen_command_result(
                "app", claimed["command_id"], {"outcome": "DONE"},
                instance_id="inst-1")
        for name in ("volume_up", "power", "dpad", "shortcut"):
            with self.assertRaises(pf.PlatformError, msg=name):
                self.store.screen_command_create(
                    "muse", "screen_global", {"name": name},
                    wait_seconds=0)
    def test_max_rounds_restored_to_three(self):
        # Review 43e05589/2a27f5c0: P0 branch must not carry the
        # MAX_ROUNDS 3->10 governance change; default stays 3.
        self.assertEqual(pf.MAX_ROUNDS, 3)

if __name__ == "__main__": unittest.main()
