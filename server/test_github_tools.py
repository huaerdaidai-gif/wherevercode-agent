# Tests for the WhereverCode MCP GitHub tools (task 1493b073, 2026-12-07).
# The GitHub HTTP layer is faked at platform._github_http, so no
# real network and no real token are involved anywhere in this file.
import base64
import hashlib
import io
import json
import os
import unittest
import zipfile
from unittest import mock

import platform as vp
from test_platform import ServerMixin

# The protected CI workflow invokes this module explicitly. Import the CI-status
# test module here so unittest's module discovery executes its TestCase classes
# until the workflow command can be updated directly.
from test_mcp_ci_status import TestMcpCiStatus  # noqa: F401

AGENT_REPO = "huaerdaidai-gif/wherevercode-agent"
PLATFORM_REPO = "huaerdaidai-gif/wherevercode-v5-platform"
FAKE_CREDENTIAL = "fake-credential-for-tests-only"
HEAD_SHA = "a" * 40
OTHER_SHA = "d" * 40
TREE_SHA = "b" * 40
NEW_COMMIT_SHA = "c" * 40
RATE_INFO = {"remaining": 4999, "reset": 1796580000}

# The real transport, captured before setUp patches it.
_REAL_GITHUB_HTTP = vp._github_http


class FakeGitHub:
    """Routes (method, path) to canned GitHub API responses."""

    def __init__(self):
        self.calls = []
        self.file_text = "hello\n"
        self.tree_entries = []
        self.compare_patch = "+one line\n"

    def __call__(self, method, path, credential, payload=None):
        self.calls.append((method, path, payload))
        if credential != FAKE_CREDENTIAL:
            raise AssertionError("tool did not pass the env credential")
        vp._LAST_RATE_INFO.update(RATE_INFO)
        if method == "GET" and "/git/ref/heads/" in path:
            return {"object": {"sha": HEAD_SHA, "type": "commit"}}, RATE_INFO
        if method == "GET" and "/contents/" in path:
            if path.split("/contents/", 1)[1].startswith("somedir"):
                return [{"name": "x", "type": "file"}], RATE_INFO
            raw = self.file_text.encode("utf-8")
            return {"type": "file", "sha": "f" * 40, "size": len(raw),
                    "encoding": "base64",
                    "content": base64.b64encode(raw).decode("ascii")}, RATE_INFO
        if method == "GET" and "/check-runs" in path:
            return {"total_count": 1, "check_runs": [
                {"name": "ci", "status": "completed",
                 "conclusion": "success",
                 "started_at": "2026-12-07T00:00:00Z",
                 "completed_at": "2026-12-07T00:01:00Z",
                 "html_url": "https://example.invalid/run/1"}]}, RATE_INFO
        if method == "GET" and "/status" in path:
            return {"state": "success"}, RATE_INFO
        if method == "GET" and "/pulls/" in path and "/comments" in path:
            return [{"id": 1, "user": {"login": "alice"}, "body": "nit",
                     "created_at": "2026-12-07T00:00:00Z",
                     "html_url": "https://example.invalid/c/1",
                     "path": "x.py", "line": 3,
                     "in_reply_to_id": None}], RATE_INFO
        if method == "GET" and "/issues/" in path and "/comments" in path:
            return [{"id": 2, "user": {"login": "bob"}, "body": "lgtm",
                     "created_at": "2026-12-07T00:00:00Z",
                     "html_url": "https://example.invalid/c/2"}], RATE_INFO
        if method == "GET" and "/pulls/" in path and "/files" in path:
            return [{"filename": "x.py", "status": "modified",
                     "additions": 3, "deletions": 1,
                     "changes": 4}], RATE_INFO
        if method == "GET" and "/pulls/" in path:
            return {"number": 7, "head": {"sha": HEAD_SHA}}, RATE_INFO
        if method == "GET" and "/commits/" in path:
            return {"sha": HEAD_SHA,
                    "commit": {"tree": {"sha": TREE_SHA},
                               "message": "feat: thing",
                               "author": {"name": "Alice",
                                          "date": "2026-12-07T00:00:00Z"}},
                    "author": {"login": "alice"},
                    "stats": {"additions": 3, "deletions": 1, "total": 4},
                    "files": [{"filename": "x.py", "status": "modified",
                               "additions": 3, "deletions": 1,
                               "changes": 4}],
                    "parents": [{"sha": OTHER_SHA}],
                    "html_url": "https://example.invalid/c/1"}, RATE_INFO
        if method == "GET" and "/git/trees/" in path:
            return {"tree": self.tree_entries}, RATE_INFO
        if method == "GET" and "/compare/" in path:
            return {"status": "ahead", "ahead_by": 2, "behind_by": 0,
                    "total_commits": 2,
                    "files": [{"filename": "x.py",
                               "patch": self.compare_patch}]}, RATE_INFO
        if method == "POST" and path.endswith("/git/refs"):
            return {"ref": payload["ref"],
                    "object": {"sha": payload["sha"], "type": "commit"}}, RATE_INFO
        if method == "POST" and path.endswith("/git/blobs"):
            return {"sha": "d" * 40}, RATE_INFO
        if method == "POST" and path.endswith("/git/trees"):
            return {"sha": "e" * 40}, RATE_INFO
        if method == "POST" and path.endswith("/git/commits"):
            return {"sha": NEW_COMMIT_SHA}, RATE_INFO
        if method == "POST" and "/reviews" in path:
            return {"id": 9, "state": "COMMENTED",
                    "html_url": "https://example.invalid/r/9"}, RATE_INFO
        if method == "POST" and "/rerun-failed-jobs" in path:
            return {}, RATE_INFO
        if method == "POST" and path.endswith("/pulls"):
            return {"number": 7, "state": "open",
                    "html_url": "https://github.com/" + PLATFORM_REPO
                    + "/pull/7"}, RATE_INFO
        if method == "PATCH" and "/git/refs/heads/" in path:
            return {"ref": "refs/heads/x",
                    "object": {"sha": payload["sha"], "type": "commit"}}, RATE_INFO
        if method == "PATCH" and "/pulls/" in path:
            return {"number": 7, "state": "open",
                    "html_url": "https://example.invalid/pr/7",
                    "title": payload.get("title", "old")}, RATE_INFO
        if method == "GET" and "/search/code" in path:
            return {"total_count": 1, "items": [
                {"name": "platform.py", "path": "platform.py",
                 "sha": "f" * 40,
                 "html_url": "https://example.invalid/code/1"}]}, RATE_INFO
        if method == "GET" and "/actions/runs/" in path and "/jobs" in path:
            return {"total_count": 2, "jobs": [
                {"id": 101, "name": "lint", "status": "completed",
                 "conclusion": "success",
                 "started_at": "2026-12-07T00:00:00Z",
                 "completed_at": "2026-12-07T00:00:20Z",
                 "html_url": "https://example.invalid/job/101",
                 "steps": [{"number": 1, "name": "Checkout",
                            "status": "completed", "conclusion": "success"}]},
                {"id": 102, "name": "unit-tests", "status": "completed",
                 "conclusion": "failure",
                 "started_at": "2026-12-07T00:00:00Z",
                 "completed_at": "2026-12-07T00:01:00Z",
                 "html_url": "https://example.invalid/job/102",
                 "steps": [
                     {"number": 1, "name": "Checkout",
                      "status": "completed", "conclusion": "success"},
                     {"number": 2, "name": "Run pytest",
                      "status": "completed", "conclusion": "failure"}]}]}, RATE_INFO
        if method == "GET" and "/actions/runs/" in path:
            return {"id": 42, "name": "CI", "head_branch": "feat/x",
                    "head_sha": HEAD_SHA, "status": "completed",
                    "conclusion": "failure", "event": "push",
                    "run_attempt": 1,
                    "created_at": "2026-12-07T00:00:00Z",
                    "updated_at": "2026-12-07T00:01:00Z",
                    "html_url": "https://example.invalid/run/42"}, RATE_INFO
        if method == "GET" and "/actions/runs" in path:
            return {"total_count": 1, "workflow_runs": [
                {"id": 42, "name": "CI", "head_branch": "feat/x",
                 "head_sha": HEAD_SHA, "status": "completed",
                 "conclusion": "success", "event": "pull_request",
                 "created_at": "2026-12-07T00:00:00Z",
                 "html_url": "https://example.invalid/run/42"}]}, RATE_INFO
        if method == "GET" and "/commits?" in path:
            return [{"sha": HEAD_SHA,
                     "commit": {"message": "feat: thing\n\nbody",
                                "author": {"name": "Alice",
                                           "date": "2026-12-07T00:00:00Z"}},
                     "author": {"login": "alice"},
                     "html_url": "https://example.invalid/c/1"}], RATE_INFO
        if method == "GET" and "/pulls?" in path:
            return [{"number": 7, "title": "Add thing", "state": "open",
                     "draft": False, "user": {"login": "alice"},
                     "head": {"ref": "feat/x", "sha": HEAD_SHA},
                     "base": {"ref": "main"},
                     "created_at": "2026-12-07T00:00:00Z",
                     "updated_at": "2026-12-07T01:00:00Z",
                     "html_url": "https://example.invalid/pr/7"}], RATE_INFO
        if method == "GET" and "/issues?" in path:
            return [
                {"number": 3, "title": "Bug A", "state": "open",
                 "user": {"login": "alice"},
                 "labels": [{"name": "bug"}], "assignees": [],
                 "comments": 2, "created_at": "2026-12-07T00:00:00Z",
                 "updated_at": "2026-12-07T01:00:00Z",
                 "html_url": "https://example.invalid/i/3"},
                {"number": 7, "title": "PR disguised", "state": "open",
                 "user": {"login": "bob"}, "labels": [], "assignees": [],
                 "comments": 0, "created_at": "2026-12-07T00:00:00Z",
                 "updated_at": "2026-12-07T00:00:00Z",
                 "html_url": "https://example.invalid/i/7",
                 "pull_request": {
                     "url": "https://example.invalid/pr/7"}}], RATE_INFO
        if method == "GET" and "/issues/" in path:
            return {"number": 3, "title": "Bug A", "state": "open",
                    "body": "details here",
                    "user": {"login": "alice"},
                    "labels": [{"name": "bug"}], "assignees": [],
                    "comments": 2, "milestone": {"title": "v1"},
                    "created_at": "2026-12-07T00:00:00Z",
                    "updated_at": "2026-12-07T01:00:00Z",
                    "html_url": "https://example.invalid/i/3"}, RATE_INFO
        if method == "POST" and path.endswith("/issues"):
            return {"number": 11, "title": payload["title"],
                    "state": "open",
                    "html_url": "https://example.invalid/i/11"}, RATE_INFO
        if method == "POST" and "/comments" in path:
            return {"id": 55,
                    "html_url": "https://example.invalid/c/55",
                    "created_at": "2026-12-07T02:00:00Z"}, RATE_INFO
        if method == "GET" and path.startswith("/repos/") and path.count("/") == 3:
            return {"full_name": path[len("/repos/"):],
                    "default_branch": "main", "private": True}, RATE_INFO
        raise AssertionError("unexpected GitHub call: %s %s"
                             % (method, path))


