"""Integration tests for the self-hosted read-only public MCP surface."""
import base64
import hashlib
import json
import os
import re
import secrets
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.parse
import urllib.request
from http.server import ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from oauth import MCP_RESOURCE, OAUTH_ISSUER, PUBLIC_MCP_RESOURCE
import platform as platform_mod
from public_mcp import PublicMCP, PublicError

OWNER_TOKEN = "owner-test-token-0123456789"
WORKER_TOKEN = "worker-test-token-0123456789"
REDIRECT = "https://chatgpt.com/connector/oauth/callback"


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *args, **kwargs):
        return None


class PublicMCPTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.store = platform_mod.Store(os.path.join(cls.tmp.name, "v5.db"))
        cls.store.create_agent("owner1", "Owner", OWNER_TOKEN,
                               ["owner"], [])
        cls.store.create_agent("worker1", "Worker One", WORKER_TOKEN,
                               ["agent"], [])
        cls.chan_a = cls.store.create_channel("owner1", "Owner", "general")
        cls.chan_b = cls.store.create_channel("owner1", "Owner", "private")
        cls.store.post_message("worker1", "Worker One", cls.chan_a["id"],
                               "hello public world")
        cls.store.post_message("worker1", "Worker One", cls.chan_b["id"],
                               "secret channel text")
        now = platform_mod._now()
        with cls.store._lock:
            cls.store._conn.execute(
                "INSERT INTO tasks (task_id, project_id, kind, assignee_id,"
                " assignee_name, title, goal, state, summary, branch,"
                " commit_sha, created_at, updated_at)"
                " VALUES ('task0001','proj-a','work','worker1','Worker One',"
                " 'Build the thing','goal text','done','did it','feat/x',"
                " 'abc123',?,?)", (now, now))
            cls.store._conn.execute(
                "INSERT INTO tasks (task_id, project_id, kind, parent_id,"
                " reviewer_name, title, goal, state, verdict, feedback,"
                " created_at, updated_at)"
                " VALUES ('review01','proj-a','review','task0001','Reviewer',"
                " 'Review','goal','done','approve','looks good',?,?)",
                (now, now))
            cls.store._conn.commit()
        service = platform_mod.MCPService(cls.store)
        handler = platform_mod.make_handler(service, cls.store)
        cls.server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
        cls.port = cls.server.server_address[1]
        cls.thread = threading.Thread(target=cls.server.serve_forever,
                                      daemon=True)
        cls.thread.start()
        cls.base = f"http://127.0.0.1:{cls.port}"
        cls.opener = urllib.request.build_opener(_NoRedirect())

    @classmethod
    def tearDownClass(cls):
        cls.server.shutdown()
        cls.store.close()
        cls.tmp.cleanup()

    # -- HTTP helpers ----------------------------------------------------
    def request(self, method, path, body=None, token=None, form=False):
        data = None
        headers = {}
        if body is not None:
            if form:
                data = urllib.parse.urlencode(body).encode()
                headers["Content-Type"] = "application/x-www-form-urlencoded"
            else:
                data = json.dumps(body).encode()
                headers["Content-Type"] = "application/json"
        if token:
            headers["Authorization"] = "Bearer " + token
        req = urllib.request.Request(self.base + path, data=data,
                                     headers=headers, method=method)
        try:
            with self.opener.open(req, timeout=10) as resp:
                return resp.status, resp.headers, resp.read().decode()
        except urllib.error.HTTPError as exc:
            return exc.code, exc.headers, exc.read().decode()

    def register_client(self, redirect=REDIRECT, name="Test Client"):
        status, _, body = self.request("POST", "/oauth/register", {
            "client_name": name, "redirect_uris": [redirect],
            "grant_types": ["authorization_code", "refresh_token"],
            "response_types": ["code"],
            "token_endpoint_auth_method": "none"})
        self.assertEqual(status, 201, body)
        return json.loads(body)["client_id"]

    def authorize(self, client_id, scopes, redirect=REDIRECT):
        verifier = secrets.token_urlsafe(48)
        challenge = base64.urlsafe_b64encode(
            hashlib.sha256(verifier.encode()).digest()
        ).rstrip(b"=").decode()
        query = urllib.parse.urlencode({
            "client_id": client_id, "redirect_uri": redirect,
            "response_type": "code", "code_challenge": challenge,
            "code_challenge_method": "S256", "state": "state-1",
            "resource": PUBLIC_MCP_RESOURCE, "scope": " ".join(scopes)})
        status, headers, body = self.request(
            "GET", "/oauth/authorize?" + query)
        return status, headers, body, verifier

    def start_request(self, scopes=("wherevercode.read",
                                    "wherevercode.messages.read")):
        client_id = self.register_client()
        status, _, body, verifier = self.authorize(client_id, scopes)
        self.assertEqual(status, 200, body)
        self.assertNotIn("agent token", body.lower())
        matching = re.search(r'class="code">(\d{6})<', body).group(1)
        request_id = re.search(
            r'name="request_id" value="([^"]+)"', body).group(1)
        nonce = re.search(
            r'name="page_nonce" value="([^"]+)"', body).group(1)
        return client_id, request_id, nonce, matching, verifier, body

    def approve(self, request_id, matching, scopes=None, channel_ids=None,
                open_window=True):
        if open_window:
            status, _, body = self.request(
                "POST", "/api/open/v1/public-mcp/pairing-window",
                {"seconds": 300}, token=OWNER_TOKEN)
            self.assertEqual(status, 200, body)
        payload = {"matching_code": matching}
        if scopes is not None:
            payload["scopes"] = scopes
        if channel_ids is not None:
            payload["channel_ids"] = channel_ids
        return self.request(
            "POST",
            f"/api/open/v1/public-mcp/authorization-requests/{request_id}"
            "/approve", payload, token=OWNER_TOKEN)

    def complete_and_exchange(self, client_id, request_id, nonce, verifier):
        status, headers, body = self.request(
            "POST", "/oauth/authorize/complete",
            {"request_id": request_id, "page_nonce": nonce}, form=True)
        self.assertEqual(status, 302, body)
        location = headers["Location"]
        code = urllib.parse.parse_qs(
            urllib.parse.urlsplit(location).query)["code"][0]
        status, _, body = self.request("POST", "/oauth/token", {
            "grant_type": "authorization_code", "code": code,
            "client_id": client_id, "redirect_uri": REDIRECT,
            "code_verifier": verifier, "resource": PUBLIC_MCP_RESOURCE},
            form=True)
        self.assertEqual(status, 200, body)
        return json.loads(body)

    def grant_tokens(self, scopes=None, channel_ids=None):
        client_id, request_id, nonce, matching, verifier, _ = \
            self.start_request()
        status, _, body = self.approve(request_id, matching, scopes,
                                       channel_ids)
        self.assertEqual(status, 200, body)
        tokens = self.complete_and_exchange(client_id, request_id, nonce,
                                            verifier)
        return client_id, request_id, tokens

    def call_tool(self, token, name, args=None):
        status, _, body = self.request("POST", "/public/mcp", {
            "jsonrpc": "2.0", "id": 1, "method": "tools/call",
            "params": {"name": name, "arguments": args or {}}}, token=token)
        self.assertEqual(status, 200, body)
        return json.loads(body)["result"]

    # -- tests -------------------------------------------------------------
    def test_full_read_only_flow(self):
        _, _, tokens = self.grant_tokens(
            scopes=["wherevercode.read", "wherevercode.messages.read"],
            channel_ids=[self.chan_a["id"]])
        access = tokens["access_token"]
        status, _, body = self.request("POST", "/public/mcp", {
            "jsonrpc": "2.0", "id": 1, "method": "tools/list",
            "params": {}}, token=access)
        self.assertEqual(status, 200, body)
        tools = json.loads(body)["result"]["tools"]
        self.assertEqual([t["name"] for t in tools], [
            "list_projects", "list_agents", "list_channels",
            "list_channel_messages", "list_tasks", "get_task",
            "get_review_result"])
        for tool in tools:
            self.assertTrue(tool["title"])
            self.assertEqual(tool["annotations"], {
                "readOnlyHint": True, "destructiveHint": False,
                "openWorldHint": False, "idempotentHint": True})
        projects = self.call_tool(access, "list_projects")
        self.assertFalse(projects["isError"])
        self.assertIn("proj-a", json.dumps(projects))
        agents = self.call_tool(access, "list_agents")
        self.assertNotIn("scopes", json.dumps(agents))
        self.assertNotIn("lease", json.dumps(agents).lower())
        channels = self.call_tool(access, "list_channels")
        self.assertIn("general", json.dumps(channels))
        self.assertNotIn("private", json.dumps(channels))
        messages = self.call_tool(access, "list_channel_messages",
                                  {"channel_id": self.chan_a["id"]})
        self.assertIn("hello public world", json.dumps(messages))
        self.assertTrue(messages["structuredContent"]["untrusted_content"])
        tasks = self.call_tool(access, "list_tasks",
                               {"project_id": "proj-a"})
        self.assertIn("Build the thing", json.dumps(tasks))
        self.assertNotIn("goal text", json.dumps(tasks))
        task = self.call_tool(access, "get_task", {"task_id": "task0001"})
        self.assertIn("did it", json.dumps(task))
        review = self.call_tool(access, "get_review_result",
                                {"task_id": "task0001"})
        self.assertIn("approve", json.dumps(review))
        # Whitelist enforcement: internal tools are not reachable.
        denied = self.call_tool(access, "start_task", {})
        self.assertTrue(denied["isError"])
        denied = self.call_tool(access, "create_agent", {})
        self.assertTrue(denied["isError"])
        # Cross-channel read is refused.
        denied = self.call_tool(access, "list_channel_messages",
                                {"channel_id": self.chan_b["id"]})
        self.assertTrue(denied["isError"])
        self.assertNotIn("secret channel text", json.dumps(denied))

    def test_default_grant_is_read_only(self):
        _, _, tokens = self.grant_tokens()  # approve with no scopes payload
        self.assertEqual(tokens["scope"], "wherevercode.read")
        denied = self.call_tool(tokens["access_token"],
                                "list_channel_messages",
                                {"channel_id": self.chan_a["id"]})
        self.assertTrue(denied["isError"])

    def test_unapproved_request_gets_no_code_or_token(self):
        client_id, request_id, nonce, matching, verifier, _ = \
            self.start_request()
        status, headers, body = self.request(
            "POST", "/oauth/authorize/complete",
            {"request_id": request_id, "page_nonce": nonce}, form=True)
        self.assertEqual(status, 200)  # still waiting page, no redirect
        self.assertIn("Still waiting", body)
        status, _, body = self.request("POST", "/oauth/token", {
            "grant_type": "authorization_code", "code": "wcpubcode_fake",
            "client_id": client_id, "redirect_uri": REDIRECT,
            "code_verifier": verifier, "resource": PUBLIC_MCP_RESOURCE},
            form=True)
        self.assertEqual(status, 400)

    def test_pairing_window_and_matching_code_gates(self):
        _, request_id, _, matching, _, _ = self.start_request()
        with self.store._lock:
            self.store._conn.execute(
                "UPDATE public_pairing_window SET expires_at=0")
            self.store._conn.commit()
        status, _, body = self.approve(request_id, matching,
                                       open_window=False)
        self.assertEqual(status, 403, body)
        self.assertIn("pairing_window_closed", body)
        status, _, body = self.approve(request_id, "000000"
                                       if matching != "000000" else "111111")
        self.assertEqual(status, 403, body)
        self.assertIn("matching_mismatch", body)
        # Non-owner cannot approve.
        status, _, _ = self.request(
            "POST",
            f"/api/open/v1/public-mcp/authorization-requests/{request_id}"
            "/approve", {"matching_code": matching}, token=WORKER_TOKEN)
        self.assertEqual(status, 403)

    def test_unknown_callback_host_rejected_and_dcr_unverified(self):
        client_id = self.register_client(
            redirect="https://evil.example.com/callback")
        status, headers, body, _ = self.authorize(
            client_id, ["wherevercode.read"],
            redirect="https://evil.example.com/callback")
        self.assertEqual(status, 302)
        self.assertIn("error=invalid_request", headers["Location"])
        _, _, _, _, _, page = self.start_request()
        self.assertIn("unverified client name", page)
        self.assertIn("chatgpt.com", page)

    def test_revoke_kills_access_and_refresh(self):
        _, auth_id, tokens = self.grant_tokens()
        status, _, body = self.request(
            "POST",
            f"/api/open/v1/public-mcp/authorizations/{auth_id}/revoke",
            {}, token=OWNER_TOKEN)
        self.assertEqual(status, 200, body)
        status, _, _ = self.request("POST", "/public/mcp", {
            "jsonrpc": "2.0", "id": 1, "method": "tools/list",
            "params": {}}, token=tokens["access_token"])
        self.assertEqual(status, 401)
        status, _, _ = self.request("POST", "/oauth/token", {
            "grant_type": "refresh_token",
            "refresh_token": tokens["refresh_token"],
            "client_id": "x", "resource": PUBLIC_MCP_RESOURCE}, form=True)
        self.assertEqual(status, 400)

    def test_refresh_rotation_and_replay_kills_chain(self):
        client_id, _, tokens = self.grant_tokens()
        status, _, body = self.request("POST", "/oauth/token", {
            "grant_type": "refresh_token",
            "refresh_token": tokens["refresh_token"],
            "client_id": client_id, "resource": PUBLIC_MCP_RESOURCE},
            form=True)
        self.assertEqual(status, 200, body)
        rotated = json.loads(body)
        self.assertNotEqual(rotated["refresh_token"],
                            tokens["refresh_token"])
        # Replay the old refresh token: whole chain must die.
        status, _, _ = self.request("POST", "/oauth/token", {
            "grant_type": "refresh_token",
            "refresh_token": tokens["refresh_token"],
            "client_id": client_id, "resource": PUBLIC_MCP_RESOURCE},
            form=True)
        self.assertEqual(status, 400)
        status, _, _ = self.request("POST", "/public/mcp", {
            "jsonrpc": "2.0", "id": 1, "method": "tools/list",
            "params": {}}, token=rotated["access_token"])
        self.assertEqual(status, 401)
        status, _, _ = self.request("POST", "/oauth/token", {
            "grant_type": "refresh_token",
            "refresh_token": rotated["refresh_token"],
            "client_id": client_id, "resource": PUBLIC_MCP_RESOURCE},
            form=True)
        self.assertEqual(status, 400)

    def test_public_token_rejected_internally_internal_flow_intact(self):
        _, _, tokens = self.grant_tokens()
        status, _, _ = self.request("POST", "/api/open/v1/mcp", {
            "jsonrpc": "2.0", "id": 1, "method": "tools/list",
            "params": {}}, token=tokens["access_token"])
        self.assertEqual(status, 401)
        # Internal owner token still works on the internal endpoint.
        status, _, body = self.request("POST", "/api/open/v1/mcp", {
            "jsonrpc": "2.0", "id": 1, "method": "tools/list",
            "params": {}}, token=OWNER_TOKEN)
        self.assertEqual(status, 200, body)
        self.assertIn("start_task", body)
        # Internal OAuth authorize page is unchanged (agent token form).
        client_id = self.register_client()
        verifier = secrets.token_urlsafe(48)
        challenge = base64.urlsafe_b64encode(
            hashlib.sha256(verifier.encode()).digest()
        ).rstrip(b"=").decode()
        query = urllib.parse.urlencode({
            "client_id": client_id, "redirect_uri": REDIRECT,
            "response_type": "code", "code_challenge": challenge,
            "code_challenge_method": "S256", "state": "s",
            "resource": MCP_RESOURCE, "scope": "wherevercode"})
        status, _, body = self.request("GET", "/oauth/authorize?" + query)
        self.assertEqual(status, 200, body)
        self.assertIn("WhereverCode agent token", body)

    def test_metadata_advertises_cimd_and_public_scopes(self):
        status, _, body = self.request(
            "GET", "/.well-known/oauth-authorization-server")
        self.assertEqual(status, 200)
        meta = json.loads(body)
        self.assertTrue(meta["client_id_metadata_document_supported"])
        self.assertIn("wherevercode.read", meta["scopes_supported"])
        status, _, body = self.request(
            "GET", "/.well-known/oauth-protected-resource/public/mcp")
        self.assertEqual(status, 200, body)
        meta = json.loads(body)
        self.assertEqual(meta["resource"], PUBLIC_MCP_RESOURCE)
        self.assertEqual(meta["scopes_supported"],
                         ["wherevercode.read",
                          "wherevercode.messages.read"])

    def test_cimd_client_resolution(self):
        document = {
            "client_id": "https://chatgpt.com/oauth/client.json",
            "client_name": "ChatGPT",
            "redirect_uris": [REDIRECT],
            "grant_types": ["authorization_code", "refresh_token"],
            "token_endpoint_auth_method": "none"}
        public = PublicMCP(self.store, cimd_fetcher=lambda url: document)
        client = public._resolve_client(document["client_id"], REDIRECT)
        self.assertTrue(client["verified"])
        self.assertEqual(client["client_name"], "ChatGPT")
        bad = dict(document, client_id="https://chatgpt.com/other.json")
        public = PublicMCP(self.store, cimd_fetcher=lambda url: bad)
        with self.assertRaises(PublicError):
            public._resolve_client(document["client_id"], REDIRECT)
        public = PublicMCP(self.store, cimd_fetcher=lambda url: document)
        wrong_redirect = public._resolve_client(
            document["client_id"], "https://chatgpt.com/other")
        self.assertIsNone(wrong_redirect)

    def test_audit_records_events_without_message_bodies(self):
        _, auth_id, tokens = self.grant_tokens(
            scopes=["wherevercode.read", "wherevercode.messages.read"],
            channel_ids=[self.chan_a["id"]])
        self.call_tool(tokens["access_token"], "list_channel_messages",
                       {"channel_id": self.chan_a["id"]})
        status, _, body = self.request(
            "GET", "/api/open/v1/public-mcp/audit", token=OWNER_TOKEN)
        self.assertEqual(status, 200, body)
        self.assertIn("authorization_approved", body)
        self.assertIn("tool_call", body)
        self.assertNotIn("hello public world", body)


if __name__ == "__main__":
    unittest.main()
