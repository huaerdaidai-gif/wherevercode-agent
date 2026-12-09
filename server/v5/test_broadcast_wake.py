"""@所有人 broadcast wake expansion.

Pins the three rings of the broadcast path:
1. Marker: only owner/coordinator channel members' posts store
   mentions_all=1; member posts and code-fenced tokens stay plain text.
2. Wake: a stored broadcast expands to the members captured at commit
   (except the sender) via the wake outbox. Each target has a row:
   registered seats are dispatched, others are skipped with a reason.
   A member also named in structured mentions is woken exactly once.
3. Payload: broadcast wake payloads carry mentions_all=True so the
   receiving seat can tell a broadcast from a direct mention.
"""

import json
import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from v5_platform import Store  # noqa: E402
from awm.webhook_wake_outbox import WebhookWakeOutbox  # noqa: E402


class FakeEngine:
    def __init__(self, registered=(), raising=(), failing=()):
        self._registered = set(registered)
        self._raising = set(raising)
        self._failing = set(failing)
        self.mention_calls = []

    def is_registered(self, agent_id):
        if agent_id in self._raising:
            raise TimeoutError("registry unreachable")
        return agent_id in self._registered

    def ingest_task(self, *, task):
        return {"accepted": True, "event_id": "ev-task-" + task["task_id"],
                "duplicate": False}

    def ingest_structured_mention(self, *, message_id, channel_id, sender_id,
                                  target_agent_id, mentions):
        self.mention_calls.append(
            (message_id, channel_id, sender_id, target_agent_id, mentions))
        # Mirror the real engine's authorization contract: the target must
        # be in the mentions list, otherwise the wake is refused.
        if target_agent_id not in (mentions or []):
            return {"accepted": False, "error": "body_not_authorization"}
        if target_agent_id in self._failing:
            self._failing.discard(target_agent_id)
            raise TimeoutError("wake engine transport timed out")
        return {"accepted": True, "event_id": "ev-" + message_id,
                "target_agent_id": target_agent_id, "duplicate": False}


