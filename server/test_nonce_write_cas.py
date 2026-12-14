# Two Store objects, one WAL file. The write under test validates the
# nonce, then another connection rotates it, then the write resumes.
# The old nonce must be rejected with nonce_rotated: no lease, state,
# page, or idempotency change, and one nonce_rotated_rejected audit.
# A completed attempt_id still replays.
import os
import tempfile
import threading
import time
import unittest

import platform
from platform import Store, PlatformError


class TestStaleNonceWriteWindow(unittest.TestCase):
    def setUp(self):
        fd, self.path = tempfile.mkstemp(suffix=".db")
        os.close(fd)
        self.a = Store(self.path)
        self.b = Store(self.path)

    def tearDown(self):
        for store in (self.a, self.b):
            try:
                store.close()
            except Exception:
                pass
        for suffix in ("", "-wal", "-shm"):
            try:
                os.unlink(self.path + suffix)
            except FileNotFoundError:
                pass

    def _agent(self, agent_id, roles):
        self.a.create_agent(
            agent_id, agent_id, "v5_" + agent_id + ("x" * 24),
            ["agent"], list(roles))

    def _claimed_work(self):
        self._agent("dev", ["dev"])
        task = self.a.create_task("proj", "race goal", "dev", "dev")
        claimed = self.a.claim_task(
            task["task_id"], "dev", "dev", attempt_id="claim-dev")
        return task["task_id"], claimed

    def _claimed_pack(self):
        self._agent("dev", ["dev"])
        self._agent("pack", ["pack"])
        task = self.a.create_task("proj", "pack goal", "dev", "dev")
        tid = task["task_id"]
        claimed = self.a.claim_task(
            tid, "dev", "dev", attempt_id="claim-dev")
        self.a.submit_work(
            tid, "dev", "dev", "shipped", branch="task/race",
            execution_generation=claimed["execution_generation"],
            execution_nonce=claimed["execution_nonce"],
            attempt_id="submit-dev")
        pack = self.a._conn.execute(
            "SELECT task_id FROM tasks WHERE parent_id=? AND kind='pack'",
            (tid,)).fetchone()
        self.assertIsNotNone(pack)
        pack_id = pack["task_id"]
        opened = self.a.claim_task(
            pack_id, "pack", "pack", attempt_id="claim-pack")
        return tid, pack_id, opened

    def _age(self, task_id):
        old = time.time() - (platform.NONCE_SILENT_SECONDS + 5)
        self.a._conn.execute(
            "UPDATE tasks SET last_nonce_activity_at=? WHERE task_id=?",
            (old, task_id))
        self.a._conn.commit()

    def _rotate_during(self, task_id, agent_id, call):
        """Pause call() before its write transaction and rotate on self.b.

        The pause is before BEGIN IMMEDIATE, so the other connection can
        commit the rotation. The call then re-reads inside that
        transaction and must reject the old nonce.
        """
        entered = threading.Event()
        release = threading.Event()
        seen = {"n": 0}
        orig = Store._begin_atomic
        target = self.a

        def wrapped(store):
            if store is target and seen["n"] == 0:
                seen["n"] = 1
                entered.set()
                if not release.wait(15):
                    raise TimeoutError("rotation side did not release")
            return orig(store)

        box = {}

        def runner():
            try:
                box["result"] = call()
            except BaseException as exc:  # noqa: BLE001
                box["error"] = exc

        Store._begin_atomic = wrapped
        thread = threading.Thread(target=runner)
        thread.start()
        try:
            self.assertTrue(
                entered.wait(10),
                "stale call never reached its write transaction")
            rotated = self.b.claim_task(
                task_id, agent_id, agent_id, attempt_id="rot-during")
            self.assertTrue(rotated.get("nonce_rotated"))
            snap = dict(self.b._row(task_id))
            before = list(self.b.task_events(task_id, limit=200))
        finally:
            release.set()
            thread.join(10)
            Store._begin_atomic = orig
        self.assertFalse(thread.is_alive(), "stale call did not finish")
        return box, snap, before

    def _assert_rejected(self, task_id, box, snap, before, attempt_id,
                         work_id=None):
        err = box.get("error")
        self.assertIsInstance(err, PlatformError, box.get("result"))
        self.assertEqual(err.code, "nonce_rotated")
        self.assertNotIn(snap["generation_nonce"], str(err))
        row = self.b._row(task_id)
        for field in ("state", "version", "generation_nonce", "nonce_epoch",
                      "lease_until", "last_nonce_activity_at", "attempt",
                      "attempt_id"):
            self.assertEqual(row[field], snap[field], field)
        after = self.b.task_events(task_id, limit=200)
        seen = {event["seq"] for event in before}
        new = [event for event in after if event["seq"] not in seen]
        self.assertEqual(
            [event["kind"] for event in new], ["nonce_rotated_rejected"])
        self.assertNotIn(snap["generation_nonce"], new[0]["text"])
        self.assertEqual(new[0]["generation"], snap["attempt"])
        stored = self.b._conn.execute(
            "SELECT COUNT(*) AS n FROM idempotency"
            " WHERE task_id=? AND attempt_id=?",
            (task_id, attempt_id)).fetchone()["n"]
        self.assertEqual(stored, 0)
        if work_id is not None:
            pages = self.b._conn.execute(
                "SELECT COUNT(*) AS n FROM delivery_pages WHERE task_id=?",
                (work_id,)).fetchone()["n"]
            self.assertEqual(pages, 0)
            progress = [
                event for event in self.b.task_events(work_id, limit=200)
                if event["kind"] == "pack_progress"]
            self.assertEqual(progress, [])

    def test_report_progress_old_nonce_has_no_side_effect(self):
        tid, opened = self._claimed_work()
        self._age(tid)
        old = opened["execution_nonce"]
        gen = opened["execution_generation"]
        box, snap, before = self._rotate_during(
            tid, "dev", lambda: self.a.report_progress(
                tid, "dev", "dev", "stale progress",
                execution_generation=gen, execution_nonce=old,
                attempt_id="stale-progress"))
        self._assert_rejected(tid, box, snap, before, "stale-progress")
        ok = self.a.report_progress(
            tid, "dev", "dev", "fresh progress",
            execution_generation=snap["attempt"],
            execution_nonce=snap["generation_nonce"],
            attempt_id="fresh-progress")
        self.assertTrue(ok["ok"])
        self.assertEqual(
            [event["kind"] for event in self.b.task_events(tid)
             if event["kind"] == "progress"],
            ["progress"])

    def test_heartbeat_old_nonce_does_not_renew(self):
        tid, opened = self._claimed_work()
        self._age(tid)
        old = opened["execution_nonce"]
        gen = opened["execution_generation"]
        box, snap, before = self._rotate_during(
            tid, "dev", lambda: self.a.heartbeat(
                tid, "dev", execution_generation=gen,
                execution_nonce=old, attempt_id="stale-heartbeat"))
        self._assert_rejected(tid, box, snap, before, "stale-heartbeat")
        anchor = self.b._row(tid)["last_nonce_activity_at"]
        ok = self.a.heartbeat(
            tid, "dev", execution_generation=snap["attempt"],
            execution_nonce=snap["generation_nonce"],
            attempt_id="fresh-heartbeat")
        self.assertTrue(ok["ok"])
        row = self.b._row(tid)
        self.assertGreater(row["lease_until"], snap["lease_until"])
        self.assertEqual(row["last_nonce_activity_at"], anchor)
        self.assertEqual(
            [event["kind"] for event in self.b.task_events(tid)
             if event["kind"] == "progress"],
            [])

    def test_release_old_nonce_leaves_the_claim(self):
        tid, opened = self._claimed_work()
        self._age(tid)
        old = opened["execution_nonce"]
        gen = opened["execution_generation"]
        box, snap, before = self._rotate_during(
            tid, "dev", lambda: self.a.release_task(
                tid, "dev", "dev", "stale release",
                execution_generation=gen, execution_nonce=old,
                attempt_id="stale-release"))
        self._assert_rejected(tid, box, snap, before, "stale-release")
        self.assertEqual(self.b._row(tid)["state"], "claimed")
        ok = self.a.release_task(
            tid, "dev", "dev", "fresh release",
            execution_generation=snap["attempt"],
            execution_nonce=snap["generation_nonce"],
            attempt_id="fresh-release")
        self.assertTrue(ok["ok"])
        self.assertEqual(self.b._row(tid)["state"], "needs_decision")
        self.assertEqual(self.b._row(tid)["attempt"], snap["attempt"])

    def test_attach_old_nonce_writes_no_page(self):
        work_id, pack_id, opened = self._claimed_pack()
        self._age(pack_id)
        old = opened["execution_nonce"]
        gen = opened["execution_generation"]
        box, snap, before = self._rotate_during(
            pack_id, "pack", lambda: self.a.attach_delivery(
                pack_id, "pack", "pack", 1, 2,
                "diff --git a/a.txt b/a.txt\n+stale\n",
                execution_generation=gen, execution_nonce=old,
                attempt_id="stale-attach"))
        self._assert_rejected(
            pack_id, box, snap, before, "stale-attach", work_id=work_id)
        self.assertEqual(self.b._row(pack_id)["state"], "claimed")
        ok = self.a.attach_delivery(
            pack_id, "pack", "pack", 1, 2,
            "diff --git a/a.txt b/a.txt\n+fresh\n",
            execution_generation=snap["attempt"],
            execution_nonce=snap["generation_nonce"],
            attempt_id="fresh-attach")
        self.assertTrue(ok["ok"])
        self.assertFalse(ok["complete"])
        self.assertEqual(ok["pages_received"], 1)

    def test_completed_progress_replays_with_the_old_nonce(self):
        tid, opened = self._claimed_work()
        old = opened["execution_nonce"]
        gen = opened["execution_generation"]
        self._age(tid)
        rotated = self.a.claim_task(
            tid, "dev", "dev", attempt_id="rot-replay")
        self.assertTrue(rotated.get("nonce_rotated"))
        first = self.a.report_progress(
            tid, "dev", "dev", "landed",
            execution_generation=gen,
            execution_nonce=rotated["execution_nonce"],
            attempt_id="prog-replay")
        again = self.a.report_progress(
            tid, "dev", "dev", "ignored",
            execution_generation=gen, execution_nonce=old,
            attempt_id="prog-replay")
        self.assertEqual(again, first)
        progress = [event for event in self.a.task_events(tid)
                    if event["kind"] == "progress"]
        self.assertEqual(len(progress), 1)
        audit = [event for event in self.a.task_events(tid)
                 if event["kind"] == "nonce_rotated_rejected"]
        self.assertEqual(audit, [])

    def _assert_rotated_nonce_beats_stale_version(self, task_id, old_version,
                                                   call, attempt_id):
        snap = dict(self.a._row(task_id))
        self.assertNotEqual(snap["version"], old_version)
        before = list(self.a.task_events(task_id, limit=200))
        with self.assertRaises(PlatformError) as caught:
            call()
        self.assertEqual(caught.exception.code, "nonce_rotated")
        self.assertNotIn(snap["generation_nonce"], str(caught.exception))
        row = self.a._row(task_id)
        for field in ("state", "version", "generation_nonce", "nonce_epoch",
                      "lease_until", "last_nonce_activity_at", "attempt",
                      "attempt_id"):
            self.assertEqual(row[field], snap[field], field)
        seen = {event["seq"] for event in before}
        new = [event for event in self.a.task_events(task_id, limit=200)
               if event["seq"] not in seen]
        self.assertEqual(
            [event["kind"] for event in new], ["nonce_rotated_rejected"])
        stored = self.a._conn.execute(
            "SELECT COUNT(*) AS n FROM idempotency"
            " WHERE task_id=? AND attempt_id=?",
            (task_id, attempt_id)).fetchone()["n"]
        self.assertEqual(stored, 0)

    def test_stale_version_and_old_nonce_is_nonce_rotated(self):
        tid, opened = self._claimed_work()
        old_version = opened["task"]["version"]
        old = opened["execution_nonce"]
        gen = opened["execution_generation"]
        self._age(tid)
        rotated = self.a.claim_task(
            tid, "dev", "dev", attempt_id="rot-version")
        self.assertTrue(rotated.get("nonce_rotated"))
        calls = (
            ("stale-ver-progress", lambda: self.a.report_progress(
                tid, "dev", "dev", "stale progress",
                expected_version=old_version,
                execution_generation=gen, execution_nonce=old,
                attempt_id="stale-ver-progress")),
            ("stale-ver-heartbeat", lambda: self.a.heartbeat(
                tid, "dev", expected_version=old_version,
                execution_generation=gen, execution_nonce=old,
                attempt_id="stale-ver-heartbeat")),
            ("stale-ver-release", lambda: self.a.release_task(
                tid, "dev", "dev", "stale release",
                expected_version=old_version,
                execution_generation=gen, execution_nonce=old,
                attempt_id="stale-ver-release")),
            ("stale-ver-submit", lambda: self.a.submit_work(
                tid, "dev", "dev", "stale submit", branch="task/stale",
                expected_version=old_version,
                execution_generation=gen, execution_nonce=old,
                attempt_id="stale-ver-submit")),
        )
        for attempt_id, call in calls:
            self._assert_rotated_nonce_beats_stale_version(
                tid, old_version, call, attempt_id)
        self.assertEqual(self.a._row(tid)["state"], "claimed")

    def test_current_nonce_and_stale_version_stays_stale_version(self):
        tid, opened = self._claimed_work()
        old_version = opened["task"]["version"]
        nonce = opened["execution_nonce"]
        gen = opened["execution_generation"]
        self.a.heartbeat(
            tid, "dev", execution_generation=gen, execution_nonce=nonce,
            attempt_id="hb-bump")
        self.assertNotEqual(self.a._row(tid)["version"], old_version)
        before = [event["seq"] for event in self.a.task_events(tid, limit=200)]
        with self.assertRaises(PlatformError) as caught:
            self.a.report_progress(
                tid, "dev", "dev", "stale version",
                expected_version=old_version,
                execution_generation=gen, execution_nonce=nonce,
                attempt_id="prog-stale-ver")
        self.assertEqual(caught.exception.code, "stale_version")
        new = [event for event in self.a.task_events(tid, limit=200)
               if event["seq"] not in before]
        self.assertEqual(new, [])
        self.assertEqual(
            self.a._conn.execute(
                "SELECT COUNT(*) AS n FROM idempotency"
                " WHERE task_id=? AND attempt_id=?",
                (tid, "prog-stale-ver")).fetchone()["n"], 0)

    def test_completed_progress_replays_with_stale_version(self):
        tid, opened = self._claimed_work()
        old = opened["execution_nonce"]
        gen = opened["execution_generation"]
        self._age(tid)
        rotated = self.a.claim_task(
            tid, "dev", "dev", attempt_id="rot-replay-ver")
        self.assertTrue(rotated.get("nonce_rotated"))
        version_at_write = self.a._row(tid)["version"]
        first = self.a.report_progress(
            tid, "dev", "dev", "landed",
            expected_version=version_at_write,
            execution_generation=gen,
            execution_nonce=rotated["execution_nonce"],
            attempt_id="prog-replay-ver")
        self.assertNotEqual(self.a._row(tid)["version"], version_at_write)
        again = self.a.report_progress(
            tid, "dev", "dev", "ignored",
            expected_version=version_at_write,
            execution_generation=gen, execution_nonce=old,
            attempt_id="prog-replay-ver")
        self.assertEqual(again, first)
        progress = [event for event in self.a.task_events(tid)
                    if event["kind"] == "progress"]
        self.assertEqual(len(progress), 1)
        audit = [event for event in self.a.task_events(tid)
                 if event["kind"] == "nonce_rotated_rejected"]
        self.assertEqual(audit, [])

    def test_attach_stale_version_and_old_nonce_is_nonce_rotated(self):
        work_id, pack_id, opened = self._claimed_pack()
        old_version = opened["task"]["version"]
        old = opened["execution_nonce"]
        gen = opened["execution_generation"]
        self._age(pack_id)
        rotated = self.a.claim_task(
            pack_id, "pack", "pack", attempt_id="rot-pack-ver")
        self.assertTrue(rotated.get("nonce_rotated"))
        self._assert_rotated_nonce_beats_stale_version(
            pack_id, old_version,
            lambda: self.a.attach_delivery(
                pack_id, "pack", "pack", 1, 2,
                "diff --git a/a.txt b/a.txt\n+stale\n",
                expected_version=old_version,
                execution_generation=gen, execution_nonce=old,
                attempt_id="stale-ver-attach"),
            "stale-ver-attach")
        pages = self.a._conn.execute(
            "SELECT COUNT(*) AS n FROM delivery_pages WHERE task_id=?",
            (work_id,)).fetchone()["n"]
        self.assertEqual(pages, 0)
        self.assertEqual(self.a._row(pack_id)["state"], "claimed")


if __name__ == "__main__":
    unittest.main()
