#!/usr/bin/env python3
"""监督三期·设备侧 Hand 轮次状态回报测试集。"""

from __future__ import annotations

import datetime
import http.server
import ipaddress
import json
import os
import shutil
import socket
import ssl
import sys
import tempfile
import threading
import time
import unittest

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey
from cryptography.x509.oid import NameOID

from server import hand_server
from server.hand_turn_reporter import (
    DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
    LEASE_EXPIRING_THRESHOLD_SECONDS,
    SCHEMA_VERSION,
    STALLED_THRESHOLD_SECONDS,
    HandTurnReporter,
    HttpsTurnReportTransport,
    StepChecklist,
    TURN_LINE_PREFIX,
    build_report_url,
    compute_verifiable_percent,
)


def _generate_self_signed_cert(directory: str) -> tuple[str, str]:
    """用 cryptography.x509 生成 127.0.0.1 自签证书（不依赖外部 openssl 命令）。"""
    cert_path = os.path.join(directory, "server.crt")
    key_path = os.path.join(directory, "server.key")
    key = rsa.generate_private_key(public_exponent=65537, key_size=2048)
    subject = issuer = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "127.0.0.1")])
    now = datetime.datetime.now(datetime.timezone.utc)
    cert = (
        x509.CertificateBuilder()
        .subject_name(subject)
        .issuer_name(issuer)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(minutes=5))
        .not_valid_after(now + datetime.timedelta(days=2))
        .add_extension(
            x509.SubjectAlternativeName([
                x509.IPAddress(ipaddress.IPv4Address("127.0.0.1")),
                x509.DNSName("localhost"),
            ]),
            critical=False,
        )
        .sign(key, hashes.SHA256())
    )
    with open(key_path, "wb") as f:
        f.write(
            key.private_bytes(
                encoding=serialization.Encoding.PEM,
                format=serialization.PrivateFormat.TraditionalOpenSSL,
                encryption_algorithm=serialization.NoEncryption(),
            )
        )
    with open(cert_path, "wb") as f:
        f.write(cert.public_bytes(serialization.Encoding.PEM))
    return cert_path, key_path


class _RecordingReceiver(http.server.ThreadingHTTPServer):
    allow_reuse_address = True

    def __init__(self, addr, expected_token: str):
        self.expected_token = expected_token
        self.received: list[dict] = []
        self.headers_seen: list[dict] = []
        self.dedup_by_report_id: dict[str, dict] = {}
        self.fail_next_status: list[int] = []
        self.lock = threading.Lock()
        super().__init__(addr, _RecordingHandler)


class _RecordingHandler(http.server.BaseHTTPRequestHandler):
    def log_message(self, format, *args):  # noqa: A002
        return

    def do_POST(self):  # noqa: N802
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length) if length > 0 else b"{}"
        auth = self.headers.get("Authorization", "")
        with self.server.lock:
            if self.server.fail_next_status:
                code = self.server.fail_next_status.pop(0)
                self.send_response(code)
                self.end_headers()
                self.wfile.write(b'{"error":"injected"}')
                return
            if auth != f"Bearer {self.server.expected_token}":
                self.send_response(401)
                self.end_headers()
                self.wfile.write(b'{"error":"unauthorized"}')
                return
            payload = json.loads(raw.decode("utf-8"))
            self.server.received.append(payload)
            self.server.headers_seen.append({
                "path": self.path,
                "device_id": self.headers.get("X-Device-Id"),
                "idempotency_key": self.headers.get("X-Idempotency-Key"),
                "authorization": auth,
            })
            self.server.dedup_by_report_id.setdefault(payload["report_id"], payload)
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(b'{"ok":true}')


