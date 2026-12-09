"""Unarmed producer seam and the post-commit crash replay.

Temporary files only. No platform database, no live socket, no real trigger.
"""

from __future__ import annotations

import ast
import json
import os
import shutil
import sqlite3
import tempfile
import unittest
from unittest import mock

from agent_wake import AgentWakeEngine, WebhookTransport, register_webhook_agent
from wake_call_contract import loss_window
from wake_producer import ProducerError, ProducerStore
from wake_wire import (
    compensate,
    drain_unarmed,
    live_arm,
    pump_unarmed,
    record_committed,
    stage,
)

ROOT = os.path.dirname(os.path.abspath(__file__))
NOW = 1_700_000_000.0
AGENT = "agent-alpha"
SECRET = "wire-test-secret-0001"
EXAMPLE = os.path.join(ROOT, "docs", "agents", "manus.example.json")


class Boom:
    def __init__(self):
        self.calls = []

    def __call__(self, url, body, headers):
        self.calls.append(url)
        raise OSError("poster must not be a live webhook")


def _record(task_id, assignee=AGENT, inserted=True):
    return {
        "op": "task",
        "idempotency_key": "task:" + task_id,
        "inserted": inserted,
        "task": {
            "task_id": task_id,
            "assignee_id": assignee,
            "dispatch_route": "claim",
            "kind": "work",
            "title": "queued",
        },
    }


class WakeWireTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="wake-wire-")
        self.store = ProducerStore(os.path.join(self.tmp, "producer.db"))
        self.store.bootstrap(
            "CREATE TABLE IF NOT EXISTS work_items (work_id TEXT PRIMARY KEY, note TEXT)")
        self.poster = Boom()
        self.engine = AgentWakeEngine(
            os.path.join(self.tmp, "wake.db"),
            transport=WebhookTransport(poster=self.poster), now=NOW)
        with open(EXAMPLE, encoding="utf-8") as handle:
            config = json.load(handle)
        config["agent_id"] = AGENT
        register_webhook_agent(self.engine, config, SECRET, now=NOW)

    def tearDown(self):
        for closer in (self.store, self.engine):
            try:
                closer.close()
            except Exception:
                pass
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _events(self):
        return self.engine._conn.execute(
            "SELECT COUNT(*) AS n FROM events").fetchone()["n"]

    def test_defaults_stay_unarmed(self):
        arm = live_arm()
        self.assertFalse(arm["trigger_authorized"])
        self.assertFalse(arm["real_trigger"])
        self.assertFalse(arm["posted"])
        self.assertIs(loss_window()["zero_loss"], False)
        self.assertFalse(self.engine.quota(AGENT)["trigger_authorized"])

    def test_stage_rolls_back_with_the_caller_transaction(self):
        class BoomTxn(Exception):
            pass

        try:
            with self.store.transaction() as txn:
                txn.execute(
                    "INSERT INTO work_items (work_id, note) VALUES (?, ?)",
                    ("w-roll", "gone"))
                staged = stage(self.store._conn, [_record("w-roll")], now=NOW)
                self.assertFalse(staged["committed"])
                self.assertFalse(staged["posted"])
                self.assertFalse(staged["pump_started"])
                raise BoomTxn()
        except BoomTxn:
            pass
        self.assertEqual(self.store.count_table("work_items"), 0)
        self.assertEqual(self.store.pending()["unpublished"], 0)
        self.assertEqual(self._events(), 0)

    def test_committed_snapshot_survives_reopen_and_unarmed_pump_sends_nothing(self):
        record = _record("task-bridge")
        recorded = record_committed(self.store, [record], now=NOW)
        self.assertTrue(recorded["producer_committed"])
        self.assertFalse(recorded["platform_commit_joined"])
        self.assertFalse(recorded["real_trigger"])
        self.store.close()
        self.store = ProducerStore(self.store.path)
        self.assertEqual(self.store.pending()["unpublished"], 1)
        drained = drain_unarmed(self.store, self.engine, now=NOW)
        self.assertIs(drained["zero_loss"], True)
        self.assertEqual(drained["enqueued"], 1)
        self.assertFalse(drained["posted"])
        self.assertFalse(drained["pump_started"])
        self.assertEqual(self._events(), 1)
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            pumped = pump_unarmed(self.engine, now=NOW)
        self.assertTrue(pumped["pump_started"])
        self.assertEqual(pumped["results"], [])
        self.assertFalse(pumped["posted"])
        self.assertEqual(self.poster.calls, [])
        self.assertFalse(self.engine.quota(AGENT)["trigger_authorized"])
        again = drain_unarmed(self.store, self.engine, now=NOW + 1)
        self.assertEqual(again["enqueued"], 0)
        self.assertEqual(again["unpublished"], 0)
        self.assertEqual(self._events(), 1)

    def test_crash_after_other_commit_replays_once_and_does_not_post(self):
        platform = os.path.join(self.tmp, "caller-snapshot.db")
        conn = sqlite3.connect(platform)
        conn.execute("CREATE TABLE work_items (work_id TEXT PRIMARY KEY)")
        conn.execute("INSERT INTO work_items (work_id) VALUES (?)", ("task-gap",))
        conn.commit()
        conn.close()
        # The process dies before record_committed. The producer has no row.
        self.assertEqual(self.store.pending()["unpublished"], 0)
        self.engine.close()
        self.engine = AgentWakeEngine(
            os.path.join(self.tmp, "wake.db"),
            transport=WebhookTransport(poster=self.poster), now=NOW)
        reopened = sqlite3.connect(platform)
        try:
            survived = reopened.execute("SELECT COUNT(*) FROM work_items").fetchone()[0]
        finally:
            reopened.close()
        self.assertEqual(survived, 1)
        self.assertEqual(self._events(), 0)
        snapshot = [_record("task-gap")]
        report = compensate(self.engine, snapshot, now=NOW)
        self.assertIs(report["zero_loss"], False)
        self.assertFalse(report["posted"])
        self.assertFalse(report["pump_started"])
        self.assertFalse(report["real_trigger"])
        self.assertEqual(report["enqueued"], 1)
        self.assertEqual(report["duplicates"], 0)
        self.assertEqual(self._events(), 1)
        self.assertEqual(self.poster.calls, [])
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            pumped = pump_unarmed(self.engine, now=NOW + 1)
        self.assertEqual(pumped["results"], [])
        self.assertEqual(self.poster.calls, [])
        replay = compensate(self.engine, snapshot, now=NOW + 2)
        self.assertEqual(replay["enqueued"], 0)
        self.assertEqual(replay["duplicates"], 1)
        self.assertEqual(self._events(), 1)
        omitted = compensate(self.engine, [], now=NOW + 3)
        self.assertEqual(omitted["enqueued"], 0)
        self.assertEqual(omitted["duplicates"], 0)
        self.assertEqual(self._events(), 1)
        self.assertEqual(self.store.pending()["unpublished"], 0)

    def test_crash_before_publish_mark_is_a_duplicate_and_stays_unarmed(self):
        record_committed(self.store, [_record("task-mark")], now=NOW)

        def boom(row_id, now):
            raise RuntimeError("crash before publish mark")

        self.store._mark_published = boom
        with self.assertRaises(RuntimeError):
            drain_unarmed(self.store, self.engine, now=NOW)
        self.assertEqual(self.store.pending()["unpublished"], 1)
        self.assertEqual(self._events(), 1)
        del self.store._mark_published
        again = drain_unarmed(self.store, self.engine, now=NOW + 1)
        self.assertEqual(again["duplicates"], 1)
        self.assertEqual(again["enqueued"], 0)
        self.assertFalse(again["posted"])
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            pumped = pump_unarmed(self.engine, now=NOW + 2)
        self.assertEqual(pumped["results"], [])
        self.assertEqual(self.poster.calls, [])

    def test_authorized_trigger_is_not_pumped(self):
        self.engine.authorize_trigger(AGENT, "https://trigger.test/wake", now=NOW)
        calls = len(self.poster.calls)
        with self.assertRaises(ProducerError):
            pump_unarmed(self.engine, now=NOW)
        self.assertEqual(self.poster.calls, [])
        self.assertEqual(len(self.poster.calls), calls)

    def test_seam_refuses_the_platform_database_and_stays_generic(self):
        refused = os.path.join(self.tmp, "v5.db")
        with self.assertRaises(ProducerError):
            ProducerStore(refused)
        with open(os.path.join(ROOT, "wake_wire.py"), encoding="utf-8") as handle:
            source = handle.read()
        lowered = source.lower()
        self.assertNotIn("manus", lowered)
        self.assertNotIn("bearer", lowered)
        self.assertNotIn("catch hook", lowered)
        self.assertNotIn("catch_hook", lowered)
        tree = ast.parse(source)
        imported = []
        for node in ast.walk(tree):
            if isinstance(node, ast.Import):
                imported.extend(alias.name for alias in node.names)
            elif isinstance(node, ast.ImportFrom) and node.module:
                imported.append(node.module)
        self.assertFalse(any(item.split(".")[0] in ("v5_platform", "v5_seats", "urllib")
                             for item in imported))
        self.assertNotIn("authorize_trigger", source)
        self.assertNotIn("zero_loss=True", source)
        self.assertNotIn('"zero_loss": True', source)


if __name__ == "__main__":
    unittest.main()
