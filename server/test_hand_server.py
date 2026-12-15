#!/usr/bin/env python3
"""hand_server.py 的单元/集成测试（unittest，本地 fake 环境，不连真实 VPS）。

覆盖：
- RFC 7748 §6.1 X25519 测试向量（与 App 侧 RemoteCryptoInteropTest 同款锚点）；
- seal/open 往返与篡改失败；
- 凭证签名密钥推导 + legacy v2 凭证签发/校验；
- hello 往返（未配对 → PENDING，密封调用被拒；批准后可调用）；
- fake agent 运行（行级进度 + 终态结果）；
- 控制 pause/resume/stop（SIGSTOP/SIGCONT/SIGTERM，stop 终态为
  remote_controlled_stop）；
- 路径穿越拒绝；
- 改目标后旧快照被拒（STALE_GOAL_VERSION）。
"""

import base64
import hashlib
import hmac
import importlib.util
import json
import os
import pathlib
import socket
import sys
import tempfile
import threading
import time
import unittest
from unittest import mock
from unittest.mock import patch
import uuid

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from cryptography.hazmat.primitives.asymmetric.x25519 import (
    X25519PrivateKey,
    X25519PublicKey,
)

import hand_server as hs


def load_bundled_hand_server():
    """Load the exact Hand implementation packaged and installed by Android."""
    repo_root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    path = os.path.join(
        repo_root, "android", "app", "src", "main", "assets", "install",
        "hand_server.py",
    )
    spec = importlib.util.spec_from_file_location("bundled_hand_server", path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


def b64e(data: bytes) -> str:
    return base64.b64encode(data).decode("ascii")


def make_credential(signing_key: bytes, task_id: str, target: str, folder: str,
                    agent_id: str = "", now: int | None = None, source: str = "client") -> str:
    """Sign a v2 credential using the Android wire format."""
    now = now if now is not None else int(time.time())
    cred = {
        "user_id": "", "task_id": task_id, "attempt": "",
        "source_device_id": source, "target_device_id": target,
        "agent_id": agent_id, "folder": folder,
        "iat": now, "exp": now + 900, "jti": str(uuid.uuid4()),
        "scope": {"agent_id": agent_id, "folder": folder},
        "epoch": 1, "goal_version": 1,
    }
    mac_key = hashlib.sha256(signing_key).digest()
    sig = hmac.new(mac_key, hs.canonical_payload(cred), hashlib.sha256).digest()
    obj = dict(cred)
    obj["v"] = 2
    obj["sig_b64"] = base64.b64encode(sig).decode("ascii")
    return hs.b64url_e(json.dumps(obj).encode("utf-8"))


class Client:
    """测试用最小客户端：hello + 密封调用，与 App 侧 HandClient 同协议。"""

    def __init__(self, host: str, port: int, server_device_id: str):
        self.host = host
        self.port = port
        self.server_device_id = server_device_id
        self.device_id = "test-phone-" + uuid.uuid4().hex[:8]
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
            hs.write_frame(conn, payload)
            reply = json.loads(hs.read_frame(conn, timeout=10).decode("utf-8"))
        finally:
            conn.close()
        assert reply["type"] == "wherevercode_hello"
        self.server_pub = hs.b64d(reply["public_key_b64"])
        self.session_key = hs.derive_session_key(
            self.priv_bytes, self.pub_bytes, self.server_pub)
        self.signing_key = hs.derive_signing_key(self.session_key)
        return reply

    def call(self, envelope: dict, timeout: float = 30) -> list[dict]:
        """一次调用：新连接，hello + 密封帧，收齐流式回包后返回。"""
        assert self.session_key is not None and self.signing_key is not None
        conn = socket.create_connection((self.host, self.port), timeout=timeout)
        try:
            hs.write_frame(conn, json.dumps({
                "type": "wherevercode_hello", "version": 1,
                "device_id": self.device_id,
                "public_key_b64": b64e(self.pub_bytes),
            }).encode("utf-8"))
            hs.read_frame(conn, timeout=10)
            hs.write_frame(
                conn,
                hs.seal(self.session_key, json.dumps(envelope).encode("utf-8")),
            )
            events = []
            while True:
                try:
                    frame = hs.read_frame(conn, timeout=timeout)
                except (ConnectionError, socket.timeout):
                    break
                opened = hs.open_sealed(self.session_key, frame)
                events.append(json.loads(opened.decode("utf-8")))
                if events[-1]["type"] in ("cross_device_result", "cross_device_error"):
                    break
            return events
        finally:
            conn.close()

    def tool_call(self, task_id: str, agent_id: str, folder: str,
                  action: str, args: dict, timeout: float = 30) -> list[dict]:
        assert self.signing_key is not None
        args = dict(args)
        args.setdefault("credential", make_credential(
            self.signing_key, task_id, self.server_device_id, folder, agent_id, source=self.device_id))
        envelope = {
            "type": "cross_device_tool_call", "version": 1, "seq": 1,
            "task_id": task_id, "agent_id": agent_id,
            "source_device_id": self.device_id,
            "target_device_id": self.server_device_id,
            "folder": folder, "action": action, "args": args,
        }
        return self.call(envelope, timeout=timeout)


class HandDeadAttemptCleanupTest(unittest.TestCase):
    """Leftover processes of a dead attempt are killed, never paused/woken,
    in both Hand copies (source and bundled), through the real _dispatch."""

    AGENT = (
        "#!/bin/sh\n"
        "name=$(printf '%s' \"$1\" | head -n1)\n"
        "echo $$ > \"$PIDDIR/$name.pid\"\n"
        "while true; do echo tick >> \"$PIDDIR/$name.ticks\"; sleep 0.1; done\n"
    )

    def _setup(self, module, temp):
        base = os.path.join(temp, "agent-home")
        os.mkdir(base)
        self.piddir = os.path.join(temp, "pids")
        os.mkdir(self.piddir)
        script = os.path.join(temp, "agent.sh")
        with open(script, "w", encoding="utf-8") as f:
            f.write(self.AGENT)
        os.chmod(script, 0o755)
        server = module.HandServer(os.path.join(temp, "state"), "device", "test")
        server.state.save_json("agents.json", {"agent": {
            "display_name": "Agent", "kind": "agent", "capabilities": ["dev"],
            "folder": base, "command": [script, "{prompt}"], "env": {"PIDDIR": self.piddir}}})
        server.state.save_json("auth.json", {"agent": [base]})
        self.events = []
        lock = threading.Lock()

        def record(conn, key, envelope, kind, args, seq):
            with lock:
                self.events.append((kind, args))
        server._send = record
        self.server, self.base, self.key = server, base, b"r" * 32
        self.threads, self.socks = [], []
        return server

    def _env(self, args):
        task = "task-1"
        args = dict(args)
        args["credential"] = make_credential(self.key, task, "device", self.base, "agent")
        return {"type": "cross_device_tool_call", "version": 1, "seq": 1, "task_id": task,
                "agent_id": "agent", "source_device_id": "client", "target_device_id": "device",
                "folder": self.base, "action": "run", "args": args}

    def _start_run(self, name, attempt):
        server_side, client_side = socket.socketpair()
        self.socks += [server_side, client_side]
        args = {"argv": json.dumps(["agent", "agent", name]), "timeout": "60",
                "control": json.dumps({"goal_version": 1, "epoch": 1})}
        if attempt is not None:
            args["attempt"] = attempt
        env = self._env(args)

        def run():
            try:
                self.server._dispatch(server_side, b"k" * 32, self.key, "client", env)
            except OSError:
                pass
        t = threading.Thread(target=run, daemon=True)
        t.start()
        self.threads.append(t)
        return t, client_side, self._wait_pid(name)

    def _control(self, action, op, attempt=None):
        snap = {"goal_version": 1, "epoch": 1}
        if attempt is not None:
            snap["attempt"] = attempt
        before = len(self.events)
        self.server._dispatch(None, b"k" * 32, self.key, "client", self._env({
            "argv": json.dumps(["__control__", action, op]), "control": json.dumps(snap)}))
        kind, args = self.events[before]
        self.assertEqual("cross_device_result", kind)
        return json.loads(args["output"])

    def _wait_pid(self, name):
        path = os.path.join(self.piddir, name + ".pid")
        for _ in range(100):
            try:
                with open(path, encoding="utf-8") as f:
                    return int(f.read())
            except (FileNotFoundError, ValueError):
                time.sleep(0.05)
        self.fail(f"agent {name} did not start")

    @staticmethod
    def _state(pid):
        import subprocess
        r = subprocess.run(["ps", "-o", "stat=", "-p", str(pid)], capture_output=True, text=True)
        out = r.stdout.strip()
        return "gone" if r.returncode != 0 or out.startswith("Z") else out

    def _wait_gone(self, pid, seconds=5.0):
        deadline = time.time() + seconds
        while time.time() < deadline:
            if self._state(pid) == "gone":
                return True
            time.sleep(0.05)
        return False

    def _ticks(self, name):
        try:
            with open(os.path.join(self.piddir, name + ".ticks"), encoding="utf-8") as f:
                return len(f.read().splitlines())
        except FileNotFoundError:
            return 0

    def _cleanup(self):
        import signal
        for path in os.listdir(self.piddir):
            if path.endswith(".pid"):
                with open(os.path.join(self.piddir, path), encoding="utf-8") as f:
                    pid = int(f.read())
                try:
                    os.killpg(pid, signal.SIGKILL)
                except (ProcessLookupError, PermissionError):
                    pass
        for t in self.threads:
            t.join(timeout=10)
        for sock in self.socks:
            sock.close()

    def _modules(self):
        return (hs, load_bundled_hand_server())

    def test_keepalive_is_enabled_on_accepted_connections(self):
        for module in self._modules():
            with self.subTest(module=module.__name__):
                a, b = socket.socket(socket.AF_INET, socket.SOCK_STREAM), None
                try:
                    module.enable_keepalive(a)
                    self.assertEqual(1, a.getsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE))
                    if hasattr(socket, "TCP_KEEPIDLE"):
                        self.assertEqual(module.KEEPALIVE_IDLE_SECONDS,
                                         a.getsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPIDLE))
                finally:
                    a.close()

    def test_new_attempt_kills_paused_process_of_dead_attempt(self):
        for module in self._modules():
            with self.subTest(module=module.__name__), tempfile.TemporaryDirectory() as temp:
                self._setup(module, temp)
                try:
                    old_thread, _, old_pid = self._start_run("one", "att-1")
                    self.assertTrue(self._control("pause", "op-p", attempt="att-1")["confirmed"])
                    self.assertTrue(self._state(old_pid).startswith("T"), self._state(old_pid))
                    # The App released att-1 and claims att-2: the old process
                    # must die, the new attempt must start (not task_in_flight
                    # / task_paused).
                    _, _, new_pid = self._start_run("two", "att-2")
                    self.assertTrue(self._wait_gone(old_pid), "dead attempt survived a new attempt")
                    self.assertNotEqual("gone", self._state(new_pid))
                    old_thread.join(timeout=10)
                    self.assertFalse(old_thread.is_alive())
                    codes = [a.get("code") for k, a in self.events if k == "cross_device_error"]
                    self.assertIn("stale_attempt", codes)
                    self.assertNotIn("task_in_flight", codes)
                    self.assertNotIn("task_paused", codes)
                    # Controls naming the live attempt keep working normally.
                    self.assertTrue(self._control("pause", "op-p2", attempt="att-2")["confirmed"])
                    self.assertTrue(self._state(new_pid).startswith("T"))
                    self.assertTrue(self._control("resume", "op-r2", attempt="att-2")["confirmed"])
                    self.assertNotEqual("gone", self._state(new_pid))
                    self.assertFalse(self._state(new_pid).startswith("T"))
                finally:
                    self._cleanup()

    def test_resume_without_live_attempt_kills_instead_of_waking(self):
        for module in self._modules():
            with self.subTest(module=module.__name__), tempfile.TemporaryDirectory() as temp:
                self._setup(module, temp)
                try:
                    thread, _, pid = self._start_run("one", "att-1")
                    self.assertTrue(self._control("pause", "op-p", attempt="att-1")["confirmed"])
                    time.sleep(0.3)
                    ticks = self._ticks("one")
                    # App released att-1 after lease expiry and resumes: there
                    # is no live attempt, so the paused leftover is killed.
                    result = self._control("resume", "op-r", attempt="")
                    self.assertTrue(result["confirmed"])
                    self.assertTrue(self._wait_gone(pid))
                    time.sleep(0.3)
                    self.assertEqual(ticks, self._ticks("one"), "stale process was woken")
                    thread.join(timeout=10)
                    self.assertFalse(thread.is_alive())
                    self.assertFalse(self.server.task_meta["task-1"].get("paused"))
                    # The re-dispatched attempt is accepted.
                    _, _, new_pid = self._start_run("two", "att-2")
                    self.assertNotEqual("gone", self._state(new_pid))
                finally:
                    self._cleanup()

    def test_legacy_controls_without_attempt_keep_pause_resume_semantics(self):
        for module in self._modules():
            with self.subTest(module=module.__name__), tempfile.TemporaryDirectory() as temp:
                self._setup(module, temp)
                try:
                    _, _, pid = self._start_run("one", "att-1")
                    self.assertTrue(self._control("pause", "op-p")["confirmed"])
                    self.assertTrue(self._state(pid).startswith("T"))
                    self.assertTrue(self._control("resume", "op-r")["confirmed"])
                    time.sleep(0.4)
                    before = self._ticks("one")
                    time.sleep(0.4)
                    self.assertGreater(self._ticks("one"), before, "legacy resume must continue")
                    self.assertTrue(self._control("stop", "op-s")["confirmed"])
                    self.assertTrue(self._wait_gone(pid))
                finally:
                    self._cleanup()

    def test_dropped_connection_kills_a_paused_run_without_any_write(self):
        for module in self._modules():
            with self.subTest(module=module.__name__), tempfile.TemporaryDirectory() as temp:
                self._setup(module, temp)
                try:
                    thread, client_side, pid = self._start_run("one", "att-1")
                    self.assertTrue(self._control("pause", "op-p", attempt="att-1")["confirmed"])
                    self.assertTrue(self._state(pid).startswith("T"))
                    client_side.close()  # App gone; the paused agent writes nothing.
                    self.assertTrue(self._wait_gone(pid, seconds=5), "paused orphan survived disconnect")
                    thread.join(timeout=10)
                    self.assertFalse(thread.is_alive())
                    self.assertNotIn("task-1", self.server.processes)
                finally:
                    self._cleanup()


class HandArtifactIntegrityTest(unittest.TestCase):
    """Delivery records: bounded write/read retry and integrity verification
    in both Hand copies."""

    def _server(self, module, temp):
        server = module.HandServer(os.path.join(temp, "state"), "device", "test")
        server.ARTIFACT_IO_RETRY_DELAYS = (0, 0, 0)
        self.events = []
        server._send = lambda conn, key, envelope, kind, args, seq: self.events.append((kind, args))
        self.envelope = {"agent_id": "agent", "task_id": "task-1", "folder": temp}
        return server

    def _staging(self, temp, content):
        staging = os.path.join(temp, "staging")
        os.makedirs(staging, exist_ok=True)
        if content is not None:
            with open(os.path.join(staging, "delivery.bin"), "wb") as f:
                f.write(content)
        return staging

    def _get(self, server, attempt="att-1"):
        server._get_artifact(None, b"", self.envelope, 1, "client", {"attempt": attempt})
        return self.events[-1]

    def test_saved_record_carries_size_and_verifies_on_read(self):
        for module in (hs, load_bundled_hand_server()):
            with self.subTest(module=module.__name__), tempfile.TemporaryDirectory() as temp:
                server = self._server(module, temp)
                record = server._save_artifact(self.envelope, "client", "att-1",
                                               self._staging(temp, b"payload"), "out")
                self.assertEqual("7", record["artifact_size"])
                self.assertEqual(hashlib.sha256(b"payload").hexdigest(), record["artifact_sha256"])
                kind, args = self._get(server)
                self.assertEqual("cross_device_result", kind)
                self.assertEqual(record, args)
                kind, args = self._get(server, "att-unknown")
                self.assertEqual("artifact_missing", args["code"])

    def test_corrupt_stored_record_is_never_delivered(self):
        for module in (hs, load_bundled_hand_server()):
            with self.subTest(module=module.__name__), tempfile.TemporaryDirectory() as temp:
                server = self._server(module, temp)
                server._save_artifact(self.envelope, "client", "att-1", self._staging(temp, b"payload"), "out")
                path = server._artifact_path(self.envelope, "client", "att-1")
                with open(path, encoding="utf-8") as f:
                    stored = json.load(f)
                for tamper in (
                    {"artifact_b64": base64.b64encode(b"paylaod").decode()},   # bytes changed
                    {"artifact_size": "8"},                                    # size mismatch
                    {"artifact_b64": "!!not base64!!"},                        # encoding broken
                    {"artifact_sha256": None},                                 # checksum missing
                ):
                    with open(path, "w", encoding="utf-8") as f:
                        json.dump({**stored, **tamper}, f)
                    kind, args = self._get(server)
                    self.assertEqual("cross_device_error", kind, tamper)
                    self.assertEqual("artifact_corrupt", args["code"], tamper)
                with open(path, "w", encoding="utf-8") as f:
                    f.write('{"output": "trunc')
                kind, args = self._get(server)
                self.assertEqual("artifact_unavailable", args["code"])
                # A record without an artifact still verifies.
                with open(path, "w", encoding="utf-8") as f:
                    json.dump({"output": "ok", "artifact_present": "false"}, f)
                self.assertEqual("cross_device_result", self._get(server)[0])

    def test_record_write_is_retried_a_bounded_number_of_times(self):
        for module in (hs, load_bundled_hand_server()):
            with self.subTest(module=module.__name__), tempfile.TemporaryDirectory() as temp:
                server = self._server(module, temp)
                real = server._write_artifact_record
                calls = []

                def flaky(path, record):
                    calls.append(path)
                    if len(calls) <= 2:
                        raise OSError("disk busy")
                    return real(path, record)
                server._write_artifact_record = flaky
                server._save_artifact(self.envelope, "client", "att-1", self._staging(temp, b"x"), "out")
                self.assertEqual(3, len(calls))
                self.assertEqual("cross_device_result", self._get(server)[0])

                always = []

                def broken(path, record):
                    always.append(path)
                    raise OSError("disk gone")
                server._write_artifact_record = broken
                with self.assertRaises(OSError):
                    server._save_artifact(self.envelope, "client", "att-2", self._staging(temp, b"y"), "out")
                self.assertEqual(1 + len(server.ARTIFACT_IO_RETRY_DELAYS), len(always))


