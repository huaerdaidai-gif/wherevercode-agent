"""
Integration & Platform Wiring Verification Suite for Seat Governance
(Task b2ac19acc11d455d87b1ebf9639bbc34 -> wired into wherevercode-v5-platform)

Verifies:
1. Byte-for-byte SHA256 preservation of ec85a40f seat_state_governance.py and
   test_seat_state_governance.py.
2. Unmodified ec85a40f 6/6 unit tests pass.
3. Live MCP snapshot reproduction of Muse's stale-instance (`muse-vm-selftest`)
   + fresh-presence false-offline bug vs `gpt-chat` (`instances=[]`) online.
4. Orthogonal seat state governance (`recent activity != accepting/dispatchable`).
5. Dual-end (Platform API + Android/iOS) projection parity across all 5 states.
6. Bridge heartbeat/register contract compatibility.
7. End-to-end `v5_platform.Store` wiring for `seat_instances` and `_presence_map`.
"""
import hashlib
import os
import subprocess
import sys
import tempfile
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))

import v5_platform
from seat_governance_wiring import (
    CLIENT_PROJECTION_SPEC,
    GOVERNANCE_WIRING_VERSION,
    evaluate_orthogonal_seat_state,
    legacy_platform_presence_bug,
    project_dual_client_view,
    project_platform_api_response,
)

EXPECTED_EC85A40F_HASHES = {
    "seat_state_governance.py": "ab055a1c132f9c241152e547b9519fcbd2f7291103085225d09de5c3a6dc3141",
    "test_seat_state_governance.py": "d6dd0b17b75e21487f3671f8b8cbdd2c83f952684d47794a1db2b7865e08478d",
}

# Captured read-only MCP snapshot (2026-12-01T10:22:45Z) from live V5 platform
LIVE_MCP_SNAPSHOT = {
    "captured_at_utc": "2026-12-01T10:22:45Z",
    "captured_at_epoch": 1796120565.2418635,
    "source": "mcp:agent_channel_seat_instances (read-only)",
    "seats": {
        "muse": {
            "instances": [
                {
                    "instance_id": "muse-vm-selftest",
                    "alias": "Muse VM 自检",
                    "platform": "server",
                    "state": "offline",
                    "healthy": True,
                    "accepting": True,
                    "last_seen": 1795946405.7162316,
                    "answering": False,
                    "fresh": False,
                    "age_seconds": 174160,
                }
            ],
            "presence": {
                "state": "offline",
                "last_seen": 1796120548.0909133,
                "instance_count": 0,
            },
        },
        "agy": {
            "instances": [
                {
                    "instance_id": "xiaomi12-agy-bridge",
                    "alias": "小米 12",
                    "platform": "android-termux",
                    "state": "online",
                    "healthy": True,
                    "accepting": True,
                    "last_seen": 1796120550.298882,
                    "answering": False,
                    "fresh": True,
                    "age_seconds": 16,
                }
            ],
            "presence": {
                "state": "online",
                "last_seen": 1796120563.0853925,
                "instance_count": 1,
            },
        },
        "gpt-chat": {
            "instances": [],
            "presence": {
                "state": "online",
                "last_seen": 1796120565.3086102,
                "instance_count": 0,
            },
        },
        "mac-codex": {
            "instances": [
                {
                    "instance_id": "mac-codex-bridge",
                    "alias": "Mac",
                    "platform": "macos",
                    "state": "online",
                    "healthy": True,
                    "accepting": True,
                    "last_seen": 1796120558.8590288,
                    "answering": False,
                    "fresh": True,
                    "age_seconds": 9,
                }
            ],
            "presence": {
                "state": "online",
                "last_seen": 1796120558.8590288,
                "instance_count": 1,
            },
        },
    },
}


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


