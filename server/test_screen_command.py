1: """P0 Native Tool Bridge command queue (incl. shade/volume/brightness)."""
2: import os, sys, tempfile, threading, time, unittest
3: sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
4: import platform as pf
5: 
6: class ScreenCommandTest(unittest.TestCase):
7:     def setUp(self):
8:         self.tmp = tempfile.TemporaryDirectory()
9:         self.store = pf.Store(os.path.join(self.tmp.name, "v5.db"))
10:     def tearDown(self): self.tmp.cleanup()
11:     def test_roundtrip(self):
12:         out = {}
13:         def create():
14:             out.update(self.store.screen_command_create(
15:                 "muse", "screen_observe", {}, wait_seconds=10))
16:         t = threading.Thread(target=create); t.start()
17:         time.sleep(0.3)
18:         claimed = self.store.screen_command_claim("app", "inst-1")["command"]
19:         self.assertEqual(claimed["action"], "screen_observe")
20:         self.store.screen_command_result(
21:             "app", claimed["command_id"], {"elements": 3}, instance_id="inst-1")
22:         t.join(5)
23:         self.assertEqual(out["state"], "done")
24:         self.assertEqual(out["result"], {"elements": 3})
25:     def test_only_app_claims(self):
26:         with self.assertRaises(pf.PlatformError):
27:             self.store.screen_command_claim("muse", "inst-1")
28:     def test_bad_action(self):
29:         with self.assertRaises(pf.PlatformError):
30:             self.store.screen_command_create("muse", "rm_rf", {})
31:     def test_idempotent(self):
32:         r1 = self.store.screen_command_create(
33:             "muse", "screen_status", {}, idempotency_key="k1",
34:             wait_seconds=0)
35:         r2 = self.store.screen_command_create(
36:             "muse", "screen_status", {}, idempotency_key="k1",
37:             wait_seconds=0)
38:         self.assertEqual(r1["command_id"], r2["command_id"])
39:         self.assertTrue(r2["deduplicated"])
40:     def test_wake_front_alias_and_claimed_by(self):
41:         r = self.store.screen_command_create(
42:             "muse", "wake_front", {}, wait_seconds=0)
43:         claimed = self.store.screen_command_claim("app", "inst-1")["command"]
44:         self.assertEqual(claimed["action"], "screen_global")
45:         self.assertEqual(claimed["args"], {"name": "wake_front"})
46:         with self.assertRaises(pf.PlatformError):
47:             self.store.screen_command_result(
48:                 "local-app", claimed["command_id"], {}, instance_id="inst-1")
49:         ok = self.store.screen_command_result(
50:             "app", claimed["command_id"], {"outcome": "DONE"}, instance_id="inst-1")
51:         self.assertEqual(ok["state"], "done")
52:     def test_dispatch_requires_coordinator(self):
53:         with self.assertRaises(pf.PlatformError):
54:             self.store.screen_command_create(
55:                 "muse1", "screen_observe", {}, wait_seconds=0)
56:     def test_project_grant_is_not_screen_authorization(self):
57:         # An active project/channel coordinator grant must not be
58:         # promoted to global screen control.
59:         self.store._conn.execute(
60:             "INSERT INTO coordinator_grants (grant_id, agent_id,"
61:             " project_id, cloud_channel_id, granted_by, created_at,"
62:             " revoked_at) VALUES ('g1','muse1','proj-1',NULL,'owner',0,NULL)")
63:         self.store._conn.commit()
64:         self.assertTrue(self.store.active_grants("muse1"))
65:         for action in ("screen_observe", "screen_click", "screen_input",
66:                        "screen_global", "screen_stop"):
67:             with self.assertRaises(pf.PlatformError):
68:                 self.store.screen_command_create(
69:                     "muse1", action, {}, wait_seconds=0)
70:         # Explicit coordinator identities still work.
71:         r = self.store.screen_command_create(
72:             "owner", "screen_status", {}, wait_seconds=0)
73:         self.assertEqual(r["state"], "queued")
74:     def test_instance_binding(self):
75:         self.store.screen_command_create(
76:             "muse", "screen_observe", {}, wait_seconds=0)
77:         c = self.store.screen_command_claim(
78:             "app", instance_id="inst-a")["command"]
79:         with self.assertRaises(pf.PlatformError):
80:             self.store.screen_command_result(
81:                 "app", c["command_id"], {}, instance_id="inst-b")
82:         ok = self.store.screen_command_result(
83:             "app", c["command_id"], {"outcome": "DONE"},
84:             instance_id="inst-a")
85:         self.assertEqual(ok["state"], "done")
86:     def test_release_requeues_claimed(self):
87:         self.store.screen_command_create(
88:             "muse", "screen_observe", {}, wait_seconds=0)
89:         c = self.store.screen_command_claim(
90:             "app", instance_id="inst-a")["command"]
91:         with self.assertRaises(pf.PlatformError):
92:             self.store.screen_command_release(
93:                 "app", c["command_id"], instance_id="inst-b")
94:         ok = self.store.screen_command_release(
95:             "app", c["command_id"], instance_id="inst-a")
96:         self.assertEqual(ok["state"], "queued")
97:         again = self.store.screen_command_claim(
98:             "app", instance_id="inst-c")["command"]
99:         self.assertEqual(again["command_id"], c["command_id"])
100:     def test_device_control_actions_allowed(self):
101:         for action, args in (
102:                 ("screen_volume", {"op": "set", "percent": 40}),
103:                 ("screen_brightness", {"op": "get"}),
104:                 ("screen_global", {"name": "quick_settings"})):
105:             r = self.store.screen_command_create(
106:                 "muse", action, args, wait_seconds=0)
107:             self.assertEqual(r["state"], "queued")
108:             claimed = self.store.screen_command_claim(
109:                 "app", instance_id="inst-1")["command"]
110:             self.assertEqual(claimed["action"], action)
111:             self.store.screen_command_result(
112:                 "app", claimed["command_id"], {"outcome": "DONE"},
113:                 instance_id="inst-1")
114: 
115:     def test_max_rounds_restored_to_three(self):
116:         # Review 43e05589/2a27f5c0: P0 branch must not carry the
117:         # MAX_ROUNDS 3->10 governance change; default stays 3.
118:         self.assertEqual(pf.MAX_ROUNDS, 3)
119: 
120: if __name__ == "__main__": unittest.main()
