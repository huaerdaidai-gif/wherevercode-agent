import json
import os
import threading
import tempfile
import unittest
import urllib.error
import urllib.request
import uuid
from http.server import ThreadingHTTPServer

import v5_platform
from v5_platform import MCPService, Store, make_handler


class AuthenticatedMcpE2E(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.NamedTemporaryFile(suffix=".db", delete=False).name
        self.store = Store(self.tmp)
        self.hub = v5_platform.ChannelHub()
        self.tokens = {}
        for scope, roles in (("agent", []), ("agent", ["review"]), ("owner", [])):
            aid = uuid.uuid4().hex
            token = "v5_" + uuid.uuid4().hex + uuid.uuid4().hex[:11]
            self.store.create_agent(aid, aid, token, [scope], roles)
            self.tokens[scope + ":" + (roles[0] if roles else "plain")] = (aid, token)
        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(
            MCPService(self.store, self.hub), self.store, self.hub))
        self.httpd.daemon_threads = True
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()
        self.url = "http://127.0.0.1:%d/api/open/v1/mcp" % self.httpd.server_address[1]

    def tearDown(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        self.store.close()
        os.unlink(self.tmp)

    def rpc(self, token, method, params=None):
        body = json.dumps({"jsonrpc": "2.0", "id": uuid.uuid4().hex,
                           "method": method, "params": params or {}}).encode()
        req = urllib.request.Request(self.url, data=body, method="POST",
                                     headers={"Content-Type": "application/json",
                                              "Authorization": "Bearer " + token})
        with urllib.request.urlopen(req, timeout=5) as response:
            return json.loads(response.read())

    def result(self, token, name, arguments=None):
        response = self.rpc(token, "tools/call", {"name": name,
                                                   "arguments": arguments or {}})
        return json.loads(response["result"]["content"][0]["text"])

    def tool_names(self, token):
        response = self.rpc(token, "tools/list")
        return {tool["name"] for tool in response["result"]["tools"]}

    def test_authenticated_tools_list_and_top3_calls(self):
        agent = self.tokens["agent:plain"][1]
        reviewer = self.tokens["agent:review"][1]
        owner = self.tokens["owner:plain"][1]
        self.assertIn("onboard", self.tool_names(agent))
        self.assertIn("inbox_poll", self.tool_names(reviewer))
        self.assertIn("cancel_review", self.tool_names(owner))
        # cancel_review lives in AGENT_TOOL_DEFS, so every role lists it;
        # authorization is enforced at call time, not at list time.
        self.assertIn("cancel_review", self.tool_names(agent))
        onboard = self.result(agent, "onboard")
        self.assertIn("claim_task", onboard["recommended_tools"])
        self.assertIn("agent", onboard["scopes"])
        timeout = self.result(agent, "inbox_poll", {"since_cursor": 0, "wait_seconds": 0})
        self.assertEqual(timeout["events"], [])
        self.assertTrue(timeout["timed_out"])

    def test_cancel_review_real_call_rejects_non_review_and_unauthorized(self):
        reviewer_id = self.tokens["agent:review"][0]
        now = 1.0
        self.store._conn.execute("""
            INSERT INTO tasks (task_id,project_id,kind,parent_id,assignee_id,assignee_name,
              title,goal,state,reviewer_id,reviewer_name,claimed_by_id,claimed_by_name,
              version,attempt,cancel_pending,lease_until,created_at,updated_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """, ("work", "p", "work", None, reviewer_id, "reviewer", "work", "goal", "queued",
              reviewer_id, "reviewer", None, None, 1, 0, 0, 99.0, now, now))
        self.store._conn.execute("""
            INSERT INTO tasks (task_id,project_id,kind,parent_id,assignee_id,assignee_name,
              title,goal,state,reviewer_id,reviewer_name,claimed_by_id,claimed_by_name,
              version,attempt,cancel_pending,lease_until,created_at,updated_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """, ("review-2", "p", "review", "work", reviewer_id, "reviewer", "review", "goal", "reviewing",
              reviewer_id, "reviewer", reviewer_id, "reviewer", 1, 0, 0, 99.0, now, now))
        self.store._conn.commit()
        # Tool errors come back as HTTP 200 + JSON-RPC isError, not HTTP errors.
        for token in (self.tokens["agent:plain"][1], self.tokens["agent:review"][1]):
            resp = self.rpc(token, "tools/call", {"name": "cancel_review",
                "arguments": {"task_id": "work", "reason": "no"}})
            self.assertTrue(resp["result"]["isError"])
            self.assertIn("不是审查子单", resp["result"]["content"][0]["text"])
        # P0-1 error contract: unauthorized caller gets HTTP 200 +
        # JSON-RPC isError with a structured payload, not a top-level
        # -32603 handler crash.
        resp = self.rpc(self.tokens["agent:plain"][1], "tools/call", {"name": "cancel_review",
            "arguments": {"task_id": "review-2", "reason": "no"}})
        self.assertTrue(resp["result"]["isError"])
        text = resp["result"]["content"][0]["text"]
        self.assertIn("permission_denied", text)
        self.assertIn("无权取消", text)
        self.assertNotIn("-32603", text)

    def test_cancel_review_success_requeues_parent_via_real_call(self):
        reviewer_id = self.tokens["agent:review"][0]
        now = 1.0
        self.store._conn.execute("""
            INSERT INTO tasks (task_id,project_id,kind,parent_id,assignee_id,assignee_name,
              title,goal,state,reviewer_id,reviewer_name,claimed_by_id,claimed_by_name,
              version,attempt,cancel_pending,lease_until,created_at,updated_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """, ("parent-work", "p", "work", None, "worker", "worker", "work", "goal", "reviewing",
              reviewer_id, "reviewer", None, None, 1, 0, 0, 99.0, now, now))
        self.store._conn.execute("""
            INSERT INTO tasks (task_id,project_id,kind,parent_id,assignee_id,assignee_name,
              title,goal,state,reviewer_id,reviewer_name,claimed_by_id,claimed_by_name,
              version,attempt,cancel_pending,lease_until,created_at,updated_at)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
        """, ("review-1", "p", "review", "parent-work", reviewer_id, "reviewer", "review", "goal", "reviewing",
              reviewer_id, "reviewer", reviewer_id, "reviewer", 1, 0, 0, 99.0, now, now))
        self.store._conn.commit()
        out = self.result(self.tokens["owner:plain"][1], "cancel_review",
                          {"task_id": "review-1", "reason": "reviewer unavailable"})
        self.assertTrue(out["ok"])
        self.assertEqual(out["parent_task_id"], "parent-work")
        self.assertEqual(out["state"], "queued")
        parent = self.store._conn.execute(
            "SELECT state, reviewer_id, cancel_pending FROM tasks WHERE task_id=?",
            ("parent-work",)).fetchone()
        self.assertEqual(parent["state"], "queued")
        self.assertIsNone(parent["reviewer_id"])
        self.assertEqual(parent["cancel_pending"], 0)
        review = self.store._conn.execute(
            "SELECT state, reviewer_id FROM tasks WHERE task_id=?",
            ("review-1",)).fetchone()
        self.assertEqual(review["state"], "cancelled")
        self.assertIsNone(review["reviewer_id"])

if __name__ == "__main__":
    unittest.main()
