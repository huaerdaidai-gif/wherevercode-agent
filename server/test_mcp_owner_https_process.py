# Owner-auth evidence over real cross-process HTTPS (release task
# 02548fcc, swapped-review threshold item 2026-12-01): the earlier
# HTTPS process proof covers an AGENT bearer token only. This case
# pins the owner boundary on the same real entry point:
#   - an owner-scope token sees and can call owner-only tools;
#   - an agent token neither sees them nor can call them (the
#     refusal is the same "unknown tool" tool-error as a truly
#     unknown tool, by design);
#   - a coordinator token (a delegated, scope-limited principal)
#     is likewise refused on owner-only tools;
#   - a revoked owner token is refused at the transport (401);
#   - an expired OAuth access token for an owner agent is refused
#     at the transport (401).
# Server and client are separate processes talking over verified
# HTTPS on localhost; credentials appear only as hash fingerprints.
import hashlib
import json
import os
import socket
import sqlite3
import subprocess
import sys
import tempfile
import time
import unittest
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

CLIENT = r'''
import hashlib, json, os, ssl, sys, urllib.request, urllib.error

url, cert, token, mode = sys.argv[1:5]
ctx = ssl.create_default_context(cafile=cert)

def rpc(method, params, auth=True):
    body = json.dumps({"jsonrpc": "2.0", "id": 1, "method": method,
                       "params": params}).encode()
    req = urllib.request.Request(url, data=body, method="POST")
    req.add_header("Content-Type", "application/json")
    if auth:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, context=ctx, timeout=15) as resp:
            return resp.status, json.loads(resp.read())
    except urllib.error.HTTPError as e:
        return e.code, {}

print(f"client_pid={os.getpid()} mode={mode} token_fp="
      + hashlib.sha256(token.encode()).hexdigest()[:8])
status, _ = rpc("initialize", {"protocolVersion": "2024-11-05"}, False)
print(f"initialize -> {status}")
assert status == 200, status

if mode in ("revoked", "expired"):
    status, _ = rpc("tools/call",
                    {"name": "list_my_tasks", "arguments": {}}, True)
    print(f"tools/call with {mode} credential -> {status}")
    assert status == 401, status
    print("CLIENT PHASE OK")
    sys.exit(0)

status, body = rpc("tools/list", {}, True)
print(f"tools/list -> {status}")
assert status == 200, status
names = [t["name"] for t in body["result"]["tools"]]
print(f"tools/list count={len(names)}")
# The true owner-only set (never in the coordinator set, by the
# platform's own design note): token issuance and grant tools.
owner_only = [n for n in ("issue_agent_token", "coordinator_list_grants")
              if n in names]

def call(name, args=None):
    s, b = rpc("tools/call",
               {"name": name, "arguments": args or {}}, True)
    assert s == 200, (name, s)
    result = b["result"]
    text = "".join(part.get("text", "")
                   for part in result.get("content", []))
    return result.get("isError") is True, text

if mode == "owner":
    assert owner_only == ["issue_agent_token",
                          "coordinator_list_grants"], owner_only
    is_err, text = call("coordinator_list_grants",
                        {"agent_id": "coord-acct"})
    print(f"owner tools/call coordinator_list_grants isError={is_err}")
    assert not is_err, text[:200]
    is_err, text = call("list_agents")
    print(f"owner tools/call list_agents isError={is_err}")
    assert not is_err, text[:200]
    assert "owner-acct" in text, text[:200]
elif mode in ("agent", "coord"):
    assert owner_only == [], owner_only
    is_err, text = call("issue_agent_token")
    print(f"{mode} tools/call issue_agent_token isError={is_err}")
    assert is_err, text[:200]
else:
    raise AssertionError(f"unknown mode {mode}")
print("CLIENT PHASE OK")
'''


def _free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