class BundledHandAuthorizationTest(unittest.TestCase):
    def test_source_and_bundled_dispatch_authorization_accept_and_reject_matrix(self):
        """Exercise the same authenticated _dispatch path shipped by both copies."""
        modules = (hs, load_bundled_hand_server())
        for module in modules:
            with self.subTest(module=module.__name__), tempfile.TemporaryDirectory() as temp:
                base = os.path.join(temp, "agent-home")
                project = os.path.join(temp, "project")
                outside = os.path.join(temp, "outside")
                for path in (base, project, outside):
                    os.mkdir(path)
                server = module.HandServer(os.path.join(temp, "state"), "device", "test")
                server.state.save_json("auth.json", {"agent": [base], "other": [base]})
                events = []
                server._send = lambda conn, key, envelope, kind, args, seq: events.append((kind, args))
                signing_key = b"r" * 32

                def dispatch(*, task, envelope_agent="agent", credential_agent="agent",
                             envelope_folder=base, credential_folder=base, requested=project):
                    env = {
                        "type": "cross_device_tool_call", "version": 1, "seq": 1,
                        "task_id": task, "agent_id": envelope_agent,
                        "source_device_id": "client", "target_device_id": "device",
                        "folder": envelope_folder, "action": "authorize_project_folder",
                        "args": {
                            "credential": make_credential(signing_key, task, "device",
                                                           credential_folder, credential_agent),
                            "folder": requested,
                        },
                    }
                    server._dispatch(None, b"k" * 32, signing_key, "client", env)
                    return events[-1]

                kind, args = dispatch(task="ok")
                self.assertEqual("cross_device_result", kind)
                ack = json.loads(args["output"])
                self.assertEqual(project, ack["requested_folder"])
                self.assertEqual("agent", ack["agent_id"])
                self.assertEqual(os.path.realpath(project), ack["folder"])

                kind, args = dispatch(task="identity", envelope_agent="unknown-agent")
                self.assertEqual("cross_device_error", kind)
                self.assertEqual(module.ERR_WRONG_TASK, args["code"])

                kind, args = dispatch(task="wrong-agent-same-folder", envelope_agent="other")
                self.assertEqual("cross_device_error", kind)
                self.assertEqual(module.ERR_WRONG_TASK, args["code"])

                kind, args = dispatch(task="folder", envelope_folder=project,
                                      credential_folder=base, requested=outside)
                self.assertEqual("cross_device_error", kind)
                self.assertEqual(module.ERR_WRONG_FOLDER, args["code"])

                kind, args = dispatch(task="rejected", requested=os.path.join(temp, "missing"))
                self.assertEqual("cross_device_error", kind)
                self.assertEqual(module.ERR_PATH_NOT_ALLOWED, args["code"])

    def test_authorization_receipts_match_android_kotlin_fixtures(self):
        """Pin the exact receipt bytes both Hands send to the fixtures in
        android/.../core/project/ProjectFolderAuthorizationPathTest.kt, so the
        App-side verification test cannot drift from what Hands really emit."""
        expected = {
            "hand_server": (
                '{"authorized": true, "agent_id": "agent", "requested_folder": "/srv/project-link", "folder": "/srv/real-project", "already": false}',
                '{"authorized": true, "agent_id": "agent", "requested_folder": "/srv/project-link", "folder": "/srv/real-project", "already": true}',
            ),
            "bundled_hand_server": (
                '{"authorized": true, "agent_id": "agent", "requested_folder": "/srv/project-link", "folder": "/srv/real-project", "already": false}',
                '{"authorized": true, "agent_id": "agent", "requested_folder": "/srv/project-link", "folder": "/srv/real-project", "already": true}',
            ),
        }
        for module in (hs, load_bundled_hand_server()):
            with self.subTest(module=module.__name__), tempfile.TemporaryDirectory() as temp:
                base = os.path.join(temp, "agent-home")
                real = os.path.join(temp, "real-project")
                link = os.path.join(temp, "project-link")
                os.mkdir(base)
                os.mkdir(real)
                os.symlink(real, link)
                server = module.HandServer(os.path.join(temp, "state"), "device", "test")
                server.state.save_json("auth.json", {"agent": [base]})
                events = []
                server._send = lambda conn, key, envelope, kind, args, seq: events.append((kind, args))
                signing_key = b"r" * 32
                outputs = []
                for task in ("first", "repeat"):
                    env = {
                        "type": "cross_device_tool_call", "version": 1, "seq": 1,
                        "task_id": task, "agent_id": "agent",
                        "source_device_id": "client", "target_device_id": "device",
                        "folder": base, "action": "authorize_project_folder",
                        "args": {
                            "credential": make_credential(signing_key, task, "device", base, "agent"),
                            "folder": link,
                        },
                    }
                    server._dispatch(None, b"k" * 32, signing_key, "client", env)
                    kind, args = events[-1]
                    self.assertEqual("cross_device_result", kind)
                    output = args["output"]
                    for root in (os.path.realpath(temp), temp):
                        output = output.replace(root, "/srv")
                    outputs.append(output)
                self.assertEqual(expected[module.__name__], tuple(outputs))

    def test_console_http_upgrade_requires_a_live_paired_client_ticket(self):
        import http.client
        bundled = load_bundled_hand_server()
        with tempfile.TemporaryDirectory() as temp:
            hand = bundled.HandServer(temp, "test-hand", "test")
            hand.state.save_json("paired_clients.json", {"owner": {"status": "APPROVED"}})
            with bundled.ThreadedHandServer(("127.0.0.1", 0), bundled.HandConnectionHandler, hand) as tcp:
                thread = threading.Thread(target=tcp.serve_forever, daemon=True)
                thread.start()
                try:
                    ticket, _ = hand.issue_ws_token("owner")
                    revoked, _ = hand.issue_ws_token("other")
                    for token, status in ((revoked, 403), (ticket, 101), (ticket, 403)):
                        conn = http.client.HTTPConnection(*tcp.server_address, timeout=5)
                        try:
                            conn.request("GET", "/events?token=" + token, headers={
                                "Upgrade": "websocket", "Connection": "Upgrade",
                                "Sec-WebSocket-Version": "13",
                                "Sec-WebSocket-Key": b64e(os.urandom(16)),
                            })
                            with conn.getresponse() as response:
                                self.assertEqual(status, response.status)
                        finally:
                            conn.close()
                    owner = hand._ws_subscribe("owner")
                    other = hand._ws_subscribe("other")
                    hand.publish_event("owner", "agent.run.progress", {"message": "private"})
                    self.assertIn(b"private", owner.queue.get_nowait())
                    self.assertTrue(other.queue.empty())
                finally:
                    tcp.shutdown()
                    thread.join(timeout=5)

    def test_dispatch_does_not_treat_unapproved_envelope_folder_as_authorized(self):
        bundled = load_bundled_hand_server()
        with tempfile.TemporaryDirectory() as temp:
            base = os.path.join(temp, "agent-home")
            project = os.path.join(temp, "project")
            os.mkdir(base)
            os.mkdir(project)
            server = bundled.HandServer(os.path.join(temp, "state"), "device", "test")
            server.state.save_json("auth.json", {
                "agent": {"folders": [base], "authorized_project_folders": []}
            })
            signing_key = b"s" * 32
            task_id = "authorize-test"
            events = []
            server._send = lambda conn, key, envelope, kind, args, seq: events.append((kind, args))
            envelope = {
                "type": "cross_device_tool_call", "version": 1, "seq": 1,
                "task_id": task_id, "agent_id": "agent",
                "source_device_id": "client", "target_device_id": "device",
                "folder": project, "action": "authorize_project_folder",
                "args": {
                    "credential": make_credential(signing_key, task_id, "device", project, "agent"),
                    "folder": project,
                },
            }

            server._dispatch(None, b"k" * 32, signing_key, "client", envelope)

            self.assertEqual("cross_device_error", events[-1][0])
            self.assertEqual(bundled.ERR_WRONG_FOLDER, events[-1][1]["code"])
            auth = server.state.load_json("auth.json", {})
            self.assertEqual([], auth["agent"]["authorized_project_folders"])

    def test_authorization_uses_requested_args_folder_and_echoes_it(self):
        bundled = load_bundled_hand_server()
        with tempfile.TemporaryDirectory() as temp:
            base = os.path.join(temp, "agent-home")
            requested = os.path.join(temp, "project")
            os.mkdir(base)
            os.mkdir(requested)
            server = bundled.HandServer(os.path.join(temp, "state"), "device", "test")
            server.state.save_json("auth.json", {
                "agent": {"folders": [base], "authorized_project_folders": []}
            })
            events = []
            server._send = lambda conn, key, envelope, kind, args, seq: events.append(args)

            server._do_authorize_project_folder(
                None, b"", {"task_id": "task"}, 1, "task", "agent",
                {"folder": requested}, "client",
            )

            result = json.loads(events[-1]["output"])
            self.assertTrue(result["authorized"])
            self.assertEqual(requested, result["requested_folder"])
            self.assertEqual(os.path.realpath(requested), result["folder"])
            grants = server.state.load_json("project_grants.json", {})
            self.assertEqual({"client": {"agent": [os.path.realpath(requested)]}}, grants)


class BundledHandOutputTest(unittest.TestCase):
    def test_bundled_runner_drains_stdout_after_process_exit(self):
        bundled = load_bundled_hand_server()
        real_popen = bundled.subprocess.Popen

        def exited_before_read(*args, **kwargs):
            proc = real_popen(*args, **kwargs)
            proc.wait(timeout=5)
            return proc

        lines = []
        with tempfile.TemporaryDirectory() as folder:
            with patch.object(bundled.subprocess, "Popen", side_effect=exited_before_read):
                code, output, timed_out = bundled.run_cli_agent(
                    sys.executable, [sys.executable, "-c", "print('step one'); print('RESULT: ok')"],
                    "", "bundled-exited", folder, on_line=lines.append)
        self.assertEqual(0, code)
        self.assertFalse(timed_out)
        self.assertIn("RESULT: ok", output)
        self.assertIn("step one\n", lines)


class HandServerTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.work = os.path.join(self.tmp.name, "work")
        os.makedirs(self.work)
        # fake agent：逐行输出三行后打印结果并退出。
        self.fake_agent = os.path.join(self.tmp.name, "fake-agent.sh")
        with open(self.fake_agent, "w", encoding="utf-8") as f:
            f.write("#!/bin/sh\n"
                    "echo 'step one'\n"
                    "echo 'step two'\n"
                    "echo 'RESULT: ok'\n")
        os.chmod(self.fake_agent, 0o755)
        # slow agent：用于暂停/停止测试。
        self.slow_agent = os.path.join(self.tmp.name, "slow-agent.sh")
        with open(self.slow_agent, "w", encoding="utf-8") as f:
            f.write("#!/bin/sh\n"
                    "i=0\n"
                    "while [ $i -lt 60 ]; do echo \"tick $i\"; sleep 1; i=$((i+1)); done\n"
                    "echo 'RESULT: slow done'\n")
        os.chmod(self.slow_agent, 0o755)
        state_dir = os.path.join(self.tmp.name, "state")
        self.server = hs.HandServer(state_dir, "test-vps", "Test VPS")
        self.server.state.save_json("agents.json", {
            "fake-agent": {
                "display_name": "Fake Agent", "kind": "agent",
                "capabilities": ["dev"], "folder": self.work,
                "command": [self.fake_agent, "{prompt}"], "env": {},
            },
            "slow-agent": {
                "display_name": "Slow Agent", "kind": "agent",
                "capabilities": ["dev"], "folder": self.work,
                "command": [self.slow_agent, "{prompt}"], "env": {},
            },
        })
        self.server.state.save_json("auth.json", {
            "fake-agent": [self.work],
            "slow-agent": [self.work],
        })
        self.tcp = hs.ThreadedHandServer(
            ("127.0.0.1", 0), hs.HandConnectionHandler, self.server)
        self.port = self.tcp.server_address[1]
        self.thread = threading.Thread(target=self.tcp.serve_forever, daemon=True)
        self.thread.start()
        self.client = Client("127.0.0.1", self.port, "test-vps")

    def tearDown(self):
        self.tcp.shutdown()
        self.tcp.server_close()
        self.tmp.cleanup()

    def approve_client(self):
        self.client.hello()
        clients = self.server.state.load_json("paired_clients.json", {})
        self.assertIn(self.client.device_id, clients)
        self.assertEqual(clients[self.client.device_id]["status"], "PENDING")
        clients[self.client.device_id]["status"] = "APPROVED"
        self.server.state.save_json("paired_clients.json", clients)

    # -- 密码学 ----------------------------------------------------------

    def test_rfc7748_vector(self):
        # 与 App 侧 RemoteCryptoInteropTest 同款断言：原始共享密钥
        # 4a5d9d5b… 由 X25519 交换本身得出；会话密钥是 HKDF(shared)，
        # 与原始共享密钥不同（加盐派生），但双方算出的一致，且能互解。
        alice_priv = bytes.fromhex(
            "77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        alice_pub = bytes.fromhex(
            "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a")
        bob_priv = bytes.fromhex(
            "5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        bob_pub = bytes.fromhex(
            "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f")
        expected_shared = bytes.fromhex(
            "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742")
        alice_raw = X25519PrivateKey.from_private_bytes(
            alice_priv).exchange(X25519PublicKey.from_public_bytes(bob_pub))
        self.assertEqual(alice_raw, expected_shared)
        bob_raw = X25519PrivateKey.from_private_bytes(
            bob_priv).exchange(X25519PublicKey.from_public_bytes(alice_pub))
        self.assertEqual(bob_raw, expected_shared)
        alice_session = hs.derive_session_key(alice_priv, alice_pub, bob_pub)
        bob_session = hs.derive_session_key(bob_priv, bob_pub, alice_pub)
        self.assertEqual(alice_session, bob_session)
        self.assertEqual(len(alice_session), 32)
        self.assertNotEqual(alice_session, expected_shared)
        sealed = hs.seal(alice_session, b"interop")
        self.assertEqual(hs.open_sealed(bob_session, sealed), b"interop")

    def test_seal_open_roundtrip_and_tamper(self):
        key = os.urandom(32)
        sealed = hs.seal(key, b"hello world")
        self.assertEqual(hs.open_sealed(key, sealed), b"hello world")
        tampered = bytearray(sealed)
        tampered[-1] ^= 1
        with self.assertRaises(Exception):
            hs.open_sealed(key, bytes(tampered))
        with self.assertRaises(Exception):
            hs.open_sealed(os.urandom(32), sealed)

    def test_signing_key_deterministic(self):
        session_key = os.urandom(32)
        self.assertEqual(hs.derive_signing_key(session_key),
                         hs.derive_signing_key(session_key))
        self.assertNotEqual(hs.derive_signing_key(session_key), session_key)

    def test_credential_verify_roundtrip(self):
        signing_key = os.urandom(32)
        wire = make_credential(signing_key, "t1", "test-vps", self.work, "fake-agent")
        cred = hs.parse_wire_credential(wire)
        self.assertIsNotNone(cred)
        err = hs.verify_credential(
            cred, signing_key, "t1", "test-vps", self.work, "fake-agent",
            [self.work], set(), set(), int(time.time()))
        self.assertIsNone(err)
        # 篡改任务 id → 签名不符。
        cred2 = dict(cred)
        cred2["task_id"] = "other"
        err2 = hs.verify_credential(
            cred2, signing_key, "other", "test-vps", self.work, "fake-agent",
            [self.work], set(), set(), int(time.time()))
        self.assertEqual(err2, hs.ERR_INVALID_CREDENTIAL)

    # -- hello / 配对 ------------------------------------------------------

    def test_hello_returns_agents_and_pending(self):
        reply = self.client.hello()
        self.assertEqual(reply["device_id"], "test-vps")
        agent_ids = [a["agent_id"] for a in reply["agents"]]
        self.assertIn("fake-agent", agent_ids)
        self.assertTrue(reply["agents"][0]["available"])

    # -- hello repos（P1 能力卡，2026-11-11）-------------------------------

    def test_hello_agents_include_git_repos(self):
        # 工作文件夹是个 git 仓库：hello 的 repos 里有分支 + 短 commit。
        import shutil
        import subprocess
        if shutil.which("git") is None:
            self.skipTest("git 不在测试环境里")
        repo = os.path.join(self.tmp.name, "repo")
        os.makedirs(repo)
        subprocess.run(["git", "init", "-q", repo], check=True, timeout=30)
        subprocess.run(["git", "-C", repo, "config", "user.email", "t@t"],
                       check=True, timeout=10)
        subprocess.run(["git", "-C", repo, "config", "user.name", "t"],
                       check=True, timeout=10)
        with open(os.path.join(repo, "a.txt"), "w", encoding="utf-8") as f:
            f.write("hello")
        subprocess.run(["git", "-C", repo, "add", "."], check=True, timeout=10)
        subprocess.run(["git", "-C", repo, "commit", "-qm", "init"],
                       check=True, timeout=30)
        branch = subprocess.run(
            ["git", "-C", repo, "rev-parse", "--abbrev-ref", "HEAD"],
            capture_output=True, text=True, check=True, timeout=10).stdout.strip()
        commit = subprocess.run(
            ["git", "-C", repo, "rev-parse", "--short=12", "HEAD"],
            capture_output=True, text=True, check=True, timeout=10).stdout.strip()
        agents = self.server.state.load_json("agents.json", {})
        agents["repo-agent"] = {
            "display_name": "Repo Agent", "kind": "agent",
            "capabilities": ["dev"], "folder": repo,
            "command": [self.fake_agent, "{prompt}"], "env": {},
        }
        self.server.state.save_json("agents.json", agents)
        reply = self.client.hello()
        entry = next(a for a in reply["agents"] if a["agent_id"] == "repo-agent")
        self.assertEqual(entry["repos"], [
            {"path": repo, "branch": branch, "commit": commit},
        ])

    def test_hello_agents_non_git_folder_repos_empty(self):
        # 工作文件夹不是 git 仓库：repos 为空数组，不编造。
        reply = self.client.hello()
        entry = next(a for a in reply["agents"] if a["agent_id"] == "fake-agent")
        self.assertEqual(entry["repos"], [])

    def test_git_repos_for_folder_missing_folder_empty(self):
        self.assertEqual(
            hs.git_repos_for_folder(os.path.join(self.tmp.name, "no-such-dir")), [])

    def test_hello_survives_slow_git_within_app_timeout(self):
        # 2026-12-15 握手修复回归：git 启动慢（proot/Termux）时 hello
        # 必须在 App 5 秒超时内回包。旧实现两次 git x 5 秒超时串行，
        # 一次 hello 就堵过超时，App 报握手失败。
        fakebin = os.path.join(self.tmp.name, "fakebin")
        os.makedirs(fakebin)
        fake_git = os.path.join(fakebin, "git")
        with open(fake_git, "w", encoding="utf-8") as f:
            f.write("#!/bin/sh\nsleep 3\necho main\n")
        os.chmod(fake_git, 0o755)
        hs._GIT_REPOS_CACHE.clear()
        env = {"PATH": fakebin + os.pathsep + os.environ.get("PATH", "")}
        with patch.dict(os.environ, env):
            started = time.time()
            reply = self.client.hello()
            elapsed = time.time() - started
            self.assertEqual(reply["type"], "wherevercode_hello")
            self.assertLess(elapsed, 4.5)
            # 第二次 hello 命中缓存，不再付慢 git 的钱。
            started = time.time()
            self.client.hello()
            self.assertLess(time.time() - started, 2.0)
        hs._GIT_REPOS_CACHE.clear()

    def test_hello_survives_agents_exception(self):
        # agents()/probes/extensions 任一抛异常不得杀 hello 连接。
        with patch.object(self.server, "agents",
                          side_effect=RuntimeError("boom")), \
                patch.object(self.server, "provider_probes",
                             side_effect=RuntimeError("boom")):
            reply = self.client.hello()
        self.assertEqual(reply["type"], "wherevercode_hello")
        self.assertEqual(reply["agents"], [])
        self.assertEqual(reply["provider_probes"], [])

    def test_hello_fragmented_frame(self):
        # 帧头/帧体逐字节到达（慢链路分片）也要正确拼帧回 hello；
        # 入口分流实读 4 字节，不依赖 MSG_PEEK 语义。
        payload = json.dumps({
            "type": "wherevercode_hello", "version": 1,
            "device_id": "iphone-fragtest",
            "public_key_b64": b64e(os.urandom(32)),
        }).encode("utf-8")
        frame = len(payload).to_bytes(4, "big") + payload
        with socket.create_connection(("127.0.0.1", self.port), timeout=5) as conn:
            conn.settimeout(5)
            for i in range(len(frame)):
                conn.sendall(frame[i:i + 1])
            reply = json.loads(hs.read_frame(conn, timeout=5).decode("utf-8"))
        self.assertEqual(reply["type"], "wherevercode_hello")
        self.assertEqual(reply["device_id"], "test-vps")

    def test_health_probe_does_not_run_agents(self):
        # 看门狗 health 探活不得同步跑 agents()（含 git 子进程），
        # 否则慢环境误判假死、反复重启 Hand。
        with patch.object(self.server, "agents",
                          side_effect=RuntimeError("must not be called")):
            reply = hs.probe_hand_health("127.0.0.1", self.port, timeout=5)
        self.assertEqual(reply["type"], "wherevercode_health_ok")

    def test_unapproved_client_sealed_call_rejected(self):
        self.client.hello()  # 只记 PENDING，不批准
        events = self.client.tool_call("t1", "fake-agent", self.work, "list",
                                       {"path": ""}, timeout=5)
        self.assertEqual(events[-1]["args"]["code"], hs.ERR_NOT_AUTHORIZED)  # 统一实现显式回错

    def test_fingerprint_matches_public_key(self):
        self.client.hello()
        expected = hashlib.sha256(self.server.public_key).hexdigest()
        self.assertEqual(self.server.fingerprint(), expected)
        self.assertEqual(len(expected), 64)

    # -- list/read/write ---------------------------------------------------

    def test_list_read_write(self):
        self.approve_client()
        with open(os.path.join(self.work, "a.txt"), "w", encoding="utf-8") as f:
            f.write("hello")
        events = self.client.tool_call("t1", "fake-agent", self.work, "list",
                                       {"path": ""})
        self.assertEqual(events[-1]["type"], "cross_device_result")
        names = [e["name"] for e in json.loads(events[-1]["args"]["output"])]
        self.assertIn("a.txt", names)
        events = self.client.tool_call("t2", "fake-agent", self.work, "read",
                                       {"path": "a.txt"})
        self.assertEqual(events[-1]["args"]["output"], "hello")
        events = self.client.tool_call("t3", "fake-agent", self.work, "write",
                                       {"path": "b.txt", "content": "bye"})
        self.assertEqual(events[-1]["type"], "cross_device_result")
        with open(os.path.join(self.work, "b.txt"), encoding="utf-8") as f:
            self.assertEqual(f.read(), "bye")

    def test_path_traversal_rejected(self):
        self.approve_client()
        events = self.client.tool_call("t1", "fake-agent", self.work, "read",
                                       {"path": "../../etc/passwd"})
        self.assertEqual(events[-1]["type"], "cross_device_error")
        self.assertEqual(events[-1]["args"]["code"], hs.ERR_PATH_NOT_ALLOWED)
        events = self.client.tool_call("t2", "fake-agent", self.work, "write",
                                       {"path": "../escape.txt", "content": "x"})
        self.assertEqual(events[-1]["args"]["code"], hs.ERR_PATH_NOT_ALLOWED)
        self.assertFalse(os.path.exists(os.path.join(self.tmp.name, "escape.txt")))

    def test_unauthorized_folder_rejected(self):
        self.approve_client()
        events = self.client.tool_call("t1", "fake-agent", "/tmp", "list",
                                       {"path": ""})
        self.assertEqual(events[-1]["type"], "cross_device_error")
        self.assertEqual(events[-1]["args"]["code"], hs.ERR_WRONG_FOLDER)

    def test_authorize_project_folder_requires_existing_absolute_dir_and_is_idempotent(self):
        self.approve_client()
        extra = os.path.join(self.tmp.name, "project")
        os.makedirs(extra)
        events = self.client.tool_call(
            "t-grant", "fake-agent", self.work, "authorize_project_folder",
            {"folder": extra})
        self.assertEqual(events[-1]["type"], "cross_device_result")
        result = json.loads(events[-1]["args"]["output"])
        self.assertTrue(result["authorized"])
        self.assertFalse(result["already"])
        self.assertEqual(extra, result["requested_folder"])
        self.assertEqual("fake-agent", result["agent_id"])
        self.assertIn(os.path.realpath(extra), self.server.authorized_folders("fake-agent", self.client.device_id))

        repeated = self.client.tool_call(
            "t-grant-retry", "fake-agent", self.work, "authorize_project_folder",
            {"folder": extra})
        self.assertTrue(json.loads(repeated[-1]["args"]["output"])["already"])

        relative = self.client.tool_call(
            "t-grant-relative", "fake-agent", self.work, "authorize_project_folder",
            {"folder": "relative/project"})
        self.assertEqual(relative[-1]["type"], "cross_device_error")
        self.assertEqual(relative[-1]["args"]["code"], hs.ERR_PATH_NOT_ALLOWED)

    def test_project_grant_is_bound_to_authenticated_device_and_agent(self):
        self.approve_client()
        project = os.path.realpath(os.path.join(self.tmp.name, "private-project"))
        os.mkdir(project)
        self.client.tool_call("grant", "fake-agent", self.work,
                              "authorize_project_folder", {"folder": project})
        original = self.client
        events = original.tool_call("read", "fake-agent", project, "list", {})
        self.assertEqual("cross_device_result", events[-1]["type"])
        events = original.tool_call("read", "slow-agent", project, "list", {})
        self.assertEqual(hs.ERR_WRONG_FOLDER, events[-1]["args"]["code"])

        self.client = Client("127.0.0.1", self.port, "test-vps")
        self.approve_client()
        events = self.client.tool_call("read", "fake-agent", project, "list", {})
        self.assertEqual(hs.ERR_WRONG_FOLDER, events[-1]["args"]["code"])
        for source in ("", original.device_id):
            credential = make_credential(self.client.signing_key, "read", "test-vps",
                                         self.work, "fake-agent", source=source)
            events = self.client.tool_call("read", "fake-agent", self.work, "list",
                                           {"credential": credential})
            self.assertEqual(hs.ERR_WRONG_TASK, events[-1]["args"]["code"])

    def test_copied_device_id_with_new_key_cannot_use_pairing(self):
        self.approve_client()
        intruder = Client("127.0.0.1", self.port, "test-vps")
        intruder.device_id = self.client.device_id
        intruder.hello()
        intruder_events = intruder.tool_call("read", "fake-agent", self.work, "list", {})
        self.assertEqual(intruder_events[-1]["args"]["code"], "key_mismatch")

    def test_delivery_retries_return_identical_bytes_without_executing_again(self):
        self.approve_client()
        with open(self.fake_agent, "w", encoding="utf-8") as f:
            f.write("#!/bin/sh\n"
                    "echo run >> invocations\n"
                    "p=${1##*：}\n"
                    'printf "sample" > "$p"\n'
                    "echo done\n")
        run_args = {"argv": json.dumps(["agent", "fake-agent", "deliver"]), "attempt": "attempt-1"}
        run = self.client.tool_call("deliver", "fake-agent", self.work, "run", run_args)[-1]
        self.assertEqual("cross_device_result", run["type"], run)
        record = run["args"]
        self.assertEqual(b"sample", base64.b64decode(record["artifact_b64"]))
        self.assertEqual(hashlib.sha256(b"sample").hexdigest(), record["artifact_sha256"])
        retry = self.client.tool_call("deliver", "fake-agent", self.work, "run", run_args)[-1]
        self.assertEqual(record, retry["args"])
        for attempt, expected in [("attempt-1", None), ("../attempt-1", "artifact_missing")]:
            fetched = self.client.tool_call("deliver", "fake-agent", self.work,
                                            "get_artifact", {"attempt": attempt})[-1]
            self.assertEqual(expected, fetched["args"].get("code"))
            if expected is None:
                self.assertEqual(record, fetched["args"])
        with open(os.path.join(self.work, "invocations"), encoding="utf-8") as f:
            self.assertEqual(["run"], f.read().splitlines())

    def test_hand_crash_kills_suspended_process_group(self):
        import signal
        import subprocess
        marker = os.path.join(self.tmp.name, "watchdog-ready")
        # Launch a separate Hand worker and suspend its actual agent. A
        # marker written after resume would expose an orphan surviving SIGKILL.
        program = """
import os, signal, sys, time
from server.hand_server import spawn_agent
child, lease = spawn_agent([sys.executable, "-c", sys.argv[1], sys.argv[2]])
child.wait()
"""
        agent = """
import os, signal, sys, time
with open(sys.argv[1], "w") as f:
    f.write(str(os.getpid()))
os.kill(os.getpid(), signal.SIGSTOP)
time.sleep(30)
"""
        parent = subprocess.Popen([sys.executable, "-c", program, agent, marker])
        try:
            for _ in range(100):
                try:
                    with open(marker, encoding="utf-8") as f:
                        pid = int(f.read())
                    break
                except (FileNotFoundError, ValueError):
                    time.sleep(0.05)
            else:
                self.fail("agent did not start")
            parent.kill()
            parent.wait(timeout=5)
            for _ in range(100):
                result = subprocess.run(["ps", "-o", "stat=", "-p", str(pid)],
                                        capture_output=True, text=True)
                if result.returncode != 0 or result.stdout.strip().startswith("Z"):
                    break
                time.sleep(0.05)
            else:
                os.killpg(pid, signal.SIGKILL)
                self.fail("agent survived Hand crash")
        finally:
            if parent.poll() is None:
                parent.kill()
                parent.wait(timeout=5)

    def test_delivery_rejects_symlink_and_never_reads_target(self):
        self.approve_client()
        with open(self.fake_agent, "w", encoding="utf-8") as f:
            f.write("#!/bin/sh\n"
                    "p=${1##*：}\n"
                    'ln -s /etc/hosts "$p"\n'
                    "echo done\n")
        run = self.client.tool_call("deliver", "fake-agent", self.work, "run", {
            "argv": json.dumps(["agent", "fake-agent", "deliver"]), "attempt": "attempt-1",
        })[-1]
        self.assertEqual("artifact_invalid", run["args"]["code"], run)

    def test_authorize_project_folder_rejects_missing_directory(self):
        self.approve_client()
        missing = os.path.join(self.tmp.name, "missing")
        events = self.client.tool_call(
            "t-grant-missing", "fake-agent", self.work, "authorize_project_folder",
            {"folder": missing})
        self.assertEqual(events[-1]["type"], "cross_device_error")
        self.assertEqual(events[-1]["args"]["code"], hs.ERR_PATH_NOT_ALLOWED)
        self.assertNotIn(missing, self.server.authorized_folders("fake-agent", self.client.device_id))

    # -- run / 控制 ----------------------------------------------------------

    def test_exited_agent_stdout_is_drained(self):
        self.approve_client()
        real_popen = hs.subprocess.Popen

        def exited_before_read(*args, **kwargs):
            proc = real_popen(*args, **kwargs)
            proc.wait(timeout=5)
            return proc

        with patch.object(hs.subprocess, "Popen", side_effect=exited_before_read):
            events = self.client.tool_call(
                "exited", "fake-agent", self.work, "run",
                {"argv": json.dumps(["agent", "fake-agent", "hello"]),
                 "timeout": "30", "control": json.dumps({"goal_version": 1, "epoch": 1})})
        self.assertTrue(any(e["type"] == "cross_device_progress" for e in events))
        self.assertIn("RESULT: ok", events[-1]["args"]["output"])

    def test_fake_agent_run_streams_progress_and_result(self):
        self.approve_client()
        events = self.client.tool_call(
            "t1", "fake-agent", self.work, "run",
            {"argv": json.dumps(["agent", "fake-agent", "在吗"]),
             "timeout": "30",
             "control": json.dumps({"goal_version": 1, "epoch": 1})})
        kinds = [e["type"] for e in events]
        self.assertIn("cross_device_progress", kinds)
        self.assertEqual(events[-1]["type"], "cross_device_result")
        self.assertIn("RESULT: ok", events[-1]["args"]["output"])
        messages = [e["args"]["message"] for e in events
                    if e["type"] == "cross_device_progress"]
        self.assertIn("step one", messages)

    def test_control_pause_resume_stop(self):
        self.approve_client()
        results: list[list[dict]] = []
        errors: list[Exception] = []

        def run_slow():
            try:
                results.append(self.client.tool_call(
                    "tslow", "slow-agent", self.work, "run",
                    {"argv": json.dumps(["agent", "slow-agent", "慢慢跑"]),
                     "timeout": "120",
                     "control": json.dumps({"goal_version": 1, "epoch": 1})},
                    timeout=130))
            except Exception as e:  # noqa: BLE001 - 测试里记录后断言
                errors.append(e)

        t = threading.Thread(target=run_slow, daemon=True)
        t.start()
        # 等进程起来。
        for _ in range(50):
            if "tslow" in self.server.processes:
                break
            time.sleep(0.1)
        self.assertIn("tslow", self.server.processes)
        proc = self.server.processes["tslow"]
        # pause → 进程停住（SIGSTOP 后 poll 仍为 None，但不再出 tick）。
        ev = self.client.tool_call(
            "tslow", "slow-agent", self.work, "run",
            {"argv": json.dumps(["__control__", "pause", "op-1"]),
             "control": json.dumps({"goal_version": 1, "epoch": 1})},
            timeout=10)
        self.assertEqual(ev[-1]["type"], "cross_device_result")
        self.assertTrue(json.loads(ev[-1]["args"]["output"])["confirmed"])
        # resume → 继续。
        ev = self.client.tool_call(
            "tslow", "slow-agent", self.work, "run",
            {"argv": json.dumps(["__control__", "resume", "op-2"]),
             "control": json.dumps({"goal_version": 1, "epoch": 1})},
            timeout=10)
        self.assertTrue(json.loads(ev[-1]["args"]["output"])["confirmed"])
        # Stop must also work when the process is still suspended.
        ev = self.client.tool_call(
            "tslow", "slow-agent", self.work, "run",
            {"argv": json.dumps(["__control__", "pause", "op-2b"])})
        self.assertTrue(json.loads(ev[-1]["args"]["output"])["confirmed"])
        # stop → run 调用以 remote_controlled_stop 终态。
        ev = self.client.tool_call(
            "tslow", "slow-agent", self.work, "run",
            {"argv": json.dumps(["__control__", "stop", "op-3"]),
             "control": json.dumps({"goal_version": 1, "epoch": 1})},
            timeout=10)
        self.assertTrue(json.loads(ev[-1]["args"]["output"])["confirmed"])
        t.join(timeout=20)
        self.assertFalse(t.is_alive(), "run 调用应在 stop 后结束")
        self.assertEqual(errors, [])
        self.assertEqual(len(results), 1)
        self.assertEqual(results[0][-1]["type"], "cross_device_error")
        self.assertEqual(results[0][-1]["args"]["code"],
                         hs.ERR_REMOTE_CONTROLLED_STOP)

        self.assertIsNotNone(proc.poll())
        retried_stop = self.client.tool_call(
            "tslow", "slow-agent", self.work, "run",
            {"argv": json.dumps(["__control__", "stop", "op-3"])})
        self.assertTrue(json.loads(retried_stop[-1]["args"]["output"])["confirmed"])
        restarted = hs.HandServer(self.server.state.dir, self.server.device_id, "restarted")
        self.assertIn("tslow", restarted.revoked_tasks)
        replay = self.client.tool_call(
            "tslow", "slow-agent", self.work, "run",
            {"argv": json.dumps(["agent", "slow-agent", "retry"])})
        self.assertEqual(hs.ERR_REVOKED_CREDENTIAL, replay[-1]["args"]["code"])

    def test_change_goal_bumps_version_and_stale_snapshot_rejected(self):
        self.approve_client()
        ev = self.client.tool_call(
            "t1", "fake-agent", self.work, "run",
            {"argv": json.dumps(["__control__", "change_goal", "op-9", "新目标"]),
             "control": json.dumps({"goal_version": 1, "epoch": 1})},
            timeout=10)
        out = json.loads(ev[-1]["args"]["output"])
        self.assertTrue(out["confirmed"])
        # 服务端 goal_version 已是 2；旧快照（1）再调 run 应被拒。
        events = self.client.tool_call(
            "t1", "fake-agent", self.work, "run",
            {"argv": json.dumps(["agent", "fake-agent", "再跑一次"]),
             "timeout": "30",
             "control": json.dumps({"goal_version": 1, "epoch": 1})})
        self.assertEqual(events[-1]["type"], "cross_device_error")
        self.assertEqual(events[-1]["args"]["code"], hs.ERR_STALE_GOAL_VERSION)
        # 新快照（2）可通过。
        events = self.client.tool_call(
            "t1", "fake-agent", self.work, "run",
            {"argv": json.dumps(["agent", "fake-agent", "再跑一次"]),
             "timeout": "30",
             "control": json.dumps({"goal_version": 2, "epoch": 1})})
        self.assertEqual(events[-1]["type"], "cross_device_result")


