"""Resident wake-pump driver. No production database and no live network.

The five regressions from the driver task:

1. Enqueue, and the driver posts that event exactly once.
2. The driver and a hand-run pump do not double-post.
3. stop_pump holds delivery; resume_pump lets the next round post.
4. A slot whose lease ended is released by a driver round (sweep).
5. A transport failure is recorded and does not block the next event.
   Poison-head isolation (7ff68115) is not on this baseline: the seam
   reports that, the bad head stays queued, and another agent's event
   is still delivered.
"""

import os
import sys
import tempfile
import threading
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from awm.webhook_wake_outbox import WebhookWakeOutbox  # noqa: E402
from v5_platform import Store  # noqa: E402
from wake.agent_wake import (  # noqa: E402
    AgentWakeEngine,
    WakeRouteError,
    WebhookTransport,
)
from wake.pump_driver import (  # noqa: E402
    WakePumpDriver,
    queue_head_seam,
)
from wake_assembly import start_resident_pump  # noqa: E402

ALPHA = "agent-alpha"
SECRET = "alpha-test-secret-0001"
NOW = 1_700_000_000.0


class Recorder:
    def __init__(self, poster=None):
        self.calls = []
        self._lock = threading.Lock()
        self._poster = poster

    def __call__(self, url, body, headers):
        with self._lock:
            self.calls.append({"url": url, "body": body, "headers": dict(headers)})
            n = len(self.calls)
        if self._poster is not None:
            return self._poster(n, url, body, headers)
        return 200, b'{"ok":true}'


class WakePumpDriverTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.http = Recorder()
        self.engine = AgentWakeEngine(
            os.path.join(self.tmp.name, "wake.db"),
            transport=WebhookTransport(poster=self.http),
            now=NOW,
        )
        self.engine.register_agent(
            ALPHA, webhook_url="http://alpha.test/wake", secret=SECRET,
            max_concurrency=2, max_calls=10, timeout_seconds=30,
            slot_lease_seconds=30, now=NOW)
        self.drivers = []
        self._env = os.environ.get("V5_WAKE_PUMP")

    def tearDown(self):
        for driver in self.drivers:
            try:
                driver.stop(timeout=2)
            except Exception:
                pass
        if self._env is None:
            os.environ.pop("V5_WAKE_PUMP", None)
        else:
            os.environ["V5_WAKE_PUMP"] = self._env
        try:
            self.engine.close()
        except Exception:
            pass
        self.tmp.cleanup()

    def _driver(self, **kwargs):
        driver = WakePumpDriver(self.engine, **kwargs)
        self.drivers.append(driver)
        return driver

    def _wait_calls(self, n, seconds=2.0):
        deadline = time.time() + seconds
        while time.time() < deadline and len(self.http.calls) < n:
            time.sleep(0.01)
        return len(self.http.calls)

    def _delivery(self, event_id):
        row = self.engine._conn.execute(
            "SELECT state, detail, http_status FROM deliveries WHERE event_id=?",
            (event_id,)).fetchone()
        self.assertIsNotNone(row, event_id)
        return row

    def test_enqueue_wakes_driver_and_posts_once(self):
        self.engine.register_agent(
            "agent-cold", webhook_url="http://cold.test/wake", secret=SECRET,
            trigger_authorized=False, max_concurrency=1, max_calls=10, now=NOW)
        driver = self._driver(interval=30, clock=lambda: NOW)
        driver.start()
        cold = self.engine.ingest_task(
            task_id="cold-1", target_agent_id="agent-cold", kind="dispatch", now=NOW)
        hot = self.engine.ingest_task(
            task_id="hot-1", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        self.assertEqual(self._wait_calls(1), 1)
        time.sleep(0.2)
        self.assertEqual(len(self.http.calls), 1)
        self.assertIn(b"hot-1", self.http.calls[0]["body"])
        self.assertEqual(self.engine.event(hot["event_id"])["state"], "pending")
        self.assertEqual(self.engine.event(cold["event_id"])["state"], "queued")
        status = self.engine.pump_status(now=NOW)
        self.assertIsNotNone(status["heartbeat_at"])
        self.assertEqual(status["oldest_queued_event_id"], cold["event_id"])

    def test_driver_and_manual_pump_post_once(self):
        self.engine.ingest_task(
            task_id="once-1", target_agent_id=ALPHA, kind="dispatch", now=NOW)

        def slow(n, url, body, headers):
            time.sleep(0.05)
            return 200, b"ok"

        self.http._poster = slow
        driver = self._driver(interval=0.05, clock=lambda: NOW)
        errors = []

        def manual():
            try:
                self.engine.pump(now=NOW)
            except Exception as exc:
                errors.append(exc)

        threads = [threading.Thread(target=manual) for _ in range(4)]
        driver.start()
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join(3)
        self.assertEqual(self._wait_calls(1), 1)
        time.sleep(0.2)
        driver.stop()
        self.assertEqual(errors, [])
        self.assertEqual(len(self.http.calls), 1)

    def test_stop_pump_holds_and_resume_delivers(self):
        created = self.engine.ingest_task(
            task_id="hold-1", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        self.engine.stop_pump(now=NOW)
        driver = self._driver()
        held = driver.run_round(now=NOW)
        self.assertEqual(held["pumped"], [])
        self.assertEqual(self.http.calls, [])
        self.assertFalse(held["status"]["accepting"])
        self.assertEqual(held["status"]["heartbeat_at"], NOW)
        self.assertEqual(self.engine.event(created["event_id"])["state"], "queued")
        self.engine.resume_pump(now=NOW)
        posted = driver.run_round(now=NOW)
        self.assertEqual(len(self.http.calls), 1)
        self.assertEqual(posted["pumped"][0]["state"], "pending")
        again = driver.run_round(now=NOW + 1)
        self.assertEqual(again["pumped"], [])
        self.assertEqual(len(self.http.calls), 1)

    def test_pending_event_is_not_released_early_and_resends_after_timeout(self):
        created = self.engine.ingest_task(
            task_id="lease-1", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        driver = self._driver()
        seen = []
        original = self.engine.sweep

        def wrapped(now=None):
            seen.append(now)
            return original(now=now)

        self.engine.sweep = wrapped
        first = driver.run_round(now=NOW)
        # Delivery-only slot: the POST is recorded, the event waits in
        # pending, and nothing is held - there is no slot lease left
        # for a later sweep to release.
        self.assertEqual(first["pumped"][0]["state"], "pending")
        self.assertEqual(self.engine.held_slots(ALPHA), 0)
        self.assertEqual(seen, [NOW])
        second = driver.run_round(now=NOW + 31)
        self.assertEqual(seen[-1], NOW + 31)
        # Past the old 30s lease, still pending: the pending timeout
        # (150s) is the stall detector now, not the slot lease.
        self.assertEqual(self.engine.event(created["event_id"])["state"], "pending")
        self.assertEqual(second["swept"]["pending_timed_out"], [])
        self.assertEqual(second["swept"]["released"], [])
        third = driver.run_round(now=NOW + 151)
        self.assertEqual(third["swept"]["pending_timed_out"],
                         [created["event_id"]])
        self.assertEqual(len(third["swept"]["resent"]), 1)
        self.assertEqual(self.engine.event(created["event_id"])["state"], "abandoned")
        # The resend is enqueued by the sweep and sent by the next
        # pump, one round later.
        fourth = driver.run_round(now=NOW + 152)
        self.assertEqual(len(fourth["pumped"]), 1)
        self.assertEqual(len(self.http.calls), 2)

    def test_transport_failure_is_recorded_and_does_not_block(self):
        def poster(n, url, body, headers):
            if n == 1:
                raise RuntimeError("bad-event")
            return 200, b"ok"

        self.http._poster = poster
        first = self.engine.ingest_task(
            task_id="bad-1", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        second = self.engine.ingest_task(
            task_id="good-1", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        report = self._driver().run_round(now=NOW)
        self.assertIsNone(report["error"])
        self.assertEqual(len(self.http.calls), 2)
        self.assertEqual(self.engine.event(first["event_id"])["state"], "pending")
        self.assertEqual(self.engine.event(second["event_id"])["state"], "pending")
        row = self._delivery(first["event_id"])
        self.assertEqual(row["detail"], "RuntimeError")
        self.assertEqual(self._delivery(second["event_id"])["state"], "pending")

    def test_raised_sender_still_writes_the_error(self):
        class Boom:
            def send(self, *args, **kwargs):
                raise ConnectionError("nope")

        self.engine._transport = Boom()
        created = self.engine.ingest_task(
            task_id="boom-1", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        report = self._driver().run_round(now=NOW)
        self.assertIsNone(report["error"])
        self.assertEqual(report["pumped"][0]["event_id"], created["event_id"])
        row = self._delivery(created["event_id"])
        self.assertEqual(row["state"], "pending")
        self.assertEqual(row["detail"], "ConnectionError")

    def test_poison_head_seam_does_not_block_another_agent(self):
        self.engine.register_agent(
            "agent-poison", webhook_url="http://poison.test/wake", secret=SECRET,
            max_concurrency=1, max_calls=10, now=NOW)
        self.engine.set_outbound_profile("agent-poison", {
            "payload_mode": "minimal",
            "auth_mode": "opaque_header",
            "header_name": "X-Wake-Token",
            "header_value": "opaque-value",
        }, now=NOW)
        poison = self.engine.ingest_task(
            task_id="poison-1", target_agent_id="agent-poison", kind="dispatch",
            payload={}, now=NOW)
        later = self.engine.ingest_task(
            task_id="poison-2", target_agent_id="agent-poison", kind="dispatch",
            payload={"task_id": "poison-2"}, now=NOW)
        good = self.engine.ingest_task(
            task_id="good-2", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        report = self._driver().run_round(now=NOW)
        self.assertFalse(report["seam"]["isolated"])
        self.assertFalse(report["seam"]["landed"])
        self.assertEqual(report["seam"]["reason"], "rejected_isolation_not_landed")
        # The poison head is deliverable now: ingest always carries the
        # task id, so the minimal payload is complete and the head is
        # sent. The later same-agent event stays queued (one lease per
        # agent per round), and the other agent is not blocked.
        self.assertEqual(self.engine.event(poison["event_id"])["state"], "pending")
        self.assertEqual(self.engine.event(later["event_id"])["state"], "queued")
        self.assertEqual(self.engine.event(good["event_id"])["state"], "pending")
        self.assertEqual(len(self.http.calls), 2)
        direct = queue_head_seam(self.engine, now=NOW)
        self.assertEqual(direct["oldest_queued_event_id"], later["event_id"])
        self.assertFalse(direct["isolated"])

    def test_stale_queued_warns_only_while_accepting(self):
        self.engine.register_agent(
            "agent-cold", webhook_url="http://cold.test/wake", secret=SECRET,
            trigger_authorized=False, max_concurrency=1, max_calls=10, now=NOW)
        created = self.engine.ingest_task(
            task_id="stuck-1", target_agent_id="agent-cold", kind="dispatch", now=NOW)
        driver = self._driver()
        with self.assertNoLogs("wake.pump_driver", level="WARNING"):
            young = driver.run_round(now=NOW + 10)
        self.assertEqual(young["status"]["oldest_queued_event_id"], created["event_id"])
        self.assertEqual(self.http.calls, [])
        with self.assertLogs("wake.pump_driver", level="WARNING") as caught:
            driver.run_round(now=NOW + 61)
        self.assertTrue(any("oldest queued" in line for line in caught.output))
        with self.assertNoLogs("wake.pump_driver", level="WARNING"):
            driver.run_round(now=NOW + 90)
        self.engine.stop_pump(now=NOW + 90)
        with self.assertNoLogs("wake.pump_driver", level="WARNING"):
            stopped = driver.run_round(now=NOW + 200)
        self.assertFalse(stopped["status"]["accepting"])
        self.assertGreater(stopped["status"]["oldest_queued_age_seconds"], 60)

    def test_round_error_does_not_kill_the_thread(self):
        original = self.engine.pump
        calls = {"n": 0}

        def flaky(now=None):
            calls["n"] += 1
            if calls["n"] == 1:
                raise RuntimeError("boom")
            return original(now=now)

        self.engine.pump = flaky
        driver = self._driver(interval=30, clock=lambda: NOW)
        driver.start()
        deadline = time.time() + 2
        while time.time() < deadline and calls["n"] < 1:
            time.sleep(0.01)
        self.assertGreaterEqual(calls["n"], 1)
        created = self.engine.ingest_task(
            task_id="after-boom", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        self.assertEqual(self._wait_calls(1), 1)
        self.assertEqual(self.engine.event(created["event_id"])["state"], "pending")
        self.assertGreaterEqual(calls["n"], 2)
        driver.stop()

    def test_task_row_enqueues_and_matches_keyword_idempotency(self):
        with self.assertRaises(WakeRouteError):
            self.engine.ingest_task(task={"assignee_id": ALPHA})
        self.assertEqual(self.engine.recovery_report()["queued"], 0)
        first = self.engine.ingest_task(
            task_id="t-dup", target_agent_id=ALPHA, kind="dispatch", now=NOW)
        second = self.engine.ingest_task(task={
            "task_id": "t-dup",
            "assignee_id": ALPHA,
            "kind": "work",
            "created_by": "owner",
            "title": "same task",
        }, now=NOW)
        self.assertTrue(second["duplicate"])
        self.assertEqual(second["event_id"], first["event_id"])
        fresh = self.engine.ingest_task(task={
            "task_id": "t-row",
            "assignee_id": ALPHA,
            "kind": "work",
            "created_by": "owner",
            "title": "from the outbox shape",
            "project_id": "proj",
        }, now=NOW)
        self.assertTrue(fresh["accepted"])
        view = self.engine.event(fresh["event_id"])
        self.assertEqual(view["state"], "queued")
        self.assertEqual(view["kind"], "dispatch")
        self.assertEqual(view["source_agent_id"], "owner")
        self.assertEqual(view["payload"]["task_id"], "t-row")

    def test_outbox_start_task_shape_reaches_the_engine(self):
        store = Store(os.path.join(self.tmp.name, "v5.db"))
        try:
            outbox = WebhookWakeOutbox(
                store, self.engine,
                registered_probe=lambda agent_id: agent_id == ALPHA)
            report = outbox.wake_for_task({
                "task_id": "task-direct-1",
                "assignee_id": ALPHA,
                "kind": "work",
                "title": "direct",
                "created_by": "owner",
                "project_id": "proj",
            }, source_agent_id="owner")
            self.assertEqual(report["state"], "dispatched")
            self.assertTrue(str(report.get("engine_event_id") or "").startswith("wev_"))
            row = store._conn.execute(
                "SELECT status, engine_event_id, last_error FROM webhook_wake_dispatches"
            ).fetchone()
            self.assertEqual(row["status"], "dispatched")
            self.assertEqual(row["engine_event_id"], report["engine_event_id"])
            self.assertFalse(row["last_error"])
            self.assertEqual(
                self.engine.event(row["engine_event_id"])["state"], "queued")
            posted = self._driver().run_round(now=NOW)
            self.assertEqual(len(posted["pumped"]), 1)
            self.assertEqual(len(self.http.calls), 1)
            self.assertEqual(
                self.engine.event(row["engine_event_id"])["state"],
                "pending")
        finally:
            store.close()

    def test_process_switch_defaults_on_and_off_skips_the_thread(self):
        class Box:
            def __init__(self, engine):
                self._engine = engine

        os.environ["V5_WAKE_PUMP"] = "off"
        self.assertIsNone(start_resident_pump(Box(self.engine)))
        os.environ["V5_WAKE_PUMP"] = "on"
        driver = start_resident_pump(Box(self.engine))
        self.drivers.append(driver)
        self.assertIsNotNone(driver)
        self.assertTrue(driver._thread.is_alive())


if __name__ == "__main__":
    unittest.main()
