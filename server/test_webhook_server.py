"""Webhook ingress and owner-managed outbound seat regressions."""

import json
import os
import sqlite3
import stat
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
import uuid

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import platform as vp
from platform import MCPService, Store, make_handler
from test_platform import ServerMixin
from awm.webhook_wake_outbox import WebhookWakeOutbox
from wake.agent_wake import AgentWakeEngine, WebhookTransport


class _Poster:
    def __init__(self):
        self.calls = []

    def __call__(self, url, body, headers):
        self.calls.append({"url": url, "body": body, "headers": dict(headers)})
        return 200, b'{"ok":true}'


class TestWakeDatabasePermissions(unittest.TestCase):
    def test_existing_database_permissions_are_restricted_on_open(self):
        with tempfile.TemporaryDirectory(prefix="wake-permission-test-") as tmp:
            path = os.path.join(tmp, "wake.db")
            conn = sqlite3.connect(path)
            conn.execute("CREATE TABLE sentinel (value TEXT)")
            conn.commit()
            conn.close()
            os.chmod(path, 0o644)

            engine = AgentWakeEngine(path)
            try:
                self.assertEqual(stat.S_IMODE(os.stat(path).st_mode), 0o600)
            finally:
                engine.close()


class TestChannelWebhookSignature(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, _ = self.make_owner()
        self.channel_id = self.store.v5_channel_id()
        with self.store._lock:
            self.store._conn.execute(
                "INSERT OR REPLACE INTO channel_members"
                " (channel_id, agent_id, agent_name, joined_at, role)"
                " VALUES (?,?,?,?, 'owner')",
                (self.channel_id, self.owner_id, "owner", time_now()))
            self.store._conn.commit()
        hook = self.store.create_webhook(self.owner_id, self.channel_id, "test hook")
        self.webhook_id = hook["webhook_id"]
        self.secret_hash = vp._hash_token(hook["secret"])

    def tearDown(self):
        self.stop_server()

    def _post(self, body, signature, effect_header=None):
        req = urllib.request.Request(
            f"http://127.0.0.1:{self.port}{vp.WEBHOOK_PATH_PREFIX}{self.webhook_id}",
            data=body, method="POST")
        req.add_header("Content-Type", "application/json")
        req.add_header("X-Webhook-Signature", "sha256=" + signature)
        if effect_header is not None:
            req.add_header("X-Effect-Key", effect_header)
        try:
            with urllib.request.urlopen(req, timeout=10) as response:
                return response.status, json.loads(response.read().decode())
        except urllib.error.HTTPError as exc:
            return exc.code, json.loads(exc.read().decode())

    def test_raw_body_signature_and_signed_effect_key_are_authoritative(self):
        body = b'{"effect_key":"body-key","text":"signed message"}'
        signature = self.store.webhook_signature(self.secret_hash, body)
        status, first = self._post(body, signature, effect_header="unsigned-key")
        self.assertEqual(status, 200)
        self.assertFalse(first["duplicate"])
        status, second = self._post(body, signature, effect_header="different-unsigned-key")
        self.assertEqual(status, 200)
        self.assertTrue(second["duplicate"])
        self.assertEqual(first["message"]["id"], second["message"]["id"])

        no_key = b'{"text":"signed but no body key"}'
        no_key_sig = self.store.webhook_signature(self.secret_hash, no_key)
        status, rejected = self._post(no_key, no_key_sig, effect_header="header-only-key")
        self.assertEqual(status, 400)
        self.assertEqual(rejected["error"], "bad_effect_key")

    def test_mutated_raw_body_fails_signature_revalidation(self):
        original = b'{"effect_key":"tamper-key","text":"original"}'
        signature = self.store.webhook_signature(self.secret_hash, original)
        mutated = b'{"effect_key":"tamper-key","text":"changed"}'
        status, rejected = self._post(mutated, signature)
        self.assertEqual(status, 401)
        self.assertEqual(rejected["error"], "invalid_signature")


def time_now():
    import time
    return time.time()


class TestOwnerWebhookSeatManagement(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="webhook-seat-test-")
        self.db_path = os.path.join(self.tmp.name, "v5.db")
        self.wake_path = os.path.join(self.tmp.name, "private", "wake.db")
        self.store = Store(self.db_path)
        self.poster = _Poster()
        self.engine = AgentWakeEngine(
            self.wake_path, transport=WebhookTransport(poster=self.poster))
        self.outbox = WebhookWakeOutbox(self.store, self.engine)
        self.service = MCPService(self.store, wake_outbox=self.outbox)
        self.owner_id = "owner-" + uuid.uuid4().hex[:12]
        owner_token = "v5_" + uuid.uuid4().hex + uuid.uuid4().hex[:11]
        self.store.create_agent(self.owner_id, "Owner", owner_token, ["owner"], [])
        self.owner = {"id": self.owner_id, "name": "Owner",
                      "scopes": ["owner"]}

    def tearDown(self):
        self.engine.close()
        self.store.close()
        self.tmp.cleanup()

    def test_owner_crud_private_webhook_registration_and_cross_path_dedupe(self):
        target_id = "seat-" + uuid.uuid4().hex[:12]
        created = self.service._dispatch(self.owner, "create_agent", {
            "agent_id": target_id, "name": "Webhook Seat", "scopes": ["agent"],
            "roles": ["dev"],
        })
        self.assertEqual(created["agent_id"], target_id)
        self.assertTrue(created["token"].startswith("v5_"))

        updated = self.service._dispatch(self.owner, "update_agent", {
            "agent_id": target_id, "name": "Webhook Seat Renamed", "enabled": True,
        })
        self.assertEqual(updated["name"], "Webhook Seat Renamed")

        secret = "wake-secret-for-private-store-123"
        header_value = "opaque-header-private-456"
        registered = self.service._dispatch(self.owner, "register_webhook_seat", {
            "agent_id": target_id,
            "webhook_url": "https://seat.example.test/wake",
            "secret": secret,
            "event_scopes": ["dispatch", "rework"],
            "payload_mode": "minimal",
            "auth_mode": "opaque_header",
            "header_name": "X-Seat-Key",
            "header_value": header_value,
        })
        encoded = json.dumps(registered, sort_keys=True)
        self.assertNotIn(secret, encoded)
        self.assertNotIn(header_value, encoded)
        self.assertNotIn("https://seat.example.test/wake", encoded)
        self.assertTrue(registered["secret_configured"])
        self.assertTrue(registered["outbound"]["auth_header_set"])
        self.assertTrue(registered["webhook_url_set"])

        wake_row = self.engine._conn.execute(
            "SELECT secret, webhook_url FROM agents WHERE agent_id=?", (target_id,)
        ).fetchone()
        self.assertEqual(wake_row["secret"], secret)
        self.assertEqual(wake_row["webhook_url"], "https://seat.example.test/wake")
        agent_columns = {row[1] for row in self.store._conn.execute(
            "PRAGMA table_info(agents)").fetchall()}
        self.assertNotIn("secret", agent_columns)
        self.assertNotIn("webhook_url", agent_columns)
        self.assertEqual(stat.S_IMODE(os.stat(self.wake_path).st_mode), 0o600)

        task = self.store.create_task(
            project_id="project-test", goal="private title",
            title="private title", assignee_id=target_id,
            assignee_name="Webhook Seat Renamed", created_by=self.owner_id)
        task_id = task["task_id"]
        first = self.engine._conn.execute(
            "SELECT event_id FROM events WHERE idempotency_key=?",
            (f"task:{task_id}:{target_id}:dispatch",)).fetchone()
        self.assertIsNotNone(first)
        wake_row = self.store._conn.execute(
            "SELECT status, attempts FROM webhook_wake_dispatches WHERE ref_id=?",
            (task_id,)).fetchone()
        self.assertEqual((wake_row["status"], wake_row["attempts"]),
                         ("dispatched", 1))
        awm_duplicate = self.engine.ingest_awm_envelope({
            "effect_key": "effect-cross-path-1", "task_id": task_id,
            "task_kind": "dispatch", "assignee_id": target_id, "agent_id": target_id,
        })
        self.assertTrue(awm_duplicate["duplicate"])
        self.assertEqual(awm_duplicate["event_id"], first["event_id"])
        sent = self.engine.pump()
        self.assertEqual(len(sent), 1)
        body = json.loads(self.poster.calls[0]["body"].decode())
        self.assertEqual(body["task_id"], task_id)
        self.assertEqual(body["target_id"], target_id)
        self.assertNotIn("assignee_id", body)
        self.assertNotIn("private title", self.poster.calls[0]["body"].decode())

        rework = self.engine.ingest_task(
            task_id=task_id, target_agent_id=target_id,
            kind="rework", round_no=2)
        rework_dup = self.engine.ingest_awm_envelope({
            "effect_key": "effect-cross-path-1-r2", "task_id": task_id,
            "task_kind": "rework", "round": 2,
            "assignee_id": target_id, "agent_id": target_id,
        })
        self.assertFalse(rework["duplicate"])
        self.assertTrue(rework_dup["duplicate"])
        self.assertNotEqual(rework["event_id"], first["event_id"])

        channel_id = self.store.v5_channel_id()
        msg_id = "history-" + uuid.uuid4().hex
        self.store._conn.execute(
            "INSERT INTO messages (id, channel_id, agent_id, agent_name, text,"
            " reply_to, created_at, source) VALUES (?,?,?,?,?,?,?,?)",
            (msg_id, channel_id, target_id, "Webhook Seat Renamed", "history", None,
             time_now(), "test"))
        self.store._conn.execute(
            "UPDATE tasks SET state='done' WHERE task_id=?", (task_id,))
        self.store._conn.commit()
        disabled = self.service._dispatch(self.owner, "update_agent", {
            "agent_id": target_id, "enabled": False,
        })
        self.assertFalse(disabled["enabled"])
        self.assertFalse(self.engine.is_registered(target_id))
        deleted = self.service._dispatch(self.owner, "delete_agent", {"agent_id": target_id})
        self.assertTrue(deleted["deleted"])
        self.assertIsNone(self.store.get_agent(target_id))
        self.assertIsNotNone(self.store._conn.execute(
            "SELECT id FROM messages WHERE id=?", (msg_id,)).fetchone())
        self.assertIsNotNone(self.store.get_task(task_id))
        self.assertTrue(self.engine.quota(target_id)["revoked"])
        with self.assertRaises(vp.V5Error) as caught:
            self.service._dispatch(self.owner, "delete_agent", {"agent_id": self.owner_id})
        self.assertEqual(caught.exception.code, "last_owner")

    def test_signed_task_wake_includes_assignee_id(self):
        target_id = "signed-seat-" + uuid.uuid4().hex[:10]
        self.engine.register_agent(
            target_id, webhook_url="https://seat.example.test/wake",
            secret="wake-secret-for-signed-payload-123")
        self.engine.ingest_task(
            task_id="signed-task-" + uuid.uuid4().hex[:8],
            target_agent_id=target_id, kind="dispatch")
        self.engine.pump()
        body = json.loads(self.poster.calls[0]["body"].decode())
        self.assertEqual(body["assignee_id"], target_id)

    def test_invalid_profile_does_not_create_an_active_registration(self):
        target_id = "invalid-profile-" + uuid.uuid4().hex[:8]
        self.store.create_agent(target_id, "Invalid Profile", "v5_" + uuid.uuid4().hex,
                                ["agent"], [])
        with self.assertRaises(vp.V5Error) as caught:
            self.service._dispatch(self.owner, "register_webhook_seat", {
                "agent_id": target_id,
                "webhook_url": "https://seat.example.test/wake",
                "secret": "wake-secret-invalid-profile-123",
                "payload_mode": "not-a-payload-mode",
            })
        self.assertEqual(caught.exception.code, "webhook_registration_failed")
        self.assertIsNone(self.engine._agent_locked(target_id))
        self.assertFalse(self.engine.is_registered(target_id))

    def test_registration_serializes_with_concurrent_soft_delete(self):
        target_id = "race-seat-" + uuid.uuid4().hex[:8]
        self.store.create_agent(target_id, "Race Seat", "v5_" + uuid.uuid4().hex,
                                ["agent"], [])
        entered_register = threading.Event()
        resume_register = threading.Event()
        delete_started = threading.Event()
        delete_done = threading.Event()
        errors = []
        original_register = self.engine.register_agent

        def gated_register(*args, **kwargs):
            entered_register.set()
            if not resume_register.wait(5):
                raise RuntimeError("test registration gate timed out")
            return original_register(*args, **kwargs)

        self.engine.register_agent = gated_register

        def register():
            try:
                self.service._dispatch(self.owner, "register_webhook_seat", {
                    "agent_id": target_id,
                    "webhook_url": "https://seat.example.test/wake",
                    "secret": "wake-secret-race-test-123456",
                })
            except Exception as exc:
                errors.append(exc)

        def delete():
            delete_started.set()
            try:
                self.service._dispatch(self.owner, "delete_agent", {
                    "agent_id": target_id,
                })
            except Exception as exc:
                errors.append(exc)
            finally:
                delete_done.set()

        register_thread = threading.Thread(target=register, daemon=True)
        delete_thread = threading.Thread(target=delete, daemon=True)
        register_thread.start()
        try:
            self.assertTrue(entered_register.wait(3))
            lock_was_free = self.store._lock.acquire(blocking=False)
            if lock_was_free:
                self.store._lock.release()
            self.assertFalse(lock_was_free)

            delete_thread.start()
            self.assertTrue(delete_started.wait(3))
            self.assertFalse(delete_done.wait(0.1))
        finally:
            resume_register.set()
            register_thread.join(5)
            if delete_thread.ident is not None:
                delete_thread.join(5)

        self.assertFalse(register_thread.is_alive())
        self.assertFalse(delete_thread.is_alive())
        self.assertEqual(errors, [])
        self.assertIsNone(self.store.get_agent(target_id))
        self.assertFalse(self.engine.is_registered(target_id))

    def test_delete_seat_requires_machine_owner_and_confirmation(self):
        target_id = "seat-" + uuid.uuid4().hex[:12]
        self.store.create_agent(target_id, "Worker", "v5_" + uuid.uuid4().hex,
                                ["agent"], ["dev"])
        worker = {"id": target_id, "name": "Worker", "scopes": ["agent"]}
        with self.assertRaises(PermissionError):
            self.service._dispatch(worker, "delete_seat", {
                "agent_id": target_id, "confirm_agent_id": target_id})
        with self.assertRaises(vp.V5Error) as caught:
            self.service._dispatch(self.owner, "delete_seat", {
                "agent_id": target_id})
        self.assertEqual(caught.exception.code, "confirmation_required")
        with self.assertRaises(vp.V5Error) as caught:
            self.service._dispatch(self.owner, "delete_seat", {
                "agent_id": target_id, "confirm_agent_id": "other"})
        self.assertEqual(caught.exception.code, "confirmation_required")
        self.assertIsNotNone(self.store.get_agent(target_id))
        deleted = self.service._dispatch(self.owner, "delete_seat", {
            "agent_id": target_id, "confirm_agent_id": target_id})
        self.assertTrue(deleted["deleted"])
        self.assertIsNone(self.store.get_agent(target_id))

    def test_delete_rejects_non_owner_and_active_task_seat(self):
        target_id = "seat-" + uuid.uuid4().hex[:12]
        self.store.create_agent(target_id, "Worker", "v5_" + uuid.uuid4().hex,
                                ["agent"], ["dev"])
        worker = {"id": target_id, "name": "Worker", "scopes": ["agent"]}
        with self.assertRaises(PermissionError):
            self.service._dispatch(worker, "delete_agent", {"agent_id": target_id})

        task = self.store.create_task(
            project_id="project-test", goal="active task", title="active task",
            assignee_id=target_id, assignee_name="Worker",
            created_by=self.owner_id)
        task_id = task["task_id"]
        with self.assertRaises(vp.V5Error) as caught:
            self.service._dispatch(self.owner, "delete_agent", {"agent_id": target_id})
        self.assertEqual(caught.exception.code, "seat_has_active_tasks")
        self.assertIsNotNone(self.store.get_agent(target_id))
        self.assertIsNotNone(self.store.get_task(task_id))


if __name__ == "__main__":
    unittest.main(verbosity=2)
