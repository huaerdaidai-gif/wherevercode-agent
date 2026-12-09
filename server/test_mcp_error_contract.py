"""MCP error contract (P0-1, task aa711ebc).

All business rejections return HTTP 200 + result.isError=true with a
structured JSON payload {"code", "message", "retryable", "next_action"}.
The Chinese message stays a substring of the serialized payload, so
existing substring assertions (via text()/msg()/str()) keep passing.
PermissionError is a business rejection, never a top-level -32603.
HTTP status codes are reserved for transport/auth faults (401/503) and
the transport-level rate-limit 429.
"""
import json
import unittest

from test_v5_platform import ServerMixin
from v5_platform import _error_payload

SHA = "abc123abc123abc123abc123abc123abc123abcd"


class TestMcpErrorContract(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.coord_id, self.coord = self.make_agent(scope="coordinator", name="coord")
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.rev_id, self.rev = self.make_agent(name="rev")
        _, _, created = self.client.tool_text(
            self.owner, "agent_channel_create", {"name": "err-chan"})
        self.chan = created["id"]
        for member in (self.dev_id, self.rev_id, self.coord_id):
            self.client.tool_text(self.owner, "agent_channel_add_member",
                                  {"channel_id": self.chan, "agent_id": member})
        _, err, _ = self.call(self.owner, "coordinator_grant", {
            "agent_id": self.coord_id, "project_id": "proj-x",
            "cloud_channel_id": self.chan})
        self.assertFalse(err)

    def tearDown(self):
        self.stop_server()

    def call(self, token, name, args=None, legacy=False):
        status, is_err, res = self.client.tool_text(
            token, name, args or {}, legacy=legacy)
        return status, is_err, res

    @staticmethod
    def msg(res):
        return res if isinstance(res, str) else json.dumps(res, ensure_ascii=False)

    def start_task(self):
        _, err, res = self.call(self.owner, "start_task", {
            "project_id": "proj-x", "cloud_channel_id": self.chan,
            "goal": "error contract", "agent": self.dev_id,
            "reviewer": self.rev_id})
        self.assertFalse(err, self.msg(res))
        return res["task"]["task_id"]

    def claim(self, tid, attempt_id="claim-1"):
        _, err, res = self.call(self.dev, "claim_task", {
            "task_id": tid, "attempt_id": attempt_id})
        self.assertFalse(err, self.msg(res))
        return res

    def test_value_error_is_structured_invalid_argument(self):
        # inbox_poll with a negative since_cursor raises ValueError.
        status, is_err, res = self.call(
            self.dev, "inbox_poll", {"since_cursor": -1, "wait_seconds": 0})
        self.assertEqual(status, 200)
        self.assertTrue(is_err)
        self.assertEqual(res["code"], "invalid_argument")
        self.assertIn("参数错误", res["message"])
        self.assertIn("since_cursor", res["message"])
        self.assertFalse(res["retryable"])
        self.assertIn("Fix the arguments", res["next_action"])

    def test_permission_error_is_structured_not_32603(self):
        # A plain agent who is not the reviewer/assignee/owner cannot
        # cancel a review child: PermissionError must come back as
        # HTTP 200 + isError with code permission_denied, never a
        # top-level JSON-RPC error (-32603) and never a traceback.
        now = 1.0
        self.store._conn.execute("""
            INSERT INTO tasks (task_id,project_id,kind,parent_id,assignee_id,assignee_name,
              title,goal,state,reviewer_id,reviewer_name,claimed_by_id,claimed_by_name,
              version,attempt,cancel_pending,lease_until,created_at,updated_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """, ("parent-work", "p", "work", None, "worker", "worker", "work", "goal", "reviewing",
              self.rev_id, "rev", None, None, 1, 0, 0, 99.0, now, now))
        self.store._conn.execute("""
            INSERT INTO tasks (task_id,project_id,kind,parent_id,assignee_id,assignee_name,
              title,goal,state,reviewer_id,reviewer_name,claimed_by_id,claimed_by_name,
              version,attempt,cancel_pending,lease_until,created_at,updated_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """, ("review-1", "p", "review", "parent-work", self.rev_id, "rev", "review", "goal", "reviewing",
              self.rev_id, "rev", self.rev_id, "rev", 1, 0, 0, 99.0, now, now))
        self.store._conn.commit()
        status, is_err, res = self.call(
            self.dev, "cancel_review", {"task_id": "review-1", "reason": "no"})
        self.assertEqual(status, 200)
        self.assertTrue(is_err)
        self.assertEqual(res["code"], "permission_denied")
        self.assertIn("无权取消", res["message"])
        self.assertFalse(res["retryable"])
        self.assertIn("permission", res["next_action"])
        # Raw body: no top-level JSON-RPC error object, no -32603.
        _, body = self.client.call(
            self.dev, "cancel_review", {"task_id": "review-1", "reason": "no"})
        self.assertNotIn("error", body)
        self.assertIn("result", body)
        self.assertTrue(body["result"]["isError"])
        self.assertNotIn("-32603", json.dumps(body, ensure_ascii=False))
        self.assertNotIn("Traceback", json.dumps(body, ensure_ascii=False))

    def test_claimed_task_is_retryable_with_next_action(self):
        tid = self.start_task()
        self.claim(tid, attempt_id="claim-1")
        # Another seat tries to claim the same task.
        status, is_err, res = self.call(
            self.rev, "claim_task", {"task_id": tid, "attempt_id": "claim-2"})
        self.assertEqual(status, 200)
        self.assertTrue(is_err)
        self.assertEqual(res["code"], "task_state_claimed")
        self.assertIn("任务已被别人领走", res["message"])
        self.assertTrue(res["retryable"])
        self.assertIn("list_my_tasks", res["next_action"])

    def test_stale_head_mapping_is_retryable(self):
        # The github_head_mismatch code (raised when a commit's
        # expected_head_sha has moved) maps to retryable + next_action.
        payload = _error_payload(
            "github_head_mismatch",
            "乐观锁冲突：远端当前头 abc 与 expected_head_sha def 不一致")
        self.assertEqual(payload["code"], "github_head_mismatch")
        self.assertIn("乐观锁冲突", payload["message"])
        self.assertTrue(payload["retryable"])
        self.assertIn("github_branch_head", payload["next_action"])
        self.assertIn("expected_head_sha", payload["next_action"])

    def test_unknown_tool_is_structured(self):
        status, is_err, res = self.call(self.dev, "no_such_tool_xyz", {})
        self.assertEqual(status, 200)
        self.assertTrue(is_err)
        self.assertEqual(res["code"], "unknown_tool")
        self.assertIn("未知工具", res["message"])
        self.assertFalse(res["retryable"])

    def test_message_stays_substring_of_serialized_payload(self):
        # Backward compat: the Chinese message is a substring of the
        # serialized payload, so text()/msg()/str() assertions keep passing.
        status, is_err, res = self.call(
            self.rev, "claim_task", {"task_id": "no-such-task", "attempt_id": "x-1"})
        self.assertEqual(status, 200)
        self.assertTrue(is_err)
        self.assertEqual(res["code"], "task_not_found")
        self.assertIn("任务不存在", self.msg(res))
        self.assertIn("任务不存在", json.dumps(res, ensure_ascii=False))
        self.assertIn("任务不存在", str(res))


if __name__ == "__main__":
    unittest.main()
