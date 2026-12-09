# -*- coding: utf-8 -*-
"""Round-3 reproduction suite: Manus round-2 acceptance negatives
(report 40dd02df). Written before the fixes; each test encodes the
REQUIRED behaviour, so a failure here is a reproduced defect."""
import json
import os
import sqlite3
import tempfile
import threading
import unittest

from test_coordinator_rework import Base
from v5_platform import Store


class TestR1CrossStoreAtomicity(unittest.TestCase):
    def test_revoke_cannot_interleave_two_stores(self):
        """With a real SQLite write transaction, a revocation from a
        second Store cannot land mid-dispatch: it waits for the atomic
        section to commit, then applies to a fully-created task whose
        execution gates are already closed to it."""
        fd, path = tempfile.mkstemp(suffix=".db")
        os.close(fd)
        orig_create = Store.create_task
        try:
            a, b = Store(path), Store(path)
            a._conn.execute(
                "INSERT INTO agents (id, name, scopes, enabled,"
                " token_hash, created_at) VALUES ('coord','coord',"
                "'agent,coordinator',1,?,0)", ("c" * 64,))
            a._conn.execute(
                "INSERT INTO agents (id, name, scopes, enabled,"
                " token_hash, created_at) VALUES ('dev','dev','agent',1,"
                "?,0)", ("d" * 64,))
            a._conn.execute(
                "INSERT INTO coordinator_grants (agent_id, project_id,"
                " cloud_channel_id, granted_by, created_at)"
                " VALUES ('coord','proj-x',NULL,'owner',0)")
            a._conn.commit()
            created_evt = threading.Event()
            release_evt = threading.Event()

            def pausing_create(self, *args, **kw):
                task = orig_create(self, *args, **kw)
                created_evt.set()
                release_evt.wait(timeout=20)
                return task

            Store.create_task = pausing_create
            outcome = {}

            def run_create():
                try:
                    outcome["task"] = a.create_task_coordinated(
                        "coord", "proj-x", "g", "dev", "dev")
                except Exception as e:  # noqa: BLE001
                    outcome["error"] = e

            def run_revoke():
                try:
                    outcome["revoked"] = b.revoke_coordinator(
                        "coord", "proj-x")
                except Exception as e:  # noqa: BLE001
                    outcome["revoke_error"] = e

            ta = threading.Thread(target=run_create)
            ta.start()
            self.assertTrue(created_evt.wait(timeout=15))
            tb = threading.Thread(target=run_revoke)
            tb.start()
            tb.join(timeout=2)
            self.assertTrue(
                tb.is_alive(),
                "revocation interleaved into the dispatch transaction")
            release_evt.set()
            ta.join(timeout=15)
            tb.join(timeout=15)
            self.assertNotIn("error", outcome)
            self.assertEqual(outcome.get("revoked"), {"revoked": 1})
            tid = outcome["task"]["task_id"]
            self.assertIsNotNone(b._row(tid))
            with self.assertRaises(Exception) as cm:
                b.claim_task(tid, "dev", "dev")
            self.assertEqual(getattr(cm.exception, "code", None),
                             "grant_revoked")
        finally:
            Store.create_task = orig_create
            os.unlink(path)


class TestR2RevocationSemantics(Base):
    def test_submit_after_revoke_rejected(self):
        self.grant(channel=self.chan_a)
        is_err, res = self.call(
            self.coord, "start_task",
            {"project_id": "proj-x", "goal": "g", "agent": self.dev_id,
             "cloud_channel_id": self.chan_a})
        self.assertFalse(is_err, self.msg(res))
        tid = res["task"]["task_id"]
        from v5_seats import SeatRegistry
        SeatRegistry(self.store).acknowledge(self.dev_id, tid)
        is_err, _ = self.call(self.dev, "claim_task", {"task_id": tid})
        self.assertFalse(is_err)
        self.call(self.owner, "coordinator_revoke",
                  {"agent_id": self.coord_id, "project_id": "proj-x",
                   "cloud_channel_id": self.chan_a})
        is_err, res = self.call(
            self.dev, "submit_result",
            {"task_id": tid, "summary": "late", "branch": "work/x"})
        self.assertTrue(is_err,
                        "claimed task submitted AFTER revocation: "
                        + self.msg(res))
        self.assertIn("授权已撤销", self.msg(res),
                      "rejection must come from the grant gate: "
                      + self.msg(res))


