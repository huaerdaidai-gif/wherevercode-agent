"""Regression: reassign must transfer the rework reservation.

Production incident 2026-12-24 (gateway B0): a changes_requested round
is queued with reserved_for_id=previous executor and claim_task refuses
anyone else with task_reserved. coordinator_reassign_task changed only
assignee_id, so the new executor did the rework but could never claim
or submit; the previous executor had to close out. Reassigning must
move reserved_for_id (with a fresh window) to the new seat. The
watchdog reassign path goes through coordinator_reassign_task, and
the seat-pool switch has the same obligation.
"""
import os
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from platform import PlatformError, Store


class ReassignReservedTransfer(unittest.TestCase):
    def setUp(self):
        fd, self.db = tempfile.mkstemp(suffix=".db")
        os.close(fd)
        self.store = Store(self.db)
        for aid, scopes in (("coord", ["coordinator"]),
                            ("dev1", ["agent"]), ("dev2", ["agent"])):
            self.store.create_agent(aid, aid, "tok-" + aid + "x" * 24,
                                    scopes, ["dev"])
        self.store.grant_coordinator("owner", "coord", "proj-x")

    def tearDown(self):
        for suffix in ("", "-wal", "-shm"):
            try:
                os.unlink(self.db + suffix)
            except OSError:
                pass

    def _rework_task(self, reserved_until=None):
        task = self.store.create_task("proj-x", "build it", "dev1", "dev1",
                                      created_by="coord")
        tid = task["task_id"]
        # changes_requested round: queued, reserved for previous executor
        self.store._update(
            tid, state="queued", round=2, reserved_for_id="dev1",
            reserved_until=reserved_until or time.time() + 7200)
        self.store._conn.commit()
        return tid

    def test_reassign_transfers_reservation_and_new_seat_claims(self):
        tid = self._rework_task()
        row = self.store._row(tid)
        self.store.coordinator_reassign_task(
            "coord", tid, "dev2", "换人返工",
            expected_version=row["version"])
        row = self.store._row(tid)
        self.assertEqual(row["assignee_id"], "dev2")
        self.assertEqual(row["reserved_for_id"], "dev2")
        result = self.store.claim_task(
            tid, "dev2", "dev2", expected_version=row["version"],
            attempt_id="claim-dev2-1")
        self.assertEqual(result["task"]["state"], "claimed")
        row = self.store._row(tid)
        self.assertEqual(row["claimed_by_id"], "dev2")
        # claim consumes the reservation
        self.assertIsNone(row["reserved_for_id"])
        self.assertIsNone(row["reserved_until"])

    def test_reassign_refreshes_reservation_window(self):
        tid = self._rework_task(reserved_until=time.time() + 60)
        row = self.store._row(tid)
        self.store.coordinator_reassign_task(
            "coord", tid, "dev2", "换人返工",
            expected_version=row["version"])
        row = self.store._row(tid)
        self.assertGreater(row["reserved_until"],
                           time.time() + self.store.lease_seconds - 60)

    def test_reassign_without_reservation_stays_unreserved(self):
        task = self.store.create_task("proj-x", "build it", "dev1", "dev1",
                                      created_by="coord")
        tid = task["task_id"]
        row = self.store._row(tid)
        self.store.coordinator_reassign_task(
            "coord", tid, "dev2", "换人",
            expected_version=row["version"])
        row = self.store._row(tid)
        self.assertIsNone(row["reserved_for_id"])
        self.assertIsNone(row["reserved_until"])
        self.store.claim_task(tid, "dev2", "dev2",
                              expected_version=row["version"],
                              attempt_id="claim-dev2-2")
        self.assertEqual(self.store._row(tid)["claimed_by_id"], "dev2")

    def test_old_executor_cannot_claim_after_transfer(self):
        tid = self._rework_task()
        row = self.store._row(tid)
        self.store.coordinator_reassign_task(
            "coord", tid, "dev2", "换人返工",
            expected_version=row["version"])
        row = self.store._row(tid)
        with self.assertRaises(PlatformError):
            self.store.claim_task(tid, "dev1", "dev1",
                                  expected_version=row["version"],
                                  attempt_id="claim-dev1-1")

    def test_pool_switch_transfers_reservation(self):
        tid = self._rework_task()
        task = self.store._row(tid)
        outcome = {"next": {
            "selected": True,
            "member": {"agent_id": "dev2", "alias": "dev2",
                       "member_id": "m2"},
            "group": {"pool_id": "pool-1"}}}
        self.store.reassign_pool_next(task, outcome)
        self.store._conn.commit()
        row = self.store._row(tid)
        self.assertEqual(row["assignee_id"], "dev2")
        self.assertEqual(row["reserved_for_id"], "dev2")
        self.store.claim_task(tid, "dev2", "dev2",
                              expected_version=row["version"],
                              attempt_id="claim-dev2-3")
        self.assertEqual(self.store._row(tid)["claimed_by_id"], "dev2")


if __name__ == "__main__":
    unittest.main()
