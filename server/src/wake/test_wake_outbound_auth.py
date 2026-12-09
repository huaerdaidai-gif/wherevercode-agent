"""Mock proof for bearer auth and the local per-seat send caps.

No live socket, no Trigger create, no quota purchase. The wake file is
temporary. Core sources stay free of the vendor scheme name.
"""

from __future__ import annotations

import json
import os
import shutil
import tempfile
import unittest
from unittest import mock

import wake_adapters.manus_sample as sample
from agent_wake import AgentWakeEngine, WebhookTransport, register_webhook_agent, sign_webhook
from wake_adapters.outbound_auth import (
    AUTH_MODES,
    apply_auth_mode,
    classify_request,
    set_delivery_caps,
)
from wake_call_contract import ContractError

ROOT = os.path.dirname(os.path.abspath(__file__))
# Package layout: wake files live in src/wake/ (ROOT); the platform
# sources they pin against live one level up, in src/.
PLATFORM_ROOT = os.path.dirname(ROOT)
EXAMPLE = os.path.join(ROOT, "docs", "agents", "manus.example.json")
SECRET = "alpha-test-secret-0001"
TOKEN = "mock-token-not-real"
NOW = 1_700_000_000.0
CORE = ("agent_wake.py", "wake_call_contract.py", "wake_producer.py")


class Recorder:
    def __init__(self):
        self.calls = []

    def __call__(self, url, body, headers):
        self.calls.append({"url": url, "body": body, "headers": dict(headers)})
        return 204, b""


def _receipt(secret, event_id, credits, now):
    doc = {
        "credits": credits,
        "event_id": event_id,
        "result_ref": "r1",
        "status": "completed",
    }
    body = json.dumps(doc, sort_keys=True, separators=(",", ":")).encode("utf-8")
    stamp = str(int(now))
    return body, stamp, sign_webhook(secret, stamp, body)


def _task(task_id):
    return {
        "task_id": task_id,
        "assignee_id": "manus",
        "dispatch_route": "claim",
        "kind": "work",
        "channel_id": "chan-1",
    }


class OutboundAuthAndCapsTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="wake-auth-")
        self.poster = Recorder()
        self.engine = AgentWakeEngine(
            os.path.join(self.tmp, "wake.db"),
            transport=WebhookTransport(poster=self.poster),
            now=NOW,
        )

    def tearDown(self):
        self.engine.close()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _engine(self, name, poster):
        return AgentWakeEngine(
            os.path.join(self.tmp, name),
            transport=WebhookTransport(poster=poster),
            now=NOW,
        )

    def _prepare(self, engine, *, concurrency=1, credits="unavailable",
                 credit_limit=None, rate_limit=10, window_seconds=60,
                 daily_budget=5, budget_window_seconds=86400, token=TOKEN):
        with open(EXAMPLE, encoding="utf-8") as handle:
            config = json.load(handle)
        self.assertEqual(config["auth_mode"], "bearer")
        self.assertFalse(config["trigger_authorized"])
        config["max_concurrency"] = concurrency
        config["credits"] = credits
        if credit_limit is not None:
            config["credit_limit"] = credit_limit
        register_webhook_agent(engine, config, SECRET, now=NOW)
        shown = sample.configure_manus_target(
            engine,
            rate_limit=rate_limit,
            window_seconds=window_seconds,
            daily_budget=daily_budget,
            budget_window_seconds=budget_window_seconds,
            now=NOW,
        )
        self.assertEqual(shown["auth_mode"], "bearer")
        self.assertFalse(shown["hmac_on_same_request"])
        self.assertTrue(shown["caps_persistent"])
        self.assertTrue(shown["caps_parallel_to_credits"])
        self.assertEqual(shown["over_limit"], "hold_and_audit")
        self.assertFalse(shown["budget_is_verified_balance"])
        self.assertEqual(engine.outbound_status("manus")["auth_mode"], "opaque_header")
        return sample.set_manus_authorization_bearer(engine, token, now=NOW)

    def _assign(self, engine, task_id, now=NOW):
        return sample.on_manus_task_assigned(
            engine, _task(task_id), inserted=True, now=now)

    def _pump(self, engine, now=NOW):
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            return engine.pump(now=now)

    def test_modes_are_exclusive_and_the_token_stays_out_of_logs(self):
        self.assertEqual(AUTH_MODES, ("hmac", "bearer"))
        with self.assertRaises(ContractError):
            classify_request({
                "Authorization": "Bearer " + TOKEN,
                "X-Webhook-Signature": "sha256=abcd",
            })
        with self.assertRaises(ContractError):
            apply_auth_mode(self.engine, "manus", "hmac", token=TOKEN)
        self.engine.register_agent(
            "agent-hmac", webhook_url="https://trigger.test/hmac",
            secret=SECRET, trigger_authorized=False, max_concurrency=2, now=NOW)
        self.engine.register_agent(
            "agent-bearer", webhook_url="https://trigger.test/bearer",
            secret=SECRET, trigger_authorized=False, max_concurrency=2, now=NOW)
        apply_auth_mode(self.engine, "agent-hmac", "hmac", now=NOW)
        bearer = apply_auth_mode(
            self.engine, "agent-bearer", "bearer", token=TOKEN, now=NOW)
        self.assertEqual(bearer["auth_mode"], "bearer")
        self.assertNotIn(TOKEN, json.dumps(bearer))
        self.assertNotIn("Bearer", json.dumps(bearer))
        with self.assertRaises(ContractError):
            apply_auth_mode(self.engine, "agent-bearer", "bearer", token="Bearer " + TOKEN)
        self.engine.ingest_task(
            task_id="task-hmac", target_agent_id="agent-hmac", kind="dispatch", now=NOW)
        self.engine.ingest_task(
            task_id="task-bearer", target_agent_id="agent-bearer", kind="dispatch",
            payload={"task_id": "task-bearer", "channel_id": "chan-1"}, now=NOW)
        self._pump(self.engine)
        self.assertEqual(self.poster.calls, [])
        self.engine.authorize_trigger("agent-hmac", "https://trigger.test/hmac", now=NOW)
        self.engine.authorize_trigger(
            "agent-bearer", "https://trigger.test/bearer", now=NOW)
        self._pump(self.engine)
        by_url = {call["url"]: call for call in self.poster.calls}
        self.assertEqual(classify_request(by_url["https://trigger.test/hmac"]["headers"]), "hmac")
        self.assertEqual(
            classify_request(by_url["https://trigger.test/bearer"]["headers"]), "bearer")
        hmac_headers = by_url["https://trigger.test/hmac"]["headers"]
        bearer_headers = by_url["https://trigger.test/bearer"]["headers"]
        self.assertNotIn("Authorization", hmac_headers)
        self.assertNotIn("X-Webhook-Signature", bearer_headers)
        self.assertNotIn("X-Webhook-Timestamp", bearer_headers)
        self.assertEqual(bearer_headers["Authorization"], "Bearer " + TOKEN)
        body = json.loads(by_url["https://trigger.test/bearer"]["body"].decode("utf-8"))
        self.assertEqual(set(body), {"event_id", "channel_id", "task_id", "target_id"})
        self.assertNotIn(TOKEN, by_url["https://trigger.test/bearer"]["body"].decode("utf-8"))
        leaked = json.dumps(self.engine.audit(limit=80))
        leaked += json.dumps(self.engine.outbound_status("agent-bearer"))
        self.assertNotIn(TOKEN, leaked)
        transport_rows = [
            row for row in self.engine.audit(limit=80) if row["action"] == "transport"
        ]
        self.assertEqual(len(transport_rows), 2)
        for row in transport_rows:
            self.assertIn("http=204", row["detail"])
            self.assertTrue(row["event_id"])
            self.assertNotIn(TOKEN, row["detail"])
        refused = WebhookTransport(poster=self.poster).send(
            "https://trigger.test/hmac", SECRET,
            {"event_id": "wev_x", "kind": "dispatch", "target_agent_id": "agent-hmac",
             "source_agent_id": "system", "source_ref": "task:x", "seq": 1,
             "created_at": NOW, "payload": "{}"},
            NOW,
            {"payload_mode": "signed", "auth_mode": "hmac",
             "header_name": "Authorization", "header_value": "Bearer " + TOKEN})
        self.assertEqual(refused["error"], "auth_mode_mismatch")
        self.assertEqual(len(self.poster.calls), 2)

    def test_bearer_seat_can_switch_back_to_hmac_without_mixing(self):
        self.engine.register_agent(
            "agent-switch", webhook_url="https://trigger.test/switch",
            secret=SECRET, trigger_authorized=True, max_concurrency=2,
            max_calls=5, now=NOW)
        apply_auth_mode(self.engine, "agent-switch", "bearer", token=TOKEN, now=NOW)
        self.engine.ingest_task(
            task_id="task-bearer", target_agent_id="agent-switch", kind="dispatch",
            payload={"task_id": "task-bearer"}, now=NOW)
        self._pump(self.engine)
        self.assertEqual(classify_request(self.poster.calls[0]["headers"]), "bearer")
        apply_auth_mode(self.engine, "agent-switch", "hmac", now=NOW)
        self.engine.ingest_task(
            task_id="task-hmac", target_agent_id="agent-switch", kind="dispatch", now=NOW)
        self._pump(self.engine, now=NOW + 1)
        self.assertEqual(classify_request(self.poster.calls[1]["headers"]), "hmac")
        self.assertNotIn("Authorization", self.poster.calls[1]["headers"])
        self.assertNotIn(TOKEN, json.dumps(self.poster.calls[1]["headers"]))

    def test_rate_cap_holds_audits_and_survives_reopen(self):
        path = os.path.join(self.tmp, "rate.db")
        engine = self._engine("rate.db", self.poster)
        try:
            self._prepare(engine, concurrency=2, rate_limit=1, daily_budget=5)
            self._assign(engine, "task-rate-1")
            self._assign(engine, "task-rate-2")
            self._pump(engine)
            self.assertEqual(self.poster.calls, [])
            engine.authorize_trigger("manus", "https://trigger.test/wake", now=NOW)
            sent = self._pump(engine)
            self.assertEqual(len(sent), 1)
            self.assertEqual(len(self.poster.calls), 1)
            self.assertEqual(classify_request(self.poster.calls[0]["headers"]), "bearer")
            self.assertIn("window held; not sent", json.dumps(engine.audit(limit=40)))
        finally:
            engine.close()
        revived = AgentWakeEngine(
            path, transport=WebhookTransport(poster=self.poster), now=NOW + 1)
        try:
            self._pump(revived, now=NOW + 1)
            self.assertEqual(len(self.poster.calls), 1)
            self.assertIn("window held; not sent", json.dumps(revived.audit(limit=40)))
            self._pump(revived, now=NOW + 60)
            self.assertEqual(len(self.poster.calls), 2)
            self.assertEqual(classify_request(self.poster.calls[1]["headers"]), "bearer")
        finally:
            revived.close()

    def test_daily_cap_holds_audits_and_survives_reopen(self):
        path = os.path.join(self.tmp, "daily.db")
        poster = Recorder()
        engine = self._engine("daily.db", poster)
        try:
            self._prepare(engine, concurrency=2, rate_limit=10, daily_budget=1)
            self._assign(engine, "task-day-1")
            held = self._assign(engine, "task-day-2")
            engine.authorize_trigger("manus", "https://trigger.test/wake", now=NOW)
            sent = self._pump(engine)
            self.assertEqual(len(sent), 1)
            self.assertEqual(engine.event(held["event_id"])["state"], "queued")
        finally:
            engine.close()
        revived = AgentWakeEngine(
            path, transport=WebhookTransport(poster=poster), now=NOW + 30)
        try:
            self._pump(revived, now=NOW + 30)
            self.assertEqual(len(poster.calls), 1)
            text = json.dumps(revived.audit(limit=40))
            self.assertIn("daily budget held; not sent", text)
            self.assertNotIn(TOKEN, text)
            self.assertEqual(revived.quota("manus")["credits"], "unknown")
        finally:
            revived.close()

    def test_credits_block_still_stops_when_the_local_budget_remains(self):
        poster = Recorder()
        engine = self._engine("credits.db", poster)
        try:
            self._prepare(
                engine, concurrency=2, credits="metered", credit_limit=1,
                rate_limit=10, daily_budget=5)
            first = self._assign(engine, "task-credit-1")
            engine.authorize_trigger("manus", "https://trigger.test/wake", now=NOW)
            sent = self._pump(engine)
            self.assertEqual(len(sent), 1)
            body, stamp, signature = _receipt(SECRET, first["event_id"], 1, NOW + 1)
            done = engine.accept_receipt("manus", body, stamp, signature, now=NOW + 1)
            self.assertEqual(done["state"], "completed")
            self.assertEqual(engine.quota("manus")["credits"], 1)
            second = self._assign(engine, "task-credit-2", now=NOW + 2)
            self._pump(engine, now=NOW + 2)
            self.assertEqual(len(poster.calls), 1)
            self.assertEqual(engine.event(second["event_id"])["state"], "queued")
            self.assertNotIn(
                "daily budget held; not sent",
                json.dumps(engine.audit(limit=40)))
            self.assertEqual(engine.outbound_status("manus")["daily_budget"], 5)
        finally:
            engine.close()

    def test_docs_name_the_knobs_and_core_stays_generic(self):
        runbook = os.path.join(ROOT, "docs", "AGENT_WAKE_CONFIG_RUNBOOK.md")
        with open(runbook, encoding="utf-8") as handle:
            text = handle.read()
        for phrase in (
            "auth_mode",
            "Authorization: Bearer",
            "window held; not sent",
            "daily budget held; not sent",
            "不创建 Trigger",
            "channel_webhooks",
            "set_delivery_caps",
        ):
            self.assertIn(phrase, text)
        with open(os.path.join(PLATFORM_ROOT, "v5_platform.py"), encoding="utf-8") as handle:
            platform = handle.read()
        self.assertNotIn("agent_wake", platform)
        self.assertNotIn("outbound_auth", platform)
        with open(os.path.join(ROOT, "wake_adapters", "outbound_auth.py"),
                  encoding="utf-8") as handle:
            adapter = handle.read()
        self.assertNotIn("channel_webhooks", adapter)
        self.assertNotIn("v5_platform", adapter)
        for name in CORE:
            with open(os.path.join(ROOT, name), encoding="utf-8") as handle:
                lowered = handle.read().lower()
            self.assertNotIn("bearer", lowered, name)
            self.assertNotIn("manus", lowered, name)
        with self.assertRaises(ContractError):
            set_delivery_caps(self.engine, "missing", rate_limit=True, daily_budget=1)


if __name__ == "__main__":
    unittest.main()
