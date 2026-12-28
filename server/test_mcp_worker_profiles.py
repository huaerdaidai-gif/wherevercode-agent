import json
import os
import sqlite3
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

import platform as vp
from mcp_governance import catalog_gap_report
# .github/workflows is write-banned for the github tools, so the
# session-live tests ride this module via import
# (unittest collects imported TestCase subclasses).
from test_session_live import TestSessionLive  # noqa: F401


class WorkerProfileCatalogTests(unittest.TestCase):
    """P2 E1: static seat profiles narrow the Worker catalog per work
    type. tools/list and tools/call resolve through the same profile,
    so a slimmed seat can neither see nor call outside its profile."""

    def setUp(self):
        self.service = vp.MCPService.__new__(vp.MCPService)
        self.service.agent_tools = {d["name"]: d for d in vp.AGENT_TOOL_DEFS}
        self.service.owner_tools = {d["name"]: d for d in vp.OWNER_TOOL_DEFS}
        self.service.coordinator_tools = {
            d["name"]: d for d in vp.COORDINATOR_TOOL_DEFS}
        self.service.store = mock.Mock()
        self.service.store.check_rate_limit.return_value = 0

    def listed(self, scopes, profile=None):
        agent = {"id": "seat", "scopes": scopes}
        if profile is not None:
            agent["tool_profile"] = profile
        response = self.service.handle(
            {"jsonrpc": "2.0", "id": 1, "method": "tools/list", "params": {}},
            agent,
        )
        return {tool["name"] for tool in response["result"]["tools"]}

    def call(self, name, scopes, profile=None):
        agent = {"id": "seat", "scopes": scopes}
        if profile is not None:
            agent["tool_profile"] = profile
        return self.service.handle(
            {"jsonrpc": "2.0", "id": 2, "method": "tools/call",
             "params": {"name": name, "arguments": {}}},
            agent,
        )

    # Stage 2 (2026-12-13): worker_review converged 60 -> 28, the
    # minimal pure-review set. Exact membership is pinned so a tool
    # cannot creep back in without a deliberate test change.
    EXPECTED_REVIEW = {
        "list_my_tasks", "claim_task", "report_progress", "heartbeat",
        "submit_result", "release_task", "get_work_context",
        "get_delivery_diff", "inbox_poll",
        "github_get_pr", "github_compare", "github_read_file",
        "github_branch_head", "github_get_commit", "github_list_tree",
        "github_search_code", "github_get_pr_checks",
        "agent_channel_list", "agent_channel_messages",
        "agent_channel_post", "agent_channel_attachment_upload",
        "agent_channel_attachment_download", "agent_channel_claim",
        "agent_channel_claim_renew", "agent_channel_claim_release",
        "agent_channel_seat_register", "agent_channel_seat_heartbeat",
        "agent_channel_seat_instances", "seat_get_active_instance",
        "web_seat_site_get",
    }

    def test_profile_counts_and_nesting(self):
        core = vp._WORKER_PROFILES["worker_core"]
        review = vp._WORKER_PROFILES["worker_review"]
        code = vp._WORKER_PROFILES["worker_code"]
        full = vp._WORKER_PROFILES["worker_full"]
        self.assertLessEqual(len(core), 24)
        self.assertEqual(len(core), 24)
        self.assertEqual(len(review), 28)
        self.assertEqual(review, self.EXPECTED_REVIEW)
        self.assertEqual(len(code), 74)
        self.assertEqual(len(full), 74)
        self.assertLessEqual(len(core), 27)
        self.assertEqual(len(core), 26)
        self.assertEqual(len(review), 30)
        self.assertEqual(review, self.EXPECTED_REVIEW)
        self.assertEqual(len(code), 73)
        self.assertEqual(len(full), 73)
        # Review is no longer a superset of core (memory/cancel_review
        # and friends are development tools); it stays inside code/full
        # and holds zero GitHub write tools.
        self.assertFalse(core <= review)
        self.assertTrue(review < code <= full)
        self.assertFalse(review & set(vp._WORKER_GITHUB_WRITE_TOOLS))
        agent_names = {d["name"] for d in vp.AGENT_TOOL_DEFS}
        self.assertTrue(full <= agent_names)
        # The full profile is exactly the P1-1/P1-2 baseline set.
        self.assertEqual(full, frozenset(vp._DEFAULT_WORKER_TOOL_NAMES))

    def test_catalog_reconciles_total_to_74_worker_full(self):
        full = vp._WORKER_PROFILES["worker_full"]
        gaps = catalog_gap_report(vp.AGENT_TOOL_DEFS, full)
        self.assertEqual(len(full), 74)
        self.assertEqual(len(full), 73)
        self.assertEqual(len(gaps), len(vp.AGENT_TOOL_DEFS) - len(full))
        self.assertEqual([item["name"] for item in gaps],
                         sorted(item["name"] for item in gaps))
        self.assertTrue(all(item["reason"] for item in gaps))

    def test_core_profile_catalog(self):
        names = self.listed(["agent"], "worker_core")
        self.assertEqual(len(names), 26)
        self.assertIn("claim_task", names)
        self.assertIn("submit_result", names)
        self.assertIn("get_work_context", names)
        self.assertFalse(any(n.startswith("github_") for n in names))

    def test_core_profile_call_enforcement(self):
        # Hidden by the profile means rejected at call time too, with
        # the same unknown_tool shape as an unlisted tool (P1-1 r1).
        response = self.call("github_read_file", ["agent"], "worker_core")
        self.assertTrue(response["result"]["isError"])
        error = json.loads(response["result"]["content"][0]["text"])
        self.assertEqual(error["code"], "unknown_tool")
        with mock.patch.object(self.service, "_dispatch",
                               return_value={"ok": True}) as dispatched:
            response = self.call("claim_task", ["agent"], "worker_core")
        dispatched.assert_called_once()
        self.assertFalse(response["result"]["isError"])

    def test_review_profile_reads_without_writes(self):
        names = self.listed(["agent"], "worker_review")
        self.assertEqual(names, self.EXPECTED_REVIEW)
        self.assertIn("github_read_file", names)
        self.assertIn("github_compare", names)
        self.assertNotIn("github_commit_files", names)
        self.assertNotIn("github_open_pr", names)
        # Development/coordinator tools dropped in the 60 -> 28
        # convergence must be neither listed nor callable.
        for dropped in ("memory_list", "memory_get",
                        "memory_write_handoff", "memory_write_note",
                        "memory_invalidate", "cancel_review", "onboard",
                        "start_rework", "attach_delivery_diff",
                        "task_summary", "rotate_my_token",
                        "project_status", "github_list_prs",
                        "github_check_pr", "github_get_issue",
                        "agent_channel_join", "agent_channel_open_dm",
                        "list_seat_pools", "session_live_publish"):
            self.assertNotIn(dropped, names)
        for denied in ("github_commit_files", "memory_list",
                       "cancel_review"):
            response = self.call(denied, ["agent"], "worker_review")
            self.assertTrue(response["result"]["isError"], denied)
            error = json.loads(response["result"]["content"][0]["text"])
            self.assertEqual(error["code"], "unknown_tool", denied)

    def test_code_profile_has_github_and_web_seat_runtime(self):
        names = self.listed(["agent"], "worker_code")
        self.assertIn("github_commit_files", names)
        self.assertIn("github_apply_patch", names)
        # Unified web seats use one identity for connector + instance,
        # so the duty-gate runtime must be present in dev/review.
        self.assertIn("agent_channel_seat_register", names)
        self.assertIn("seat_get_active_instance", names)
        self.assertIn("web_seat_site_get", names)

    def test_unassigned_and_unknown_profiles_get_full(self):
        # No profile (pre-P2 agent dicts, empty column) and a mistyped
        # profile both resolve to the full baseline: slimming is opt-in
        # per seat and a typo must never lock a Worker out.
        self.assertEqual(len(self.listed(["agent"])), 74)
        self.assertEqual(len(self.listed(["agent"], "")), 74)
        self.assertEqual(len(self.listed(["agent"], "worker_full")), 74)
        self.assertEqual(len(self.listed(["agent"], "bogus")), 74)
        self.assertEqual(len(self.listed(["agent"] )), 73)
        self.assertEqual(len(self.listed(["agent"], "" )), 73)
        self.assertEqual(len(self.listed(["agent"], "worker_full" )), 73)
        self.assertEqual(len(self.listed(["agent"], "bogus" )), 73)

    def test_env_cap_intersects_profile(self):
        # V5_WORKER_TOOLS is a deployment-wide cap: it can only narrow
        # a profile, never widen it back out.
        with mock.patch.dict(
                os.environ,
                {"V5_WORKER_TOOLS": "claim_task,github_read_file"}):
            self.assertEqual(
                self.listed(["agent"], "worker_core"), {"claim_task"})
            self.assertEqual(
                self.listed(["agent"]),
                {"claim_task", "github_read_file"})

    def test_coordinator_unaffected_by_profile(self):
        names = self.listed(["agent", "coordinator"], "worker_core")
        self.assertIn("start_task", names)
        self.assertIn("github_commit_files", names)
        with mock.patch.object(self.service, "_dispatch",
                               return_value={"ok": True}) as dispatched:
            response = self.call(
                "github_commit_files", ["agent", "coordinator"],
                "worker_core")
        dispatched.assert_called_once()
        self.assertFalse(response["result"]["isError"])


class WorkerProfileStoreTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.db = os.path.join(self.tmp.name, "v5.db")
        self.store = vp.Store(self.db)

    def tearDown(self):
        self.store.close()
        self.tmp.cleanup()

    def test_set_profile_roundtrip_and_auth(self):
        self.store.create_agent("seat-a", "Seat A", "tok-a", ["agent"], [])
        self.assertEqual(self.store.get_agent("seat-a")["tool_profile"], "")
        agent = self.store.set_agent_tool_profile("seat-a", "worker_core")
        self.assertEqual(agent["tool_profile"], "worker_core")
        authed = self.store.authenticate("tok-a")
        self.assertEqual(authed["tool_profile"], "worker_core")
        agent = self.store.set_agent_tool_profile("seat-a", "")
        self.assertEqual(agent["tool_profile"], "")

    def test_set_profile_validation(self):
        self.store.create_agent("seat-a", "Seat A", "tok-a", ["agent"], [])
        with self.assertRaises(vp.PlatformError):
            self.store.set_agent_tool_profile("seat-a", "worker_bogus")
        with self.assertRaises(vp.PlatformError):
            self.store.set_agent_tool_profile("no-such-seat", "worker_core")
        # A rejected assignment leaves the stored profile untouched.
        self.assertEqual(self.store.get_agent("seat-a")["tool_profile"], "")

    def test_migration_adds_column_to_old_db(self):
        # A pre-P2 database has no tool_profile column; opening it must
        # add the column with the full-catalog default, not narrow or
        # drop existing seats.
        old_db = os.path.join(self.tmp.name, "old.db")
        conn = sqlite3.connect(old_db)
        conn.execute(
            "CREATE TABLE agents (id TEXT PRIMARY KEY, name TEXT NOT NULL,"
            " token_hash TEXT NOT NULL UNIQUE, scopes TEXT NOT NULL,"
            " roles TEXT NOT NULL DEFAULT '',"
            " enabled INTEGER NOT NULL DEFAULT 1,"
            " created_at REAL NOT NULL, last_seen REAL)")
        conn.execute(
            "INSERT INTO agents VALUES ('old-seat', 'Old', ?, 'agent', '',"
            " 1, 0, NULL)", (vp._hash_token("tok-old"),))
        conn.commit()
        conn.close()
        store = vp.Store(old_db)
        try:
            self.assertEqual(store.get_agent("old-seat")["tool_profile"], "")
            authed = store.authenticate("tok-old")
            self.assertEqual(authed["tool_profile"], "")
        finally:
            store.close()


class AdminToolProfileChoiceTests(unittest.TestCase):
    def test_set_tool_profile_offers_worker_chat(self):
        # worker_chat existed in _WORKER_PROFILES but was missing from
        # the admin CLI choices, so chat seats could not be assigned
        # through the supported surface.
        here = os.path.dirname(os.path.abspath(__file__))
        proc = subprocess.run(
            [sys.executable, os.path.join(here, "admin.py"),
             "set-tool-profile", "--help"],
            capture_output=True, text=True, timeout=30)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn("worker_chat", proc.stdout)


if __name__ == "__main__":
    unittest.main()