class GitHubToolsBase(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.agent_id, self.agent = self.make_agent(name="ghdev")
        self.fake = FakeGitHub()
        with vp._GITHUB_READ_CACHE_LOCK:
            vp._GITHUB_READ_CACHE.clear()
            vp._GITHUB_READ_CACHE_BYTES = 0
        self._http_patch = mock.patch.object(vp, "_github_http", self.fake)
        self._http_patch.start()
        self.addCleanup(self._http_patch.stop)
        self._env_patch = mock.patch.dict(
            os.environ, {"V5_GITHUB_TOKEN": FAKE_CREDENTIAL,
                         "V5_GITHUB_WRITES_ENABLED": "1",
                         "V5_GITHUB_REPOS": AGENT_REPO + "," + PLATFORM_REPO})
        self._env_patch.start()
        self.addCleanup(self._env_patch.stop)

    def tearDown(self):
        self.stop_server()

    def call(self, name, args):
        _, is_err, res = self.client.tool_text(self.agent, name, args)
        return is_err, res

    @staticmethod
    def text(res):
        return res if isinstance(res, str) else json.dumps(
            res, ensure_ascii=False)


class TestWhitelistAndFailClosed(GitHubToolsBase):
    def test_read_tool_rejects_repo_outside_whitelist(self):
        is_err, res = self.call(
            "github_branch_head",
            {"repo": "someone-else/other-repo", "branch": "main"})
        self.assertTrue(is_err)
        self.assertIn("白名单", self.text(res))
        self.assertEqual(self.fake.calls, [])

    def test_write_tool_rejects_repo_outside_whitelist(self):
        is_err, res = self.call(
            "github_commit_files",
            {"repo": "someone-else/other-repo", "branch": "feat/x",
             "message": "m", "expected_head_sha": HEAD_SHA,
             "files": [{"path": "a.txt", "content": "hi"}]})
        self.assertTrue(is_err)
        self.assertIn("白名单", self.text(res))
        self.assertEqual(self.fake.calls, [])

    def test_open_pr_rejects_repo_outside_whitelist(self):
        is_err, res = self.call(
            "github_open_pr",
            {"repo": "huaerdaidai-gif/some-other-repo", "head": "feat/x",
             "base": "main", "title": "t"})
        self.assertTrue(is_err)
        self.assertIn("白名单", self.text(res))
        self.assertEqual(self.fake.calls, [])

    def test_missing_credential_fail_closed(self):
        os.environ.pop("V5_GITHUB_TOKEN", None)
        is_err, res = self.call(
            "github_branch_head", {"repo": AGENT_REPO, "branch": "main"})
        self.assertTrue(is_err)
        self.assertIn("V5_GITHUB_TOKEN", self.text(res))
        self.assertEqual(self.fake.calls, [])

    def test_missing_credential_fail_closed_for_write(self):
        os.environ.pop("V5_GITHUB_TOKEN", None)
        is_err, res = self.call(
            "github_create_branch",
            {"repo": AGENT_REPO, "branch": "feat/x", "from_ref": "main"})
        self.assertTrue(is_err)
        self.assertIn("V5_GITHUB_TOKEN", self.text(res))
        self.assertEqual(self.fake.calls, [])


class TestWriteCircuitBreaker(GitHubToolsBase):
    def test_write_tools_refused_when_breaker_off(self):
        os.environ.pop("V5_GITHUB_WRITES_ENABLED", None)
        for name, args in (
                ("github_create_branch",
                 {"repo": AGENT_REPO, "branch": "feat/x",
                  "from_ref": "main"}),
                ("github_commit_files",
                 {"repo": AGENT_REPO, "branch": "feat/x", "message": "m",
                  "expected_head_sha": HEAD_SHA,
                  "files": [{"path": "a.txt", "content": "hi"}]}),
                ("github_open_pr",
                 {"repo": AGENT_REPO, "head": "feat/x", "base": "main",
                  "title": "t"}),
                ("github_update_pr",
                 {"repo": AGENT_REPO, "pr_number": 7, "title": "new"}),
                ("github_create_pr_review",
                 {"repo": AGENT_REPO, "pr_number": 7, "event": "COMMENT",
                  "body": "x"}),
                ("github_rerun_workflow",
                 {"repo": AGENT_REPO, "run_id": 5})):
            is_err, res = self.call(name, args)
            self.assertTrue(is_err, name)
            self.assertIn("V5_GITHUB_WRITES_ENABLED", self.text(res), name)
        self.assertEqual(self.fake.calls, [])

    def test_read_tools_unaffected_when_breaker_off(self):
        os.environ.pop("V5_GITHUB_WRITES_ENABLED", None)
        is_err, res = self.call(
            "github_branch_head", {"repo": AGENT_REPO, "branch": "main"})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["sha"], HEAD_SHA)


class TestReadTools(GitHubToolsBase):
    def test_branch_head(self):
        is_err, res = self.call(
            "github_branch_head", {"repo": AGENT_REPO, "branch": "main"})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["sha"], HEAD_SHA)
        self.assertEqual(res["branch"], "main")

    def test_rate_limit_in_every_result(self):
        is_err, res = self.call(
            "github_branch_head", {"repo": AGENT_REPO, "branch": "main"})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["rate_limit"], RATE_INFO)

    def test_read_file_small(self):
        self.fake.file_text = "line one\nline two\n"
        is_err, res = self.call(
            "github_read_file",
            {"repo": AGENT_REPO, "path": "README.md", "ref": "main"})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["content"], "1: line one\n2: line two")
        self.assertEqual(res["total_lines"], 2)
        self.assertEqual(res["total_chars"], len("line one\nline two\n"))
        self.assertEqual(res["commit_sha"], HEAD_SHA)
        self.assertEqual(res["returned_range"], {"start_line": 1, "end_line": 2})
        self.assertFalse(res["truncated"])

    def test_read_file_pattern_with_context(self):
        self.fake.file_text = "alpha\nneedle one\nomega\n"
        is_err, res = self.call(
            "github_read_file", {"repo": AGENT_REPO, "path": "x.py",
                                "ref": "main", "pattern": "needle"})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["matches"], [2])
        self.assertEqual(res["content"], "1: alpha\n2: needle one\n3: omega")
        self.assertEqual(res["context_lines"], 3)

    def test_read_file_pattern_match_limit_is_labelled(self):
        self.fake.file_text = "hit\n" * 5
        with mock.patch.dict(os.environ, {"V5_GITHUB_READ_MAX_MATCHES": "2"}):
            is_err, res = self.call(
                "github_read_file", {"repo": AGENT_REPO, "path": "x.py",
                                    "ref": "main", "pattern": "hit",
                                    "context_lines": 0})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["match_count"], 5)
        self.assertEqual(res["matches"], [1, 2])
        self.assertTrue(res["truncated"])
        self.assertTrue(res["truncation_notice"])

    def test_read_file_outline_python_javascript_markdown(self):
        self.fake.file_text = "class Thing:\n    def run(self): pass\nfunction boot() {}\nclass Widget {}\n# Heading\n"
        is_err, res = self.call(
            "github_read_file", {"repo": AGENT_REPO, "path": "x.py",
                                "ref": "main", "outline": True})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["mode"], "outline")
        self.assertEqual(res["total_lines"], 5)
        self.assertEqual([s["name"] for s in res["symbols"]],
                         ["Thing", "run", "boot", "Widget", "Heading"])
        self.assertNotIn("content", res)

    def test_read_file_cache_hit_and_sha_invalidation(self):
        args = {"repo": AGENT_REPO, "path": "x.py", "ref": "main"}
        first_err, first = self.call("github_read_file", args)
        self.assertFalse(first_err, self.text(first))
        self.assertFalse(first["cache_hit"])
        content_calls = sum("/contents/" in call[1] for call in self.fake.calls)
        second_err, second = self.call("github_read_file", args)
        self.assertFalse(second_err, self.text(second))
        self.assertTrue(second["cache_hit"])
        self.assertEqual(content_calls,
                         sum("/contents/" in call[1] for call in self.fake.calls))
        with mock.patch.object(vp, "_github_resolve_commit_sha",
                               side_effect=[OTHER_SHA]):
            third_err, third = self.call("github_read_file", args)
        self.assertFalse(third_err, self.text(third))
        self.assertFalse(third["cache_hit"])
        self.assertEqual(content_calls + 1,
                         sum("/contents/" in call[1] for call in self.fake.calls))

    def test_read_file_truncation_is_labelled(self):
        self.fake.file_text = "x" * 5000
        is_err, res = self.call(
            "github_read_file",
            {"repo": PLATFORM_REPO, "path": "big.py", "ref": "main"})
        self.assertFalse(is_err, self.text(res))
        self.assertTrue(res["truncated"])
        self.assertTrue(res["line_truncated"])
        self.assertEqual(res["truncated_lines"], 1)
        self.assertEqual(res["total_chars"], 5000)
        self.assertEqual(res["total_lines"], 1)
        self.assertIn("[line truncated]", res["content"])
        self.assertEqual(
            res["returned_chars"],
            len("1: ") + vp.GITHUB_READ_MAX_LINE_CHARS
            + len(" [line truncated]"))

    def test_read_file_directory_rejected(self):
        is_err, res = self.call(
            "github_read_file",
            {"repo": AGENT_REPO, "path": "somedir", "ref": "main"})
        self.assertTrue(is_err)
        self.assertIn("github_list_tree", self.text(res))

    def test_list_tree_prefix_filter(self):
        self.fake.tree_entries = [
            {"path": "awm", "type": "tree", "sha": "1" * 40, "size": None},
            {"path": "awm/store.py", "type": "blob", "sha": "2" * 40,
             "size": 10},
            {"path": "docs/x.md", "type": "blob", "sha": "3" * 40,
             "size": 5},
        ]
        is_err, res = self.call(
            "github_list_tree",
            {"repo": PLATFORM_REPO, "ref": "main", "path": "awm"})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["total_entries"], 2)
        self.assertFalse(res["truncated"])
        self.assertEqual([e["path"] for e in res["entries"]],
                         ["awm", "awm/store.py"])

    def test_list_tree_truncation_is_labelled(self):
        self.fake.tree_entries = [
            {"path": "f%04d.py" % i, "type": "blob", "sha": "2" * 40,
             "size": 1}
            for i in range(vp.GITHUB_MAX_TREE_ENTRIES + 10)]
        is_err, res = self.call(
            "github_list_tree", {"repo": AGENT_REPO, "ref": "main"})
        self.assertFalse(is_err, self.text(res))
        self.assertTrue(res["truncated"])
        self.assertEqual(res["total_entries"],
                         vp.GITHUB_MAX_TREE_ENTRIES + 10)
        # The platform result envelope (6000 chars) trims the list
        # further; the tool-level cap is asserted exactly below.
        self.assertTrue(0 < len(res["entries"])
                        <= vp.GITHUB_MAX_TREE_ENTRIES)
        self.assertEqual(res["entries"][0]["path"], "f0000.py")

    def test_list_tree_exact_cap_direct(self):
        self.fake.tree_entries = [
            {"path": "f%04d.py" % i, "type": "blob", "sha": "2" * 40,
             "size": 1}
            for i in range(vp.GITHUB_MAX_TREE_ENTRIES + 10)]
        res = vp._github_list_tree(AGENT_REPO, "main", None,
                                   FAKE_CREDENTIAL)
        self.assertTrue(res["truncated"])
        self.assertEqual(res["returned_entries"],
                         vp.GITHUB_MAX_TREE_ENTRIES)
        self.assertEqual(len(res["entries"]), vp.GITHUB_MAX_TREE_ENTRIES)

    def test_compare_truncation_is_labelled(self):
        # 58832-char class diffs must come back whole (was cut at 4000).
        self.fake.compare_patch = "+y\n" * 20000
        is_err, res = self.call(
            "github_compare",
            {"repo": AGENT_REPO, "base": "main", "head": "feat/x"})
        self.assertFalse(is_err, self.text(res))
        self.assertFalse(res["truncated"])
        self.assertEqual(res["returned_chars"], res["total_chars"])
        self.assertGreater(res["total_chars"], 58832)
        self.assertIsNone(res["next_offset"])
        # Beyond the 100k window: labelled, paged via next_offset.
        self.fake.compare_patch = "+y\n" * 40000
        is_err, res = self.call(
            "github_compare",
            {"repo": AGENT_REPO, "base": "main", "head": "feat/x"})
        self.assertFalse(is_err, self.text(res))
        self.assertTrue(res["truncated"])
        self.assertEqual(res["returned_chars"], vp.GITHUB_COMPARE_MAX_CHARS)
        self.assertEqual(res["next_offset"], vp.GITHUB_COMPARE_MAX_CHARS)
        is_err, page2 = self.call(
            "github_compare",
            {"repo": AGENT_REPO, "base": "main", "head": "feat/x",
             "offset": res["next_offset"]})
        self.assertFalse(is_err, self.text(page2))
        self.assertFalse(page2["truncated"])
        self.assertEqual(res["returned_chars"] + page2["returned_chars"],
                         res["total_chars"])
        self.assertEqual(res["files_changed"], 1)
        self.assertEqual(res["ahead_by"], 2)

    def test_get_pr_checks(self):
        is_err, res = self.call(
            "github_get_pr_checks", {"repo": AGENT_REPO, "pr_number": 7})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["head_sha"], HEAD_SHA)
        self.assertEqual(res["state"], "success")
        self.assertEqual(res["total_checks"], 1)
        self.assertEqual(res["checks"][0]["name"], "ci")
        self.assertEqual(res["checks"][0]["conclusion"], "success")

    def test_list_pr_comments(self):
        is_err, res = self.call(
            "github_list_pr_comments",
            {"repo": AGENT_REPO, "pr_number": 7})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["total_review_comments"], 1)
        self.assertEqual(res["review_comments"][0]["user"], "alice")
        self.assertEqual(res["review_comments"][0]["path"], "x.py")
        self.assertEqual(res["total_issue_comments"], 1)
        self.assertEqual(res["issue_comments"][0]["user"], "bob")


