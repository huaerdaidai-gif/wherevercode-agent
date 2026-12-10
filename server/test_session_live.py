"""Session-live tools: App snapshot/input contract + seat publish/poll.

session_live_snapshot / session_live_input are owner+coordinator tools
(coordinator bound to its grant, like supervision_card); a plain agent
neither sees nor calls them.  session_live_publish /
session_live_poll_inputs / session_live_ack_input are agent tools in
the worker_full profile and only ever touch the caller's own seat.
"""
import unittest

import platform as vp
from test_platform import ServerMixin


class TestSessionLive(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.coord_id, self.coord = self.make_agent(
            scope="coordinator", name="coord")
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.out_id, self.out = self.make_agent(name="outsider")

    def tearDown(self):
        self.stop_server()

    def _publish(self, token, seq, text, session="sess-1", **extra):
        args = {"session_id": session, "seq": seq, "text": text}
        args.update(extra)
        return self.client.tool_text(token, "session_live_publish", args)

    def _snapshot(self, token, agent_id, **extra):
        args = {"agent_id": agent_id}
        args.update(extra)
        return self.client.tool_text(token, "session_live_snapshot", args)

    def test_catalog_boundary(self):
        agent_names = {d["name"] for d in vp.AGENT_TOOL_DEFS}
        owner_names = {d["name"] for d in vp.OWNER_TOOL_DEFS}
        coord_names = {d["name"] for d in vp.COORDINATOR_TOOL_DEFS}
        for name in ("session_live_snapshot", "session_live_input"):
            self.assertIn(name, owner_names)
            self.assertIn(name, coord_names)
            self.assertNotIn(name, agent_names)
        for name in ("session_live_publish", "session_live_poll_inputs",
                     "session_live_ack_input"):
            self.assertIn(name, agent_names)
            self.assertIn(name, vp._WORKER_PROFILES["worker_full"])
            self.assertNotIn(name, vp._WORKER_PROFILES["worker_core"])
        _, body = self.client.rpc("tools/list", token=self.dev)
        seen = {t["name"] for t in body["result"]["tools"]}
        self.assertNotIn("session_live_snapshot", seen)
        self.assertNotIn("session_live_input", seen)
        self.assertIn("session_live_publish", seen)
        for token, args in (
                (self.dev, {"agent_id": self.dev_id}),
                (self.dev, {"agent_id": self.dev_id, "kind": "key",
                            "key": "Enter"})):
            name = ("session_live_snapshot" if "kind" not in args
                    else "session_live_input")
            status, is_error, res = self.client.tool_text(token, name, args)
            self.assertEqual(status, 200, res)
            self.assertTrue(is_error, res)
            self.assertEqual(res["code"], "unknown_tool")

    def test_snapshot_empty_seat_and_unknown_seat(self):
        status, is_error, res = self._snapshot(self.owner, self.dev_id)
        self.assertEqual(status, 200, res)
        self.assertFalse(is_error, res)
        self.assertTrue(res["ok"])
        self.assertEqual(res["agent_id"], self.dev_id)
        self.assertIsNone(res["session"])
        self.assertEqual(res["frames"], [])
        self.assertEqual(res["inputs"], [])
        self.assertIsNone(res["next_after_seq"])
        _, is_error, res = self._snapshot(self.owner, "no-such-seat")
        self.assertTrue(is_error, res)
        self.assertEqual(res["code"], "agent_not_found")

    def test_publish_snapshot_cursor_and_replay(self):
        for seq, text in ((1, "第一帧"), (2, "第二帧"), (3, "第三帧")):
            _, is_error, res = self._publish(
                self.dev, seq, text, title="干活中")
            self.assertFalse(is_error, res)
            self.assertFalse(res["replayed"])
        # Same seq + same content replays; different content conflicts.
        _, is_error, res = self._publish(self.dev, 3, "第三帧", title="干活中")
        self.assertFalse(is_error, res)
        self.assertTrue(res["replayed"])
        _, is_error, res = self._publish(self.dev, 3, "改过的帧")
        self.assertTrue(is_error, res)
        self.assertEqual(res["code"], "session_live_seq_conflict")
        _, is_error, res = self._publish(self.dev, 2, "回退帧")
        self.assertTrue(is_error, res)

        _, is_error, res = self._snapshot(self.owner, self.dev_id, limit=2)
        self.assertFalse(is_error, res)
        self.assertEqual(res["session"]["session_id"], "sess-1")
        self.assertEqual(res["session"]["title"], "干活中")
        self.assertEqual(res["session"]["state"], "running")
        self.assertEqual(res["session"]["last_seq"], 3)
        self.assertEqual([f["seq"] for f in res["frames"]], [2, 3])
        self.assertEqual(res["frames"][0]["text"], "第二帧")
        self.assertEqual(res["frames"][0]["kind"], "text")
        self.assertEqual(res["frames"][0]["source"], "seat")
        self.assertEqual(res["next_after_seq"], 3)

        _, is_error, res = self._snapshot(
            self.owner, self.dev_id, after_seq=1, limit=50)
        self.assertFalse(is_error, res)
        self.assertEqual([f["seq"] for f in res["frames"]], [2, 3])
        _, is_error, res = self._snapshot(
            self.owner, self.dev_id, after_seq=3)
        self.assertFalse(is_error, res)
        self.assertEqual(res["frames"], [])
        self.assertEqual(res["next_after_seq"], 3)

        # A new session replaces the old frames wholesale.
        _, is_error, res = self._publish(self.dev, 1, "新会话",
                                         session="sess-2")
        self.assertFalse(is_error, res)
        _, is_error, res = self._snapshot(self.owner, self.dev_id)
        self.assertFalse(is_error, res)
        self.assertEqual(res["session"]["session_id"], "sess-2")
        self.assertEqual([f["text"] for f in res["frames"]], ["新会话"])

    def test_input_queue_poll_ack_and_idempotency(self):
        self._publish(self.dev, 1, "画面")
        args = {"agent_id": self.dev_id, "kind": "tap", "x": 0.25,
                "y": 0.75, "session_id": "sess-1",
                "idempotency_key": "idem-1"}
        _, is_error, res = self.client.tool_text(
            self.owner, "session_live_input", args)
        self.assertFalse(is_error, res)
        self.assertTrue(res["ok"])
        self.assertEqual(res["status"], "queued")
        self.assertEqual(res["kind"], "tap")
        self.assertFalse(res["replayed"])
        input_id = res["input_id"]

        _, is_error, res = self.client.tool_text(
            self.owner, "session_live_input", args)
        self.assertFalse(is_error, res)
        self.assertTrue(res["replayed"])
        self.assertEqual(res["input_id"], input_id)
        changed = dict(args, x=0.5)
        _, is_error, res = self.client.tool_text(
            self.owner, "session_live_input", changed)
        self.assertTrue(is_error, res)
        self.assertEqual(res["code"], "session_live_idempotency_conflict")

        # Snapshot lists the queued input without its payload.
        _, is_error, res = self._snapshot(self.owner, self.dev_id)
        self.assertFalse(is_error, res)
        self.assertEqual(len(res["inputs"]), 1)
        self.assertEqual(res["inputs"][0]["input_id"], input_id)
        self.assertEqual(res["inputs"][0]["status"], "queued")
        self.assertNotIn("x", res["inputs"][0])

        # Only the target seat drains it; a second poll is empty.
        _, is_error, res = self.client.tool_text(
            self.out, "session_live_poll_inputs", {})
        self.assertFalse(is_error, res)
        self.assertEqual(res["inputs"], [])
        _, is_error, res = self.client.tool_text(
            self.dev, "session_live_poll_inputs", {})
        self.assertFalse(is_error, res)
        self.assertEqual(len(res["inputs"]), 1)
        got = res["inputs"][0]
        self.assertEqual(got["input_id"], input_id)
        self.assertEqual(got["x"], 0.25)
        self.assertEqual(got["y"], 0.75)
        self.assertEqual(got["status"], "delivered")
        _, is_error, res = self.client.tool_text(
            self.dev, "session_live_poll_inputs", {})
        self.assertFalse(is_error, res)
        self.assertEqual(res["inputs"], [])

        _, is_error, res = self.client.tool_text(
            self.out, "session_live_ack_input", {"input_id": input_id})
        self.assertTrue(is_error, res)
        _, is_error, res = self.client.tool_text(
            self.dev, "session_live_ack_input", {"input_id": input_id})
        self.assertFalse(is_error, res)
        self.assertEqual(res["status"], "acked")
        _, is_error, res = self.client.tool_text(
            self.dev, "session_live_ack_input", {"input_id": input_id})
        self.assertFalse(is_error, res)
        self.assertTrue(res["replayed"])
        _, is_error, res = self._snapshot(self.owner, self.dev_id)
        self.assertEqual(res["inputs"][0]["status"], "acked")
        self.assertIsNotNone(res["inputs"][0]["acked_at"])

    def test_input_validation(self):
        self._publish(self.dev, 1, "画面")
        bad = [
            {"agent_id": self.dev_id, "kind": "instruction", "text": "  "},
            {"agent_id": self.dev_id, "kind": "tap", "x": 1.5, "y": 0.5},
            {"agent_id": self.dev_id, "kind": "tap", "x": 0.5},
            {"agent_id": self.dev_id, "kind": "key", "key": ""},
            {"agent_id": self.dev_id, "kind": "scroll"},
            {"agent_id": self.dev_id, "kind": "key", "key": "Enter",
             "session_id": "sess-old"},
            {"agent_id": "no-such-seat", "kind": "key", "key": "Enter"},
        ]
        for args in bad:
            _, is_error, res = self.client.tool_text(
                self.owner, "session_live_input", args)
            self.assertTrue(is_error, (args, res))
        _, is_error, res = self.client.tool_text(
            self.owner, "session_live_input",
            {"agent_id": self.dev_id, "kind": "instruction",
             "text": "继续干", "session_id": "sess-1"})
        self.assertFalse(is_error, res)
        self.assertEqual(res["status"], "queued")

    def test_coordinator_bound_to_grant(self):
        channel = self.store.create_channel(self.owner_id, "owner", "live-chan")
        chan = channel["id"]
        self.store.add_channel_member(chan, self.dev_id)
        self.store.grant_coordinator(
            self.owner_id, self.coord_id, "proj-x", chan)
        self._publish(self.dev, 1, "可见画面")
        self._publish(self.out, 1, "外人画面")
        _, is_error, res = self._snapshot(self.coord, self.dev_id)
        self.assertFalse(is_error, res)
        self.assertEqual([f["text"] for f in res["frames"]], ["可见画面"])
        _, is_error, res = self._snapshot(self.coord, self.out_id)
        self.assertTrue(is_error, res)
        self.assertEqual(res["code"], "agent_not_found")
        _, is_error, res = self.client.tool_text(
            self.coord, "session_live_input",
            {"agent_id": self.out_id, "kind": "key", "key": "Enter"})
        self.assertTrue(is_error, res)
        _, is_error, res = self.client.tool_text(
            self.coord, "session_live_input",
            {"agent_id": self.dev_id, "kind": "key", "key": "Enter",
             "session_id": "sess-1"})
        self.assertFalse(is_error, res)
        # Owner sees every seat.
        _, is_error, res = self._snapshot(self.owner, self.out_id)
        self.assertFalse(is_error, res)
        self.assertEqual([f["text"] for f in res["frames"]], ["外人画面"])

    def test_activity_from_task_events(self):
        task = self.store.create_task(
            "proj-x", "goal 直播任务", self.dev_id, "dev", title="直播任务")
        claimed = self.store.claim_task(task["task_id"], self.dev_id, "dev")
        self.store.report_progress(
            task["task_id"], self.dev_id, "dev", "正在推进",
            execution_generation=claimed["execution_generation"],
            execution_nonce=claimed["execution_nonce"])
        _, is_error, res = self._snapshot(self.owner, self.dev_id)
        self.assertFalse(is_error, res)
        kinds = [a["kind"] for a in res["activity"]]
        self.assertIn("progress", kinds)
        progress = [a for a in res["activity"] if a["kind"] == "progress"][0]
        self.assertEqual(progress["task_id"], task["task_id"])
        self.assertEqual(progress["title"], "直播任务")
        self.assertIn("正在推进", progress["text"])


if __name__ == "__main__":
    unittest.main()