class TestSeatGovernanceIntegration(unittest.TestCase):

    def test_01_ec85a40f_upstream_files_hash_preserved(self):
        """Preserves ec85a40f engine & unit test files with exact SHA256 hashes."""
        for fname, expected in EXPECTED_EC85A40F_HASHES.items():
            fpath = os.path.join(HERE, fname)
            self.assertTrue(os.path.isfile(fpath), f"Missing upstream file: {fpath}")
            self.assertEqual(sha256_file(fpath), expected, f"Hash mismatch for {fname}")

    def test_02_ec85a40f_upstream_unit_tests_pass_unmodified(self):
        """Original ec85a40f 6/6 unit tests still pass without modification."""
        proc = subprocess.run(
            [sys.executable, "test_seat_state_governance.py"],
            cwd=HERE,
            capture_output=True,
            text=True,
            timeout=30,
        )
        self.assertEqual(proc.returncode, 0, f"Upstream tests failed:\n{proc.stderr}")
        self.assertIn("Ran 6 tests", proc.stderr)
        self.assertIn("OK", proc.stderr)

    def test_03_live_mcp_snapshot_reproduces_muse_root_cause_and_fix(self):
        """
        Reproduces the live Muse bug from real read-only MCP snapshot:
        - Muse has 1 stale instance (`muse-vm-selftest`, age > 24h) and fresh
          `presence.last_seen` (< 120s), yet platform returned `state='offline'`.
        - `gpt-chat` has `instances=[]` and fresh `presence.last_seen`, and
          platform returned `state='online'`.
        - Governed wiring purges the stale instance, resolves Muse to
          `recently_active` (NOT `offline`), and enforces `accepting=False`,
          `dispatchable=False` (recent activity != accepting).
        """
        snap = LIVE_MCP_SNAPSHOT
        now = float(snap["captured_at_epoch"])
        muse_raw = snap["seats"]["muse"]
        gpt_raw = snap["seats"]["gpt-chat"]
        agy_raw = snap["seats"]["agy"]
        codex_raw = snap["seats"]["mac-codex"]

        # 1. Confirm live snapshot captured the real anomaly
        self.assertEqual(muse_raw["presence"]["state"], "offline")
        self.assertEqual(gpt_raw["presence"]["state"], "online")
        self.assertEqual(len(muse_raw["instances"]), 1)
        self.assertEqual(muse_raw["instances"][0]["instance_id"], "muse-vm-selftest")
        self.assertGreater(muse_raw["instances"][0]["age_seconds"], 86400)
        self.assertLess(now - muse_raw["presence"]["last_seen"], 120.0)

        # 2. Legacy bug reproduction matches platform behavior on both seats
        legacy_muse = legacy_platform_presence_bug(muse_raw, now=now)
        legacy_gpt = legacy_platform_presence_bug(gpt_raw, now=now)
        self.assertEqual(legacy_muse["state"], "offline")
        self.assertEqual(legacy_muse["bug_branch"], "non_empty_instances_overrides_fresh_presence")
        self.assertEqual(legacy_gpt["state"], "online")
        self.assertEqual(legacy_gpt["bug_branch"], "empty_instances_uses_presence_fallback")

        # 3. Governed projection fixes Muse without falsely claiming accepting
        proj_muse = project_platform_api_response("muse", muse_raw, now=now)
        self.assertEqual(proj_muse["presence"]["state"], "recently_active")
        self.assertEqual(proj_muse["presence"]["activity_state"], "active")
        self.assertFalse(proj_muse["presence"]["accepting"])
        self.assertFalse(proj_muse["presence"]["dispatchable"])
        self.assertEqual(proj_muse["presence"]["stale_purged_count"], 1)
        self.assertEqual(proj_muse["presence"]["purged_instance_ids"], ["muse-vm-selftest"])
        self.assertEqual(proj_muse["instances"], [])

        # 4. Daemonless gpt-chat also gets orthogonal recently_active (not accepting)
        proj_gpt = project_platform_api_response("gpt-chat", gpt_raw, now=now)
        self.assertEqual(proj_gpt["presence"]["state"], "recently_active")
        self.assertFalse(proj_gpt["presence"]["accepting"])
        self.assertFalse(proj_gpt["presence"]["dispatchable"])

        # 5. Live bridges with fresh healthy accepting instances are online & dispatchable
        for aid, raw in (("agy", agy_raw), ("mac-codex", codex_raw)):
            proj = project_platform_api_response(aid, raw, now=now)
            self.assertEqual(proj["presence"]["state"], "online", aid)
            self.assertTrue(proj["presence"]["accepting"], aid)
            self.assertTrue(proj["presence"]["dispatchable"], aid)
            self.assertEqual(proj["presence"]["instance_count"], 1, aid)

    def test_04_state_orthogonality_matrix(self):
        """Enforces strict orthogonality across working/online/recently_active/unknown/offline."""
        now = 1796120500.0

        # A. Fresh healthy accepting instance, idle -> online, accepting=True, dispatchable=True
        res_online = evaluate_orthogonal_seat_state(
            "agy",
            {
                "instances": [{
                    "instance_id": "xiaomi12-agy-bridge",
                    "alias": "小米 12",
                    "platform": "android-termux",
                    "last_seen": now - 10.0,
                    "healthy": True,
                    "accepting": True,
                    "answering": False,
                }],
                "presence": {"last_seen": now - 5.0, "state": "online", "instance_count": 1},
            },
            is_task_claimed=False,
            now=now,
        )
        self.assertEqual(res_online["presence_state"], "online")
        self.assertTrue(res_online["accepting"])
        self.assertTrue(res_online["dispatchable"])

        # B. Fresh instance with accepting=False -> online, accepting=False, dispatchable=False
        res_no_accept = evaluate_orthogonal_seat_state(
            "agy",
            {
                "instances": [{
                    "instance_id": "xiaomi12-agy-bridge",
                    "last_seen": now - 10.0,
                    "healthy": True,
                    "accepting": False,
                    "answering": False,
                }],
                "presence": {"last_seen": now - 5.0},
            },
            now=now,
        )
        self.assertEqual(res_no_accept["presence_state"], "online")
        self.assertFalse(res_no_accept["accepting"])
        self.assertFalse(res_no_accept["dispatchable"])

        # C. Fresh unhealthy instance -> accepting=False, dispatchable=False
        res_unhealthy = evaluate_orthogonal_seat_state(
            "agy",
            {
                "instances": [{
                    "instance_id": "xiaomi12-agy-bridge",
                    "last_seen": now - 10.0,
                    "healthy": False,
                    "accepting": True,
                    "answering": False,
                }],
                "presence": {"last_seen": now - 5.0},
            },
            now=now,
        )
        self.assertFalse(res_unhealthy["accepting"])
        self.assertFalse(res_unhealthy["dispatchable"])

        # D. Fresh instance answering=True -> working, accepting=True, dispatchable=False
        res_working = evaluate_orthogonal_seat_state(
            "agy",
            {
                "instances": [{
                    "instance_id": "xiaomi12-agy-bridge",
                    "last_seen": now - 5.0,
                    "healthy": True,
                    "accepting": True,
                    "answering": True,
                }],
                "presence": {"last_seen": now - 5.0},
            },
            now=now,
        )
        self.assertEqual(res_working["presence_state"], "working")
        self.assertTrue(res_working["is_working"])
        self.assertTrue(res_working["accepting"])
        self.assertFalse(res_working["dispatchable"])

        # E. Presence-only active + claimed task -> working, accepting=False, dispatchable=False
        res_claimed_only = evaluate_orthogonal_seat_state(
            "muse",
            {"instances": [], "presence": {"last_seen": now - 20.0}},
            is_task_claimed=True,
            now=now,
        )
        self.assertEqual(res_claimed_only["presence_state"], "working")
        self.assertTrue(res_claimed_only["is_working"])
        self.assertFalse(res_claimed_only["accepting"])
        self.assertFalse(res_claimed_only["dispatchable"])

        # F. Reconnecting jitter (45s < age <= 180s), no fresh presence -> unknown
        res_unknown = evaluate_orthogonal_seat_state(
            "mac-codex",
            {
                "instances": [{
                    "instance_id": "mac-codex-bridge",
                    "last_seen": now - 90.0,
                    "healthy": True,
                    "accepting": True,
                }],
                "presence": {"last_seen": now - 300.0},
            },
            now=now,
        )
        self.assertEqual(res_unknown["presence_state"], "unknown")
        self.assertEqual(res_unknown["activity_state"], "reconnecting")
        self.assertFalse(res_unknown["accepting"])
        self.assertFalse(res_unknown["dispatchable"])

        # G. No fresh instances and stale presence -> offline
        res_offline = evaluate_orthogonal_seat_state(
            "grok-build",
            {"instances": [], "presence": {"last_seen": now - 3600.0}},
            now=now,
        )
        self.assertEqual(res_offline["presence_state"], "offline")
        self.assertEqual(res_offline["activity_state"], "inactive")
        self.assertFalse(res_offline["accepting"])
        self.assertFalse(res_offline["dispatchable"])

    def test_05_dual_end_android_ios_projection_parity(self):
        """Android & iOS projections stay in 1:1 semantic parity across all 5 states."""
        now = 1796120500.0
        scenarios = [
            ("online", {"instances": [{"instance_id": "i1", "last_seen": now - 5, "healthy": True, "accepting": True}], "presence": {"last_seen": now - 5}}, False, True),
            ("working", {"instances": [{"instance_id": "i1", "last_seen": now - 5, "healthy": True, "accepting": True, "answering": True}], "presence": {"last_seen": now - 5}}, False, False),
            ("recently_active", {"instances": [{"instance_id": "old", "last_seen": now - 100000}], "presence": {"last_seen": now - 10}}, False, False),
            ("unknown", {"instances": [{"instance_id": "i1", "last_seen": now - 100}], "presence": {"last_seen": now - 500}}, False, False),
            ("offline", {"instances": [], "presence": {"last_seen": now - 5000}}, False, False),
        ]
        seen_states = set()
        for expected_state, payload, claimed, expected_dispatch in scenarios:
            proj = project_platform_api_response("seat-test", payload, is_task_claimed=claimed, now=now)
            dual = project_dual_client_view(proj)
            self.assertEqual(dual["android"], dual["ios"])
            self.assertEqual(dual["android"]["canonicalState"], expected_state)
            self.assertEqual(dual["android"]["canDispatch"], expected_dispatch)
            self.assertEqual(dual["android"]["governanceVersion"], GOVERNANCE_WIRING_VERSION)
            seen_states.add(expected_state)
        self.assertEqual(seen_states, set(CLIENT_PROJECTION_SPEC.keys()))

    def test_06_bridge_heartbeat_contract_compatibility(self):
        """Verifies live snapshot payloads from agy_bridge satisfy the wiring contract."""
        snap = LIVE_MCP_SNAPSHOT
        agy_inst = snap["seats"]["agy"]["instances"][0]
        for field in ("instance_id", "alias", "platform", "state", "healthy", "accepting", "last_seen"):
            self.assertIn(field, agy_inst)
        proj = project_platform_api_response("agy", snap["seats"]["agy"], now=float(snap["captured_at_epoch"]))
        dual = project_dual_client_view(proj)
        self.assertEqual(dual["android"]["canonicalState"], "online")
        self.assertTrue(dual["android"]["canDispatch"])
        self.assertEqual(dual["android"], dual["ios"])


