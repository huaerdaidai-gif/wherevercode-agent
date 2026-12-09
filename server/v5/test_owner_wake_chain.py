# Owner licence -> transactional intent -> pinned-engine consumption
# chain, plus intent-commit rollback proof (release task 02548fcc,
# swapped-review threshold item 2026-12-01). Runs against the real
# production wake engine (fixed sha256, WC_WAKE_SOURCE) in an
# isolated database; no production secrets, no external triggers
# (the engine only enqueues; nothing is pumped).
import hashlib
import importlib.util
import os
import sqlite3
import tempfile
import time
import unittest
from pathlib import Path

import sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from v5_platform import Store
from awm.mcp_wake_authorization import WakeAuthorizations
from awm import mcp_wake_consumer as consumer
from awm.mcp_wake_consumer import commit_wake_intent_authenticated, consume_once
from awm.mcp_wake_service import issue as issue_approval
from awm.mcp_wake_adapter import enqueue_existing_mention

ENGINE_SHA256 = ("97da98a6044deafc5495c37976fa95f1a8389709abbe55fb"
                 "00416f142aeb2db1")


def _hash(token):
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def load_engine(tmp):
    path = Path(os.environ["WC_WAKE_SOURCE"])
    assert hashlib.sha256(path.read_bytes()).hexdigest() == ENGINE_SHA256
    spec = importlib.util.spec_from_file_location("pinned_wake", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    engine = module.AgentWakeEngine(str(Path(tmp) / "engine.db"))
    engine.register_agent("dev", webhook_url="https://localhost:8443/wake",
                          secret="chain-test-secret")
    return engine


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
    return store, approvals


def post_and_approve(store, approvals, suffix):
    msg = store.post_message("coord", "coord", "chan-1",
                             f"@dev wake {suffix}", mentions=["dev"])
    mid = msg["id"]
    rid = f"req-{suffix}"
    issue_approval(store, approvals, "owner-token", None, rid, "coord",
                   "proj-x", "chan-1", "dev", mid, time.time() + 300)
    return rid, mid


@unittest.skipUnless(os.environ.get("WC_WAKE_SOURCE"),
                     "external pinned engine required")
class OwnerWakeChainTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.store, self.approvals = build_world(self.tmp)
        self.engine = load_engine(self.tmp)

    def tearDown(self):
        try:
            self.engine._conn.close()
        except Exception:
            pass

    def test_owner_licence_to_engine_consumption(self):
        rid, mid = post_and_approve(self.store, self.approvals, "chain1")
        ok = commit_wake_intent_authenticated(
            self.store, "coord-token", None, rid, "proj-x", "chan-1",
            "dev", mid)
        self.assertTrue(ok)
        out = consume_once(self.store, self.approvals, self.engine)
        self.assertIsNotNone(out)
        self.assertEqual(out["state"], "dispatched")
        self.assertTrue(out["event_id"].startswith("wev_"))
        self.assertFalse(out["duplicate"])
        # The single-use owner approval is spent by the dispatch.
        state = self.approvals.db.execute(
            "SELECT state FROM wake_authorizations WHERE request_id=?",
            (rid,)).fetchone()[0]
        self.assertEqual(state, "consumed")
        # Nothing left to consume; the engine dedups a replay of the
        # same mention under the same event id.
        self.assertIsNone(
            consume_once(self.store, self.approvals, self.engine))
        message = self.store._message_dict(mid)
        replay = enqueue_existing_mention(
            self.engine, message, "dev", lambda *args: True)
        self.assertTrue(replay["duplicate"])
        self.assertEqual(replay["event_id"], out["event_id"])

    def test_intent_commit_rolls_back_without_residue(self):
        # Sabotage the intent table so the INSERT fails inside the
        # commit transaction (extra NOT NULL column, no default).
        self.store._conn.execute(
            "CREATE TABLE mcp_wake_intents ("
            " request_id TEXT PRIMARY KEY, actor TEXT NOT NULL,"
            " project TEXT NOT NULL, channel TEXT NOT NULL,"
            " seat TEXT NOT NULL, message_id TEXT NOT NULL,"
            " state TEXT NOT NULL, sabotage TEXT NOT NULL,"
            " UNIQUE(channel, message_id, seat))")
        self.store._conn.commit()
        rid, mid = post_and_approve(self.store, self.approvals, "rb1")
        with self.assertRaises(Exception):
            commit_wake_intent_authenticated(
                self.store, "coord-token", None, rid, "proj-x",
                "chan-1", "dev", mid)
        pdb = os.path.join(self.tmp, "platform.db")
        probe = sqlite3.connect(pdb)
        n = probe.execute(
            "SELECT COUNT(*) FROM mcp_wake_intents").fetchone()[0]
        probe.close()
        self.assertEqual(n, 0)
        # A later unrelated commit must not flush residue either
        # (the partial-commit failure mode): post another message,
        # then re-count through a fresh independent connection.
        self.store.post_message("coord", "coord", "chan-1",
                                "unrelated write", mentions=[])
        probe = sqlite3.connect(pdb)
        n = probe.execute(
            "SELECT COUNT(*) FROM mcp_wake_intents").fetchone()[0]
        probe.close()
        self.assertEqual(n, 0)


if __name__ == "__main__":
    unittest.main()
