# Tests for WhereverCode MCP read-only composite tools:
#   - github_check_pr (with 403 -> workflow-runs graceful degradation)
#   - task_summary
#   - project_status
# All GitHub HTTP calls are mocked at platform._github_http; no real
# network or real credentials are used.
import json
import os
import unittest
from unittest import mock

import platform as vp
from test_platform import ServerMixin

AGENT_REPO = "huaerdaidai-gif/wherevercode-agent"
PLATFORM_REPO = "huaerdaidai-gif/wherevercode-v5-platform"
FAKE_CREDENTIAL = "fake-composite-test-credential"
HEAD_SHA = "a" * 40
OLD_SHA = "b" * 40
MAIN_SHA = "9645ca17" + "0" * 32
RATE_INFO = {"remaining": 4980, "reset": 1796620000}


class FakeCompositeGitHub:
    """Configurable mock for platform._github_http."""

    def __init__(self):
        self.calls = []
        self.pr_payload = {
            "number": 15,
            "title": "feat(mcp): composite tools",
            "state": "open",
            "draft": False,
            "merged": False,
            "mergeable": True,
            "user": {"login": "agy-bot"},
            "head": {"ref": "feat/mcp-composite-20261207", "sha": HEAD_SHA},
            "base": {"ref": "main"},
            "body": "Add read-only composite tools.",
            "additions": 120,
            "deletions": 5,
            "changed_files": 2,
            "created_at": "2026-12-07T02:00:00Z",
            "updated_at": "2026-12-07T03:00:00Z",
            "html_url": f"https://github.com/{PLATFORM_REPO}/pull/15",
        }
        self.pr_files = [
            {"filename": "platform.py", "status": "modified",
             "additions": 100, "deletions": 5, "changes": 105},
        ]
        self.check_runs_error = None
        self.check_runs = [
            {"name": "Python Unit Tests", "status": "completed",
             "conclusion": "success",
             "started_at": "2026-12-07T03:01:00Z",
             "completed_at": "2026-12-07T03:02:00Z",
             "html_url": "https://example.invalid/check/1"},
        ]
        self.commit_status = {"state": "success"}
        self.workflow_runs_error = None
        self.workflow_runs = [
            {"id": 901, "name": "CI",
             "head_branch": "feat/mcp-composite-20261207",
             "head_sha": HEAD_SHA,
             "status": "completed", "conclusion": "success",
             "event": "pull_request",
             "created_at": "2026-12-07T03:01:00Z",
             "html_url": "https://example.invalid/actions/runs/901"},
            {"id": 900, "name": "CI",
             "head_branch": "feat/mcp-composite-20261207",
             "head_sha": OLD_SHA,
             "status": "completed", "conclusion": "failure",
             "event": "push",
             "created_at": "2026-12-07T02:30:00Z",
             "html_url": "https://example.invalid/actions/runs/900"},
        ]
        self.review_comments = [
            {"id": 101, "user": {"login": "xiaodou"},
             "body": "Looks clean, check 403 fallback.",
             "created_at": "2026-12-07T03:05:00Z",
             "html_url": "https://example.invalid/review/101",
             "path": "platform.py", "line": 7650,
             "in_reply_to_id": None},
        ]
        self.issue_comments = [
            {"id": 202, "user": {"login": "manus"},
             "body": "A" * 350,
             "created_at": "2026-12-07T03:10:00Z",
             "html_url": "https://example.invalid/issue/202"},
        ]
        self.open_prs = [
            {"number": 15, "title": "feat(mcp): composite tools",
             "state": "open", "draft": False,
             "user": {"login": "agy-bot"},
             "head": {"ref": "feat/mcp-composite-20261207", "sha": HEAD_SHA},
             "base": {"ref": "main"},
             "created_at": "2026-12-07T02:00:00Z",
             "updated_at": "2026-12-07T03:00:00Z",
             "html_url": f"https://github.com/{PLATFORM_REPO}/pull/15"},
        ]
        self.closed_prs = [
            {"number": 14, "title": "fix(mcp): secret scan",
             "state": "closed",
             "user": {"login": "agy-bot"},
             "head": {"ref": "feat/secretfix"}, "base": {"ref": "main"},
             "merged_at": "2026-12-07T01:30:00Z",
             "merge_commit_sha": "1" * 40,
             "html_url": f"https://github.com/{PLATFORM_REPO}/pull/14"},
            {"number": 13, "title": "abandoned PR (closed not merged)",
             "state": "closed",
             "user": {"login": "someone"},
             "head": {"ref": "feat/abandoned"}, "base": {"ref": "main"},
             "merged_at": None,
             "merge_commit_sha": None,
             "html_url": f"https://github.com/{PLATFORM_REPO}/pull/13"},
            {"number": 12, "title": "feat(mcp): github tools strengthen",
             "state": "closed",
             "user": {"login": "agy-bot"},
             "head": {"ref": "feat/gh-strengthen"}, "base": {"ref": "main"},
             "merged_at": "2026-12-07T00:45:00Z",
             "merge_commit_sha": "2" * 40,
             "html_url": f"https://github.com/{PLATFORM_REPO}/pull/12"},
            {"number": 11, "title": "feat(mcp): earlier merged",
             "state": "closed",
             "user": {"login": "agy-bot"},
             "head": {"ref": "feat/earlier"}, "base": {"ref": "main"},
             "merged_at": "2026-12-06T22:00:00Z",
             "merge_commit_sha": "3" * 40,
             "html_url": f"https://github.com/{PLATFORM_REPO}/pull/11"},
        ]

    def __call__(self, method, path, credential, payload=None):
        self.calls.append((method, path, payload))
        if credential != FAKE_CREDENTIAL:
            raise AssertionError("expected mocked V5_GITHUB_TOKEN")
        vp._LAST_RATE_INFO.update(RATE_INFO)
        if method == "GET" and "/git/ref/heads/" in path:
            return {"object": {"sha": MAIN_SHA, "type": "commit"}}, RATE_INFO
        if method == "GET" and "/check-runs" in path:
            if self.check_runs_error is not None:
                raise self.check_runs_error
            return {"total_count": len(self.check_runs),
                    "check_runs": list(self.check_runs)}, RATE_INFO
        if method == "GET" and path.endswith("/status"):
            return dict(self.commit_status), RATE_INFO
        if method == "GET" and "/actions/runs" in path:
            if self.workflow_runs_error is not None:
                raise self.workflow_runs_error
            return {"total_count": len(self.workflow_runs),
                    "workflow_runs": list(self.workflow_runs)}, RATE_INFO
        if method == "GET" and "/pulls/" in path and "/comments" in path:
            return list(self.review_comments), RATE_INFO
        if method == "GET" and "/issues/" in path and "/comments" in path:
            return list(self.issue_comments), RATE_INFO
        if method == "GET" and "/pulls/" in path and "/files" in path:
            return list(self.pr_files), RATE_INFO
        if method == "GET" and "/pulls/" in path:
            return dict(self.pr_payload), RATE_INFO
        if method == "GET" and "/pulls?" in path:
            if "state=closed" in path:
                return list(self.closed_prs), RATE_INFO
            return list(self.open_prs), RATE_INFO
        raise AssertionError(f"unexpected GitHub call: {method} {path}")