class TestOwnerHttpsCrossProcess(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.db = os.path.join(self.tmp, "v5.db")
        self.tokens = {
            "owner-acct": "v5_" + "aa" * 24,
            "plain-agent": "v5_" + "bb" * 24,
            "coord-acct": "v5_" + "cc" * 24,
            "expired-owner": "v5_" + "dd" * 24,
        }
        from v5_platform import Store, _hash_token
        from v5_oauth import MCP_RESOURCE
        store = Store(self.db)
        store.create_agent("owner-acct", "owner-acct",
                           self.tokens["owner-acct"], ["owner"], [])
        store.create_agent("plain-agent", "plain-agent",
                           self.tokens["plain-agent"], ["agent"], [])
        store.create_agent("coord-acct", "coord-acct",
                           self.tokens["coord-acct"],
                           ["agent", "coordinator"], [])
        store.create_agent("expired-owner", "expired-owner",
                           self.tokens["expired-owner"], ["owner"], [])
        now = time.time()
        store._conn.execute(
            "INSERT INTO oauth_tokens (token_hash, token_type,"
            " agent_id, client_id, resource, created_at, expires_at,"
            " source_token_id) VALUES (?,?,?,?,?,?,?,?)",
            (_hash_token(self.tokens["expired-owner"]), "access",
             "expired-owner", "owner-https-test", MCP_RESOURCE,
             now - 3600, now - 60, None))
        store._conn.commit()
        store.close()
        self.cert = os.path.join(self.tmp, "cert.pem")
        self.key = os.path.join(self.tmp, "key.pem")
        subprocess.run(
            ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
             "-days", "1", "-subj", "/CN=localhost",
             "-addext", "subjectAltName=DNS:localhost,IP:127.0.0.1",
             "-keyout", self.key, "-out", self.cert],
            check=True, capture_output=True)
        self.port = _free_port()
        self.url = f"https://localhost:{self.port}/api/open/v1/mcp"
        repo = os.path.dirname(os.path.abspath(__file__))
        self.server = subprocess.Popen(
            [sys.executable, os.path.join(repo, "v5_platform.py"),
             "--host", "127.0.0.1", "--port", str(self.port),
             "--db", self.db, "--cert", self.cert, "--key", self.key],
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        self.addCleanup(self._stop_server)
        print(f"server_pid={self.server.pid} url={self.url}")
        self._wait_ready()

    def _wait_ready(self):
        import ssl as _ssl
        ctx = _ssl.create_default_context(cafile=self.cert)
        body = json.dumps({"jsonrpc": "2.0", "id": 1,
                           "method": "initialize",
                           "params": {"protocolVersion": "2024-11-05"}}).encode()
        deadline = time.time() + 30
        while time.time() < deadline:
            if self.server.poll() is not None:
                raise RuntimeError("server exited early: "
                                   + self.server.stdout.read())
            try:
                req = urllib.request.Request(self.url, data=body,
                                             method="POST")
                req.add_header("Content-Type", "application/json")
                with urllib.request.urlopen(req, context=ctx,
                                            timeout=5) as resp:
                    if resp.status == 200:
                        return
            except Exception:
                time.sleep(0.3)
        raise RuntimeError("server did not become ready in 30s")

    def _stop_server(self):
        if self.server.poll() is None:
            self.server.terminate()
            try:
                self.server.wait(timeout=10)
            except subprocess.TimeoutExpired:
                self.server.kill()

    def tearDown(self):
        self._stop_server()

    def run_client(self, token_key, mode):
        client_py = os.path.join(self.tmp, "client.py")
        with open(client_py, "w") as fh:
            fh.write(CLIENT)
        proc = subprocess.run(
            [sys.executable, client_py, self.url, self.cert,
             self.tokens[token_key], mode],
            capture_output=True, text=True, timeout=60)
        print(proc.stdout)
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("CLIENT PHASE OK", proc.stdout)

    def test_owner_boundary_over_https(self):
        self.run_client("owner-acct", "owner")
        self.run_client("plain-agent", "agent")
        self.run_client("coord-acct", "coord")
        conn = sqlite3.connect(self.db)
        conn.execute(
            "UPDATE agent_tokens SET revoked_at=? WHERE agent_id=?",
            (time.time(), "owner-acct"))
        conn.commit()
        conn.close()
        print("owner credential revoked in shared db while server runs")
        self.run_client("owner-acct", "revoked")
        self.run_client("expired-owner", "expired")


if __name__ == "__main__":
    unittest.main()
