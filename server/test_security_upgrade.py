"""安全升级：令牌过期/轮换、设备指纹绑定、删频道二次确认。"""

import os
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from platform import MCPService, Store, PlatformError  # noqa: E402


class SecurityUpgradeTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = Store(os.path.join(self.tmp.name, "v5.db"))
        self.token = "v5_" + "a" * 43
        self.store.create_agent("seat1", "Seat 1", self.token, ["agent"], [])

    def tearDown(self):
        self.tmp.cleanup()

    def test_new_token_has_expiry_and_binds_device(self):
        agent = self.store.authenticate(
            self.token, device_fingerprint="fp-a")
        self.assertGreater(agent["token_expires_at"], time.time())
        self.assertFalse(agent["token_rotation_due"])
        with self.assertRaises(PlatformError) as ctx:
            self.store.authenticate(self.token, device_fingerprint="fp-b")
        self.assertEqual(ctx.exception.code, "token_device_mismatch")
        self.store.authenticate(self.token, device_fingerprint="fp-a")

    def test_expired_token_rejected_and_rotation_resets(self):
        agent = self.store.authenticate(self.token)
        rotated = self.store.rotate_my_token("seat1", agent["token_id"])
        self.assertGreater(rotated["expires_at"], time.time())
        with self.assertRaises(PlatformError):
            self.store.authenticate(self.token)
        self.store.authenticate(rotated["token"])
        self.store._conn.execute(
            "UPDATE agent_tokens SET expires_at=? WHERE token_id=?",
            (time.time() - 1, rotated["token_id"]))
        self.store._conn.commit()
        with self.assertRaises(PlatformError) as ctx:
            self.store.authenticate(rotated["token"])
        self.assertEqual(ctx.exception.code, "token_expired")

    def test_delete_channel_requires_second_confirmation(self):
        svc = MCPService(self.store)
        agent = self.store.authenticate(self.token)
        created = svc._dispatch(agent, "agent_channel_create",
                                {"name": "待删频道"})
        channel_id = created["id"]
        with self.assertRaises(PlatformError) as ctx:
            svc._dispatch(agent, "agent_channel_delete",
                          {"channel_id": channel_id})
        self.assertEqual(ctx.exception.code, "confirmation_required")
        with self.assertRaises(PlatformError):
            svc._dispatch(agent, "agent_channel_delete",
                          {"channel_id": channel_id,
                           "confirm_channel_id": "other"})
        out = svc._dispatch(agent, "agent_channel_delete",
                            {"channel_id": channel_id,
                             "confirm_channel_id": channel_id})
        self.assertTrue(out["deleted"])


if __name__ == "__main__":
    unittest.main()
