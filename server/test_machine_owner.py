"""机主最高权限：owner scope 放行所有 owner/admin/coordinator/成员门。"""

import base64
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from platform import Store, PlatformError  # noqa: E402

# Webhook creation requires the master key (test-only value).
os.environ.setdefault(
    "V5_WEBHOOK_MASTER_KEY",
    base64.b64encode(b"test-master-key-0123456789abcdef").decode("ascii"))


class MachineOwnerTests(unittest.TestCase):
    CHANNEL = "chan-owner"

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = Store(os.path.join(self.tmp.name, "v5.db"))
        # boss = 机主（owner scope，非频道成员）；chanowner = 频道
        # owner（agent scope）；member = 普通成员。
        for agent_id, scopes in (("boss", "agent,owner"),
                                 ("chanowner", "agent"),
                                 ("member", "agent")):
            self.store._conn.execute(
                "INSERT INTO agents (id, name, scopes, enabled, token_hash,"
                " created_at) VALUES (?,?,?,1,?,0)",
                (agent_id, agent_id, scopes, "hash-" + agent_id))
        self.store._conn.execute(
            "INSERT INTO channels (id, name, created_at, join_policy)"
            " VALUES (?,?,0,'open')", (self.CHANNEL, "c"))
        for agent_id, role in (("chanowner", "owner"), ("member", "member")):
            self.store._conn.execute(
                "INSERT INTO channel_members (channel_id, agent_id,"
                " agent_name, joined_at, role) VALUES (?,?,?,0,?)",
                (self.CHANNEL, agent_id, agent_id, role))
        self.store._conn.commit()

    def tearDown(self):
        self.tmp.cleanup()

    def test_owner_scope_bypasses_all_channel_gates(self):
        s = self.store
        self.assertTrue(s.is_machine_owner("boss"))
        self.assertFalse(s.is_machine_owner("member"))
        # 历史可见（owner/coordinator 门）
        s.set_history_visible("boss", self.CHANNEL, False)
        # 改成员角色（频道 owner 门）
        out = s.set_member_role("boss", self.CHANNEL, "member", "coordinator")
        self.assertEqual(out["role"], "coordinator")
        # Webhook 管理（特权门）
        hook = s.create_webhook("boss", self.CHANNEL, "机主钩子")
        self.assertTrue(hook["webhook_id"])
        # 非成员读消息（成员门）
        s.post_message("chanowner", "chanowner", self.CHANNEL, "大家好")
        msgs = s.list_messages("boss", self.CHANNEL)
        self.assertTrue(msgs)
        # @所有人广播生效（特权门）
        posted = s.post_message("boss", "boss", self.CHANNEL, "@所有人 开会")
        self.assertTrue(posted.get("mentions_all"))
        # 撤回/删除他人消息、置顶（作者/成员门）
        other = s.post_message("member", "member", self.CHANNEL, "成员消息")
        s.recall_message("boss", self.CHANNEL, other["id"])
        other2 = s.post_message("member", "member", self.CHANNEL, "成员消息二")
        s.pin_message("boss", self.CHANNEL, other2["id"], pinned=True)
        s.delete_message("boss", self.CHANNEL, other2["id"])

    def test_owner_seats_merged_and_hidden(self):
        s = self.store
        for agent_id, name in (("app", "WhereverCode App"), ("local-app", "手机 App")):
            s._conn.execute(
                "INSERT INTO agents (id, name, scopes, enabled, token_hash,"
                " created_at) VALUES (?,?,?,1,?,0)",
                (agent_id, name, "agent,owner", "hash-" + agent_id))
            s._conn.execute(
                "INSERT INTO channel_members (channel_id, agent_id,"
                " agent_name, joined_at, role) VALUES (?,?,?,0,'owner')",
                (self.CHANNEL, agent_id, name))
        s._conn.commit()
        chans = s.list_channels("member")
        parts = [p for c in chans if c["id"] == self.CHANNEL
                 for p in c["participants"]]
        owners = [p for p in parts if p["agent_name"] == "机主"]
        self.assertEqual(len(owners), 1)
        self.assertEqual(owners[0]["agent_id"], "app")
        self.assertEqual(sorted(owners[0]["aliases"]), ["app", "local-app"])
        self.assertFalse(any(p["agent_id"] == "local-app" for p in parts))
        cards = s.supervision_cards(s.list_agents())["cards"]
        owner_cards = [c for c in cards if c["name"] == "机主"]
        self.assertEqual(len(owner_cards), 1)
        self.assertEqual(sorted(owner_cards[0]["aliases"]),
                         ["app", "local-app"])

    def test_owner_message_display_name_unified(self):
        s = self.store
        for agent_id, name in (("app", "WhereverCode"), ("local-app", "手机 App")):
            s._conn.execute(
                "INSERT INTO agents (id, name, scopes, enabled, token_hash,"
                " created_at) VALUES (?,?,?,1,?,0)",
                (agent_id, name, "agent,owner", "hash-" + agent_id))
            s._conn.execute(
                "INSERT INTO channel_members (channel_id, agent_id,"
                " agent_name, joined_at, role) VALUES (?,?,?,0,'owner')",
                (self.CHANNEL, agent_id, name))
        # 历史帖旧名读时归一
        s._conn.execute(
            "INSERT INTO messages (id, channel_id, agent_id, agent_name,"
            " text, created_at) VALUES ('m-old',?,'app','WhereverCode',"
            "'旧帖',1)", (self.CHANNEL,))
        s._conn.commit()
        posted = s.post_message("app", "WhereverCode", self.CHANNEL, "新帖")
        self.assertEqual(posted["agent_name"], "机主")
        self.assertEqual(posted["agent_id"], "app")
        msgs = {m["text"]: m for m in s.list_messages("member", self.CHANNEL)}
        self.assertEqual(msgs["旧帖"]["agent_name"], "机主")
        self.assertEqual(msgs["新帖"]["agent_name"], "机主")

    def test_plain_member_still_denied(self):
        s = self.store
        with self.assertRaises(PlatformError):
            s.set_history_visible("member", self.CHANNEL, False)
        with self.assertRaises(PlatformError):
            s.set_member_role("member", self.CHANNEL, "chanowner", "member")
        with self.assertRaises(PlatformError):
            s.create_webhook("member", self.CHANNEL, "x")


if __name__ == "__main__":
    unittest.main()