class HandDynamicDiscoveryTest(unittest.TestCase):
    """覆盖动态发现、防误判探测（四态区分+重试退避+模型自动探测切换）与应用层 health 探活。"""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.state_dir = os.path.join(self.tmp.name, "state")
        self.fake_home = os.path.join(self.tmp.name, "home")
        self.local_bin = os.path.join(self.fake_home, ".local", "bin")
        self.work = os.path.join(self.tmp.name, "work")
        os.makedirs(self.local_bin, exist_ok=True)
        os.makedirs(self.work, exist_ok=True)
        self.sleeps: list[float] = []

    def tearDown(self):
        self.tmp.cleanup()

    def _write_fake_cli(self, name: str, body: str) -> str:
        path = os.path.join(self.local_bin, name)
        with open(path, "w", encoding="utf-8") as f:
            f.write(f"#!{sys.executable}\n" + body)
        os.chmod(path, 0o755)
        return path

    def _isolated_specs(self) -> dict[str, dict]:
        # 只扫描临时 fake_home 下的 ~/.local/bin，避免被宿主机真实安装的 agy/codex/claude 干扰。
        return {
            "agy": {
                "display_name": "Antigravity (agy)",
                "kind": "cli",
                "capabilities": ["dev", "code", "agent"],
                "binary_names": ["agy"],
                "extra_paths": ["~/.local/bin/agy"],
                "command_template": ["{binary}", "--print", "{prompt}"],
                "model_flag": "--model",
                "version_args": ["--version"],
                "models_args": ["models"],
                "model_probe_args": ["--model", "{model}", "--print", "ping"],
                "candidate_models": ["cand-model-broken", "cand-model-ok", "cand-model-backup"],
            },
            "codex": {
                "display_name": "Codex CLI",
                "kind": "cli",
                "capabilities": ["dev", "code", "agent"],
                "binary_names": ["codex"],
                "extra_paths": ["~/.local/bin/codex"],
                "command_template": ["{binary}", "exec", "{prompt}"],
                "version_args": ["--version"],
            },
            "claude": {
                "display_name": "Claude Code",
                "kind": "cli",
                "capabilities": ["dev", "code", "agent"],
                "binary_names": ["claude"],
                "extra_paths": ["~/.local/bin/claude"],
                "command_template": ["{binary}", "-p", "{prompt}"],
                "version_args": ["--version"],
            },
        }

    def _make_manager(self, *, specs=None, empty_path=True) -> hs.AgentDiscoveryManager:
        store = hs.StateStore(self.state_dir)

        def _env():
            return {
                "HOME": self.fake_home,
                "PATH": "" if empty_path else self.local_bin,
            }

        return hs.AgentDiscoveryManager(
            store,
            specs=self._isolated_specs() if specs is None else specs,
            probe_timeout=5.0,
            max_retries=3,
            retry_backoff=(0.01, 0.02),
            transient_failure_threshold=3,
            env_provider=_env,
            sleep_fn=lambda d: self.sleeps.append(d),
        )

    def _start_server(self, mgr: hs.AgentDiscoveryManager):
        server = hs.HandServer(
            self.state_dir,
            "test-hand-dyn",
            "Dynamic Hand",
            0,
            discovery_manager=mgr,
            auto_discover=True,
        )
        tcp = hs.ThreadedHandServer(("127.0.0.1", 0), hs.HandConnectionHandler, server)
        port = tcp.server_address[1]
        server.port = port
        thread = threading.Thread(target=tcp.serve_forever, daemon=True)
        thread.start()
        return server, tcp, port

    def test_dynamic_discovery_finds_agy_outside_path_and_exposes_via_hello(self):
        agy_path = self._write_fake_cli(
            "agy",
            """
import sys
if sys.argv[1:] == ["--version"]:
    print("ERROR: logging before google.Init: Android tz", file=sys.stderr)
    print("1.5.26")
elif sys.argv[1:] == ["models"]:
    print("gemini-4-neon-high    Gemini 4 Neon (High)")
    print("gemini-4-carbon-medium Gemini 4 Carbon (Medium)")
""",
        )
        mgr = self._make_manager(empty_path=True)
        server, tcp, port = self._start_server(mgr)
        try:
            client = Client("127.0.0.1", port, "test-hand-dyn")
            reply = client.hello()
            agent_map = {a["agent_id"]: a for a in reply["agents"]}
            self.assertIn("agy", agent_map)
            # 统一实现 hello 同时含内置注册表已发现的 Agent（如 codex）

            agy = agent_map["agy"]
            self.assertTrue(agy["available"])
            self.assertEqual(agy["binary"], os.path.abspath(agy_path))
            self.assertEqual(agy["version"], "1.5.26")
            self.assertEqual(agy["probe_status"], hs.PROBE_STATUS_AVAILABLE)
            self.assertTrue(agy["probed_at"].endswith("Z"))
            self.assertEqual(agy["models"], ["gemini-4-neon-high", "gemini-4-carbon-medium"])
            self.assertEqual(agy["selected_model"], "gemini-4-neon-high")
            self.assertEqual(agy["model_probe_source"], "cli_models_list")

            probes = {p["agent_id"]: p for p in reply["provider_probes"]}
            self.assertEqual(probes["codex"]["probe_status"], hs.PROBE_STATUS_NOT_INSTALLED)
            self.assertFalse(probes["codex"]["available"])
            self.assertEqual(probes["claude"]["probe_status"], hs.PROBE_STATUS_NOT_INSTALLED)
        finally:
            tcp.shutdown()
            tcp.server_close()

    def test_probe_not_logged_in_distinguished_from_not_installed(self):
        self._write_fake_cli(
            "agy",
            """
import sys
if sys.argv[1:] == ["--version"]:
    print("1.5.26")
elif sys.argv[1:] == ["models"]:
    print("Error: not logged in. Please run 'agy login'.", file=sys.stderr)
    sys.exit(1)
""",
        )
        mgr = self._make_manager(empty_path=True)
        rec = mgr.probe_agent("agy")
        self.assertTrue(rec["installed"])
        self.assertFalse(rec["available"])
        self.assertEqual(rec["probe_status"], hs.PROBE_STATUS_NOT_LOGGED_IN)
        self.assertEqual(rec["version"], "1.5.26")
        self.assertEqual(self.sleeps, [], "明确未登录不应盲目重试")

    def test_probe_transient_failure_retries_and_does_not_kill_healthy_provider(self):
        counter_file = os.path.join(self.tmp.name, "agy_counter.txt")
        mode_file = os.path.join(self.tmp.name, "agy_mode.txt")
        with open(mode_file, "w", encoding="utf-8") as f:
            f.write("ok")
        self._write_fake_cli(
            "agy",
            f"""
import pathlib, sys
mode = pathlib.Path({mode_file!r}).read_text().strip()
counter_p = pathlib.Path({counter_file!r})
n = int(counter_p.read_text()) + 1 if counter_p.exists() else 1
counter_p.write_text(str(n))
if sys.argv[1:] == ["--version"]:
    if mode == "flaky" and n < 3:
        print("temporary network error", file=sys.stderr)
        sys.exit(1)
    if mode == "down":
        print("503 service temporarily unavailable", file=sys.stderr)
        sys.exit(1)
    print("1.5.25")
elif sys.argv[1:] == ["models"]:
    print("gemini-4-neon-medium Gemini 4 Neon (Medium)")
""",
        )
        mgr = self._make_manager(empty_path=True)
        # 1. 首次健康探测
        r0 = mgr.probe_agent("agy")
        self.assertTrue(r0["available"])
        self.assertEqual(r0["version"], "1.5.25")

        # 2. 瞬态抖动但重试第 3 次内自愈
        if os.path.exists(counter_file):
            os.remove(counter_file)
        with open(mode_file, "w", encoding="utf-8") as f:
            f.write("flaky")
        r1 = mgr.probe_agent("agy")
        self.assertTrue(r1["available"])
        self.assertEqual(r1["probe_status"], hs.PROBE_STATUS_AVAILABLE)
        self.assertEqual(r1["probe_attempts"], 3)
        self.assertGreaterEqual(len(self.sleeps), 2)

        # 3. 重试耗尽的暂时失败：前 2 轮不把已健康 provider 判死，第 3 轮达阈值才置 False
        with open(mode_file, "w", encoding="utf-8") as f:
            f.write("down")
        f1 = mgr.probe_agent("agy")
        self.assertEqual(f1["probe_status"], hs.PROBE_STATUS_TRANSIENT_FAILURE)
        self.assertTrue(f1["available"], "单次瞬态失败不应直接判 unavailable")
        self.assertEqual(f1["version"], "1.5.25")
        f2 = mgr.probe_agent("agy")
        self.assertEqual(f2["probe_status"], hs.PROBE_STATUS_TRANSIENT_FAILURE)
        self.assertTrue(f2["available"], "连续失败未达阈值不应判 unavailable")
        f3 = mgr.probe_agent("agy")
        self.assertEqual(f3["probe_status"], hs.PROBE_STATUS_TRANSIENT_FAILURE)
        self.assertFalse(f3["available"], "连续失败达阈值后才置 unavailable")

        # 4. 恢复正常后立即回 available
        with open(mode_file, "w", encoding="utf-8") as f:
            f.write("ok")
        recovered = mgr.probe_agent("agy")
        self.assertTrue(recovered["available"])
        self.assertEqual(recovered["probe_status"], hs.PROBE_STATUS_AVAILABLE)

    def test_probe_version_change_refreshes_models_without_killing_provider(self):
        ver_file = os.path.join(self.tmp.name, "agy_ver.txt")
        models_file = os.path.join(self.tmp.name, "agy_models.txt")
        with open(ver_file, "w", encoding="utf-8") as f:
            f.write("1.5.25")
        with open(models_file, "w", encoding="utf-8") as f:
            f.write("gemini-3-old Legacy Model\n")
        self._write_fake_cli(
            "agy",
            f"""
import pathlib, sys
if sys.argv[1:] == ["--version"]:
    print(pathlib.Path({ver_file!r}).read_text().strip())
elif sys.argv[1:] == ["models"]:
    print(pathlib.Path({models_file!r}).read_text(), end="")
""",
        )
        mgr = self._make_manager(empty_path=True)
        r1 = mgr.probe_agent("agy")
        self.assertEqual(r1["version"], "1.5.25")
        self.assertEqual(r1["selected_model"], "gemini-3-old")
        self.assertEqual(r1["probe_status"], hs.PROBE_STATUS_AVAILABLE)

        # 模拟 agy 升级且模型目录整体更换（Paseo 踩坑场景）
        with open(ver_file, "w", encoding="utf-8") as f:
            f.write("1.5.26")
        with open(models_file, "w", encoding="utf-8") as f:
            f.write("gemini-4-neon-high Gemini 4 Neon (High)\ngemini-4-carbon-medium Gemini 4 Carbon\n")
        r2 = mgr.probe_agent("agy")
        self.assertTrue(r2["available"], "版本升级绝不能把 provider 判死")
        self.assertEqual(r2["probe_status"], hs.PROBE_STATUS_VERSION_CHANGED)
        self.assertEqual(r2["previous_version"], "1.5.25")
        self.assertEqual(r2["version"], "1.5.26")
        self.assertEqual(r2["selected_model"], "gemini-4-neon-high")
        self.assertEqual(r2["models"], ["gemini-4-neon-high", "gemini-4-carbon-medium"])

        # 版本稳定后下一次探测恢复 available
        r3 = mgr.probe_agent("agy")
        self.assertEqual(r3["probe_status"], hs.PROBE_STATUS_AVAILABLE)
        self.assertTrue(r3["available"])

    def test_model_probe_candidate_fallback_when_cli_lacks_models_subcommand(self):
        self._write_fake_cli(
            "agy",
            """
import sys
if sys.argv[1:] == ["--version"]:
    print("1.5.20")
elif sys.argv[1:] == ["models"]:
    print("unknown subcommand: models", file=sys.stderr)
    sys.exit(2)
elif "--model" in sys.argv:
    idx = sys.argv.index("--model")
    model = sys.argv[idx + 1]
    if model == "cand-model-broken":
        print("Error: unknown model cand-model-broken", file=sys.stderr)
        sys.exit(1)
    if model == "cand-model-ok":
        print("pong")
        sys.exit(0)
    sys.exit(1)
""",
        )
        mgr = self._make_manager(empty_path=True)
        rec = mgr.probe_agent("agy")
        self.assertTrue(rec["available"])
        self.assertEqual(rec["selected_model"], "cand-model-ok")
        self.assertEqual(rec["models"], ["cand-model-ok"])
        self.assertEqual(rec["model_probe_source"], "candidate_fallback")

    def test_run_auto_reprobes_and_retries_on_model_catalog_change(self):
        models_file = os.path.join(self.tmp.name, "live_models.txt")
        with open(models_file, "w", encoding="utf-8") as f:
            f.write("old-model-v1 Old Model\n")
        self._write_fake_cli(
            "agy",
            f"""
import pathlib, sys
mf = pathlib.Path({models_file!r})
if sys.argv[1:] == ["--version"]:
    print("1.5.26")
elif sys.argv[1:] == ["models"]:
    print(mf.read_text(), end="")
elif "--model" in sys.argv:
    model = sys.argv[sys.argv.index("--model") + 1]
    prompt = sys.argv[-1]
    if model == "old-model-v1":
        # 运行瞬间发现旧模型下线，模型目录已换成 new-model-v2
        mf.write_text("new-model-v2 New Model\\n")
        print("Error: unknown model old-model-v1")
        sys.exit(1)
    print(f"OK:{{model}}:{{prompt}}")
""",
        )
        mgr = self._make_manager(empty_path=True)
        server, tcp, port = self._start_server(mgr)
        try:
            server.state.save_json("auth.json", {"agy": [self.work]})
            client = Client("127.0.0.1", port, "test-hand-dyn")
            client.hello()
            clients = server.state.load_json("paired_clients.json", {})
            clients[client.device_id]["status"] = "APPROVED"
            server.state.save_json("paired_clients.json", clients)

            events = client.tool_call(
                "task-model-switch",
                "agy",
                self.work,
                "run",
                {"argv": json.dumps(["agent", "agy", "hello-agy"]), "timeout": "30"},
            )
            self.assertEqual(events[-1]["type"], "cross_device_result")
            self.assertIn("OK:new-model-v2:hello-agy", events[-1]["args"]["output"])
            self.assertEqual(mgr.snapshot()["agy"]["selected_model"], "new-model-v2")
        finally:
            tcp.shutdown()
            tcp.server_close()

    def test_health_probe_application_liveness_and_no_pairing_pollution(self):
        mgr = self._make_manager(empty_path=True)
        server, tcp, port = self._start_server(mgr)
        try:
            reply = hs.probe_hand_health("127.0.0.1", port, timeout=5.0)
            self.assertEqual(reply["type"], "wherevercode_health_ok")
            self.assertEqual(reply["device_id"], "test-hand-dyn")
            self.assertEqual(reply["fingerprint"], server.fingerprint())
            self.assertEqual(reply["pid"], os.getpid())
            self.assertGreaterEqual(reply["uptime_seconds"], 0.0)
            clients = server.state.load_json("paired_clients.json", {})
            self.assertEqual(clients, {}, "health 探活绝不能污染 paired_clients.json")
        finally:
            tcp.shutdown()
            tcp.server_close()

    def test_running_hand_mismatch_detects_other_instance(self):
        # K70 实案：Termux 本体与容器各一份 Hand 抢同一端口，容器里
        # rotate 的配对码属于容器实例，App 连的却是本体实例，填码被拒。
        # running_hand_mismatch 必须能识别端口上跑的是别的实例。
        mgr = self._make_manager(empty_path=True)
        server, tcp, port = self._start_server(mgr)
        try:
            self.assertIsNone(
                hs.running_hand_mismatch(port, server.fingerprint()))
            mismatch = hs.running_hand_mismatch(port, "0" * 64)
            self.assertIsNotNone(mismatch)
            self.assertEqual(mismatch["fingerprint"], server.fingerprint())
        finally:
            tcp.shutdown()
            tcp.server_close()
        # 端口没人跑时不警告。
        self.assertIsNone(hs.running_hand_mismatch(port, "0" * 64, timeout=0.5))


