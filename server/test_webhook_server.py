"""Webhook ingress and owner-managed outbound seat regressions."""

import base64
import hashlib
import hmac
import json
import os
import socket
import subprocess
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


# Deterministic test-only master key (32 bytes, base64).
os.environ.setdefault(
    "V5_WEBHOOK_MASTER_KEY",
    base64.b64encode(b"test-master-key-0123456789abcdef").decode("ascii"))


def _sign(secret, body):
    return hmac.new(secret.encode("utf-8"), body, hashlib.sha256).hexdigest()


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
        self.channel_id = self.store.platform_channel_id()
        with self.store._lock:
            self.store._conn.execute(
                "INSERT OR REPLACE INTO channel_members"
                " (channel_id, agent_id, agent_name, joined_at, role)"
                " VALUES (?,?,?,?, 'owner')",
                (self.channel_id, self.owner_id, "owner", time_now()))
            self.store._conn.commit()
        hook = self.store.create_webhook(self.owner_id, self.channel_id, "test hook")
        self.webhook_id = hook["webhook_id"]
        self.secret = hook["secret"]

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
        signature = _sign(self.secret, body)
        status, first = self._post(body, signature, effect_header="unsigned-key")
        self.assertEqual(status, 200)
        self.assertFalse(first["duplicate"])
        status, second = self._post(body, signature, effect_header="different-unsigned-key")
        self.assertEqual(status, 200)
        self.assertTrue(second["duplicate"])
        self.assertEqual(first["message"]["id"], second["message"]["id"])

        no_key = b'{"text":"signed but no body key"}'
        no_key_sig = _sign(self.secret, no_key)
        status, rejected = self._post(no_key, no_key_sig, effect_header="header-only-key")
        self.assertEqual(status, 400)
        self.assertEqual(rejected["error"], "bad_effect_key")

    def test_mutated_raw_body_fails_signature_revalidation(self):
        original = b'{"effect_key":"tamper-key","text":"original"}'
        signature = _sign(self.secret, original)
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

        channel_id = self.store.platform_channel_id()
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
        with self.assertRaises(vp.PlatformError) as caught:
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
        with self.assertRaises(vp.PlatformError) as caught:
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

    def _make_seat(self):
        target_id = "port-seat-" + uuid.uuid4().hex[:10]
        self.store.create_agent(target_id, "Port Seat",
                                "v5_" + uuid.uuid4().hex, ["agent"], [])
        return target_id

    def test_reregister_syncs_secret_into_opaque_header(self):
        # manus1 regression: App re-registration sends only `secret`;
        # the opaque Authorization header must follow it, not keep the
        # stale value that 401s every wake.
        target_id = "seat-" + uuid.uuid4().hex[:12]
        self.service._dispatch(self.owner, "create_agent", {
            "agent_id": target_id, "name": "Opaque Seat",
            "scopes": ["agent"], "roles": ["dev"]})
        self.service._dispatch(self.owner, "register_webhook_seat", {
            "agent_id": target_id,
            "webhook_url": "https://seat.example.test/wake",
            "secret": "old-credential-value-123456",
            "payload_mode": "minimal", "auth_mode": "opaque_header",
            "header_name": "Authorization",
            "header_value": "Bearer old-credential-value-123456"})
        self.service._dispatch(self.owner, "register_webhook_seat", {
            "agent_id": target_id,
            "webhook_url": "https://seat.example.test/wake",
            "secret": "new-credential-value-654321"})
        profile = self.engine._profile(target_id)
        self.assertEqual(profile["header_value"],
                         "Bearer new-credential-value-654321")

    def test_register_webhook_seat_port_merges_and_exposes_listener(self):
        target_id = self._make_seat()
        registered = self.service._dispatch(self.owner, "register_webhook_seat", {
            "agent_id": target_id,
            "webhook_url": "https://seat.example.test/wake?x=1",
            "secret": "wake-secret-port-merge-123",
            "port": 18766,
        })
        row = self.engine._conn.execute(
            "SELECT webhook_url FROM agents WHERE agent_id=?",
            (target_id,)).fetchone()
        self.assertEqual(row["webhook_url"],
                         "https://seat.example.test:18766/wake?x=1")
        # No separate listener bound in this assembly.
        self.assertFalse(registered["webhook_listener"])
        self.assertIsNone(registered["webhook_port"])
        self.service.webhook_listener_port = 18766
        status = self.service._dispatch(
            self.owner, "webhook_seat_status", {"agent_id": target_id})
        self.assertTrue(status["webhook_listener"])
        self.assertEqual(status["webhook_port"], 18766)
        # Same port already in the URL is accepted unchanged.
        again = self.service._dispatch(self.owner, "register_webhook_seat", {
            "agent_id": target_id,
            "webhook_url": "https://seat.example.test:18766/wake",
            "secret": "wake-secret-port-merge-123",
            "port": 18766,
        })
        self.assertTrue(again["webhook_listener"])
        self.assertEqual(again["webhook_port"], 18766)

    def test_register_webhook_seat_port_conflict_and_invalid(self):
        target_id = self._make_seat()
        base = {"agent_id": target_id,
                "secret": "wake-secret-port-conflict-1"}
        with self.assertRaises(vp.PlatformError) as caught:
            self.service._dispatch(self.owner, "register_webhook_seat", {
                **base, "webhook_url": "https://seat.example.test:9999/wake",
                "port": 18766})
        self.assertEqual(caught.exception.http_status, 409)
        self.assertEqual(caught.exception.code, "webhook_port_conflict")
        for bad_port in (0, 65536, -1, "18766", True, 1.5):
            with self.assertRaises(vp.PlatformError) as caught:
                self.service._dispatch(self.owner, "register_webhook_seat", {
                    **base, "webhook_url": "https://seat.example.test/wake",
                    "port": bad_port})
            self.assertEqual(caught.exception.http_status, 400, bad_port)
            self.assertEqual(caught.exception.code, "invalid_webhook_port")
        for bad_url in ("", "seat.example.test/wake", "ftp://h.test/wake",
                        "https://seat.example.test:notaport/wake"):
            with self.assertRaises(vp.PlatformError) as caught:
                self.service._dispatch(self.owner, "register_webhook_seat", {
                    **base, "webhook_url": bad_url, "port": 18766})
            self.assertEqual(caught.exception.http_status, 400, bad_url)
        self.assertFalse(self.engine.is_registered(target_id))

    def test_register_webhook_seat_with_legacy_engine_signature(self):
        # Deployed wake engines predating the profile merge have no
        # outbound_profile parameter; registration must still succeed
        # (2026-12-12: every attempt failed "参数无效").
        target_id = self._make_seat()
        original = self.engine.register_agent
        def legacy_register(agent_id, *, webhook_url, secret, scopes,
                            max_concurrency, max_calls, credits,
                            credit_limit, timeout_seconds,
                            slot_lease_seconds, trigger_authorized):
            return original(
                agent_id, webhook_url=webhook_url, secret=secret,
                scopes=scopes, max_concurrency=max_concurrency,
                max_calls=max_calls, credits=credits,
                credit_limit=credit_limit,
                timeout_seconds=timeout_seconds,
                slot_lease_seconds=slot_lease_seconds,
                trigger_authorized=trigger_authorized)
        self.engine.register_agent = legacy_register
        try:
            registered = self.service._dispatch(
                self.owner, "register_webhook_seat", {
                    "agent_id": target_id,
                    "webhook_url": "https://api.example.test/hook",
                    "secret": "wake-secret-legacy-engine-1",
                    "payload_mode": "minimal",
                })
        finally:
            self.engine.register_agent = original
        self.assertTrue(registered["webhook_url_set"])
        row = self.engine._conn.execute(
            "SELECT webhook_url FROM agents WHERE agent_id=?",
            (target_id,)).fetchone()
        self.assertEqual(row["webhook_url"], "https://api.example.test/hook")

    def test_delete_seat_requires_machine_owner_and_confirmation(self):
        target_id = "seat-" + uuid.uuid4().hex[:12]
        self.store.create_agent(target_id, "Worker", "v5_" + uuid.uuid4().hex,
                                ["agent"], ["dev"])
        worker = {"id": target_id, "name": "Worker", "scopes": ["agent"]}
        with self.assertRaises(PermissionError):
            self.service._dispatch(worker, "delete_seat", {
                "agent_id": target_id, "confirm_agent_id": target_id})
        with self.assertRaises(vp.PlatformError) as caught:
            self.service._dispatch(self.owner, "delete_seat", {
                "agent_id": target_id})
        self.assertEqual(caught.exception.code, "confirmation_required")
        with self.assertRaises(vp.PlatformError) as caught:
            self.service._dispatch(self.owner, "delete_seat", {
                "agent_id": target_id, "confirm_agent_id": "other"})
        self.assertEqual(caught.exception.code, "confirmation_required")
        self.assertIsNotNone(self.store.get_agent(target_id))
        deleted = self.service._dispatch(self.owner, "delete_seat", {
            "agent_id": target_id, "confirm_agent_id": target_id})
        self.assertTrue(deleted["deleted"])
        self.assertIsNone(self.store.get_agent(target_id))

    def test_delete_rejects_non_owner_and_detaches_queued_task_seat(self):
        # True deletion: a queued (unclaimed) assignment must not make
        # a seat undeletable in settings; it detaches to unassigned.
        # Claimed in-flight work still refuses (covered below), and
        # machine-owner seats stay protected (covered above).
        target_id = "seat-" + uuid.uuid4().hex[:12]
        self.store.create_agent(target_id, "Worker", "v5_" + uuid.uuid4().hex,
                                ["agent"], ["dev"])
        worker = {"id": target_id, "name": "Worker", "scopes": ["agent"]}
        with self.assertRaises(PermissionError):
            self.service._dispatch(worker, "delete_agent", {"agent_id": target_id})

        task = self.store.create_task(
            project_id="project-test", goal="queued task", title="queued task",
            assignee_id=target_id, assignee_name="Worker",
            created_by=self.owner_id)
        task_id = task["task_id"]
        deleted = self.service._dispatch(self.owner, "delete_seat", {
            "agent_id": target_id, "confirm_agent_id": target_id})
        self.assertTrue(deleted["deleted"])
        self.assertEqual(deleted["cleaned"]["tasks_unassigned"], 1)
        self.assertIsNone(self.store.get_agent(target_id))
        row = self.store.get_task(task_id)
        self.assertIsNotNone(row)
        self.assertFalse(row.get("assignee_id"))

    def test_delete_seat_detaches_reviewer_on_non_claimed_tasks(self):
        # Reviewing/approved/needs_decision references do not block
        # deletion; reviewer slots clear, assignee attribution stays.
        target_id = "seat-" + uuid.uuid4().hex[:12]
        self.store.create_agent(target_id, "Worker", "v5_" + uuid.uuid4().hex,
                                ["agent"], ["dev"])
        task_ids = []
        for state in ("reviewing", "approved", "needs_decision"):
            task = self.store.create_task(
                project_id="project-test", goal=state, title=state,
                assignee_id="someone-else", assignee_name="Other",
                created_by=self.owner_id)
            task_ids.append(task["task_id"])
            with self.store._lock:
                self.store._conn.execute(
                    "UPDATE tasks SET state=?, reviewer_id=?,"
                    " reviewer_name='Worker' WHERE task_id=?",
                    (state, target_id, task["task_id"]))
                self.store._conn.commit()
        deleted = self.service._dispatch(self.owner, "delete_seat", {
            "agent_id": target_id, "confirm_agent_id": target_id})
        self.assertTrue(deleted["deleted"])
        self.assertEqual(deleted["cleaned"]["tasks_reviewer_cleared"], 3)
        self.assertIsNone(self.store.get_agent(target_id))
        for task_id in task_ids:
            row = self.store.get_task(task_id)
            self.assertIsNotNone(row)
            self.assertFalse(row.get("reviewer_id"))
            self.assertEqual(row.get("assignee_id"), "someone-else")

    def test_delete_seat_cleanup_idempotent_and_coordinator(self):
        # 5fb9a596: alias/channel/pool cleanup, idempotency,
        # owner/coordinator permission, owner/app hard refusal.
        target_id = "seat-" + uuid.uuid4().hex[:12]
        self.store.create_agent(target_id, "Worker", "v5_" + uuid.uuid4().hex,
                                ["agent"], ["dev"])
        chan = self.store.platform_channel_id()
        with self.store._lock:
            self.store._conn.execute(
                "INSERT OR REPLACE INTO channel_members"
                " (channel_id, agent_id, agent_name, joined_at, role)"
                " VALUES (?,?,?,?, 'member')",
                (chan, target_id, "Worker", time_now()))
            self.store._conn.execute(
                "INSERT INTO seat_id_aliases(old_id,new_id,created_at,expires_at)"
                " VALUES (?,?,?,?)",
                ("old-" + target_id, target_id, time_now(), time_now() + 3600))
            # web_seat_aliases pointing TO target (5fb9a596 round2 A);
            # the old_id direction is covered below via a merged seat.
            self.store._conn.execute(
                "INSERT INTO web_seat_aliases"
                "(old_id,target_id,created_by,created_at,reason)"
                " VALUES (?,?,?,?,?)",
                ("web-old-" + target_id, target_id, "test", time_now(), ""))
            # Tokens / grants / pool rows that delete_seat must clear.
            self.store._conn.execute(
                "INSERT INTO oauth_tokens"
                "(token_hash,token_type,agent_id,client_id,resource,"
                "created_at,expires_at) VALUES (?,?,?,?,?,?,?)",
                ("hash-" + target_id, "access", target_id, "client-x",
                 "res", time_now(), time_now() + 3600))
            # agent_tokens row already issued by create_agent above.
            self.store._conn.execute(
                "INSERT INTO coordinator_grants"
                "(grant_id,agent_id,project_id,granted_by,created_at)"
                " VALUES (?,?,?,?,?)",
                ("grant-" + target_id, target_id, "proj-x", "test",
                 time_now()))
            # seat_pool_members.pool_id FKs seat_pool_groups (real schema
            # via seat_pool.ensure_schema); seed the group row first or
            # the member insert fails FK when actually executed.
            self.store._conn.execute(
                "CREATE TABLE IF NOT EXISTS seat_pool_groups ("
                "pool_id TEXT PRIMARY KEY, label TEXT NOT NULL,"
                " name TEXT NOT NULL,"
                " strategy TEXT NOT NULL DEFAULT 'round_robin',"
                " status TEXT NOT NULL DEFAULT 'active', created_by TEXT,"
                " created_at REAL NOT NULL, updated_at REAL NOT NULL)")
            self.store._conn.execute(
                "INSERT OR IGNORE INTO seat_pool_groups"
                "(pool_id,label,name,created_at,updated_at)"
                " VALUES ('pool-x','pool-x','pool-x',?,?)",
                (time_now(), time_now()))
            self.store._conn.execute(
                "CREATE TABLE IF NOT EXISTS seat_pool_members ("
                "member_id TEXT PRIMARY KEY, pool_id TEXT NOT NULL,"
                " agent_id TEXT NOT NULL, alias TEXT NOT NULL DEFAULT '',"
                " status TEXT NOT NULL DEFAULT 'active',"
                " created_at REAL NOT NULL, updated_at REAL NOT NULL)")
            self.store._conn.execute(
                "INSERT INTO seat_pool_members"
                "(member_id,pool_id,agent_id,alias,status,created_at,updated_at)"
                " VALUES (?,?,?,?,?,?,?)",
                ("member-" + target_id, "pool-x", target_id, "",
                 "active", time_now(), time_now()))
            self.store._conn.commit()
        coord = {"id": "coord-x", "name": "Coord",
                 "scopes": ["agent", "coordinator"]}
        deleted = self.service._dispatch(coord, "delete_seat", {
            "agent_id": target_id, "confirm_agent_id": target_id})
        self.assertTrue(deleted["deleted"])
        self.assertFalse(deleted["already_deleted"])
        self.assertIsNone(self.store.get_agent(target_id))
        with self.store._lock:
            self.assertIsNone(self.store._conn.execute(
                "SELECT 1 FROM channel_members WHERE agent_id=?",
                (target_id,)).fetchone())
            self.assertIsNone(self.store._conn.execute(
                "SELECT 1 FROM seat_id_aliases WHERE new_id=?",
                (target_id,)).fetchone())
            # web alias cleared in both directions, counts reported.
            self.assertIsNone(self.store._conn.execute(
                "SELECT 1 FROM web_seat_aliases"
                " WHERE old_id=? OR target_id=?",
                (target_id, target_id)).fetchone())
            self.assertEqual(deleted["cleaned"]["web_seat_aliases"], 1)
            self.assertIsNone(self.store._conn.execute(
                "SELECT 1 FROM oauth_tokens WHERE agent_id=?",
                (target_id,)).fetchone())
            self.assertIsNone(self.store._conn.execute(
                "SELECT 1 FROM agent_tokens WHERE agent_id=?",
                (target_id,)).fetchone())
            self.assertEqual(deleted["cleaned"]["oauth_tokens"], 1)
            self.assertEqual(deleted["cleaned"]["agent_tokens"], 1)
            grant = self.store._conn.execute(
                "SELECT revoked_at FROM coordinator_grants"
                " WHERE agent_id=?", (target_id,)).fetchone()
            self.assertIsNotNone(grant[0])
            self.assertEqual(deleted["cleaned"]["coordinator_grants"], 1)
            pool = self.store._conn.execute(
                "SELECT status FROM seat_pool_members WHERE agent_id=?",
                (target_id,)).fetchone()
            self.assertEqual(pool[0], "disabled")
            self.assertEqual(deleted["cleaned"]["seat_pool_members"], 1)
            self.assertEqual(deleted["cleaned"]["channel_members"], 1)
            row = self.store._conn.execute(
                "SELECT enabled, deleted_at FROM agents WHERE id=?",
                (target_id,)).fetchone()
            self.assertEqual(row[0], 0)
            self.assertIsNotNone(row[1])  # audit/history row preserved
            # d927be70 A: formal queryable audit event, not only
            # agents.deleted_at: target/actor/result/time recorded.
            audit = self.store.list_agent_audit_events(target_id)
            self.assertEqual(len(audit), 1)
            self.assertEqual(audit[0]["kind"], "agent_deleted")
            self.assertEqual(audit[0]["target_agent_id"], target_id)
            self.assertEqual(audit[0]["actor_id"], "coord-x")
            self.assertEqual(audit[0]["result"], "deleted")
            self.assertIsNotNone(audit[0]["at"])
            self.assertEqual(audit[0]["detail"]["cleaned"]["oauth_tokens"], 1)
            self.assertEqual(deleted["audit_event"]["seq"], audit[0]["seq"])
            self.assertEqual(deleted["audit_event"]["actor_id"], "coord-x")
        again = self.service._dispatch(coord, "delete_seat", {
            "agent_id": target_id, "confirm_agent_id": target_id})
        self.assertTrue(again["already_deleted"])
        # Idempotent re-delete writes no second deletion audit event
        # and returns the original one.
        self.assertEqual(
            len(self.store.list_agent_audit_events(target_id)), 1)
        self.assertEqual(again["audit_event"]["seq"],
                         deleted["audit_event"]["seq"])
        # old_id direction: deleting a merged old identity resolves to
        # the canonical seat and clears the web alias row itself.
        canonical_id = "seat-" + uuid.uuid4().hex[:12]
        merged_old_id = "web-old-" + uuid.uuid4().hex[:12]
        self.store.create_agent(canonical_id, "Canonical",
                                "v5_" + uuid.uuid4().hex, ["agent"], ["dev"])
        with self.store._lock:
            self.store._conn.execute(
                "INSERT INTO web_seat_aliases"
                "(old_id,target_id,created_by,created_at,reason)"
                " VALUES (?,?,?,?,?)",
                (merged_old_id, canonical_id, "test", time_now(), ""))
            self.store._conn.commit()
        merged = self.service._dispatch(coord, "delete_seat", {
            "agent_id": merged_old_id, "confirm_agent_id": merged_old_id})
        self.assertEqual(merged["agent_id"], canonical_id)
        self.assertEqual(merged["cleaned"]["web_seat_aliases"], 1)
        with self.store._lock:
            self.assertIsNone(self.store._conn.execute(
                "SELECT 1 FROM web_seat_aliases WHERE old_id=?",
                (merged_old_id,)).fetchone())
        for protected in ("app", "local-app"):
            with self.assertRaises(vp.PlatformError):
                self.service._dispatch(self.owner, "delete_seat", {
                    "agent_id": protected, "confirm_agent_id": protected})

    def test_delete_seat_refuses_claimed_task_and_names_it(self):
        # 5fb9a596 round2 B: claimed refusal via delete_seat itself,
        # error must list the claimed task_id.
        target_id = "seat-" + uuid.uuid4().hex[:12]
        self.store.create_agent(target_id, "Worker", "v5_" + uuid.uuid4().hex,
                                ["agent"], ["dev"])
        task = self.store.create_task(
            project_id="project-test", goal="claimed task",
            title="claimed task", assignee_id=target_id,
            assignee_name="Worker", created_by=self.owner_id)
        task_id = task["task_id"]
        with self.store._lock:
            self.store._conn.execute(
                "UPDATE tasks SET state='claimed', claimed_by_id=?"
                " WHERE task_id=?", (target_id, task_id))
            self.store._conn.commit()
        with self.assertRaises(vp.PlatformError) as caught:
            self.service._dispatch(self.owner, "delete_seat", {
                "agent_id": target_id, "confirm_agent_id": target_id})
        self.assertEqual(caught.exception.code, "seat_has_active_tasks")
        self.assertIn(task_id, str(caught.exception))
        self.assertIsNotNone(self.store.get_agent(target_id))

    def test_delete_seat_refuses_multiple_claimed_and_lists_all(self):
        # d927be70 B: two claimed tasks; delete_seat and
        # assert_agent_deletable must enumerate the complete list
        # under the same lock, not stop at the first active task.
        target_id = "seat-" + uuid.uuid4().hex[:12]
        self.store.create_agent(target_id, "Worker", "v5_" + uuid.uuid4().hex,
                                ["agent"], ["dev"])
        task_ids = []
        for index in range(2):
            task = self.store.create_task(
                project_id="project-test", goal=f"claimed task {index}",
                title=f"claimed task {index}", assignee_id=target_id,
                assignee_name="Worker", created_by=self.owner_id)
            task_ids.append(task["task_id"])
        with self.store._lock:
            for task_id in task_ids:
                self.store._conn.execute(
                    "UPDATE tasks SET state='claimed', claimed_by_id=?"
                    " WHERE task_id=?", (target_id, task_id))
            self.store._conn.commit()
        with self.assertRaises(vp.PlatformError) as caught:
            self.service._dispatch(self.owner, "delete_seat", {
                "agent_id": target_id, "confirm_agent_id": target_id})
        self.assertEqual(caught.exception.code, "seat_has_active_tasks")
        for task_id in task_ids:
            self.assertIn(task_id, str(caught.exception))
        with self.assertRaises(vp.PlatformError) as caught:
            self.store.assert_agent_deletable(target_id)
        for task_id in task_ids:
            self.assertIn(task_id, str(caught.exception))
        self.assertIsNotNone(self.store.get_agent(target_id))
        # Refusal deleted nothing and wrote no deletion audit event.
        self.assertEqual(self.store.list_agent_audit_events(target_id), [])

    def test_soft_delete_claim_race_blocked_by_write_transaction(self):
        # d927be70 round2: the claimed re-check and the deletion must
        # share one SQLite write transaction (BEGIN IMMEDIATE). Park
        # soft_delete_agent right after its claimed enumeration, then
        # try to claim a task for the seat from an independent SQLite
        # connection (another process): the write must be blocked by
        # the database lock, not slip through the check window. With
        # only the in-process lock this external UPDATE succeeded and
        # the seat was deleted with a claimed task.
        target_id = "seat-" + uuid.uuid4().hex[:12]
        self.store.create_agent(target_id, "Worker", "v5_" + uuid.uuid4().hex,
                                ["agent"], ["dev"])
        task = self.store.create_task(
            project_id="project-test", goal="race task",
            title="race task", assignee_id=target_id,
            assignee_name="Worker", created_by=self.owner_id)
        task_id = task["task_id"]
        # Unassign so the seat has no active task at check time; the
        # external writer below is the racing claim itself.
        with self.store._lock:
            self.store._conn.execute(
                "UPDATE tasks SET assignee_id=NULL WHERE task_id=?",
                (task_id,))
            self.store._conn.commit()
        entered = threading.Event()
        release = threading.Event()
        outcome = {}
        original = self.store._claimed_task_ids_locked

        def gated(agent_id):
            claimed = original(agent_id)
            entered.set()
            release.wait(10)
            return claimed

        def run_delete():
            try:
                outcome["result"] = self.store.soft_delete_agent(
                    target_id, actor_id="coord-x")
            except BaseException as exc:  # surfaced by assertions below
                outcome["error"] = exc

        self.store._claimed_task_ids_locked = gated
        worker = threading.Thread(target=run_delete, daemon=True)
        worker.start()
        locked_error = None
        try:
            self.assertTrue(entered.wait(10),
                            "soft_delete_agent never reached claimed check")
            external = sqlite3.connect(self.store.db_path, timeout=0.3)
            try:
                external.execute(
                    "UPDATE tasks SET state='claimed', claimed_by_id=?"
                    " WHERE task_id=?", (target_id, task_id))
                external.commit()
            except sqlite3.OperationalError as exc:
                locked_error = str(exc)
            finally:
                external.close()
        finally:
            release.set()
            worker.join(10)
            del self.store._claimed_task_ids_locked
        self.assertFalse(worker.is_alive())
        self.assertIsNotNone(
            locked_error,
            "external claim write slipped through the delete check window")
        self.assertIn("locked", locked_error)
        self.assertNotIn("error", outcome)
        self.assertTrue(outcome["result"]["deleted"])
        with self.store._lock:
            state = self.store._conn.execute(
                "SELECT state FROM tasks WHERE task_id=?",
                (task_id,)).fetchone()[0]
        self.assertNotEqual(state, "claimed")
        audit = self.store.list_agent_audit_events(target_id)
        self.assertEqual(len(audit), 1)
        self.assertEqual(audit[0]["kind"], "agent_deleted")
        self.assertEqual(audit[0]["actor_id"], "coord-x")


