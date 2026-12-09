"""Call-contract tests for the reused wake engine on main 2dd39d73.

Temporary database and an in-process poster. No production file, no live
webhook, no network.
"""

from __future__ import annotations

import ast
import json
import os
import shutil
import tempfile
import unittest
from unittest import mock

import wake_adapters.manus_sample as sample
import wake_call_contract as contract
from agent_wake import (
    PLATFORM_HOOKS,
    AgentWakeEngine,
    WebhookTransport,
    register_webhook_agent,
)
from wake_call_contract import (
    ContractError,
    compensate_committed,
    loss_window,
    on_message_committed,
    on_review_committed,
    on_round_opened,
    on_task_committed,
    pin_core_sources,
    skip_site,
    superseded_rework_hook,
    was_inserted,
)

ROOT = os.path.dirname(os.path.abspath(__file__))
# Package layout: wake files live in src/wake/ (ROOT); the platform
# sources they pin against live one level up, in src/.
PLATFORM_ROOT = os.path.dirname(ROOT)
AGENT = "agent-alpha"
SECRET = "alpha-test-secret-0001"
NOW = 1_700_000_000.0
EXAMPLE = os.path.join(ROOT, "docs", "agents", "manus.example.json")


class Boom:
    def __init__(self):
        self.calls = []

    def __call__(self, url, body, headers):
        self.calls.append(url)
        raise OSError("poster must not be a live webhook")


class Recorder:
    def __init__(self):
        self.calls = []

    def __call__(self, url, body, headers):
        self.calls.append({"url": url, "body": body, "headers": dict(headers)})
        return 204, b""


def _task(task_id="task-1", route="claim", kind="work", assignee=AGENT, round_no=1,
          state="queued"):
    return {
        "task_id": task_id,
        "assignee_id": assignee,
        "dispatch_route": route,
        "kind": kind,
        "round": round_no,
        "state": state,
        "title": "wake check",
        "project_id": "proj-1",
    }


class CallContractTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="wake-contract-")
        self.http = Boom()
        self.engine = AgentWakeEngine(
            os.path.join(self.tmp, "wake.db"),
            transport=WebhookTransport(poster=self.http),
            now=NOW,
        )
        with open(EXAMPLE, encoding="utf-8") as handle:
            config = json.load(handle)
        config["agent_id"] = AGENT
        register_webhook_agent(self.engine, config, SECRET, now=NOW)

    def tearDown(self):
        self.engine.close()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def test_default_registration_is_closed_and_pump_does_not_post(self):
        quota = self.engine.quota(AGENT)
        self.assertFalse(quota["trigger_authorized"])
        result = on_task_committed(
            self.engine, _task(), inserted=True, now=NOW)
        self.assertTrue(result["accepted"])
        self.assertFalse(result["posted"])
        self.assertEqual(self.engine.pump(now=NOW), [])
        self.assertEqual(self.http.calls, [])
        self.assertEqual(self.engine.quota(AGENT)["calls_started"], 0)
        self.assertEqual(self.engine.event(result["event_id"])["state"], "queued")
        blob = json.dumps(result) + json.dumps(self.engine.audit(limit=50))
        self.assertNotIn(SECRET, blob)

    def test_replay_and_app_route_do_not_enqueue(self):
        self.assertFalse(was_inserted("task-1", "task-1"))
        self.assertTrue(was_inserted(None, "task-1"))
        replay = on_task_committed(
            self.engine, _task(), inserted=was_inserted("task-1", "task-1"), now=NOW)
        self.assertEqual(replay["reason"], "not_inserted")
        app = on_task_committed(
            self.engine, _task("task-app", route="app"), inserted=True, now=NOW)
        self.assertEqual(app["reason"], "seat_outbox")
        self.assertIsNone(app["event_id"])
        pack = on_task_committed(
            self.engine, _task("task-pack", kind="pack"), inserted=True, now=NOW)
        self.assertEqual(pack["reason"], "kind")
        self.assertEqual(self.engine.pump(now=NOW), [])
        self.assertEqual(self.http.calls, [])

    def test_same_task_is_idempotent_and_unknown_agent_is_reported(self):
        first = on_task_committed(self.engine, _task(), inserted=True, now=NOW)
        second = on_task_committed(self.engine, _task(), inserted=True, now=NOW)
        self.assertFalse(first["duplicate"])
        self.assertTrue(second["duplicate"])
        self.assertEqual(first["event_id"], second["event_id"])
        missing = on_task_committed(
            self.engine, _task("task-x", assignee="nobody-yet"), inserted=True, now=NOW)
        self.assertFalse(missing["accepted"])
        self.assertEqual(missing["reason"], "unknown_agent")
        self.assertFalse(missing["posted"])
        bad = on_task_committed(
            self.engine, _task("has space"), inserted=True, now=NOW)
        self.assertEqual(bad["reason"], "wake_error")
        self.assertEqual(bad["error"], "WakeRouteError")

    def test_review_mention_and_round_follow_the_main_rules(self):
        review = on_review_committed(
            self.engine, _task("rev-1", kind="review"), inserted=True, now=NOW)
        self.assertEqual(self.engine.event(review["event_id"])["kind"], "review")
        mentioned = on_message_committed(self.engine, {
            "message_id": "msg-1",
            "channel_id": "chan-1",
            "sender_id": "owner",
            "text": "请看 @" + AGENT,
        }, now=NOW)
        self.assertTrue(mentioned[0]["accepted"])
        self.assertEqual(self.engine.event(mentioned[0]["event_id"])["kind"], "mention")
        quoted = on_message_committed(self.engine, {
            "message_id": "msg-2",
            "channel_id": "chan-1",
            "sender_id": "owner",
            "text": "> @" + AGENT + "\n普通句子",
        }, now=NOW)
        self.assertEqual(quoted, [])
        inbound = on_message_committed(self.engine, {
            "message_id": "msg-3",
            "channel_id": "chan-1",
            "sender_id": "owner",
            "text": "@" + AGENT,
            "source": "webhook:inbound",
        }, now=NOW)
        self.assertEqual(inbound[0]["reason"], "suppressed_source")

        opened = on_round_opened(
            self.engine,
            _task("task-1", state="reviewing", round_no=1),
            _task("task-1", state="queued", round_no=2),
            now=NOW,
        )
        self.assertEqual(self.engine.event(opened["event_id"])["kind"], "rework")
        again = on_round_opened(
            self.engine,
            _task("task-1", state="reviewing", round_no=1),
            _task("task-1", state="queued", round_no=2),
            now=NOW,
        )
        self.assertTrue(again["duplicate"])
        flag = on_round_opened(
            self.engine,
            _task("task-2", state="claimed", round_no=1),
            _task("task-2", state="claimed", round_no=1),
            now=NOW,
        )
        self.assertEqual(flag["reason"], "flag_only")
        app_round = on_round_opened(
            self.engine,
            _task("task-3", route="app", state="reviewing", round_no=1),
            _task("task-3", route="app", state="queued", round_no=2),
            now=NOW,
        )
        self.assertEqual(app_round["reason"], "seat_outbox")
        self.engine.revoke(AGENT, now=NOW)
        blocked = on_task_committed(
            self.engine, _task("task-4"), inserted=True, now=NOW)
        self.assertEqual(blocked["reason"], "revoked")
        self.assertEqual(self.http.calls, [])

    def test_call_budget_still_holds_when_a_trigger_is_armed(self):
        posted = Recorder()
        armed = AgentWakeEngine(
            os.path.join(self.tmp, "armed.db"),
            transport=WebhookTransport(poster=posted),
            now=NOW,
        )
        try:
            armed.register_agent(
                AGENT, webhook_url="https://wake.test/hook", secret=SECRET,
                max_concurrency=1, max_calls=1, timeout_seconds=30,
                trigger_authorized=True, now=NOW)
            one = on_task_committed(armed, _task("one"), inserted=True, now=NOW)
            two = on_task_committed(armed, _task("two"), inserted=True, now=NOW)
            first = armed.pump(now=NOW)
            second = armed.pump(now=NOW + 1)
            self.assertEqual(len(posted.calls), 1)
            self.assertEqual(len(first), 1)
            self.assertEqual(second, [])
            self.assertEqual(armed.quota(AGENT)["calls_started"], 1)
            self.assertEqual(armed.event(one["event_id"])["state"], "pending")
            self.assertEqual(armed.event(two["event_id"])["state"], "queued")
            self.assertEqual(armed.pump(now=NOW + 2), [])
            self.assertEqual(len(posted.calls), 1)
            failed = Recorder()

            def explode(url, body, headers):
                failed.calls.append(url)
                raise OSError("down")

            broken = AgentWakeEngine(
                os.path.join(self.tmp, "broken.db"),
                transport=WebhookTransport(poster=explode),
                now=NOW,
            )
            try:
                broken.register_agent(
                    AGENT, webhook_url="https://wake.test/hook", secret=SECRET,
                    max_concurrency=1, max_calls=5, timeout_seconds=30,
                    trigger_authorized=True, now=NOW)
                created = on_task_committed(
                    broken, _task("boom"), inserted=True, now=NOW)
                outcome = broken.pump(now=NOW)[0]
                self.assertEqual(outcome["state"], "pending")
                self.assertFalse(outcome["slot_held"])
                self.assertEqual(broken.pump(now=NOW + 1), [])
                self.assertEqual(len(failed.calls), 1)
                replay = on_task_committed(
                    broken, _task("boom"), inserted=True, now=NOW)
                self.assertTrue(replay["duplicate"])
                self.assertFalse(replay["posted"])
                self.assertEqual(created["event_id"], replay["event_id"])
            finally:
                broken.close()
        finally:
            armed.close()

    def test_forbidden_sites_and_core_pins(self):
        for site in (
            "Store.post_webhook_message",
            "MCPService.handle",
            "SeatRegistry.enqueue_task",
            "SeatRegistry.sweep_pending_dispatches",
        ):
            skipped = skip_site(site)
            self.assertEqual(skipped["reason"], "forbidden_site")
            self.assertFalse(skipped["posted"])
        with self.assertRaises(ContractError):
            skip_site("Store.create_task")
        with self.assertRaises(ContractError):
            skip_site("Store.request_rework")
        self.assertFalse(superseded_rework_hook()["wakes"])
        sites = pin_core_sources(PLATFORM_ROOT)
        self.assertIn("Store.create_task_coordinated", sites)
        self.assertIn("Store.request_rework", sites)
        with open(contract.__file__, encoding="utf-8") as handle:
            source = handle.read()
        self.assertNotIn(".pump(", source)
        tree = ast.parse(source)
        imported = []
        for node in ast.walk(tree):
            if isinstance(node, ast.Import):
                imported.extend(alias.name for alias in node.names)
            elif isinstance(node, ast.ImportFrom) and node.module:
                imported.append(node.module)
        imported = [name for name in imported if name != "__future__"]
        self.assertEqual(imported, ["ast", "os", "agent_wake"])

    def test_manus_is_the_first_target_and_mock_stops_before_a_live_trigger(self):
        header = "mock-trigger-header-not-real"
        secret_text = "sk-test-should-not-leak"
        posted = Recorder()
        path = os.path.join(self.tmp, "manus.db")
        engine = AgentWakeEngine(
            path, transport=WebhookTransport(poster=posted), now=NOW)
        try:
            with open(EXAMPLE, encoding="utf-8") as handle:
                config = json.load(handle)
            config["max_concurrency"] = 2
            register_webhook_agent(engine, config, SECRET, now=NOW)
            status = sample.configure_manus_target(
                engine, rate_limit=1, window_seconds=60, now=NOW)
            self.assertEqual(status["agent_id"], "manus")
            self.assertFalse(engine.quota("manus")["trigger_authorized"])
            self.assertFalse(status["auth_header_set"])
            self.assertFalse(status["execution"]["mcp_called"])
            self.assertEqual(posted.calls, [])

            prose = contract.on_message_committed(engine, {
                "message_id": "msg-body",
                "channel_id": "chan-1",
                "sender_id": "owner",
                "text": "请处理 @" + "manus" + " " + secret_text,
            }, now=NOW)
            self.assertEqual(prose[0]["reason"], "body_not_authorization")
            self.assertIsNone(prose[0]["event_id"])

            bare = sample.on_manus_structured_mention(engine, {
                "message_id": "msg-bare",
                "channel_id": "chan-1",
                "sender_id": "owner",
                "text": "@manus " + secret_text,
            }, now=NOW)
            self.assertEqual(bare["reason"], "body_not_authorization")
            self.assertFalse(bare["execution"]["body_is_authorization"])

            other = sample.on_manus_task_assigned(
                engine, _task("task-other", assignee="agent-alpha"),
                inserted=True, now=NOW)
            self.assertEqual(other["reason"], "whitelist")
            review = sample.on_manus_task_assigned(
                engine, _task("task-rev", assignee="manus", kind="review"),
                inserted=True, now=NOW)
            self.assertEqual(review["reason"], "kind")

            mention = sample.on_manus_structured_mention(engine, {
                "message_id": "msg-1",
                "channel_id": "chan-1",
                "sender_id": "owner",
                "mentions": ["manus"],
                "text": secret_text,
            }, now=NOW)
            self.assertTrue(mention["accepted"])
            self.assertFalse(mention["duplicate"])
            stored = engine.event(mention["event_id"])["payload"]
            self.assertEqual(set(stored), {"channel_id", "message_id"})
            self.assertNotIn(secret_text, json.dumps(stored))
            again = sample.on_manus_structured_mention(engine, {
                "message_id": "msg-1",
                "channel_id": "chan-1",
                "sender_id": "owner",
                "mentions": ["manus"],
            }, now=NOW)
            self.assertTrue(again["duplicate"])
            self.assertEqual(again["event_id"], mention["event_id"])

            assigned = sample.on_manus_task_assigned(engine, {
                "task_id": "task-manus",
                "assignee_id": "manus",
                "dispatch_route": "claim",
                "kind": "work",
                "channel_id": "chan-9",
                "title": "do not send this title",
                "token": secret_text,
            }, inserted=True, now=NOW)
            self.assertTrue(assigned["accepted"])
            task_payload = engine.event(assigned["event_id"])["payload"]
            # wake_attempt rides the payload so a resend is visible as
            # attempt 1+; title/token still never leak into it.
            self.assertEqual(set(task_payload), {"task_id", "channel_id", "wake_attempt"})
            self.assertEqual(task_payload["wake_attempt"], 0)
            self.assertNotIn("title", task_payload)
            replay = sample.on_manus_task_assigned(engine, {
                "task_id": "task-manus",
                "assignee_id": "manus",
                "kind": "work",
                "channel_id": "chan-9",
            }, inserted=True, now=NOW)
            self.assertTrue(replay["duplicate"])

            with mock.patch("agent_wake.urllib.request.urlopen",
                            side_effect=AssertionError("live socket")):
                self.assertEqual(engine.pump(now=NOW), [])
                shown = sample.set_manus_trigger_header(
                    engine, "X-Mock-Trigger-Auth", header, now=NOW)
                self.assertTrue(shown["auth_header_set"])
                self.assertNotIn(header, json.dumps(shown))
                self.assertEqual(engine.pump(now=NOW), [])
                engine.authorize_trigger(
                    "manus", "https://trigger.test/wake", now=NOW)
                self.assertEqual(posted.calls, [])
                first = engine.pump(now=NOW)
            self.assertEqual(len(first), 1)
            self.assertEqual(len(posted.calls), 1)
            call = posted.calls[0]
            raw = call["body"].decode("utf-8")
            body = json.loads(raw)
            self.assertEqual(set(body), {
                "event_id", "channel_id", "message_id", "target_id"})
            self.assertEqual(body["target_id"], "manus")
            self.assertEqual(body["channel_id"], "chan-1")
            self.assertNotIn("X-Webhook-Signature", call["headers"])
            self.assertNotIn("X-Webhook-Timestamp", call["headers"])
            self.assertEqual(call["headers"]["X-Mock-Trigger-Auth"], header)
            self.assertNotIn(header, raw)
            self.assertNotIn(SECRET, raw)
            self.assertNotIn(secret_text, raw)
            self.assertNotIn("official_mcp", raw)
            self.assertEqual(engine.event(mention["event_id"])["state"],
                             "pending")
            self.assertFalse(engine.event(mention["event_id"])["execution_complete"])
            self.assertEqual(engine.event(assigned["event_id"])["state"], "queued")
            self.assertEqual(engine.quota("manus")["calls_started"], 1)
            leaked = json.dumps(engine.audit(limit=80))
            leaked += json.dumps(engine.outbound_status("manus"))
            self.assertNotIn(header, leaked)
            self.assertNotIn(SECRET, leaked)
            self.assertNotIn(secret_text, leaked)
        finally:
            engine.close()

        resumed = AgentWakeEngine(
            path, transport=WebhookTransport(poster=posted), now=NOW)
        try:
            with mock.patch("agent_wake.urllib.request.urlopen",
                            side_effect=AssertionError("live socket")):
                # rate_limit=1 per 60s gates the queued task, not the
                # slot: the mention is pending (slot free) but the
                # window has not passed yet.
                self.assertEqual(resumed.pump(now=NOW + 1), [])
                second = resumed.pump(now=NOW + 60)
            self.assertEqual(len(second), 1)
            self.assertEqual(len(posted.calls), 2)
            task_raw = posted.calls[1]["body"].decode("utf-8")
            task_body = json.loads(task_raw)
            self.assertNotIn(header, task_raw)
            self.assertNotIn(secret_text, task_raw)
            self.assertEqual(set(task_body), {
                "event_id", "channel_id", "task_id", "target_id"})
            self.assertEqual(task_body["task_id"], "task-manus")
            self.assertEqual(task_body["target_id"], "manus")
            self.assertNotIn("X-Webhook-Signature", posted.calls[1]["headers"])
            self.assertEqual(resumed.event(assigned["event_id"])["state"],
                             "pending")
            self.assertFalse(resumed.event(assigned["event_id"])["execution_complete"])
        finally:
            resumed.close()

        with open(os.path.join(ROOT, "agent_wake.py"), encoding="utf-8") as handle:
            self.assertNotIn("manus", handle.read().lower())

    def test_self_report_bearer_mock_budget_and_no_blind_retry(self):
        token = "mock-token-not-real"
        secret_text = "body-secret-should-stay"
        posted = Recorder()
        path = os.path.join(self.tmp, "bearer.db")
        engine = AgentWakeEngine(
            path, transport=WebhookTransport(poster=posted), now=NOW)
        try:
            with open(EXAMPLE, encoding="utf-8") as handle:
                config = json.load(handle)
            self.assertEqual(config["max_concurrency"], 1)
            self.assertFalse(config["trigger_authorized"])
            self.assertFalse(config["receiver_report"]["verified"])
            self.assertEqual(config["receiver_report"], {
                "verified": False,
                "source": "self_report",
                "transport": "post_json",
                "preferred_auth": "authorization_bearer",
                "event_filter": "unverified",
                "merge_limit_claimed": 20,
                "create_immediately_enabled": True,
                "draft": False,
                "free_quota": "unknown",
                "cost_per_delivery": "unknown",
                "relied_on": False,
            })
            register_webhook_agent(engine, config, SECRET, now=NOW)
            status = sample.configure_manus_target(
                engine, rate_limit=10, window_seconds=60,
                daily_budget=2, budget_window_seconds=86400, now=NOW)
            self.assertEqual(status["daily_budget"], 2)
            self.assertFalse(status["posted"])
            self.assertNotIn("daily_budget_unset", sample.manus_live_arm_blockers(engine))
            self.assertIn("receiver_report_unverified",
                          sample.manus_live_arm_blockers(engine))

            chat = contract.on_message_committed(engine, {
                "message_id": "msg-chat",
                "channel_id": "chan-1",
                "sender_id": "owner",
                "text": "普通群聊，没有点名 " + secret_text,
            }, now=NOW)
            self.assertEqual(chat, [])
            prose = sample.on_manus_structured_mention(engine, {
                "message_id": "msg-prose",
                "channel_id": "chan-1",
                "sender_id": "owner",
                "text": "@manus " + secret_text,
            }, now=NOW)
            self.assertEqual(prose["reason"], "body_not_authorization")

            first = sample.on_manus_structured_mention(engine, {
                "message_id": "msg-ok",
                "channel_id": "chan-1",
                "sender_id": "owner",
                "mentions": ["manus"],
                "text": secret_text,
            }, now=NOW)
            self.assertTrue(first["accepted"])
            self.assertNotIn(secret_text, json.dumps(engine.event(first["event_id"])["payload"]))
            again = sample.on_manus_structured_mention(engine, {
                "message_id": "msg-ok",
                "channel_id": "chan-1",
                "sender_id": "owner",
                "mentions": ["manus"],
                "text": secret_text,
            }, now=NOW)
            self.assertTrue(again["duplicate"])
            self.assertEqual(again["event_id"], first["event_id"])

            with mock.patch("agent_wake.urllib.request.urlopen",
                            side_effect=AssertionError("live socket")):
                self.assertEqual(engine.pump(now=NOW), [])
                shown = sample.set_manus_authorization_bearer(engine, token, now=NOW)
                self.assertEqual(shown["auth_header_name"], "Authorization")
                self.assertNotIn(token, json.dumps(shown))
                self.assertNotIn("Bearer", json.dumps(shown))
                self.assertEqual(engine.pump(now=NOW), [])
                engine.authorize_trigger("manus", "https://trigger.test/wake", now=NOW)
                sent = engine.pump(now=NOW)
            self.assertEqual(len(sent), 1)
            self.assertEqual(len(posted.calls), 1)
            call = posted.calls[0]
            body = json.loads(call["body"].decode("utf-8"))
            self.assertIsInstance(body, dict)
            self.assertEqual(set(body), {
                "event_id", "channel_id", "message_id", "target_id"})
            self.assertEqual(body["target_id"], "manus")
            self.assertEqual(call["headers"]["Content-Type"], "application/json")
            self.assertEqual(call["headers"]["Authorization"], "Bearer " + token)
            self.assertNotIn("X-Webhook-Signature", call["headers"])
            self.assertNotIn(token, call["body"].decode("utf-8"))
            self.assertNotIn(secret_text, call["body"].decode("utf-8"))
            self.assertEqual(engine.quota("manus")["max_concurrency"], 1)
            # Delivery-only slot: the POST is recorded, so nothing is held.
            self.assertEqual(engine.quota("manus")["slots_held"], 0)

            second = sample.on_manus_task_assigned(engine, {
                "task_id": "task-held",
                "assignee_id": "manus",
                "dispatch_route": "claim",
                "kind": "work",
                "channel_id": "chan-2",
                "title": secret_text,
            }, inserted=True, now=NOW)
            self.assertTrue(second["accepted"])
            with mock.patch("agent_wake.urllib.request.urlopen",
                            side_effect=AssertionError("live socket")):
                # The mention no longer holds the slot, so the queued
                # task is delivered by the next pump (budget 2, rate 10).
                delivered = engine.pump(now=NOW + 1)
            self.assertEqual(len(delivered), 1)
            self.assertEqual(len(posted.calls), 2)
            self.assertEqual(engine.event(second["event_id"])["state"], "pending")
        finally:
            engine.close()

        failed = Recorder()

        def explode(url, body, headers):
            failed.calls.append({"url": url, "body": body, "headers": dict(headers)})
            raise TimeoutError("down")

        unknown_db = os.path.join(self.tmp, "unknown.db")
        unknown = AgentWakeEngine(
            unknown_db, transport=WebhookTransport(poster=explode), now=NOW)
        try:
            with open(EXAMPLE, encoding="utf-8") as handle:
                config = json.load(handle)
            config["max_concurrency"] = 2
            register_webhook_agent(unknown, config, SECRET, now=NOW)
            sample.configure_manus_target(
                unknown, rate_limit=10, window_seconds=60,
                daily_budget=1, budget_window_seconds=86400, now=NOW)
            sample.set_manus_authorization_bearer(unknown, token, now=NOW)
            queued = sample.on_manus_task_assigned(unknown, {
                "task_id": "task-unknown",
                "assignee_id": "manus",
                "dispatch_route": "claim",
                "kind": "work",
                "channel_id": "chan-3",
            }, inserted=True, now=NOW)
            with mock.patch("agent_wake.urllib.request.urlopen",
                            side_effect=AssertionError("live socket")):
                unknown.authorize_trigger(
                    "manus", "https://trigger.test/wake", now=NOW)
                outcome = unknown.pump(now=NOW)
                held = sample.on_manus_task_assigned(unknown, {
                    "task_id": "task-budget",
                    "assignee_id": "manus",
                    "dispatch_route": "claim",
                    "kind": "work",
                    "channel_id": "chan-4",
                }, inserted=True, now=NOW + 1)
                self.assertEqual(unknown.pump(now=NOW + 1), [])
            self.assertEqual(outcome[0]["state"], "pending")
            self.assertEqual(unknown.event(held["event_id"])["state"], "queued")
            self.assertEqual(len(failed.calls), 1)
            self.assertFalse(unknown.event(queued["event_id"])["execution_complete"])
            leaked = json.dumps(unknown.audit(limit=80))
            leaked += json.dumps(unknown.outbound_status("manus"))
            self.assertNotIn(token, leaked)
            self.assertNotIn("Bearer " + token, leaked)
            self.assertIn("daily budget held; not sent", leaked)
        finally:
            unknown.close()

        with open(os.path.join(ROOT, "agent_wake.py"), encoding="utf-8") as handle:
            core = handle.read().lower()
        self.assertNotIn("manus", core)
        self.assertNotIn("bearer", core)
        self.assertNotIn("catch hook", core)
        with open(contract.__file__, encoding="utf-8") as handle:
            contract_core = handle.read().lower()
        for banned in ("manus", "bearer", "catch hook", "catch_hook"):
            self.assertNotIn(banned, contract_core)

    def test_outbound_sources_are_not_the_inbound_channel_webhook(self):
        with open(os.path.join(PLATFORM_ROOT, "v5_platform.py"), encoding="utf-8") as handle:
            platform = handle.read()
        self.assertIn("不触发任何 Agent 执行", platform)
        for banned in ("agent_wake", "ingest_task", "on_task_committed", "on_manus_"):
            self.assertNotIn(banned, platform)
        skipped = skip_site("Store.post_webhook_message")
        self.assertEqual(skipped["reason"], "forbidden_site")
        self.assertFalse(skipped["posted"])
        hook = next(row for row in PLATFORM_HOOKS
                    if row["site"] == "Store.post_webhook_message")
        self.assertFalse(hook["wakes"])
        self.assertFalse(sample.RECEIVER_REPORT["verified"])
        self.assertFalse(sample.RECEIVER_REPORT["relied_on"])
        self.assertEqual(sample.RECEIVER_REPORT["merge_limit_claimed"], 20)
        runbook = os.path.join(ROOT, "docs", "AGENT_WAKE_CONFIG_RUNBOOK.md")
        sources = os.path.join(ROOT, "docs", "AGENT_WAKE_EVENT_SOURCES.md")
        with open(runbook, encoding="utf-8") as handle:
            text = handle.read()
        self.assertIn("Authorization: Bearer", text)
        self.assertIn("不创建 Trigger", text)
        with open(sources, encoding="utf-8") as handle:
            self.assertIn("channel_webhooks", handle.read())