class HandAcpProtocolTest(unittest.TestCase):
    """ACP primary path (official Registry + JSON-RPC 2.0 stdio) + non-ACP adapter fallback."""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.state_dir = os.path.join(self.tmp.name, "state")
        self.work = os.path.join(self.tmp.name, "work")
        self.bin_dir = os.path.join(self.tmp.name, "bin")
        os.makedirs(self.state_dir, exist_ok=True)
        os.makedirs(self.work, exist_ok=True)
        os.makedirs(self.bin_dir, exist_ok=True)

    def tearDown(self):
        self.tmp.cleanup()

    def _write_script(self, name: str, body: str) -> str:
        path = os.path.join(self.bin_dir, name)
        with open(path, "w", encoding="utf-8") as f:
            f.write("#!" + sys.executable + "\n" + body)
        os.chmod(path, 0o755)
        return path

    def _start_server(self, mgr: hs.AgentDiscoveryManager):
        server = hs.HandServer(
            self.state_dir,
            "test-hand-acp",
            "Test Hand ACP",
            0,
            discovery_manager=mgr,
        )
        tcp = hs.ThreadedHandServer(("127.0.0.1", 0), hs.HandConnectionHandler, server)
        port = tcp.server_address[1]
        t = threading.Thread(target=tcp.serve_forever, daemon=True)
        t.start()
        return server, tcp, port

    def test_acp_registry_consumer_and_initialize_handshake_and_session_prompt(self):
        import acp_client

        fake_acp = self._write_script(
            "fake-acp-server",
            """
import json, sys

for raw in sys.stdin:
    line = raw.strip()
    if not line:
        continue
    msg = json.loads(line)
    mid = msg.get("id")
    method = msg.get("method")
    params = msg.get("params") or {}
    if method == "initialize":
        resp = {
            "jsonrpc": "2.0",
            "id": mid,
            "result": {
                "protocolVersion": 1,
                "agentInfo": {"name": "Fake ACP Agent", "version": "2.3.4"},
                "agentCapabilities": {
                    "loadSession": True,
                    "promptCapabilities": {"image": True, "embeddedContext": True},
                    "mcpCapabilities": {"http": True},
                },
                "authMethods": [],
            },
        }
        print(json.dumps(resp), flush=True)
    elif method == "session/new":
        cwd = params.get("cwd", "")
        resp = {
            "jsonrpc": "2.0",
            "id": mid,
            "result": {"sessionId": f"sess:{cwd}"},
        }
        print(json.dumps(resp), flush=True)
    elif method == "session/prompt":
        sid = params.get("sessionId", "")
        prompt_items = params.get("prompt") or []
        prompt_text = prompt_items[0].get("text", "") if prompt_items else ""
        # Emit a permission request to verify client handles bidirectional RPC without deadlock
        perm_req = {
            "jsonrpc": "2.0",
            "id": 99,
            "method": "session/request_permission",
            "params": {
                "sessionId": sid,
                "options": [{"optionId": "allow-once", "kind": "allow_once"}],
            },
        }
        print(json.dumps(perm_req), flush=True)
        perm_reply = json.loads(sys.stdin.readline())
        outcome = perm_reply.get("result", {}).get("outcome", {}).get("optionId", "none")

        # Stream two ACP session/update notifications
        for chunk in (f"ACP_ACK:{prompt_text}|", f"PERM:{outcome}"):
            notif = {
                "jsonrpc": "2.0",
                "method": "session/update",
                "params": {
                    "sessionId": sid,
                    "update": {
                        "sessionUpdate": "agent_message_chunk",
                        "content": {"type": "text", "text": chunk},
                    },
                },
            }
            print(json.dumps(notif), flush=True)
        resp = {
            "jsonrpc": "2.0",
            "id": mid,
            "result": {"stopReason": "end_turn"},
        }
        print(json.dumps(resp), flush=True)
""",
        )

        # Official ACP Registry schema (zero custom fields)
        plat_key = acp_client.current_acp_platform_keys()[0]
        registry_path = os.path.join(self.state_dir, "acp_registry.json")
        with open(registry_path, "w", encoding="utf-8") as f:
            json.dump(
                {
                    "version": "1.0.0",
                    "agents": [
                        {
                            "id": "fake-acp",
                            "name": "Fake ACP Registry Entry",
                            "version": "2.0.0",
                            "description": "Fake ACP agent for protocol verification",
                            "distribution": {
                                "binary": {
                                    plat_key: {"cmd": fake_acp, "args": ["--acp"]},
                                }
                            },
                        },
                        {
                            "id": "missing-acp",
                            "name": "Missing ACP Agent",
                            "version": "1.0.0",
                            "description": "Not installed on host",
                            "distribution": {
                                "binary": {
                                    plat_key: {"cmd": "./definitely-not-installed-acp-bin"},
                                }
                            },
                        },
                    ],
                },
                f,
            )

        store = hs.StateStore(self.state_dir)
        mgr = hs.AgentDiscoveryManager(
            store,
            acp_registry_path=registry_path,
            non_acp_adapters={},
            search_dirs=(self.bin_dir,),
            retry_backoff=(0.01,),
            sleep_fn=lambda _: None,
        )
        probes = mgr.probe_all()
        self.assertEqual(probes["fake-acp"]["protocol"], "acp")
        self.assertTrue(probes["fake-acp"]["installed"])
        self.assertTrue(probes["fake-acp"]["available"])
        self.assertEqual(probes["fake-acp"]["probe_status"], hs.PROBE_STATUS_AVAILABLE)
        self.assertEqual(probes["fake-acp"]["version"], "2.3.4")
        self.assertEqual(probes["fake-acp"]["display_name"], "Fake ACP Agent")
        self.assertEqual(probes["fake-acp"]["acp"]["protocolVersion"], 1)
        self.assertIn("loadSession", probes["fake-acp"]["capabilities"])

        self.assertEqual(probes["missing-acp"]["probe_status"], hs.PROBE_STATUS_NOT_INSTALLED)
        self.assertFalse(probes["missing-acp"]["installed"])

        # End-to-end HandServer dispatch via ACP session/prompt
        server, tcp, port = self._start_server(mgr)
        try:
            server.state.save_json("auth.json", {"fake-acp": [self.work]})
            client = Client("127.0.0.1", port, "test-hand-acp")
            hello = client.hello()
            by_id = {a["agent_id"]: a for a in hello["agents"]}
            self.assertIn("fake-acp", by_id)
            self.assertNotIn("missing-acp", by_id)
            self.assertEqual(by_id["fake-acp"]["protocol"], "acp")
            self.assertEqual(by_id["fake-acp"]["source"], "acp-registry")

            clients = server.state.load_json("paired_clients.json", {})
            clients[client.device_id]["status"] = "APPROVED"
            server.state.save_json("paired_clients.json", clients)

            events = client.tool_call(
                "task-acp-1",
                "fake-acp",
                self.work,
                "run",
                {"argv": json.dumps(["agent", "fake-acp", "hello-acp-world"]), "timeout": "30"},
            )
            progress_msgs = [e["args"]["message"] for e in events if e["type"] == "cross_device_progress"]
            self.assertTrue(any("ACP_ACK:hello-acp-world" in m for m in progress_msgs))
            self.assertEqual(events[-1]["type"], "cross_device_result")
            self.assertIn("ACP_ACK:hello-acp-world|PERM:allow-once", events[-1]["args"]["output"])
        finally:
            tcp.shutdown()
            tcp.server_close()

    def test_acp_transient_failure_and_version_change_anti_false_negative(self):
        import acp_client

        mode_file = os.path.join(self.tmp.name, "acp_mode.txt")
        with open(mode_file, "w", encoding="utf-8") as f:
            f.write("ok:1.0.0")

        flaky_acp = self._write_script(
            "flaky-acp-server",
            f"""
import json, pathlib, sys
mode = pathlib.Path({mode_file!r}).read_text().strip()
if mode == "fail":
    print("temporary connection error", file=sys.stderr)
    sys.exit(1)
ver = mode.split(":", 1)[1]
line = sys.stdin.readline()
msg = json.loads(line)
print(json.dumps({{
    "jsonrpc": "2.0",
    "id": msg["id"],
    "result": {{
        "protocolVersion": 1,
        "agentInfo": {{"name": "Flaky ACP", "version": ver}},
        "agentCapabilities": {{}},
    }},
}}), flush=True)
""",
        )
        plat_key = acp_client.current_acp_platform_keys()[0]
        reg = {
            "version": "1.0.0",
            "agents": [
                {
                    "id": "flaky-acp",
                    "name": "Flaky ACP",
                    "version": "1.0.0",
                    "distribution": {"binary": {plat_key: {"cmd": flaky_acp}}},
                }
            ],
        }
        store = hs.StateStore(self.state_dir)
        mgr = hs.AgentDiscoveryManager(
            store,
            acp_registry=reg,
            non_acp_adapters={},
            max_retries=2,
            transient_failure_threshold=3,
            retry_backoff=(0.01,),
            sleep_fn=lambda _: None,
        )
        r1 = mgr.probe_acp_agent("flaky-acp")
        self.assertTrue(r1["available"])
        self.assertEqual(r1["version"], "1.0.0")

        # Transient failure once -> still available (anti-false-negative)
        with open(mode_file, "w", encoding="utf-8") as f:
            f.write("fail")
        r2 = mgr.probe_acp_agent("flaky-acp")
        self.assertEqual(r2["probe_status"], hs.PROBE_STATUS_TRANSIENT_FAILURE)
        self.assertTrue(r2["available"])

        # Version change -> available + version_changed
        with open(mode_file, "w", encoding="utf-8") as f:
            f.write("ok:1.1.0")
        r3 = mgr.probe_acp_agent("flaky-acp")
        self.assertTrue(r3["available"])
        self.assertEqual(r3["probe_status"], hs.PROBE_STATUS_VERSION_CHANGED)
        self.assertEqual(r3["previous_version"], "1.0.0")
        self.assertEqual(r3["version"], "1.1.0")

    def test_non_acp_fake_cli_adapter_registration_and_unified_model(self):
        import acp_client

        # 1. Fake ACP agent (primary route)
        fake_acp = self._write_script(
            "primary-acp-bin",
            """
import json, sys
msg = json.loads(sys.stdin.readline())
print(json.dumps({
    "jsonrpc": "2.0",
    "id": msg["id"],
    "result": {
        "protocolVersion": 1,
        "agentInfo": {"name": "Primary ACP", "version": "3.0.0"},
        "agentCapabilities": {"loadSession": True},
    },
}), flush=True)
""",
        )
        # 2. Fake non-ACP CLI (fallback adapter route: config only has launch command + probe)
        fake_legacy = self._write_script(
            "legacy-non-acp-cli",
            """
import sys
if sys.argv[1:] == ["--version"]:
    print("legacy-cli 0.9.5")
    sys.exit(0)
print("LEGACY_OK:" + " ".join(sys.argv[1:]))
""",
        )

        plat_key = acp_client.current_acp_platform_keys()[0]
        registry_path = os.path.join(self.state_dir, "acp_registry.json")
        with open(registry_path, "w", encoding="utf-8") as f:
            json.dump(
                {
                    "version": "1.0.0",
                    "agents": [
                        {
                            "id": "primary-acp",
                            "name": "Primary ACP",
                            "version": "3.0.0",
                            "distribution": {"binary": {plat_key: {"cmd": fake_acp}}},
                        }
                    ],
                },
                f,
            )

        # Fallback adapter config table: only launch command & probe method
        adapters_path = os.path.join(self.state_dir, "non_acp_adapters.json")
        with open(adapters_path, "w", encoding="utf-8") as f:
            json.dump(
                {
                    "legacy-cli": {
                        "display_name": "Legacy Non-ACP CLI",
                        "command": [fake_legacy, "--prompt", "{prompt}"],
                        "probe": {"args": ["--version"]},
                    }
                },
                f,
            )

        store = hs.StateStore(self.state_dir)
        mgr = hs.AgentDiscoveryManager(
            store,
            acp_registry_path=registry_path,
            search_dirs=(self.bin_dir,),
            retry_backoff=(0.01,),
            sleep_fn=lambda _: None,
        )
        probes = mgr.probe_all()
        self.assertIn("primary-acp", probes)
        self.assertIn("legacy-cli", probes)

        # Both share the exact same unified registration & status model fields
        unified_keys = {
            "agent_id", "display_name", "kind", "protocol", "capabilities",
            "binary", "installed", "available", "version", "probe_status",
            "probe_reason", "probed_at",
        }
        self.assertTrue(unified_keys.issubset(probes["primary-acp"].keys()))
        self.assertTrue(unified_keys.issubset(probes["legacy-cli"].keys()))
        self.assertEqual(probes["primary-acp"]["protocol"], "acp")
        self.assertEqual(probes["legacy-cli"]["protocol"], "adapter")
        self.assertTrue(probes["legacy-cli"]["available"])
        self.assertEqual(probes["legacy-cli"]["version"], "0.9.5")

        server, tcp, port = self._start_server(mgr)
        try:
            server.state.save_json("auth.json", {"legacy-cli": [self.work]})
            client = Client("127.0.0.1", port, "test-hand-acp")
            hello = client.hello()
            by_id = {a["agent_id"]: a for a in hello["agents"]}
            self.assertEqual(by_id["primary-acp"]["source"], "acp-registry")
            self.assertEqual(by_id["legacy-cli"]["source"], "non-acp-adapter")
            self.assertEqual(by_id["legacy-cli"]["protocol"], "adapter")

            clients = server.state.load_json("paired_clients.json", {})
            clients[client.device_id]["status"] = "APPROVED"
            server.state.save_json("paired_clients.json", clients)

            events = client.tool_call(
                "task-legacy-1",
                "legacy-cli",
                self.work,
                "run",
                {"argv": json.dumps(["agent", "legacy-cli", "hello-legacy"]), "timeout": "30"},
            )
            self.assertEqual(events[-1]["type"], "cross_device_result")
            self.assertIn("LEGACY_OK:--prompt hello-legacy", events[-1]["args"]["output"])
        finally:
            tcp.shutdown()
            tcp.server_close()

    def test_dual_fake_clis_different_version_formats_and_path_only_custom_provider(self):
        # 1. Fake CLI #1: prefixed banner with semver + prerelease tag
        fake_alpha = self._write_script(
            "alpha-coder",
            """
import sys
if sys.argv[1:] == ["-V"]:
    print("AlphaCoder CLI v3.14.1-beta.2 (build 20261208)")
    sys.exit(0)
print("ALPHA_OUT:" + " ".join(sys.argv[1:]))
""",
        )
        # 2. Fake CLI #2: pure path-only custom provider with multi-line version output
        fake_omega = self._write_script(
            "omega-helper",
            """
import sys
if sys.argv[1:] == ["--version"]:
    print("Omega Helper Tool\\nrelease 2026.12.8")
    sys.exit(0)
print("OMEGA_OUT:" + " ".join(sys.argv[1:]))
""",
        )

        # Register via non_acp_adapters.json:
        # - alpha-coder uses minimal dict (command + custom probe flag)
        # - omega-custom uses path-only string (user fills ONLY the command path)
        adapters_path = os.path.join(self.state_dir, "non_acp_adapters.json")
        with open(adapters_path, "w", encoding="utf-8") as f:
            json.dump(
                {
                    "alpha-coder": {
                        "display_name": "Alpha Coder",
                        "command": [fake_alpha, "run", "{prompt}"],
                        "probe": {"args": ["-V"]},
                    },
                    "omega-custom": fake_omega,
                },
                f,
            )

        store = hs.StateStore(self.state_dir)
        mgr = hs.AgentDiscoveryManager(
            store,
            acp_registry={"version": "1.0.0", "agents": []},
            search_dirs=(self.bin_dir,),
            retry_backoff=(0.01,),
            sleep_fn=lambda _: None,
        )
        probes = mgr.probe_all()
        self.assertIn("alpha-coder", probes)
        self.assertIn("omega-custom", probes)

        self.assertTrue(probes["alpha-coder"]["available"])
        self.assertEqual(probes["alpha-coder"]["protocol"], "adapter")
        self.assertEqual(probes["alpha-coder"]["probe_status"], hs.PROBE_STATUS_AVAILABLE)
        self.assertEqual(probes["alpha-coder"]["version"], "3.14.1-beta.2")

        self.assertTrue(probes["omega-custom"]["available"])
        self.assertEqual(probes["omega-custom"]["protocol"], "adapter")
        self.assertEqual(probes["omega-custom"]["probe_status"], hs.PROBE_STATUS_AVAILABLE)
        self.assertEqual(probes["omega-custom"]["version"], "2026.12.8")

        server, tcp, port = self._start_server(mgr)
        try:
            server.state.save_json("auth.json", {"omega-custom": [self.work]})
            client = Client("127.0.0.1", port, "test-hand-acp")
            hello = client.hello()
            by_id = {a["agent_id"]: a for a in hello["agents"]}
            self.assertIn("alpha-coder", by_id)
            self.assertIn("omega-custom", by_id)

            clients = server.state.load_json("paired_clients.json", {})
            clients[client.device_id]["status"] = "APPROVED"
            server.state.save_json("paired_clients.json", clients)

            events = client.tool_call(
                "task-omega-1",
                "omega-custom",
                self.work,
                "run",
                {"argv": json.dumps(["agent", "omega-custom", "ping-custom"]), "timeout": "30"},
            )
            self.assertEqual(events[-1]["type"], "cross_device_result")
            self.assertIn("OMEGA_OUT:ping-custom", events[-1]["args"]["output"])
        finally:
            tcp.shutdown()
            tcp.server_close()

    def test_real_agy_acp_initialize_handshake_if_installed(self):
        agy_bin = hs.resolve_cli_binary(["agy"])
        if not agy_bin:
            self.skipTest("agy CLI not installed on this host")
        store = hs.StateStore(self.state_dir)
        mgr = hs.AgentDiscoveryManager(
            store,
            acp_registry=hs.DEFAULT_ACP_REGISTRY,
            non_acp_adapters={},
            probe_timeout=15.0,
            max_retries=2,
            retry_backoff=(0.2,),
        )
        rec = mgr.probe_acp_agent("antigravity-acp")
        self.assertEqual(rec["protocol"], "acp")
        self.assertTrue(rec["installed"])
        self.assertTrue(rec["available"], f"real agy ACP handshake failed: {rec}")
        self.assertEqual(rec["probe_status"], hs.PROBE_STATUS_AVAILABLE)
        self.assertEqual(rec["acp"]["protocolVersion"], 1)
        self.assertTrue(rec["version"])

    def test_default_search_dirs_include_opencode_official_install_dir(self):
        dirs = hs._default_search_dirs({"HOME": "/home/hand-user", "PATH": "/usr/bin"})
        self.assertIn(os.path.join("/home/hand-user", ".opencode", "bin"), dirs)

    def test_default_search_dirs_include_system_bin_without_path(self):
        # Watchdog/Termux launches may carry a minimal PATH; a CLI in
        # /usr/bin (e.g. opencode) must still be discovered.
        dirs = hs._default_search_dirs({"HOME": "/home/hand-user", "PATH": ""})
        self.assertIn("/usr/bin", dirs)
        self.assertIn("/bin", dirs)

    def test_real_opencode_acp_initialize_handshake_if_installed(self):
        if not hs.resolve_cli_binary(["opencode"]):
            self.skipTest("opencode CLI not installed on this host")
        store = hs.StateStore(self.state_dir)
        mgr = hs.AgentDiscoveryManager(store, acp_registry=hs.DEFAULT_ACP_REGISTRY, non_acp_adapters={}, probe_timeout=20.0, max_retries=2, retry_backoff=(0.3,))
        rec = mgr.probe_acp_agent("opencode")
        self.assertEqual(rec["protocol"], "acp")
        self.assertTrue(rec["installed"])
        self.assertTrue(rec["available"], f"real opencode ACP initialize failed: {rec}")
        self.assertEqual(rec["probe_status"], hs.PROBE_STATUS_AVAILABLE)
        self.assertEqual(rec["acp"]["protocolVersion"], 1)
        self.assertTrue(rec["version"])
        self.assertEqual(rec["launch_argv"][-1], "acp")

    def test_real_opencode_acp_session_prompt_if_opted_in(self):
        if os.environ.get("WHEREVERCODE_TEST_REAL_ACP_PROMPT") != "1":
            self.skipTest("set WHEREVERCODE_TEST_REAL_ACP_PROMPT=1")
        if not hs.resolve_cli_binary(["opencode"]):
            self.skipTest("opencode CLI not installed on this host")
        import acp_client
        argv, extra_env = acp_client.resolve_acp_launch_spec(next(e for e in acp_client.load_acp_registry_entries() if e.get("id") == "opencode"))
        self.assertTrue(argv)
        client = acp_client.AcpClient(argv, cwd=self.work, env={**os.environ, **extra_env})
        try:
            init = client.initialize(timeout=20.0)
            self.assertEqual(init.get("protocolVersion"), 1)
            sess = client.session_new(cwd=self.work, timeout=20.0)
            session_id = sess.get("sessionId")
            self.assertTrue(session_id)
            res = client.session_prompt(session_id, "Reply with exactly the word: pong", timeout=120.0)
            self.assertEqual(res.get("stopReason"), "end_turn")
            self.assertIn("pong", res.get("output", "").lower())
        finally:
            client.close()


class HandPairingQrAndDiscoveryTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.state_dir = os.path.join(self.tmp.name, "state")
        self.hand = hs.HandServer(self.state_dir, "dev-mac-1", "Mac Studio", port=18743)

    def tearDown(self):
        self.tmp.cleanup()

    def test_build_hand_pairing_link_and_validation(self):
        fp = self.hand.fingerprint()
        link = hs.build_hand_pairing_link(
            host="192.168.1.50",
            port=18743,
            fingerprint=fp,
            code="123456",
            display_name="Mac Studio",
            device_id="dev-mac-1",
            public_host="203.0.113.9",
        )
        self.assertTrue(link.startswith("wherevercode://pair-hand?"))
        import urllib.parse
        parsed = urllib.parse.urlparse(link)
        qs = dict(urllib.parse.parse_qsl(parsed.query))
        self.assertEqual(qs["h"], "192.168.1.50")
        self.assertEqual(qs["p"], "18743")
        self.assertEqual(qs["fp"], fp)
        self.assertEqual(qs["c"], "123456")
        self.assertEqual(qs["n"], "Mac Studio")
        self.assertEqual(qs["d"], "dev-mac-1")
        self.assertEqual(qs["ph"], "203.0.113.9")

        with self.assertRaises(ValueError):
            hs.build_hand_pairing_link("", 18743, fp, "123456")
        with self.assertRaises(ValueError):
            hs.build_hand_pairing_link("192.168.1.50", 0, fp, "123456")
        with self.assertRaises(ValueError):
            hs.build_hand_pairing_link("192.168.1.50", 18743, "badfp", "123456")
        with self.assertRaises(ValueError):
            hs.build_hand_pairing_link("192.168.1.50", 18743, fp, "12345")
        # Default port and no optional fields still produce a valid link
        minimal = hs.build_hand_pairing_link("192.168.1.50", 18743, fp, "000001")
        self.assertIn("h=192.168.1.50", minimal)
        self.assertIn("c=000001", minimal)

    def test_qr_matrix_and_terminal_render(self):
        info = self.hand.pairing_link(host="192.168.1.50")
        link = info["pairing_link"]
        mat = hs.encode_qr_matrix(link)
        size = len(mat)
        self.assertGreaterEqual(size, 21)
        self.assertEqual((size - 17) % 4, 0)
        self.assertTrue(all(len(row) == size for row in mat))
        # Top-left 7x7 finder border & 3x3 center
        self.assertTrue(mat[0][0])
        self.assertTrue(mat[0][6])
        self.assertTrue(mat[6][0])
        self.assertFalse(mat[1][1])
        self.assertTrue(mat[3][3])
        # Dark module at (size - 8, 8)
        self.assertTrue(mat[size - 8][8])

        rendered = hs.render_qr_terminal(link)
        lines = rendered.splitlines()
        self.assertGreater(len(lines), 10)
        self.assertEqual(len(set(len(line) for line in lines)), 1)

    def test_udp_lan_discovery_responder(self):
        responder = hs.HandDiscoveryResponder(
            device_id=self.hand.device_id,
            display_name=self.hand.display_name,
            hand_port=18743,
            fingerprint=self.hand.fingerprint(),
            host="127.0.0.1",
            port=0,
        )
        responder.start()
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.settimeout(2.0)
            try:
                sock.sendto(hs.HAND_DISCOVERY_PROBE, ("127.0.0.1", responder.port))
                raw, _ = sock.recvfrom(4096)
                ann = json.loads(raw.decode("utf-8"))
                self.assertEqual(ann["type"], "wherevercode-hand")
                self.assertEqual(ann["version"], 1)
                self.assertEqual(ann["device_id"], "dev-mac-1")
                self.assertEqual(ann["display_name"], "Mac Studio")
                self.assertEqual(ann["host"], "127.0.0.1")
                self.assertEqual(ann["port"], 18743)
                self.assertEqual(ann["fingerprint"], self.hand.fingerprint())
                self.assertEqual(ann["capabilities"], ["hand"])

                # Non-probe packet is ignored
                sock.settimeout(0.4)
                sock.sendto(b"WHEREVERCODE-DISCOVER/1", ("127.0.0.1", responder.port))
                with self.assertRaises(socket.timeout):
                    sock.recvfrom(4096)
            finally:
                sock.close()
        finally:
            responder.stop()
            responder.stop()  # idempotent

    def test_zero_friction_pair_confirm_end_to_end(self):
        tcp = hs.ThreadedHandServer(("127.0.0.1", 0), hs.HandConnectionHandler, self.hand)
        port = tcp.server_address[1]
        t = threading.Thread(target=tcp.serve_forever, daemon=True)
        t.start()
        try:
            self.hand.port = port
            pair_info = self.hand.pairing_link(host="127.0.0.1", rotate=True)
            code = pair_info["code"]

            client_priv = X25519PrivateKey.generate()
            client_pub = client_priv.public_key().public_bytes_raw()
            client_priv_raw = client_priv.private_bytes_raw()
            client_id = "phone-qr-1"

            def _do_pair_attempt(try_code: str):
                with socket.create_connection(("127.0.0.1", port), timeout=5) as s:
                    hello_req = {
                        "type": "wherevercode_hello",
                        "version": 1,
                        "device_id": client_id,
                        "public_key_b64": hs.b64e(client_pub),
                    }
                    hs.write_frame(s, json.dumps(hello_req).encode("utf-8"))
                    hello_reply = json.loads(hs.read_frame(s, timeout=5).decode("utf-8"))
                    server_pub = hs.b64d(hello_reply["public_key_b64"])
                    session_key = hs.derive_session_key(client_priv_raw, client_pub, server_pub)
                    confirm = {
                        "type": "cross_device_pair_confirm",
                        "version": 1,
                        "code": try_code,
                    }
                    hs.write_frame(s, hs.seal(session_key, json.dumps(confirm).encode("utf-8")))
                    reply_sealed = hs.read_frame(s, timeout=5)
                    reply = json.loads(hs.open_sealed(session_key, reply_sealed).decode("utf-8"))
                    return hello_reply, reply

            # Wrong code rejected
            hello1, reply1 = _do_pair_attempt("000000" if code != "000000" else "999999")
            self.assertEqual(hello1["client_status"], "PENDING")
            self.assertEqual(reply1["type"], "cross_device_error")
            self.assertEqual(reply1["args"]["code"], hs.ERR_PAIR_CODE_WRONG)

            # Correct code approves immediately
            hello2, reply2 = _do_pair_attempt(code)
            self.assertEqual(hello2["client_status"], "PENDING")
            self.assertEqual(reply2["type"], "cross_device_pair_approved")
            self.assertEqual(self.hand.client_status(client_id), "APPROVED")

            # Second device cannot reuse consumed one-time code
            other_priv = X25519PrivateKey.generate()
            other_pub = other_priv.public_key().public_bytes_raw()
            other_priv_raw = other_priv.private_bytes_raw()
            with socket.create_connection(("127.0.0.1", port), timeout=5) as s:
                hs.write_frame(
                    s,
                    json.dumps({
                        "type": "wherevercode_hello",
                        "version": 1,
                        "device_id": "phone-qr-2",
                        "public_key_b64": hs.b64e(other_pub),
                    }).encode("utf-8"),
                )
                h_rep = json.loads(hs.read_frame(s, timeout=5).decode("utf-8"))
                sk = hs.derive_session_key(other_priv_raw, other_pub, hs.b64d(h_rep["public_key_b64"]))
                hs.write_frame(s, hs.seal(sk, json.dumps({
                    "type": "cross_device_pair_confirm",
                    "version": 1,
                    "code": code,
                }).encode("utf-8")))
                rep = json.loads(hs.open_sealed(sk, hs.read_frame(s, timeout=5)).decode("utf-8"))
                self.assertEqual(rep["type"], "cross_device_error")
                self.assertEqual(rep["args"]["code"], hs.ERR_PAIR_CODE_CONSUMED)
        finally:
            tcp.shutdown()
            tcp.server_close()