class TestWriteTools(GitHubToolsBase):
    def test_create_branch_on_main_refused(self):
        for protected in ("main", "master"):
            is_err, res = self.call(
                "github_create_branch",
                {"repo": AGENT_REPO, "branch": protected,
                 "from_ref": "main"})
            self.assertTrue(is_err)
            self.assertIn("受保护分支", self.text(res))
        self.assertEqual(self.fake.calls, [])

    def test_create_branch_prefix_refused(self):
        for bad in ("feature/x", "hotfix/x", "release/1", "x"):
            is_err, res = self.call(
                "github_create_branch",
                {"repo": AGENT_REPO, "branch": bad, "from_ref": "main"})
            self.assertTrue(is_err, bad)
            self.assertIn("前缀", self.text(res), bad)
        self.assertEqual(self.fake.calls, [])

    def test_create_branch_ok(self):
        is_err, res = self.call(
            "github_create_branch",
            {"repo": AGENT_REPO, "branch": "feat/new-thing",
             "from_ref": "main"})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["branch"], "feat/new-thing")
        self.assertEqual(res["sha"], HEAD_SHA)
        posts = [c for c in self.fake.calls if c[0] == "POST"]
        self.assertEqual(len(posts), 1)
        self.assertEqual(posts[0][2]["ref"], "refs/heads/feat/new-thing")
        self.assertEqual(posts[0][2]["sha"], HEAD_SHA)

    def test_commit_files_to_main_refused(self):
        is_err, res = self.call(
            "github_commit_files",
            {"repo": AGENT_REPO, "branch": "main", "message": "m",
             "expected_head_sha": HEAD_SHA,
             "files": [{"path": "a.txt", "content": "hi"}]})
        self.assertTrue(is_err)
        self.assertIn("受保护分支", self.text(res))
        self.assertEqual(self.fake.calls, [])

    def test_commit_files_too_many_files_refused(self):
        files = [{"path": "f%02d.txt" % i, "content": "x"}
                 for i in range(vp.GITHUB_COMMIT_MAX_FILES + 1)]
        is_err, res = self.call(
            "github_commit_files",
            {"repo": AGENT_REPO, "branch": "feat/x", "message": "m",
             "expected_head_sha": HEAD_SHA, "files": files})
        self.assertTrue(is_err)
        self.assertIn("文件数上限", self.text(res))
        self.assertEqual(self.fake.calls, [])

    def test_commit_files_oversize_refused(self):
        big = "z" * (vp.GITHUB_COMMIT_MAX_TOTAL_BYTES + 1)
        with self.assertRaises(vp.PlatformError) as ctx:
            vp._github_commit_files(
                AGENT_REPO, "feat/x", "m",
                [{"path": "big.txt", "content": big}],
                HEAD_SHA, FAKE_CREDENTIAL)
        self.assertIn("总字节上限", str(ctx.exception))
        self.assertEqual(self.fake.calls, [])

    def test_commit_files_workflows_path_refused(self):
        for bad in (".github/workflows/ci.yml", ".github/workflows"):
            is_err, res = self.call(
                "github_commit_files",
                {"repo": AGENT_REPO, "branch": "feat/x", "message": "m",
                 "expected_head_sha": HEAD_SHA,
                 "files": [{"path": bad, "content": "x"}]})
            self.assertTrue(is_err, bad)
            self.assertIn(".github/workflows", self.text(res), bad)
        is_err, res = self.call(
            "github_commit_files",
            {"repo": AGENT_REPO, "branch": "feat/x", "message": "m",
             "expected_head_sha": HEAD_SHA,
             "files": [{"path": "a.txt", "op": "delete"},
                       {"path": ".github/workflows/ci.yml",
                        "op": "delete"}]})
        self.assertTrue(is_err)
        self.assertIn(".github/workflows", self.text(res))
        self.assertEqual(self.fake.calls, [])

    def test_commit_files_optimistic_lock_conflict(self):
        is_err, res = self.call(
            "github_commit_files",
            {"repo": AGENT_REPO, "branch": "feat/x", "message": "m",
             "expected_head_sha": OTHER_SHA,
             "files": [{"path": "a.txt", "content": "hi"}]})
        self.assertTrue(is_err)
        self.assertIn("乐观锁", self.text(res))
        # only the ref read happened; nothing was written
        self.assertEqual(len(self.fake.calls), 1)
        self.assertEqual(self.fake.calls[0][0], "GET")

    def test_commit_files_missing_expected_head_refused(self):
        is_err, res = self.call(
            "github_commit_files",
            {"repo": AGENT_REPO, "branch": "feat/x", "message": "m",
             "files": [{"path": "a.txt", "content": "hi"}]})
        self.assertTrue(is_err)
        self.assertIn("expected_head_sha", self.text(res))
        self.assertEqual(self.fake.calls, [])

    def test_commit_files_ok_flow(self):
        is_err, res = self.call(
            "github_commit_files",
            {"repo": PLATFORM_REPO, "branch": "feat/x", "message": "add a",
             "expected_head_sha": HEAD_SHA,
             "files": [{"path": "a.txt", "content": "hello"},
                       {"path": "b.txt", "content": "world"}]})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["commit"], NEW_COMMIT_SHA)
        self.assertEqual(res["files_committed"], 2)
        self.assertEqual(res["total_bytes"], 10)
        methods = [c[0] for c in self.fake.calls]
        self.assertEqual(methods, ["GET", "GET", "POST", "POST", "POST",
                                   "POST", "PATCH"])
        patch_call = self.fake.calls[-1]
        self.assertEqual(patch_call[2]["sha"], NEW_COMMIT_SHA)
        blob_posts = [c for c in self.fake.calls
                      if c[0] == "POST" and c[1].endswith("/git/blobs")]
        decoded = base64.b64decode(
            blob_posts[0][2]["content"]).decode("utf-8")
        self.assertEqual(decoded, "hello")

    def test_commit_files_delete_and_rename(self):
        is_err, res = self.call(
            "github_commit_files",
            {"repo": PLATFORM_REPO, "branch": "feat/x",
             "message": "prune and move", "expected_head_sha": HEAD_SHA,
             "files": [{"path": "gone.txt", "op": "delete"},
                       {"path": "new.txt", "op": "rename",
                        "from": "old.txt", "content": "moved"}]})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["commit"], NEW_COMMIT_SHA)
        self.assertEqual(res["files_committed"], 2)
        tree_posts = [c for c in self.fake.calls
                      if c[0] == "POST" and c[1].endswith("/git/trees")]
        self.assertEqual(len(tree_posts), 1)
        items = tree_posts[0][2]["tree"]
        by_path = {i["path"]: i for i in items}
        self.assertEqual(by_path["gone.txt"]["sha"], None)
        self.assertEqual(by_path["old.txt"]["sha"], None)
        self.assertIn("sha", by_path["new.txt"])

    def test_commit_files_rename_reuses_old_content(self):
        self.fake.file_text = "original\n"
        is_err, res = self.call(
            "github_commit_files",
            {"repo": PLATFORM_REPO, "branch": "feat/x",
             "message": "move", "expected_head_sha": HEAD_SHA,
             "files": [{"path": "new.txt", "op": "rename",
                        "from": "old.txt"}]})
        self.assertFalse(is_err, self.text(res))
        blob_posts = [c for c in self.fake.calls
                      if c[0] == "POST" and c[1].endswith("/git/blobs")]
        decoded = base64.b64decode(
            blob_posts[0][2]["content"]).decode("utf-8")
        self.assertEqual(decoded, "original\n")

    def test_open_pr_ok_and_payload(self):
        is_err, res = self.call(
            "github_open_pr",
            {"repo": AGENT_REPO, "head": "feat/x", "base": "main",
             "title": "Add thing", "body": "details"})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["number"], 7)
        self.assertIn("/pull/7", res["url"])
        posts = [c for c in self.fake.calls if c[0] == "POST"]
        self.assertEqual(len(posts), 1)
        self.assertEqual(posts[0][2], {"title": "Add thing",
                                       "head": "feat/x", "base": "main",
                                       "body": "details"})

    def test_update_pr_ok(self):
        is_err, res = self.call(
            "github_update_pr",
            {"repo": AGENT_REPO, "pr_number": 7, "title": "New title"})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["title"], "New title")
        self.assertEqual(res["number"], 7)

    def test_update_pr_needs_a_change(self):
        is_err, res = self.call(
            "github_update_pr",
            {"repo": AGENT_REPO, "pr_number": 7})
        self.assertTrue(is_err)
        self.assertIn("至少改一项", self.text(res))
        self.assertEqual(self.fake.calls, [])

    def test_create_pr_review_approve_forbidden(self):
        is_err, res = self.call(
            "github_create_pr_review",
            {"repo": AGENT_REPO, "pr_number": 7, "event": "APPROVE",
             "body": "looks good"})
        self.assertTrue(is_err)
        self.assertIn("APPROVE", self.text(res))
        self.assertEqual(self.fake.calls, [])

    def test_create_pr_review_comment_and_request_changes(self):
        for event, state in (("COMMENT", "COMMENTED"),
                             ("REQUEST_CHANGES", "COMMENTED")):
            is_err, res = self.call(
                "github_create_pr_review",
                {"repo": AGENT_REPO, "pr_number": 7, "event": event,
                 "body": "please fix"})
            self.assertFalse(is_err, self.text(res))
            self.assertEqual(res["review_id"], 9)
        posts = [c for c in self.fake.calls if "/reviews" in c[1]]
        self.assertEqual([c[2]["event"] for c in posts],
                         ["COMMENT", "REQUEST_CHANGES"])

    def test_rerun_disabled_by_default(self):
        is_err, res = self.call(
            "github_rerun_workflow",
            {"repo": AGENT_REPO, "run_id": 5})
        self.assertTrue(is_err)
        self.assertIn("V5_GITHUB_ENABLE_RERUN", self.text(res))
        self.assertEqual(self.fake.calls, [])

    def test_rerun_enabled_ok(self):
        os.environ["V5_GITHUB_ENABLE_RERUN"] = "1"
        is_err, res = self.call(
            "github_rerun_workflow",
            {"repo": AGENT_REPO, "run_id": 5})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["run_id"], 5)
        self.assertEqual(res["rerun"], "failed_jobs")
        self.assertTrue(any("/rerun-failed-jobs" in c[1]
                            for c in self.fake.calls))

    def test_no_merge_tool_registered(self):
        names = {d["name"] for d in vp.AGENT_TOOL_DEFS}
        self.assertFalse(any("merge" in n for n in names))
        _, listing = self.client.rpc(
            "tools/list", token=self.agent)
        listed = {t["name"] for t in listing["result"]["tools"]}
        self.assertIn("github_open_pr", listed)
        self.assertIn("github_create_pr_review", listed)
        self.assertIn("github_rerun_workflow", listed)
        self.assertFalse(any("merge" in n for n in listed))