class StepChecklistAndPercentTest(unittest.TestCase):
    def test_thresholds_match_baseline(self):
        self.assertEqual(STALLED_THRESHOLD_SECONDS, 900)
        self.assertEqual(LEASE_EXPIRING_THRESHOLD_SECONDS, 600)
        self.assertEqual(DEFAULT_HEARTBEAT_INTERVAL_SECONDS, 30.0)

    def test_design_doc_percent_example_5_of_8(self):
        # 设计基线 §3.1 示例：8 步完成 5 步 → round(100*5/8) = 62
        self.assertEqual(compute_verifiable_percent(5, 8), 62)
        self.assertEqual(compute_verifiable_percent(0, 8), 0)
        self.assertEqual(compute_verifiable_percent(8, 8), 100)
        self.assertIsNone(compute_verifiable_percent(None, 8))
        self.assertIsNone(compute_verifiable_percent(3, 0))
        self.assertIsNone(compute_verifiable_percent(9, 8))

    def test_checklist_immutable_and_idempotent(self):
        cl = StepChecklist.from_steps([f"步骤{i}" for i in range(1, 9)])
        assert cl is not None
        self.assertEqual(cl.steps_total, 8)
        self.assertEqual(cl.steps_done, 0)
        self.assertEqual(cl.percent, 0)
        self.assertEqual(cl.current_step, "步骤1")

        for i in range(5):
            self.assertTrue(cl.mark_done(step_index=i))
        # 重复标记不重复计数
        self.assertFalse(cl.mark_done(step_index=0))
        # 越界/未知步骤拒绝
        self.assertFalse(cl.mark_done(step_index=99))
        self.assertFalse(cl.mark_done(step_name="不存在的步骤"))

        prog = cl.to_progress()
        self.assertEqual(prog["steps_total"], 8)
        self.assertEqual(prog["steps_done"], 5)
        self.assertEqual(prog["percent"], 62)
        self.assertEqual(prog["current_step"], "步骤6")