class HandLegacyMigrationTest(unittest.TestCase):
    """New/legacy service coexistence: upgrade, uninstall, watchdog, sums."""

    def setUp(self):
        self.repo = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
        self.install_dir = os.path.join(
            self.repo, "android", "app", "src", "main", "assets", "install")
        self.tmp = tempfile.TemporaryDirectory()
        self.home = os.path.join(self.tmp.name, "home")
        self.bindir = os.path.join(self.tmp.name, "bin")
        self.state = os.path.join(self.tmp.name, "state")
        for d in (self.home, self.bindir, self.state):
            os.makedirs(d)
        with open(os.path.join(self.state, ".wherevercode-hand-state"), "w") as f:
            f.write("WhereverCode Hand state v1\n")
        self.log = os.path.join(self.tmp.name, "calls.log")

    def tearDown(self):
        self.tmp.cleanup()

    def _fake(self, name, body):
        path = os.path.join(self.bindir, name)
        with open(path, "w") as f:
            f.write("#!/bin/sh\n" + body)
        os.chmod(path, 0o755)

    def _run_uninstall(self):
        import subprocess
        env = dict(os.environ, HOME=self.home,
                   PATH=self.bindir + os.pathsep + os.environ["PATH"])
        env.pop("XDG_CONFIG_HOME", None)
        env.pop("XDG_DATA_HOME", None)
        return subprocess.run(
            ["sh", os.path.join(self.install_dir, "uninstall-hand.sh"),
             "--state-dir", self.state],
            capture_output=True, text=True, env=env, timeout=60)

    def test_uninstall_linux_new_and_legacy_units_coexist(self):
        unit_dir = os.path.join(self.home, ".config", "systemd", "user")
        os.makedirs(unit_dir)
        units = ["wherevercode-hand.service",
                 "wherevercode-v5-hand.service", "v5-hand.service"]
        for unit in units:
            with open(os.path.join(unit_dir, unit), "w") as f:
                f.write("[Service]\nExecStart=/bin/true\n")
        self._fake("systemctl",
                   'echo "systemctl $*" >> "%s"\n'
                   'case "$*" in *is-active*) exit 1;; *) exit 0;; esac\n'
                   % self.log)
        result = self._run_uninstall()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        for unit in units:
            self.assertFalse(os.path.exists(os.path.join(unit_dir, unit)), unit)
        calls = pathlib.Path(self.log).read_text()
        for unit in units:
            self.assertIn("disable --now " + unit, calls)
        self.assertIn("daemon-reload", calls)

    def test_uninstall_macos_new_and_legacy_plists_coexist(self):
        agents = os.path.join(self.home, "Library", "LaunchAgents")
        os.makedirs(agents)
        labels = ["com.wherevercode.hand", "com.wherevercode.v5-hand"]
        for label in labels:
            with open(os.path.join(agents, label + ".plist"), "w") as f:
                f.write(label + "\n")
        self._fake("uname", "echo Darwin\n")
        self._fake("launchctl",
                   'echo "launchctl $*" >> "%s"\n'
                   'case "$1" in print) exit 1;; *) exit 0;; esac\n' % self.log)
        self._fake("plutil",
                   'for last; do :; done\n'
                   'case "$*" in *Label*) cat "$last";; '
                   '*) echo /nonexistent/hand_server.py;; esac\n')
        result = self._run_uninstall()
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        for label in labels:
            self.assertFalse(
                os.path.exists(os.path.join(agents, label + ".plist")), label)
        calls = pathlib.Path(self.log).read_text()
        for label in labels:
            self.assertIn("bootout gui/", calls)
            self.assertIn(label, calls)

    def test_install_retires_legacy_units_and_enables_new(self):
        script = pathlib.Path(self.install_dir, "install-hand.sh").read_text()
        for needle in ("disable --now \"$legacy_unit\"",
                       "rm -f \"$LEGACY_UNIT_DIR/$legacy_unit\"",
                       "systemctl --user daemon-reload",
                       "enable --now wherevercode-hand.service",
                       "is-active --quiet wherevercode-hand.service",
                       "rm -f \"$HOME/Library/LaunchAgents/"
                       "com.wherevercode.v5-hand.plist\""):
            self.assertIn(needle, script)

    def _run_watchdog(self, present, restart_fail=(), restart_cmd="false",
                      launchd_present=(), launchd_dead=()):
        """Run the generated watchdog against a fake systemctl.

        present: set of (scope, unit) that verifiably exist; scope is
        "--user" or "" (system). restart_fail: units whose restart fails.
        list-unit-files exits 0 even for absent units (real systemd
        behaviour) but prints nothing for them.
        """
        import subprocess
        present_file = os.path.join(self.tmp.name, "present.txt")
        with open(present_file, "w") as f:
            for scope, unit in sorted(present):
                f.write("%s %s\n" % (scope or "system", unit))
        fail_file = os.path.join(self.tmp.name, "restart-fail.txt")
        with open(fail_file, "w") as f:
            for unit in restart_fail:
                f.write(unit + "\n")
        self._fake("systemctl", """echo "systemctl $*" >> "%s"
scope=system; [ "$1" = "--user" ] && { scope=--user; shift; }
cmd=$1; unit=$2
case "$cmd" in
  cat) grep -qx -e "$scope $unit" "%s" ;;
  list-unit-files) grep -qx -e "$scope $unit" "%s" && echo "$unit enabled"; exit 0 ;;
  restart) grep -qx "$unit" "%s" && exit 1; exit 0 ;;
  is-active) exit 0 ;;
  *) exit 0 ;;
esac
""" % (self.log, present_file, present_file, fail_file))
        launchd_present_file = os.path.join(self.tmp.name, "launchd-present.txt")
        with open(launchd_present_file, "w") as f:
            for label in launchd_present:
                f.write(label + "\n")
        launchd_dead_file = os.path.join(self.tmp.name, "launchd-dead.txt")
        with open(launchd_dead_file, "w") as f:
            for label in launchd_dead:
                f.write(label + "\n")
        # kickstart exits 0 for present labels even when the service then
        # dies immediately (launchd_dead): print reports no pid for those.
        # Alive labels report a real long-lived process as pid.
        launchd_pid_file = os.path.join(self.tmp.name, "launchd.pid")
        self._fake("launchctl", """echo "launchctl $*" >> "%s"
case "$1" in
  print)
    label=${2##*/}
    grep -qx "$label" "%s" || exit 1
    if grep -qx "$label" "%s"; then
      echo "state = not running"
      echo "last exit code = 1"
    else
      echo "state = running"
      [ -f "%s" ] || { sleep 30 & echo $! > "%s"; }
      echo "pid = $(cat "%s")"
    fi
    exit 0 ;;
  kickstart)
    label=${3##*/}
    grep -qx "$label" "%s" ;;
  *) exit 1 ;;
esac
""" % (self.log, launchd_present_file, launchd_dead_file,
       launchd_pid_file, launchd_pid_file, launchd_pid_file,
       launchd_present_file))
        hand = hs.HandServer(self.state, "wd-test", "WD", port=1)
        backup = os.path.join(self.tmp.name, "backup.py")
        live = os.path.join(self.tmp.name, "live.py")
        pathlib.Path(backup).write_text("# backup\n")
        pathlib.Path(live).write_text("# live\n")
        script = hand._update_watchdog_script(backup, "9.9.9")
        watchdog = os.path.join(self.state, "update-watchdog.sh")
        pathlib.Path(watchdog).write_text(script)
        env = dict(os.environ, HOME=self.home,
                   PATH=self.bindir + os.pathsep + os.environ["PATH"],
                   WHEREVERCODE_WATCHDOG_LIVE=live,
                   WHEREVERCODE_WATCHDOG_RESTART=restart_cmd,
                   WHEREVERCODE_WATCHDOG_INITIAL_SLEEP="0",
                   WHEREVERCODE_WATCHDOG_POLL_SLEEP="0",
                   WHEREVERCODE_WATCHDOG_NOHUP_CHECK_SLEEP="1",
                   WHEREVERCODE_WATCHDOG_LAUNCHD_CHECK_SLEEP="0")
        result = subprocess.run(["sh", watchdog], capture_output=True,
                                text=True, env=env, timeout=60)
        calls = pathlib.Path(self.log).read_text() if os.path.exists(self.log) else ""
        return result, calls, watchdog

    def test_watchdog_new_and_legacy_coexist_restarts_new_first(self):
        present = {("--user", "wherevercode-hand.service"),
                   ("--user", "wherevercode-v5-hand.service"),
                   ("", "v5-hand.service")}
        result, calls, watchdog = self._run_watchdog(present)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("systemctl --user restart wherevercode-hand.service", calls)
        self.assertNotIn("restart wherevercode-v5-hand.service", calls)
        self.assertNotIn("systemctl restart v5-hand.service", calls)
        self.assertFalse(os.path.exists(watchdog))

    def test_watchdog_new_restart_fails_falls_back_to_legacy(self):
        present = {("--user", "wherevercode-hand.service"),
                   ("--user", "wherevercode-v5-hand.service")}
        result, calls, watchdog = self._run_watchdog(
            present, restart_fail=("wherevercode-hand.service",))
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("systemctl --user restart wherevercode-hand.service", calls)
        self.assertIn("systemctl --user restart wherevercode-v5-hand.service", calls)
        self.assertFalse(os.path.exists(watchdog))

    def test_watchdog_legacy_only_when_new_absent(self):
        # list-unit-files exits 0 for the absent new unit too; existence
        # must not be inferred from that exit code.
        present = {("", "v5-hand.service")}
        result, calls, watchdog = self._run_watchdog(present)
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertNotIn("restart wherevercode-hand.service", calls)
        self.assertIn("systemctl restart v5-hand.service", calls)
        self.assertFalse(os.path.exists(watchdog))

    def test_watchdog_all_restarts_fail_keeps_watchdog(self):
        present = {("--user", "wherevercode-hand.service")}
        result, calls, watchdog = self._run_watchdog(
            present, restart_fail=("wherevercode-hand.service",),
            restart_cmd="false")
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertTrue(os.path.exists(watchdog))

    def test_watchdog_launchd_alive_new_first(self):
        result, calls, watchdog = self._run_watchdog(
            set(), launchd_present=("com.wherevercode.hand",
                                    "com.wherevercode.v5-hand"))
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("kickstart -k gui/", calls)
        self.assertIn("com.wherevercode.hand", calls)
        self.assertNotIn("kickstart -k gui/%s/com.wherevercode.v5-hand"
                         % os.getuid(), calls)
        self.assertFalse(os.path.exists(watchdog))

    def test_watchdog_launchd_kickstart_ok_but_dead_falls_back(self):
        # Regression: kickstart returns 0 but the new service crashes at
        # once (no pid in launchctl print). The watchdog must not delete
        # itself; it must try the legacy candidate next.
        result, calls, watchdog = self._run_watchdog(
            set(), launchd_present=("com.wherevercode.hand",
                                    "com.wherevercode.v5-hand"),
            launchd_dead=("com.wherevercode.hand",))
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)
        self.assertIn("com.wherevercode.v5-hand", calls)
        self.assertFalse(os.path.exists(watchdog))

    def test_watchdog_launchd_kickstart_ok_but_dead_keeps_watchdog(self):
        # Only candidate kickstarts fine but never stays alive and no
        # other restart path works: watchdog is kept, exit 1.
        result, calls, watchdog = self._run_watchdog(
            set(), restart_cmd="false",
            launchd_present=("com.wherevercode.hand",),
            launchd_dead=("com.wherevercode.hand",))
        self.assertEqual(result.returncode, 1, result.stdout + result.stderr)
        self.assertIn("kickstart", calls)
        self.assertTrue(os.path.exists(watchdog))

    def test_install_checksums_match_files(self):
        sums = {}
        with open(os.path.join(self.install_dir, "CHECKSUMS.sha256")) as f:
            for line in f:
                parts = line.split()
                if len(parts) == 2:
                    sums[parts[1]] = parts[0]
        for name in ("hand_server.py", "acp_client.py", "install-hand.sh",
                     "install-hand.ps1", "uninstall-hand.sh"):
            self.assertIn(name, sums)
            digest = hashlib.sha256(
                open(os.path.join(self.install_dir, name), "rb").read()
            ).hexdigest()
            self.assertEqual(digest, sums[name], name)
        # Both hand_server copies stay byte-identical after migration edits.
        bundled = open(os.path.join(self.install_dir, "hand_server.py"),
                       "rb").read()
        server = open(os.path.join(self.repo, "server", "hand_server.py"),
                      "rb").read()
        self.assertEqual(bundled, server)


class HandAcpConversationLifecycleTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.hand = hs.HandServer(self.tmp.name, "dev", "Dev")

    def tearDown(self):
        self.hand.close_acp_conversations()
        self.tmp.cleanup()

    def _entry(self, age=0):
        client = unittest.mock.Mock()
        proc = unittest.mock.Mock()
        proc.poll.return_value = None
        return (client, "sess", proc, time.time() - age)

    def test_independent_never_cached_same_cached(self):
        seen = []
        self.hand._do_run_acp_inner = lambda *a, cache_key=None, **kw: seen.append(cache_key)
        args = (None, b"", {}, 0, "t", "agent", "/tmp", "hi", [], {}, 5, "", "c", None)
        self.hand._do_run_acp(*args, conversation_id="x#1", conversation_continuity="independent")
        self.hand._do_run_acp(*args, conversation_id="x", conversation_continuity="same")
        self.assertEqual(seen, [None, ("agent", "/tmp", "x")])

    def _fake_acp_client(self, fail=False):
        proc = unittest.mock.Mock()
        proc.pid = 4242
        proc.poll.return_value = None
        client = unittest.mock.Mock()
        client.start.return_value = proc
        client.initialize.return_value = {}
        client.session_new.return_value = {"sessionId": "sess-1"}
        if fail:
            client.session_prompt.side_effect = hs.AcpError("boom")
        else:
            client.session_prompt.return_value = {"output": "ok"}
        return client, proc

    def _run_cached_turn(self, task_id, acp_options=None, folder="/tmp"):
        self.hand._send = unittest.mock.Mock()
        self.hand._error = unittest.mock.Mock()
        self.hand._do_run_acp_inner(
            None, b"", {}, 0, task_id, "agent", folder, "hi", ["fake"], {},
            5, "", "c", None, cache_key=("agent", folder, "x"),
            acp_options=acp_options)

    def test_same_conversation_second_turn_hits_cache(self):
        # 真实缓存命中：第一轮建会话入缓存，第二轮复用同一 session_id，
        # 不重新构造 client / session_new（四元组解包回归）。
        client, proc = self._fake_acp_client()
        with patch.object(hs, "AcpClient", return_value=client) as ctor:
            self._run_cached_turn("t1")
            self.assertIn(("agent", "/tmp", "x"), self.hand.acp_conversations)
            self._run_cached_turn("t2")
        ctor.assert_called_once()
        client.session_new.assert_called_once()
        self.assertEqual(
            [c.args[0] for c in client.session_prompt.call_args_list],
            ["sess-1", "sess-1"])
        client.close.assert_not_called()
        entry = self.hand.acp_conversations[("agent", "/tmp", "x")]
        self.assertIs(entry[0], client)
        self.assertEqual(entry[1], "sess-1")
        self.assertIs(entry[2], proc)
        self.hand._error.assert_not_called()

    def test_cached_turn_reapplies_policy_and_config(self):
        client, proc = self._fake_acp_client()
        with patch.object(hs, "AcpClient", return_value=client):
            self._run_cached_turn("t1", {"permission_policy": "deny"})
            self.assertEqual(client.permission_policy, "deny")
            self._run_cached_turn("t2", {
                "permission_policy": "auto", "mode_id": "plan",
                "model_id": "m2", "config_options": {"effort": "high"}})
        # Second (cached) turn re-applied policy and config, no new session.
        self.assertEqual(client.permission_policy, "auto")
        client.session_new.assert_called_once()
        client.session_set_mode.assert_called_once()
        self.assertEqual(client.session_set_mode.call_args.args[:2],
                         ("sess-1", "plan"))
        cfg_calls = [c.args for c in
                     client.session_set_config_option.call_args_list]
        self.assertIn(("sess-1", "model", "m2"), cfg_calls)
        self.assertIn(("sess-1", "effort", "high"), cfg_calls)
        self.hand._error.assert_not_called()

    def test_cached_lifecycle_ops_not_bypassed(self):
        client, proc = self._fake_acp_client()
        client.session_list.return_value = {"sessions": []}
        with patch.object(hs, "AcpClient", return_value=client):
            self._run_cached_turn("t1")
            self._run_cached_turn("t2", {"session_op": "list"})
            client.session_list.assert_called_once()
            # list did not prompt again and kept the cached session
            self.assertEqual(client.session_prompt.call_count, 1)
            self.assertIn(("agent", "/tmp", "x"), self.hand.acp_conversations)
            self._run_cached_turn("t3", {"session_op": "close",
                                         "session_id": "sess-1"})
        client.session_close.assert_called_once()
        self.assertEqual(client.session_prompt.call_count, 1)
        # closing the cached session evicts it and closes the client
        self.assertEqual(self.hand.acp_conversations, {})
        client.close.assert_called_once()
        self.hand._error.assert_not_called()

    def test_invalid_op_and_missing_session_id_error_explicitly(self):
        client, proc = self._fake_acp_client()
        with patch.object(hs, "AcpClient", return_value=client) as ctor:
            self._run_cached_turn("t1", {"session_op": "bogus"})
            self.hand._error.assert_called_once()
            self.assertIn("unsupported ACP session_op",
                          str(self.hand._error.call_args))
            self._run_cached_turn("t2", {"session_op": "close"})
            self.assertIn("requires session_id",
                          str(self.hand._error.call_args))
        # never silently fell through to a new session / prompt
        ctor.assert_not_called()
        client.session_new.assert_not_called()
        client.session_prompt.assert_not_called()


    def test_explicit_invalid_permission_policy_errors(self):
        # Missing field defaults to auto; explicit auto/deny pass.
        for options, want in (({}, "auto"),
                              ({"permission_policy": "auto"}, "auto"),
                              ({"permission_policy": "deny"}, "deny")):
            _op, _exp, _src, policy, _dirs = self.hand._validate_acp_options(
                options, "agent", "c", self.tmp.name)
            self.assertEqual(policy, want)
        # Explicit empty/null/non-string/wrong-case must error, never
        # silently become the permissive "auto" default.
        for bad in ("", None, 0, 1, True, "AUTO", " deny", ["deny"]):
            with self.assertRaises(hs.AcpError, msg=repr(bad)):
                self.hand._validate_acp_options(
                    {"permission_policy": bad}, "agent", "c", self.tmp.name)
        # And through the run path: explicit error, no session created.
        client, proc = self._fake_acp_client()
        with patch.object(hs, "AcpClient", return_value=client) as ctor:
            self._run_cached_turn("t1", {"permission_policy": ""})
            self.hand._error.assert_called_once()
            self.assertIn("unsupported ACP permission_policy",
                          str(self.hand._error.call_args))
        ctor.assert_not_called()
        client.session_new.assert_not_called()

    def test_additional_directories_grant_checked_and_passed(self):
        client, proc = self._fake_acp_client()
        sub = os.path.join(self.tmp.name, "sub"); os.mkdir(sub)
        with patch.object(hs, "AcpClient", return_value=client):
            self._run_cached_turn(
                "t1", {"additional_directories": ["/etc"]},
                folder=self.tmp.name)
            self.hand._error.assert_called_once()
            self.assertIn("not authorized", str(self.hand._error.call_args))
            client.session_new.assert_not_called()
            self._run_cached_turn(
                "t2", {"additional_directories": [sub]},
                folder=self.tmp.name)
        self.assertEqual(
            client.session_new.call_args.kwargs["additional_directories"],
            [os.path.realpath(sub)])
        self.assertEqual(client.authorized_roots, [os.path.realpath(sub)])

    def test_acp_failure_releases_cache_and_client(self):
        client, proc = self._fake_acp_client(fail=True)
        with patch.object(hs, "AcpClient", return_value=client):
            self._run_cached_turn("t1")
        self.assertEqual(self.hand.acp_conversations, {})
        client.close.assert_called_once()
        self.hand._error.assert_called_once()

    def test_ttl_and_capacity_evict_and_close(self):
        old, fresh = self._entry(age=9999), self._entry()
        self.hand.acp_conversations = {("a", "/f", "old"): old, ("a", "/f", "new"): fresh}
        self.hand._evict_acp_conversations()
        self.assertEqual(list(self.hand.acp_conversations), [("a", "/f", "new")])
        old[0].close.assert_called_once()
        self.hand.acp_conversation_capacity = 1
        extra = self._entry(age=10)
        self.hand.acp_conversations[("a", "/f", "extra")] = extra
        self.hand._evict_acp_conversations()
        self.assertEqual(len(self.hand.acp_conversations), 1)
        extra[0].close.assert_called_once()

    def test_same_key_serialized_and_close_all(self):
        order = []
        def inner(*a, cache_key=None, **kw):
            order.append("start"); time.sleep(0.05); order.append("end")
        self.hand._do_run_acp_inner = inner
        args = (None, b"", {}, 0, "t", "agent", "/tmp", "hi", [], {}, 5, "", "c", None)
        threads = [threading.Thread(target=self.hand._do_run_acp, args=args,
                     kwargs=dict(conversation_id="x", conversation_continuity="same"))
                   for _ in range(2)]
        [t.start() for t in threads]; [t.join() for t in threads]
        self.assertEqual(order, ["start", "end", "start", "end"])
        entry = self._entry()
        self.hand.acp_conversations[("a", "/f", "x")] = entry
        self.hand.close_acp_conversations()
        entry[0].close.assert_called_once()
        self.assertEqual(self.hand.acp_conversations, {})



