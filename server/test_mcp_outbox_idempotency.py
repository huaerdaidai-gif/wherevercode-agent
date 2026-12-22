"""P0-2: transactional outbox + idempotency keys on write interfaces.

Covers the gaps fixed by the P0-2 audit
(docs/MCP_WRITE_OUTBOX_AUDIT.md):

- G1: the wake outbox row is written in the SAME transaction as the
  state change (task creation / message post), so a crash or a failed
  delivery still leaves a row the pump can retry. The pump reaps
  failed rows and stale pending rows, and the resident pump driver
  reaps the outbox every round when one is attached.
- G2: agent_channel_post accepts idempotency_key; a duplicate key
  with the same content returns the original message, a different
  content is a 409 idempotency_conflict.
- G3: github_open_pr accepts idempotency_key with the same contract,
  plus a 422 "already exists" fallback that returns the existing PR.
- G4: memory_write_handoff / memory_write_note accept
  idempotency_key with the same contract.
- start_task idempotency (F3, pre-existing) is pinned here too:
  a duplicate key returns the same task, never a second one.

Round 2 (ChatGPT review of round 1) tightened two points:
- G1: an outbox recording failure rolls the state transaction
  back; there is no post-commit backfill.
- G3: the PR idempotency record binds the body hash too.

Round 3 (ChatGPT review of round 2) tightened two more:
- G3: the key is claimed by an atomic reservation (pending/done
  row under the DB unique constraint) before the GitHub POST, so
  two concurrent same-key requests cannot both pass the check;
  the 422 fallback verifies the existing PR's body too; the final
  row is re-read and verified before anything is returned.
- G1: post_message inside an outer transaction rolls its half
  state back to a savepoint on outbox failure, so an outer commit
  cannot resurrect a message without its wake row.

The GitHub HTTP layer is patched, so no real network or token is
involved. The wake engine is a fake; registration is the engine's
own fact.
"""

import hashlib
import os
import sqlite3
import sys
import tempfile
import threading
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import platform  # noqa: E402
from platform import (  # noqa: E402
    Store, PlatformError, _github_dispatch, _now,
)
from awm.webhook_wake_outbox import WebhookWakeOutbox  # noqa: E402
from wake.pump_driver import WakePumpDriver  # noqa: E402

CHANNEL = "chan-1"
PROJECT = "proj"


class FakeEngine:
    """Stand-in for the pinned wake engine."""

    def __init__(self, registered=(), fail_next=0):
        self._registered = set(registered)
        self.fail_next = fail_next
        self.task_calls = []
        self.mention_calls = []

    def is_registered(self, agent_id):
        return agent_id in self._registered

    def ingest_task(self, *, task):
        self.task_calls.append(task)
        if self.fail_next > 0:
            self.fail_next -= 1
            raise TimeoutError("wake engine transport timed out")
        return {"accepted": True,
                "event_id": "ev-task-" + task["task_id"],
                "duplicate": False}

    def ingest_structured_mention(self, *, message_id, channel_id,
                                  sender_id, target_agent_id, mentions):
        self.mention_calls.append(
            (message_id, channel_id, sender_id, target_agent_id, mentions))
        if self.fail_next > 0:
            self.fail_next -= 1
            raise TimeoutError("wake engine transport timed out")
        return {"accepted": True, "event_id": "ev-" + message_id,
                "target_agent_id": target_agent_id, "duplicate": False}


class FakePumpEngine:
    """Minimal engine for the pump driver: no queued events."""

    def pump(self, now=None):
        return []

    def sweep(self, now=None):
        return {"unknown": [], "released": []}

    def note_driver_heartbeat(self, now=None):
        return None

    def pump_status(self, now=None):
        return {"accepting": True,
                "oldest_queued_event_id": None,
                "oldest_queued_age_seconds": None}


class OutboxIdempotencyTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = Store(os.path.join(self.tmp.name, "v5.db"))
        self.engine = FakeEngine(registered=("manus",))
        self.outbox = WebhookWakeOutbox(self.store, self.engine)
        self.store.attach_wake_outbox(self.outbox)
        # GitHub write tools fail closed without these (same env the
        # existing github tests set).
        self._env_patch = mock.patch.dict(
            os.environ, {"V5_GITHUB_TOKEN": "fake-token-for-tests",
                         "V5_GITHUB_WRITES_ENABLED": "1",
                         "V5_GITHUB_REPOS": "huaerdaidai-gif/wherevercode-v5-platform"})
        self._env_patch.start()
        self.addCleanup(self._env_patch.stop)
        self._seed_agent("owner", ["owner"])
        self._seed_agent("manus", ["agent"])
        self._seed_agent("appseat", ["agent"])
        self.store._conn.execute(
            "INSERT INTO channels (id, name, created_at, join_policy)"
            " VALUES (?,?,0,'open')", (CHANNEL, "c"))
        for agent_id in ("owner", "manus", "appseat"):
            self.store._conn.execute(
                "INSERT INTO channel_members (channel_id, agent_id,"
                " agent_name, joined_at, role) VALUES (?,?,?,0,'member')",
                (CHANNEL, agent_id, agent_id))
        self.store._conn.commit()

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()

    def _seed_agent(self, agent_id, scopes):
        self.store._conn.execute(
            "INSERT INTO agents (id, name, scopes, enabled, token_hash,"
            " created_at) VALUES (?,?,?,?,?,0)",
            (agent_id, agent_id, ",".join(scopes), 1, "hash-" + agent_id))

    def _wake_rows(self, status=None):
        sql = "SELECT * FROM webhook_wake_dispatches WHERE 1=1"
        params = []
        if status is not None:
            sql += " AND status=?"
            params.append(status)
        return [dict(row) for row in
                self.store._conn.execute(sql, params).fetchall()]

    def _task_count(self):
        return self.store._conn.execute(
            "SELECT COUNT(*) FROM tasks").fetchone()[0]

    def _message_count(self):
        return self.store._conn.execute(
            "SELECT COUNT(*) FROM messages").fetchone()[0]

    def _memory_count(self, scope_type):
        return self.store._conn.execute(
            "SELECT COUNT(*) FROM memory_entries WHERE scope_type=?",
            (scope_type,)).fetchone()[0]

    def _start_task(self, goal="do the dispatched work", key=None):
        return self.store.create_task(
            PROJECT, goal, "manus", "manus",
            channel_id=CHANNEL, created_by="owner",
            idempotency_key=key)

    # -- start_task (F3, pinned) ---------------------------------------

    def test_duplicate_start_task_same_key_returns_same_task(self):
        first = self._start_task(key="dup-task-1")
        second = self._start_task(key="dup-task-1")
        self.assertEqual(first["task_id"], second["task_id"])
        self.assertEqual(self._task_count(), 1)

    def test_start_task_same_key_different_goal_conflicts(self):
        self._start_task(goal="first goal", key="dup-task-2")
        with self.assertRaises(PlatformError) as ctx:
            self._start_task(goal="different goal", key="dup-task-2")
        self.assertEqual(ctx.exception.code, "idempotency_conflict")
        self.assertEqual(self._task_count(), 1)

    def test_start_task_without_key_still_creates_each_time(self):
        first = self._start_task(goal="no key one")
        second = self._start_task(goal="no key two")
        self.assertNotEqual(first["task_id"], second["task_id"])
        self.assertEqual(self._task_count(), 2)

    # -- agent_channel_post (G2) ----------------------------------------

    def _post(self, text="hello", key=None, mentions=None):
        return self.store.post_message(
            "owner", "owner", CHANNEL, text,
            mentions=mentions, idempotency_key=key)

    def test_duplicate_channel_post_same_key_returns_same_message(self):
        first = self._post(text="hello world", key="dup-msg-1")
        second = self._post(text="hello world", key="dup-msg-1")
        self.assertEqual(first["id"], second["id"])
        self.assertEqual(self._message_count(), 1)

    def test_channel_post_same_key_different_text_conflicts(self):
        self._post(text="first text", key="dup-msg-2")
        with self.assertRaises(PlatformError) as ctx:
            self._post(text="different text", key="dup-msg-2")
        self.assertEqual(ctx.exception.code, "idempotency_conflict")
        self.assertEqual(self._message_count(), 1)

    def test_channel_post_without_key_still_creates_each_time(self):
        first = self._post(text="no key")
        second = self._post(text="no key")
        self.assertNotEqual(first["id"], second["id"])
        self.assertEqual(self._message_count(), 2)

    def test_channel_post_key_is_scoped_to_caller(self):
        # The same key used by a different seat is a different key:
        # it must not alias the other seat's message.
        first = self._post(text="owner text", key="shared-key")
        second = self.store.post_message(
            "manus", "manus", CHANNEL, "manus text",
            idempotency_key="shared-key")
        self.assertNotEqual(first["id"], second["id"])
        self.assertEqual(self._message_count(), 2)

    # -- memory writes (G4) ---------------------------------------------

    def _write_handoff(self, task_id, done="did the work",
                       remaining="nothing left", key=None):
        return self.store.memory_write_handoff(
            "manus", "manus", ["agent"], task_id=task_id,
            done=done, remaining=remaining, idempotency_key=key)

    def test_duplicate_memory_handoff_same_key_returns_same_entry(self):
        task = self._start_task()
        first = self._write_handoff(task["task_id"], key="dup-mem-1")
        second = self._write_handoff(task["task_id"], key="dup-mem-1")
        self.assertEqual(first["entry"]["memory_id"],
                         second["entry"]["memory_id"])
        self.assertEqual(self._memory_count("task_handoff"), 1)

    def test_memory_handoff_same_key_different_content_conflicts(self):
        task = self._start_task()
        self._write_handoff(task["task_id"], done="first", key="dup-mem-2")
        with self.assertRaises(PlatformError) as ctx:
            self._write_handoff(task["task_id"], done="different",
                                key="dup-mem-2")
        self.assertEqual(ctx.exception.code, "idempotency_conflict")
        self.assertEqual(self._memory_count("task_handoff"), 1)

    def test_duplicate_memory_note_same_key_returns_same_entry(self):
        # A task in the project is what lets the seat write notes here.
        self._start_task()
        first = self.store.memory_write_note(
            "manus", "manus", ["agent"], project_id=PROJECT,
            title="note", content="body", idempotency_key="dup-note-1")
        second = self.store.memory_write_note(
            "manus", "manus", ["agent"], project_id=PROJECT,
            title="note", content="body", idempotency_key="dup-note-1")
        self.assertEqual(first["entry"]["memory_id"],
                         second["entry"]["memory_id"])
        self.assertEqual(self._memory_count("seat_note"), 1)

    def test_memory_note_same_key_different_content_conflicts(self):
        self._start_task()
        self.store.memory_write_note(
            "manus", "manus", ["agent"], project_id=PROJECT,
            title="note", content="first", idempotency_key="dup-note-2")
        with self.assertRaises(PlatformError) as ctx:
            self.store.memory_write_note(
                "manus", "manus", ["agent"], project_id=PROJECT,
                title="note", content="different",
                idempotency_key="dup-note-2")
        self.assertEqual(ctx.exception.code, "idempotency_conflict")
        self.assertEqual(self._memory_count("seat_note"), 1)

    # -- transactional outbox (G1) ---------------------------------------

    def test_outbox_row_written_atomically_with_task(self):
        # The delivery fails (engine transport down), but the task and
        # its outbox row must both exist: the row commits with the
        # state change, so the pump can retry it later.
        self.engine.fail_next = 1
        task = self._start_task()
        self.assertEqual(self._task_count(), 1)
        rows = self._wake_rows(status="failed")
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["target_agent_id"], "manus")
        self.assertEqual(rows[0]["ref_id"], task["task_id"])

    def test_outbox_row_written_atomically_with_message(self):
        self.engine.fail_next = 1
        msg = self._post(text="wake @manus", mentions=["manus"])
        self.assertEqual(self._message_count(), 1)
        rows = self._wake_rows(status="failed")
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["target_agent_id"], "manus")
        self.assertEqual(rows[0]["ref_id"], msg["id"])

    def test_outbox_failure_rolls_back_task(self):
        # P0-2 r2: a failed outbox write rolls the whole create
        # back. The task must not commit without its wake row, and
        # no post-commit backfill may resurrect the wake.
        with mock.patch.object(
                self.outbox, "record_pending_for_task",
                side_effect=sqlite3.OperationalError("disk I/O error")):
            with self.assertRaises(sqlite3.OperationalError):
                self._start_task()
        self.assertEqual(self._task_count(), 0)
        self.assertEqual(len(self._wake_rows()), 0)

    def test_outbox_failure_rolls_back_message(self):
        # P0-2 r2: a failed outbox write rolls the whole post back.
        with mock.patch.object(
                self.outbox, "record_pending_for_message",
                side_effect=sqlite3.OperationalError("disk I/O error")):
            with self.assertRaises(sqlite3.OperationalError):
                self._post(text="wake @manus", mentions=["manus"])
        self.assertEqual(self._message_count(), 0)
        self.assertEqual(len(self._wake_rows()), 0)

    def test_outbox_failure_rolls_back_message_nested(self):
        # P0-2 r3: post_message inside an outer transaction, outbox
        # record fails, the outer layer catches and commits anyway.
        # The savepoint must have rolled the message back: no
        # half-posted message may survive the outer commit.
        self.store._begin_atomic()
        try:
            with mock.patch.object(
                    self.outbox, "record_pending_for_message",
                    side_effect=sqlite3.OperationalError(
                        "disk I/O error")):
                with self.assertRaises(sqlite3.OperationalError):
                    self._post(text="wake @manus", mentions=["manus"])
        finally:
            self.store._end_atomic(ok=True)
        self.assertEqual(self._message_count(), 0)
        self.assertEqual(len(self._wake_rows()), 0)

    def test_nested_post_message_success_still_commits(self):
        # The savepoint must not break the happy path: a nested post
        # whose outbox record succeeds still lands when the outer
        # transaction commits.
        self.store._begin_atomic()
        try:
            msg = self._post(text="wake @manus", mentions=["manus"])
        finally:
            self.store._end_atomic(ok=True)
        self.assertEqual(self._message_count(), 1)
        self.assertEqual(msg["text"], "wake @manus")
        self.assertEqual(len(self._wake_rows()), 1)

    def _assert_no_leaked_savepoint(self):
        # A leaked pm_post savepoint would still answer to RELEASE;
        # a clean stack raises "no such savepoint". The failed
        # RELEASE is only a failed statement: the outer transaction
        # stays usable, which the callers below prove by posting
        # again and committing.
        with self.assertRaises(sqlite3.OperationalError):
            self.store._conn.execute("RELEASE pm_post")

    def test_nested_replay_same_key_releases_savepoint(self):
        # P0-2 r4 (G1): nested replay of the same idempotency key
        # returns the original message and must RELEASE pm_post, so
        # the outer transaction can still commit normally.
        self.store._begin_atomic()
        try:
            first = self._post(text="replay me", key="r4-replay-1")
            replay = self._post(text="replay me", key="r4-replay-1")
            self.assertEqual(replay["id"], first["id"])
            self._assert_no_leaked_savepoint()
            after = self._post(text="after replay", key="r4-replay-2")
            self.assertNotEqual(after["id"], first["id"])
        finally:
            self.store._end_atomic(ok=True)
        self.assertEqual(self._message_count(), 2)

    def test_nested_idempotency_conflict_releases_savepoint(self):
        # P0-2 r4 (G1): a nested idempotency conflict rolls back TO
        # pm_post and releases it. The outer layer catches the 409
        # and can still commit; the earlier post inside the same
        # outer transaction must survive (no full rollback).
        self.store._begin_atomic()
        try:
            first = self._post(text="first", key="r4-conflict-1")
            with self.assertRaises(PlatformError) as ctx:
                self._post(text="different", key="r4-conflict-1")
            self.assertEqual(ctx.exception.code, "idempotency_conflict")
            self._assert_no_leaked_savepoint()
            after = self._post(text="after conflict", key="r4-conflict-2")
            self.assertNotEqual(after["id"], first["id"])
        finally:
            self.store._end_atomic(ok=True)
        self.assertEqual(self._message_count(), 2)

    def test_nested_claim_failure_releases_savepoint(self):
        # P0-2 r4 (G1): a nested claim validation failure rolls back
        # TO pm_post and releases it. The outer layer catches it and
        # can still commit; earlier work in the same outer
        # transaction must survive.
        target = self._post(text="please reply")
        claim = self.store.claim_message("manus", CHANNEL, target["id"],
                                         origin=True)
        self.assertEqual(claim["state"], "claimed")
        self.store._begin_atomic()
        try:
            before = self._post(text="before claim failure")
            with self.assertRaises(PlatformError) as ctx:
                self.store.post_message(
                    "manus", "manus", CHANNEL, "stale reply",
                    claim_message_id=target["id"],
                    claim_version=claim["claim_version"] + 100)
            self.assertEqual(ctx.exception.code, "claim_stale")
            self._assert_no_leaked_savepoint()
            after = self._post(text="after claim failure")
            self.assertNotEqual(after["id"], before["id"])
        finally:
            self.store._end_atomic(ok=True)
        # target + before + after; the failed claim post left nothing.
        self.assertEqual(self._message_count(), 3)
        row = self.store._conn.execute(
            "SELECT state FROM message_claims WHERE channel_id=?"
            " AND message_id=? AND seat_id=?",
            (CHANNEL, target["id"], "manus")).fetchone()
        self.assertEqual(row["state"], "claimed")

    def test_nested_savepoint_paths_do_not_pollute_boundaries(self):
        # P0-2 r4 (G1): all three leak paths in one outer
        # transaction — replay, idempotency conflict, claim failure —
        # then one successful post. Repeated calls must not
        # accumulate savepoints, and the outer commit must land
        # exactly the successful posts.
        target = self._post(text="please reply")
        claim = self.store.claim_message("manus", CHANNEL, target["id"],
                                         origin=True)
        self.store._begin_atomic()
        try:
            first = self._post(text="path replay", key="r4-mixed-1")
            replay = self._post(text="path replay", key="r4-mixed-1")
            self.assertEqual(replay["id"], first["id"])
            self._assert_no_leaked_savepoint()
            with self.assertRaises(PlatformError):
                self._post(text="path conflict", key="r4-mixed-1")
            self._assert_no_leaked_savepoint()
            with self.assertRaises(PlatformError):
                self.store.post_message(
                    "manus", "manus", CHANNEL, "stale reply",
                    claim_message_id=target["id"],
                    claim_version=claim["claim_version"] + 100)
            self._assert_no_leaked_savepoint()
            last = self._post(text="clean after all paths")
            self.assertNotEqual(last["id"], first["id"])
        finally:
            self.store._end_atomic(ok=True)
        # target + first + last; replay/conflict/claim left nothing.
        self.assertEqual(self._message_count(), 3)
        # A standalone post after the outer commit still works: the
        # savepoint stack is clean.
        standalone = self._post(text="standalone after")
        self.assertEqual(self._message_count(), 4)
        self.assertNotEqual(standalone["id"], last["id"])

    def test_pump_reaps_failed_rows(self):
        self.engine.fail_next = 1
        task = self._start_task()
        self.assertEqual(len(self._wake_rows(status="failed")), 1)
        self.engine.fail_next = 0
        reports = self.outbox.reap_wake_outbox()
        self.assertEqual(len(reports), 1)
        self.assertEqual(reports[0]["state"], "dispatched")
        rows = self._wake_rows(status="dispatched")
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["ref_id"], task["task_id"])

    def test_pump_reaps_stale_pending_rows(self):
        # A pending row older than the stale threshold belongs to a
        # deliverer that died between commit and status update.
        task = self._start_task()
        self.assertEqual(len(self._wake_rows(status="dispatched")), 1)
        old = float(self.store._conn.execute(
            "SELECT created_at FROM webhook_wake_dispatches").fetchone()[0])
        self.store._conn.execute(
            "UPDATE webhook_wake_dispatches SET status='pending',"
            " created_at=? WHERE ref_id=?", (old - 120, task["task_id"]))
        self.store._conn.commit()
        reports = self.outbox.reap_wake_outbox()
        self.assertEqual(len(reports), 1)
        self.assertEqual(reports[0]["state"], "dispatched")
        self.assertEqual(len(self._wake_rows(status="dispatched")), 1)

    def test_pump_driver_reaps_outbox_each_round(self):
        self.engine.fail_next = 1
        self._start_task()
        self.assertEqual(len(self._wake_rows(status="failed")), 1)
        self.engine.fail_next = 0
        driver = WakePumpDriver(FakePumpEngine(), interval=60)
        driver.outbox = self.outbox
        result = driver.run_round(now=1000.0)
        self.assertIn("reaped", result)
        self.assertEqual(len(result["reaped"]), 1)
        self.assertEqual(result["reaped"][0]["state"], "dispatched")
        self.assertEqual(len(self._wake_rows(status="dispatched")), 1)

    def test_pump_driver_without_outbox_still_runs(self):
        driver = WakePumpDriver(FakePumpEngine(), interval=60)
        result = driver.run_round(now=1000.0)
        self.assertEqual(result["pumped"], [])
        self.assertEqual(result["reaped"], [])

    # -- github_open_pr (G3) --------------------------------------------

    def _fake_github_http(self, calls, pr_number=42):
        """Patch _github_http: POST creates a PR, GET lists it."""
        created = {}

        def fake(method, path, credential, payload=None):
            calls.append((method, path))
            if method == "POST" and path.endswith("/pulls"):
                created["number"] = pr_number
                created["title"] = payload["title"]
                created["head"] = payload["head"]
                created["base"] = payload["base"]
                return ({"number": pr_number,
                         "html_url": "https://github.com/x/y/pull/42",
                         "state": "open"}, {})
            if method == "GET" and "/pulls" in path:
                if created:
                    return ([{"number": created["number"],
                             "title": created["title"],
                             "state": "open", "draft": False,
                             "user": {"login": "someone"},
                             "head": {"ref": created["head"],
                                      "sha": "abc1234"},
                             "base": {"ref": created["base"]},
                             "created_at": "2026-12-07T00:00:00Z",
                             "updated_at": "2026-12-07T00:00:00Z",
                             "html_url":
                                 "https://github.com/x/y/pull/42"}], {})
                return ([], {})
            raise AssertionError("unexpected github call: %s %s"
                                 % (method, path))

        return fake

    def _open_pr(self, key=None, title="Add thing", head="feat/x",
                 body="b"):
        return _github_dispatch(
            "manus", "github_open_pr",
            {"repo": "huaerdaidai-gif/wherevercode-v5-platform",
             "head": head, "base": "main", "title": title, "body": body,
             "idempotency_key": key} if key is not None else
            {"repo": "huaerdaidai-gif/wherevercode-v5-platform",
             "head": head, "base": "main", "title": title, "body": body},
            store=self.store)

    def test_duplicate_github_open_pr_same_key_returns_same_pr(self):
        calls = []
        with mock.patch.object(
                platform, "_github_http",
                self._fake_github_http(calls)):
            first = self._open_pr(key="dup-pr-1")
            second = self._open_pr(key="dup-pr-1")
        self.assertEqual(first["number"], 42)
        self.assertEqual(second["number"], 42)
        self.assertTrue(second.get("duplicate"))
        posts = [c for c in calls if c[0] == "POST"]
        self.assertEqual(len(posts), 1)

    def test_github_open_pr_same_key_different_title_conflicts(self):
        calls = []
        with mock.patch.object(
                platform, "_github_http",
                self._fake_github_http(calls)):
            self._open_pr(key="dup-pr-2", title="first title")
            with self.assertRaises(PlatformError) as ctx:
                self._open_pr(key="dup-pr-2", title="different title")
        self.assertEqual(ctx.exception.code, "idempotency_conflict")
        posts = [c for c in calls if c[0] == "POST"]
        self.assertEqual(len(posts), 1)

    def test_github_open_pr_same_key_different_body_conflicts(self):
        # P0-2 r2: same key + same title/head/base but a different
        # body is a 409, never a silent return of the old PR.
        calls = []
        with mock.patch.object(
                platform, "_github_http",
                self._fake_github_http(calls)):
            first = _github_dispatch(
                "manus", "github_open_pr",
                {"repo": "huaerdaidai-gif/wherevercode-v5-platform",
                 "head": "feat/x", "base": "main", "title": "Add thing",
                 "body": "first body", "idempotency_key": "dup-pr-body"},
                store=self.store)
            self.assertEqual(first["number"], 42)
            with self.assertRaises(PlatformError) as ctx:
                _github_dispatch(
                    "manus", "github_open_pr",
                    {"repo": "huaerdaidai-gif/wherevercode-v5-platform",
                     "head": "feat/x", "base": "main",
                     "title": "Add thing", "body": "changed body",
                     "idempotency_key": "dup-pr-body"},
                    store=self.store)
        self.assertEqual(ctx.exception.code, "idempotency_conflict")
        posts = [c for c in calls if c[0] == "POST"]
        self.assertEqual(len(posts), 1)

    def test_github_open_pr_422_falls_back_to_existing_pr(self):
        # First attempt: the POST 422s (the PR was created by a
        # concurrent attempt whose key row never landed). The
        # fallback lists the open PR, verifies its body, and
        # returns it.
        calls = []
        created_pr = {"number": 42, "title": "Add thing",
                      "state": "open", "draft": False,
                      "user": {"login": "someone"},
                      "head": {"ref": "feat/x", "sha": "abc1234"},
                      "base": {"ref": "main"},
                      "created_at": "2026-12-07T00:00:00Z",
                      "updated_at": "2026-12-07T00:00:00Z",
                      "html_url": "https://github.com/x/y/pull/42",
                      "body": "b"}

        def fake_422_then_list(method, path, credential, payload=None):
            calls.append((method, path))
            if method == "POST":
                err = PlatformError(
                    "GitHub API 返回 422：A pull request already exists"
                    " for huaerdaidai-gif:feat/x.",
                    502, "github_api_error")
                err.upstream_status = 422
                raise err
            if method == "GET":
                if path.rstrip("/").endswith("/pulls/42"):
                    # Single-PR fetch for the body check (r3).
                    return (dict(created_pr), {})
                return ([created_pr], {})
            raise AssertionError("unexpected github call: %s %s"
                                 % (method, path))

        with mock.patch.object(platform, "_github_http",
                               fake_422_then_list):
            first = self._open_pr(key="dup-pr-3")
            self.assertEqual(first["number"], 42)
            # The key row was stored by the fallback, so the second
            # call returns the stored PR without any HTTP call.
            calls.clear()
            second = self._open_pr(key="dup-pr-3")
            self.assertEqual(second["number"], 42)
            self.assertEqual(calls, [])

    def test_github_open_pr_422_different_body_conflicts(self):
        # P0-2 r3: the 422 fallback must verify the body too. The
        # existing PR has a different body from ours: 409, and our
        # pending reservation is released (no row left behind).
        calls = []
        created_pr = {"number": 42, "title": "Add thing",
                      "state": "open", "draft": False,
                      "user": {"login": "someone"},
                      "head": {"ref": "feat/x", "sha": "abc1234"},
                      "base": {"ref": "main"},
                      "created_at": "2026-12-07T00:00:00Z",
                      "updated_at": "2026-12-07T00:00:00Z",
                      "html_url": "https://github.com/x/y/pull/42",
                      "body": "someone else's body"}

        def fake_422_then_list(method, path, credential, payload=None):
            calls.append((method, path))
            if method == "POST":
                err = PlatformError(
                    "GitHub API 返回 422：A pull request already exists"
                    " for huaerdaidai-gif:feat/x.",
                    502, "github_api_error")
                err.upstream_status = 422
                raise err
            if method == "GET":
                if path.rstrip("/").endswith("/pulls/42"):
                    return (dict(created_pr), {})
                return ([created_pr], {})
            raise AssertionError("unexpected github call: %s %s"
                                 % (method, path))

        with mock.patch.object(platform, "_github_http",
                               fake_422_then_list):
            with self.assertRaises(PlatformError) as ctx:
                self._open_pr(key="dup-pr-4")
        self.assertEqual(ctx.exception.code, "idempotency_conflict")
        rows = self.store._conn.execute(
            "SELECT COUNT(*) FROM github_pr_idempotency"
            " WHERE agent_id='manus' AND idempotency_key='dup-pr-4'"
            ).fetchone()[0]
        self.assertEqual(rows, 0)

    def test_concurrent_same_key_different_body_one_gets_409(self):
        # P0-2 r3: two concurrent requests, same key, different
        # bodies. The DB reservation decides the winner; the loser
        # gets 409 and never posts. Exactly one body is accepted.
        calls = []
        results = {}

        def run(name, body):
            try:
                results[name] = ("ok", self._open_pr(
                    key="conc-pr-diff", body=body))
            except PlatformError as exc:
                results[name] = ("error", exc.code)

        with mock.patch.object(
                platform, "_github_http",
                self._fake_github_http(calls)):
            threads = [
                threading.Thread(target=run,
                                 args=("a", "first body")),
                threading.Thread(target=run,
                                 args=("b", "changed body"))]
            for t in threads:
                t.start()
            for t in threads:
                t.join(timeout=60)
        oks = [v for v in results.values() if v[0] == "ok"]
        errs = [v for v in results.values() if v[0] == "error"]
        self.assertEqual(len(oks), 1)
        self.assertEqual(len(errs), 1)
        self.assertEqual(errs[0][1], "idempotency_conflict")
        self.assertEqual(oks[0][1]["number"], 42)
        posts = [c for c in calls if c[0] == "POST"]
        self.assertEqual(len(posts), 1)
        rows = self.store._conn.execute(
            "SELECT body_hash, state FROM github_pr_idempotency"
            " WHERE agent_id='manus' AND idempotency_key='conc-pr-diff'"
            ).fetchall()
        self.assertEqual(len(rows), 1)
        self.assertEqual(rows[0]["state"], "done")
        expected = {
            hashlib.sha256(b"first body").hexdigest(),
            hashlib.sha256(b"changed body").hexdigest()}
        self.assertIn(rows[0]["body_hash"], expected)

    def test_concurrent_same_key_same_body_single_post(self):
        # P0-2 r3: two concurrent requests, same key AND same body.
        # The loser waits for the winner's pending row and returns
        # the same PR; only one POST happens.
        calls = []
        results = {}

        def run(name):
            try:
                results[name] = ("ok", self._open_pr(
                    key="conc-pr-same", body="same body"))
            except PlatformError as exc:
                results[name] = ("error", exc.code)

        with mock.patch.object(
                platform, "_github_http",
                self._fake_github_http(calls)):
            threads = [threading.Thread(target=run, args=("a",)),
                       threading.Thread(target=run, args=("b",))]
            for t in threads:
                t.start()
            for t in threads:
                t.join(timeout=60)
        oks = [v for v in results.values() if v[0] == "ok"]
        self.assertEqual(len(oks), 2)
        self.assertEqual(sorted(v[1]["number"] for v in oks), [42, 42])
        self.assertEqual(
            len([v for v in oks if v[1].get("duplicate")]), 1)
        posts = [c for c in calls if c[0] == "POST"]
        self.assertEqual(len(posts), 1)

    def test_stale_pending_pr_reservation_reclaimed(self):
        # P0-2 r3: a pending row older than the stale threshold
        # belongs to a POST that died; a waiter with matching
        # content reclaims it and proceeds instead of waiting
        # forever.
        calls = []
        body_hash = hashlib.sha256(b"b").hexdigest()
        self.store._conn.execute(
            "INSERT INTO github_pr_idempotency"
            " (agent_id, idempotency_key, repo, head, base, title,"
            " body_hash, pr_number, url, state, created_at)"
            " VALUES ('manus','stale-pr-1',"
            " 'huaerdaidai-gif/wherevercode-v5-platform','feat/x',"
            " 'main','Add thing',?,0,'','pending',?)",
            (body_hash, _now() - 700))
        self.store._conn.commit()
        with mock.patch.object(
                platform, "_github_http",
                self._fake_github_http(calls)):
            result = self._open_pr(key="stale-pr-1")
        self.assertEqual(result["number"], 42)
        self.assertEqual(len([c for c in calls if c[0] == "POST"]), 1)
        row = self.store._conn.execute(
            "SELECT state, pr_number FROM github_pr_idempotency"
            " WHERE agent_id='manus' AND idempotency_key='stale-pr-1'"
            ).fetchone()
        self.assertEqual(row["state"], "done")
        self.assertEqual(row["pr_number"], 42)

    def test_stale_pending_pr_different_body_conflicts(self):
        # P0-2 r3: a stale pending row bound to different content is
        # NOT reclaimed: the key already belongs to that content.
        calls = []
        body_hash = hashlib.sha256(b"other body").hexdigest()
        self.store._conn.execute(
            "INSERT INTO github_pr_idempotency"
            " (agent_id, idempotency_key, repo, head, base, title,"
            " body_hash, pr_number, url, state, created_at)"
            " VALUES ('manus','stale-pr-2',"
            " 'huaerdaidai-gif/wherevercode-v5-platform','feat/x',"
            " 'main','Add thing',?,0,'','pending',?)",
            (body_hash, _now() - 700))
        self.store._conn.commit()
        with mock.patch.object(
                platform, "_github_http",
                self._fake_github_http(calls)):
            with self.assertRaises(PlatformError) as ctx:
                self._open_pr(key="stale-pr-2")
        self.assertEqual(ctx.exception.code, "idempotency_conflict")
        self.assertEqual(len([c for c in calls if c[0] == "POST"]), 0)

    def test_github_open_pr_without_store_ignores_key(self):
        # Direct _github_dispatch callers (older tests) pass no store:
        # the call behaves as before, key or not.
        calls = []
        with mock.patch.object(
                platform, "_github_http",
                self._fake_github_http(calls)):
            result = _github_dispatch(
                "manus", "github_open_pr",
                {"repo": "huaerdaidai-gif/wherevercode-v5-platform",
                 "head": "feat/x", "base": "main", "title": "Add thing",
                 "body": "b", "idempotency_key": "no-store-key"})
        self.assertEqual(result["number"], 42)
        self.assertEqual(len([c for c in calls if c[0] == "POST"]), 1)

    # -- schema wiring ----------------------------------------------------

    def test_schemas_advertise_idempotency_key(self):
        names = {}
        for defs in (platform.AGENT_TOOL_DEFS,
                     platform.OWNER_TOOL_DEFS,
                     platform.COORDINATOR_TOOL_DEFS):
            for tool in defs:
                names.setdefault(tool["name"], tool)
        for tool in ("agent_channel_post", "github_open_pr",
                     "memory_write_handoff", "memory_write_note"):
            self.assertIn(tool, names, tool)
            props = names[tool]["inputSchema"]["properties"]
            self.assertIn("idempotency_key", props, tool)
        # start_task already advertised it (F3).
        self.assertIn("idempotency_key",
                      names["start_task"]["inputSchema"]["properties"])


if __name__ == "__main__":
    unittest.main()
