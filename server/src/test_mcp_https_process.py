# Cross-process HTTPS entry proof (release task 02548fcc, ChatGPT
# evidence item 2026-12-01 20:35): the candidate's HTTPS test
# serves from an in-process thread and its process test uses an
# in-memory transport. This case is separate from both, and from
# the wake consumer's two-process suite:
#   - the platform's real release entry (v5_platform.py main,
#     TLS on) runs as its own server process (own PID);
#   - the MCP client runs as another process (own PID);
#   - they talk over verified HTTPS on localhost;
#   - phase 1 exercises the real bearer-auth path (tools/list and
#     a tools/call succeed);
#   - the token is then revoked in the shared database while the
#     server keeps running, and phase 2 must be refused with 401.
# Credentials are never printed; only a short hash fingerprint of
# the token appears in the output.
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

def rpc(method, params, auth):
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

print(f"client_pid={os.getpid()} token_fp="
      + hashlib.sha256(token.encode()).hexdigest()[:8])
status, _ = rpc("initialize", {"protocolVersion": "2024-11-05"}, False)
print(f"initialize -> {status}")
assert status == 200, status
status, body = rpc("tools/list", {}, True)
print(f"tools/list (auth) -> {status}")
if mode == "ok":
    assert status == 200, status
    tools = body["result"]["tools"]
    print(f"tools/list count={len(tools)}")
    assert len(tools) >= 30
    status, body = rpc("tools/call",
                       {"name": "list_my_tasks", "arguments": {}}, True)
    print(f"tools/call list_my_tasks -> {status}")
    assert status == 200, status
    assert "result" in body
else:
    assert status == 401, status
    print("revoked credential refused as required")
print("CLIENT PHASE OK")
'''


def _free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


class TestHttpsCrossProcess(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.db = os.path.join(self.tmp, "v5.db")
        self.token = "v5_" + "ab" * 24
        from v5_platform import Store
        store = Store(self.db)
        store.create_agent("https-agent", "https-agent", self.token,
                           ["agent"], [])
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
        # If readiness fails, tearDown never runs - clean up here.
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

    def run_client(self, mode):
        client_py = os.path.join(self.tmp, "client.py")
        with open(client_py, "w") as fh:
            fh.write(CLIENT)
        proc = subprocess.run(
            [sys.executable, client_py, self.url, self.cert,
             self.token, mode],
            capture_output=True, text=True, timeout=60)
        print(proc.stdout)
        self.assertEqual(proc.returncode, 0, proc.stdout + proc.stderr)
        self.assertIn("CLIENT PHASE OK", proc.stdout)

    def test_https_auth_then_revoked_refused(self):
        self.run_client("ok")
        conn = sqlite3.connect(self.db)
        conn.execute(
            "UPDATE agent_tokens SET revoked_at=? WHERE agent_id=?",
            (time.time(), "https-agent"))
        conn.commit()
        conn.close()
        print("token revoked in shared db while server runs")
        self.run_client("revoked")


if __name__ == "__main__":
    unittest.main()