class AcpModelStateParseTest(unittest.TestCase):
    def test_models_shape(self):
        models, current = hs._acp_model_state({"models": {
            "availableModels": [{"modelId": "a", "name": "A"}, {"modelId": "b"}],
            "currentModelId": "b"}})
        self.assertEqual(models, [{"modelId": "a", "name": "A"},
                                  {"modelId": "b", "name": "b"}])
        self.assertEqual(current, "b")

    def test_config_options_shape(self):
        models, current = hs._acp_model_state({"configOptions": [
            {"id": "mode", "currentValue": "x", "options": [{"value": "x"}]},
            {"category": "model", "currentValue": "m1",
             "options": [{"value": "m1", "name": "M1"}, {"value": "m2"}]}]})
        self.assertEqual([m["modelId"] for m in models], ["m1", "m2"])
        self.assertEqual(current, "m1")

    def test_current_model_update_and_garbage(self):
        models, current = hs._acp_model_state(
            {"update": {"sessionUpdate": "current_model_update",
                        "currentModelId": "z"}})
        self.assertEqual(current, "z")
        # current-only 不得伪造成可选清单。
        self.assertEqual(models, [])
        self.assertEqual(hs._acp_model_state(None), ([], None))
        self.assertEqual(hs._acp_model_state({"models": "nope"}), ([], None))


    def test_current_not_in_available_models_not_added(self):
        models, current = hs._acp_model_state({"models": {
            "availableModels": [{"modelId": "a"}],
            "currentModelId": "z"}})
        self.assertEqual([m["modelId"] for m in models], ["a"])
        self.assertEqual(current, "z")

    def test_config_current_value_only_is_empty_list(self):
        models, current = hs._acp_model_state({"configOptions": [
            {"category": "model", "currentValue": "m1"}]})
        self.assertEqual(models, [])
        self.assertEqual(current, "m1")


class AcpSessionModelProbeTest(unittest.TestCase):
    """临时会话探测专项：资源清理、失败隔离、每小时节流。"""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.store = hs.StateStore(self.tmp.name)
        self.now = [1_000_000.0]
        reg = {"agents": [{
            "id": "probe-acp", "name": "Probe ACP", "version": "1.0.0",
            "distribution": {"binary": {"any": {"cmd": sys.executable}}},
        }]}
        self.mgr = hs.AgentDiscoveryManager(
            self.store, acp_registry=reg, non_acp_adapters={},
            now_fn=lambda: self.now[0], sleep_fn=lambda _: None)
        self.mgr._run_acp_initialize_probe = lambda argv, env: (
            True, {"protocolVersion": 1, "agentInfo": {"name": "Probe", "version": "1.0.0"}},
            None, 1, None)

    def tearDown(self):
        self.tmp.cleanup()

    def _fake_client(self, session=None, session_error=None,
                     close_error=None, init_error=None):
        client = mock.Mock()
        client.initialize.return_value = {}
        if init_error:
            client.initialize.side_effect = init_error
        if session_error:
            client.session_new.side_effect = session_error
        else:
            client.session_new.return_value = session or {
                "sessionId": "sess-9",
                "models": {"availableModels": [{"modelId": "m1"}],
                           "currentModelId": "m1"}}
        if close_error:
            client.session_close.side_effect = close_error
        return client

    def test_probe_closes_session_then_client(self):
        client = self._fake_client()
        with patch.object(hs, "AcpClient", return_value=client):
            models, current = self.mgr._probe_acp_session_models(["fake"], {})
        self.assertEqual([m["modelId"] for m in models], ["m1"])
        self.assertEqual(current, "m1")
        client.session_close.assert_called_once()
        self.assertEqual(client.session_close.call_args.args[0], "sess-9")
        client.close.assert_called_once()

    def test_probe_session_new_failure_still_closes_client(self):
        client = self._fake_client(session_error=RuntimeError("boom"))
        with patch.object(hs, "AcpClient", return_value=client):
            self.assertEqual(
                self.mgr._probe_acp_session_models(["fake"], {}), ([], None))
        client.session_close.assert_not_called()
        client.close.assert_called_once()

    def test_probe_initialize_failure_still_closes_client(self):
        client = self._fake_client(init_error=RuntimeError("nope"))
        with patch.object(hs, "AcpClient", return_value=client):
            self.assertEqual(
                self.mgr._probe_acp_session_models(["fake"], {}), ([], None))
        client.close.assert_called_once()

    def test_probe_session_close_failure_does_not_lose_models(self):
        client = self._fake_client(close_error=RuntimeError("close fail"))
        with patch.object(hs, "AcpClient", return_value=client):
            models, current = self.mgr._probe_acp_session_models(["fake"], {})
        self.assertEqual([m["modelId"] for m in models], ["m1"])
        client.close.assert_called_once()

    def test_probe_current_only_yields_empty_list(self):
        client = self._fake_client(session={
            "sessionId": "s1",
            "models": {"currentModelId": "only-current"}})
        with patch.object(hs, "AcpClient", return_value=client):
            models, current = self.mgr._probe_acp_session_models(["fake"], {})
        self.assertEqual(models, [])
        self.assertEqual(current, "only-current")

    def test_discovery_probe_failure_isolated_and_throttled_hourly(self):
        calls = []
        def failing(argv, env):
            calls.append(self.now[0])
            raise RuntimeError("probe exploded")
        self.mgr._probe_acp_session_models = failing
        r1 = self.mgr.probe_acp_agent("probe-acp")
        self.assertTrue(r1["available"])
        self.assertEqual(r1["acp_models"], [])
        self.assertEqual(len(calls), 1)
        # 一小时内连续发现不重复开临时会话。
        self.now[0] += 1800
        r2 = self.mgr.probe_acp_agent("probe-acp")
        self.assertTrue(r2["available"])
        self.assertEqual(len(calls), 1)
        # 过一小时才允许再次探测。
        self.now[0] += 1801
        r3 = self.mgr.probe_acp_agent("probe-acp")
        self.assertTrue(r3["available"])
        self.assertEqual(len(calls), 2)

    def test_discovery_known_models_not_reprobed(self):
        calls = []
        def learned(argv, env):
            calls.append(1)
            return ([{"modelId": "m1", "name": "M1"}], "m1")
        self.mgr._probe_acp_session_models = learned
        r1 = self.mgr.probe_acp_agent("probe-acp")
        self.assertEqual([m["modelId"] for m in r1["acp_models"]], ["m1"])
        self.now[0] += 7200
        self.mgr.probe_acp_agent("probe-acp")
        self.assertEqual(len(calls), 1)


class HandAcpModelSwitchTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.hand = hs.HandServer(self.tmp.name, "dev", "Dev")
        self.hand._send = mock.Mock()
        self.hand._error = mock.Mock()

    def tearDown(self):
        self.hand.close_acp_conversations()
        self.tmp.cleanup()

    def _fake_client(self, set_model_error=None):
        proc = mock.Mock()
        proc.pid = 4242
        proc.poll.return_value = None
        client = mock.Mock()
        client.start.return_value = proc
        client.initialize.return_value = {}
        client.session_new.return_value = {
            "sessionId": "sess-1",
            "models": {"availableModels": [
                {"modelId": "m1", "name": "M1"},
                {"modelId": "m2", "name": "M2"}],
                "currentModelId": "m1"}}
        client.session_prompt.return_value = {"output": "ok"}
        if set_model_error:
            client.session_set_model.side_effect = hs.AcpError(set_model_error)
        return client, proc

    def _run(self, model_id="", cache_key=None):
        self.hand._do_run_acp_inner(
            None, b"", {}, 0, "t", "opencode", "/tmp", "hi", ["fake"], {},
            5, "", "c", None, cache_key=cache_key, model_id=model_id)

    def _result_args(self):
        # _send(envelope, ..., "cross_device_result", result, seq)
        for call in self.hand._send.call_args_list:
            if "cross_device_result" in call.args:
                return call.args[call.args.index("cross_device_result") + 1]
        return None

    def test_model_id_forwarded_before_prompt_and_result_backfilled(self):
        client, _ = self._fake_client()
        with patch.object(hs, "AcpClient", return_value=client):
            self._run(model_id="m2")
        client.session_set_model.assert_called_once()
        self.assertEqual(client.session_set_model.call_args.args[:2],
                         ("sess-1", "m2"))
        order = [c[0] for c in client.method_calls]
        self.assertLess(order.index("session_set_model"),
                        order.index("session_prompt"))
        result = self._result_args()
        self.assertIsNotNone(result)
        self.assertEqual(json.loads(result["acp_models_json"]),
                         [{"modelId": "m1", "name": "M1"},
                          {"modelId": "m2", "name": "M2"}])
        self.assertEqual(result["acp_current_model"], "m2")
        self.hand._error.assert_not_called()

    def test_current_model_not_resent_and_default_not_sent(self):
        client, _ = self._fake_client()
        with patch.object(hs, "AcpClient", return_value=client):
            self._run(model_id="m1")
            self._run(model_id="")
        client.session_set_model.assert_not_called()
        self.assertEqual(self._result_args()["acp_current_model"], "m1")

    def test_set_model_failure_is_explicit_error_no_prompt(self):
        client, _ = self._fake_client(set_model_error="unknown model")
        with patch.object(hs, "AcpClient", return_value=client):
            self._run(model_id="nope")
        client.session_prompt.assert_not_called()
        self.hand._error.assert_called_once()
        reason = str(self.hand._error.call_args)
        self.assertIn("模型切换失败", reason)
        self.assertIn("nope", reason)

    def test_cached_session_switches_model_next_turn(self):
        client, _ = self._fake_client()
        key = ("opencode", "/tmp", "x")
        with patch.object(hs, "AcpClient", return_value=client) as ctor:
            self._run(model_id="", cache_key=key)
            self._run(model_id="m2", cache_key=key)
            self._run(model_id="m2", cache_key=key)
        ctor.assert_called_once()
        client.session_new.assert_called_once()
        client.session_set_model.assert_called_once()
        entry = self.hand.acp_conversations[key]
        self.assertEqual(entry[4]["current"], "m2")

    def test_note_acp_models_into_discovery_record(self):
        self.hand.discovery._records["opencode"] = {"agent_id": "opencode"}
        self.hand.discovery.note_acp_models(
            "opencode", [{"modelId": "m1", "name": "M1"}], "m1")
        record = self.hand.discovery._records["opencode"]
        self.assertEqual(record["acp_models"], [{"modelId": "m1", "name": "M1"}])
        self.assertEqual(record["models"], ["m1"])
        self.assertEqual(record["selected_model"], "m1")
        # 未知 Agent 不新建记录、不编造。
        self.hand.discovery.note_acp_models("ghost", [{"modelId": "m1", "name": "M1"}], "m1")
        self.assertNotIn("ghost", self.hand.discovery._records)