class TestR3SourceAndIdempotency(Base):
    def test_source_message_without_channel_rejected(self):
        is_err, res = self.call(
            self.owner, "start_task",
            {"project_id": "proj-x", "goal": "g", "agent": self.dev_id,
             "source_message_id": "0000000000000000000000000000fake"})
        self.assertTrue(is_err,
                        "fabricated source_message_id without channel "
                        "was accepted: " + self.msg(res))

    def test_same_key_different_title_conflicts(self):
        self.grant(channel=self.chan_a)
        args = {"project_id": "proj-x", "goal": "same goal",
                "agent": self.dev_id, "idempotency_key": "k-title",
                "cloud_channel_id": self.chan_a}
        is_err, r1 = self.call(self.coord, "start_task",
                               dict(args, title="Title One"))
        self.assertFalse(is_err, self.msg(r1))
        is_err, r2 = self.call(self.coord, "start_task",
                               dict(args, title="Title Two"))
        self.assertTrue(is_err,
                        "same key + different title silently aliased: "
                        + self.msg(r2))


class TestR4ChannelACL(Base):
    def test_non_member_cannot_see_or_join_restricted_channel(self):
        is_err, res = self.call(self.bdev, "agent_channel_list", {})
        self.assertFalse(is_err, self.msg(res))
        names = [c.get("name") for c in res.get("channels", [])]
        self.assertNotIn("chan-a", names,
                         "non-member can discover restricted chan-a")
        is_err, res = self.call(self.bdev, "agent_channel_join",
                                {"channel_id": self.chan_a})
        self.assertTrue(is_err,
                        "non-member self-joined restricted channel: "
                        + self.msg(res))


class TestR5SupervisionPaging(Base):
    def test_first_page_not_empty_when_visible_events_exist(self):
        self.grant(channel=self.chan_a)
        # an event in chan-b (hidden) then one in chan-a (visible)
        tb = self.owner_task(channel=self.chan_b, agent=self.bdev_id)
        ta = self.owner_task(channel=self.chan_a)
        is_err, snap = self.call(self.coord, "supervision_snapshot",
                                 {"project_id": "proj-x", "limit": 1})
        self.assertFalse(is_err, self.msg(snap))
        self.assertTrue(snap.get("events"),
                        "first page empty although a visible event "
                        "exists in range: " + self.msg(snap))


class TestR2EventAndA2ABypass(Base):
    def _dispatched(self):
        self.grant(channel=self.chan_a)
        is_err, res = self.call(
            self.coord, "start_task",
            {"project_id": "proj-x", "goal": "g", "agent": self.dev_id,
             "cloud_channel_id": self.chan_a})
        self.assertFalse(is_err, self.msg(res))
        tid = res["task"]["task_id"]
        from v5_seats import SeatRegistry
        SeatRegistry(self.store).acknowledge(self.dev_id, tid)
        return tid

    def _revoke(self):
        self.call(self.owner, "coordinator_revoke",
                  {"agent_id": self.coord_id, "project_id": "proj-x",
                   "cloud_channel_id": self.chan_a})

    def test_apply_task_event_blocked_after_revoke(self):
        from v5_seats import SeatRegistry, SeatError
        tid = self._dispatched()
        self._revoke()
        with self.assertRaises(SeatError):
            SeatRegistry(self.store).apply_task_event(
                self.dev_id,
                {"task_id": tid, "seq": 1, "kind": "submitted",
                 "payload": {"summary": "late"}})
        self.assertNotEqual(self.store._row(tid)["state"], "submitted")

    def test_a2a_visibility_follows_grants(self):
        from v5_platform import _a2a_visible
        tid = self._dispatched()
        task = self.store._row(tid)
        coord_agent = {"id": self.coord_id, "scopes": ["coordinator"]}
        self.assertTrue(_a2a_visible(task, coord_agent, self.store))
        self._revoke()
        self.assertFalse(_a2a_visible(task, coord_agent, self.store))



class _PausingConn:
    """Delegates to the store connection but pauses inside the atomic
    section when a statement containing the marker runs, so a test can
    interleave a revocation from a second Store mid-write."""

    def __init__(self, inner, marker, entered, release):
        self._inner = inner
        self._marker = marker
        self._entered = entered
        self._release = release

    def execute(self, sql, params=()):
        if self._marker in sql:
            self._entered.set()
            self._release.wait(timeout=20)
        return self._inner.execute(sql, params)

    def __getattr__(self, name):
        return getattr(self._inner, name)