class TestMergeWebhookUrlPort(unittest.TestCase):
    def test_merge_variants(self):
        merge = vp.merge_webhook_url_port
        self.assertEqual(merge("https://h.test/wake", None),
                         "https://h.test/wake")
        self.assertEqual(merge("http://127.0.0.1/wake", 18766),
                         "http://127.0.0.1:18766/wake")
        self.assertEqual(merge("http://[::1]/wake#frag", 18766),
                         "http://[::1]:18766/wake#frag")
        self.assertEqual(merge("https://user:pw@h.test/wake", 8443),
                         "https://user:pw@h.test:8443/wake")
        self.assertEqual(merge("https://h.test:8443/wake", 8443),
                         "https://h.test:8443/wake")


class TestResolveWebhookListener(unittest.TestCase):
    def test_cli_env_and_defaults(self):
        resolve = vp.resolve_webhook_listener
        self.assertEqual(resolve(None, None, {}, "0.0.0.0"),
                         ("0.0.0.0", None))
        self.assertEqual(
            resolve(None, None, {"V5_WEBHOOK_PORT": "18766",
                                 "V5_WEBHOOK_HOST": "127.0.0.1"}, "0.0.0.0"),
            ("127.0.0.1", 18766))
        self.assertEqual(
            resolve("127.0.0.1", 9999, {"V5_WEBHOOK_PORT": "18766"},
                    "0.0.0.0"),
            ("127.0.0.1", 9999))
        self.assertEqual(resolve(None, None, {"V5_WEBHOOK_PORT": "  "},
                                 "0.0.0.0"), ("0.0.0.0", None))
        for bad in ("0", "65536", "abc", "1.5"):
            with self.assertRaises(ValueError):
                resolve(None, None, {"V5_WEBHOOK_PORT": bad}, "0.0.0.0")
        with self.assertRaises(ValueError):
            resolve(None, 70000, {}, "0.0.0.0")


