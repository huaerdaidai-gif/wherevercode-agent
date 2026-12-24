# Regression: stuck claimed tasks auto-release (2026-12-24).
# Heartbeat-only seats must not pin a task forever, and the lease
# sweep must run in the background even when the judgement watchdog
# is disabled (V5_WATCHDOG_OFF=1).
import os
import tempfile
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

    def test_sweeper_independent_of_watchdog_off(self):
        runner = platform.start_lease_sweeper(
            self.store, environ={"V5_WATCHDOG_OFF": "1",
                                 "V5_LEASE_SWEEP_INTERVAL": "60"})
        self.assertIsNotNone(runner)
        runner.stop()
        off = platform.start_lease_sweeper(
            self.store, environ={"V5_LEASE_SWEEP_OFF": "1"})
        self.assertIsNone(off)


if __name__ == "__main__":
    unittest.main()