class HandTurnReporterUnitTest(unittest.TestCase):
    def setUp(self):
        self.tmpdir = tempfile.mkdtemp(prefix="hand-turn-test-")

    def tearDown(self):
        shutil.rmtree(self.tmpdir, ignore_errors=True)

    def test_schema_multi_agent_aggregation_and_no_fake_percent(self):
        sent: list[dict] = []

        def fake_transport(payload):
            sent.append(payload)
            return 200, '{"ok":true}'

        agents = [
            {"agent_id": "agent-a", "display_name": "Agent A", "kind": "agent", "available": True},
            {"agent_id": "agent-b", "display_name": "Agent B", "kind": "cli", "available": True},
            {"agent_id": "agent-c", "display_name": "Agent C", "kind": "webhook", "available": True},
        ]
        reporter = HandTurnReporter(
            state_dir=self.tmpdir,
            device_id="xiaomi-12-hand",
            device_name="Xiaomi 12 Hand",
            agents_provider=lambda: agents,
            transport=fake_transport,
        )

        # agent-a 声明 4 步；agent-b 不声明步骤；agent-c 保持 idle
        reporter.on_turn_accepted(
            agent_id="agent-a",
            task_id="task-1",
            attempt_id="att-1",
            steps=["读设计", "写代码", "跑测试", "交评审"],
            lease_until=time.time() + 1800,
        )
        reporter.on_state_transition("agent-a", "running", stage="executing")
        reporter.complete_step("agent-a", step_index=0)
        reporter.complete_step("agent-a", step_index=1)

        reporter.on_turn_accepted(
            agent_id="agent-b",
            task_id="task-2",
            attempt_id="att-2",
            lease_until=time.time() + 300,  # 租约快到期，但绝不能用来算 %
        )
        reporter.on_state_transition("agent-b", "running", stage="executing")
        # 大量普通输出行，只刷新活动时间，绝不触发上报风暴，也绝不产生 %
        for i in range(20):
            self.assertIsNone(reporter.on_agent_output_line("agent-b", f"log line {i}\n"))

        # 试图对已声明步骤的 agent-a 动态篡改步骤总数：必须被忽略
        self.assertIsNone(reporter.declare_steps("agent-a", ["篡改1", "篡改2"]))

        self.assertTrue(reporter.flush(timeout=3.0))
        self.assertGreaterEqual(len(sent), 5)

        latest = sent[-1]
        self.assertEqual(latest["schema_version"], SCHEMA_VERSION)
        self.assertTrue(latest["report_id"].startswith("urn:uuid:"))
        self.assertEqual(latest["device_summary"]["device_id"], "xiaomi-12-hand")
        self.assertEqual(latest["device_summary"]["agent_count"], 3)
        self.assertEqual(latest["device_summary"]["active_agent_count"], 2)

        by_agent = {r["agent"]["agent_id"]: r for r in latest["reports"]}
        self.assertEqual(set(by_agent.keys()), {"agent-a", "agent-b", "agent-c"})

        # agent-a 有可核验步骤清单：2/4 = 50%
        ra = by_agent["agent-a"]
        self.assertEqual(ra["agent"]["agent_kind"], "cli")
        self.assertEqual(ra["task"]["task_id"], "task-1")
        self.assertEqual(ra["turn"]["state"], "running")
        self.assertEqual(ra["progress"]["steps_total"], 4)
        self.assertEqual(ra["progress"]["steps_done"], 2)
        self.assertEqual(ra["progress"]["percent"], 50)

        # agent-b 未声明步骤清单：必须报状态、不报 %
        rb = by_agent["agent-b"]
        self.assertEqual(rb["turn"]["state"], "running")
        self.assertIsNone(rb["progress"]["steps_total"])
        self.assertIsNone(rb["progress"]["steps_done"])
        self.assertIsNone(rb["progress"]["percent"])

        # agent-c 保持 idle
        rc = by_agent["agent-c"]
        self.assertEqual(rc["turn"]["state"], "idle")
        self.assertIsNone(rc["task"]["task_id"])
        self.assertIsNone(rc["progress"]["percent"])

        # agent-a 完成后立即报 completed，随后切回 idle
        reporter.on_state_transition("agent-a", "completed")
        reporter.emit_heartbeat()
        self.assertTrue(reporter.flush(timeout=3.0))
        completed_env = sent[-2]
        hb_env = sent[-1]
        comp_a = {r["agent"]["agent_id"]: r for r in completed_env["reports"]}["agent-a"]
        hb_a = {r["agent"]["agent_id"]: r for r in hb_env["reports"]}["agent-a"]
        self.assertEqual(comp_a["turn"]["state"], "completed")
        self.assertEqual(hb_a["turn"]["state"], "idle")
        self.assertEqual(hb_env["device_summary"]["active_agent_count"], 1)

    def test_offline_persistence_retry_and_restart_no_loss_no_dup(self):
        attempts: list[tuple[str, int]] = []
        delivered: dict[str, dict] = {}
        online = {"ok": False}

        def flaky_transport(payload):
            attempts.append((payload["report_id"], payload["sequence"]))
            if not online["ok"]:
                raise OSError("network unreachable")
            delivered.setdefault(payload["report_id"], payload)
            return 200, '{"ok":true}'

        r1 = HandTurnReporter(
            state_dir=self.tmpdir,
            device_id="dev-offline",
            device_name="Offline Device",
            transport=flaky_transport,
            retry_base_seconds=0.02,
            retry_max_seconds=0.05,
        )
        p1 = r1.on_turn_accepted(agent_id="a1", task_id="t1", steps=["s1", "s2"])
        p2 = r1.on_state_transition("a1", "running")
        p3 = r1.complete_step("a1", step_index=0)
        assert p3 is not None

        # 断网期间尝试发送失败，报告仍留在磁盘 outbox 中
        self.assertFalse(r1.send_next_once())
        self.assertEqual(r1.outbox.pending_count(), 3)

        # 模拟进程重启：用同一 state_dir 创建新实例
        r2 = HandTurnReporter(
            state_dir=self.tmpdir,
            device_id="dev-offline",
            device_name="Offline Device",
            transport=flaky_transport,
            retry_base_seconds=0.02,
            retry_max_seconds=0.05,
        )
        self.assertEqual(r2.outbox.pending_count(), 3)
        # 重启后新报告序号严格递增（不会回退到 1）
        p4 = r2.on_state_transition("a1", "completed")
        self.assertEqual(p4["sequence"], p3["sequence"] + 1)

        # 网络恢复，刷空队列
        online["ok"] = True
        r2.start()
        try:
            self.assertTrue(r2.flush(timeout=3.0))
        finally:
            r2.stop(flush_timeout=0.5)

        self.assertEqual(r2.outbox.pending_count(), 0)
        # 4 条报告按 sequence 严格升序全部送达，且重发保持原 report_id 与 sequence
        expected_ids = [p1["report_id"], p2["report_id"], p3["report_id"], p4["report_id"]]
        self.assertEqual(list(delivered.keys()), expected_ids)
        seqs = [delivered[rid]["sequence"] for rid in expected_ids]
        self.assertEqual(seqs, [1, 2, 3, 4])
        # p1 在断网时试发过一次，恢复后重发用同一个 report_id 与 sequence
        p1_attempts = [a for a in attempts if a[0] == p1["report_id"]]
        self.assertGreaterEqual(len(p1_attempts), 2)
        self.assertTrue(all(seq == 1 for _, seq in p1_attempts))

    def test_heartbeat_periodic_cadence(self):
        received: list[dict] = []
        reporter = HandTurnReporter(
            state_dir=self.tmpdir,
            device_id="dev-hb",
            device_name="HB Device",
            agents_provider=lambda: [{"agent_id": "a1", "display_name": "A1", "available": True}],
            transport=lambda p: (received.append(p) or (200, '{"ok":true}')),
            heartbeat_interval=0.08,
        )
        reporter.start()
        try:
            deadline = time.time() + 1.5
            while len(received) < 2 and time.time() < deadline:
                time.sleep(0.03)
        finally:
            reporter.stop(flush_timeout=0.5)
        self.assertGreaterEqual(len(received), 2)
        self.assertTrue(all(r["trigger"] == "heartbeat" for r in received))
        self.assertEqual([r["sequence"] for r in received], list(range(1, len(received) + 1)))

    def test_queue_trim_evicts_heartbeat_before_transitions(self):
        reporter = HandTurnReporter(
            state_dir=self.tmpdir,
            device_id="dev-trim",
            device_name="Trim Device",
            max_queue_size=3,
        )
        hb1 = reporter.emit_heartbeat()
        tr1 = reporter.on_turn_accepted(agent_id="a1", task_id="t1")
        tr2 = reporter.on_state_transition("a1", "running")
        tr3 = reporter.on_state_transition("a1", "completed")
        pending_ids = [item["report_id"] for item in reporter.outbox.snapshot_pending()]
        self.assertNotIn(hb1["report_id"], pending_ids)
        self.assertEqual(pending_ids, [tr1["report_id"], tr2["report_id"], tr3["report_id"]])