class PostCommitLossWindowTest(unittest.TestCase):
    """The platform commit and the wake enqueue are not one transaction."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="wake-gap-")
        self.db = os.path.join(self.tmp, "wake.db")
        self.poster = Boom()
        self.engine = self._open()
        with open(EXAMPLE, encoding="utf-8") as handle:
            config = json.load(handle)
        config["agent_id"] = AGENT
        register_webhook_agent(self.engine, config, SECRET, now=NOW)

    def tearDown(self):
        self.engine.close()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _open(self):
        return AgentWakeEngine(
            self.db, transport=WebhookTransport(poster=self.poster), now=NOW)

    def _events(self, engine):
        return engine._conn.execute("SELECT COUNT(*) AS n FROM events").fetchone()["n"]

    def test_window_is_named_and_not_zero_loss(self):
        window = loss_window()
        self.assertIs(window["zero_loss"], False)
        self.assertEqual(window["compensation"], "compensate_committed")
        self.assertIn("before that wake", window["still_lost_when"])
        with open(contract.__file__, encoding="utf-8") as handle:
            text = handle.read()
        self.assertNotIn("zero_loss=True", text)
        self.assertNotIn('"zero_loss": True', text)
        for banned in ("manus", "bearer", "catch hook", "catch_hook"):
            self.assertNotIn(banned, text.lower())

    def test_crash_after_platform_commit_leaves_no_wake_until_replay_commits(self):
        # The platform row exists only in the caller's snapshot. This
        # process dies before on_task_committed, so the wake database
        # has the seat and no event.
        self.engine.close()
        restarted = self._open()
        self.engine = restarted
        self.assertEqual(self._events(restarted), 0)
        self.assertEqual(self.poster.calls, [])
        report = compensate_committed(restarted, [{
            "op": "task",
            "task": _task("task-gap"),
            "inserted": True,
        }], now=NOW)
        self.assertIs(report["zero_loss"], False)
        self.assertIs(report["posted"], False)
        self.assertEqual(report["enqueued"], 1)
        self.assertEqual(report["duplicates"], 0)
        self.assertEqual(report["results"][0]["state"], "queued")
        self.assertEqual(self._events(restarted), 1)
        self.assertEqual(self.poster.calls, [])
        again = compensate_committed(restarted, [{
            "op": "task",
            "task": _task("task-gap"),
            "inserted": True,
        }], now=NOW + 1)
        self.assertEqual(again["enqueued"], 0)
        self.assertEqual(again["duplicates"], 1)
        self.assertEqual(self._events(restarted), 1)
        self.assertEqual(restarted.pump(now=NOW + 1), [])

    def test_compensation_skips_app_route_and_replays_that_did_not_insert(self):
        report = compensate_committed(self.engine, [
            {"op": "task", "task": _task("task-app", route="app"), "inserted": True},
            {"op": "task", "task": _task("task-replay"), "inserted": False},
            {"op": "note"},
        ], now=NOW)
        self.assertEqual(report["enqueued"], 0)
        self.assertEqual(report["results"][0]["reason"], "seat_outbox")
        self.assertEqual(report["results"][1]["reason"], "not_inserted")
        self.assertEqual(report["results"][2]["reason"], "bad_snapshot")
        self.assertEqual(self._events(self.engine), 0)
        with self.assertRaises(ContractError):
            compensate_committed(self.engine, {"op": "task"})

    def test_unknown_delivery_is_not_resent_by_compensation(self):
        created = on_task_committed(
            self.engine, _task("task-held"), inserted=True, now=NOW)
        self.engine.authorize_trigger(
            AGENT, "https://trigger.test/wake", now=NOW)

        def explode(url, body, headers):
            raise TimeoutError("down")

        self.engine._transport._poster = explode
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            outcome = self.engine.pump(now=NOW)
        # A failed transport lands in pending (slot free); compensation
        # still never re-enqueues the same key, and the pump does not
        # resend before the pending timeout.
        self.assertEqual(outcome[0]["state"], "pending")
        report = compensate_committed(self.engine, [{
            "op": "task",
            "task": _task("task-held"),
            "inserted": True,
        }], now=NOW + 1)
        self.assertEqual(report["duplicates"], 1)
        self.assertEqual(report["enqueued"], 0)
        self.assertEqual(self.engine.event(created["event_id"])["state"], "pending")
        with mock.patch("agent_wake.urllib.request.urlopen",
                        side_effect=AssertionError("live socket")):
            self.assertEqual(self.engine.pump(now=NOW + 2), [])


if __name__ == "__main__":
    unittest.main()