class TestAuditAndSecrecy(GitHubToolsBase):
    def test_each_call_writes_audit_line(self):
        with self.assertLogs("wherevercode-platform", level="INFO") as logs:
            is_err, _ = self.call(
                "github_branch_head",
                {"repo": AGENT_REPO, "branch": "main"})
            self.assertFalse(is_err)
            is_err, _ = self.call(
                "github_branch_head",
                {"repo": "bad/repo", "branch": "main"})
            self.assertTrue(is_err)
        audit = [line for line in logs.output if "github_tool" in line]
        self.assertEqual(len(audit), 2)
        self.assertTrue(any("ok=True" in line for line in audit))
        self.assertTrue(any("ok=False" in line for line in audit))

    def test_credential_never_in_results(self):
        is_err, res = self.call(
            "github_branch_head", {"repo": AGENT_REPO, "branch": "main"})
        self.assertFalse(is_err)
        self.assertNotIn(FAKE_CREDENTIAL, self.text(res))
        is_err, res = self.call(
            "github_branch_head", {"repo": "bad/repo", "branch": "main"})
        self.assertTrue(is_err)
        self.assertNotIn(FAKE_CREDENTIAL, self.text(res))

    def test_http_header_rate_limit_parsing(self):
        class FakeResponse:
            def __init__(self):
                self.headers = {"x-ratelimit-remaining": "1234",
                                "x-ratelimit-reset": "1796580000"}

            def read(self):
                return b'{"ok": true}'

            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

        import urllib.request
        with mock.patch.object(urllib.request, "urlopen",
                               return_value=FakeResponse()):
            data, rate = _REAL_GITHUB_HTTP("GET", "/repos/x/y",
                                           FAKE_CREDENTIAL)
        self.assertEqual(data, {"ok": True})
        self.assertEqual(rate, {"remaining": 1234, "reset": 1796580000})
        self.assertEqual(vp._LAST_RATE_INFO, rate)




def _logs_zip(files):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        for name, text in files.items():
            zf.writestr(name, text)
    return buf.getvalue()


class TestRound2ReadTools(GitHubToolsBase):
    def test_search_code(self):
        is_err, res = self.call(
            "github_search_code",
            {"repo": AGENT_REPO, "query": "MAX_BODY_BYTES"})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["total_count"], 1)
        self.assertEqual(res["items"][0]["path"], "platform.py")
        self.assertIn("/search/code", self.fake.calls[0][1])
        self.assertIn("repo%3A", self.fake.calls[0][1])

    def test_search_code_whitelist(self):
        is_err, res = self.call(
            "github_search_code", {"repo": "bad/repo", "query": "x"})
        self.assertTrue(is_err)
        self.assertIn("白名单", self.text(res))
        self.assertEqual(self.fake.calls, [])

    def test_list_workflow_runs(self):
        is_err, res = self.call(
            "github_list_workflow_runs", {"repo": AGENT_REPO})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["total_count"], 1)
        self.assertEqual(res["runs"][0]["id"], 42)
        self.assertEqual(res["runs"][0]["conclusion"], "success")
        self.assertEqual(res["runs"][0]["head_sha"], HEAD_SHA)

    def test_list_workflow_runs_bad_status(self):
        is_err, res = self.call(
            "github_list_workflow_runs",
            {"repo": AGENT_REPO, "status": "weird"})
        self.assertTrue(is_err)
        self.assertIn("status", self.text(res))
        self.assertEqual(self.fake.calls, [])

    def test_get_workflow_logs(self):
        payload = _logs_zip({"job1/1_build.txt": "build ok\n",
                             "job1/2_test.txt": "tests ok\n"})
        with mock.patch.object(vp, "_github_http_raw",
                               return_value=payload) as raw:
            is_err, res = self.call(
                "github_get_workflow_logs",
                {"repo": AGENT_REPO, "run_id": 42})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["files"],
                         ["job1/1_build.txt", "job1/2_test.txt"])
        self.assertIn("build ok", res["logs"])
        self.assertIn("tests ok", res["logs"])
        self.assertFalse(res["truncated"])
        self.assertIn("/actions/runs/42/logs", raw.call_args[0][0])

    def test_get_workflow_logs_truncation_labelled(self):
        payload = _logs_zip({"a.txt": "y" * 9000})
        with mock.patch.object(vp, "_github_http_raw",
                               return_value=payload):
            res = vp._github_get_workflow_logs(
                AGENT_REPO, 42, FAKE_CREDENTIAL)
        self.assertTrue(res["truncated"])
        self.assertEqual(res["returned_chars"], vp.GITHUB_MAX_TEXT_CHARS)
        self.assertGreater(res["total_chars"], vp.GITHUB_MAX_TEXT_CHARS)

    def test_get_workflow_logs_bad_zip(self):
        with mock.patch.object(vp, "_github_http_raw",
                               return_value=b"not a zip"):
            is_err, res = self.call(
                "github_get_workflow_logs",
                {"repo": AGENT_REPO, "run_id": 42})
        self.assertTrue(is_err)
        self.assertIn("ZIP", self.text(res))

    def test_redirect_strips_authorization(self):
        import urllib.request
        req = urllib.request.Request(
            "https://api.github.com/x",
            headers={"Authorization": "Bearer " + FAKE_CREDENTIAL})
        handler = vp._GitHubRedirectNoAuth()
        new = handler.redirect_request(
            req, None, 302, "Found", {},
            "https://example.invalid/archive.zip")
        self.assertIsNotNone(new)
        self.assertIsNone(new.get_header("Authorization"))

    def test_list_commits(self):
        is_err, res = self.call(
            "github_list_commits", {"repo": AGENT_REPO, "ref": "main"})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["returned"], 1)
        self.assertEqual(res["commits"][0]["sha"], HEAD_SHA)
        self.assertEqual(res["commits"][0]["message"], "feat: thing")
        self.assertEqual(res["commits"][0]["author_login"], "alice")

    def test_get_commit(self):
        is_err, res = self.call(
            "github_get_commit", {"repo": AGENT_REPO, "sha": HEAD_SHA})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["sha"], HEAD_SHA)
        self.assertEqual(res["stats"]["total"], 4)
        self.assertEqual(res["files"][0]["filename"], "x.py")
        self.assertEqual(res["parents"], [OTHER_SHA])

    def test_list_prs(self):
        is_err, res = self.call(
            "github_list_prs", {"repo": AGENT_REPO})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["state"], "open")
        self.assertEqual(res["pull_requests"][0]["number"], 7)
        self.assertEqual(res["pull_requests"][0]["head"], "feat/x")
        self.assertEqual(res["pull_requests"][0]["head_sha"], HEAD_SHA)

    def test_list_prs_bad_state(self):
        is_err, res = self.call(
            "github_list_prs", {"repo": AGENT_REPO, "state": "weird"})
        self.assertTrue(is_err)
        self.assertIn("state", self.text(res))
        self.assertEqual(self.fake.calls, [])

    def test_get_pr(self):
        is_err, res = self.call(
            "github_get_pr", {"repo": AGENT_REPO, "pr_number": 7})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["number"], 7)
        self.assertEqual(res["head_sha"], HEAD_SHA)
        self.assertEqual(res["total_files"], 1)
        self.assertEqual(res["files"][0]["filename"], "x.py")

    def test_list_issues_filters_pull_requests(self):
        is_err, res = self.call(
            "github_list_issues", {"repo": AGENT_REPO})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["returned"], 1)
        self.assertEqual(res["pull_requests_filtered"], 1)
        self.assertEqual(res["issues"][0]["number"], 3)
        self.assertEqual(res["issues"][0]["labels"], ["bug"])

    def test_get_issue(self):
        is_err, res = self.call(
            "github_get_issue", {"repo": AGENT_REPO, "number": 3})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["title"], "Bug A")
        self.assertEqual(res["body"], "details here")
        self.assertFalse(res["is_pull_request"])
        self.assertEqual(res["milestone"], "v1")


