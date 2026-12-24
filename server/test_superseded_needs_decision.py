# Regression: carrier task superseding a rounds-exhausted
# needs_decision task must auto-close the old task in the same
# transaction (2026-12-24: old parents hung in the owner's
# pending-decision list after carriers were opened).
import os
import tempfile
import unittest

import platform
from platform import PlatformError, Store


class TestSupersededNeedsDecision(unittest.TestCase):
    def setUp(self):
        fd, self.db = tempfile.mkstemp(suffix=".db")
        os.close(fd)
        self.store = Store(self.db)

    def tearDown(self):
        self.store._conn.close()
        os.unlink(self.db)

    def _old_needs_decision(self, project="proj-x"):
        old = self.store.create_task(project, "old goal", "dev", "dev",
                                     reviewer_id="rev", reviewer_name="rev",
                                     created_by="owner")
        with self.store._lock:
            self.store._update(old["task_id"], state="needs_decision",
                               decision_reason="rounds_exceeded", round=3)
            self.store._conn.commit()
        return old["task_id"]

    def test_carrier_auto_closes_old_task(self):
        old_id = self._old_needs_decision()
        carrier = self.store.create_task(
            "proj-x", "carrier goal", "dev", "dev",
            reviewer_id="rev", reviewer_name="rev", created_by="owner",
            supersedes_task_id=old_id)
        old = self.store.get_task(old_id)
        self.assertEqual(old["state"], "cancelled")
        self.assertEqual(old["decision_reason"], "superseded")
        self.assertEqual(old["superseded_by_task_id"], carrier["task_id"])
        self.assertEqual(carrier["supersedes_task_id"], old_id)
        pending = self.store._conn.execute(
            "SELECT COUNT(*) c FROM tasks WHERE state='needs_decision'"
        ).fetchone()["c"]
        self.assertEqual(pending, 0)
        kinds = [e["kind"] for e in self.store.task_events(old_id, limit=10)]
        self.assertIn("superseded", kinds)

    def test_non_needs_decision_rejected_and_nothing_created(self):
        live = self.store.create_task("proj-x", "live", "dev", "dev",
                                      created_by="owner")
        with self.assertRaises(PlatformError) as ctx:
            self.store.create_task(
                "proj-x", "carrier", "dev", "dev", created_by="owner",
                supersedes_task_id=live["task_id"])
        self.assertEqual(ctx.exception.code, "superseded_not_needs_decision")
        self.assertEqual(self.store.get_task(live["task_id"])["state"],
                         "queued")
        count = self.store._conn.execute(
            "SELECT COUNT(*) c FROM tasks").fetchone()["c"]
        self.assertEqual(count, 1)

    def test_cross_project_rejected(self):
        old_id = self._old_needs_decision(project="proj-a")
        with self.assertRaises(PlatformError) as ctx:
            self.store.create_task(
                "proj-b", "carrier", "dev", "dev", created_by="owner",
                supersedes_task_id=old_id)
        self.assertEqual(ctx.exception.code, "superseded_project_mismatch")
        self.assertEqual(self.store.get_task(old_id)["state"],
                         "needs_decision")

    def test_missing_old_rejected(self):
        with self.assertRaises(PlatformError) as ctx:
            self.store.create_task(
                "proj-x", "carrier", "dev", "dev", created_by="owner",
                supersedes_task_id="0" * 32)
        self.assertEqual(ctx.exception.code, "superseded_task_not_found")

    def test_idempotent_retry_returns_same_carrier(self):
        old_id = self._old_needs_decision()
        kwargs = dict(reviewer_id="rev", reviewer_name="rev",
                      created_by="owner", idempotency_key="carrier-key-1",
                      supersedes_task_id=old_id)
        carrier = self.store.create_task("proj-x", "carrier goal",
                                         "dev", "dev", **kwargs)
        # Lost-response retry: old task is already cancelled, but the
        # same key + same content must replay the original carrier.
        retry = self.store.create_task("proj-x", "carrier goal",
                                       "dev", "dev", **kwargs)
        self.assertEqual(retry["task_id"], carrier["task_id"])
        old = self.store.get_task(old_id)
        self.assertEqual(old["state"], "cancelled")
        self.assertEqual(old["superseded_by_task_id"], carrier["task_id"])
        kinds = [e["kind"] for e in self.store.task_events(old_id, limit=10)]
        self.assertEqual(kinds.count("superseded"), 1)
        count = self.store._conn.execute(
            "SELECT COUNT(*) c FROM tasks").fetchone()["c"]
        self.assertEqual(count, 2)

    def test_same_key_different_supersedes_conflicts(self):
        old_id = self._old_needs_decision()
        other_id = self._old_needs_decision()
        self.store.create_task(
            "proj-x", "carrier goal", "dev", "dev", created_by="owner",
            idempotency_key="carrier-key-2", supersedes_task_id=old_id)
        with self.assertRaises(PlatformError) as ctx:
            self.store.create_task(
                "proj-x", "carrier goal", "dev", "dev", created_by="owner",
                idempotency_key="carrier-key-2",
                supersedes_task_id=other_id)
        self.assertEqual(ctx.exception.code, "idempotency_conflict")
        self.assertEqual(self.store.get_task(other_id)["state"],
                         "needs_decision")

    def test_legacy_key_with_supersedes_fails_closed(self):
        # Pre-F3 legacy record: idempotency row exists but no
        # task_idempotency request_hash, so content (including
        # supersedes_task_id) cannot be verified. Reusing that key
        # with a supersedes target must conflict, never silently
        # return the old task or leave the pending task hanging.
        legacy_task = self.store.create_task(
            "proj-x", "legacy goal", "dev", "dev", created_by="owner",
            idempotency_key="legacy-key-1")
        with self.store._lock:
            self.store._conn.execute(
                "DELETE FROM task_idempotency WHERE idempotency_key=?",
                ("legacy-key-1",))
            self.store._conn.commit()
        old_id = self._old_needs_decision()
        with self.assertRaises(PlatformError) as ctx:
            self.store.create_task(
                "proj-x", "carrier goal", "dev", "dev", created_by="owner",
                idempotency_key="legacy-key-1", supersedes_task_id=old_id)
        self.assertEqual(ctx.exception.code, "idempotency_conflict")
        self.assertEqual(self.store.get_task(old_id)["state"],
                         "needs_decision")
        count = self.store._conn.execute(
            "SELECT COUNT(*) c FROM tasks").fetchone()["c"]
        self.assertEqual(count, 2)
        # Without supersedes, the legacy replay still resolves.
        replay = self.store.create_task(
            "proj-x", "legacy goal", "dev", "dev", created_by="owner",
            idempotency_key="legacy-key-1")
        self.assertEqual(replay["task_id"], legacy_task["task_id"])


if __name__ == "__main__":
    unittest.main()
