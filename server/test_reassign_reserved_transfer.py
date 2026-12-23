"""Regression: reassign must transfer the rework reservation.

Production incident 2026-12-24 (gateway B0): a changes_requested round
is queued with reserved_for_id=previous executor and claim_task refuses
anyone else with task_reserved. coordinator_reassign_task changed only
assignee_id, so the new executor did the rework but could never claim
or submit; the previous executor had to close out. Reassigning must
move reserved_for_id (with a fresh window) to the new seat. Only manual coordinator reassign (and the seat-pool switch)
transfers it; watchdog must not reassign at all during the
reservation window.
"""
import os
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from platform import PlatformError, Store
import seat_pool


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
        # claim does NOT consume the reservation (contract
        # a07-rework-rounds: reserved_for_id survives claimed/reviewing)
        self.assertEqual(row["reserved_for_id"], "dev2")
        self.assertIsNotNone(row["reserved_until"])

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
        self.assertEqual(row["reserved_for_id"], "dev2")
        with self.assertRaises(PlatformError):
            self.store.claim_task(tid, "dev1", "dev1",
                                  expected_version=row["version"],
                                  attempt_id="claim-dev1-1")

    def test_pool_switch_transfers_reservation(self):
        # Real chain: rework round reserved for dev1 -> dev1 claims
        # (reservation survives claim) -> dev1 releases -> pool switch
        # must transfer the reservation to the next seat dev2, who can
        # then claim. No hand-built queued+reserved state.
        group = seat_pool.create_group(self.store, "pool-label", "号池")
        first = seat_pool.add_member(
            self.store, group["pool_id"], "dev1", alias="dev1",
            capabilities="work", ordinal=0, quota_limit=10)
        seat_pool.add_member(
            self.store, group["pool_id"], "dev2", alias="dev2",
            capabilities="work", ordinal=1, quota_limit=10)
        tid = self._rework_task()
        self.store._update(
            tid, seat_pool_id=group["pool_id"],
            seat_pool_member_id=first["member_id"],
            seat_pool_task_type="work")
        self.store._conn.commit()
        row = self.store._row(tid)
        claimed = self.store.claim_task(
            tid, "dev1", "dev1", expected_version=row["version"],
            attempt_id="claim-dev1-pool")
        self.assertEqual(self.store._row(tid)["reserved_for_id"], "dev1")
        self.store.release_task(
            tid, "dev1", "dev1", reason="干不了",
            attempt_id="release-dev1-pool",
            execution_generation=claimed["execution_generation"],
            execution_nonce=claimed["execution_nonce"])
        row = self.store._row(tid)
        self.assertEqual(row["state"], "queued")
        self.assertEqual(row["assignee_id"], "dev2")
        self.assertEqual(row["reserved_for_id"], "dev2")
        self.store.claim_task(tid, "dev2", "dev2",
                              expected_version=row["version"],
                              attempt_id="claim-dev2-3")
        self.assertEqual(self.store._row(tid)["claimed_by_id"], "dev2")


if __name__ == "__main__":
    unittest.main()


class WatchdogReservedGuard(unittest.TestCase):
    """Watchdog must not reassign during an active rework reservation,
    must not consume reassign_once doing so, and may reassign after
    expiry. Expired reservations are never renewed by reassign."""

    def _wd(self, calls):
        from task_watchdog import MemoryStore, TaskWatchdog
        sent = []
        wd = TaskWatchdog(
            notifier=sent.append, idle_seats=lambda: ["dev2"],
            reassigner=lambda t, v, s: calls.append((t, v, s)) or True,
            store=MemoryStore(), clock=lambda: 1_000_000.0)
        return wd, sent

    def _snap(self, reserved_until):
        from task_watchdog import TaskSnapshot
        return TaskSnapshot(
            "t1", "demo", "queued", assignee="dev1", version=1, round=2,
            queued_at=1_000_000.0 - 20 * 60,
            reserved_for_id="dev1", reserved_until=reserved_until)

    def test_watchdog_no_reassign_during_reservation_once_intact(self):
        calls = []
        wd, sent = self._wd(calls)
        acts = wd.scan([self._snap(1_000_000.0 + 7200)], 1_000_000.0)
        self.assertEqual(calls, [])  # no auto-reassign in reservation
        self.assertEqual([a.kind for a in acts], ["queued_escalate"])
        self.assertIn("muse", sent[0].mentions)   # chair told once
        self.assertIn("dev1", sent[0].mentions)   # holder nudged
        self.assertFalse(wd.store.once_claimed(
            "watchdog:reassign_once:t1:r2"))  # once-key not consumed
        # second scan: still no reassign, no repeat chair escalate
        acts = wd.scan([self._snap(1_000_000.0 + 7200)],
                       1_000_000.0 + 60)
        self.assertEqual(calls, [])
        self.assertNotIn("queued_escalate", [a.kind for a in acts])

    def test_watchdog_reassigns_after_reservation_expires(self):
        calls = []
        wd, sent = self._wd(calls)
        wd.scan([self._snap(1_000_000.0 + 600)], 1_000_000.0)
        self.assertEqual(calls, [])
        # reservation expired: later scan auto-reassigns (once intact)
        acts = wd.scan([self._snap(1_000_000.0 + 600)],
                       1_000_000.0 + 601)
        self.assertEqual(calls, [("t1", 1, "dev2")])
        self.assertEqual(acts[0].kind, "queued_reassign")

    def test_expired_reservation_not_renewed_by_reassign(self):
        store_case = ReassignReservedTransfer(methodName="run")
        store_case.setUp()
        try:
            tid = store_case._rework_task(
                reserved_until=time.time() - 10)  # expired, uncleared
            row = store_case.store._row(tid)
            store_case.store.coordinator_reassign_task(
                "coord", tid, "dev2", "换人返工",
                expected_version=row["version"])
            row = store_case.store._row(tid)
            self.assertEqual(row["assignee_id"], "dev2")
            self.assertIsNone(row["reserved_for_id"])   # not renewed
            self.assertIsNone(row["reserved_until"])
            store_case.store.claim_task(
                tid, "dev2", "dev2", expected_version=row["version"],
                attempt_id="claim-dev2-expired")
            self.assertEqual(
                store_case.store._row(tid)["claimed_by_id"], "dev2")
        finally:
            store_case.tearDown()