class TestRound2WriteTools(GitHubToolsBase):
    def test_comment_issue_ok(self):
        is_err, res = self.call(
            "github_comment_issue",
            {"repo": AGENT_REPO, "number": 3, "body": "hello there"})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["comment_id"], 55)
        posts = [c for c in self.fake.calls if c[0] == "POST"]
        self.assertEqual(len(posts), 1)
        self.assertEqual(posts[0][2], {"body": "hello there"})
        self.assertIn("/issues/3/comments", posts[0][1])

    def test_comment_issue_body_required(self):
        is_err, res = self.call(
            "github_comment_issue", {"repo": AGENT_REPO, "number": 3})
        self.assertTrue(is_err)
        self.assertIn("body", self.text(res))
        self.assertEqual(self.fake.calls, [])

    def test_create_issue_ok_with_labels(self):
        is_err, res = self.call(
            "github_create_issue",
            {"repo": AGENT_REPO, "title": "New bug", "body": "it broke",
             "labels": ["bug", "p1"]})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["number"], 11)
        self.assertEqual(res["title"], "New bug")
        posts = [c for c in self.fake.calls if c[0] == "POST"]
        self.assertEqual(len(posts), 1)
        self.assertEqual(posts[0][2]["labels"], ["bug", "p1"])

    def test_create_issue_bad_labels(self):
        is_err, res = self.call(
            "github_create_issue",
            {"repo": AGENT_REPO, "title": "t", "labels": "bug"})
        self.assertTrue(is_err)
        self.assertIn("labels", self.text(res))
        self.assertEqual(self.fake.calls, [])

    def test_round2_writes_refused_when_breaker_off(self):
        os.environ.pop("V5_GITHUB_WRITES_ENABLED", None)
        for name, args in (
                ("github_comment_issue",
                 {"repo": AGENT_REPO, "number": 3, "body": "x"}),
                ("github_create_issue",
                 {"repo": AGENT_REPO, "title": "t"}),
                ("github_stage_chunk",
                 {"repo": AGENT_REPO, "upload_id": "up-00000001",
                  "path": "a.txt", "index": 0, "total_chunks": 1,
                  "file_sha256": "0" * 64,
                  "chunk_base64": base64.b64encode(b"x").decode()}),
                ("github_commit_staged",
                 {"repo": AGENT_REPO, "upload_id": "up-00000001",
                  "branch": "feat/x", "message": "m",
                  "expected_head_sha": HEAD_SHA})):
            is_err, res = self.call(name, args)
            self.assertTrue(is_err, name)
            self.assertIn("V5_GITHUB_WRITES_ENABLED", self.text(res),
                          name)
        self.assertEqual(self.fake.calls, [])

    def test_round2_tools_registered(self):
        names = {d["name"] for d in vp.AGENT_TOOL_DEFS}
        for expected in (
                "github_search_code", "github_list_workflow_runs",
                "github_get_workflow_logs", "github_list_commits",
                "github_get_commit", "github_list_prs", "github_get_pr",
                "github_list_issues", "github_get_issue",
                "github_comment_issue", "github_create_issue",
                "github_stage_chunk", "github_commit_staged"):
            self.assertIn(expected, names)


class TestStagedCommit(GitHubToolsBase):
    def setUp(self):
        super().setUp()
        vp._GITHUB_STAGED.clear()
        self.addCleanup(vp._GITHUB_STAGED.clear)

    def _stage_all(self, raw, path="big.bin", upload_id="up-00000001"):
        digest = hashlib.sha256(raw).hexdigest()
        size = vp.GITHUB_STAGE_CHUNK_MAX_BYTES
        chunks = [raw[i:i + size] for i in range(0, len(raw), size)]
        last = None
        for i, chunk in enumerate(chunks):
            is_err, res = self.call(
                "github_stage_chunk",
                {"repo": AGENT_REPO, "upload_id": upload_id,
                 "path": path, "index": i, "total_chunks": len(chunks),
                 "file_sha256": digest,
                 "chunk_base64": base64.b64encode(chunk).decode()})
            self.assertFalse(is_err, self.text(res))
            last = res
        return digest, last

    def _commit_staged(self, upload_id="up-00000001", branch="feat/big",
                       head=HEAD_SHA):
        return self.call(
            "github_commit_staged",
            {"repo": AGENT_REPO, "upload_id": upload_id,
             "branch": branch, "message": "staged commit",
             "expected_head_sha": head})

    def test_large_file_end_to_end_over_200kib(self):
        # Every stage call travels through the real HTTP layer, whose
        # MAX_BODY_BYTES (64 KiB) cap rejects oversized requests: this
        # only passes if each chunk genuinely fits one MCP request.
        raw = ("".join("line %06d of the staged payload\n" % i
                       for i in range(8000))).encode("utf-8")
        self.assertGreaterEqual(len(raw), 200 * 1024)
        digest, last = self._stage_all(raw)
        self.assertTrue(last["complete"])
        self.assertEqual(last["staged_bytes"], len(raw))
        is_err, res = self._commit_staged()
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["commit"], NEW_COMMIT_SHA)
        self.assertEqual(res["total_bytes"], len(raw))
        self.assertEqual(res["sha256"], digest)
        blob_posts = [c for c in self.fake.calls
                      if c[0] == "POST" and c[1].endswith("/git/blobs")]
        self.assertEqual(len(blob_posts), 1)
        self.assertEqual(base64.b64decode(blob_posts[0][2]["content"]),
                         raw)
        # staging consumed: a second commit attempt finds nothing
        is_err, res = self._commit_staged()
        self.assertTrue(is_err)
        self.assertIn("不存在或已过期", self.text(res))

    def test_sha_mismatch_rejected_and_staging_dropped(self):
        raw = b"abc" * 100
        is_err, res = self.call(
            "github_stage_chunk",
            {"repo": AGENT_REPO, "upload_id": "up-00000002",
             "path": "a.txt", "index": 0, "total_chunks": 1,
             "file_sha256": "0" * 64,
             "chunk_base64": base64.b64encode(raw).decode()})
        self.assertFalse(is_err, self.text(res))
        is_err, res = self._commit_staged(upload_id="up-00000002",
                                          branch="feat/x")
        self.assertTrue(is_err)
        self.assertIn("SHA-256", self.text(res))
        is_err, res = self._commit_staged(upload_id="up-00000002",
                                          branch="feat/x")
        self.assertTrue(is_err)
        self.assertIn("不存在或已过期", self.text(res))
        self.assertEqual(
            [c for c in self.fake.calls if c[0] == "POST"], [])

    def test_incomplete_staging_rejected(self):
        raw = b"z" * 40000
        first = raw[:vp.GITHUB_STAGE_CHUNK_MAX_BYTES]
        is_err, res = self.call(
            "github_stage_chunk",
            {"repo": AGENT_REPO, "upload_id": "up-00000003",
             "path": "a.txt", "index": 0, "total_chunks": 2,
             "file_sha256": hashlib.sha256(raw).hexdigest(),
             "chunk_base64": base64.b64encode(first).decode()})
        self.assertFalse(is_err, self.text(res))
        self.assertFalse(res["complete"])
        is_err, res = self._commit_staged(upload_id="up-00000003",
                                          branch="feat/x")
        self.assertTrue(is_err)
        self.assertIn("未收齐", self.text(res))

    def test_chunk_conflict_and_idempotent_restage(self):
        raw = b"hello world"
        digest = hashlib.sha256(raw).hexdigest()
        base_args = {"repo": AGENT_REPO, "upload_id": "up-00000004",
                     "path": "a.txt", "index": 0, "total_chunks": 1,
                     "file_sha256": digest}
        encoded = base64.b64encode(raw).decode()
        is_err, res = self.call(
            "github_stage_chunk", dict(base_args, chunk_base64=encoded))
        self.assertFalse(is_err, self.text(res))
        is_err, res = self.call(
            "github_stage_chunk", dict(base_args, chunk_base64=encoded))
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["received_chunks"], 1)
        is_err, res = self.call(
            "github_stage_chunk",
            dict(base_args,
                 chunk_base64=base64.b64encode(b"HELLO WORLD").decode()))
        self.assertTrue(is_err)
        self.assertIn("已暂存且内容不同", self.text(res))
        is_err, res = self.call(
            "github_stage_chunk",
            dict(base_args, path="b.txt", chunk_base64=encoded))
        self.assertTrue(is_err)
        self.assertIn("必须与首片一致", self.text(res))

    def test_oversized_chunk_rejected(self):
        raw = b"x" * (vp.GITHUB_STAGE_CHUNK_MAX_BYTES + 1)
        is_err, res = self.call(
            "github_stage_chunk",
            {"repo": AGENT_REPO, "upload_id": "up-00000005",
             "path": "a.txt", "index": 0, "total_chunks": 2,
             "file_sha256": hashlib.sha256(raw).hexdigest(),
             "chunk_base64": base64.b64encode(raw).decode()})
        self.assertTrue(is_err)
        self.assertIn("单片上限", self.text(res))

    def test_stage_workflows_path_rejected(self):
        is_err, res = self.call(
            "github_stage_chunk",
            {"repo": AGENT_REPO, "upload_id": "up-00000006",
             "path": ".github/workflows/ci.yml", "index": 0,
             "total_chunks": 1, "file_sha256": "0" * 64,
             "chunk_base64": base64.b64encode(b"x").decode()})
        self.assertTrue(is_err)
        self.assertIn(".github/workflows", self.text(res))

    def test_commit_staged_to_main_rejected(self):
        self._stage_all(b"data")
        is_err, res = self._commit_staged(branch="main")
        self.assertTrue(is_err)
        self.assertIn("受保护分支", self.text(res))

    def test_commit_staged_optimistic_lock(self):
        self._stage_all(b"data")
        is_err, res = self._commit_staged(branch="feat/x", head=OTHER_SHA)
        self.assertTrue(is_err)
        self.assertIn("乐观锁", self.text(res))
        is_err, res = self._commit_staged(branch="feat/x")
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["commit"], NEW_COMMIT_SHA)

    def test_staging_expires(self):
        self._stage_all(b"data")
        key = next(iter(vp._GITHUB_STAGED))
        vp._GITHUB_STAGED[key]["updated"] -= (
            vp.GITHUB_STAGE_TTL_SECONDS + 10)
        is_err, res = self._commit_staged(branch="feat/x")
        self.assertTrue(is_err)
        self.assertIn("不存在或已过期", self.text(res))

    def test_staging_isolated_per_agent(self):
        self._stage_all(b"data")
        _, other = self.make_agent(name="other")
        _, is_err, res = self.client.tool_text(
            other, "github_commit_staged",
            {"repo": AGENT_REPO, "upload_id": "up-00000001",
             "branch": "feat/x", "message": "m",
             "expected_head_sha": HEAD_SHA})
        self.assertTrue(is_err)
        self.assertIn("不存在或已过期", self.text(res))


