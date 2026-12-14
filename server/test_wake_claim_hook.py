"""Claim hook: a claim resolves live wakes (wake root fix, 2026-12-08).

P2-1 evidence: Manus claimed, then its first session ended; the wake
engine, having no signed receipt, resent twice. Each resend created a
fresh session that bounced off the claim fence (rotation_silent_period)
and burned ~1 minute for nothing.

Fix: Store.claim_task calls the wake outbox after a fresh claim
commits, and the outbox resolves the live engine wakes for that
(task_id, agent_id). These tests pin the outbox pass-through and the
platform hook: the claim still lands when the outbox is missing or
failing, and the outbox is told exactly which task the seat claimed.
"""

import os
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from awm.webhook_wake_outbox import WebhookWakeOutbox  # noqa: E402
from platform import Store  # noqa: E402


class FakeEngine:
    def __init__(self):
        self.calls = []

    def resolve_claimed_task(self, task_id, target_agent_id, **kwargs):
        self.calls.append((task_id, target_agent_id, kwargs))
        return {"task_id": task_id, "target_agent_id": target_agent_id,
                "resolved": ["wev_test"]}


class FailingEngine:
    def resolve_claimed_task(self, task_id, target_agent_id, **kwargs):
        raise RuntimeError("engine down")


class FakeOutbox:
    """Mimics the real outbox drain: record_claim_resolution stores the
    intent; deliver_claim_resolutions resolves it via resolve_claimed_task
    and clears it (G2 intent-first, r3)."""

    def __init__(self):
        self.calls = []
        self.intents = []

    def record_claim_resolution(self, task_id, agent_id, claim_attempt=0):
        self.intents.append((task_id, agent_id))
        return True

    def deliver_claim_resolutions(self):
        drained = []
        for task_id, agent_id in self.intents:
            self.resolve_claimed_task(task_id, agent_id)
            drained.append((task_id, agent_id))
        self.intents = []
        return {"drained": drained, "failed": []}

    def resolve_claimed_task(self, task_id, agent_id):
        self.calls.append((task_id, agent_id))
        return {"resolved": ["wev_test"]}


class FailingOutbox:
    """Record succeeds (the intent is durably written) but the drain
    fails. Under r4 the claim must still succeed: the intent stays
    in v5.db for a later drain. Only a RECORD failure aborts the
    claim (see test_intent_write_failure_aborts_claim)."""

    def record_claim_resolution(self, task_id, agent_id, claim_attempt=0):
        return True

    def deliver_claim_resolutions(self):
        raise RuntimeError("outbox down")

    def resolve_claimed_task(self, task_id, agent_id):
        raise RuntimeError("outbox down")


class OutboxResolveTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = Store(os.path.join(self.tmp.name, "v5.db"))

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()

    def test_outbox_calls_engine(self):
        engine = FakeEngine()
        outbox = WebhookWakeOutbox(self.store, engine=engine)
        out = outbox.resolve_claimed_task("task-1", "manus")
        self.assertEqual([(t, a) for t, a, _k in engine.calls],
                         [("task-1", "manus")])
        self.assertEqual(out["resolved"], ["wev_test"])

    def test_outbox_without_engine_is_noop(self):
        outbox = WebhookWakeOutbox(self.store, engine=None)
        out = outbox.resolve_claimed_task("task-1", "manus")
        self.assertEqual(out["resolved"], [])


class ClaimHookTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = Store(os.path.join(self.tmp.name, "v5.db"))
        for agent_id in ("owner", "manus"):
            self.store._conn.execute(
                "INSERT INTO agents (id, name, scopes, enabled, token_hash,"
                " created_at) VALUES (?,?,?,?, ?,0)",
                (agent_id, agent_id, "agent", 1, "hash-" + agent_id))
        # The intent table is created by the real outbox's _SCHEMA; fake
        # outboxes in these tests don't run it, so create it here.
        # r5: the key is (task_id, agent_id, claim_attempt), one row
        # per actual claim.
        self.store._conn.execute(
            "CREATE TABLE IF NOT EXISTS wake_claim_resolutions ("
            "task_id TEXT NOT NULL, agent_id TEXT NOT NULL,"
            " claim_attempt INTEGER NOT NULL DEFAULT 0,"
            " created_at REAL NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,"
            " last_error TEXT,"
            " PRIMARY KEY (task_id, agent_id, claim_attempt))")
        self.store._conn.commit()

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()

    def _start(self):
        return self.store.create_task(
            "proj", "do the work", "manus", "manus", created_by="owner")

    def test_claim_resolves_wake_via_outbox(self):
        task = self._start()
        fake = FakeOutbox()
        self.store.wake_outbox = fake
        claimed = self.store.claim_task(
            task["task_id"], "manus", "manus", attempt_id="hook-c1")
        self.assertEqual(claimed["task"]["state"], "claimed")
        self.assertEqual(fake.calls, [(task["task_id"], "manus")])

    def test_claim_succeeds_when_outbox_fails(self):
        task = self._start()
        self.store.wake_outbox = FailingOutbox()
        claimed = self.store.claim_task(
            task["task_id"], "manus", "manus", attempt_id="hook-c2")
        self.assertEqual(claimed["task"]["state"], "claimed")

    def test_claim_succeeds_without_outbox(self):
        task = self._start()
        self.store.wake_outbox = None
        claimed = self.store.claim_task(
            task["task_id"], "manus", "manus", attempt_id="hook-c3")
        self.assertEqual(claimed["task"]["state"], "claimed")