class HttpsTransportSecurityTest(unittest.TestCase):
    def setUp(self):
        self.tmpdir = tempfile.mkdtemp(prefix="hand-https-test-")

    def tearDown(self):
        shutil.rmtree(self.tmpdir, ignore_errors=True)

    def test_rejects_insecure_http_by_default(self):
        with self.assertRaises(ValueError):
            HttpsTurnReportTransport(
                "http://example.com/api/open/v1/hand/turn-reports",
                device_token="tok-123",
                device_id="dev-1",
            )
        with self.assertRaises(ValueError):
            HttpsTurnReportTransport(
                "http://127.0.0.1:18965/api/open/v1/hand/turn-reports",
                device_token="tok-123",
                device_id="dev-1",
                allow_insecure_http=False,
            )
        # 非环回地址即使 allow_insecure_http=True 也必须拒绝明文 HTTP
        with self.assertRaises(ValueError):
            HttpsTurnReportTransport(
                "http://10.0.0.5:18965/api/open/v1/hand/turn-reports",
                device_token="tok-123",
                device_id="dev-1",
                allow_insecure_http=True,
            )

    def test_https_end_to_end_with_device_token_and_audit_redaction(self):
        cert_path, key_path = _generate_self_signed_cert(self.tmpdir)
        secret_token = "v5_dev_super_secret_token_987654321"
        srv = _RecordingReceiver(("127.0.0.1", 0), expected_token=secret_token)
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(certfile=cert_path, keyfile=key_path)
        srv.socket = ctx.wrap_socket(srv.socket, server_side=True)
        port = srv.server_address[1]
        t = threading.Thread(target=srv.serve_forever, daemon=True)
        t.start()

        audit_events: list[dict] = []
        try:
            # 模拟首次 503 失败后自动重试成功
            srv.fail_next_status.append(503)
            reporter = HandTurnReporter.from_endpoint(
                state_dir=self.tmpdir,
                device_id="xiaomi-12-tls",
                device_name="Xiaomi 12 TLS",
                platform_url=f"https://127.0.0.1:{port}",
                device_token=secret_token,
                ca_cert_path=cert_path,
                audit_fn=audit_events.append,
                heartbeat_interval=30.0,
            )
            reporter.retry_base_seconds = 0.05
            reporter.start()
            try:
                reporter.on_turn_accepted(agent_id="agy", task_id="t-tls", steps=["A", "B"])
                reporter.complete_step("agy", step_index=0)
                self.assertTrue(reporter.flush(timeout=5.0))
            finally:
                reporter.stop(flush_timeout=1.0)
        finally:
            srv.shutdown()
            srv.server_close()

        self.assertEqual(len(srv.received), 2)
        self.assertEqual(srv.headers_seen[0]["path"], "/api/open/v1/hand/turn-reports")
        self.assertEqual(srv.headers_seen[0]["device_id"], "xiaomi-12-tls")
        self.assertEqual(srv.headers_seen[0]["idempotency_key"], srv.received[0]["report_id"])
        self.assertEqual(srv.headers_seen[0]["authorization"], f"Bearer {secret_token}")
        # 审计日志中绝不能出现设备令牌明文
        audit_blob = json.dumps(audit_events, ensure_ascii=False)
        self.assertNotIn(secret_token, audit_blob)
        self.assertIn("turn_report_retry", audit_blob)
        self.assertIn("turn_report_sent", audit_blob)

    def test_build_report_url_preserves_custom_path(self):
        self.assertEqual(
            build_report_url("https://platform.example.com"),
            "https://platform.example.com/api/open/v1/hand/turn-reports",
        )
        self.assertEqual(
            build_report_url("https://platform.example.com/custom/receiver"),
            "https://platform.example.com/custom/receiver",
        )