def _make_repo_zip(files_dict, root_prefix="owner-repo-deadbeef"):
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, "w") as zf:
        for rel, content in files_dict.items():
            zf.writestr(root_prefix + "/" + rel, content)
    return buf.getvalue()


class TestReadFilePagination(GitHubToolsBase):
    def test_read_file_offset_and_limit_paging(self):
        full = "".join(f"line-{i:04d}-abcdefghij\n" for i in range(450))
        self.fake.file_text = full
        collected = []
        offset = 0
        pages = 0
        while True:
            is_err, res = self.call(
                "github_read_file",
                {"repo": PLATFORM_REPO, "path": "big.py", "ref": "main",
                 "offset": offset, "limit": 2500})
            self.assertFalse(is_err, self.text(res))
            self.assertEqual(res["offset"], offset)
            self.assertEqual(res["limit"], 2500)
            self.assertEqual(res["total_chars"], len(full))
            collected.append(res["content"])
            pages += 1
            if not res["truncated"]:
                self.assertIsNone(res["next_offset"])
                break
            offset = res["next_offset"]
        self.assertGreater(pages, 2)
        self.assertEqual("".join(collected), full)

    def test_read_file_offset_past_eof(self):
        self.fake.file_text = "short text"
        is_err, res = self.call(
            "github_read_file",
            {"repo": PLATFORM_REPO, "path": "a.py", "ref": "main",
             "offset": 999, "limit": 100})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["content"], "")
        self.assertEqual(res["returned_chars"], 0)
        self.assertFalse(res["truncated"])
        self.assertIsNone(res["next_offset"])

    def test_read_file_invalid_pagination_rejected(self):
        for bad in ({"offset": -1}, {"limit": 0},
                    {"limit": vp.GITHUB_READ_RANGE_MAX_CHARS + 1},
                    {"offset": True}, {"limit": False},
                    {"start_line": 0}, {"start_line": -3},
                    {"start_line": True}, {"end_line": 0},
                    {"start_line": 10, "end_line": 5},
                    {"start_line": 1, "offset": 0},
                    {"end_line": 10, "limit": 100},
                    {"force": "yes"}):
            args = {"repo": PLATFORM_REPO, "path": "a.py", "ref": "main"}
            args.update(bad)
            is_err, res = self.call("github_read_file", args)
            self.assertTrue(is_err, f"expected error for {bad}")

    def test_read_file_large_blob_fallback(self):
        big = "Z" * 5000
        orig = self.fake

        def with_blob(method, path, cred, payload=None):
            if method == "GET" and "/contents/" in path:
                return {"type": "file", "sha": "e" * 40,
                        "size": len(big), "content": ""}, RATE_INFO
            if method == "GET" and "/git/blobs/" in path:
                return {"content": base64.b64encode(
                    big.encode("utf-8")).decode("ascii")}, RATE_INFO
            return orig(method, path, cred, payload)

        with mock.patch.object(vp, "_github_http", with_blob):
            is_err, res = self.call(
                "github_read_file",
                {"repo": PLATFORM_REPO, "path": "huge.py", "ref": "main",
                 "offset": 4000, "limit": 2000})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["returned_chars"], 1000)
        self.assertEqual(res["content"], "Z" * 1000)
        self.assertFalse(res["truncated"])


class TestBranchHead404(GitHubToolsBase):
    def test_branch_head_404_returns_branch_not_found(self):
        import urllib.error

        def raise_404(req, timeout=30):
            raise urllib.error.HTTPError(
                req.full_url, 404, "Not Found", {},
                io.BytesIO(b'{"message": "Not Found"}'))

        with mock.patch.object(vp, "_github_http", _REAL_GITHUB_HTTP):
            with mock.patch("urllib.request.urlopen", side_effect=raise_404):
                with self.assertRaises(vp.PlatformError) as ctx:
                    vp._github_dispatch(
                        self.agent_id, "github_branch_head",
                        {"repo": PLATFORM_REPO, "branch": "feat/no-such"})
        self.assertEqual(ctx.exception.http_status, 404)
        self.assertEqual(ctx.exception.code, "branch_not_found")

    def test_branch_head_prefix_list_returns_404(self):
        def return_list(method, path, cred, payload=None):
            return [{"ref": "refs/heads/feat/foo/bar",
                     "object": {"sha": HEAD_SHA}}], RATE_INFO

        with mock.patch.object(vp, "_github_http", return_list):
            with self.assertRaises(vp.PlatformError) as ctx:
                vp._github_dispatch(
                    self.agent_id, "github_branch_head",
                    {"repo": PLATFORM_REPO, "branch": "feat/foo"})
        self.assertEqual(ctx.exception.http_status, 404)
        self.assertEqual(ctx.exception.code, "branch_not_found")


class TestApplyPatch(GitHubToolsBase):
    def _last_blob_text(self):
        blobs = [p for m, u, p in self.fake.calls
                 if m == "POST" and u.endswith("/git/blobs")]
        self.assertTrue(blobs)
        return base64.b64decode(blobs[-1]["content"]).decode("utf-8")

    def test_apply_patch_text_replace_ok(self):
        self.fake.file_text = "alpha = 1\nbeta = 2\ngamma = 3\n"
        is_err, res = self.call(
            "github_apply_patch",
            {"repo": PLATFORM_REPO, "branch": "feat/patch", "path": "app.py",
             "message": "update beta", "expected_head_sha": HEAD_SHA,
             "edits": [{"old_text": "beta = 2", "new_text": "beta = 20"}]})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["commit"], NEW_COMMIT_SHA)
        self.assertEqual(res["edits_applied"], 1)
        self.assertEqual(self._last_blob_text(),
                         "alpha = 1\nbeta = 20\ngamma = 3\n")

    def test_apply_patch_text_no_match_and_ambiguous(self):
        self.fake.file_text = "x = 1\nx = 1\n"
        is_err, res = self.call(
            "github_apply_patch",
            {"repo": PLATFORM_REPO, "branch": "feat/patch", "path": "app.py",
             "message": "m", "expected_head_sha": HEAD_SHA,
             "edits": [{"old_text": "missing", "new_text": "y"}]})
        self.assertTrue(is_err)
        self.assertIn("未找到匹配文本", self.text(res))

        is_err, res = self.call(
            "github_apply_patch",
            {"repo": PLATFORM_REPO, "branch": "feat/patch", "path": "app.py",
             "message": "m", "expected_head_sha": HEAD_SHA,
             "edits": [{"old_text": "x = 1", "new_text": "x = 2"}]})
        self.assertTrue(is_err)
        self.assertIn("匹配到 2 处", self.text(res))

        is_err, res = self.call(
            "github_apply_patch",
            {"repo": PLATFORM_REPO, "branch": "feat/patch", "path": "app.py",
             "message": "m", "expected_head_sha": HEAD_SHA,
             "edits": [{"old_text": "x = 1", "new_text": "x = 2",
                        "replace_all": True}]})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(self._last_blob_text(), "x = 2\nx = 2\n")

    def test_apply_patch_line_replace_insert_delete(self):
        self.fake.file_text = "L1\nL2\nL3\nL4\n"
        is_err, res = self.call(
            "github_apply_patch",
            {"repo": PLATFORM_REPO, "branch": "feat/patch", "path": "a.txt",
             "message": "line edits", "expected_head_sha": HEAD_SHA,
             "edits": [
                 {"start_line": 2, "end_line": 3, "new_text": "L2_new"},
                 {"start_line": 2, "end_line": 1, "new_text": "INS"},
                 {"start_line": 4, "end_line": 4, "new_text": ""}]})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(self._last_blob_text(), "L1\nINS\nL2_new\n")

        is_err, res = self.call(
            "github_apply_patch",
            {"repo": PLATFORM_REPO, "branch": "feat/patch", "path": "a.txt",
             "message": "bad line", "expected_head_sha": HEAD_SHA,
             "edits": [{"start_line": 10, "end_line": 10, "new_text": "x"}]})
        self.assertTrue(is_err)
        self.assertIn("越界", self.text(res))

    def test_apply_patch_noop_rejected(self):
        self.fake.file_text = "same\n"
        is_err, res = self.call(
            "github_apply_patch",
            {"repo": PLATFORM_REPO, "branch": "feat/patch", "path": "a.txt",
             "message": "noop", "expected_head_sha": HEAD_SHA,
             "edits": [{"old_text": "same", "new_text": "same"}]})
        self.assertTrue(is_err)
        self.assertIn("无变化", self.text(res))

    def test_apply_patch_fences(self):
        base = {"repo": PLATFORM_REPO, "branch": "feat/patch", "path": "a.py",
                "message": "m", "expected_head_sha": HEAD_SHA,
                "edits": [{"old_text": "hello", "new_text": "world"}]}
        # Protected branch
        is_err, res = self.call("github_apply_patch", dict(base, branch="main"))
        self.assertTrue(is_err)
        self.assertIn("受保护分支", self.text(res))
        # Workflows path
        is_err, res = self.call(
            "github_apply_patch",
            dict(base, path=".github/workflows/ci.yml"))
        self.assertTrue(is_err)
        self.assertIn(".github/workflows", self.text(res))
        # Optimistic lock conflict
        is_err, res = self.call(
            "github_apply_patch", dict(base, expected_head_sha=OTHER_SHA))
        self.assertTrue(is_err)
        self.assertIn("乐观锁", self.text(res))
        # Repo whitelist
        is_err, res = self.call(
            "github_apply_patch", dict(base, repo="other/repo"))
        self.assertTrue(is_err)
        self.assertIn("白名单", self.text(res))
        # Write circuit breaker off
        os.environ.pop("V5_GITHUB_WRITES_ENABLED", None)
        is_err, res = self.call("github_apply_patch", base)
        self.assertTrue(is_err)
        self.assertIn("V5_GITHUB_WRITES_ENABLED", self.text(res))