class TestPlatformStoreSeatGovernanceWiring(unittest.TestCase):
    """End-to-end verification of seat_governance_wiring inside v5_platform.Store."""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.db_path = os.path.join(self._tmp.name, "v5_seat_gov.db")
        self.store = v5_platform.Store(self.db_path)

    def tearDown(self):
        self.store.close()
        self._tmp.cleanup()

    def _new_agent(self, name: str) -> str:
        agent_id = f"agent-{name}"
        token = f"v5_test_{name}_token_0123456789abcdef"
        self.store.create_agent(agent_id, name, token, ["agent"], ["dev"])
        return agent_id

    def test_07_platform_store_fixes_muse_stale_instance_false_offline(self):
        """Store.seat_instances and Store._presence_map purge >24h zombie rows and
        project Muse as recently_active (accepting=False, dispatchable=False)."""
        muse_id = self._new_agent("muse")
        now = time.time()
        with self.store._lock:
            self.store._conn.execute(
                "INSERT INTO seat_instances (agent_id, instance_id, alias, platform,"
                " state, healthy, accepting, last_seen, created_at, updated_at)"
                " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                (muse_id, "muse-vm-selftest", "Muse VM 自检", "server",
                 "offline", 1, 1, now - 174160.0, now - 174160.0, now - 174160.0),
            )
            self.store._conn.execute(
                "INSERT INTO agent_polls (agent_id, at) VALUES (?, ?)",
                (muse_id, now - 15.0),
            )
            self.store._conn.commit()

        res = self.store.seat_instances(muse_id)
        self.assertEqual(res["instances"], [])
        self.assertEqual(res["presence"]["state"], "recently_active")
        self.assertEqual(res["presence"]["activity_state"], "active")
        self.assertFalse(res["presence"]["accepting"])
        self.assertFalse(res["presence"]["dispatchable"])
        self.assertEqual(res["presence"]["stale_purged_count"], 1)
        self.assertEqual(res["presence"]["purged_instance_ids"], ["muse-vm-selftest"])
        self.assertEqual(res["presence"]["governance_version"], GOVERNANCE_WIRING_VERSION)
        self.assertEqual(res["client_projection"]["android"], res["client_projection"]["ios"])
        self.assertEqual(res["client_projection"]["android"]["canonicalState"], "recently_active")
        self.assertFalse(res["client_projection"]["android"]["canDispatch"])

        pmap = self.store._presence_map([muse_id])
        self.assertEqual(pmap[muse_id]["state"], "recently_active")
        self.assertFalse(pmap[muse_id]["accepting"])
        self.assertFalse(pmap[muse_id]["dispatchable"])

    def test_08_platform_store_online_working_unknown_and_unregister(self):
        """Verifies live bridge online/working/unknown/offline states via Store."""
        agy_id = self._new_agent("agy")
        self.store.seat_register(
            agy_id, "xiaomi12-agy-bridge", alias="小米 12",
            platform="android-termux", state="online", healthy=True, accepting=True,
        )

        # 1. Fresh healthy accepting instance -> online & dispatchable
        res_online = self.store.seat_instances(agy_id)
        self.assertEqual(res_online["presence"]["state"], "online")
        self.assertTrue(res_online["presence"]["accepting"])
        self.assertTrue(res_online["presence"]["dispatchable"])
        self.assertEqual(res_online["presence"]["instance_count"], 1)

        # 2. Claimed task -> working (accepting=True, dispatchable=False)
        task = self.store.create_task("proj-gov", "verify working", agy_id, "agy", title="gov-test")
        self.store.claim_task(task["task_id"], agy_id, "agy")
        res_working = self.store.seat_instances(agy_id)
        self.assertEqual(res_working["presence"]["state"], "working")
        self.assertTrue(res_working["presence"]["is_working"])
        self.assertTrue(res_working["presence"]["accepting"])
        self.assertFalse(res_working["presence"]["dispatchable"])

        # 3. Reconnecting jitter (90s old, no claimed task, no fresh polls) -> unknown
        jitter_id = self._new_agent("mac-codex")
        now = time.time()
        with self.store._lock:
            self.store._conn.execute(
                "INSERT INTO seat_instances (agent_id, instance_id, alias, platform,"
                " state, healthy, accepting, last_seen, created_at, updated_at)"
                " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                (jitter_id, "mac-codex-bridge", "Mac", "macos",
                 "online", 1, 1, now - 90.0, now - 90.0, now - 90.0),
            )
            self.store._conn.commit()
        res_unknown = self.store.seat_instances(jitter_id)
        self.assertEqual(res_unknown["presence"]["state"], "unknown")
        self.assertEqual(res_unknown["presence"]["activity_state"], "reconnecting")
        self.assertFalse(res_unknown["presence"]["accepting"])
        self.assertFalse(res_unknown["presence"]["dispatchable"])

        # 4. Explicit unregister with no fresh polls/posts -> offline
        unreg_id = self._new_agent("unreg-seat")
        self.store.seat_register(unreg_id, "temp-bridge", alias="Tmp", platform="linux")
        self.store.seat_unregister(unreg_id, "temp-bridge")
        res_offline = self.store.seat_instances(unreg_id)
        self.assertEqual(res_offline["presence"]["state"], "offline")
        self.assertFalse(res_offline["presence"]["accepting"])
        self.assertFalse(res_offline["presence"]["dispatchable"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
