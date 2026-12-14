#!/usr/bin/env python3
"""Custom web-seat provisioning (2026-12-09 real-device defect).

A custom site's platform id (web-custom-<suffix>) is generated on
device and cannot pre-exist on the platform. Issuing its token must
create the Agent and join the selected channels in the same owner
call, while a hand-typed issue (no display_name) must still fail for
a missing id so a typo cannot mint a wrong identity.
"""

import os
import sys
import tempfile
import unittest
import uuid

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import platform as vp  # noqa: E402


def _token():
    return "v5_" + uuid.uuid4().hex + uuid.uuid4().hex[:11]


class WebSeatProvisionTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = vp.Store(os.path.join(self.tmp.name, "v5.db"))
        self.store.create_agent("app", "WhereverCode App", "owner-cred",
                                ["agent", "owner"], [])
        self.owner = {"id": "app", "name": "WhereverCode App",
                      "scopes": ["agent", "owner"]}
        self.service = vp.MCPService(self.store)

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()

    def test_missing_agent_without_create_flag_still_fails(self):
        with self.assertRaises(vp.PlatformError):
            self.store.create_agent_token("chatgpt-g", "App 生成", _token())
        self.assertIsNone(self.store.get_agent("chatgpt-g"))

    def test_create_if_missing_builds_seat_agent(self):
        issued = _token()
        record = self.store.create_agent_token(
            "web-custom-ab12cd34", "App 网页席位", issued,
            display_name="Chatgpt（网页版）", create_if_missing=True)
        self.assertTrue(record["agent_created"])
        agent = self.store.get_agent("web-custom-ab12cd34")
        self.assertEqual(agent["name"], "Chatgpt（网页版）")
        self.assertEqual(agent["scopes"], "agent")
        self.assertEqual(agent["tool_profile"], "")
        authed = self.store.authenticate(issued)
        self.assertEqual(authed["id"], "web-custom-ab12cd34")
        again = self.store.create_agent_token(
            "web-custom-ab12cd34", "App 网页席位", _token(),
            display_name="Chatgpt（网页版）", create_if_missing=True)
        self.assertFalse(again["agent_created"])

    def test_disabled_agent_is_not_revived(self):
        self.store.create_agent("seat-off", "Off", "cred-off",
                                ["agent"], [])
        self.store.set_agent_enabled("seat-off", False)
        with self.assertRaises(vp.PlatformError):
            self.store.create_agent_token(
                "seat-off", "App 网页席位", _token(),
                display_name="Off", create_if_missing=True)

    def test_issue_tool_creates_and_joins_channel(self):
        channel = self.store.create_channel("app", "WhereverCode App", "WhereverCode", "open")
        result = self.service._dispatch(self.owner, "issue_agent_token", {
            "agent_id": "web-custom-00ff11ee",
            "name": "App 网页席位",
            "display_name": "Chatgpt（网页版）",
            "channel_ids": [channel["id"], "missing-channel"],
        })
        self.assertTrue(result["agent_created"])
        self.assertEqual(result["joined_channel_ids"], [channel["id"]])
        self.assertEqual(len(result["channel_errors"]), 1)
        self.assertIn("web-custom-00ff11ee",
                      self.store.channel_member_ids(channel["id"]))
        authed = self.store.authenticate(result["token"])
        self.assertEqual(authed["name"], "Chatgpt（网页版）")

    def test_issue_tool_hand_typed_typo_still_fails(self):
        with self.assertRaises(vp.PlatformError):
            self.service._dispatch(self.owner, "issue_agent_token", {
                "agent_id": "chatgpt-g", "name": "App 生成"})
        self.assertIsNone(self.store.get_agent("chatgpt-g"))

    def test_full_profile_can_claim_doorbell(self):
        names = vp._worker_tool_names({"id": "web-custom-x",
                                       "tool_profile": ""})
        for tool in ("agent_channel_join", "agent_channel_claim",
                     "agent_channel_claim_renew",
                     "agent_channel_claim_release",
                     "agent_channel_seat_register",
                     "agent_channel_seat_heartbeat",
                     "agent_channel_seat_unregister"):
            self.assertIn(tool, names)


if __name__ == "__main__":
    unittest.main()