class TestPrivateRepoSearchCode(GitHubToolsBase):
    def setUp(self):
        super().setUp()
        vp._GITHUB_ARCHIVE_CACHE.clear()

    def test_search_code_private_repo_fallback_on_zero(self):
        orig = self.fake
        archive_bytes = _make_repo_zip({
            "src/handler.py": "def handle_private_token():\n    return 42\n",
            "docs/notes.md": "See handle_private_token in src.\n",
            "assets/logo.png": b"\x89PNG\r\n\x00handle_private_token\x00",
        })

        def zero_search(method, path, cred, payload=None):
            if method == "GET" and "/search/code" in path:
                return {"total_count": 0, "items": []}, RATE_INFO
            return orig(method, path, cred, payload)

        with mock.patch.object(vp, "_github_http", zero_search):
            with mock.patch.object(
                    vp, "_github_http_raw", return_value=archive_bytes) as raw_m:
                is_err, res = self.call(
                    "github_search_code",
                    {"repo": PLATFORM_REPO, "query": "handle_private_token"})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["source"], "repo_archive")
        self.assertEqual(res["total_count"], 2)
        paths = [it["path"] for it in res["items"]]
        self.assertEqual(paths, ["docs/notes.md", "src/handler.py"])
        self.assertEqual(res["items"][1]["matches"][0]["line"], 1)
        self.assertEqual(raw_m.call_count, 1)

    def test_search_code_explicit_ref_path_and_cache(self):
        archive_bytes = _make_repo_zip({
            "awm/engine.py": "def RunWake():\n    pass\n",
            "test_awm.py": "def runwake():\n    pass\n",
        })
        with mock.patch.object(
                vp, "_github_http_raw", return_value=archive_bytes) as raw_m:
            is_err, res1 = self.call(
                "github_search_code",
                {"repo": PLATFORM_REPO, "query": "RunWake",
                 "ref": "feat/mcp-github-tools-20261207",
                 "path": "awm", "case_sensitive": True})
            self.assertFalse(is_err, self.text(res1))
            self.assertEqual(res1["source"], "repo_archive")
            self.assertEqual(res1["total_count"], 1)
            self.assertEqual(res1["items"][0]["path"], "awm/engine.py")
            # Second search on same commit hits cache
            is_err, res2 = self.call(
                "github_search_code",
                {"repo": PLATFORM_REPO, "query": "runwake",
                 "ref": "feat/mcp-github-tools-20261207"})
            self.assertFalse(is_err, self.text(res2))
            self.assertEqual(res2["total_count"], 2)
            self.assertEqual(raw_m.call_count, 1)


class TestCIFeedbackChain(GitHubToolsBase):
    def test_get_workflow_run_with_jobs_and_failed_summary(self):
        is_err, res = self.call(
            "github_get_workflow_run",
            {"repo": PLATFORM_REPO, "run_id": 42})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["conclusion"], "failure")
        self.assertEqual(len(res["jobs"]), 2)
        self.assertEqual(len(res["failed_jobs"]), 1)
        self.assertEqual(res["failed_jobs"][0]["id"], 102)
        self.assertEqual(res["failed_jobs"][0]["failed_steps"], ["Run pytest"])

    def test_get_workflow_logs_tail_offset_and_job_id(self):
        long_log = ("setup line\n" * 600) + "FAIL: AssertionError: 1 != 2\n"
        with mock.patch.object(
                vp, "_github_http_raw",
                return_value=long_log.encode("utf-8")) as raw_m:
            is_err, res = self.call(
                "github_get_workflow_logs",
                {"repo": PLATFORM_REPO, "run_id": 42, "job_id": 102,
                 "tail": True, "limit": 200})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["job_id"], 102)
        self.assertTrue(res["tail"])
        self.assertTrue(res["truncated"])
        self.assertIn("AssertionError: 1 != 2", res["logs"])
        self.assertIn("/actions/jobs/102/logs", raw_m.call_args[0][0])

    def test_get_commit_checks_states(self):
        is_err, res = self.call(
            "github_get_commit_checks",
            {"repo": PLATFORM_REPO, "ref": "feat/x"})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["overall_conclusion"], "success")
        self.assertEqual(res["total_checks"], 1)

    def test_e2e_agent_dev_workflow_read_patch_verify_pr(self):
        # End-to-end verification: an agent using ONLY WhereverCode GitHub tools
        # searches code, reads with offset, branches, patches, inspects
        # failing CI job tail log, patches fix, sees green checks, opens PR.
        vp._GITHUB_ARCHIVE_CACHE.clear()
        archive_bytes = _make_repo_zip({
            "calc.py": "def add(a, b):\n    return a - b\n"
        })
        self.fake.file_text = "def add(a, b):\n    return a - b\n"
        with mock.patch.object(vp, "_github_http_raw",
                               return_value=archive_bytes):
            is_err, sr = self.call(
                "github_search_code",
                {"repo": PLATFORM_REPO, "query": "def add", "ref": "main"})
        self.assertFalse(is_err, self.text(sr))
        self.assertEqual(sr["items"][0]["path"], "calc.py")

        is_err, rd = self.call(
            "github_read_file",
            {"repo": PLATFORM_REPO, "path": "calc.py", "ref": "main",
             "offset": 0, "limit": 100})
        self.assertFalse(is_err, self.text(rd))
        self.assertIn("return a - b", rd["content"])

        is_err, br = self.call(
            "github_create_branch",
            {"repo": PLATFORM_REPO, "branch": "fix/add-bug",
             "from_ref": "main"})
        self.assertFalse(is_err, self.text(br))

        is_err, pt = self.call(
            "github_apply_patch",
            {"repo": PLATFORM_REPO, "branch": "fix/add-bug", "path": "calc.py",
             "message": "fix add", "expected_head_sha": br["sha"],
             "edits": [{"old_text": "return a - b",
                        "new_text": "return a + b"}]})
        self.assertFalse(is_err, self.text(pt))

        is_err, run_info = self.call(
            "github_get_workflow_run",
            {"repo": PLATFORM_REPO, "run_id": 42})
        self.assertFalse(is_err, self.text(run_info))
        failed_job_id = run_info["failed_jobs"][0]["id"]

        with mock.patch.object(vp, "_github_http_raw",
                               return_value=b"...traceback...\nOK\n"):
            is_err, logs = self.call(
                "github_get_workflow_logs",
                {"repo": PLATFORM_REPO, "run_id": 42,
                 "job_id": failed_job_id, "tail": True})
        self.assertFalse(is_err, self.text(logs))

        is_err, chk = self.call(
            "github_get_commit_checks",
            {"repo": PLATFORM_REPO, "ref": pt["commit"]})
        self.assertFalse(is_err, self.text(chk))
        self.assertEqual(chk["overall_conclusion"], "success")

        is_err, pr = self.call(
            "github_open_pr",
            {"repo": PLATFORM_REPO, "head": "fix/add-bug", "base": "main",
             "title": "Fix add()", "body": "Verified via CI checks."})
        self.assertFalse(is_err, self.text(pr))
        self.assertEqual(pr["number"], 7)


