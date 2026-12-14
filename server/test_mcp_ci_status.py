import unittest
from unittest import mock

import platform as vp


REPO = "huaerdaidai-gif/wherevercode-v5-platform"
COMMIT = "a" * 40
CREDENTIAL = "fake-credential"


class TestMcpCiStatus(unittest.TestCase):
    def call_with(self, responses):
        def fake(method, path, credential, payload=None):
            self.assertEqual(credential, CREDENTIAL)
            for matcher, response in responses:
                if matcher(path):
                    if isinstance(response, Exception):
                        raise response
                    return response, {"remaining": 4999, "reset": 0}
            self.fail("unexpected GitHub request: " + method + " " + path)
        with mock.patch.object(vp, "_github_http", side_effect=fake):
            return vp._github_get_ci_status(REPO, COMMIT, CREDENTIAL)

    def test_all_green(self):
        result = self.call_with([
            (lambda p: "/actions/runs?" in p,
             {"workflow_runs": [{"id": 1, "name": "CI", "head_sha": COMMIT,
                                 "status": "completed", "conclusion": "success",
                                 "html_url": "https://example/run/1"}]}),
            (lambda p: "/actions/runs/1/jobs" in p,
             {"jobs": [{"id": 11, "name": "tests", "status": "completed",
                        "conclusion": "success", "html_url": "https://example/job/11"}]}),
            (lambda p: "/status?" in p,
             {"state": "success", "statuses": [{"context": "lint", "state": "success"}]}),
        ])
        self.assertEqual(result["conclusion"], "success")
        self.assertEqual(result["jobs"][0]["name"], "tests")
        self.assertEqual(result["statuses"][0]["context"], "lint")
        self.assertFalse(result["missing"])

    def test_failed_job_wins(self):
        result = self.call_with([
            (lambda p: "/actions/runs?" in p,
             {"workflow_runs": [{"id": 2, "head_sha": COMMIT,
                                 "status": "completed", "conclusion": "failure"}]}),
            (lambda p: "/actions/runs/2/jobs" in p,
             {"jobs": [{"id": 22, "name": "tests", "status": "completed",
                        "conclusion": "failure"}]}),
            (lambda p: "/status?" in p, {"state": "success", "statuses": []}),
        ])
        self.assertEqual(result["conclusion"], "failure")

    def test_403_is_partial_not_success(self):
        denied = vp.PlatformError("GitHub API 返回 403", 502, "github_api_error")
        denied.upstream_status = 403
        result = self.call_with([
            (lambda p: "/actions/runs?" in p, denied),
            (lambda p: "/status?" in p, {"state": "success", "statuses": []}),
        ])
        self.assertTrue(result["partial"])
        self.assertIn("actions_workflow_runs", result["missing"])
        self.assertEqual(result["conclusion"], "unknown")

    def test_empty_results_are_unknown(self):
        result = self.call_with([
            (lambda p: "/actions/runs?" in p, {"workflow_runs": []}),
            (lambda p: "/status?" in p, {"state": "pending", "statuses": []}),
        ])
        self.assertEqual(result["runs"], [])
        self.assertEqual(result["jobs"], [])
        self.assertEqual(result["conclusion"], "pending")

    def test_in_progress_run_is_pending_not_success(self):
        # G1: a run/job whose status is not "completed" is still in flight;
        # its conclusion is null, so conclusion-only math would miss it and
        # the combined commit state (success) would wrongly report success.
        result = self.call_with([
            (lambda p: "/actions/runs?" in p,
             {"total_count": 1, "workflow_runs": [
                 {"id": 1, "name": "CI", "head_sha": COMMIT,
                  "status": "in_progress", "conclusion": None,
                  "html_url": "https://example/run/1"}]}),
            (lambda p: "/actions/runs/1/jobs" in p,
             {"total_count": 1, "jobs": [
                 {"id": 11, "name": "tests", "status": "in_progress",
                  "conclusion": None, "html_url": "https://example/job/11"}]}),
            (lambda p: "/status?" in p,
             {"state": "success", "statuses": [{"context": "lint", "state": "success"}]}),
        ])
        self.assertEqual(result["conclusion"], "pending")

    def test_in_progress_job_is_pending_not_success(self):
        # G1, second shape: the run is completed/success but one job is
        # still running; the whole commit must not be reported success.
        result = self.call_with([
            (lambda p: "/actions/runs?" in p,
             {"total_count": 1, "workflow_runs": [
                 {"id": 1, "name": "CI", "head_sha": COMMIT,
                  "status": "completed", "conclusion": "success",
                  "html_url": "https://example/run/1"}]}),
            (lambda p: "/actions/runs/1/jobs" in p,
             {"total_count": 1, "jobs": [
                 {"id": 11, "name": "tests", "status": "in_progress",
                  "conclusion": None, "html_url": "https://example/job/11"}]}),
            (lambda p: "/status?" in p,
             {"state": "success", "statuses": [{"context": "lint", "state": "success"}]}),
        ])
        self.assertEqual(result["conclusion"], "pending")

    def test_pagination_collects_all_pages(self):
        # G2: page 1 alone is all green; the failed run is on page 2. If
        # pagination stopped at page 1 the conclusion would be success.
        result = self.call_with([
            (lambda p: "/actions/runs?" in p and "&page=1" in p,
             {"total_count": 2, "workflow_runs": [
                 {"id": 1, "name": "CI", "head_sha": COMMIT,
                  "status": "completed", "conclusion": "success",
                  "html_url": "https://example/run/1"}]}),
            (lambda p: "/actions/runs?" in p and "&page=2" in p,
             {"total_count": 2, "workflow_runs": [
                 {"id": 2, "name": "CI", "head_sha": COMMIT,
                  "status": "completed", "conclusion": "failure",
                  "html_url": "https://example/run/2"}]}),
            (lambda p: "/actions/runs/1/jobs" in p,
             {"total_count": 1, "jobs": [
                 {"id": 11, "name": "tests", "status": "completed",
                  "conclusion": "success", "html_url": "https://example/job/11"}]}),
            (lambda p: "/actions/runs/2/jobs" in p,
             {"total_count": 1, "jobs": [
                 {"id": 22, "name": "tests", "status": "completed",
                  "conclusion": "failure", "html_url": "https://example/job/22"}]}),
            (lambda p: "/status?" in p,
             {"state": "success", "statuses": []}),
        ])
        self.assertEqual(len(result["runs"]), 2)
        self.assertEqual(result["conclusion"], "failure")
        self.assertFalse(result["truncated"])

    def test_truncated_page_failure_is_unknown_not_success(self):
        # G2: the second page fails mid-list. The first page is all green
        # and the commit status is success, but the data is incomplete, so
        # the conclusion must be unknown, never success.
        denied = vp.PlatformError("GitHub API 返回 502", 502, "github_api_error")
        denied.upstream_status = 502
        result = self.call_with([
            (lambda p: "/actions/runs?" in p and "&page=1" in p,
             {"total_count": 2, "workflow_runs": [
                 {"id": 1, "name": "CI", "head_sha": COMMIT,
                  "status": "completed", "conclusion": "success",
                  "html_url": "https://example/run/1"}]}),
            (lambda p: "/actions/runs?" in p and "&page=2" in p, denied),
            (lambda p: "/actions/runs/1/jobs" in p,
             {"total_count": 1, "jobs": [
                 {"id": 11, "name": "tests", "status": "completed",
                  "conclusion": "success", "html_url": "https://example/job/11"}]}),
            (lambda p: "/status?" in p,
             {"state": "success", "statuses": []}),
        ])
        self.assertTrue(result["partial"])
        self.assertTrue(result["truncated"])
        self.assertIn("actions_workflow_runs", result["missing"])
        self.assertEqual(result["conclusion"], "unknown")


    def test_statuses_pagination_collects_all_pages(self):
        # Commit statuses paginate too: page 1 alone is green, the failed
        # context is on page 2. Stopping at page 1 would report success
        # over an unseen failure.
        result = self.call_with([
            (lambda p: "/actions/runs?" in p,
             {"total_count": 1, "workflow_runs": [
                 {"id": 1, "name": "CI", "head_sha": COMMIT,
                  "status": "completed", "conclusion": "success",
                  "html_url": "https://example/run/1"}]}),
            (lambda p: "/actions/runs/1/jobs" in p,
             {"total_count": 1, "jobs": [
                 {"id": 11, "name": "tests", "status": "completed",
                  "conclusion": "success", "html_url": "https://example/job/11"}]}),
            (lambda p: "/status?" in p and "&page=1" in p,
             {"state": "failure", "total_count": 2,
              "statuses": [{"context": "lint", "state": "success"}]}),
            (lambda p: "/status?" in p and "&page=2" in p,
             {"state": "failure", "total_count": 2,
              "statuses": [{"context": "deploy", "state": "failure"}]}),
        ])
        self.assertEqual(len(result["statuses"]), 2)
        self.assertEqual(result["conclusion"], "failure")
        self.assertFalse(result["truncated"])
        self.assertFalse(result["missing"])

    def test_statuses_page_failure_is_unknown_not_success(self):
        # The second statuses page fails mid-list. Page 1, the runs, the
        # jobs and the combined state all look green, but the status list
        # is incomplete, so the conclusion must be unknown, never success.
        denied = vp.PlatformError("GitHub API 返回 502", 502, "github_api_error")
        denied.upstream_status = 502
        result = self.call_with([
            (lambda p: "/actions/runs?" in p,
             {"total_count": 1, "workflow_runs": [
                 {"id": 1, "name": "CI", "head_sha": COMMIT,
                  "status": "completed", "conclusion": "success",
                  "html_url": "https://example/run/1"}]}),
            (lambda p: "/actions/runs/1/jobs" in p,
             {"total_count": 1, "jobs": [
                 {"id": 11, "name": "tests", "status": "completed",
                  "conclusion": "success", "html_url": "https://example/job/11"}]}),
            (lambda p: "/status?" in p and "&page=1" in p,
             {"state": "success", "total_count": 2,
              "statuses": [{"context": "lint", "state": "success"}]}),
            (lambda p: "/status?" in p and "&page=2" in p, denied),
        ])
        self.assertTrue(result["partial"])
        self.assertTrue(result["truncated"])
        self.assertIn("commit_statuses", result["missing"])
        self.assertEqual(result["conclusion"], "unknown")


if __name__ == "__main__":
    unittest.main()
