#!/usr/bin/env python3
"""Tests for the pairing-code issue/redeem flow (task 74c00bc7).

Owner-only MCP tool create_pairing_code issues a one-time code
(pair_..., stored only as a SHA-256 hash); the unauthenticated HTTP
route POST /api/open/v1/pairing/redeem exchanges it exactly once for a
real Agent token minted through Store.create_agent_token.

Runs the real server in-process on 127.0.0.1 with --no-tls semantics
(plain HTTP via make_handler + ThreadingHTTPServer), same wiring as
test_platform.py. No codes or tokens are printed.
"""

import base64
import hashlib
import json
import os
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
import uuid
from http.server import ThreadingHTTPServer

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import platform  # noqa: E402
from platform import MCPService, Store, PlatformError, make_handler  # noqa: E402


def _uid(prefix):
    return f"{prefix}-{uuid.uuid4().hex[:10]}"


def _agent_token():
    return "v5_" + uuid.uuid4().hex + uuid.uuid4().hex[:11]


class _RpcClient:
    def __init__(self, port):
        self.base = f"http://127.0.0.1:{port}/api/open/v1/mcp"

    def rpc(self, method, params=None, token=None, req_id=1):
        body = json.dumps({"jsonrpc": "2.0", "id": req_id,
                           "method": method, "params": params or {}}).encode()
        req = urllib.request.Request(self.base, data=body, method="POST")
        req.add_header("Content-Type", "application/json")
        if token:
            req.add_header("Authorization", "Bearer " + token)
        try:
            with urllib.request.urlopen(req, timeout=10) as resp:
                raw = resp.read().decode()
                return resp.status, (json.loads(raw) if raw.strip() else None)
        except urllib.error.HTTPError as exc:
            raw = exc.read().decode()
            return exc.code, (json.loads(raw) if raw.strip() else None)

    def tool_text(self, token, name, arguments=None):
        status, body = self.rpc(
            "tools/call", {"name": name, "arguments": arguments or {}},
            token=token)
        result = (body or {}).get("result") or {}
        content = result.get("content") or [{}]
        text = content[0].get("text", "")
        try:
            parsed = json.loads(text)
        except (ValueError, TypeError):
            parsed = text
        return status, result.get("isError", False), parsed


def _post_raw(port, path, body_bytes):
    req = urllib.request.Request(
        f"http://127.0.0.1:{port}{path}", data=body_bytes, method="POST")
    req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=10) as resp:
            raw = resp.read().decode()
            return resp.status, (json.loads(raw) if raw.strip() else None)
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode()
        return exc.code, (json.loads(raw) if raw.strip() else None)


def _post_json(port, path, obj):
    return _post_raw(port, path, json.dumps(obj).encode())


class PairingMixin:
    @classmethod
    def start_server(cls):
        cls.tmp = tempfile.TemporaryDirectory()
        cls.db = os.path.join(cls.tmp.name, "v5.db")
        cls.store = Store(cls.db, lease_seconds=7200)
        cls.hub = platform.ChannelHub()
        service = MCPService(cls.store, cls.hub)
        cls.httpd = ThreadingHTTPServer(
            ("127.0.0.1", 0), make_handler(service, cls.store, cls.hub))
        cls.httpd.daemon_threads = True
        cls.port = cls.httpd.server_address[1]
        cls.thread = threading.Thread(target=cls.httpd.serve_forever,
                                      daemon=True)
        cls.thread.start()
        cls.client = _RpcClient(cls.port)

    @classmethod
    def stop_server(cls):
        cls.httpd.shutdown()
        cls.httpd.server_close()
        cls.store.close()
        cls.tmp.cleanup()

    def make_agent(self, scope="agent", name=None):
        agent_id = _uid("agent")
        cred = _agent_token()
        self.store.create_agent(agent_id, name or agent_id, cred,
                                [scope], [])
        return agent_id, cred

    def make_owner(self):
        return self.make_agent(scope="owner", name="owner")


