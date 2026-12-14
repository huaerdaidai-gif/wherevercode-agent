"""Claim-time one-active gate (wake fix 75153627, Gate A ported from
the public-task-pool branch c616dda3).

The wake slot is delivery-only, so two pending wakes for one seat are
resolved at claim time, not in the slot lock: a seat holding one
claimed, unfinished task is refused a second claim (409 agent_busy),
the refusal is audited, and the held task itself can still be
re-claimed (idempotent replay) or released and re-claimed.
"""

import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from platform import Store, PlatformError  # noqa: E402


class ClaimGateTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = Store(os.path.join(self.tmp.name, "v5.db"))
        for agent_id in ("owner", "manus"):
            self.store._conn.execute(
                "INSERT INTO agents (id, name, scopes, enabled, token_hash,"
                " created_at) VALUES (?,?,?,?, ?,0)",
                (agent_id, agent_id, "agent", 1, "hash-" + agent_id))
        self.store._conn.commit()

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()

    def _start(self):
        return self.store.create_task(
            "proj", "do the work", "manus", "manus", created_by="owner")

    def _events(self, task_id, kind):
        rows = self.store._conn.execute(
            "SELECT kind FROM task_events WHERE task_id=? AND kind=?",
            (task_id, kind)).fetchall()
        return rows

    def test_busy_seat_refused_second_claim_and_audited(self):
        first = self._start()
        second = self._start()
        self.store.claim_task(
            first["task_id"], "manus", "manus", attempt_id="gate-c1")
        with self.assertRaises(PlatformError) as caught:
            self.store.claim_task(
                second["task_id"], "manus", "manus", attempt_id="gate-c2")
        self.assertEqual(caught.exception.code, "agent_busy")
        self.assertIn("在办单", str(caught.exception))
        # The refusal is audited even though the claim rolled back.
        self.assertEqual(
            len(self._events(second["task_id"], "claim_refused_busy")), 1)
        # The second task is untouched and still queued.
        self.assertEqual(
            self.store._row(second["task_id"])["state"], "queued")
        # Re-claiming the held task itself is an idempotent replay,
        # not a new claim: no busy refusal.
        again = self.store.claim_task(
            first["task_id"], "manus", "manus", attempt_id="gate-c1")
        self.assertEqual(again["task"]["state"], "claimed")

    def test_release_then_can_claim(self):
        first = self._start()
        second = self._start()
        claimed = self.store.claim_task(
            first["task_id"], "manus", "manus", attempt_id="gate-r1")
        self.store.release_task(
            first["task_id"], "manus", "manus", reason="先放下",
            attempt_id="gate-r1r",
            execution_generation=claimed["execution_generation"],
            execution_nonce=claimed["execution_nonce"])
        claimed2 = self.store.claim_task(
            second["task_id"], "manus", "manus", attempt_id="gate-r2")
        self.assertEqual(claimed2["task"]["state"], "claimed")
        self.assertEqual(
            len(self._events(second["task_id"], "claim_refused_busy")), 0)


if __name__ == "__main__":
    unittest.main()
