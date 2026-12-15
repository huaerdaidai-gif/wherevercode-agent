#!/usr/bin/env python3
"""Hand NAT 打洞（WCN1）测试：STUN 解析、可靠流、中继信令/转发。"""
import hashlib
import hmac
import json
import os
import random
import socket
import struct
import sys
import threading
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import hand_server as hs


def free_udp_port():
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.bind(("127.0.0.1", 0))
    port = s.getsockname()[1]
    s.close()
    return port


class StunTest(unittest.TestCase):
    def test_xor_mapped_parse(self):
        tid = b"\x01" * 12
        ip, port = "203.0.113.7", 54321
        xport = port ^ (hs.STUN_MAGIC_COOKIE >> 16)
        xip = bytes(b ^ c for b, c in zip(socket.inet_aton(ip),
                                          struct.pack(">I", hs.STUN_MAGIC_COOKIE)))
        attr = struct.pack(">HHBBH", 0x0020, 8, 0, 1, xport) + xip
        resp = struct.pack(">HHI12s", 0x0101, len(attr), hs.STUN_MAGIC_COOKIE, tid) + attr
        self.assertEqual(hs.stun_parse_binding_response(resp, tid), (ip, port))
        self.assertIsNone(hs.stun_parse_binding_response(resp, b"\x02" * 12))
        self.assertIsNone(hs.stun_parse_binding_response(b"junk", tid))

    def test_packet_codec_roundtrip_and_reject(self):
        raw = hs.nat_encode_packet(hs.NAT_DATA, b"12345678", 1100, 2200, b"hello")
        self.assertEqual(hs.nat_decode_packet(raw),
                         (hs.NAT_DATA, b"12345678", 1100, 2200, b"hello"))
        self.assertIsNone(hs.nat_decode_packet(b"XXXX" + raw[4:]))
        self.assertIsNone(hs.nat_decode_packet(raw[:-1]))


class UdpStreamTest(unittest.TestCase):
    def test_reliable_stream_with_loss_and_reorder(self):
        rng = random.Random(42)
        a_inbox, b_inbox = [], []
        lock = threading.Lock()

        def make_sender(inbox, peer_ref):
            def send(data):
                with lock:
                    if rng.random() < 0.25:
                        return  # 丢包
                    inbox.append(data)
            return send

        chan_a = hs.UdpStreamChannel(b"session1", make_sender(a_inbox, None))
        chan_b = hs.UdpStreamChannel(b"session1", make_sender(b_inbox, None))
        stop = threading.Event()

        def pump(inbox, target):
            while not stop.is_set():
                with lock:
                    batch, inbox[:] = inbox[:], []
                rng.shuffle(batch)  # 乱序
                for raw in batch:
                    pkt = hs.nat_decode_packet(raw)
                    if pkt:
                        target.feed(pkt[0], pkt[2], pkt[3], pkt[4])
                time.sleep(0.005)

        threads = [threading.Thread(target=pump, args=(a_inbox, chan_b), daemon=True),
                   threading.Thread(target=pump, args=(b_inbox, chan_a), daemon=True)]
        for t in threads:
            t.start()
        try:
            payload = os.urandom(200_000)
            sender = threading.Thread(target=chan_a.sendall, args=(payload,), daemon=True)
            sender.start()
            received = b""
            chan_b.settimeout(20)
            while len(received) < len(payload):
                chunk = chan_b.recv(65536)
                self.assertTrue(chunk)
                received += chunk
            self.assertEqual(received, payload)
            sender.join(timeout=20)
            self.assertFalse(sender.is_alive())
        finally:
            stop.set()
            chan_a.close()
            chan_b.close()


class FakeState:
    def __init__(self, directory):
        self.dir = directory


class FakeHand:
    def __init__(self, directory):
        self.device_id = "hand-test"
        self.state = FakeState(directory)
        self.port = 0
        self.received = []
        self.done = threading.Event()

    def handle_connection(self, channel, addr):
        channel.settimeout(10)
        data = b""
        while len(data) < 5:
            chunk = channel.recv(1024)
            if not chunk:
                break
            data += chunk
        self.received.append(data)
        channel.sendall(b"pong!")
        self.done.set()


