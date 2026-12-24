# Regression: stuck claimed tasks auto-release (2026-12-24).
# Heartbeat-only seats must not pin a task forever, and the lease
# sweep must run in the background even when the judgement watchdog
# is disabled (V5_WATCHDOG_OFF=1).
import os
import tempfile
import threading
import time
import unittest

import platform
from platform import Store


class TestLeaseAutoRelease(unittest.TestCase):
    def setUp(self):
        fd, self.db = tempfile.mkstemp(suffix=".db")
        os.close(fd)
        self.store = Store(self.db, lease_seconds=3600)

    def tearDown(self):
        self.store._conn.close()
        os.unlink(self.db)

    def _claimed(self, lease_until, anchor):
        task = self.store.create_task("proj-x", "goal", "dev", "dev",
                                      created_by="owner")
        with self.store._lock:
            self.store._update(task["task_id"], state="claimed",
                               claimed_by_id="dev", claimed_by_name="dev",
                               lease_until=lease_until,
                               last_nonce_activity_at=anchor)
            self.store._conn.commit()
        return task["task_id"]

    def test_heartbeat_renewed_but_no_progress_releases(self):
        now = time.time()
        tid = self._claimed(lease_until=now + 3600, anchor=now - 7200)
        self.store.expire_leases()
        row = self.store.get_task(tid)
        self.assertEqual(row["state"], "queued")
        self.assertIsNone(row["claimed_by_id"])
        kinds = [e["kind"] for e in self.store.task_events(tid, limit=10)]
        self.assertIn("lease_expired", kinds)

    def test_recent_progress_not_released(self):
        now = time.time()
        tid = self._claimed(lease_until=now + 3600, anchor=now - 60)
        self.store.expire_leases()
        self.assertEqual(self.store.get_task(tid)["state"], "claimed")

    def test_legacy_no_anchor_lease_lapse_only(self):
        now = time.time()
        tid = self._claimed(lease_until=now + 3600, anchor=None)
        self.store.expire_leases()
        self.assertEqual(self.store.get_task(tid)["state"], "claimed")
        tid2 = self._claimed(lease_until=now - 1, anchor=None)
        self.store.expire_leases()
        self.assertEqual(self.store.get_task(tid2)["state"], "queued")

    def test_heartbeat_cannot_renew_past_progress_deadline(self):
        now = time.time()
        task = self.store.create_task("proj-x", "goal", "dev", "dev",
                                      created_by="owner")
        claim = self.store.claim_task(task["task_id"], "dev", "dev")
        anchor = now - 3500
        with self.store._lock:
            self.store._update(task["task_id"],
                               last_nonce_activity_at=anchor)
            self.store._conn.commit()
        self.store.heartbeat(
            task["task_id"], "dev",
            execution_generation=claim["execution_generation"],
            execution_nonce=claim["execution_nonce"],
            attempt_id="hb-cap-1")
        row = self.store.get_task(task["task_id"])
        self.assertLessEqual(row["lease_until"], anchor + 3600 + 1)

    def test_heartbeat_expired_anchor_not_renewed_then_releases(self):
        now = time.time()
        task = self.store.create_task("proj-x", "goal", "dev", "dev",
                                      created_by="owner")
        claim = self.store.claim_task(task["task_id"], "dev", "dev")
        anchor = now - 7200  # progress deadline already past
        with self.store._lock:
            self.store._update(task["task_id"],
                               last_nonce_activity_at=anchor)
            self.store._conn.commit()
        self.store.heartbeat(
            task["task_id"], "dev",
            execution_generation=claim["execution_generation"],
            execution_nonce=claim["execution_nonce"],
            attempt_id="hb-expired-1")
        row = self.store.get_task(task["task_id"])
        # Heartbeat must not push lease_until into the future
        # once anchor + lease window has passed.
        self.assertLessEqual(row["lease_until"], anchor + 3600 + 1)
        self.assertLess(row["lease_until"], time.time())
        self.store.expire_leases()
        self.assertEqual(
            self.store.get_task(task["task_id"])["state"], "queued")

    def test_sweeper_independent_of_watchdog_off(self):
        # Background thread must actually sweep: a stuck claimed
        # task (lease renewed into the future, anchor expired)
        # returns to queued with the judgement watchdog OFF,
        # without any list/claim call triggering expire_leases.
        now = time.time()
        tid = self._claimed(lease_until=now + 3600, anchor=now - 7200)
        runner = platform.start_lease_sweeper(
            self.store, environ={"V5_WATCHDOG_OFF": "1",
                                 "V5_LEASE_SWEEP_INTERVAL": "0.05"})
        self.assertIsNotNone(runner)
        try:
            deadline = time.time() + 3.0
            while time.time() < deadline:
                if self.store.get_task(tid)["state"] == "queued":
                    break
                time.sleep(0.02)
            self.assertEqual(self.store.get_task(tid)["state"], "queued")
        finally:
            self.assertTrue(runner.stop(timeout=2.0))
        off = platform.start_lease_sweeper(
            self.store, environ={"V5_LEASE_SWEEP_OFF": "1"})
        self.assertIsNone(off)

    def test_sweeper_stop_joins_and_stops_store_access(self):
        class CountingStore:
            def __init__(self, inner):
                self.inner = inner
                self.calls = 0

            def expire_leases(self):
                self.calls += 1
                return self.inner.expire_leases()

        counting = CountingStore(self.store)
        runner = platform.LeaseSweeper(counting, interval=0.05).start()
        deadline = time.time() + 3.0
        while counting.calls < 1 and time.time() < deadline:
            time.sleep(0.02)
        self.assertGreaterEqual(counting.calls, 1)
        # Bounded join: stop returns only once the thread exited.
        self.assertTrue(runner.stop(timeout=2.0))
        calls_after_stop = counting.calls
        time.sleep(0.25)  # several intervals
        self.assertEqual(counting.calls, calls_after_stop)

    def test_shutdown_waits_for_blocked_sweep_before_closing_store(self):
        # stop(timeout) returning False must not let shutdown close
        # adapter/Store while expire_leases is still running.
        order = []
        entered = threading.Event()
        release = threading.Event()

        class BlockingStore:
            def expire_leases(self):
                entered.set()
                release.wait(timeout=5.0)
                order.append("sweep_exit")

        class Recorder:
            def __init__(self, label):
                self.label = label

            def stop(self):
                order.append(self.label)

            def close(self):
                order.append(self.label)

        runner = platform.LeaseSweeper(
            BlockingStore(), interval=0.05).start()
        shutdown = threading.Thread(
            target=platform.shutdown_lease_sweeper_and_close,
            args=(runner, Recorder("discovery_stop"),
                  Recorder("adapter_close"), Recorder("store_close")),
            kwargs={"timeout": 0.1})
        try:
            self.assertTrue(entered.wait(timeout=2.0))
            shutdown.start()
            shutdown.join(timeout=0.5)
            # Initial join timed out (stop=False): discovery may
            # stop, but adapter/Store must stay open until the
            # blocked sweep exits.
            self.assertTrue(shutdown.is_alive())
            self.assertEqual(order, ["discovery_stop"])
        finally:
            release.set()
        shutdown.join(timeout=2.0)
        self.assertFalse(shutdown.is_alive())
        self.assertEqual(order, ["discovery_stop", "sweep_exit",
                                 "adapter_close", "store_close"])


if __name__ == "__main__":
    unittest.main()
