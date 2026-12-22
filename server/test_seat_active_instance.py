#!/usr/bin/env python3
"""On-duty instance pointer and session-seat presence.

Cases required by task 755716f8: set, change, unset, non-owner rejected,
and session presence refresh. The refresh failure case proves a broken
presence write does not fail the authenticated call.
"""
import unittest

import platform as vp
from test_platform import ServerMixin


class TestSeatActiveInstance(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner_tok = self.make_owner()
        self.seat_id, self.seat_tok = self.make_agent(name="claude-web")
        self.coord_id, self.coord_tok = self.make_agent(
            scope="coordinator", name="coord")

    def tearDown(self):
        self.stop_server()

    def _register(self, instance):
        status, is_error, res = self.client.tool_text(
            self.seat_tok, "agent_channel_seat_register",
            {"instance": instance, "alias": instance, "platform": "ios"})
        self.assertEqual(status, 200, res)
        self.assertFalse(is_error, res)
        return res

    def _active_rows(self):
        return self.store._conn.execute(
            "SELECT agent_id, instance_id, updated_by, updated_at"
            " FROM seat_active_instance WHERE agent_id=?",
            (self.seat_id,)).fetchall()

    def test_unset_means_all_instances_standby(self):
        self._register("iphone-1")
        status, is_error, res = self.client.tool_text(
            self.seat_tok, "seat_get_active_instance", {})
        self.assertEqual(status, 200, res)
        self.assertFalse(is_error, res)
        self.assertEqual(res["agent_id"], self.seat_id)
        self.assertIsNone(res["instance_id"])
        self.assertIsNone(res["updated_by"])
        self.assertIsNone(res["updated_at"])
        self.assertTrue(res["standby"])
        self.assertEqual(res["semantics"], "all_instances_standby")
        self.assertEqual(self._active_rows(), [])

    def test_owner_sets_active_instance(self):
        self._register("iphone-1")
        before = self.store._conn.execute(
            "SELECT alias, platform, state FROM seat_instances"
            " WHERE agent_id=? AND instance_id=?",
            (self.seat_id, "iphone-1")).fetchone()
        status, is_error, res = self.client.tool_text(
            self.owner_tok, "seat_set_active_instance",
            {"agent_id": self.seat_id, "instance_id": "iphone-1"})
        self.assertEqual(status, 200, res)
        self.assertFalse(is_error, res)
        self.assertEqual(res["instance_id"], "iphone-1")
        self.assertEqual(res["updated_by"], self.owner_id)
        self.assertIsInstance(res["updated_at"], float)
        self.assertFalse(res["standby"])
        self.assertEqual(res["semantics"], "active_instance")
        rows = self._active_rows()
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["instance_id"], "iphone-1")
        after = self.store._conn.execute(
            "SELECT alias, platform, state FROM seat_instances"
            " WHERE agent_id=? AND instance_id=?",
            (self.seat_id, "iphone-1")).fetchone()
        self.assertEqual(tuple(before), tuple(after))
        status, is_error, got = self.client.tool_text(
            self.seat_tok, "seat_get_active_instance", {})
        self.assertFalse(is_error, got)
        self.assertEqual(got["instance_id"], "iphone-1")

    def test_owner_changes_active_instance(self):
        self._register("iphone-1")
        self._register("mac-1")
        _, _, first = self.client.tool_text(
            self.owner_tok, "seat_set_active_instance",
            {"agent_id": self.seat_id, "instance_id": "iphone-1"})
        status, is_error, second = self.client.tool_text(
            self.owner_tok, "seat_set_active_instance",
            {"agent_id": self.seat_id, "instance_id": "mac-1"})
        self.assertFalse(is_error, second)
        self.assertEqual(second["instance_id"], "mac-1")
        self.assertGreaterEqual(second["updated_at"], first["updated_at"])
        self.assertEqual(second["updated_by"], self.owner_id)
        rows = self._active_rows()
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["instance_id"], "mac-1")

    def test_unregistered_instance_is_rejected(self):
        status, is_error, res = self.client.tool_text(
            self.owner_tok, "seat_set_active_instance",
            {"agent_id": self.seat_id, "instance_id": "no-such"})
        self.assertEqual(status, 200, res)
        self.assertTrue(is_error)
        # P0-1 error contract: structured payload, HTTP 200.
        self.assertEqual(res["code"], "instance_not_registered")
        self.assertIn("实例未登记", res["message"])
        self.assertEqual(self._active_rows(), [])

    def test_non_owner_set_is_rejected(self):
        self._register("iphone-1")
        for token in (self.seat_tok, self.coord_tok):
            status, is_error, res = self.client.tool_text(
                token, "seat_set_active_instance",
                {"agent_id": self.seat_id, "instance_id": "iphone-1"})
            self.assertEqual(status, 200, res)
            self.assertTrue(is_error)
            # P0-1 error contract: structured payload, message kept.
            self.assertEqual(res["code"], "unknown_tool")
            self.assertIn("未知工具", res["message"])
        self.assertEqual(self._active_rows(), [])

    def test_catalog_boundary(self):
        agent_names = {d["name"] for d in vp.AGENT_TOOL_DEFS}
        owner_names = {d["name"] for d in vp.OWNER_TOOL_DEFS}
        coord_names = {d["name"] for d in vp.COORDINATOR_TOOL_DEFS}
        self.assertIn("seat_get_active_instance", agent_names)
        self.assertIn("submit_device_turn_report", agent_names)
        for tool_name in ("list_seat_pools", "list_pool_members",
                          "set_pool_member_enabled", "delete_pool_member"):
            self.assertIn(tool_name, agent_names)
        self.assertNotIn("seat_set_active_instance", agent_names)
        self.assertNotIn("seat_set_active_instance", coord_names)
        self.assertIn("seat_set_active_instance", owner_names)
        self.assertNotIn("seat_get_active_instance", owner_names)
        # The four seat-pool management tools are Agent tools; they add four
        # entries to the coordinator and owner unions, and four worker-visible
        # tools to the seat allowlist.
        # session_live: +3 agent tools (publish/poll/ack), +2 owner/
        # coordinator tools (snapshot/input); worker full 66 -> 69.
        self.assertEqual(len(agent_names), 93)
        self.assertEqual(len(agent_names | coord_names), 111)
        self.assertEqual(len(agent_names | coord_names | owner_names), 127)
        _, body = self.client.rpc("tools/list", token=self.seat_tok)
        seen = {t["name"] for t in body["result"]["tools"]}
        self.assertIn("claim_task", seen)
        self.assertIn("submit_result", seen)
        self.assertIn("seat_get_active_instance", seen)
        self.assertIn("list_seat_pools", seen)
        self.assertIn("list_pool_members", seen)
        self.assertIn("set_pool_member_enabled", seen)
        self.assertIn("delete_pool_member", seen)
        self.assertNotIn("agent_channel_create", seen)
        self.assertNotIn("seat_set_active_instance", seen)
        self.assertEqual(len(seen), 73)
        _, body = self.client.rpc("tools/list", token=self.coord_tok)
        seen = {t["name"] for t in body["result"]["tools"]}
        self.assertIn("seat_get_active_instance", seen)
        self.assertIn("submit_device_turn_report", seen)
        self.assertNotIn("seat_set_active_instance", seen)
        self.assertEqual(len(seen), 111)
        _, body = self.client.rpc("tools/list", token=self.owner_tok)
        seen = {t["name"] for t in body["result"]["tools"]}
        self.assertIn("seat_get_active_instance", seen)
        self.assertIn("submit_device_turn_report", seen)
        self.assertIn("seat_set_active_instance", seen)
        self.assertEqual(len(seen), 127)

    def test_other_seat_cannot_read(self):
        self._register("iphone-1")
        self.client.tool_text(
            self.owner_tok, "seat_set_active_instance",
            {"agent_id": self.seat_id, "instance_id": "iphone-1"})
        _, other_tok = self.make_agent(name="other")
        status, is_error, res = self.client.tool_text(
            other_tok, "seat_get_active_instance",
            {"agent_id": self.seat_id})
        self.assertTrue(is_error, res)
        # P0-1 error contract: structured payload, message kept.
        self.assertIn("只能查看自己的当值实例", res["message"])
        status, is_error, res = self.client.tool_text(
            self.owner_tok, "seat_get_active_instance",
            {"agent_id": self.seat_id})
        self.assertFalse(is_error, res)
        self.assertEqual(res["instance_id"], "iphone-1")

    def test_session_presence_refreshes_on_authenticated_call(self):
        status, is_error, res = self.client.tool_text(
            self.seat_tok, "list_my_tasks", {})
        self.assertFalse(is_error, res)
        row = self.store._conn.execute(
            "SELECT tool_name, last_action_at FROM seat_session_presence"
            " WHERE agent_id=?", (self.seat_id,)).fetchone()
        self.assertEqual(row["tool_name"], "list_my_tasks")
        self.assertIsInstance(row["last_action_at"], float)
        first_at = row["last_action_at"]
        status, _ = self.client.rpc("tools/list", token=self.seat_tok)
        self.assertEqual(status, 200)
        row = self.store._conn.execute(
            "SELECT tool_name, last_action_at FROM seat_session_presence"
            " WHERE agent_id=?", (self.seat_id,)).fetchone()
        self.assertEqual(row["tool_name"], "tools/list")
        self.assertGreaterEqual(row["last_action_at"], first_at)
        self.client.tool_text(
            self.seat_tok, "seat_set_active_instance",
            {"agent_id": self.seat_id, "instance_id": "iphone-1"})
        row = self.store._conn.execute(
            "SELECT tool_name FROM seat_session_presence WHERE agent_id=?",
            (self.seat_id,)).fetchone()
        self.assertEqual(row["tool_name"], "seat_set_active_instance")
        _, _, snap = self.client.tool_text(
            self.owner_tok, "supervision_snapshot", {})
        mine = [q for q in snap["quotas"] if q["agent_id"] == self.seat_id]
        self.assertEqual(len(mine), 1)
        self.assertEqual(mine[0]["last_tool"], "seat_set_active_instance")
        self.assertIsInstance(mine[0]["last_action_at"], float)
        self.assertEqual(mine[0]["quota"], "unknown")

    def test_session_presence_failure_does_not_break_call(self):
        self.store._conn.execute("DROP TABLE seat_session_presence")
        self.store._conn.commit()
        status, is_error, res = self.client.tool_text(
            self.seat_tok, "list_my_tasks", {})
        self.assertEqual(status, 200, res)
        self.assertFalse(is_error, res)
        self.assertIn("tasks", res)
        status, is_error, snap = self.client.tool_text(
            self.owner_tok, "supervision_snapshot", {})
        self.assertEqual(status, 200, snap)
        self.assertFalse(is_error, snap)
        self.assertIn("quotas", snap)
        mine = [q for q in snap["quotas"] if q["agent_id"] == self.seat_id]
        self.assertEqual(len(mine), 1)
        self.assertIsNone(mine[0]["last_action_at"])
        self.assertIsNone(mine[0]["last_tool"])


if __name__ == "__main__":
    unittest.main()


class TestOfflineDutyRejected(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner_tok = self.make_owner()
        self.seat_id, self.seat_tok = self.make_agent(name="gemini-web")

    def tearDown(self):
        self.stop_server()

    def test_offline_instance_cannot_take_duty(self):
        self.store.seat_register(self.seat_id, "android-1",
                                 alias="Android", platform="android")
        self.store._conn.execute(
            "UPDATE seat_instances SET last_seen=last_seen-3600"
            " WHERE agent_id=? AND instance_id=?",
            (self.seat_id, "android-1"))
        self.store._conn.commit()
        with self.assertRaises(vp.PlatformError) as ctx:
            self.store.set_active_instance(
                self.seat_id, "android-1", self.owner_id)
        self.assertEqual(ctx.exception.code, "instance_offline")
