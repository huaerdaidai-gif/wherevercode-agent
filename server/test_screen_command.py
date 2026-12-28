"""P0 Native Tool Bridge command queue (shade/volume/brightness and clipboard/file actions included)."""
import os, sys, tempfile, threading, time, unittest
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import platform as pf

class ScreenCommandTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = pf.Store(os.path.join(self.tmp.name, "v5.db"))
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
        for action in ("screen_clipboard_get", "screen_clipboard_set",
                       "screen_file_list", "screen_file_read",
                       "screen_file_write", "screen_file_mkdir",
                       "screen_file_delete", "screen_file_move"):
            r = self.store.screen_command_create(
                "muse", action, {"path": "a.txt"}, wait_seconds=0)
            self.assertEqual(r["state"], "queued", action)
            with self.assertRaises(pf.PlatformError):
                self.store.screen_command_create(
                    "muse1", action, {}, wait_seconds=0)
    def test_max_rounds_restored_to_three(self):
        # Review 43e05589/2a27f5c0: P0 branch must not carry the
        # MAX_ROUNDS 3->10 governance change; default stays 3.
        self.assertEqual(pf.MAX_ROUNDS, 3)

if __name__ == "__main__": unittest.main()