class CompositeToolsBase(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        _, self.owner_tok = self.make_owner()
        self.seat_id, self.seat_tok = self.make_agent(scope="agent",
                                                      name="Worker",
                                                      roles=("dev",))
        self.other_id, self.other_tok = self.make_agent(scope="agent",
                                                        name="Reviewer",
                                                        roles=("dev", "review"))
        self.fake = FakeCompositeGitHub()
        patcher = mock.patch.object(vp, "_github_http", self.fake)
        patcher.start()
        self.addCleanup(patcher.stop)
        env = mock.patch.dict(os.environ, {
            "V5_GITHUB_TOKEN": FAKE_CREDENTIAL,
            "V5_GITHUB_WRITES_ENABLED": "0",
            "V5_GITHUB_REPOS": AGENT_REPO + "," + PLATFORM_REPO,
        })
        env.start()
        self.addCleanup(env.stop)

    def tearDown(self):
        self.stop_server()

    def call(self, name, arguments=None, token=None):
        tok = token or self.seat_tok
        status, body = self.client.rpc(
            "tools/call",
            {"name": name, "arguments": arguments or {}},
            token=tok,
        )
        res = body["result"]
        text = res["content"][0]["text"]
        if res.get("isError"):
            return True, text
        self.assertEqual(status, 200)
        return False, json.loads(text)

    def _start_task(self, project_id, title, agent_id=None, reviewer_id=None):
        is_err, res = self.call(
            "start_task",
            {"project_id": project_id, "title": title, "goal": "do " + title,
             "agent": agent_id or self.seat_id,
             "reviewer": reviewer_id or self.other_id},
            token=self.owner_tok,
        )
        self.assertFalse(is_err, res)
        return res["task"]["task_id"]


class TestCompositeToolRegistrationAndFences(CompositeToolsBase):
    def test_three_tools_registered_and_read_only(self):
        names = {d["name"] for d in vp.AGENT_TOOL_DEFS}
        for name in ("github_check_pr", "task_summary", "project_status"):
            self.assertIn(name, names)
            self.assertNotIn(name, vp._GITHUB_WRITE_TOOLS)
        self.assertFalse(any("merge" in n for n in names))
        _, listing = self.client.rpc("tools/list", token=self.seat_tok)
        listed = {t["name"] for t in listing["result"]["tools"]}
        for name in ("github_check_pr", "task_summary", "project_status"):
            self.assertIn(name, listed)

    def test_works_when_writes_disabled(self):
        # V5_GITHUB_WRITES_ENABLED is "0" in setUp; all 3 read-only tools succeed.
        is_err, res = self.call("github_check_pr",
                                {"repo": PLATFORM_REPO, "pr_number": 15})
        self.assertFalse(is_err, res)
        is_err, res = self.call("task_summary", {})
        self.assertFalse(is_err, res)
        is_err, res = self.call("project_status", {"repo": PLATFORM_REPO})
        self.assertFalse(is_err, res)

    def test_repo_whitelist_enforced(self):
        for tool, args in (
            ("github_check_pr", {"repo": "evil/repo", "pr_number": 1}),
            ("project_status", {"repo": "evil/repo"}),
        ):
            is_err, msg = self.call(tool, args)
            self.assertTrue(is_err, tool)
            self.assertIn("白名单", msg)
        self.assertEqual(self.fake.calls, [])

    def test_token_missing_fails_closed(self):
        with mock.patch.dict(os.environ, {"V5_GITHUB_TOKEN": ""}):
            for tool, args in (
                ("github_check_pr", {"repo": PLATFORM_REPO, "pr_number": 15}),
                ("project_status", {"repo": PLATFORM_REPO}),
            ):
                is_err, msg = self.call(tool, args)
                self.assertTrue(is_err, tool)
                self.assertIn("V5_GITHUB_TOKEN", msg)
        self.assertEqual(self.fake.calls, [])

    def test_audit_logging_for_github_composite_tools(self):
        with self.assertLogs("wherevercode-platform", level="INFO") as logs:
            is_err, _ = self.call("github_check_pr",
                                  {"repo": PLATFORM_REPO, "pr_number": 15})
            self.assertFalse(is_err)
            is_err, _ = self.call("project_status", {"repo": PLATFORM_REPO})
            self.assertFalse(is_err)
        joined = "\n".join(logs.output)
        self.assertIn("tool=github_check_pr", joined)
        self.assertIn("tool=project_status", joined)
        self.assertNotIn(FAKE_CREDENTIAL, joined)


class TestGithubCheckPr(CompositeToolsBase):
    def test_happy_path_aggregates_pr_checks_comments_and_readiness(self):
        is_err, res = self.call("github_check_pr",
                                {"repo": PLATFORM_REPO, "pr_number": 15})
        self.assertFalse(is_err, res)
        self.assertEqual(res["repo"], PLATFORM_REPO)
        self.assertEqual(res["pr_number"], 15)
        self.assertEqual(res["pr"]["state"], "open")
        self.assertEqual(res["pr"]["head_sha"], HEAD_SHA)
        self.assertEqual(res["checks"]["source"], "check_runs")
        self.assertFalse(res["checks"]["degraded"])
        self.assertIsNone(res["checks"]["degraded_reason"])
        self.assertEqual(res["checks"]["conclusion"], "success")
        self.assertEqual(res["checks"]["summary"]["passed"], 1)
        self.assertEqual(res["comments"]["total"], 2)
        self.assertEqual(res["comments"]["total_review_comments"], 1)
        self.assertEqual(res["comments"]["total_issue_comments"], 1)
        self.assertEqual(res["comments"]["participants"], ["manus", "xiaodou"])
        # Most recent comment first, and long body truncated to preview.
        self.assertEqual(res["comments"]["recent"][0]["user"], "manus")
        self.assertTrue(res["comments"]["recent"][0]["body_preview"].endswith("..."))
        self.assertTrue(res["merge_readiness"]["ready"])
        self.assertEqual(res["merge_readiness"]["blockers"], [])
        self.assertEqual(res["rate_limit"], RATE_INFO)

    def test_403_on_check_runs_degrades_gracefully_to_workflow_runs(self):
        err_403 = vp.PlatformError("GitHub API 返回 403：Resource not accessible",
                             502, "github_api_error")
        err_403.upstream_status = 403
        self.fake.check_runs_error = err_403

        is_err, res = self.call("github_check_pr",
                                {"repo": PLATFORM_REPO, "pr_number": 15})
        self.assertFalse(is_err, res)
        self.assertEqual(res["checks"]["source"], "workflow_runs")
        self.assertTrue(res["checks"]["degraded"])
        self.assertEqual(res["checks"]["degraded_reason"],
                         "check_runs_403_fallback_to_workflow_runs")
        # Only the workflow run matching HEAD_SHA is included (OLD_SHA failure ignored).
        self.assertEqual(res["checks"]["total"], 1)
        self.assertEqual(res["checks"]["items"][0]["id"], 901)
        self.assertEqual(res["checks"]["conclusion"], "success")
        self.assertTrue(res["merge_readiness"]["ready"])
        self.assertEqual(res["comments"]["total"], 2)

    def test_double_403_degrades_to_unavailable_without_error(self):
        err_403 = vp.PlatformError("GitHub API 返回 403：Forbidden",
                             502, "github_api_error")
        err_403.upstream_status = 403
        self.fake.check_runs_error = err_403
        self.fake.workflow_runs_error = err_403

        is_err, res = self.call("github_check_pr",
                                {"repo": PLATFORM_REPO, "pr_number": 15})
        self.assertFalse(is_err, res)
        self.assertEqual(res["checks"]["source"], "unavailable")
        self.assertTrue(res["checks"]["degraded"])
        self.assertEqual(res["checks"]["conclusion"], "unknown")
        self.assertFalse(res["merge_readiness"]["ready"])
        self.assertIn("ci_unknown", res["merge_readiness"]["blockers"])

    def test_non_403_error_still_surfaces(self):
        err_500 = vp.PlatformError("GitHub API 返回 500：Internal",
                             502, "github_api_error")
        err_500.upstream_status = 500
        self.fake.check_runs_error = err_500

        is_err, msg = self.call("github_check_pr",
                                {"repo": PLATFORM_REPO, "pr_number": 15})
        self.assertTrue(is_err)
        self.assertIn("500", msg)

    def test_merge_readiness_blockers(self):
        self.fake.pr_payload["draft"] = True
        self.fake.pr_payload["mergeable"] = False
        self.fake.check_runs = [
            {"name": "ci", "status": "completed", "conclusion": "failure",
             "started_at": "2026-12-07T03:01:00Z",
             "completed_at": "2026-12-07T03:02:00Z",
             "html_url": "https://example.invalid/check/2"},
        ]
        is_err, res = self.call("github_check_pr",
                                {"repo": PLATFORM_REPO, "pr_number": 15})
        self.assertFalse(is_err, res)
        self.assertFalse(res["merge_readiness"]["ready"])
        blockers = set(res["merge_readiness"]["blockers"])
        self.assertTrue({"draft", "merge_conflict", "ci_failure"}.issubset(blockers))


class TestTaskSummary(CompositeToolsBase):
    def test_groups_all_active_states_and_isolates_seats(self):
        p1 = "proj-alpha"
        p2 = "proj-beta"
        t_queued = self._start_task(p1, "Queued Task")
        t_claimed = self._start_task(p1, "Claimed Task")
        t_review = self._start_task(p1, "In-Review Task")
        t_decision = self._start_task(p2, "Needs-Decision Task")
        t_done = self._start_task(p1, "Done Task")
        t_other = self._start_task(p1, "Other Seat Task",
                                   agent_id=self.other_id,
                                   reviewer_id=self.seat_id)

        # Claim t_claimed
        is_err, _ = self.call("claim_task", {"task_id": t_claimed})
        self.assertFalse(is_err)

        # Move t_review to reviewing, t_decision to needs_decision, t_done to done
        self.store._conn.execute(
            "UPDATE tasks SET state=? WHERE task_id=?",
            (vp.REVIEWING, t_review))
        self.store._conn.execute(
            "UPDATE tasks SET state=? WHERE task_id=?",
            (vp.NEEDS_DECISION, t_decision))
        self.store._conn.execute(
            "UPDATE tasks SET state=? WHERE task_id=?",
            (vp.DONE, t_done))
        self.store._conn.commit()

        is_err, res = self.call("task_summary", {})
        self.assertFalse(is_err, res)
        self.assertEqual(res["agent_name"], "Worker")
        self.assertEqual(res["total"], 4)
        self.assertEqual(res["actionable"], 2)
        self.assertEqual(res["counts"], {
            "pending_claim": 1,
            "in_progress": 1,
            "in_review": 1,
            "awaiting_decision": 1,
        })
        self.assertEqual(res["groups"]["pending_claim"][0]["task_id"], t_queued)
        claimed_item = res["groups"]["in_progress"][0]
        self.assertEqual(claimed_item["task_id"], t_claimed)
        self.assertEqual(claimed_item["title"], "Claimed Task")
        self.assertEqual(claimed_item["state"], "claimed")
        self.assertEqual(claimed_item["round"], 1)
        self.assertIsNotNone(claimed_item["lease_until"])
        self.assertGreater(claimed_item["lease_remaining_seconds"], 0)
        self.assertEqual(res["groups"]["in_review"][0]["task_id"], t_review)
        self.assertEqual(res["groups"]["awaiting_decision"][0]["task_id"], t_decision)

        # Done task and other seat's task must not appear.
        all_ids = {item["task_id"]
                   for grp in res["groups"].values() for item in grp}
        self.assertNotIn(t_done, all_ids)
        self.assertNotIn(t_other, all_ids)

        # Filter by project_id
        is_err, filtered = self.call("task_summary", {"project_id": p2})
        self.assertFalse(is_err, filtered)
        self.assertEqual(filtered["project_id"], p2)
        self.assertEqual(filtered["total"], 1)
        self.assertEqual(filtered["counts"]["awaiting_decision"], 1)


class TestProjectStatus(CompositeToolsBase):
    def test_snapshot_defaults_and_merges_filter(self):
        proj_id = "proj-main"
        # Create one queued and one claimed task for Manus.
        self._start_task(proj_id, "T1")
        t2 = self._start_task(proj_id, "T2")
        is_err, _ = self.call("claim_task", {"task_id": t2})
        self.assertFalse(is_err)

        is_err, res = self.call("project_status", {"recent_merged_limit": 2})
        self.assertFalse(is_err, res)
        self.assertEqual(res["repo"], PLATFORM_REPO)
        self.assertEqual(res["branch"], "main")
        self.assertEqual(res["main_head"]["sha"], MAIN_SHA)
        self.assertEqual(res["open_prs"]["count"], 1)
        self.assertEqual(res["open_prs"]["items"][0]["number"], 15)
        # Closed-but-unmerged PR #13 is excluded; sorted by merged_at desc; capped at 2.
        self.assertEqual(res["recent_merged_prs"]["count"], 2)
        self.assertEqual(
            [p["number"] for p in res["recent_merged_prs"]["items"]],
            [14, 12],
        )
        self.assertEqual(res["my_tasks"]["total"], 2)
        self.assertEqual(res["my_tasks"]["actionable"], 2)
        self.assertEqual(res["my_tasks"]["counts"]["pending_claim"], 1)
        self.assertEqual(res["my_tasks"]["counts"]["in_progress"], 1)
        self.assertEqual(res["rate_limit"], RATE_INFO)

    def test_invalid_recent_merged_limit_rejected(self):
        for bad in (0, 21, True, "5"):
            is_err, msg = self.call("project_status",
                                    {"recent_merged_limit": bad})
            self.assertTrue(is_err, f"expected error for {bad!r}")
            self.assertIn("recent_merged_limit", msg)


class TestCompositeMcpE2E(CompositeToolsBase):
    """Real MCP JSON-RPC 2.0 over HTTP E2E: one composite call checks a full PR."""

    def test_single_mcp_call_checks_pr_end_to_end(self):
        # 1. MCP initialize handshake
        status, init_body = self.client.rpc(
            "initialize", {"protocolVersion": "2024-11-05"})
        self.assertEqual(status, 200)
        self.assertIn("serverInfo", init_body["result"])

        # 2. MCP tools/list exposes all three composite tools
        status, list_body = self.client.rpc("tools/list", token=self.seat_tok)
        self.assertEqual(status, 200)
        tool_names = {t["name"] for t in list_body["result"]["tools"]}
        self.assertTrue(
            {"github_check_pr", "task_summary", "project_status"}.issubset(tool_names)
        )

        # 3. Single MCP tools/call to github_check_pr under 403 Checks degradation
        err_403 = vp.PlatformError("GitHub API 返回 403：Resource not accessible",
                             502, "github_api_error")
        err_403.upstream_status = 403
        self.fake.check_runs_error = err_403

        status, call_body = self.client.rpc(
            "tools/call",
            {"name": "github_check_pr",
             "arguments": {"repo": PLATFORM_REPO, "pr_number": 15}},
            token=self.seat_tok,
        )
        self.assertEqual(status, 200)
        result = call_body["result"]
        self.assertFalse(result.get("isError"))
        payload = json.loads(result["content"][0]["text"])
        self.assertEqual(payload["pr"]["number"], 15)
        self.assertEqual(payload["pr"]["state"], "open")
        self.assertTrue(payload["checks"]["degraded"])
        self.assertEqual(payload["checks"]["source"], "workflow_runs")
        self.assertEqual(payload["checks"]["conclusion"], "success")
        self.assertEqual(payload["comments"]["total"], 2)
        self.assertTrue(payload["merge_readiness"]["ready"])


if __name__ == "__main__":
    unittest.main()
