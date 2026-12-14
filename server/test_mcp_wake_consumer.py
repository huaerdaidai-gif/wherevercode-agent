# Wake intent consumption wiring (release task 02548fcc).
# commit_intent records a durable intent and sends nothing; the
# consumer claims intents under a cross-process CAS lease,
# re-verifies scope at consumption time, and drives the single-use
# owner approval into the wake engine. These tests pin: exactly-one
# delivery under process races, no delivery after revocation, and
# honest terminal states when delivery cannot be proven.
import hashlib
import os
import sqlite3
import subprocess
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from platform import Store, PlatformError
from awm.mcp_wake_authorization import WakeAuthorizations
from awm import mcp_wake_consumer as consumer
from awm.mcp_wake_consumer import (_ensure_intent_table, claim_intent,
                                   commit_wake_intent_authenticated,
                                   consume_once)
from awm.mcp_wake_service import issue as issue_approval


def _hash(token):
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


class FakeEngine:
    """Models the pinned engine's ingest contract: dedup by
    (message_id, target), same event_id on replay. Backed by a
    shared SQLite file so separate processes see one engine."""

    def __init__(self, path):
        self.db = sqlite3.connect(path, timeout=10)
        self.db.execute(
            "CREATE TABLE IF NOT EXISTS ingests ("
            "message_id TEXT, target TEXT, event_id TEXT,"
            " UNIQUE(message_id, target))")
        self.db.commit()

    def ingest_structured_mention(self, message_id, channel_id,
                                  sender_id, target_agent_id, mentions):
        event_id = "wev_" + message_id
        cur = self.db.execute(
            "INSERT OR IGNORE INTO ingests VALUES (?,?,?)",
            (message_id, target_agent_id, event_id))
        self.db.commit()
        return {"accepted": True, "event_id": event_id,
                "target_agent_id": target_agent_id,
                "duplicate": cur.rowcount == 0}

    def ingest_count(self):
        return self.db.execute(
            "SELECT COUNT(*) FROM ingests").fetchone()[0]


def build_world(tmp):
    pdb = os.path.join(tmp, "platform.db")
    store = Store(pdb)
    for agent_id, scopes, token in (
            ("coord", "agent,coordinator", "coord-token"),
            ("dev", "agent", "dev-token"),
            ("owner", "owner", "owner-token")):
        store._conn.execute(
            "INSERT INTO agents (id, name, scopes, enabled, token_hash,"
            " created_at) VALUES (?,?,?,1,?,0)",
            (agent_id, agent_id, scopes, _hash(token)))
    store._conn.execute(
        "INSERT INTO coordinator_grants (agent_id, project_id,"
        " cloud_channel_id, granted_by, created_at)"
        " VALUES ('coord','proj-x',NULL,'owner',0)")
    store._conn.execute(
        "INSERT INTO channels (id, name, created_at, join_policy)"
        " VALUES ('chan-1','c',0,'open')")
    for member in ("coord", "dev"):
        store._conn.execute(
            "INSERT INTO channel_members (channel_id, agent_id,"
            " agent_name, joined_at, role) VALUES ('chan-1',?,?,0,'member')",
            (member, member))
    store._conn.commit()
    approvals = WakeAuthorizations(os.path.join(tmp, "approvals.db"))
    engine = FakeEngine(os.path.join(tmp, "engine.db"))
    return store, approvals, engine


def post_and_prepare(store, approvals, suffix):
    msg = store.post_message("coord", "coord", "chan-1",
                             f"@dev wake {suffix}", mentions=["dev"])
    mid = msg["id"]
    rid = f"req-{suffix}"
    issue_approval(store, approvals, "owner-token", None, rid, "coord",
                   "proj-x", "chan-1", "dev", mid, time.time() + 300)
    return rid, mid


class ConsumerTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.store, self.approvals, self.engine = build_world(self.tmp)

    def intent_row(self, rid):
        _ensure_intent_table(self.store)
        row = self.store._conn.execute(
            "SELECT state, event_id, outcome, attempts"
            " FROM mcp_wake_intents WHERE request_id=?",
            (rid,)).fetchone()
        return dict(row) if row else None

    def test_commit_binds_authenticated_actor(self):
        rid, mid = post_and_prepare(self.store, self.approvals, "a1")
        ok = commit_wake_intent_authenticated(
            self.store, "coord-token", None, rid, "proj-x", "chan-1",
            "dev", mid)
        self.assertTrue(ok)
        row = self.intent_row(rid)
        self.assertEqual(row["state"], "pending_reconciliation")
        with self.assertRaises(PlatformError):
            commit_wake_intent_authenticated(
                self.store, "bogus-token", None, "req-x", "proj-x",
                "chan-1", "dev", mid)
        with self.assertRaises(PermissionError):
            commit_wake_intent_authenticated(
                self.store, "dev-token", None, "req-y", "proj-x",
                "chan-1", "dev", mid)

    def test_consume_dispatches_exactly_once(self):
        rid, mid = post_and_prepare(self.store, self.approvals, "b1")
        commit_wake_intent_authenticated(
            self.store, "coord-token", None, rid, "proj-x", "chan-1",
            "dev", mid)
        out = consume_once(self.store, self.approvals, self.engine)
        self.assertEqual(out["state"], "dispatched")
        self.assertEqual(out["event_id"], "wev_" + mid)
        self.assertFalse(out["duplicate"])
        self.assertEqual(self.engine.ingest_count(), 1)
        self.assertIsNone(
            consume_once(self.store, self.approvals, self.engine))
        self.assertEqual(self.engine.ingest_count(), 1)

    def test_crash_after_consumption_never_redelivers(self):
        rid, mid = post_and_prepare(self.store, self.approvals, "c1")
        commit_wake_intent_authenticated(
            self.store, "coord-token", None, rid, "proj-x", "chan-1",
            "dev", mid)
        intent = claim_intent(self.store)
        self.assertEqual(intent["request_id"], rid)
        # First consumer drives the dispatch (approval consumed,
        # engine ingested) and dies before recording the outcome.
        from awm.mcp_wake_dispatch import dispatch_approved
        message = self.store._message_dict(mid)
        result = dispatch_approved(self.engine, self.approvals, rid,
                                   "coord", "proj-x", message, "dev")
        self.assertEqual(result["state"], "enqueued")
        self.assertEqual(self.engine.ingest_count(), 1)
        # Lease expires; the recovering consumer must not deliver
        # again - the spent approval makes the outcome honestly
        # unverifiable from this path.
        _ensure_intent_table(self.store)
        self.store._conn.execute(
            "UPDATE mcp_wake_intents SET lease_until=0"
            " WHERE request_id=?", (rid,))
        self.store._conn.commit()
        out = consume_once(self.store, self.approvals, self.engine)
        self.assertEqual(out["state"], "consumed_unverified")
        self.assertEqual(self.engine.ingest_count(), 1)
        self.assertEqual(self.intent_row(rid)["state"],
                         "consumed_unverified")

    def test_revoked_grant_refuses_before_engine(self):
        rid, mid = post_and_prepare(self.store, self.approvals, "d1")
        commit_wake_intent_authenticated(
            self.store, "coord-token", None, rid, "proj-x", "chan-1",
            "dev", mid)
        self.store._conn.execute(
            "DELETE FROM coordinator_grants WHERE agent_id='coord'")
        self.store._conn.commit()
        out = consume_once(self.store, self.approvals, self.engine)
        self.assertEqual(out["state"], "refused_scope")
        self.assertEqual(self.engine.ingest_count(), 0)

    def test_revoked_approval_refuses(self):
        rid, mid = post_and_prepare(self.store, self.approvals, "e1")
        commit_wake_intent_authenticated(
            self.store, "coord-token", None, rid, "proj-x", "chan-1",
            "dev", mid)
        self.assertTrue(self.approvals.revoke(rid))
        out = consume_once(self.store, self.approvals, self.engine)
        self.assertEqual(out["state"], "refused_revoked")
        self.assertEqual(self.engine.ingest_count(), 0)

    def test_stuck_dispatching_recovers(self):
        rid, mid = post_and_prepare(self.store, self.approvals, "f1")
        commit_wake_intent_authenticated(
            self.store, "coord-token", None, rid, "proj-x", "chan-1",
            "dev", mid)
        _ensure_intent_table(self.store)
        self.store._conn.execute(
            "UPDATE mcp_wake_intents SET state='dispatching',"
            " lease_until=0, attempts=1 WHERE request_id=?", (rid,))
        self.store._conn.commit()
        out = consume_once(self.store, self.approvals, self.engine)
        self.assertEqual(out["state"], "dispatched")
        self.assertEqual(self.engine.ingest_count(), 1)



    def test_late_consumer_cannot_overwrite_dispatched(self):
        rid, mid = post_and_prepare(self.store, self.approvals, "f1")
        commit_wake_intent_authenticated(
            self.store, "coord-token", None, rid, "proj-x", "chan-1",
            "dev", mid)
        first = consumer.claim_intent(self.store, now=1000.0)
        self.assertEqual(first["attempts"], 1)
        second = consumer.claim_intent(
            self.store, now=1000.0 + consumer.LEASE_SECONDS + 1)
        self.assertEqual(second["attempts"], 2)
        self.assertTrue(consumer._finish(
            self.store, rid, "dispatched", second["attempts"],
            event_id="wev_new", outcome="enqueued"))
        self.assertFalse(consumer._finish(
            self.store, rid, "consumed_unverified", first["attempts"],
            outcome="late transport failure"))
        row = self.intent_row(rid)
        self.assertEqual(row["state"], "dispatched")
        self.assertEqual(row["event_id"], "wev_new")
        self.assertIsNone(consumer.consume_once(
            self.store, self.approvals, self.engine))

    def test_poison_intent_isolated_queue_behind_completes(self):
        rid_p, mid_p = post_and_prepare(self.store, self.approvals, "a1")
        commit_wake_intent_authenticated(
            self.store, "coord-token", None, rid_p, "proj-x", "chan-1",
            "dev", mid_p)
        rid_g, mid_g = post_and_prepare(self.store, self.approvals, "z1")
        commit_wake_intent_authenticated(
            self.store, "coord-token", None, rid_g, "proj-x", "chan-1",
            "dev", mid_g)
        now = 2000.0
        for _ in range(consumer.MAX_ATTEMPTS):
            intent = consumer.claim_intent(self.store, now=now)
            self.assertEqual(intent["request_id"], rid_p)
            now += consumer.LEASE_SECONDS + 1
        out = consumer.consume_all(self.store, self.approvals,
                                    self.engine, now=now)
        self.assertEqual([o["request_id"] for o in out], [rid_g])
        self.assertEqual(out[0]["state"], "dispatched")
        poison = self.intent_row(rid_p)
        self.assertEqual(poison["state"], "failed")
        self.assertEqual(poison["attempts"], consumer.MAX_ATTEMPTS)
        self.assertEqual(self.engine.ingest_count(), 1)