class _FaultConn:
    def __init__(self, inner, marker):
        self._inner = inner
        self._marker = marker

    def execute(self, sql, params=()):
        if self._marker in sql:
            raise sqlite3.OperationalError("injected failure")
        return self._inner.execute(sql, params)

    def __getattr__(self, name):
        return getattr(self._inner, name)


def _two_stores_with_grant():
    fd, path = tempfile.mkstemp(suffix=".db")
    os.close(fd)
    a, b = Store(path), Store(path)
    a._conn.execute(
        "INSERT INTO agents (id, name, scopes, enabled, token_hash,"
        " created_at) VALUES ('coord','coord','agent,coordinator',1,"
        "?,0)", ("c" * 64,))
    a._conn.execute(
        "INSERT INTO agents (id, name, scopes, enabled, token_hash,"
        " created_at) VALUES ('dev','dev','agent',1,?,0)",
        ("d" * 64,))
    a._conn.execute(
        "INSERT INTO coordinator_grants (agent_id, project_id,"
        " cloud_channel_id, granted_by, created_at)"
        " VALUES ('coord','proj-x',NULL,'owner',0)")
    a._conn.execute(
        "INSERT INTO channels (id, name, created_at, join_policy)"
        " VALUES ('chan-1','c',0,'open')")
    a._conn.execute(
        "INSERT INTO channel_members (channel_id, agent_id, agent_name,"
        " joined_at, role) VALUES ('chan-1','dev','dev',0,'member')")
    a._conn.commit()
    # These fixtures exercise the App dispatch lane: declare dev's App
    # seat (native platform registration), as the real App does.
    a.seat_register("dev", "dev-appinst", platform="ios")
    return a, b, path


class TestOutboxFailureRollsBack(unittest.TestCase):
    def test_outbox_insert_failure_rolls_back(self):
        a, b, path = _two_stores_with_grant()
        try:
            real = a._conn
            a._conn = _FaultConn(real, "INSERT OR IGNORE INTO app_seat_dispatches")
            with self.assertRaises(sqlite3.OperationalError):
                a.create_task_coordinated(
                    "coord", "proj-x", "g", "dev", "dev",
                    channel_id="chan-1", idempotency_key="k-fault")
            a._conn = real
            n = a._conn.execute(
                "SELECT COUNT(*) AS n FROM tasks").fetchone()["n"]
            self.assertEqual(n, 0, "task committed without its outbox row")
            task = a.create_task_coordinated(
                "coord", "proj-x", "g", "dev", "dev",
                channel_id="chan-1", idempotency_key="k-fault")
            self.assertIsNotNone(task["task_id"])
        finally:
            os.unlink(path)


class TestSubmitRevokeRace(unittest.TestCase):
    def test_revoke_waits_for_atomic_submit(self):
        a, b, path = _two_stores_with_grant()
        try:
            task = a.create_task_coordinated(
                "coord", "proj-x", "g", "dev", "dev", channel_id="chan-1")
            tid = task["task_id"]
            claim = a.claim_task(tid, "dev", "dev")
            version = claim["task"]["version"]
            entered, release = threading.Event(), threading.Event()
            real = a._conn
            a._conn = _PausingConn(real, "INSERT INTO task_events",
                                   entered, release)
            outcome = {}

            def run_submit():
                try:
                    outcome["res"] = a.submit_work(
                        tid, "dev", "dev", "done", branch="feat/x",
                        expected_version=version, attempt_id=None,
                        execution_generation=claim["execution_generation"],
                        execution_nonce=claim["execution_nonce"])
                except Exception as e:  # noqa: BLE001
                    outcome["error"] = e

            def run_revoke():
                try:
                    outcome["revoked"] = b.revoke_coordinator(
                        "coord", "proj-x")
                except Exception as e:  # noqa: BLE001
                    outcome["revoke_error"] = e

            ta = threading.Thread(target=run_submit)
            ta.start()
            self.assertTrue(entered.wait(timeout=15))
            tb = threading.Thread(target=run_revoke)
            tb.start()
            tb.join(timeout=2)
            self.assertTrue(
                tb.is_alive(),
                "revocation interleaved into the submit transaction")
            release.set()
            ta.join(timeout=15)
            tb.join(timeout=15)
            a._conn = real
            self.assertNotIn("error", outcome)
            self.assertEqual(outcome.get("revoked"), {"revoked": 1})
            self.assertNotEqual(a._row(tid)["state"], "claimed")
            self.assertFalse(a.creator_grant_active(a._row(tid)))
        finally:
            os.unlink(path)


