"""Production entrypoint wake-outbox assembly (real engine).

The Store fan-out (task dispatch + channel broadcast) only runs when a
WebhookWakeOutbox is attached. MCPService attaches one when constructed
with wake_outbox=..., but the production entrypoint historically built
MCPService without it, so in production the broadcast fan-out was inert
(no webhook_wake_dispatches rows were ever written).

The wake engine package (``wake/``) is vendored in this repository (same
code as the production wake engine, agent_wake.py byte-identical). These
tests pin the assembly against the REAL engine, not a stub:

1. V5_WAKE_OUTBOX=off disables assembly.
2. A layout with no wake package degrades to None (server still starts).
3. With the real package, the helper returns an outbox whose engine is a
   live AgentWakeEngine on a real wake.db (SCHEMA 3); a broadcast post
   persists one dispatch row per other member, the engine-registered
   seat is actually enqueued (dispatched), and the unregistered member
   is recorded as skipped with its reason.
4. A seat the engine has revoked, and a seat registered without the
   ``mention`` scope, both classify as unregistered (terminal skip,
   no engine event, no failed row to retry) -- existence in the
   registry is not the same as being wakeable for a mention.
5. An unexpected probe failure classifies as ``unreachable``, distinct
   from the engine's own "unknown agent" answer (unregistered).
"""

import os
import shutil
import sqlite3
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from v5_platform import MCPService, Store  # noqa: E402
from wake_assembly import build_wake_outbox  # noqa: E402

REPO_ROOT = os.path.dirname(os.path.abspath(__file__))


class WakeOutboxAssemblyTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = Store(os.path.join(self.tmp.name, "v5.db"))
        self._saved_env = os.environ.get("V5_WAKE_OUTBOX")
        # Scratch layout carrying a copy of the real vendored package.
        self.layout = os.path.join(self.tmp.name, "layout")
        shutil.copytree(os.path.join(REPO_ROOT, "wake"),
                        os.path.join(self.layout, "wake"),
                        ignore=shutil.ignore_patterns("__pycache__"))
        self._saved_path = list(sys.path)
        self._saved_mods = {k: sys.modules.get(k) for k in list(sys.modules)
                            if k == "wake" or k.startswith("wake.")}

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()
        if self._saved_env is None:
            os.environ.pop("V5_WAKE_OUTBOX", None)
        else:
            os.environ["V5_WAKE_OUTBOX"] = self._saved_env
        sys.path[:] = self._saved_path
        for k in [k for k in sys.modules if k == "wake" or k.startswith("wake.")]:
            if self._saved_mods.get(k) is None:
                sys.modules.pop(k, None)
            else:
                sys.modules[k] = self._saved_mods[k]

    def _use_layout_package(self):
        """Make ``from wake.agent_wake import ...`` resolve to the layout copy."""
        sys.path.insert(0, self.layout)
        for k in [k for k in sys.modules if k == "wake" or k.startswith("wake.")]:
            sys.modules.pop(k, None)

    def _no_wake_importable(self):
        """Remove every wake package from sys.path and sys.modules."""
        sys.path[:] = [p for p in sys.path
                       if os.path.abspath(p or ".") != REPO_ROOT
                       and os.path.abspath(p or ".") != self.layout]
        for k in [k for k in sys.modules if k == "wake" or k.startswith("wake.")]:
            sys.modules.pop(k, None)

    def test_disabled_by_env(self):
        os.environ["V5_WAKE_OUTBOX"] = "off"
        self._use_layout_package()
        self.assertIsNone(build_wake_outbox(self.store, self.layout))

    def test_missing_engine_package_degrades_to_none(self):
        os.environ.pop("V5_WAKE_OUTBOX", None)
        # The import is sys.path-based, so the degrade case needs the
        # package genuinely unimportable, not just a bare base_dir.
        self._no_wake_importable()
        empty = os.path.join(self.tmp.name, "empty")
        os.makedirs(empty)
        self.assertIsNone(build_wake_outbox(self.store, empty))
        self.assertIsNone(self.store.wake_outbox)

    def test_real_engine_assembly_and_broadcast(self):
        os.environ.pop("V5_WAKE_OUTBOX", None)
        self._use_layout_package()
        outbox = build_wake_outbox(self.store, self.layout)
        self.assertIsNotNone(outbox)
        engine = outbox._engine
        from wake.agent_wake import SCHEMA as WAKE_SCHEMA
        from wake.agent_wake import AgentWakeEngine as LayoutEngine
        self.assertIsInstance(engine, LayoutEngine)
        db_path = os.path.join(self.layout, "wake", "wake.db")
        self.assertTrue(os.path.exists(db_path))
        conn = sqlite3.connect(db_path)
        self.assertEqual(
            conn.execute("SELECT v FROM meta WHERE k='schema'").fetchone()[0],
            str(WAKE_SCHEMA))
        conn.close()

        MCPService(self.store, wake_outbox=outbox)
        self.assertIs(self.store.wake_outbox, outbox)

        # Register one seat in the real engine; the other member stays unknown.
        engine.register_agent("manus", webhook_url=None, secret="x" * 16,
                              trigger_authorized=False)

        channel = "chan-assembly"
        roles = {"boss": "owner", "m1": "member", "manus": "member"}
        for agent_id, role in roles.items():
            self.store._conn.execute(
                "INSERT INTO agents (id, name, scopes, enabled, token_hash,"
                " created_at) VALUES (?,?, 'agent', 1, ?, 0)",
                (agent_id, agent_id, "hash-" + agent_id))
        self.store._conn.execute(
            "INSERT INTO channels (id, name, created_at, join_policy)"
            " VALUES (?,?,0,'open')", (channel, "c"))
        for agent_id, role in roles.items():
            self.store._conn.execute(
                "INSERT INTO channel_members (channel_id, agent_id,"
                " agent_name, joined_at, role) VALUES (?,?,?,0,?)",
                (channel, agent_id, agent_id, role))
        self.store._conn.commit()

        msg = self.store.post_message("boss", "boss", channel, "集合 @所有人")
        self.assertEqual(
            self.store._conn.execute(
                "SELECT mentions_all FROM messages WHERE id=?",
                (msg["id"],)).fetchone()[0], 1)
        rows = {row[0]: row[1:] for row in self.store._conn.execute(
            "SELECT target_agent_id, status, last_error"
            " FROM webhook_wake_dispatches WHERE ref_id=?",
            (msg["id"],)).fetchall()}
        self.assertEqual(set(rows), {"m1", "manus"})
        self.assertEqual(rows["manus"][0], "dispatched")
        self.assertEqual(rows["m1"][0], "skipped")
        self.assertEqual(rows["m1"][1], "unregistered")
        # The registered seat's wake is really in the engine's queue.
        conn = sqlite3.connect(db_path)
        event = conn.execute(
            "SELECT kind, target_agent_id FROM events"
            " WHERE target_agent_id='manus'").fetchone()
        conn.close()
        self.assertIsNotNone(event)
        self.assertEqual(event[0], "mention")

    def _seed_channel(self, channel, members):
        for agent_id in members:
            self.store._conn.execute(
                "INSERT INTO agents (id, name, scopes, enabled, token_hash,"
                " created_at) VALUES (?,?, 'agent', 1, ?, 0)",
                (agent_id, agent_id, "hash-" + agent_id))
        self.store._conn.execute(
            "INSERT INTO channels (id, name, created_at, join_policy)"
            " VALUES (?,?,0,'open')", (channel, "c"))
        for agent_id in members:
            role = "owner" if agent_id == "boss" else "member"
            self.store._conn.execute(
                "INSERT INTO channel_members (channel_id, agent_id,"
                " agent_name, joined_at, role) VALUES (?,?,?,0,?)",
                (channel, agent_id, agent_id, role))
        self.store._conn.commit()

    def _broadcast_rows(self, channel):
        msg = self.store.post_message("boss", "boss", channel, "集合 @所有人")
        return {row[0]: row[1:] for row in self.store._conn.execute(
            "SELECT target_agent_id, status, last_error"
            " FROM webhook_wake_dispatches WHERE ref_id=?",
            (msg["id"],)).fetchall()}

    def test_revoked_and_scopeless_seats_skip_as_unregistered(self):
        os.environ.pop("V5_WAKE_OUTBOX", None)
        self._use_layout_package()
        outbox = build_wake_outbox(self.store, self.layout)
        self.assertIsNotNone(outbox)
        engine = outbox._engine
        MCPService(self.store, wake_outbox=outbox)

        engine.register_agent("healthy", webhook_url=None, secret="x" * 16,
                              trigger_authorized=False)
        engine.register_agent("revokedseat", webhook_url=None,
                              secret="x" * 16, trigger_authorized=False)
        engine.revoke("revokedseat")
        engine.register_agent("noscopeseat", webhook_url=None,
                              secret="x" * 16, scopes=("dispatch",),
                              trigger_authorized=False)

        channel = "chan-negative"
        self._seed_channel(channel, ["boss", "healthy", "revokedseat",
                                     "noscopeseat"])
        rows = self._broadcast_rows(channel)
        self.assertEqual(set(rows), {"healthy", "revokedseat", "noscopeseat"})
        self.assertEqual(rows["healthy"][0], "dispatched")
        for seat in ("revokedseat", "noscopeseat"):
            self.assertEqual(rows[seat][0], "skipped", seat)
            self.assertEqual(rows[seat][1], "unregistered", seat)
        # No engine event was enqueued for the two unwakeable seats:
        # a failed row would mean the outbox tried and the engine said no.
        db_path = os.path.join(self.layout, "wake", "wake.db")
        conn = sqlite3.connect(db_path)
        targets = {row[0] for row in conn.execute(
            "SELECT DISTINCT target_agent_id FROM events").fetchall()}
        conn.close()
        self.assertEqual(targets, {"healthy"})

    def test_unexpected_probe_error_is_unreachable_not_unregistered(self):
        from awm.webhook_wake_outbox import WebhookWakeOutbox
        from wake_assembly import _engine_registered_probe

        class BrokenEngine:
            def quota(self, agent_id):
                raise RuntimeError("registry store exploded")

        probe = _engine_registered_probe(BrokenEngine())
        with self.assertRaises(RuntimeError):
            probe("anyseat")
        outbox = WebhookWakeOutbox(self.store, engine=None,
                                   registered_probe=probe)
        self.assertEqual(outbox._classify("anyseat"), "unreachable")
        self.assertFalse(outbox.is_registered("anyseat"))



if __name__ == "__main__":
    unittest.main()