WORKER = r'''
import os, sys, time
sys.path.insert(0, {repo!r})
from platform import Store
from awm.mcp_wake_authorization import WakeAuthorizations
from awm.mcp_wake_consumer import consume_once
from test_mcp_wake_consumer import FakeEngine
store = Store({pdb!r})
approvals = WakeAuthorizations({adb!r})
engine = FakeEngine({edb!r})
deadline = time.time() + 60
while time.time() < deadline:
    try:
        out = consume_once(store, approvals, engine)
    except Exception:
        time.sleep(0.2)
        continue
    if out is None:
        break
'''



class CrossProcessRaceTests(unittest.TestCase):
    def test_two_consumers_no_double_delivery(self):
        tmp = tempfile.mkdtemp()
        store, approvals, engine = build_world(tmp)
        rids = []
        for i in range(6):
            rid, mid = post_and_prepare(store, approvals, f"r{i}")
            commit_wake_intent_authenticated(
                store, "coord-token", None, rid, "proj-x", "chan-1",
                "dev", mid)
            rids.append(rid)
        repo = os.path.dirname(os.path.abspath(__file__))
        script = os.path.join(tmp, "worker.py")
        with open(script, "w") as fh:
            fh.write(WORKER.format(
                repo=repo, pdb=os.path.join(tmp, "platform.db"),
                adb=os.path.join(tmp, "approvals.db"),
                edb=os.path.join(tmp, "engine.db")))
        procs = [subprocess.Popen([sys.executable, script],
                                  stdout=subprocess.DEVNULL,
                                  stderr=subprocess.DEVNULL)
                 for _ in range(2)]
        for proc in procs:
            proc.wait(timeout=90)
        check = Store(os.path.join(tmp, "platform.db"))
        states = [dict(r)["state"] for r in check._conn.execute(
            "SELECT state FROM mcp_wake_intents").fetchall()]
        self.assertEqual(sorted(states), ["dispatched"] * 6)
        self.assertEqual(engine.ingest_count(), 6)


if __name__ == "__main__":
    unittest.main()