class ClaimIntentTests(unittest.TestCase):
    """G2 intent-first (Claude review 2026-12-08): the resolve intent is
    recorded in v5.db in the SAME transaction as the claim, so a crash
    between claim commit and engine resolve cannot lose it. The outbox
    drains it into the engine; failures stay for the next drain."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = Store(os.path.join(self.tmp.name, "v5.db"))
        for agent_id in ("owner", "manus"):
            self.store._conn.execute(
                "INSERT INTO agents (id, name, scopes, enabled, token_hash,"
                " created_at) VALUES (?,?,?,?, ?,0)",
                (agent_id, agent_id, "agent", 1, "hash-" + agent_id))
        # The intent table is created by the real outbox's _SCHEMA; fake
        # outboxes in these tests don't run it, so create it here.
        # r5: the key is (task_id, agent_id, claim_attempt), one row
        # per actual claim.
        self.store._conn.execute(
            "CREATE TABLE IF NOT EXISTS wake_claim_resolutions ("
            "task_id TEXT NOT NULL, agent_id TEXT NOT NULL,"
            " claim_attempt INTEGER NOT NULL DEFAULT 0,"
            " created_at REAL NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,"
            " last_error TEXT,"
            " PRIMARY KEY (task_id, agent_id, claim_attempt))")
        self.store._conn.commit()

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()

    def _start(self):
        return self.store.create_task(
            "proj", "do the work", "manus", "manus", created_by="owner")

    def _intents(self):
        rows = self.store._conn.execute(
            "SELECT task_id, agent_id FROM wake_claim_resolutions").fetchall()
        return [(r[0], r[1]) for r in rows]

    def test_claim_records_intent_and_drain_clears_it(self):
        task = self._start()
        engine = FakeEngine()
        outbox = WebhookWakeOutbox(self.store, engine=engine)
        self.store.wake_outbox = outbox
        claimed = self.store.claim_task(
            task["task_id"], "manus", "manus", attempt_id="intent-c1")
        self.assertEqual(claimed["task"]["state"], "claimed")
        # The drain runs right after claim commit, so the intent is gone
        # and the engine was called exactly once.
        self.assertEqual(self._intents(), [])
        self.assertEqual([(t, a) for t, a, _k in engine.calls],
                         [(task["task_id"], "manus")])

    def test_failed_drain_keeps_intent_for_retry(self):
        task = self._start()
        outbox = WebhookWakeOutbox(self.store, engine=FailingEngine())
        self.store.wake_outbox = outbox
        claimed = self.store.claim_task(
            task["task_id"], "manus", "manus", attempt_id="intent-c2")
        self.assertEqual(claimed["task"]["state"], "claimed")
        # Engine down: the intent stays in v5.db for the next drain.
        self.assertEqual(self._intents(), [(task["task_id"], "manus")])
        # Swap in a working engine and drain again: it resolves and clears.
        engine = FakeEngine()
        outbox._engine = engine
        out = outbox.deliver_claim_resolutions()
        self.assertEqual(out["drained"], [(task["task_id"], "manus")])
        self.assertEqual(self._intents(), [])
        self.assertEqual([(t, a) for t, a, _k in engine.calls],
                         [(task["task_id"], "manus")])

    def test_orphan_intent_drains_without_new_claim(self):
        # Simulate a crash between claim commit and drain: the intent is
        # in v5.db but no drain ran. A later drain picks it up.
        outbox = WebhookWakeOutbox(self.store, engine=FakeEngine())
        self.assertTrue(outbox.record_claim_resolution("task-orphan", "manus", 1))
        self.store._conn.commit()
        self.assertEqual(self._intents(), [("task-orphan", "manus")])
        out = outbox.deliver_claim_resolutions()
        self.assertEqual(out["drained"], [("task-orphan", "manus")])
        self.assertEqual(self._intents(), [])

    def test_intent_write_failure_aborts_claim(self):
        # r4 blocker 1: the intent is a NECESSARY condition for the
        # claim. If the intent cannot be durably recorded, the claim
        # transaction must roll back, not commit silently.
        task = self._start()

        class FailingRecordOutbox:
            def record_claim_resolution(self, task_id, agent_id,
                                        claim_attempt=0):
                raise RuntimeError("intent table unavailable")

            def deliver_claim_resolutions(self):
                return {"drained": [], "failed": []}

        self.store.wake_outbox = FailingRecordOutbox()
        with self.assertRaises(RuntimeError):
            self.store.claim_task(
                task["task_id"], "manus", "manus", attempt_id="intent-c4")
        row = self.store._conn.execute(
            "SELECT state FROM tasks WHERE task_id=?",
            (task["task_id"],)).fetchone()
        self.assertEqual(row[0], "queued")
        self.assertEqual(self._intents(), [])

    def _intents_full(self):
        rows = self.store._conn.execute(
            "SELECT task_id, agent_id, claim_attempt"
            " FROM wake_claim_resolutions ORDER BY claim_attempt").fetchall()
        return [(r[0], r[1], r[2]) for r in rows]

    def test_platform_migrates_old_intent_table(self):
        # r6 P1 (ChatGPT review): an r3/r4 deployment already created
        # wake_claim_resolutions with the old (task_id, agent_id) key.
        # CREATE TABLE IF NOT EXISTS never alters it, so a fresh-DB
        # test passing does not prove the live DB is fixed. The outbox
        # must rebuild the old table in one transaction, preserving
        # every intent row and its claim_attempt.
        # Build a store whose intent table has the OLD key.
        import sqlite3 as _sqlite3
        old_path = os.path.join(self.tmp.name, "wherevercode-old.db")
        conn = _sqlite3.connect(old_path)
        conn.execute(
            "CREATE TABLE wake_claim_resolutions ("
            "task_id TEXT NOT NULL, agent_id TEXT NOT NULL,"
            " claim_attempt INTEGER NOT NULL DEFAULT 0,"
            " created_at REAL NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,"
            " last_error TEXT, PRIMARY KEY (task_id, agent_id))")
        conn.execute(
            "INSERT INTO wake_claim_resolutions"
            " (task_id, agent_id, claim_attempt, created_at, attempts,"
            " last_error) VALUES (?,?,?,?,?,?)",
            ("task-old", "manus", 2, 1700000000.0, 3, "engine down"))
        conn.execute(
            "INSERT INTO wake_claim_resolutions"
            " (task_id, agent_id, claim_attempt, created_at, attempts,"
            " last_error) VALUES (?,?,?,?,?,?)",
            ("task-old-2", "manus", 1, 1700000100.0, 0, None))
        conn.commit()
        conn.close()
        store = Store(old_path)
        try:
            # Creating the outbox runs _SCHEMA + the migration.
            outbox = WebhookWakeOutbox(store, engine=FakeEngine())
            pk = {c[1]: c[5] for c in store._conn.execute(
                "PRAGMA table_info(wake_claim_resolutions)").fetchall()}
            self.assertEqual(
                (pk.get("task_id"), pk.get("agent_id"),
                 pk.get("claim_attempt")), (1, 2, 3))
            rows = store._conn.execute(
                "SELECT task_id, agent_id, claim_attempt, created_at,"
                " attempts, last_error FROM wake_claim_resolutions"
                " ORDER BY task_id").fetchall()
            self.assertEqual(
                [(r[0], r[1], r[2], r[3], r[4], r[5]) for r in rows],
                [("task-old", "manus", 2, 1700000000.0, 3, "engine down"),
                 ("task-old-2", "manus", 1, 1700000100.0, 0, None)])
            # A second claim for the same task now writes its own row
            # instead of being swallowed by the old key.
            self.assertTrue(outbox.record_claim_resolution(
                "task-old", "manus", 3))
            store._conn.commit()
            attempts = sorted(
                r[0] for r in store._conn.execute(
                    "SELECT claim_attempt FROM wake_claim_resolutions"
                    " WHERE task_id='task-old'").fetchall())
            self.assertEqual(attempts, [2, 3])
        finally:
            store.close()

    def test_platform_migrates_old_table_without_claim_attempt(self):
        # r7 P2-1 (ChatGPT review): the r6 test only built an old table
        # WITH claim_attempt. A truly historical table may lack the
        # column entirely; the migration must fill 0 and keep the rest.
        import sqlite3 as _sqlite3
        old_path = os.path.join(self.tmp.name, "wherevercode-old-noattempt.db")
        conn = _sqlite3.connect(old_path)
        conn.execute(
            "CREATE TABLE wake_claim_resolutions ("
            "task_id TEXT NOT NULL, agent_id TEXT NOT NULL,"
            " created_at REAL NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,"
            " last_error TEXT, PRIMARY KEY (task_id, agent_id))")
        conn.execute(
            "INSERT INTO wake_claim_resolutions"
            " (task_id, agent_id, created_at, attempts, last_error)"
            " VALUES (?,?,?,?,?)",
            ("task-ancient", "manus", 1699999999.0, 2, "old failure"))
        conn.commit()
        conn.close()
        store = Store(old_path)
        try:
            WebhookWakeOutbox(store, engine=FakeEngine())
            pk = {c[1]: c[5] for c in store._conn.execute(
                "PRAGMA table_info(wake_claim_resolutions)").fetchall()}
            self.assertEqual(
                (pk.get("task_id"), pk.get("agent_id"),
                 pk.get("claim_attempt")), (1, 2, 3))
            rows = store._conn.execute(
                "SELECT task_id, agent_id, claim_attempt, created_at,"
                " attempts, last_error FROM wake_claim_resolutions"
                ).fetchall()
            self.assertEqual(
                [(r[0], r[1], r[2], r[3], r[4], r[5]) for r in rows],
                [("task-ancient", "manus", 0, 1699999999.0, 2,
                  "old failure")])
        finally:
            store.close()

    def test_platform_migration_refuses_abnormal_schemas(self):
        # r8 (ChatGPT r7 review): the reject branches existed but were
        # not locked by tests. Three abnormal shapes must refuse
        # startup with a specific schema error, not silently pass:
        # (a) old key missing a required field, (b) new key missing
        # one of the six required fields, (c) wrong PK order or extra
        # PK columns.
        import sqlite3 as _sqlite3
        cases = [
            ("old-key-missing-field",
             "CREATE TABLE wake_claim_resolutions ("
             "task_id TEXT NOT NULL, agent_id TEXT NOT NULL,"
             " claim_attempt INTEGER NOT NULL DEFAULT 0,"
             " created_at REAL NOT NULL, attempts INTEGER NOT NULL"
             " DEFAULT 0, PRIMARY KEY (task_id, agent_id))",
             "missing columns"),
            ("new-key-missing-field",
             "CREATE TABLE wake_claim_resolutions ("
             "task_id TEXT NOT NULL, agent_id TEXT NOT NULL,"
             " claim_attempt INTEGER NOT NULL DEFAULT 0,"
             " created_at REAL NOT NULL, last_error TEXT,"
             " PRIMARY KEY (task_id, agent_id, claim_attempt))",
             "incomplete columns"),
            ("wrong-pk-order",
             "CREATE TABLE wake_claim_resolutions ("
             "task_id TEXT NOT NULL, agent_id TEXT NOT NULL,"
             " claim_attempt INTEGER NOT NULL DEFAULT 0,"
             " created_at REAL NOT NULL, attempts INTEGER NOT NULL"
             " DEFAULT 0, last_error TEXT,"
             " PRIMARY KEY (agent_id, task_id))",
             "unexpected primary key"),
            ("extra-pk-column",
             "CREATE TABLE wake_claim_resolutions ("
             "task_id TEXT NOT NULL, agent_id TEXT NOT NULL,"
             " claim_attempt INTEGER NOT NULL DEFAULT 0,"
             " created_at REAL NOT NULL, attempts INTEGER NOT NULL"
             " DEFAULT 0, last_error TEXT,"
             " PRIMARY KEY (task_id, agent_id, claim_attempt,"
             " created_at))",
             "unexpected primary key"),
        ]
        for name, ddl, needle in cases:
            path = os.path.join(self.tmp.name, "wherevercode-abnormal-%s.db" % name)
            conn = _sqlite3.connect(path)
            conn.execute(ddl)
            conn.commit()
            conn.close()
            store = Store(path)
            try:
                with self.assertRaisesRegex(RuntimeError, needle):
                    WebhookWakeOutbox(store, engine=FakeEngine())
            finally:
                store.close()

    def test_constructor_never_commits_outer_transaction(self):
        # r9 (ChatGPT r8 review, P1-B): the constructor must never
        # change the caller's transaction ownership. Caller opens a
        # transaction, writes a probe row, constructs the outbox, then
        # rolls back; the connection must still be in a transaction
        # right after construction, and the probe row must be gone
        # after the caller's rollback.
        import sqlite3 as _sqlite3
        path = os.path.join(self.tmp.name, "wherevercode-outer-txn.db")
        conn = _sqlite3.connect(path)
        conn.execute("CREATE TABLE outer_probe (note TEXT NOT NULL)")
        conn.commit()
        conn.close()
        store = Store(path)
        try:
            store._conn.execute("BEGIN")
            store._conn.execute(
                "INSERT INTO outer_probe (note) VALUES (?)",
                ("outer-transaction",))
            WebhookWakeOutbox(store, engine=FakeEngine())
            self.assertTrue(store._conn.in_transaction)
            store._conn.execute("ROLLBACK")
            rows = store._conn.execute(
                "SELECT COUNT(*) FROM outer_probe").fetchone()[0]
            self.assertEqual(rows, 0)
        finally:
            store.close()

    def test_platform_migration_failure_rolls_back(self):
        # r7 P2-2 (ChatGPT review): if the copy fails mid-migration,
        # the old table must survive whole, no _new table may be left,
        # and the connection must roll back cleanly so a retry works.
        import sqlite3 as _sqlite3
        old_path = os.path.join(self.tmp.name, "wherevercode-old-fail.db")
        conn = _sqlite3.connect(old_path)
        conn.execute(
            "CREATE TABLE wake_claim_resolutions ("
            "task_id TEXT NOT NULL, agent_id TEXT NOT NULL,"
            " claim_attempt INTEGER NOT NULL DEFAULT 0,"
            " created_at REAL NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,"
            " last_error TEXT, PRIMARY KEY (task_id, agent_id))")
        conn.execute(
            "INSERT INTO wake_claim_resolutions"
            " (task_id, agent_id, claim_attempt, created_at, attempts,"
            " last_error) VALUES (?,?,?,?,?,?)",
            ("task-fail", "manus", 1, 1700000000.0, 1, "boom"))
        conn.commit()
        conn.close()
        store = Store(old_path)
        real_conn = store._conn

        class FailingConn(object):
            """Raises on the copy INSERT, passes everything else through."""

            def __init__(self, inner):
                self._inner = inner

            def execute(self, sql, params=()):
                if "INSERT INTO wake_claim_resolutions_new" in sql:
                    raise RuntimeError("simulated copy failure")
                return self._inner.execute(sql, params)

            def __getattr__(self, name):
                return getattr(self._inner, name)

        store._conn = FailingConn(real_conn)
        try:
            with self.assertRaises(RuntimeError):
                WebhookWakeOutbox(store, engine=FakeEngine())
            # Old table intact, no _new table, connection usable.
            self.assertFalse(real_conn.in_transaction)
            tables = {r[0] for r in real_conn.execute(
                "SELECT name FROM sqlite_master WHERE type='table'")}
            self.assertIn("wake_claim_resolutions", tables)
            self.assertNotIn("wake_claim_resolutions_new", tables)
            rows = real_conn.execute(
                "SELECT task_id, agent_id, claim_attempt, created_at,"
                " attempts, last_error FROM wake_claim_resolutions"
                ).fetchall()
            self.assertEqual(
                [(r[0], r[1], r[2], r[3], r[4], r[5]) for r in rows],
                [("task-fail", "manus", 1, 1700000000.0, 1, "boom")])
            # Retry with the real connection: migration now completes.
            store._conn = real_conn
            WebhookWakeOutbox(store, engine=FakeEngine())
            pk = {c[1]: c[5] for c in real_conn.execute(
                "PRAGMA table_info(wake_claim_resolutions)").fetchall()}
            self.assertEqual(
                (pk.get("task_id"), pk.get("agent_id"),
                 pk.get("claim_attempt")), (1, 2, 3))
        finally:
            store.close()

    def test_reclaim_keeps_separate_intent_per_attempt(self):
        # r5 P1 (ChatGPT review): the same task claimed twice
        # (release + re-claim) must keep a separate intent per claim
        # attempt. With a plain (task_id, agent_id) key, INSERT OR
        # IGNORE silently drops the second claim's intent, and the
        # new round's wakes never get a resolve.
        task = self._start()
        # Round 1: engine down, intent A (attempt 1) lingers.
        outbox = WebhookWakeOutbox(self.store, engine=FailingEngine())
        self.store.wake_outbox = outbox
        claimed = self.store.claim_task(
            task["task_id"], "manus", "manus", attempt_id="r5-c1")
        self.assertEqual(claimed["task"]["state"], "claimed")
        self.assertEqual(self._intents_full(),
                         [(task["task_id"], "manus", 1)])
        # Release + re-queue (simulated by resetting the row; the
        # release/requeue path itself is covered elsewhere).
        self.store._conn.execute(
            "UPDATE tasks SET state='queued', claimed_by_id=NULL,"
            " claimed_by_name=NULL, lease_until=NULL WHERE task_id=?",
            (task["task_id"],))
        self.store._conn.commit()
        # Round 2: same seat claims again, intent B (attempt 2).
        claimed = self.store.claim_task(
            task["task_id"], "manus", "manus", attempt_id="r5-c2")
        self.assertEqual(claimed["task"]["state"], "claimed")
        self.assertEqual(self._intents_full(),
                         [(task["task_id"], "manus", 1),
                          (task["task_id"], "manus", 2)])
        # Recover the engine and drain: both intents resolve, each
        # delete removes only its own row.
        engine = FakeEngine()
        outbox._engine = engine
        out = outbox.deliver_claim_resolutions()
        self.assertEqual(out["drained"],
                         [(task["task_id"], "manus"),
                          (task["task_id"], "manus")])
        self.assertEqual(self._intents_full(), [])
        self.assertEqual(len(engine.calls), 2)
        attempts = sorted(k.get("claim_attempt") for _t, _a, k in engine.calls)
        self.assertEqual(attempts, [1, 2])


if __name__ == "__main__":
    unittest.main()