class BroadcastWakeTests(unittest.TestCase):
    CHANNEL = "chan-b"

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = Store(os.path.join(self.tmp.name, "v5.db"))
        self.engine = FakeEngine(
            registered=("manus", "hookseat"), raising=("ghost",))
        self.outbox = WebhookWakeOutbox(self.store, self.engine)
        self.store.attach_wake_outbox(self.outbox)
        roles = {"boss": "owner", "coord": "coordinator", "manus": "member",
                 "hookseat": "member", "appseat": "member", "ghost": "member"}
        for agent_id, role in roles.items():
            self.store._conn.execute(
                "INSERT INTO agents (id, name, scopes, enabled, token_hash,"
                " created_at) VALUES (?,?, 'agent', 1, ?, 0)",
                (agent_id, agent_id, "hash-" + agent_id))
        self.store._conn.execute(
            "INSERT INTO channels (id, name, created_at, join_policy)"
            " VALUES (?,?,0,'open')", (self.CHANNEL, "c"))
        for agent_id, role in roles.items():
            self.store._conn.execute(
                "INSERT INTO channel_members (channel_id, agent_id, agent_name,"
                " joined_at, role) VALUES (?,?,?,0,?)",
                (self.CHANNEL, agent_id, agent_id, role))
        self.store._conn.commit()

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()

    def _rows(self):
        return [dict(row) for row in self.store._conn.execute(
            "SELECT * FROM webhook_wake_dispatches ORDER BY target_agent_id"
        ).fetchall()]

    def _by_target(self):
        return {row["target_agent_id"]: row for row in self._rows()}

    def _wake_targets(self, status=None):
        rows = self._rows()
        if status is not None:
            rows = [row for row in rows if row["status"] == status]
        return [row["target_agent_id"] for row in rows]

    def _stored_is_all(self, msg_id):
        row = self.store._conn.execute(
            "SELECT mentions_all FROM messages WHERE id=?",
            (msg_id,)).fetchone()
        return row[0]

    def test_owner_broadcast_marks_and_wakes_all_registered_members(self):
        msg = self.store.post_message(
            "boss", "boss", self.CHANNEL, "开会了 @所有人 请看")
        self.assertEqual(self._stored_is_all(msg["id"]), 1)
        self.assertIs(msg.get("mentions_all"), True)
        self.assertEqual(set(self._by_target()),
                         {"coord", "manus", "hookseat", "appseat", "ghost"})
        self.assertNotIn("boss", self._by_target())
        self.assertEqual(self._wake_targets("dispatched"),
                         ["hookseat", "manus"])
        rows = self._by_target()
        for target in ("coord", "appseat"):
            self.assertEqual(rows[target]["status"], "skipped")
            self.assertEqual(rows[target]["last_error"], "unregistered")
            self.assertEqual(rows[target]["attempts"], 0)
        self.assertEqual(rows["ghost"]["status"], "skipped")
        self.assertEqual(rows["ghost"]["last_error"], "unreachable")
        called = sorted(c[3] for c in self.engine.mention_calls)
        self.assertEqual(called, ["hookseat", "manus"])

    def test_coordinator_broadcast_also_works(self):
        msg = self.store.post_message(
            "coord", "coord", self.CHANNEL, "@all 注意")
        self.assertEqual(self._stored_is_all(msg["id"]), 1)
        self.assertNotIn("coord", self._by_target())
        self.assertEqual(self._wake_targets("dispatched"),
                         ["hookseat", "manus"])
        self.assertEqual(self._by_target()["boss"]["status"], "skipped")
        self.assertEqual(self._by_target()["boss"]["last_error"], "unregistered")

    def test_member_broadcast_token_is_plain_text(self):
        msg = self.store.post_message(
            "appseat", "appseat", self.CHANNEL, "@所有人 有人吗")
        self.assertEqual(self._stored_is_all(msg["id"]), 0)
        self.assertNotIn("mentions_all", msg)
        self.assertEqual(self._wake_targets(), [])
        self.assertEqual(self.engine.mention_calls, [])

    def test_code_fenced_token_does_not_broadcast(self):
        inline = self.store.post_message(
            "boss", "boss", self.CHANNEL, "示例：`@所有人` 这样写")
        fenced = self.store.post_message(
            "boss", "boss", self.CHANNEL, "示例：\n```\n@all\n```\n结束")
        self.assertEqual(self._stored_is_all(inline["id"]), 0)
        self.assertEqual(self._stored_is_all(fenced["id"]), 0)
        self.assertEqual(self._wake_targets(), [])

    def test_broadcast_plus_structured_mention_dedupes(self):
        msg = self.store.post_message(
            "boss", "boss", self.CHANNEL, "@所有人 另见 @manus",
            mentions=["manus", "appseat"])
        self.assertEqual(self._stored_is_all(msg["id"]), 1)
        # manus is named and also in the snapshot: one row, one engine call.
        # appseat is named and unregistered: one visible skip, no engine call.
        manus_rows = [row for row in self._rows()
                      if row["target_agent_id"] == "manus"]
        app_rows = [row for row in self._rows()
                    if row["target_agent_id"] == "appseat"]
        self.assertEqual(len(manus_rows), 1)
        self.assertEqual(manus_rows[0]["status"], "dispatched")
        self.assertEqual(len(app_rows), 1)
        self.assertEqual(app_rows[0]["status"], "skipped")
        self.assertEqual(app_rows[0]["last_error"], "unregistered")
        self.assertEqual(
            [c[3] for c in self.engine.mention_calls].count("manus"), 1)
        self.assertNotIn("appseat", [c[3] for c in self.engine.mention_calls])
        self.engine.mention_calls.clear()
        quiet = self.store.post_message(
            "boss", "boss", self.CHANNEL, "@所有人", mentions=[])
        self.assertEqual(self._stored_is_all(quiet["id"]), 1)
        quiet_targets = {row["target_agent_id"] for row in self._rows()
                         if row["ref_id"] == quiet["id"]}
        self.assertEqual(
            quiet_targets, {"appseat", "coord", "ghost", "hookseat", "manus"})

    def test_plain_structured_mention_unchanged(self):
        msg = self.store.post_message(
            "boss", "boss", self.CHANNEL, "ping", mentions=["manus"])
        self.assertEqual(self._stored_is_all(msg["id"]), 0)
        self.assertEqual(self._wake_targets(), ["manus"])
        quiet = self.store.post_message(
            "boss", "boss", self.CHANNEL, "ping", mentions=["appseat"])
        self.assertEqual(self._stored_is_all(quiet["id"]), 0)
        self.assertEqual(
            [row for row in self._rows() if row["ref_id"] == quiet["id"]], [])

    def test_broadcast_payload_carries_mentions_all(self):
        self.store.post_message("boss", "boss", self.CHANNEL, "@所有人 集合")
        rows = self.store._conn.execute(
            "SELECT payload_json, status FROM webhook_wake_dispatches"
            " WHERE kind='mention'").fetchall()
        self.assertTrue(rows)
        for payload_json, status in rows:
            payload = json.loads(payload_json)
            self.assertIs(payload["message"]["mentions_all"], True)
            self.assertIn(status, ("dispatched", "skipped"))

    def test_replay_is_idempotent(self):
        msg = self.store.post_message(
            "boss", "boss", self.CHANNEL, "@所有人 集合")
        first_calls = list(self.engine.mention_calls)
        again = self.outbox.wake_for_message(
            msg, "manus", source_agent_id="boss", broadcast=True)
        skipped = self.outbox.wake_for_message(
            msg, "appseat", source_agent_id="boss", broadcast=True)
        self.assertEqual(again["state"], "duplicate")
        self.assertTrue(skipped.get("duplicate"))
        self.assertEqual(skipped["reason"], "unregistered")
        self.assertEqual(self.engine.mention_calls, first_calls)
        self.assertEqual(
            len([row for row in self._rows()
                 if row["target_agent_id"] == "manus"]), 1)

    def test_transport_failure_stays_visible_and_retries_once(self):
        self.engine._failing.add("hookseat")
        msg = self.store.post_message(
            "boss", "boss", self.CHANNEL, "@所有人 重试")
        failed = self._by_target()["hookseat"]
        self.assertEqual(failed["status"], "failed")
        self.assertEqual(failed["kind"], "mention")
        self.assertIn("timed out", failed["last_error"])
        self.assertEqual(failed["attempts"], 1)
        reports = self.outbox.retry_failed()
        self.assertEqual(len(reports), 1)
        self.assertEqual(reports[0]["state"], "dispatched")
        recovered = self._by_target()["hookseat"]
        self.assertEqual(recovered["status"], "dispatched")
        self.assertEqual(msg["id"], recovered["ref_id"])

    def test_submit_time_snapshot_ignores_membership_changes_during_fanout(self):
        original = self.outbox.wake_for_message

        def mutate(message, target, source_agent_id=None, broadcast=False):
            if target == "appseat":
                self.store._conn.execute(
                    "INSERT INTO channel_members (channel_id, agent_id,"
                    " agent_name, joined_at, role) VALUES (?,?,?,0,'member')",
                    (self.CHANNEL, "latecomer", "latecomer"))
                self.store._conn.execute(
                    "DELETE FROM channel_members WHERE channel_id=? AND agent_id=?",
                    (self.CHANNEL, "ghost"))
                self.store._conn.commit()
            return original(message, target, source_agent_id=source_agent_id,
                            broadcast=broadcast)

        self.outbox.wake_for_message = mutate
        msg = self.store.post_message(
            "boss", "boss", self.CHANNEL, "@所有人 快照")
        targets = {row["target_agent_id"] for row in self._rows()
                   if row["ref_id"] == msg["id"]}
        self.assertEqual(
            targets, {"appseat", "coord", "ghost", "hookseat", "manus"})
        self.assertNotIn("latecomer", targets)

    def test_unrecorded_skip_and_raised_error_stay_visible(self):
        # P0-2: post_message no longer calls wake_for_message per
        # target; it records pending rows in-transaction and delivers
        # them after commit. The explosion is simulated at the live
        # delivery seam instead: the engine call inside _deliver.
        original_ingest = self.engine.ingest_structured_mention

        def gap(*, message_id, channel_id, sender_id,
                target_agent_id, mentions):
            if target_agent_id == "hookseat":
                raise RuntimeError("outbox exploded")
            return original_ingest(
                message_id=message_id, channel_id=channel_id,
                sender_id=sender_id, target_agent_id=target_agent_id,
                mentions=mentions)

        self.engine.ingest_structured_mention = gap
        msg = self.store.post_message(
            "boss", "boss", self.CHANNEL, "@所有人 留痕")
        rows = self._by_target()
        self.assertEqual(rows["appseat"]["status"], "skipped")
        self.assertEqual(rows["appseat"]["last_error"], "unregistered")
        self.assertEqual(rows["hookseat"]["status"], "failed")
        self.assertIn("exploded", rows["hookseat"]["last_error"])
        self.assertEqual(rows["manus"]["status"], "dispatched")
        self.assertEqual(msg["id"], rows["hookseat"]["ref_id"])
        self.assertNotIn("boss", rows)

    def test_app_owner_broadcasts_and_member_does_not(self):
        # Unit fixture only. Does not write production channel_members.
        for agent_id, role in (("app", "owner"), ("plainmember", "member")):
            self.store._conn.execute(
                "INSERT INTO agents (id, name, scopes, enabled, token_hash,"
                " created_at) VALUES (?,?, 'agent', 1, ?, 0)",
                (agent_id, agent_id, "hash-" + agent_id))
            self.store._conn.execute(
                "INSERT INTO channel_members (channel_id, agent_id, agent_name,"
                " joined_at, role) VALUES (?,?,?,0,?)",
                (self.CHANNEL, agent_id, agent_id, role))
        self.store._conn.commit()
        self.engine._registered.add("app")
        msg = self.store.post_message(
            "app", "app", self.CHANNEL, "@所有人 请看")
        self.assertEqual(self._stored_is_all(msg["id"]), 1)
        self.assertIs(msg.get("mentions_all"), True)
        app_rows = [row for row in self._rows() if row["ref_id"] == msg["id"]]
        targets = {row["target_agent_id"] for row in app_rows}
        self.assertNotIn("app", targets)
        self.assertEqual(
            targets,
            {"boss", "coord", "manus", "hookseat", "appseat", "ghost",
             "plainmember"})
        for row in app_rows:
            payload = json.loads(row["payload_json"])
            self.assertIs(payload["message"]["mentions_all"], True)
        self.assertEqual(
            {row["target_agent_id"] for row in app_rows
             if row["status"] == "dispatched"},
            {"manus", "hookseat"})
        plain = next(row for row in app_rows
                     if row["target_agent_id"] == "plainmember")
        self.assertEqual(plain["status"], "skipped")
        self.assertEqual(plain["last_error"], "unregistered")
        before = len(self._rows())
        quiet = self.store.post_message(
            "plainmember", "plainmember", self.CHANNEL, "@所有人 有人吗")
        self.assertEqual(self._stored_is_all(quiet["id"]), 0)
        self.assertNotIn("mentions_all", quiet)
        self.assertEqual(len(self._rows()), before)


if __name__ == "__main__":
    unittest.main()