class TestWebhookOnlyListener(unittest.TestCase):
    """Separate listener: signed channel-webhook POST only, rest 404;
    the main-port route and health keep working and expose the fields."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory(prefix="webhook-listener-")
        self.store = Store(os.path.join(self.tmp.name, "v5.db"))
        self.hub = vp.ChannelHub()
        self.service = MCPService(self.store, self.hub)
        self.main_server = vp.ThreadingHTTPServer(
            ("127.0.0.1", 0), make_handler(self.service, self.store, self.hub))
        self.main_server.daemon_threads = True
        self.main_port = self.main_server.server_address[1]
        threading.Thread(target=self.main_server.serve_forever,
                         daemon=True).start()
        self.webhook_server = vp.start_webhook_listener(
            self.service, self.store, self.hub, "127.0.0.1", 0)
        self.webhook_port = self.webhook_server.server_address[1]
        owner_id = "owner-" + uuid.uuid4().hex[:12]
        self.store.create_agent(owner_id, "Owner",
                                "v5_" + uuid.uuid4().hex, ["owner"], [])
        channel_id = self.store.platform_channel_id()
        with self.store._lock:
            self.store._conn.execute(
                "INSERT OR REPLACE INTO channel_members"
                " (channel_id, agent_id, agent_name, joined_at, role)"
                " VALUES (?,?,?,?, 'owner')",
                (channel_id, owner_id, "owner", time_now()))
            self.store._conn.commit()
        hook = self.store.create_webhook(owner_id, channel_id, "hook")
        self.webhook_id = hook["webhook_id"]
        self.secret = hook["secret"]

    def tearDown(self):
        self.webhook_server.shutdown()
        self.webhook_server.server_close()
        self.main_server.shutdown()
        self.main_server.server_close()
        self.store.close()
        self.tmp.cleanup()

    def _request(self, port, method, path, body=None, signature=None):
        req = urllib.request.Request(
            f"http://127.0.0.1:{port}{path}", data=body, method=method)
        if signature is not None:
            req.add_header("X-Webhook-Signature", "sha256=" + signature)
        try:
            with urllib.request.urlopen(req, timeout=10) as response:
                raw = response.read()
                return response.status, json.loads(raw) if raw else {}
        except urllib.error.HTTPError as exc:
            raw = exc.read()
            return exc.code, json.loads(raw) if raw else {}

    def test_webhook_only_listener_and_main_route_unchanged(self):
        body = b'{"effect_key":"listener-key-1","text":"via listener"}'
        signature = _sign(self.secret, body)
        path = vp.WEBHOOK_PATH_PREFIX + self.webhook_id
        status, payload = self._request(
            self.webhook_port, "POST", path, body, signature)
        self.assertEqual(status, 200)
        self.assertFalse(payload["duplicate"])
        # Bad signature on the listener is the same HMAC rejection.
        status, payload = self._request(
            self.webhook_port, "POST", path, body, "0" * 64)
        self.assertEqual(status, 401)
        self.assertEqual(payload["error"], "invalid_signature")
        # Everything else on the webhook listener is 404.
        for method, other in (
                ("GET", "/"), ("GET", "/api/open/v1/mcp/health"),
                ("GET", path), ("POST", "/api/open/v1/mcp"),
                ("POST", vp.WEBHOOK_PATH_PREFIX),
                ("POST", path + "/extra"), ("PUT", path),
                ("DELETE", path)):
            status, _ = self._request(
                self.webhook_port, method, other,
                b"{}" if method in ("POST", "PUT") else None)
            self.assertEqual(status, 404, (method, other))
        # Main port: webhook route unchanged, health exposes listener.
        body2 = b'{"effect_key":"listener-key-2","text":"via main"}'
        status, payload = self._request(
            self.main_port, "POST", path, body2,
            _sign(self.secret, body2))
        self.assertEqual(status, 200)
        status, health = self._request(
            self.main_port, "GET", "/api/open/v1/mcp/health")
        self.assertEqual(status, 200)
        self.assertTrue(health["webhook_listener"])
        self.assertEqual(health["webhook_port"], self.webhook_port)
        self.assertEqual(self.service.webhook_listener_port,
                         self.webhook_port)

    def test_occupied_webhook_port_raises(self):
        with self.assertRaises(OSError):
            vp.start_webhook_listener(
                self.service, self.store, self.hub, "127.0.0.1",
                self.webhook_port)


class TestWebhookListenerStartup(unittest.TestCase):
    def test_occupied_webhook_port_fails_startup(self):
        blocker = socket.socket()
        blocker.bind(("127.0.0.1", 0))
        blocker.listen(1)
        occupied = blocker.getsockname()[1]
        free = socket.socket()
        free.bind(("127.0.0.1", 0))
        main_port = free.getsockname()[1]
        free.close()
        here = os.path.dirname(os.path.abspath(__file__))
        env = dict(os.environ, V5_DISCOVERY_OFF="1")
        try:
            with tempfile.TemporaryDirectory() as tmp:
                proc = subprocess.run(
                    [sys.executable, os.path.join(here, "platform.py"),
                     "--no-tls", "--host", "127.0.0.1",
                     "--port", str(main_port),
                     "--webhook-host", "127.0.0.1",
                     "--webhook-port", str(occupied),
                     "--db", os.path.join(tmp, "v5.db")],
                    capture_output=True, text=True, timeout=60, env=env,
                    cwd=here)
        finally:
            blocker.close()
        self.assertNotEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("webhook listener failed to bind",
                      proc.stdout + proc.stderr)


if __name__ == "__main__":
    unittest.main(verbosity=2)