class TestStorePairing(PairingMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()

    def tearDown(self):
        self.stop_server()

    def test_redeem_success_and_token_authenticates(self):
        target_id, _ = self.make_agent(name="target")
        code, record = self.store.create_pairing_code(
            target_id, "iPhone 登陆", "owner-1", 600)
        self.assertTrue(code.startswith("pair_"))
        self.assertEqual(record["agent_id"], target_id)
        self.assertGreater(record["expires_at"], time.time())
        # Only the hash is stored; the plaintext code is nowhere in the DB.
        row = self.store._conn.execute(
            "SELECT code_hash, issued_token_id, redeemed_at"
            " FROM pairing_codes").fetchone()
        self.assertEqual(
            row["code_hash"],
            hashlib.sha256(code.encode("utf-8")).hexdigest())
        self.assertNotEqual(row["code_hash"], code)
        self.assertIsNone(row["issued_token_id"])
        result = self.store.redeem_pairing_code(code)
        self.assertEqual(result["agent_id"], target_id)
        self.assertEqual(result["name"], "iPhone 登陆")
        self.assertTrue(result["token"].startswith("v5_"))
        self.assertTrue(result["token_id"])
        self.assertTrue(result["hint"])
        agent = self.store.authenticate(result["token"])
        self.assertEqual(agent["id"], target_id)
        row = self.store._conn.execute(
            "SELECT issued_token_id, redeemed_at FROM pairing_codes"
            ).fetchone()
        self.assertEqual(row["issued_token_id"], result["token_id"])
        self.assertIsNotNone(row["redeemed_at"])

    def test_second_redeem_fails_invalid(self):
        target_id, _ = self.make_agent()
        code, _ = self.store.create_pairing_code(
            target_id, "tok", "owner-1", 600)
        self.store.redeem_pairing_code(code)
        with self.assertRaises(PlatformError) as ctx:
            self.store.redeem_pairing_code(code)
        self.assertEqual(ctx.exception.code, "pairing_code_invalid")
        self.assertEqual(ctx.exception.http_status, 404)

    def test_expired_code_fails(self):
        target_id, _ = self.make_agent()
        code, _ = self.store.create_pairing_code(
            target_id, "tok", "owner-1", 600)
        with self.store._lock:
            self.store._conn.execute(
                "UPDATE pairing_codes SET expires_at=?",
                (time.time() - 1,))
            self.store._conn.commit()
        with self.assertRaises(PlatformError) as ctx:
            self.store.redeem_pairing_code(code)
        self.assertEqual(ctx.exception.code, "pairing_code_expired")
        self.assertEqual(ctx.exception.http_status, 410)

    def test_unknown_code_fails(self):
        with self.assertRaises(PlatformError) as ctx:
            self.store.redeem_pairing_code("pair_doesnotexist")
        self.assertEqual(ctx.exception.code, "pairing_code_invalid")
        self.assertEqual(ctx.exception.http_status, 404)

    def test_create_for_missing_or_disabled_agent_fails(self):
        with self.assertRaises(PlatformError):
            self.store.create_pairing_code("no-such-agent", "tok",
                                           "owner-1", 600)
        target_id, _ = self.make_agent()
        self.store.set_agent_enabled(target_id, False)
        with self.assertRaises(PlatformError):
            self.store.create_pairing_code(target_id, "tok", "owner-1",
                                           600)

    def test_create_with_bad_name_fails(self):
        target_id, _ = self.make_agent()
        with self.assertRaises(PlatformError):
            self.store.create_pairing_code(target_id, "  ", "owner-1",
                                           600)


class TestPairingTool(PairingMixin, unittest.TestCase):
    def setUp(self):
        self.start_server()

    def tearDown(self):
        self.stop_server()

    def test_owner_issues_code_and_link(self):
        _, owner_cred = self.make_owner()
        target_id, _ = self.make_agent(name="target")
        status, is_error, res = self.client.tool_text(
            owner_cred, "create_pairing_code",
            {"agent_id": target_id, "name": "iPhone 登陆",
             "base_url": "https://example.com"})
        self.assertEqual(status, 200)
        self.assertFalse(is_error)
        self.assertTrue(res["code"].startswith("pair_"))
        self.assertEqual(res["agent_id"], target_id)
        self.assertEqual(res["name"], "iPhone 登陆")
        self.assertGreater(res["expires_at"], time.time())
        link = res["pairing_link"]
        self.assertTrue(link.startswith("wherevercode://pair?u="))
        query = link.split("?", 1)[1]
        params = dict(p.split("=", 1) for p in query.split("&"))
        padded = params["u"] + "=" * (-len(params["u"]) % 4)
        self.assertEqual(
            base64.urlsafe_b64decode(padded).decode("utf-8"),
            "https://example.com")
        self.assertEqual(params["c"], res["code"])
        # The issued code really redeems.
        result = self.store.redeem_pairing_code(res["code"])
        self.assertEqual(result["agent_id"], target_id)

    def test_no_base_url_no_link(self):
        _, owner_cred = self.make_owner()
        target_id, _ = self.make_agent()
        _, is_error, res = self.client.tool_text(
            owner_cred, "create_pairing_code",
            {"agent_id": target_id, "name": "tok"})
        self.assertFalse(is_error)
        self.assertNotIn("pairing_link", res)

    def test_ttl_default_and_clamped(self):
        _, owner_cred = self.make_owner()
        target_id, _ = self.make_agent()
        before = time.time()
        _, is_error, res = self.client.tool_text(
            owner_cred, "create_pairing_code",
            {"agent_id": target_id, "name": "tok", "ttl_seconds": 10})
        self.assertFalse(is_error)
        # 10 clamps up to the 60-second floor.
        self.assertGreaterEqual(res["expires_at"], before + 59)
        self.assertLessEqual(res["expires_at"], time.time() + 61)
        _, is_error, res = self.client.tool_text(
            owner_cred, "create_pairing_code",
            {"agent_id": target_id, "name": "tok", "ttl_seconds": 99999})
        self.assertFalse(is_error)
        self.assertGreater(res["expires_at"], time.time() + 3500)
        self.assertLessEqual(res["expires_at"], time.time() + 3601)

    def test_non_owner_cannot_see_or_call_tool(self):
        agent_id, agent_cred = self.make_agent()
        _, body = self.client.rpc("tools/list", token=agent_cred)
        names = {t["name"] for t in body["result"]["tools"]}
        self.assertNotIn("create_pairing_code", names)
        status, is_error, text = self.client.tool_text(
            agent_cred, "create_pairing_code",
            {"agent_id": agent_id, "name": "tok"})
        self.assertEqual(status, 200)
        self.assertTrue(is_error)
        # Structured error payload: unknown_tool, no hint the tool exists.
        self.assertEqual(text.get("code"), "unknown_tool")
        self.assertIn("未知工具", text.get("message", ""))

    def test_owner_tool_missing_agent_errors(self):
        _, owner_cred = self.make_owner()
        _, is_error, _ = self.client.tool_text(
            owner_cred, "create_pairing_code",
            {"agent_id": "no-such-agent", "name": "tok"})
        self.assertTrue(is_error)


class TestPairingHttp(PairingMixin, unittest.TestCase):
    PATH = "/api/open/v1/pairing/redeem"

    def setUp(self):
        self.start_server()

    def tearDown(self):
        self.stop_server()

    def test_http_redeem_round_trip_no_bearer(self):
        _, owner_cred = self.make_owner()
        target_id, _ = self.make_agent(name="target")
        _, is_error, res = self.client.tool_text(
            owner_cred, "create_pairing_code",
            {"agent_id": target_id, "name": "App 登陆"})
        self.assertFalse(is_error)
        status, body = _post_json(self.port, self.PATH,
                                  {"code": res["code"]})
        self.assertEqual(status, 200)
        self.assertTrue(body["ok"])
        self.assertEqual(body["agent_id"], target_id)
        self.assertEqual(body["name"], "App 登陆")
        self.assertTrue(body["token_id"])
        self.assertTrue(body["hint"])
        # The redeemed token is a working credential.
        agent = self.store.authenticate(body["token"])
        self.assertEqual(agent["id"], target_id)
        # Second redeem over HTTP fails as invalid.
        status, body = _post_json(self.port, self.PATH,
                                  {"code": res["code"]})
        self.assertEqual(status, 404)
        self.assertFalse(body["ok"])
        self.assertEqual(body["error"], "pairing_code_invalid")

    def test_http_unknown_and_expired(self):
        status, body = _post_json(self.port, self.PATH,
                                  {"code": "pair_nope"})
        self.assertEqual(status, 404)
        self.assertEqual(body["error"], "pairing_code_invalid")
        target_id, _ = self.make_agent()
        code, _ = self.store.create_pairing_code(
            target_id, "tok", "owner-1", 600)
        with self.store._lock:
            self.store._conn.execute(
                "UPDATE pairing_codes SET expires_at=?",
                (time.time() - 5,))
            self.store._conn.commit()
        status, body = _post_json(self.port, self.PATH, {"code": code})
        self.assertEqual(status, 410)
        self.assertFalse(body["ok"])
        self.assertEqual(body["error"], "pairing_code_expired")

    def test_http_bad_request(self):
        status, body = _post_raw(self.port, self.PATH, b"{not json")
        self.assertEqual(status, 400)
        self.assertFalse(body["ok"])
        self.assertEqual(body["error"], "bad_request")
        status, body = _post_json(self.port, self.PATH, {})
        self.assertEqual(status, 400)
        self.assertEqual(body["error"], "bad_request")
        status, body = _post_json(self.port, self.PATH, {"code": "  "})
        self.assertEqual(status, 400)
        self.assertEqual(body["error"], "bad_request")


if __name__ == "__main__":
    unittest.main()
