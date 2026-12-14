"""Formal-seat ID rename tests; every mutation uses temporary databases."""

from __future__ import annotations

import json
import os
import shutil
import sqlite3
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import platform  # noqa: E402
from platform import MCPService, Store, PlatformError  # noqa: E402
from awm.webhook_wake_outbox import WebhookWakeOutbox  # noqa: E402
from wake.agent_wake import AgentWakeEngine, WakeConfigError  # noqa: E402
from wake_assembly import _engine_registered_probe  # noqa: E402

OLD_ID = "muse-2"
NEW_ID = "muse2"
OWNER_TOKEN = "owner_rename_test_000000000000000000"
OLD_TOKEN = "muse_rename_test_00000000000000000000"
NOW = time.time()


class _FakeConnection:
    def __init__(self):
        self.closed = False
        self.shutdown_called = False

    def shutdown(self, how, mode):
        self.shutdown_called = True

    def close(self):
        self.closed = True


class SeatRenameTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="seat-rename-test-")
        self.db = os.path.join(self.tmp, "platform.db")
        self.store = Store(self.db)
        self.store.create_agent("rename-owner", "Owner", OWNER_TOKEN,
                                ["owner"], [])
        self.store.create_agent(OLD_ID, "Muse seat", OLD_TOKEN, ["agent"], [])
        self.engine = None
        self.outbox = None
        self.service = None

    def tearDown(self):
        if self.engine is not None:
            self.engine.close()
        self.store.close()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _task(self, task_id, state="queued"):
        stamp = time.time()
        self.store._conn.execute(
            "INSERT INTO tasks(task_id,project_id,kind,title,goal,state,"
            "assignee_id,assignee_name,reviewer_id,reviewer_name,created_by,"
            "created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
            (task_id, "rename-test", "work", "Rename test", "Test migration",
             state, OLD_ID, OLD_ID, OLD_ID, OLD_ID, OLD_ID, stamp, stamp))
        return {"task_id": task_id, "project_id": "rename-test", "kind": "work",
                "assignee_id": OLD_ID, "assignee_name": OLD_ID,
                "reviewer_id": OLD_ID, "reviewer_name": OLD_ID,
                "state": state, "round": 1, "created_at": stamp}

    def _enable_wake(self):
        self.engine = AgentWakeEngine(os.path.join(self.tmp, "wake.db"), now=NOW)
        self.engine.register_agent(
            OLD_ID, webhook_url="https://muse.example.test/wake",
            secret="muse-rename-wake-secret-000000", now=NOW)
        self.engine.set_outbound_profile(
            OLD_ID, {"allowlist": [OLD_ID]}, now=NOW)
        self.outbox = WebhookWakeOutbox(
            self.store, self.engine,
            registered_probe=_engine_registered_probe(self.engine), now=lambda: NOW)
        self.service = MCPService(self.store, wake_outbox=self.outbox)

    def _call(self, agent, name, arguments):
        return self.service._call(1, agent, {"name": name, "arguments": arguments})

    def _result(self, response):
        return json.loads(response["result"]["content"][0]["text"])

    def test_owner_mcp_rename_migrates_references_keeps_token_and_alias(self):
        self._enable_wake()
        channel_id = self.store._conn.execute(
            "SELECT id FROM channels ORDER BY created_at LIMIT 1").fetchone()[0]
        queued = self._task("queued-rename-1")
        self.store._conn.execute(
            "INSERT INTO channel_members(channel_id,agent_id,agent_name,joined_at)"
            " VALUES(?,?,?,?)", (channel_id, OLD_ID, OLD_ID, NOW))
        self.store._conn.execute(
            "INSERT INTO messages(id,channel_id,agent_id,agent_name,text,created_at,mentions)"
            " VALUES(?,?,?,?,?,?,?)",
            ("message-rename-1", channel_id, OLD_ID, OLD_ID,
             "historical text still says @muse-2", NOW, json.dumps([OLD_ID])))
        self.store._conn.execute(
            "INSERT INTO seat_pool_groups(pool_id,label,name,created_by,created_at,updated_at)"
            " VALUES('pool-rename','rename','Rename pool',?,?,?)",
            (OLD_ID, NOW, NOW))
        self.store._conn.execute(
            "INSERT INTO seat_pool_members(member_id,pool_id,agent_id,alias,created_at,updated_at)"
            " VALUES('pool-member-rename','pool-rename',?,'Muse',?,?)",
            (OLD_ID, NOW, NOW))
        self.store._conn.execute(
            "INSERT INTO coordinator_grants(grant_id,agent_id,project_id,granted_by,created_at)"
            " VALUES('grant-rename',?,'rename-test',?,?)", (OLD_ID, OLD_ID, NOW))
        self.store._conn.execute(
            "INSERT INTO app_seat_dispatches(task_id,agent_id,cloud_channel_id,created_at)"
            " VALUES(?,?,?,?)", (queued["task_id"], OLD_ID, channel_id, NOW))
        self.store._conn.execute(
            "INSERT INTO seat_instances(agent_id,instance_id,alias,platform,state,last_seen,created_at,updated_at)"
            " VALUES(?,'instance-rename','Muse','android','online',?,?,?)",
            (OLD_ID, NOW, NOW, NOW))
        self.store._conn.execute(
            "INSERT INTO seat_active_instance(agent_id,instance_id,updated_by,updated_at)"
            " VALUES(?,'instance-rename',?,?)", (OLD_ID, OLD_ID, NOW))
        self.store._conn.execute(
            "INSERT INTO message_claims(channel_id,message_id,seat_id,updated_at)"
            " VALUES(?,?,?,?)", (channel_id, "message-rename-1", OLD_ID, NOW))
        self.store._conn.execute(
            "INSERT INTO task_events(task_id,at,who,kind,text,actor_id)"
            " VALUES(?,?,?,?,?,?)", (queued["task_id"], NOW, OLD_ID, "note", "test", OLD_ID))
        self.store._conn.execute(
            "INSERT INTO session_live_sessions(agent_id,session_id,title,state,started_at,last_frame_at,last_seq)"
            " VALUES(?,'session-rename','Live','running',?,?,0)", (OLD_ID, NOW, NOW))
        self.store._conn.execute(
            "INSERT INTO session_live_frames(agent_id,session_id,seq,kind,text,at)"
            " VALUES(?,'session-rename',1,'text','hello',?)", (OLD_ID, NOW))
        self.store._conn.execute(
            "INSERT INTO session_live_inputs(input_id,agent_id,kind,payload_json,created_by,content_hash,created_at)"
            " VALUES('input-rename',?,'text','{}',?,'hash',?)", (OLD_ID, OLD_ID, NOW))
        self.store._conn.execute(
            "INSERT INTO device_turn_reports(report_id,device_id,sequence,reported_at,body_hash,result_json,reporter_id,received_at)"
            " VALUES('report-rename','device-rename',1,?,'hash',?,?,?)",
            (NOW, json.dumps({"agent_id": OLD_ID, "mentions": [OLD_ID]}), OLD_ID, NOW))
        self.outbox.record_pending_for_task(queued, source_agent_id="system")
        self.outbox.record_claim_resolution(queued["task_id"], OLD_ID, claim_attempt=1)
        wake_event = self.engine.ingest_task(
            task_id="wake-task-rename", target_agent_id=OLD_ID, kind="dispatch",
            now=NOW, payload={"assignee_id": OLD_ID, "mentions": [OLD_ID]},
            effect_key="effect-rename-alias")
        self.assertTrue(wake_event["accepted"])
        self.store._conn.commit()

        before_hash = self.store._conn.execute(
            "SELECT token_hash FROM agent_tokens WHERE agent_id=?", (OLD_ID,)).fetchone()[0]
        owner = self.store.authenticate(OWNER_TOKEN)
        fake_connection = _FakeConnection()
        self.service.seats.register(OLD_ID, "app-instance", [], "android", "test",
                                    fake_connection, None)
        self.assertIn("rename_seat_id", self.service.owner_tools)
        self.assertNotIn("rename_seat_id", self.service.agent_tools)

        response = self._call(owner, "rename_seat_id", {"old_id": OLD_ID, "new_id": NEW_ID})
        self.assertFalse(response["result"]["isError"], response)
        result = self._result(response)
        self.assertEqual(result["old_id"], OLD_ID)
        self.assertEqual(result["new_id"], NEW_ID)
        self.assertEqual(result["alias_ttl_days"], 30)
        self.assertEqual(result["queued_tasks_migrated"], 1)
        self.assertTrue(fake_connection.closed)
        self.assertTrue(fake_connection.shutdown_called)

        authenticated = self.store.authenticate(OLD_TOKEN)
        self.assertEqual(authenticated["id"], NEW_ID)
        after_hash = self.store._conn.execute(
            "SELECT token_hash FROM agent_tokens WHERE agent_id=?", (NEW_ID,)).fetchone()[0]
        self.assertEqual(after_hash, before_hash)
        self.assertEqual(self.store.resolve_seat_id(OLD_ID), NEW_ID)
        self.assertEqual(self.store.get_agent(OLD_ID)["id"], NEW_ID)
        self.assertEqual(self.store._conn.execute(
            "SELECT assignee_id,reviewer_id,created_by FROM tasks WHERE task_id=?",
            (queued["task_id"],)).fetchone()[:], (NEW_ID, NEW_ID, NEW_ID))
        self.assertEqual(self.store._conn.execute(
            "SELECT agent_id,mentions,text FROM messages WHERE id='message-rename-1'").fetchone()[:],
            (NEW_ID, json.dumps([NEW_ID]), "historical text still says @muse-2"))
        self.assertEqual(self.store._conn.execute(
            "SELECT agent_id FROM channel_members WHERE channel_id=?", (channel_id,)).fetchone()[0], NEW_ID)
        self.assertEqual(self.store._conn.execute(
            "SELECT agent_id FROM seat_pool_members WHERE member_id='pool-member-rename'").fetchone()[0], NEW_ID)
        self.assertEqual(self.store._conn.execute(
            "SELECT agent_id,granted_by FROM coordinator_grants WHERE grant_id='grant-rename'").fetchone()[:],
            (NEW_ID, NEW_ID))
        self.assertEqual(self.store._conn.execute(
            "SELECT agent_id FROM app_seat_dispatches WHERE task_id=?", (queued["task_id"],)).fetchone()[0], NEW_ID)
        self.assertEqual(self.store._conn.execute(
            "SELECT agent_id FROM seat_active_instance WHERE instance_id='instance-rename'").fetchone()[0], NEW_ID)
        self.assertEqual(self.store._conn.execute(
            "SELECT seat_id FROM message_claims WHERE message_id='message-rename-1'").fetchone()[0], NEW_ID)
        self.assertEqual(self.store._conn.execute(
            "SELECT who,actor_id FROM task_events WHERE task_id=?", (queued["task_id"],)).fetchone()[:],
            (NEW_ID, NEW_ID))
        self.assertEqual(self.store._conn.execute(
            "SELECT agent_id FROM session_live_sessions WHERE session_id='session-rename'").fetchone()[0], NEW_ID)
        self.assertEqual(self.store._conn.execute(
            "SELECT agent_id,created_by FROM session_live_inputs WHERE input_id='input-rename'").fetchone()[:],
            (NEW_ID, NEW_ID))
        self.assertEqual(self.store._conn.execute(
            "SELECT reporter_id,result_json FROM device_turn_reports WHERE report_id='report-rename'").fetchone()[0],
            NEW_ID)
        report_json = json.loads(self.store._conn.execute(
            "SELECT result_json FROM device_turn_reports WHERE report_id='report-rename'").fetchone()[0])
        self.assertEqual(report_json, {"agent_id": NEW_ID, "mentions": [NEW_ID]})
        self.assertEqual(self.store._conn.execute(
            "SELECT agent_id FROM wake_claim_resolutions WHERE task_id=?", (queued["task_id"],)).fetchone()[0], NEW_ID)
        outbox_row = self.store._conn.execute(
            "SELECT target_agent_id,idempotency_key,payload_json FROM webhook_wake_dispatches"
            " WHERE ref_id=?", (queued["task_id"],)).fetchone()
        self.assertEqual(outbox_row["target_agent_id"], NEW_ID)
        self.assertIn(NEW_ID, outbox_row["idempotency_key"])
        self.assertEqual(json.loads(outbox_row["payload_json"])["task"]["assignee_id"], NEW_ID)

        wake_row = self.engine._conn.execute(
            "SELECT target_agent_id,idempotency_key,payload FROM events WHERE event_id=?",
            (wake_event["event_id"],)).fetchone()
        self.assertEqual(wake_row["target_agent_id"], NEW_ID)
        self.assertIn(NEW_ID, wake_row["idempotency_key"])
        alias_row = self.engine._conn.execute(
            "SELECT alias_key,event_id FROM event_idempotency_aliases"
            " WHERE event_id=?", (wake_event["event_id"],)).fetchone()
        self.assertEqual(alias_row["alias_key"], f"awm:effect-rename-alias:{NEW_ID}")
        replayed_awm = self.engine.ingest_awm_envelope({
            "effect_key": "effect-rename-alias", "assignee_id": OLD_ID}, now=NOW + 1)
        self.assertTrue(replayed_awm["duplicate"])
        self.assertEqual(replayed_awm["event_id"], wake_event["event_id"])
        self.assertEqual(json.loads(wake_row["payload"])["assignee_id"], NEW_ID)
        alias_profile = self.engine.outbound_status(NEW_ID)
        self.assertEqual(alias_profile["allowlist"], [NEW_ID])

        mention_events = self.engine.ingest_channel_message(
            message_id="message-old-mention", channel_id="channel-rename",
            sender_id="system", text=f"请 @{OLD_ID} 处理", now=NOW + 1)
        self.assertEqual(mention_events[0]["target_agent_id"], NEW_ID)
        with self.assertRaises(PlatformError) as reuse:
            self.store.create_agent(OLD_ID, "Impostor", "other_rename_test_000000000000000000",
                                    ["agent"], [])
        self.assertEqual(reuse.exception.code, "seat_id_reserved")
        with self.assertRaises(WakeConfigError):
            self.engine.register_agent(
                OLD_ID, webhook_url="https://other.example.test/wake",
                secret="other-wake-secret-000000000000", now=NOW + 1)

        # Once the common alias window has elapsed, the old identifier is free.
        expired = time.time() - 1
        self.store._conn.execute("UPDATE seat_id_aliases SET expires_at=? WHERE old_id=?",
                                 (expired, OLD_ID))
        self.engine._conn.execute("UPDATE agent_id_aliases SET expires_at=? WHERE old_agent_id=?",
                                  (expired, OLD_ID))
        self.store.create_agent(OLD_ID, "Reused after expiry",
                                "reused_rename_test_000000000000000000", ["agent"], [])
        self.engine.register_agent(
            OLD_ID, webhook_url="https://other.example.test/wake",
            secret="other-wake-secret-000000000000", now=NOW + 2)

    def test_non_owner_cannot_call_seat_rename_tool(self):
        worker_token = "v5_" + "w" * 43
        self.store.create_agent("rename-worker", "Worker", worker_token,
                                ["agent"], [])
        self.service = MCPService(self.store)
        worker = self.store.authenticate(worker_token)
        response = self._call(worker, "rename_seat_id",
                              {"old_id": OLD_ID, "new_id": NEW_ID})
        self.assertTrue(response["result"]["isError"])
        payload = self._result(response)
        self.assertEqual(payload["code"], "unknown_tool")
        self.assertIn("未知工具", payload["message"])
        self.assertIsNotNone(self.store.get_agent(OLD_ID))
        self.assertIsNone(self.store.get_agent(NEW_ID))

    def test_live_target_app_connection_rejects_rename(self):
        self.service = MCPService(self.store)
        target_connection = _FakeConnection()
        self.service.seats.register(NEW_ID, "target-app", [], "ios", "test",
                                    target_connection, None)
        owner = self.store.authenticate(OWNER_TOKEN)
        response = self._call(owner, "rename_seat_id",
                              {"old_id": OLD_ID, "new_id": NEW_ID})
        self.assertTrue(response["result"]["isError"])
        payload = self._result(response)
        self.assertEqual(payload["code"], "seat_rename_conflict")
        self.assertIn(NEW_ID, payload["message"])
        self.assertIsNotNone(self.store.get_agent(OLD_ID))
        self.assertIsNone(self.store.get_agent(NEW_ID))
        self.assertFalse(target_connection.closed)
        self.assertIsNone(self.store._conn.execute(
            "SELECT 1 FROM seat_id_aliases WHERE old_id=?", (OLD_ID,)).fetchone())

    def test_in_progress_task_rejects_rename_and_keeps_rows_unchanged(self):
        task = self._task("active-rename-1", state="claimed")
        self.store._conn.commit()
        before = self.store._conn.execute(
            "SELECT assignee_id,reviewer_id,state FROM tasks WHERE task_id=?",
            (task["task_id"],)).fetchone()[:]
        with self.assertRaises(PlatformError) as rejected:
            self.store.rename_seat_id(OLD_ID, NEW_ID)
        self.assertEqual(rejected.exception.code, "seat_has_active_tasks")
        self.assertIn(task["task_id"], str(rejected.exception))
        after = self.store._conn.execute(
            "SELECT assignee_id,reviewer_id,state FROM tasks WHERE task_id=?",
            (task["task_id"],)).fetchone()[:]
        self.assertEqual(after, before)
        self.assertIsNone(self.store._conn.execute(
            "SELECT 1 FROM seat_id_aliases WHERE old_id=?", (OLD_ID,)).fetchone())
        self.assertIsNotNone(self.store.get_agent(OLD_ID))

    def test_attached_wake_database_failure_rolls_back_main_database(self):
        self.engine = AgentWakeEngine(os.path.join(self.tmp, "wake-failure.db"), now=NOW)
        self.engine.register_agent(
            OLD_ID, webhook_url="https://muse.example.test/wake",
            secret="muse-rename-wake-secret-000000", now=NOW)
        self.outbox = WebhookWakeOutbox(
            self.store, self.engine,
            registered_probe=_engine_registered_probe(self.engine), now=lambda: NOW)
        self.store.attach_wake_outbox(self.outbox)
        self.store._conn.commit()
        self.engine._conn.execute(
            "CREATE TRIGGER fail_seat_rename BEFORE UPDATE OF agent_id ON agents "
            "WHEN OLD.agent_id='muse-2' BEGIN SELECT RAISE(ABORT,'injected wake failure'); END")

        with self.assertRaises(sqlite3.IntegrityError):
            self.store.rename_seat_id(OLD_ID, NEW_ID)
        self.assertIsNotNone(self.store._conn.execute(
            "SELECT 1 FROM agents WHERE id=?", (OLD_ID,)).fetchone())
        self.assertIsNone(self.store._conn.execute(
            "SELECT 1 FROM agents WHERE id=?", (NEW_ID,)).fetchone())
        self.assertIsNone(self.store._conn.execute(
            "SELECT 1 FROM seat_id_aliases WHERE old_id=?", (OLD_ID,)).fetchone())
        self.assertIsNotNone(self.engine._conn.execute(
            "SELECT 1 FROM agents WHERE agent_id=?", (OLD_ID,)).fetchone())
        self.assertIsNone(self.engine._conn.execute(
            "SELECT 1 FROM agent_id_aliases WHERE old_agent_id=?", (OLD_ID,)).fetchone())


if __name__ == "__main__":
    unittest.main()