class HandServerIntegrationTest(unittest.TestCase):
    """通过真实 HandServer 密封 TCP 调用验证 Agent 运行生命周期自动上报。"""

    def setUp(self):
        self.tmpdir = tempfile.mkdtemp(prefix="hand-srv-turn-test-")
        self.folder = os.path.join(self.tmpdir, "proj")
        os.makedirs(self.folder)

        # Agent 1: 声明步骤清单并逐步完成
        self.step_script = os.path.join(self.tmpdir, "step_agent.py")
        with open(self.step_script, "w", encoding="utf-8") as f:
            f.write(
                "import json, sys, time\n"
                f"P = {TURN_LINE_PREFIX!r}\n"
                "print(P + ' ' + json.dumps({'event':'steps_declare','steps':['准备','实现','验证']}), flush=True)\n"
                "print('plain stdout line', flush=True)\n"
                "print(P + ' ' + json.dumps({'event':'step_done','step_index':0}), flush=True)\n"
                "print(P + ' ' + json.dumps({'event':'state','state':'waiting_blocked','message':'等待外部'}), flush=True)\n"
                "print(P + ' ' + json.dumps({'event':'state','state':'running','message':'已恢复'}), flush=True)\n"
                "print(P + ' ' + json.dumps({'event':'step_done','step_index':1}), flush=True)\n"
                "print(P + ' ' + json.dumps({'event':'step_done','step_index':2}), flush=True)\n"
                "print('done', flush=True)\n"
            )
        os.chmod(self.step_script, 0o755)

        # Agent 2: 传统 Agent，不声明步骤
        self.plain_script = os.path.join(self.tmpdir, "plain_agent.py")
        with open(self.plain_script, "w", encoding="utf-8") as f:
            f.write("print('working...', flush=True)\nprint('finished', flush=True)\n")
        os.chmod(self.plain_script, 0o755)

        # Agent 3: 长运行 Agent，用于验证 pause/resume/stop
        self.sleep_script = os.path.join(self.tmpdir, "sleep_agent.py")
        with open(self.sleep_script, "w", encoding="utf-8") as f:
            f.write("import time\nprint('ready', flush=True)\ntime.sleep(30)\n")
        os.chmod(self.sleep_script, 0o755)

        self.received: list[dict] = []
        self.hand = hand_server.HandServer(self.tmpdir, "hand-integ-1", "Hand Integ", port=0)
        self.hand.state.save_json("agents.json", {
            "step-agent": {
                "display_name": "Step Agent",
                "kind": "cli",
                "capabilities": ["dev"],
                "folder": self.folder,
                "command": [sys.executable, self.step_script, "{prompt}"],
            },
            "plain-agent": {
                "display_name": "Plain Agent",
                "kind": "agent",
                "capabilities": ["dev"],
                "folder": self.folder,
                "command": [sys.executable, self.plain_script, "{prompt}"],
            },
            "sleep-agent": {
                "display_name": "Sleep Agent",
                "kind": "cli",
                "capabilities": ["dev"],
                "folder": self.folder,
                "command": [sys.executable, self.sleep_script, "{prompt}"],
            },
        })
        self.hand.state.save_json("auth.json", {
            "step-agent": [self.folder],
            "plain-agent": [self.folder],
            "sleep-agent": [self.folder],
        })
        self.reporter = HandTurnReporter(
            state_dir=self.tmpdir,
            device_id=self.hand.device_id,
            device_name=self.hand.display_name,
            agents_provider=self.hand.agents,
            transport=lambda p: (self.received.append(p) or (200, '{"ok":true}')),
            heartbeat_interval=30.0,
        )
        self.hand.turn_reporter = self.reporter
        self.reporter.start()

        self.tcp = hand_server.ThreadedHandServer(("127.0.0.1", 0), hand_server.HandConnectionHandler, self.hand)
        self.port = self.tcp.server_address[1]
        self.srv_thread = threading.Thread(target=self.tcp.serve_forever, daemon=True)
        self.srv_thread.start()

        # 生成客户端密钥并批准配对
        priv = X25519PrivateKey.generate()
        self.client_priv = priv.private_bytes_raw()
        self.client_pub = priv.public_key().public_bytes_raw()
        self.client_id = "app-client-1"
        self.hand.state.save_json("paired_clients.json", {
            self.client_id: {
                "public_key_b64": hand_server.b64e(self.client_pub),
                "status": "APPROVED",
                "added_at": int(time.time()),
            }
        })

    def tearDown(self):
        self.tcp.shutdown()
        self.tcp.server_close()
        self.reporter.stop(flush_timeout=1.0)
        shutil.rmtree(self.tmpdir, ignore_errors=True)

    def _call_run(
        self,
        task_id: str,
        agent_id: str,
        attempt: str = "att-1",
        argv: list[str] | None = None,
    ) -> list[dict]:
        with socket.create_connection(("127.0.0.1", self.port), timeout=10) as conn:
            hello = {
                "type": "wherevercode_hello",
                "version": 1,
                "device_id": self.client_id,
                "public_key_b64": hand_server.b64e(self.client_pub),
            }
            hand_server.write_frame(conn, json.dumps(hello).encode("utf-8"))
            srv_hello = json.loads(hand_server.read_frame(conn, timeout=10).decode("utf-8"))
            srv_pub = hand_server.b64d(srv_hello["public_key_b64"])
            session_key = hand_server.derive_session_key(self.client_priv, self.client_pub, srv_pub)
            signing_key = hand_server.derive_signing_key(session_key)

            now = int(time.time())
            cred = {
                "v": 2,
                "user_id": "owner",
                "task_id": task_id,
                "attempt": attempt,
                "source_device_id": self.client_id,
                "target_device_id": self.hand.device_id,
                "agent_id": agent_id,
                "folder": self.folder,
                "iat": now - 5,
                "exp": now + 600,
                "jti": f"jti-{task_id}-{attempt}-{time.time_ns()}",
                "scope": {"agent_id": agent_id, "folder": self.folder},
                "epoch": 1,
                "goal_version": 1,
            }
            import hashlib
            import hmac
            mac_key = hashlib.sha256(signing_key).digest()
            sig = hmac.new(mac_key, hand_server.canonical_payload(cred), hashlib.sha256).digest()
            cred["sig_b64"] = hand_server.b64e(sig).rstrip("=")
            wire_cred = hand_server.b64url_e(json.dumps(cred).encode("utf-8"))

            env = {
                "type": "cross_device_tool_call",
                "version": 1,
                "seq": 1,
                "task_id": task_id,
                "agent_id": agent_id,
                "source_device_id": self.client_id,
                "target_device_id": self.hand.device_id,
                "folder": self.folder,
                "action": "run",
                "args": {
                    "credential": wire_cred,
                    "argv": json.dumps(argv if argv is not None else ["agent", agent_id, "go"]),
                    "attempt": attempt,
                    "control": json.dumps({"goal_version": 1, "epoch": 1}),
                },
            }
            hand_server.write_frame(conn, hand_server.seal(session_key, json.dumps(env).encode("utf-8")))

            frames = []
            while True:
                try:
                    raw = hand_server.read_frame(conn, timeout=10)
                except ConnectionError:
                    break
                msg = json.loads(hand_server.open_sealed(session_key, raw).decode("utf-8"))
                frames.append(msg)
                if msg["type"] in ("cross_device_result", "cross_device_error"):
                    break
            return frames

    def test_control_pause_resume_stop_turn_reports(self):
        holder: dict[str, list[dict]] = {}

        def run_bg():
            holder["frames"] = self._call_run("task-ctrl-1", "sleep-agent", attempt="a1")

        t = threading.Thread(target=run_bg, daemon=True)
        t.start()
        deadline = time.time() + 5.0
        while "task-ctrl-1" not in self.hand.processes and time.time() < deadline:
            time.sleep(0.05)
        self.assertIn("task-ctrl-1", self.hand.processes)

        pause_res = self._call_run(
            "task-ctrl-1", "sleep-agent", attempt="a1",
            argv=["__control__", "pause", "op-1"],
        )
        self.assertEqual(pause_res[-1]["type"], "cross_device_result")
        resume_res = self._call_run(
            "task-ctrl-1", "sleep-agent", attempt="a1",
            argv=["__control__", "resume", "op-2"],
        )
        self.assertEqual(resume_res[-1]["type"], "cross_device_result")
        stop_res = self._call_run(
            "task-ctrl-1", "sleep-agent", attempt="a1",
            argv=["__control__", "stop", "op-3"],
        )
        self.assertEqual(stop_res[-1]["type"], "cross_device_result")

        t.join(timeout=5.0)
        self.assertTrue(self.reporter.flush(timeout=3.0))

        sleep_reports = [
            {r["agent"]["agent_id"]: r for r in env["reports"]}["sleep-agent"]
            for env in self.received
        ]
        paused_flags = [r["turn"]["paused"] for r in sleep_reports]
        states = [r["turn"]["state"] for r in sleep_reports]
        self.assertIn(True, paused_flags)
        self.assertIn("running", states)
        self.assertEqual(states[-1], "cancelled")

    def test_step_agent_and_plain_agent_end_to_end(self):
        frames1 = self._call_run("task-step-1", "step-agent", attempt="a1")
        self.assertEqual(frames1[-1]["type"], "cross_device_result")
        self.assertTrue(self.reporter.flush(timeout=3.0))

        step_reports = [
            {r["agent"]["agent_id"]: r for r in env["reports"]}["step-agent"]
            for env in self.received
        ]
        states = [r["turn"]["state"] for r in step_reports]
        self.assertIn("accepted", states)
        self.assertIn("running", states)
        self.assertIn("waiting_blocked", states)
        self.assertEqual(states[-1], "completed")
        percents = [r["progress"]["percent"] for r in step_reports if r["progress"]["percent"] is not None]
        self.assertEqual(percents, [0, 33, 33, 33, 67, 100, 100])

        # 再跑传统 Agent：必须只报状态、全程 percent=None
        start_idx = len(self.received)
        frames2 = self._call_run("task-plain-1", "plain-agent", attempt="a1")
        self.assertEqual(frames2[-1]["type"], "cross_device_result")
        self.assertTrue(self.reporter.flush(timeout=3.0))

        plain_reports = [
            {r["agent"]["agent_id"]: r for r in env["reports"]}["plain-agent"]
            for env in self.received[start_idx:]
        ]
        plain_states = [r["turn"]["state"] for r in plain_reports]
        self.assertEqual(plain_states, ["accepted", "running", "completed"])
        self.assertTrue(all(r["progress"]["percent"] is None for r in plain_reports))
        self.assertTrue(all(r["progress"]["steps_total"] is None for r in plain_reports))


if __name__ == "__main__":
    unittest.main()
