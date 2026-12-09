# Query-token auth fallback for the MCP endpoint (2026-12-01, owner
# request): connector clients whose form has only a name and a URL
# (e.g. Grok custom connectors) cannot send an Authorization header.
# For those, the agent token may be presented as the `token` URL query
# parameter on POST /api/open/v1/mcp. Header auth stays primary: the
# fallback applies only when no Bearer header is present, and a bogus
# header is never rescued by a valid query token.
import json
import unittest
import urllib.error
import urllib.request

from test_v5_platform import ServerMixin


class TestQueryTokenAuth(ServerMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.dev_id, self.dev = self.make_agent(name="dev")

    def tearDown(self):
        self.stop_server()

    def raw_call(self, query="", header_token=None, tool="list_my_tasks"):
        url = "http://127.0.0.1:%d/api/open/v1/mcp%s" % (self.port, query)
        body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": "tools/call",
                           "params": {"name": tool,
                                      "arguments": {}}}).encode()
        req = urllib.request.Request(url, data=body, method="POST")
        req.add_header("Content-Type", "application/json")
        if header_token is not None:
            req.add_header("Authorization", "Bearer " + header_token)
        try:
            with urllib.request.urlopen(req, timeout=15) as resp:
                return resp.status, json.loads(resp.read())
        except urllib.error.HTTPError as exc:
            return exc.code, {}

    def test_no_credentials_still_401(self):
        status, _ = self.raw_call()
        self.assertEqual(status, 401)

    def test_query_token_authenticates_as_its_agent(self):
        _, _, created = self.client.tool_text(
            self.owner, "start_task",
            {"project_id": "proj-q", "goal": "query token task",
             "agent": self.dev_id})
        task_id = created["task"]["task_id"]
        status, body = self.raw_call(query="?token=" + self.dev)
        self.assertEqual(status, 200, body)
        text = body["result"]["content"][0]["text"]
        ids = [t["task_id"] for t in json.loads(text)["tasks"]]
        self.assertIn(task_id, ids)

    def test_query_token_bogus_401(self):
        status, _ = self.raw_call(query="?token=v5_bogus")
        self.assertEqual(status, 401)

    def test_header_auth_unchanged(self):
        status, _ = self.raw_call(header_token=self.dev)
        self.assertEqual(status, 200)

    def test_bogus_header_not_rescued_by_query_token(self):
        status, _ = self.raw_call(query="?token=" + self.dev,
                                  header_token="v5_bogus")
        self.assertEqual(status, 401)


if __name__ == "__main__":
    unittest.main()
