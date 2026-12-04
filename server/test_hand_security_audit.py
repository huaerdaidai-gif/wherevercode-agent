#!/usr/bin/env python3
"""F11/F2 Hand security audit regression tests covering BOTH Hand copies:
1. server/hand_server.py (source copy)
2. android/app/src/main/assets/install/hand_server.py (bundled install copy)

Covers the four audited security boundaries:
- Symlink escape (list/read/write, dangling symlinks, NUL bytes, FIFO, MCP folder realpath)
- Run permissions (no implicit $HOME/adapter auto-grant, strict argv shape)
- Pairing & authorization (block authorizing state_dir/ancestors/system dirs, REVOKED cannot self-reapprove)
- Unpaired capability disclosure (PENDING/REVOKED/KEY_MISMATCH hello must not leak agents/repos/extensions)
"""

import base64
import hashlib
import hmac
import importlib.util
import json
import os
import socket
import stat
import sys
import tempfile
import threading
import time
import unittest
import uuid

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey

import hand_server as source_hs


def load_bundled_hand_server():
    repo_root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    path = os.path.join(
        repo_root, "android", "app", "src", "main", "assets", "install",
        "hand_server.py",
    )
    spec = importlib.util.spec_from_file_location("bundled_hand_server_audit", path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


BUNDLED_HS = load_bundled_hand_server()
BOTH_MODULES = (("source", source_hs), ("bundled", BUNDLED_HS))


def b64e(data: bytes) -> str:
    return base64.b64encode(data).decode("ascii")


def make_credential(module, signing_key: bytes, task_id: str, target: str,
                    folder: str, agent_id: str, source: str = "client") -> str:
    now = int(time.time())
    cred = {
        "user_id": "", "task_id": task_id, "attempt": "",
        "source_device_id": source, "target_device_id": target,
        "agent_id": agent_id, "folder": folder,
        "iat": now, "exp": now + 900, "jti": str(uuid.uuid4()),
        "scope": {"agent_id": agent_id, "folder": folder},
        "epoch": 1, "goal_version": 1,
    }
    mac_key = hashlib.sha256(signing_key).digest()
    sig = hmac.new(mac_key, module.canonical_payload(cred), hashlib.sha256).digest()
    obj = dict(cred)
    obj["v"] = 2
    obj["sig_b64"] = base64.b64encode(sig).decode("ascii")
    return module.b64url_e(json.dumps(obj).encode("utf-8"))


class AuditClient:
    def __init__(self, module, host: str, port: int, server_device_id: str,
                 device_id: str | None = None):
        self.module = module
        self.host = host
        self.port = port
        self.server_device_id = server_device_id
        self.device_id = device_id or ("audit-client-" + uuid.uuid4().hex[:8])
        self.priv = X25519PrivateKey.generate()
        self.priv_bytes = self.priv.private_bytes_raw()
        self.pub_bytes = self.priv.public_key().public_bytes_raw()
        self.server_pub: bytes | None = None
        self.session_key: bytes | None = None
        self.signing_key: bytes | None = None

    def hello(self) -> dict:
        conn = socket.create_connection((self.host, self.port), timeout=10)
        try:
            payload = json.dumps({
                "type": "wherevercode_hello", "version": 1,
                "device_id": self.device_id,
                "public_key_b64": b64e(self.pub_bytes),
            }).encode("utf-8")
            self.module.write_frame(conn, payload)
            reply = json.loads(self.module.read_frame(conn, timeout=10).decode("utf-8"))
        finally:
            conn.close()
        self.server_pub = self.module.b64d(reply["public_key_b64"])
        self.session_key = self.module.derive_session_key(
            self.priv_bytes, self.pub_bytes, self.server_pub)
        self.signing_key = self.module.derive_signing_key(self.session_key)
        return reply

    def sealed_exchange(self, envelope: dict, timeout: float = 10) -> list[dict]:
        assert self.session_key is not None
        conn = socket.create_connection((self.host, self.port), timeout=timeout)
        try:
            self.module.write_frame(conn, json.dumps({
                "type": "wherevercode_hello", "version": 1,
                "device_id": self.device_id,
                "public_key_b64": b64e(self.pub_bytes),
            }).encode("utf-8"))
            self.module.read_frame(conn, timeout=10)
            self.module.write_frame(
                conn,
                self.module.seal(self.session_key, json.dumps(envelope).encode("utf-8")),
            )
            events = []
            while True:
                try:
                    frame = self.module.read_frame(conn, timeout=timeout)
                except (ConnectionError, socket.timeout, OSError):
                    break
                opened = self.module.open_sealed(self.session_key, frame)
                events.append(json.loads(opened.decode("utf-8")))
                if events[-1]["type"] in (
                    "cross_device_result", "cross_device_error",
                    "cross_device_pair_approved",
                ):
                    break
            return events
        finally:
            conn.close()

    def tool_call(self, task_id: str, agent_id: str, folder: str,
                  action: str, args: dict, timeout: float = 10) -> list[dict]:
        assert self.signing_key is not None
        args = dict(args)
        args.setdefault("credential", make_credential(
            self.module, self.signing_key, task_id, self.server_device_id,
            folder, agent_id, source=self.device_id))
        envelope = {
            "type": "cross_device_tool_call", "version": 1, "seq": 1,
            "task_id": task_id, "agent_id": agent_id,
            "source_device_id": self.device_id,
            "target_device_id": self.server_device_id,
            "folder": folder, "action": action, "args": args,
        }
        return self.sealed_exchange(envelope, timeout=timeout)


class RunningHand:
    def __init__(self, module, temp_dir: str, authorize_work: bool = True):
        self.module = module
        self.temp_dir = temp_dir
        self.state_dir = os.path.join(temp_dir, "state")
        self.work_dir = os.path.realpath(os.path.join(temp_dir, "work"))
        self.outside_dir = os.path.realpath(os.path.join(temp_dir, "outside"))
        os.makedirs(self.state_dir, exist_ok=True)
        os.makedirs(self.work_dir, exist_ok=True)
        os.makedirs(self.outside_dir, exist_ok=True)
        self.agent_script = os.path.join(temp_dir, "fake_agent.sh")
        with open(self.agent_script, "w", encoding="utf-8") as f:
            f.write("#!/bin/sh\necho ok\n")
        os.chmod(self.agent_script, 0o755)

        self.hand = module.HandServer(self.state_dir, "audit-device", "Audit Hand")
        self.hand.state.save_json("agents.json", {
            "fake-agent": {
                "display_name": "Fake Agent",
                "kind": "agent",
                "capabilities": ["dev"],
                "folder": self.work_dir,
                "command": [self.agent_script, "{prompt}"],
                "env": {},
            }
        })
        if authorize_work:
            self.hand.state.save_json("auth.json", {"fake-agent": [self.work_dir]})
        else:
            self.hand.state.save_json("auth.json", {})

        self.httpd = module.ThreadedHandServer(
            ("127.0.0.1", 0), module.HandConnectionHandler, self.hand)
        self.port = self.httpd.server_address[1]
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

    def approve(self, client: AuditClient) -> None:
        client.hello()
        with self.hand.state.lock:
            clients = self.hand.state.load_json("paired_clients.json", {})
            clients[client.device_id]["status"] = "APPROVED"
            self.hand.state.save_json("paired_clients.json", clients)

    def revoke(self, client: AuditClient) -> None:
        with self.hand.state.lock:
            clients = self.hand.state.load_json("paired_clients.json", {})
            clients[client.device_id]["status"] = "REVOKED"
            self.hand.state.save_json("paired_clients.json", clients)

    def close(self) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()
        self.thread.join(timeout=5)


class HandSecurityAuditTest(unittest.TestCase):

    # -- 1. Symlink escape --------------------------------------------------

    def test_symlink_escape_list_read_write_nul_and_fifo_both_copies(self):
        for label, module in BOTH_MODULES:
            with self.subTest(copy=label), tempfile.TemporaryDirectory() as tmp:
                srv = RunningHand(module, tmp)
                try:
                    client = AuditClient(module, "127.0.0.1", srv.port, "audit-device")
                    srv.approve(client)

                    secret = os.path.join(srv.outside_dir, "secret.txt")
                    with open(secret, "w", encoding="utf-8") as f:
                        f.write("TOP_SECRET")
                    os.symlink(secret, os.path.join(srv.work_dir, "link_secret.txt"))
                    os.symlink(
                        os.path.join(srv.outside_dir, "dangling_new.txt"),
                        os.path.join(srv.work_dir, "dangling.txt"),
                    )
                    os.symlink(srv.outside_dir, os.path.join(srv.work_dir, "link_dir"))
                    fifo_path = os.path.join(srv.work_dir, "pipe.fifo")
                    os.mkfifo(fifo_path)

                    # Read via symlink to outside file -> rejected
                    ev = client.tool_call("t-r1", "fake-agent", srv.work_dir, "read",
                                          {"path": "link_secret.txt"})
                    self.assertEqual(ev[-1]["type"], "cross_device_error")
                    self.assertEqual(ev[-1]["args"]["code"], module.ERR_PATH_NOT_ALLOWED)

                    # Write via symlink to outside file -> rejected, outside untouched
                    ev = client.tool_call("t-w1", "fake-agent", srv.work_dir, "write",
                                          {"path": "link_secret.txt", "content": "pwn"})
                    self.assertEqual(ev[-1]["type"], "cross_device_error")
                    self.assertEqual(ev[-1]["args"]["code"], module.ERR_PATH_NOT_ALLOWED)
                    with open(secret, encoding="utf-8") as f:
                        self.assertEqual(f.read(), "TOP_SECRET")

                    # Write via dangling symlink to outside path -> rejected, not created
                    ev = client.tool_call("t-w2", "fake-agent", srv.work_dir, "write",
                                          {"path": "dangling.txt", "content": "pwn"})
                    self.assertEqual(ev[-1]["type"], "cross_device_error")
                    self.assertEqual(ev[-1]["args"]["code"], module.ERR_PATH_NOT_ALLOWED)
                    self.assertFalse(os.path.exists(os.path.join(srv.outside_dir, "dangling_new.txt")))

                    # List via symlink directory pointing outside -> rejected
                    ev = client.tool_call("t-l1", "fake-agent", srv.work_dir, "list",
                                          {"path": "link_dir"})
                    self.assertEqual(ev[-1]["type"], "cross_device_error")
                    self.assertEqual(ev[-1]["args"]["code"], module.ERR_PATH_NOT_ALLOWED)

                    # List parent directory must NOT follow escaping symlink to leak is_dir=True
                    ev = client.tool_call("t-l2", "fake-agent", srv.work_dir, "list",
                                          {"path": ""})
                    self.assertEqual(ev[-1]["type"], "cross_device_result")
                    entries = {e["name"]: e for e in json.loads(ev[-1]["args"]["output"])}
                    self.assertFalse(
                        entries["link_dir"]["is_dir"],
                        f"{label}: _do_list followed escaping symlink and leaked is_dir=True",
                    )

                    # NUL byte in path -> clean ERR_PATH_NOT_ALLOWED (no unhandled crash)
                    ev = client.tool_call("t-nul", "fake-agent", srv.work_dir, "read",
                                          {"path": "a\x00b"})
                    self.assertTrue(ev, f"{label}: NUL byte crashed connection instead of returning error")
                    self.assertEqual(ev[-1]["type"], "cross_device_error")
                    self.assertEqual(ev[-1]["args"]["code"], module.ERR_PATH_NOT_ALLOWED)

                    # FIFO inside workspace -> read rejected cleanly without blocking
                    ev = client.tool_call("t-fifo", "fake-agent", srv.work_dir, "read",
                                          {"path": "pipe.fifo"}, timeout=3)
                    self.assertEqual(ev[-1]["type"], "cross_device_error")
                    self.assertEqual(ev[-1]["args"]["code"], module.ERR_PATH_NOT_ALLOWED)
                finally:
                    srv.close()

    def test_bundled_mcp_tool_rejects_symlink_folder_escape(self):
        with tempfile.TemporaryDirectory() as tmp:
            state_dir = os.path.join(tmp, "state")
            real_work = os.path.realpath(os.path.join(tmp, "work"))
            outside = os.path.realpath(os.path.join(tmp, "outside"))
            os.makedirs(state_dir)
            os.makedirs(real_work)
            os.makedirs(outside)
            with open(os.path.join(outside, "secret.txt"), "w", encoding="utf-8") as f:
                f.write("OUTSIDE_SECRET")

            # Authorize a symlink path that points outside; lexical match must NOT allow read
            link_folder = os.path.join(tmp, "auth_link")
            os.symlink(outside, link_folder)

            hand = BUNDLED_HS.HandServer(state_dir, "audit-device", "Audit Hand")
            hand.state.save_json("auth.json", {"fake-agent": [real_work]})
            # Symlink inside real_work pointing outside passed as folder to MCP read
            inner_link = os.path.join(real_work, "escape_dir")
            os.symlink(outside, inner_link)

            res = BUNDLED_HS._mcp_call_tool(hand, "read", {
                "folder": inner_link,
                "path": "secret.txt",
            })
            self.assertTrue(res["isError"])

            # Also: if auth.json has a non-canonical path or symlink, realpath must govern
            res2 = BUNDLED_HS._mcp_call_tool(hand, "list", {"folder": link_folder, "path": ""})
            self.assertTrue(res2["isError"])

            # And if a previously authorized directory is replaced by a symlink to outside
            swapped = os.path.join(tmp, "swapped")
            os.symlink(outside, swapped)
            hand.state.save_json("auth.json", {"fake-agent": [real_work]})
            res3 = BUNDLED_HS._mcp_call_tool(hand, "read", {
                "folder": real_work,
                "path": "escape_dir/secret.txt",
            })
            self.assertTrue(res3["isError"])

    # -- 2. Run permissions -------------------------------------------------

    def test_bundled_empty_auth_does_not_auto_grant_home_or_adapter_folder(self):
        with tempfile.TemporaryDirectory() as tmp:
            srv = RunningHand(BUNDLED_HS, tmp, authorize_work=False)
            try:
                # With empty auth.json, authorized_folders must NOT auto-grant $HOME or agents.json folder
                for aid in ("fake-agent", "codex", "gemini", "agy"):
                    self.assertEqual(
                        srv.hand.authorized_folders(aid),
                        [],
                        f"bundled authorized_folders({aid!r}) implicitly granted folders with empty auth.json",
                    )

                client = AuditClient(BUNDLED_HS, "127.0.0.1", srv.port, "audit-device")
                srv.approve(client)
                ev = client.tool_call(
                    "t-home", "fake-agent", srv.work_dir, "run",
                    {"argv": json.dumps(["agent", "fake-agent", "hello"])},
                )
                self.assertEqual(ev[-1]["type"], "cross_device_error")
                self.assertEqual(ev[-1]["args"]["code"], BUNDLED_HS.ERR_WRONG_FOLDER)
            finally:
                srv.close()

    def test_run_rejects_arbitrary_command_and_extra_argv_both_copies(self):
        for label, module in BOTH_MODULES:
            with self.subTest(copy=label), tempfile.TemporaryDirectory() as tmp:
                srv = RunningHand(module, tmp)
                try:
                    client = AuditClient(module, "127.0.0.1", srv.port, "audit-device")
                    srv.approve(client)

                    # Arbitrary shell command -> rejected
                    ev = client.tool_call(
                        "t-sh", "fake-agent", srv.work_dir, "run",
                        {"argv": json.dumps(["/bin/sh", "-c", "id"])},
                    )
                    self.assertEqual(ev[-1]["type"], "cross_device_error")
                    self.assertEqual(ev[-1]["args"]["code"], module.ERR_COMMAND_NOT_ALLOWED)

                    # Extra unexpected argv elements beyond ["agent", agent_id, prompt] -> rejected
                    ev = client.tool_call(
                        "t-extra", "fake-agent", srv.work_dir, "run",
                        {"argv": json.dumps(["agent", "fake-agent", "hi", "--extra-flag"])},
                    )
                    self.assertEqual(ev[-1]["type"], "cross_device_error")
                    self.assertEqual(ev[-1]["args"]["code"], module.ERR_COMMAND_NOT_ALLOWED)
                finally:
                    srv.close()

    # -- 3. Pairing & authorization -----------------------------------------

    def test_authorize_project_folder_rejects_state_dir_and_ancestors_both_copies(self):
        for label, module in BOTH_MODULES:
            with self.subTest(copy=label), tempfile.TemporaryDirectory() as tmp:
                srv = RunningHand(module, tmp)
                try:
                    client = AuditClient(module, "127.0.0.1", srv.port, "audit-device")
                    srv.approve(client)

                    state_sub = os.path.join(srv.state_dir, "sub")
                    os.makedirs(state_sub, exist_ok=True)
                    parent_of_state = os.path.dirname(os.path.realpath(srv.state_dir))

                    for forbidden in (srv.state_dir, state_sub, parent_of_state, "/etc"):
                        if not os.path.isdir(forbidden):
                            continue
                        ev = client.tool_call(
                            "t-grant-bad-" + uuid.uuid4().hex[:6],
                            "fake-agent", srv.work_dir,
                            "authorize_project_folder", {"folder": forbidden},
                        )
                        self.assertEqual(
                            ev[-1]["type"], "cross_device_error",
                            f"{label}: authorize_project_folder allowed sensitive dir {forbidden}",
                        )
                        self.assertEqual(ev[-1]["args"]["code"], module.ERR_PATH_NOT_ALLOWED)
                finally:
                    srv.close()

    def test_bundled_revoked_client_cannot_self_reapprove_with_pair_code(self):
        with tempfile.TemporaryDirectory() as tmp:
            srv = RunningHand(BUNDLED_HS, tmp)
            try:
                client = AuditClient(BUNDLED_HS, "127.0.0.1", srv.port, "audit-device")
                srv.approve(client)
                srv.revoke(client)

                code = srv.hand.rotate_pair_code()
                ev = client.sealed_exchange({
                    "type": "cross_device_pair_confirm",
                    "version": 1,
                    "seq": 1,
                    "code": code,
                })
                self.assertEqual(ev[-1]["type"], "cross_device_error")
                self.assertEqual(ev[-1]["args"]["code"], BUNDLED_HS.ERR_PAIR_REVOKED)
                self.assertEqual(srv.hand.client_status(client.device_id), "REVOKED")
                # Pair code must remain ACTIVE (not consumed by revoked client)
                self.assertEqual(srv.hand.get_pair_code_info()["status"], "ACTIVE")
            finally:
                srv.close()

    def test_bundled_approved_client_pair_confirm_does_not_consume_pair_code(self):
        with tempfile.TemporaryDirectory() as tmp:
            srv = RunningHand(BUNDLED_HS, tmp)
            try:
                client = AuditClient(BUNDLED_HS, "127.0.0.1", srv.port, "audit-device")
                srv.approve(client)
                code = srv.hand.rotate_pair_code()
                ev = client.sealed_exchange({
                    "type": "cross_device_pair_confirm",
                    "version": 1,
                    "seq": 1,
                    "code": code,
                })
                self.assertEqual(ev[-1]["type"], "cross_device_pair_approved")
                self.assertEqual(srv.hand.get_pair_code_info()["status"], "ACTIVE")
            finally:
                srv.close()

    # -- 4. Unpaired capability disclosure ----------------------------------

    def test_unpaired_hello_discloses_no_agents_or_extensions_both_copies(self):
        for label, module in BOTH_MODULES:
            with self.subTest(copy=label), tempfile.TemporaryDirectory() as tmp:
                srv = RunningHand(module, tmp)
                try:
                    # PENDING client
                    pending = AuditClient(module, "127.0.0.1", srv.port, "audit-device")
                    reply = pending.hello()
                    self.assertEqual(reply["device_id"], "audit-device")
                    self.assertEqual(reply.get("client_status"), "PENDING")
                    self.assertEqual(
                        reply.get("agents"), [],
                        f"{label}: PENDING hello leaked agents={reply.get('agents')}",
                    )
                    self.assertNotIn(
                        "extensions", reply,
                        f"{label}: PENDING hello leaked extensions",
                    )

                    # APPROVED client -> now receives full agents list
                    srv.approve(pending)
                    approved_reply = pending.hello()
                    self.assertEqual(approved_reply.get("client_status"), "APPROVED")
                    agent_ids = [a["agent_id"] for a in approved_reply["agents"]]
                    self.assertIn("fake-agent", agent_ids)

                    # KEY_MISMATCH intruder reusing approved device_id with different key
                    intruder = AuditClient(
                        module, "127.0.0.1", srv.port, "audit-device",
                        device_id=pending.device_id,
                    )
                    mismatch_reply = intruder.hello()
                    self.assertEqual(mismatch_reply.get("client_status"), "KEY_MISMATCH")
                    self.assertEqual(mismatch_reply.get("agents"), [])
                    self.assertNotIn("extensions", mismatch_reply)

                    # REVOKED client -> no agents or extensions leaked
                    srv.revoke(pending)
                    revoked_reply = pending.hello()
                    self.assertEqual(revoked_reply.get("client_status"), "REVOKED")
                    self.assertEqual(revoked_reply.get("agents"), [])
                    self.assertNotIn("extensions", revoked_reply)
                finally:
                    srv.close()


if __name__ == "__main__":
    unittest.main()