class TestReadFileLineAddressingAndBudgets(GitHubToolsBase):
    def test_line_range_reading_and_metadata(self):
        self.fake.file_text = "\n".join(f"row_{i}" for i in range(1, 21)) + "\n"
        is_err, res = self.call(
            "github_read_file",
            {"repo": PLATFORM_REPO, "path": "app.py", "ref": "main",
             "start_line": 5, "end_line": 8})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["mode"], "line")
        self.assertEqual(res["total_lines"], 20)
        self.assertEqual(res["total_chars"], len(self.fake.file_text))
        self.assertEqual(res["commit_sha"], HEAD_SHA)
        self.assertEqual(res["returned_range"], {"start_line": 5, "end_line": 8})
        self.assertEqual(res["returned_lines"], 4)
        self.assertFalse(res["truncated"])
        self.assertEqual(res["content"], "5: row_5\n6: row_6\n7: row_7\n8: row_8")

    def test_commit_sha_ref_skips_extra_commit_lookup(self):
        self.fake.file_text = "alpha\nbeta\n"
        self.fake.calls.clear()
        is_err, res = self.call(
            "github_read_file",
            {"repo": PLATFORM_REPO, "path": "a.py", "ref": HEAD_SHA})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["commit_sha"], HEAD_SHA)
        commit_calls = [c for c in self.fake.calls if "/commits/" in c[1]]
        self.assertEqual(commit_calls, [])

    def test_start_line_past_eof_returns_empty(self):
        self.fake.file_text = "one\ntwo\n"
        is_err, res = self.call(
            "github_read_file",
            {"repo": PLATFORM_REPO, "path": "a.py", "ref": "main",
             "start_line": 99})
        self.assertFalse(is_err, self.text(res))
        self.assertEqual(res["content"], "")
        self.assertEqual(res["returned_lines"], 0)
        self.assertIsNone(res["returned_range"])
        self.assertFalse(res["truncated"])

    def test_single_line_over_2000_chars_truncated_with_marker(self):
        self.fake.file_text = "short\n" + ("a" * 2500) + "\nend\n"
        is_err, res = self.call(
            "github_read_file",
            {"repo": PLATFORM_REPO, "path": "wide.py", "ref": "main"})
        self.assertFalse(is_err, self.text(res))
        self.assertTrue(res["truncated"])
        self.assertTrue(res["line_truncated"])
        self.assertEqual(res["truncated_lines"], 1)
        out_lines = res["content"].splitlines()
        self.assertEqual(out_lines[0], "1: short")
        self.assertTrue(out_lines[1].startswith("2: " + ("a" * 2000)))
        self.assertTrue(out_lines[1].endswith(" [line truncated]"))
        self.assertEqual(out_lines[2], "3: end")

    def test_circuit_breaker_blocks_lock_map_minified_and_binary(self):
        cases = [
            ("package-lock.json", '{"lockfileVersion": 3}\n', "lock_file"),
            ("frontend/pnpm-lock.yaml", "lockfileVersion: '9.0'\n", "lock_file"),
            ("Cargo.lock", 'version = 3\n', "lock_file"),
            ("go.sum", "example.com/mod v1.0.0 h1:abc=\n", "lock_file"),
            ("dist/app.js.map", '{"version":3,"mappings":"AAAA"}\n', "source_map"),
            ("dist/bundle.min.js", "function a(){return 1}\n", "minified_js"),
        ]
        for path, body, expected_reason in cases:
            self.fake.file_text = body
            is_err, res = self.call(
                "github_read_file",
                {"repo": PLATFORM_REPO, "path": path, "ref": "main"})
            self.assertFalse(is_err, f"{path}: {self.text(res)}")
            self.assertTrue(res["blocked"], path)
            self.assertEqual(res["block_reason"], expected_reason, path)
            self.assertTrue(res["truncated"], path)
            self.assertIn("force=true", res["hint"], path)
            self.assertTrue(res["preview"], path)

            # force=true expands the file normally
            is_err2, res2 = self.call(
                "github_read_file",
                {"repo": PLATFORM_REPO, "path": path, "ref": "main",
                 "force": True})
            self.assertFalse(is_err2, f"{path} force: {self.text(res2)}")
            self.assertFalse(res2.get("blocked", False), path)
            self.assertTrue(res2["content"].startswith("1: "), path)

    def test_circuit_breaker_blocks_binary_by_content_and_extension(self):
        raw_bin = b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDRbinarypayload"
        orig = self.fake

        def serve_bin(method, path, cred, payload=None):
            if method == "GET" and "/contents/" in path:
                return {
                    "type": "file", "sha": "f" * 40, "size": len(raw_bin),
                    "encoding": "base64",
                    "content": base64.b64encode(raw_bin).decode("ascii"),
                }, RATE_INFO
            return orig(method, path, cred, payload)

        with mock.patch.object(vp, "_github_http", serve_bin):
            for path in ("assets/logo.png", "data/opaque.dat"):
                is_err, res = self.call(
                    "github_read_file",
                    {"repo": PLATFORM_REPO, "path": path, "ref": "main"})
                self.assertFalse(is_err, self.text(res))
                self.assertTrue(res["blocked"], path)
                self.assertEqual(res["block_reason"], "binary_file", path)
                self.assertIn("[binary file:", res["preview"], path)

                is_err2, res2 = self.call(
                    "github_read_file",
                    {"repo": PLATFORM_REPO, "path": path, "ref": "main",
                     "force": True})
                self.assertFalse(is_err2, self.text(res2))
                self.assertFalse(res2.get("blocked", False), path)

    def test_blind_read_cap_32768_and_explicit_range_cap_100000(self):
        # ~55,000 chars: exceeds 32768 blind cap, fits under 100000 explicit cap
        lines = [f"line-{i:04d}-" + ("z" * 90) for i in range(1, 551)]
        self.fake.file_text = "\n".join(lines) + "\n"

        # Blind read truncates at <= 32768 chars and gives next_start_line
        is_err, blind = self.call(
            "github_read_file",
            {"repo": PLATFORM_REPO, "path": "large.py", "ref": "main"})
        self.assertFalse(is_err, self.text(blind))
        self.assertTrue(blind["truncated"])
        self.assertEqual(blind["budget_chars"], vp.GITHUB_READ_BLIND_MAX_CHARS)
        self.assertLessEqual(blind["returned_chars"], vp.GITHUB_READ_BLIND_MAX_CHARS)
        self.assertGreater(blind["returned_chars"], 20000)
        self.assertGreater(blind["remaining_lines"], 0)
        self.assertGreater(blind["remaining_chars"], 0)
        self.assertEqual(
            blind["next_start_line"], blind["returned_range"]["end_line"] + 1)
        self.assertIn("start_line=", blind["next_page_hint"])

        # Follow next_start_line to read remainder cleanly
        is_err2, page2 = self.call(
            "github_read_file",
            {"repo": PLATFORM_REPO, "path": "large.py", "ref": "main",
             "start_line": blind["next_start_line"]})
        self.assertFalse(is_err2, self.text(page2))
        self.assertFalse(page2["truncated"])
        self.assertEqual(page2["returned_range"]["end_line"], 550)

        # Explicit range reads the entire ~55,000-char file in one shot
        # (proving read-file tool budget > 6000 MAX_RESULT_CHARS as well)
        is_err3, full_range = self.call(
            "github_read_file",
            {"repo": PLATFORM_REPO, "path": "large.py", "ref": "main",
             "start_line": 1, "end_line": 550})
        self.assertFalse(is_err3, self.text(full_range))
        self.assertFalse(full_range["truncated"])
        self.assertEqual(full_range["budget_chars"], vp.GITHUB_READ_RANGE_MAX_CHARS)
        self.assertEqual(full_range["returned_lines"], 550)
        self.assertGreater(full_range["returned_chars"], 50000)

    def test_role_and_env_adaptive_read_budgets(self):
        lines = [f"L{i:04d}-" + ("q" * 94) for i in range(1, 801)]  # ~80k chars
        self.fake.file_text = "\n".join(lines) + "\n"

        # Coordinator gets higher blind budget (default 65536) than worker (32768)
        coord_id, coord_tok = self.make_agent(
            name="coord_reader", scope="coordinator")
        _, is_err_c, res_c = self.client.tool_text(
            coord_tok, "github_read_file",
            {"repo": PLATFORM_REPO, "path": "big.py", "ref": "main"})
        self.assertFalse(is_err_c, self.text(res_c))
        self.assertEqual(res_c["seat_tier"], "coordinator")
        self.assertEqual(
            res_c["budget_chars"], vp.GITHUB_READ_COORDINATOR_BLIND_MAX_CHARS)
        self.assertGreater(res_c["returned_chars"], vp.GITHUB_READ_BLIND_MAX_CHARS)

        # Free-tier seat gets smaller budget (default 8192 blind / 24576 range)
        with mock.patch.dict(os.environ, {"V5_GITHUB_READ_FREE_SEATS": "ghdev"}):
            is_err_f, res_f = self.call(
                "github_read_file",
                {"repo": PLATFORM_REPO, "path": "big.py", "ref": "main"})
            self.assertFalse(is_err_f, self.text(res_f))
            self.assertEqual(res_f["seat_tier"], "free")
            self.assertEqual(
                res_f["budget_chars"], vp.GITHUB_READ_FREE_BLIND_MAX_CHARS)
            self.assertLessEqual(
                res_f["returned_chars"], vp.GITHUB_READ_FREE_BLIND_MAX_CHARS)

        # Env override for worker blind cap
        with mock.patch.dict(os.environ, {"V5_GITHUB_READ_WORKER_BLIND_MAX_CHARS": "4096"}):
            is_err_w, res_w = self.call(
                "github_read_file",
                {"repo": PLATFORM_REPO, "path": "big.py", "ref": "main"})
            self.assertFalse(is_err_w, self.text(res_w))
            self.assertEqual(res_w["seat_tier"], "worker")
            self.assertEqual(res_w["budget_chars"], 4096)
            self.assertLessEqual(res_w["returned_chars"], 4096)

    def test_tool_level_result_budgets_and_hard_cap(self):
        self.assertEqual(vp._result_budget_for_tool("list_my_tasks"), 6_000)
        self.assertEqual(vp._result_budget_for_tool("github_read_file"), 100_000)
        self.assertEqual(vp._result_budget_for_tool("github_compare"), 120_000)
        self.assertEqual(vp._result_budget_for_tool("get_delivery_diff"), 120_000)
        self.assertEqual(vp._result_budget_for_tool("agent_channel_messages"), 50_000)
        self.assertEqual(vp._result_budget_for_tool("agent_channel_post"), 50_000)
        self.assertEqual(vp._result_hard_cap(), 200_000)

        with mock.patch.dict(os.environ, {
            "V5_RESULT_BUDGET_DEFAULT_CHARS": "7500",
            "V5_RESULT_BUDGET_READ_FILE_CHARS": "150000",
            "V5_RESULT_BUDGET_DIFF_CHARS": "80000",
            "V5_RESULT_BUDGET_HARD_CAP_CHARS": "120000",
        }):
            self.assertEqual(vp._result_budget_for_tool("list_my_tasks"), 7_500)
            # Clamped to global hard cap (120000)
            self.assertEqual(vp._result_budget_for_tool("github_read_file"), 120_000)
            self.assertEqual(vp._result_budget_for_tool("github_compare"), 80_000)
            self.assertEqual(vp._result_hard_cap(), 120_000)

    def test_tool_description_guides_search_and_line_reading(self):
        defn = next(
            d for d in vp.AGENT_TOOL_DEFS if d["name"] == "github_read_file")
        desc = defn["description"]
        self.assertIn("搜索", desc)
        self.assertIn("行号", desc)
        self.assertIn("大文件", desc)
        self.assertIn("默认页", desc)
        props = defn["inputSchema"]["properties"]
        for key in ("repo", "path", "ref", "start_line", "end_line",
                    "force", "offset", "limit"):
            self.assertIn(key, props)


if __name__ == "__main__":
    unittest.main()