class TestEventRevokeRace(unittest.TestCase):
    def test_revoke_waits_for_atomic_event_write(self):
        from v5_seats import SeatRegistry, SeatError
        a, b, path = _two_stores_with_grant()
        try:
            task = a.create_task_coordinated(
                "coord", "proj-x", "g", "dev", "dev", channel_id="chan-1")
            tid = task["task_id"]
            a._conn.execute(
                "UPDATE app_seat_dispatches SET status='sent'")
            a._conn.commit()
            reg = SeatRegistry(a)
            reg.acknowledge("dev", tid)
            entered, release = threading.Event(), threading.Event()
            real = a._conn
            a._conn = _PausingConn(real, "INSERT INTO app_seat_events",
                                   entered, release)
            outcome = {}

            def run_event():
                try:
                    outcome["res"] = reg.apply_task_event(
                        "dev", {"task_id": tid, "seq": 1,
                                "kind": "submitted",
                                "payload": {"summary": "x"}})
                except Exception as e:  # noqa: BLE001
                    outcome["error"] = e

            def run_revoke():
                try:
                    outcome["revoked"] = b.revoke_coordinator(
                        "coord", "proj-x")
                except Exception as e:  # noqa: BLE001
                    outcome["revoke_error"] = e

            ta = threading.Thread(target=run_event)
            ta.start()
            self.assertTrue(entered.wait(timeout=15))
            tb = threading.Thread(target=run_revoke)
            tb.start()
            tb.join(timeout=2)
            self.assertTrue(
                tb.is_alive(),
                "revocation interleaved into the event transaction")
            release.set()
            ta.join(timeout=15)
            tb.join(timeout=15)
            a._conn = real
            self.assertNotIn("error", outcome)
            self.assertEqual(outcome.get("revoked"), {"revoked": 1})
            self.assertEqual(a._row(tid)["state"], "submitted")
            with self.assertRaises(SeatError):
                reg.apply_task_event(
                    "dev", {"task_id": tid, "seq": 2, "kind": "progress",
                            "payload": {}})
        finally:
            os.unlink(path)


class TestStartTaskErrorYetCommit(unittest.TestCase):
    def test_successful_dispatch_returns_created_task(self):
        a, _b, path = _two_stores_with_grant()
        try:
            task = a.create_task_coordinated(
                "coord", "proj-x", "g", "dev", "dev",
                channel_id="chan-1", idempotency_key="ok-1")
            self.assertTrue(task["task_id"])
            self.assertEqual(a._conn.execute(
                "SELECT COUNT(*) AS n FROM tasks").fetchone()["n"], 1)
        finally:
            os.unlink(path)

    def test_invalid_parameters_do_not_create_task(self):
        a, _b, path = _two_stores_with_grant()
        try:
            with self.assertRaises(Exception):
                a.create_task_coordinated(
                    "coord", "proj-x", None, "dev", "dev",
                    channel_id="chan-1", idempotency_key="bad-1")
            self.assertEqual(a._conn.execute(
                "SELECT COUNT(*) AS n FROM tasks").fetchone()["n"], 0)
        finally:
            os.unlink(path)

    def test_creation_error_does_not_leave_task_or_break_retry(self):
        a, _b, path = _two_stores_with_grant()
        try:
            real = a._conn
            a._conn = _FaultConn(real, "INTO app_seat_dispatches")
            with self.assertRaises(sqlite3.OperationalError):
                a.create_task_coordinated(
                    "coord", "proj-x", "g", "dev", "dev",
                    channel_id="chan-1", idempotency_key="retry-1")
            a._conn = real
            self.assertEqual(real.execute(
                "SELECT COUNT(*) AS n FROM tasks").fetchone()["n"], 0)
            task = a.create_task_coordinated(
                "coord", "proj-x", "g", "dev", "dev",
                channel_id="chan-1", idempotency_key="retry-1")
            self.assertTrue(task["task_id"])
        finally:
            os.unlink(path)


if __name__ == "__main__":
    unittest.main()