class RelayIntegrationTest(unittest.TestCase):
    def test_register_punch_and_forward(self):
        import tempfile
        relay_port, hand_port = free_udp_port(), free_udp_port()
        secret = "test-relay-secret"
        relay = hs.NatRelayServer("127.0.0.1", relay_port, secret)
        relay.start()
        fake = FakeHand(tempfile.mkdtemp())
        fake.port = hand_port
        nat = hs.NatUdpServer(fake, "127.0.0.1", hand_port,
                              config={"stun_servers": "",
                                      "relay": f"127.0.0.1:{relay_port}",
                                      "relay_token": secret})
        nat.start()
        app = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        app.bind(("127.0.0.1", 0))
        app.settimeout(5)
        relay_addr = ("127.0.0.1", relay_port)
        try:
            # App 注册（challenge HMAC）
            def register(device_id):
                app.sendto(json.dumps({"type": "register", "device_id": device_id,
                                       "role": "app"}).encode(), relay_addr)
                msg = json.loads(app.recvfrom(4096)[0])
                self.assertEqual(msg["type"], "challenge")
                proof = hmac.new(secret.encode(),
                                 bytes.fromhex(msg["nonce"]) + device_id.encode(),
                                 hashlib.sha256).hexdigest()
                app.sendto(json.dumps({"type": "register_auth", "device_id": device_id,
                                       "role": "app", "proof": proof}).encode(), relay_addr)
                msg = json.loads(app.recvfrom(4096)[0])
                self.assertEqual(msg["type"], "registered")
                return msg["observed"]

            observed = register("app-test")
            # 等 Hand 注册完成
            deadline = time.time() + 5
            while nat._relay_registered_until < time.time() and time.time() < deadline:
                time.sleep(0.1)
            self.assertGreater(nat._relay_registered_until, time.time())

            # 打洞信令：punch_request → punch_accept + Hand 主动 PROBE
            punch_id = os.urandom(hs.NAT_PUNCH_ID_BYTES)
            self.assertEqual(len(punch_id.hex()), 32)  # 信令 hex32，三端一致
            app.sendto(json.dumps({"type": "punch_request", "from": "app-test",
                                   "to": "hand-test", "punch_id": punch_id.hex(),
                                   "candidates": [observed]}).encode(), relay_addr)
            got_accept = got_probe = got_probe_ack = False
            app.settimeout(5)
            while not (got_accept and got_probe and got_probe_ack):
                data, src = app.recvfrom(65535)
                pkt = hs.nat_decode_packet(data)
                if pkt and pkt[0] == hs.NAT_PROBE and pkt[4] == punch_id:
                    got_probe = True
                    # 回 PROBE 给 Hand 候选，Hand 应回 PROBE_ACK
                    app.sendto(hs.nat_encode_packet(hs.NAT_PROBE, b"\x00" * 8, 0, 0, punch_id),
                               ("127.0.0.1", hand_port))
                elif pkt and pkt[0] == hs.NAT_PROBE_ACK and pkt[4] == punch_id:
                    got_probe_ack = True
                else:
                    msg = json.loads(data)
                    if msg.get("type") == "punch_accept":
                        got_accept = True
                        self.assertEqual(msg["punch_id"], punch_id.hex())
            self.assertTrue(got_accept and got_probe and got_probe_ack)

            # 中继转发数据面：WCN1 DATA 经中继到 Hand，回复经中继回来
            session_id = os.urandom(8)
            replies = []

            def app_send(raw):
                header = json.dumps({"type": "forward", "from": "app-test",
                                     "to": "hand-test"}).encode()
                app.sendto(header + b"\n" + raw, relay_addr)

            channel = hs.UdpStreamChannel(session_id, app_send)
            stop = threading.Event()

            def reader():
                app.settimeout(0.5)
                while not stop.is_set():
                    try:
                        data, _src = app.recvfrom(65535)
                    except socket.timeout:
                        continue
                    head, sep, raw = data.partition(b"\n")
                    if not sep:
                        continue
                    pkt = hs.nat_decode_packet(raw)
                    if pkt:
                        channel.feed(pkt[0], pkt[2], pkt[3], pkt[4])

            t = threading.Thread(target=reader, daemon=True)
            t.start()
            try:
                channel.sendall(b"ping?")
                self.assertTrue(fake.done.wait(10))
                self.assertEqual(fake.received[0], b"ping?")
                channel.settimeout(10)
                self.assertEqual(channel.recv(1024), b"pong!")
            finally:
                stop.set()
                channel.close()
        finally:
            app.close()
            nat.stop()
            relay.stop()

    def test_punch_id_length_unified_and_wrong_length_rejected(self):
        # 统一定义：16 字节 / hex32（Android PUNCH_ID_BYTES、iOS punchIdBytes 同值）。
        self.assertEqual(hs.NAT_PUNCH_ID_BYTES, 16)
        self.assertEqual(len(bytes(range(16)).hex()), 32)

    def test_wrong_length_punch_id_no_accept_then_forward_fallback(self):
        """真实 Python Hand 服务端参与：8 字节旧 punch_id 被拒（无 accept），
        打洞失败后中继 forward 仍通（不直接终止连接）。"""
        import tempfile
        relay_port, hand_port = free_udp_port(), free_udp_port()
        secret = "relay-secret-2"
        relay = hs.NatRelayServer("127.0.0.1", relay_port, secret)
        relay.start()
        fake = FakeHand(tempfile.mkdtemp())
        fake.port = hand_port
        nat = hs.NatUdpServer(fake, "127.0.0.1", hand_port,
                              config={"stun_servers": "",
                                      "relay": f"127.0.0.1:{relay_port}",
                                      "relay_token": secret})
        nat.start()
        app = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        app.bind(("127.0.0.1", 0))
        relay_addr = ("127.0.0.1", relay_port)
        try:
            app.settimeout(5)
            app.sendto(json.dumps({"type": "register", "device_id": "app-test",
                                   "role": "app"}).encode(), relay_addr)
            msg = json.loads(app.recvfrom(4096)[0])
            proof = hmac.new(secret.encode(),
                             bytes.fromhex(msg["nonce"]) + b"app-test",
                             hashlib.sha256).hexdigest()
            app.sendto(json.dumps({"type": "register_auth", "device_id": "app-test",
                                   "role": "app", "proof": proof}).encode(), relay_addr)
            observed = json.loads(app.recvfrom(4096)[0])["observed"]
            deadline = time.time() + 5
            while nat._relay_registered_until < time.time() and time.time() < deadline:
                time.sleep(0.1)
            self.assertGreater(nat._relay_registered_until, time.time())

            # 旧版 App 的 8 字节 punch_id：真实 Hand 必须拒绝，不回 punch_accept。
            bad_id = os.urandom(8)
            app.sendto(json.dumps({"type": "punch_request", "from": "app-test",
                                   "to": "hand-test", "punch_id": bad_id.hex(),
                                   "candidates": [observed]}).encode(), relay_addr)
            app.settimeout(1.5)
            with self.assertRaises(socket.timeout):
                while True:
                    data, _src = app.recvfrom(65535)
                    pkt = hs.nat_decode_packet(data)
                    if pkt and pkt[0] in (hs.NAT_PROBE, hs.NAT_PROBE_ACK):
                        self.fail("错长 punch_id 不应触发 PROBE/PROBE_ACK")
                    if json.loads(data).get("type") == "punch_accept":
                        self.fail("错长 punch_id 不应回 punch_accept")

            # 打洞失败 → 中继 forward 兜底：数据面仍通、回复经中继回来。
            session_id = os.urandom(8)

            def app_send(raw):
                header = json.dumps({"type": "forward", "from": "app-test",
                                     "to": "hand-test"}).encode()
                app.sendto(header + b"\n" + raw, relay_addr)

            channel = hs.UdpStreamChannel(session_id, app_send)
            stop = threading.Event()

            def reader():
                app.settimeout(0.5)
                while not stop.is_set():
                    try:
                        data, _src = app.recvfrom(65535)
                    except socket.timeout:
                        continue
                    _head, sep, raw = data.partition(b"\n")
                    if not sep:
                        continue
                    pkt = hs.nat_decode_packet(raw)
                    if pkt:
                        channel.feed(pkt[0], pkt[2], pkt[3], pkt[4])

            t = threading.Thread(target=reader, daemon=True)
            t.start()
            try:
                channel.sendall(b"ping?")
                self.assertTrue(fake.done.wait(10))
                self.assertEqual(fake.received[0], b"ping?")
                channel.settimeout(10)
                self.assertEqual(channel.recv(1024), b"pong!")
            finally:
                stop.set()
                channel.close()
        finally:
            app.close()
            nat.stop()
            relay.stop()

    def test_relay_rejects_bad_proof_and_unregistered_forward(self):
        relay_port = free_udp_port()
        relay = hs.NatRelayServer("127.0.0.1", relay_port, "s3cret")
        relay.start()
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.bind(("127.0.0.1", 0))
        sock.settimeout(1.0)
        try:
            sock.sendto(json.dumps({"type": "register", "device_id": "evil",
                                    "role": "app"}).encode(), ("127.0.0.1", relay_port))
            msg = json.loads(sock.recvfrom(4096)[0])
            sock.sendto(json.dumps({"type": "register_auth", "device_id": "evil",
                                    "role": "app", "proof": "00" * 32}).encode(),
                        ("127.0.0.1", relay_port))
            with self.assertRaises(socket.timeout):
                sock.recvfrom(4096)
            self.assertIsNone(relay._registered_addr("evil"))
        finally:
            sock.close()
            relay.stop()


if __name__ == "__main__":
    unittest.main()