class HandUpdateWithAcpTest(unittest.TestCase):
    """自更新带 acp_client.py：stage/apply/rollback/watchdog 两件套，
    旧 App 只发 hand 本体保持兼容。"""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.state = os.path.join(self.tmp.name, "state")
        self.live_dir = os.path.join(self.tmp.name, "live")
        os.makedirs(self.state)
        os.makedirs(self.live_dir)
        self.live = os.path.join(self.live_dir, "hand_server.py")
        self.acp_live = os.path.join(self.live_dir, "acp_client.py")
        pathlib.Path(self.live).write_text("# old hand\n")
        pathlib.Path(self.acp_live).write_text("# old acp\n")
        self.hand = hs.HandServer(self.state, "wd-test", "WD", port=1)
        self.hand._live_hand_path = lambda: self.live
        self.sent = []
        self.errors = []
        self.hand._send = lambda conn, sk, env, typ, args, seq: \
            self.sent.append((typ, args))
        self.hand._error = lambda conn, sk, env, seq, code, msg: \
            self.errors.append((code, msg))
        self.watchdog_calls = []
        self.hand._write_update_watchdog = (
            lambda backup, ver, **kw: self.watchdog_calls.append(
                (backup, ver, kw)) or "wd")

    def tearDown(self):
        self.tmp.cleanup()

    @staticmethod
    def _payload(content: bytes) -> dict:
        digest = hashlib.sha256(content).hexdigest()
        return {"content_b64": base64.urlsafe_b64encode(content).decode(),
                "sha256": digest, "version": digest[:12]}

    def _stage(self, hand_content=b"# new hand\n", acp_content=b"# new acp\n"):
        args = self._payload(hand_content)
        if acp_content is not None:
            acp = self._payload(acp_content)
            args["acp_content_b64"] = acp["content_b64"]
            args["acp_sha256"] = acp["sha256"]
        self.hand._update_stage(None, b"", {"source_device_id": "app"}, 1, args)
        return args

    def _apply(self):
        class FakeTimer:
            def __init__(self, *a, **k):
                pass

            def start(self):
                pass
        with patch.object(hs.threading, "Timer", FakeTimer):
            self.hand._update_apply(None, b"", {"source_device_id": "app"}, 1)

    def _rollback(self):
        class FakeTimer:
            def __init__(self, *a, **k):
                pass

            def start(self):
                pass
        with patch.object(hs.threading, "Timer", FakeTimer):
            self.hand._update_rollback(
                None, b"", {"source_device_id": "app", "args": {}}, 1)

    def test_stage_apply_rollback_with_acp_pair(self):
        args = self._stage()
        self.assertEqual(self.errors, [])
        reply = self.sent[-1][1]
        self.assertTrue(reply["staged"])
        self.assertEqual(reply["acp_version"], args["acp_sha256"][:12])
        self.assertEqual(pathlib.Path(self.live + ".new").read_bytes(),
                         b"# new hand\n")
        self.assertEqual(pathlib.Path(self.acp_live + ".new").read_bytes(),
                         b"# new acp\n")
        # stage 不动 live
        self.assertEqual(pathlib.Path(self.live).read_text(), "# old hand\n")

        self._apply()
        self.assertEqual(self.errors, [])
        reply = self.sent[-1][1]
        self.assertTrue(reply["applied"])
        self.assertEqual(reply["acp_version"], args["acp_sha256"][:12])
        self.assertEqual(pathlib.Path(self.live).read_bytes(), b"# new hand\n")
        self.assertEqual(pathlib.Path(self.acp_live).read_bytes(), b"# new acp\n")
        # 两份备份同后缀（更新前 hand 版本），内容是旧版
        self.assertEqual(pathlib.Path(reply["backup"]).read_text(), "# old hand\n")
        self.assertEqual(pathlib.Path(reply["acp_backup"]).read_text(), "# old acp\n")
        suffix = reply["backup"][len(self.live) + len(".bak-"):]
        self.assertTrue(reply["acp_backup"].endswith(".bak-" + suffix))
        # watchdog 收到 acp 备份
        self.assertEqual(self.watchdog_calls[-1][2]["acp_backup_path"],
                         reply["acp_backup"])
        self.assertFalse(self.watchdog_calls[-1][2]["acp_was_absent"])

        self._rollback()
        self.assertEqual(self.errors, [])
        reply = self.sent[-1][1]
        self.assertTrue(reply["rolled_back"])
        self.assertEqual(reply["acp_version"],
                         hashlib.sha256(b"# old acp\n").hexdigest()[:12])
        self.assertEqual(pathlib.Path(self.live).read_text(), "# old hand\n")
        self.assertEqual(pathlib.Path(self.acp_live).read_text(), "# old acp\n")

    def test_stage_without_acp_clears_stale_acp_and_apply_keeps_acp(self):
        # 上一轮遗留的 acp 暂存不能与新 hand 拼套
        pathlib.Path(self.acp_live + ".new").write_text("# stale acp\n")
        self._stage(acp_content=None)
        self.assertEqual(self.errors, [])
        self.assertNotIn("acp_version", self.sent[-1][1])
        self.assertFalse(os.path.exists(self.acp_live + ".new"))
        self._apply()
        self.assertEqual(self.errors, [])
        self.assertNotIn("acp_version", self.sent[-1][1])
        self.assertEqual(pathlib.Path(self.live).read_bytes(), b"# new hand\n")
        self.assertEqual(pathlib.Path(self.acp_live).read_text(), "# old acp\n")
        self.assertIsNone(self.watchdog_calls[-1][2]["acp_backup_path"])
        # 回滚只恢复 hand，acp 不动
        pathlib.Path(self.acp_live).write_text("# acp changed meanwhile\n")
        self._rollback()
        self.assertEqual(pathlib.Path(self.live).read_text(), "# old hand\n")
        self.assertEqual(pathlib.Path(self.acp_live).read_text(),
                         "# acp changed meanwhile\n")

    def test_stage_bad_acp_sha_or_syntax_leaves_no_staged_pair(self):
        args = self._payload(b"# new hand\n")
        acp = self._payload(b"# new acp\n")
        args["acp_content_b64"] = acp["content_b64"]
        args["acp_sha256"] = "0" * 64
        self.hand._update_stage(None, b"", {}, 1, args)
        self.assertEqual(len(self.errors), 1)
        self.assertFalse(os.path.exists(self.live + ".new"))
        self.assertFalse(os.path.exists(self.acp_live + ".new"))

        self.errors.clear()
        self._stage(acp_content=b"def broken(:\n")
        self.assertEqual(len(self.errors), 1)
        self.assertFalse(os.path.exists(self.live + ".new"))
        self.assertFalse(os.path.exists(self.acp_live + ".new"))
        self.assertEqual(pathlib.Path(self.live).read_text(), "# old hand\n")

        # acp 参数只给一半也拒绝
        self.errors.clear()
        args = self._payload(b"# new hand\n")
        args["acp_content_b64"] = acp["content_b64"]
        self.hand._update_stage(None, b"", {}, 1, args)
        self.assertEqual(len(self.errors), 1)
        self.assertFalse(os.path.exists(self.live + ".new"))

    def test_apply_installs_acp_when_absent_and_rollback_removes_it(self):
        os.unlink(self.acp_live)
        self._stage()
        self._apply()
        self.assertEqual(self.errors, [])
        reply = self.sent[-1][1]
        self.assertTrue(reply["acp_backup"].endswith(".absent"))
        self.assertEqual(pathlib.Path(self.acp_live).read_bytes(), b"# new acp\n")
        self.assertTrue(self.watchdog_calls[-1][2]["acp_was_absent"])
        self._rollback()
        reply = self.sent[-1][1]
        self.assertTrue(reply.get("acp_removed"))
        self.assertFalse(os.path.exists(self.acp_live))
        self.assertEqual(pathlib.Path(self.live).read_text(), "# old hand\n")

    def test_apply_rejects_manifest_mismatch(self):
        self._stage()
        # stage 中断模拟：暂存文件被换/损坏，manifest 对不上
        pathlib.Path(self.acp_live + ".new").write_bytes(b"# other acp\n")
        self._apply()
        self.assertEqual(len(self.errors), 1)
        self.assertIn("manifest", self.errors[0][1])
        self.assertEqual(pathlib.Path(self.live).read_text(), "# old hand\n")
        self.assertEqual(pathlib.Path(self.acp_live).read_text(), "# old acp\n")

    def test_apply_without_manifest_rejected(self):
        pathlib.Path(self.live + ".new").write_bytes(b"# new hand\n")
        self._apply()
        self.assertEqual(len(self.errors), 1)
        self.assertEqual(pathlib.Path(self.live).read_text(), "# old hand\n")

    def _apply_hand_replace_fails(self):
        """故障注入：acp replace 成功、hand replace 失败。"""
        real_replace = os.replace
        def fake_replace(src, dst):
            if dst == self.live:
                raise OSError("injected hand replace failure")
            return real_replace(src, dst)
        with patch.object(hs.os, "replace", fake_replace):
            self._apply()

    def test_apply_hand_fail_acp_restore_fail_keeps_journal_watchdog(self):
        # P1 故障注入：acp 已替换、Hand 替换失败、acp 备份恢复也失败
        # -> live 半套（新 acp + 旧 Hand），journal/watchdog 必须保留，
        # 错误必须明确报「回滚失败」。
        watchdog = os.path.join(self.state, "update-watchdog.sh")
        pathlib.Path(watchdog).write_text("# watchdog\n")
        self._stage()
        def broken_restore(src, dst):
            raise OSError("injected acp restore failure")
        self.hand._restore_file_atomic = broken_restore
        self._apply_hand_replace_fails()
        self.assertEqual(pathlib.Path(self.live).read_text(), "# old hand\n")
        self.assertEqual(pathlib.Path(self.acp_live).read_text(), "# new acp\n")
        txn = self.hand._read_txn()
        self.assertIsNotNone(txn)
        self.assertEqual(txn.get("phase"), "applying")
        self.assertTrue(os.path.exists(watchdog))
        self.assertEqual(len(self.errors), 1)
        self.assertIn("回滚失败", self.errors[0][1])

    def test_apply_hand_fail_acp_restore_ok_clears_journal_watchdog(self):
        # 恢复确认（acp 回到旧版本）后才允许清 journal/watchdog。
        watchdog = os.path.join(self.state, "update-watchdog.sh")
        pathlib.Path(watchdog).write_text("# watchdog\n")
        self._stage()
        self._apply_hand_replace_fails()
        self.assertEqual(pathlib.Path(self.live).read_text(), "# old hand\n")
        self.assertEqual(pathlib.Path(self.acp_live).read_text(), "# old acp\n")
        self.assertIsNone(self.hand._read_txn())
        self.assertFalse(os.path.exists(watchdog))
        self.assertEqual(len(self.errors), 1)
        self.assertNotIn("回滚失败", self.errors[0][1])

    def test_apply_hand_fail_acp_absent_delete_confirmed_clears(self):
        # acp 原本不存在：确认新装 acp 已删除后才清 journal/watchdog。
        os.unlink(self.acp_live)
        watchdog = os.path.join(self.state, "update-watchdog.sh")
        pathlib.Path(watchdog).write_text("# watchdog\n")
        self._stage()
        self._apply_hand_replace_fails()
        self.assertEqual(pathlib.Path(self.live).read_text(), "# old hand\n")
        self.assertFalse(os.path.exists(self.acp_live))
        self.assertIsNone(self.hand._read_txn())
        self.assertFalse(os.path.exists(watchdog))
        self.assertNotIn("回滚失败", self.errors[0][1])

    def test_apply_hand_fail_acp_absent_delete_fail_keeps_journal(self):
        # acp 原本不存在但删除失败：保留 journal/watchdog 并报回滚失败。
        os.unlink(self.acp_live)
        watchdog = os.path.join(self.state, "update-watchdog.sh")
        pathlib.Path(watchdog).write_text("# watchdog\n")
        self._stage()
        real_unlink = os.unlink
        def fake_unlink(path, *a, **k):
            if path == self.acp_live:
                raise OSError("injected acp delete failure")
            return real_unlink(path, *a, **k)
        with patch.object(hs.os, "unlink", fake_unlink):
            self._apply_hand_replace_fails()
        self.assertEqual(pathlib.Path(self.live).read_text(), "# old hand\n")
        self.assertEqual(pathlib.Path(self.acp_live).read_text(), "# new acp\n")
        self.assertIsNotNone(self.hand._read_txn())
        self.assertTrue(os.path.exists(watchdog))
        self.assertIn("回滚失败", self.errors[0][1])

    def test_recovery_rolls_back_half_applied_pair(self):
        # 故障注入：acp 已换、hand 未换时断电，journal=applying
        backup = self.live + ".bak-old"
        acp_backup = self.acp_live + ".bak-old"
        pathlib.Path(backup).write_text("# old hand\n")
        pathlib.Path(acp_backup).write_text("# old acp\n")
        pathlib.Path(self.acp_live).write_text("# new acp\n")
        self.hand._write_txn({
            "txn_id": "t1", "phase": "applying",
            "new_version": hashlib.sha256(b"# new hand\n").hexdigest()[:12],
            "acp_version": hashlib.sha256(b"# new acp\n").hexdigest()[:12],
            "old_version": hashlib.sha256(b"# old hand\n").hexdigest()[:12],
            "old_acp_version": hashlib.sha256(b"# old acp\n").hexdigest()[:12],
            "backup": backup, "acp_backup": acp_backup,
            "acp_was_absent": False})
        self.assertEqual(self.hand.recover_update_transaction(),
                         "rolled_back")
        self.assertEqual(pathlib.Path(self.live).read_text(), "# old hand\n")
        self.assertEqual(pathlib.Path(self.acp_live).read_text(), "# old acp\n")
        self.assertIsNone(self.hand._read_txn())

    def test_recovery_commits_when_pair_is_new(self):
        pathlib.Path(self.live).write_text("# new hand\n")
        pathlib.Path(self.acp_live).write_text("# new acp\n")
        self.hand._write_txn({
            "txn_id": "t2", "phase": "applying",
            "new_version": hashlib.sha256(b"# new hand\n").hexdigest()[:12],
            "acp_version": hashlib.sha256(b"# new acp\n").hexdigest()[:12],
            "old_version": "x", "backup": "/nonexistent",
            "acp_backup": None, "acp_was_absent": False})
        self.assertEqual(self.hand.recover_update_transaction(), "committed")
        self.assertIsNone(self.hand._read_txn())

    def test_recovery_missing_backup_keeps_journal(self):
        self.hand._write_txn({
            "txn_id": "t3", "phase": "applying", "new_version": "zzzz",
            "acp_version": None, "old_version": "yyyy",
            "backup": "/nonexistent/backup", "acp_backup": None,
            "acp_was_absent": False})
        with self.assertRaises(OSError):
            self.hand.recover_update_transaction()
        self.assertIsNotNone(self.hand._read_txn())

    def test_watchdog_restore_failure_keeps_watchdog(self):
        import subprocess
        # acp 备份缺失：watchdog 必须失败退出且保留自身，不删不报成功
        script = self.hand._update_watchdog_script(
            self.live, "newver123456",
            acp_backup_path=os.path.join(self.tmp.name, "missing-acp"),
            acp_was_absent=False,
            old_version=hashlib.sha256(b"# old hand\n").hexdigest()[:12],
            old_acp_version="whatever1234")
        watchdog = os.path.join(self.state, "update-watchdog.sh")
        pathlib.Path(watchdog).write_text(script)
        env = dict(os.environ,
                   WHEREVERCODE_WATCHDOG_LIVE=self.live,
                   WHEREVERCODE_WATCHDOG_ACP_LIVE=self.acp_live,
                   WHEREVERCODE_WATCHDOG_RESTART="true",
                   WHEREVERCODE_WATCHDOG_INITIAL_SLEEP="0",
                   WHEREVERCODE_WATCHDOG_POLL_SLEEP="0")
        result = subprocess.run(["sh", watchdog], capture_output=True,
                                text=True, env=env, timeout=60)
        self.assertNotEqual(result.returncode, 0)
        self.assertTrue(os.path.exists(watchdog))

    def test_watchdog_script_restores_acp_backup_and_absent(self):
        import subprocess
        bindir = os.path.join(self.tmp.name, "bin")
        os.makedirs(bindir)
        for name in ("systemctl", "launchctl"):
            path = os.path.join(bindir, name)
            pathlib.Path(path).write_text("#!/bin/sh\nexit 1\n")
            os.chmod(path, 0o755)
        for absent in (False, True):
            with self.subTest(acp_was_absent=absent):
                backup = os.path.join(self.tmp.name, "backup.py")
                acp_backup = os.path.join(self.tmp.name, "acp-backup.py")
                pathlib.Path(backup).write_text("# old hand\n")
                pathlib.Path(acp_backup).write_text("# old acp\n")
                pathlib.Path(self.live).write_text("# broken new hand\n")
                pathlib.Path(self.acp_live).write_text("# broken new acp\n")
                script = self.hand._update_watchdog_script(
                    backup, "newver123456",
                    acp_backup_path=acp_backup, acp_was_absent=absent)
                watchdog = os.path.join(self.state, "update-watchdog.sh")
                pathlib.Path(watchdog).write_text(script)
                env = dict(os.environ,
                           PATH=bindir + os.pathsep + "/usr/bin:/bin",
                           WHEREVERCODE_WATCHDOG_LIVE=self.live,
                           WHEREVERCODE_WATCHDOG_ACP_LIVE=self.acp_live,
                           WHEREVERCODE_WATCHDOG_RESTART="true",
                           WHEREVERCODE_WATCHDOG_INITIAL_SLEEP="0",
                           WHEREVERCODE_WATCHDOG_POLL_SLEEP="0",
                           WHEREVERCODE_WATCHDOG_NOHUP_CHECK_SLEEP="1",
                           WHEREVERCODE_WATCHDOG_LAUNCHD_CHECK_SLEEP="0")
                subprocess.run(["sh", watchdog], capture_output=True,
                               text=True, env=env, timeout=60)
                self.assertEqual(pathlib.Path(self.live).read_text(),
                                 "# old hand\n")
                if absent:
                    self.assertFalse(os.path.exists(self.acp_live))
                else:
                    self.assertEqual(pathlib.Path(self.acp_live).read_text(),
                                     "# old acp\n")


class HandDefaultNonAcpAdaptersTest(unittest.TestCase):
    """内置非 ACP 适配 aider/ollama：形状、未装不报可用、命令构造。"""

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.state_dir = os.path.join(self.tmp.name, "state")
        self.bin_dir = os.path.join(self.tmp.name, "bin")
        self.home = os.path.join(self.tmp.name, "home")
        for d in (self.state_dir, self.bin_dir, self.home):
            os.makedirs(d)

    def tearDown(self):
        self.tmp.cleanup()

    def _manager(self, **kw):
        store = hs.StateStore(self.state_dir)
        kw.setdefault("acp_registry", {"version": "1.0.0", "agents": []})
        kw.setdefault("search_dirs", (self.bin_dir,))
        kw.setdefault("env_provider", lambda: {
            "PATH": self.bin_dir, "HOME": self.home})
        kw.setdefault("retry_backoff", (0.01,))
        kw.setdefault("sleep_fn", lambda _: None)
        return hs.AgentDiscoveryManager(store, **kw)

    def _fake_cli(self, name, body):
        path = os.path.join(self.bin_dir, name)
        with open(path, "w", encoding="utf-8") as f:
            f.write("#!/usr/bin/env python3\n" + body)
        os.chmod(path, 0o755)
        return path

    def test_default_table_shape_and_normalized_specs(self):
        self.assertEqual(set(hs.DEFAULT_NON_ACP_ADAPTERS), {"aider", "ollama"})
        mgr = self._manager()
        aider = mgr.non_acp_adapters["aider"]
        self.assertEqual(aider["binary_names"], ["aider"])
        self.assertEqual(aider["command"],
                         ["aider", "--no-suggest-shell-commands",
                          "--no-detect-urls", "--no-auto-commits",
                          "--message", "{prompt}"])
        self.assertNotIn("--yes-always", aider["command"])
        self.assertEqual(aider["env"].get("AIDER_YES_ALWAYS"), "false")
        self.assertEqual(aider["version_args"], ["--version"])
        self.assertEqual(aider["model_flag"], "--model")
        ollama = mgr.non_acp_adapters["ollama"]
        self.assertEqual(ollama["binary_names"], ["ollama"])
        self.assertEqual(ollama["command"],
                         ["ollama", "run", "{model}", "{prompt}"])
        self.assertEqual(ollama["version_args"], ["--version"])
        self.assertEqual(ollama["models_args"], ["list"])

    def test_user_config_overrides_default_same_id(self):
        with open(os.path.join(self.state_dir, "non_acp_adapters.json"),
                  "w", encoding="utf-8") as f:
            json.dump({"aider": {"command": ["my-aider", "{prompt}"]}}, f)
        mgr = self._manager()
        self.assertEqual(mgr.non_acp_adapters["aider"]["command"],
                         ["my-aider", "{prompt}"])
        self.assertIn("ollama", mgr.non_acp_adapters)

    def test_not_installed_defaults_report_unavailable(self):
        mgr = self._manager()
        with patch.object(hs, "resolve_cli_binary", return_value=None):
            for agent_id in ("aider", "ollama"):
                rec = mgr.probe_adapter_agent(agent_id)
                self.assertFalse(rec["installed"], agent_id)
                self.assertFalse(rec["available"], agent_id)
                self.assertEqual(rec["probe_status"],
                                 hs.PROBE_STATUS_NOT_INSTALLED)
                self.assertEqual(rec["launch_argv"], [])

    def test_command_construction(self):
        mgr = self._manager()
        aider = mgr.non_acp_adapters["aider"]
        self.assertEqual(
            hs.AgentDiscoveryManager._build_adapter_command(
                aider, "/bin/aider"),
            ["/bin/aider", "--no-suggest-shell-commands",
             "--no-detect-urls", "--no-auto-commits",
             "--message", "{prompt}"])
        self.assertEqual(
            hs.AgentDiscoveryManager._build_adapter_command(
                aider, "/bin/aider", "gpt-4o"),
            ["/bin/aider", "--model", "gpt-4o",
             "--no-suggest-shell-commands", "--no-detect-urls",
             "--no-auto-commits", "--message", "{prompt}"])
        ollama = mgr.non_acp_adapters["ollama"]
        self.assertEqual(
            hs.AgentDiscoveryManager._build_adapter_command(
                ollama, "/bin/ollama", "llama3.2:latest"),
            ["/bin/ollama", "run", "llama3.2:latest", "{prompt}"])
        # 没模型不拼半截命令
        self.assertEqual(
            hs.AgentDiscoveryManager._build_adapter_command(
                ollama, "/bin/ollama"),
            [])

    def test_fake_aider_and_ollama_probe_available(self):
        aider_bin = self._fake_cli("aider", """
import sys
if sys.argv[1:] == ["--version"]:
    print("aider 0.86.2"); sys.exit(0)
print("AIDER_OK:" + " ".join(sys.argv[1:]))
""")
        ollama_bin = self._fake_cli("ollama", """
import sys
if sys.argv[1:] == ["--version"]:
    print("ollama version is 0.9.0"); sys.exit(0)
if sys.argv[1:] == ["list"]:
    print("NAME ID SIZE MODIFIED")
    print("llama3.2:latest abc123 2.0GB 2 days ago")
    sys.exit(0)
print("OLLAMA_OK:" + " ".join(sys.argv[1:]))
""")
        mgr = self._manager()
        # 无模型/凭证证据：已装但不可用（installed_unverified）
        rec = mgr.probe_adapter_agent("aider")
        self.assertTrue(rec["installed"], rec)
        self.assertFalse(rec["available"], rec)
        self.assertEqual(rec["probe_status"],
                         hs.PROBE_STATUS_INSTALLED_UNVERIFIED)
        self.assertEqual(rec["launch_argv"], [])
        mgr = self._manager(env_provider=lambda: {
            "PATH": self.bin_dir, "HOME": self.home,
            "OPENAI_API_KEY": "test-key"})
        rec = mgr.probe_adapter_agent("aider")
        self.assertTrue(rec["available"], rec)
        self.assertEqual(rec["version"], "0.86.2")
        self.assertEqual(rec["launch_argv"],
                         [aider_bin, "--no-suggest-shell-commands",
                          "--no-detect-urls", "--no-auto-commits",
                          "--message", "{prompt}"])
        rec = mgr.probe_adapter_agent("ollama")
        self.assertTrue(rec["available"], rec)
        self.assertEqual(rec["version"], "0.9.0")
        self.assertEqual(rec["selected_model"], "llama3.2:latest")
        self.assertEqual(rec["launch_argv"],
                         [ollama_bin, "run", "llama3.2:latest", "{prompt}"])

    def test_ollama_installed_without_models_not_available(self):
        self._fake_cli("ollama", """
import sys
if sys.argv[1:] == ["--version"]:
    print("ollama version is 0.9.0"); sys.exit(0)
if sys.argv[1:] == ["list"]:
    print("NAME ID SIZE MODIFIED"); sys.exit(0)
sys.exit(1)
""")
        mgr = self._manager()
        rec = mgr.probe_adapter_agent("ollama")
        self.assertTrue(rec["installed"])
        self.assertFalse(rec["available"], rec)
        self.assertEqual(rec["launch_argv"], [])
        self.assertIsNone(rec["selected_model"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
