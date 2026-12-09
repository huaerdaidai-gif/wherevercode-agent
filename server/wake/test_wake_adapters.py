"""Two mock adapters on the unchanged wake scheduler.

The HTTP mock and the poll-claim mock register through the public
transport hook. Lease, dedup, budget, unknown, and receipt stay in
``agent_wake``. Neither mock opens a socket. Live triggers stay off
unless a test turns one on.
"""

from __future__ import annotations

import ast
import inspect
import os
import shutil
import tempfile
import unittest
from unittest import mock

import json

from agent_wake import AgentWakeEngine, WakeConfigError, sign_webhook
from wake_adapters.mock_http import MockHttpAdapter
from wake_adapters.mock_poll import MockPollAdapter
from wake_call_contract import compensate_committed, loss_window, on_task_committed

ROOT = os.path.dirname(os.path.abspath(__file__))
# Package layout: wake files live in src/wake/ (ROOT); the platform
# sources they pin against live one level up, in src/.
PLATFORM_ROOT = os.path.dirname(ROOT)
HTTP_SECRET = "http-mock-secret-0001"
POLL_SECRET = "poll-mock-secret-0001"
NOW = 1_700_000_000.0
BANNED = ("manus", "bearer", "catch hook", "catch_hook")
CORE_FILES = ("agent_wake.py", "wake_call_contract.py")


def _receipt(secret, event_id, status="completed", now=NOW):
    body = (
        '{"event_id":"%s","status":"%s"}' % (event_id, status)
    ).encode("utf-8")
    stamp = str(int(now))
    return body, stamp, sign_webhook(secret, stamp, body)


class TwoMockAdaptersTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="wake-adapters-")
        self.engine = AgentWakeEngine(os.path.join(self.tmp, "wake.db"), now=NOW)
        self.http = MockHttpAdapter()
        self.poll = MockPollAdapter()
        self.pump_source = inspect.getsource(AgentWakeEngine.pump)
        self.lease_source = inspect.getsource(AgentWakeEngine._lease_batch)
        self.receipt_source = inspect.getsource(AgentWakeEngine.accept_receipt)

    def tearDown(self):
        self.engine.close()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_core_has_no_vendor_fields_and_capabilities_start_closed(self):
        for name in CORE_FILES:
            with open(os.path.join(ROOT, name), encoding="utf-8") as handle:
                source = handle.read()
            lowered = source.lower()
            for banned in BANNED:
                self.assertNotIn(banned, lowered, name)
            tree = ast.parse(source)
            imported = []
            for node in ast.walk(tree):
                if isinstance(node, ast.Import):
                    imported.extend(alias.name for alias in node.names)
                elif isinstance(node, ast.ImportFrom) and node.module:
                    imported.append(node.module)
            self.assertFalse(any(item.startswith("wake_adapters") for item in imported))
        catalog = {row["name"]: row for row in self.engine.transport_capabilities()}
        for name in ("http_api", "hand", "cli", "message_bridge", "poll_claim"):
            self.assertFalse(catalog[name]["registered"])
            self.assertFalse(catalog[name]["live_default"])
            self.assertFalse(catalog[name]["built_in"])
        self.assertTrue(catalog["webhook"]["registered"])
        self.assertFalse(catalog["webhook"]["live_default"])
        with self.assertRaises(WakeConfigError):
            self.engine.register_agent(
                "agent-poll", webhook_url="http://mock-poll.test/claim",
                secret=POLL_SECRET, transport="poll_claim", now=NOW)

    def test_two_mocks_plug_in_without_touching_the_scheduler(self):
        self.http.register_target(
            self.engine, "agent-http", HTTP_SECRET, now=NOW)
        self.poll.register_target(
            self.engine, "agent-poll", POLL_SECRET, now=NOW)
        self.assertFalse(self.engine.quota("agent-http")["trigger_authorized"])
        self.assertFalse(self.engine.quota("agent-poll")["trigger_authorized"])
        self.engine.ingest_task(
            task_id="task-http", target_agent_id="agent-http", kind="dispatch", now=NOW)
        self.engine.ingest_task(
            task_id="task-poll", target_agent_id="agent-poll", kind="dispatch", now=NOW)
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            self.assertEqual(self.engine.pump(now=NOW), [])
        self.assertEqual(self.http.attempts, [])
        self.assertEqual(self.poll.claims, [])

        self.engine.authorize_trigger(
            "agent-http", "http://mock-http.test/wake", now=NOW)
        self.engine.authorize_trigger(
            "agent-poll", "http://mock-poll.test/claim", now=NOW)
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            pumped = self.engine.pump(now=NOW)
        by_target = {row["target_agent_id"]: row for row in pumped}
        self.assertEqual(by_target["agent-http"]["state"], "pending")
        self.assertEqual(by_target["agent-poll"]["state"], "pending")
        self.assertFalse(by_target["agent-http"]["slot_held"])
        self.assertFalse(by_target["agent-poll"]["slot_held"])
        self.assertEqual(self.http.attempts[0]["shape"], "http")
        self.assertEqual(self.poll.claims[0]["shape"], "poll_claim")
        self.assertFalse(self.poll.claims[0]["claimed"])
        self.assertIsNotNone(self.poll.claim(self.poll.claims[0]["event_id"]))
        self.assertEqual(self.engine.held_slots("agent-poll"), 0)

        again = self.engine.ingest_task(
            task_id="task-http", target_agent_id="agent-http", kind="dispatch", now=NOW + 1)
        self.assertTrue(again["duplicate"])
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            self.engine.pump(now=NOW + 1)
        self.assertEqual(len(self.http.attempts), 1)

        body, stamp, signature = _receipt(POLL_SECRET, by_target["agent-poll"]["event_id"])
        done = self.engine.accept_receipt(
            "agent-poll", body, stamp, signature, now=NOW + 2)
        self.assertEqual(done["state"], "completed")
        self.assertEqual(self.engine.held_slots("agent-poll"), 0)
        self.assertEqual(inspect.getsource(AgentWakeEngine.pump), self.pump_source)
        self.assertEqual(inspect.getsource(AgentWakeEngine._lease_batch), self.lease_source)
        self.assertEqual(inspect.getsource(AgentWakeEngine.accept_receipt), self.receipt_source)
        catalog = {row["name"]: row for row in self.engine.transport_capabilities()}
        self.assertTrue(catalog["http_api"]["registered"])
        self.assertTrue(catalog["poll_claim"]["registered"])
        self.assertFalse(catalog["message_bridge"]["registered"])
        self.assertFalse(catalog["hand"]["registered"])

    def test_failed_transport_goes_pending_and_frees_slot(self):
        self.poll.register_target(
            self.engine, "agent-poll", POLL_SECRET,
            trigger_authorized=True, max_concurrency=1, now=NOW)
        created = self.engine.ingest_task(
            task_id="task-unknown", target_agent_id="agent-poll", kind="dispatch", now=NOW)

        def explode(event, target):
            raise TimeoutError("down")

        self.engine.register_transport("poll_claim", explode)
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            outcome = self.engine.pump(now=NOW)
            held = self.engine.ingest_task(
                task_id="task-held", target_agent_id="agent-poll", kind="dispatch", now=NOW + 1)
            # A failed transport releases the slot, so the queued
            # sibling is delivered by the next pump instead of being
            # blocked behind the failed wake.
            second = self.engine.pump(now=NOW + 1)
        self.assertEqual(outcome[0]["state"], "pending")
        self.assertEqual(outcome[0]["event_id"], created["event_id"])
        self.assertFalse(outcome[0]["slot_held"])
        self.assertEqual(self.engine.event(held["event_id"])["state"], "pending")
        self.assertEqual(len(second), 1)
        self.assertEqual(second[0]["event_id"], held["event_id"])
        self.assertEqual(self.engine.held_slots("agent-poll"), 0)
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            self.assertEqual(self.engine.pump(now=NOW + 2), [])
        self.assertEqual(self.engine.event(created["event_id"])["state"], "pending")

    def _task(self, task_id, agent_id):
        return {
            "task_id": task_id,
            "assignee_id": agent_id,
            "dispatch_route": "claim",
            "kind": "work",
            "round": 1,
            "state": "queued",
            "title": "adapter check",
            "project_id": "proj-1",
        }

    def test_both_mocks_register_deliver_and_receipt_end_to_end(self):
        self.assertIs(loss_window()["zero_loss"], False)
        self.http.register_target(
            self.engine, "agent-http", HTTP_SECRET, now=NOW)
        self.poll.register_target(
            self.engine, "agent-poll", POLL_SECRET, now=NOW)
        http_queued = on_task_committed(
            self.engine, self._task("task-http", "agent-http"),
            inserted=True, now=NOW)
        self.assertTrue(http_queued["accepted"])
        self.assertFalse(http_queued["posted"])
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            self.assertEqual(self.engine.pump(now=NOW), [])
        self.assertEqual(self.http.attempts, [])
        self.assertEqual(self.poll.claims, [])

        # The poll task's platform commit survived. The enqueue did not.
        gap = compensate_committed(self.engine, [{
            "op": "task",
            "task": self._task("task-poll", "agent-poll"),
            "inserted": True,
        }], now=NOW)
        self.assertIs(gap["zero_loss"], False)
        self.assertFalse(gap["posted"])
        self.assertEqual(gap["enqueued"], 1)
        self.assertEqual(self.poll.claims, [])

        self.engine.authorize_trigger(
            "agent-http", "http://mock-http.test/wake", now=NOW)
        self.engine.authorize_trigger(
            "agent-poll", "http://mock-poll.test/claim", now=NOW)
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            pumped = self.engine.pump(now=NOW + 1)
        by_target = {row["target_agent_id"]: row for row in pumped}
        self.assertEqual(by_target["agent-http"]["state"], "pending")
        self.assertEqual(by_target["agent-poll"]["state"], "pending")
        self.assertEqual(self.http.attempts[0]["shape"], "http")
        self.assertEqual(self.poll.claims[0]["shape"], "poll_claim")
        self.assertEqual(self.engine.held_slots("agent-http"), 0)
        self.assertEqual(self.engine.held_slots("agent-poll"), 0)

        for agent_id, secret in (("agent-http", HTTP_SECRET), ("agent-poll", POLL_SECRET)):
            body, stamp, signature = _receipt(
                secret, by_target[agent_id]["event_id"], now=NOW + 2)
            done = self.engine.accept_receipt(
                agent_id, body, stamp, signature, now=NOW + 2)
            self.assertEqual(done["state"], "completed")
            self.assertEqual(self.engine.held_slots(agent_id), 0)

        again = compensate_committed(self.engine, [
            {"op": "task", "task": self._task("task-http", "agent-http"), "inserted": True},
            {"op": "task", "task": self._task("task-poll", "agent-poll"), "inserted": True},
        ], now=NOW + 3)
        self.assertEqual(again["enqueued"], 0)
        self.assertEqual(again["duplicates"], 2)
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            self.engine.pump(now=NOW + 3)
        self.assertEqual(len(self.http.attempts), 1)
        self.assertEqual(len(self.poll.claims), 1)

    def test_config_boundary_is_the_same_for_both_transports(self):
        self.http.register_target(
            self.engine, "agent-http", HTTP_SECRET, now=NOW)
        self.poll.register_target(
            self.engine, "agent-poll", POLL_SECRET, now=NOW)
        profile = {
            "payload_mode": "minimal",
            "auth_mode": "opaque_header",
            "header_name": "X-Wake-Auth",
            "header_value": "opaque-value-not-a-vendor-token",
            "rate_limit": 5,
            "window_seconds": 60,
            "daily_budget": 3,
            "budget_window_seconds": 86400,
            "structured_mentions": True,
            "allowlist": ["agent-http", "agent-poll"],
        }
        for agent_id in ("agent-http", "agent-poll"):
            view = self.engine.set_outbound_profile(agent_id, profile, now=NOW)
            self.assertEqual(view["payload_mode"], "minimal")
            self.assertEqual(view["auth_mode"], "opaque_header")
            self.assertTrue(view["auth_header_set"])
            self.assertNotIn("header_value", view)
            self.assertNotIn("opaque-value-not-a-vendor-token", json.dumps(view))
        with self.assertRaises(WakeConfigError):
            self.engine.set_outbound_profile(
                "agent-http", {"vendor_product": "sample"}, now=NOW)
        with self.assertRaises(WakeConfigError):
            self.engine.set_outbound_profile(
                "agent-poll", {"auth_mode": "signed_header_scheme"}, now=NOW)
        with self.assertRaises(WakeConfigError):
            self.engine.register_transport("mcp", lambda event, target: None)
        with self.assertRaises(WakeConfigError):
            self.engine.register_agent(
                "agent-closed", webhook_url="http://mock-hand.test/in",
                secret=HTTP_SECRET, transport="hand", now=NOW)
        catalog = {row["name"]: row for row in self.engine.transport_capabilities()}
        self.assertFalse(catalog["http_api"]["live_default"])
        self.assertFalse(catalog["poll_claim"]["live_default"])
        self.assertFalse(catalog["hand"]["registered"])


if __name__ == "__main__":
    unittest.main()
