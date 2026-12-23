"""Local-fixture tests: generated test-only VLESS+REALITY parameters,
config invariants, loopback guard, and a fake SOCKS5 sidecar proving
the node route end to end through the CONNECT gateway (the real
shoes/leaf/Xray binary run stays NOT_RUN until a core is available).
"""
import base64
import json
import os
import socket
import stat
import tempfile
import threading
import unittest

from gateway_b1 import ConnectGateway, DirectUpstream, GatewayConfig, Socks5Upstream
from gateway_b1_fixture import (
    FLOW, TEST_ONLY_MARKER, _x25519, generate_params, render_client_config,
    render_server_config, validate_params, write_fixture,
)


class X25519Test(unittest.TestCase):
    def test_rfc7748_vector(self):
        # RFC 7748 section 6.1 Alice keypair (base point u=9).
        alice_priv = bytes.fromhex(
            "77076d0a7318a57d3c16c17251b26645"
            "df4c2f87ebc0992ab177fba51db92c2a")
        alice_pub = bytes.fromhex(
            "8520f0098930a754748b7ddcb43ef75a"
            "0dbf3a0d26381af4eba4a98eaa9b4e6a")
        self.assertEqual(_x25519(alice_priv), alice_pub)


class FixtureParamsTest(unittest.TestCase):
    def test_generated_params_validate_and_are_fresh(self):
        a, b = generate_params(), generate_params()
        validate_params(a)
        self.assertNotEqual(a.uuid, b.uuid)
        self.assertNotEqual(a.private_key, b.private_key)
        self.assertEqual(a.marker, TEST_ONLY_MARKER)

    def test_public_key_matches_private(self):
        params = generate_params()
        private = base64.urlsafe_b64decode(
            params.private_key + "=" * (-len(params.private_key) % 4))
        public = base64.urlsafe_b64decode(
            params.public_key + "=" * (-len(params.public_key) % 4))
        self.assertEqual(_x25519(private), public)

    def test_server_config_shape(self):
        params = generate_params()
        cfg = render_server_config(params)
        inbound = cfg["inbounds"][0]
        self.assertEqual(inbound["listen"], "127.0.0.1")
        self.assertEqual(inbound["protocol"], "vless")
        client = inbound["settings"]["clients"][0]
        self.assertEqual(client["flow"], FLOW)
        reality = inbound["streamSettings"]["realitySettings"]
        self.assertEqual(reality["serverNames"], [params.server_name])
        self.assertEqual(reality["shortIds"], [params.short_id])
        self.assertIn(TEST_ONLY_MARKER, cfg["_comment"])

    def test_client_config_shape(self):
        params = generate_params()
        cfg = render_client_config(params)
        self.assertEqual(cfg["inbounds"][0]["listen"], "127.0.0.1")
        self.assertEqual(cfg["inbounds"][0]["protocol"], "socks")
        vnext = cfg["outbounds"][0]["settings"]["vnext"][0]
        self.assertEqual(vnext["address"], "127.0.0.1")
        self.assertEqual(vnext["users"][0]["flow"], FLOW)
        reality = cfg["outbounds"][0]["streamSettings"]["realitySettings"]
        self.assertEqual(reality["publicKey"], params.public_key)
        self.assertEqual(reality["shortId"], params.short_id)

    def test_loopback_guard_refuses_public_hosts(self):
        params = generate_params()
        with self.assertRaises(ValueError):
            render_server_config(params, listen_host="0.0.0.0")
        with self.assertRaises(ValueError):
            render_client_config(params, server_host="203.0.113.7")
        with self.assertRaises(ValueError):
            render_client_config(params, server_host="example.com")

    def test_write_fixture_mode_600_and_no_private_key_in_params(self):
        params = generate_params()
        with tempfile.TemporaryDirectory() as tmp:
            paths = write_fixture(tmp, params)
            for path in paths.values():
                self.assertEqual(stat.S_IMODE(os.stat(path).st_mode), 0o600)
            with open(paths["params.json"], encoding="utf-8") as fh:
                saved = json.load(fh)
            self.assertNotIn("private_key", saved)
            self.assertEqual(saved["flow"], FLOW)


def _recv_exact(conn, count):
    data = b""
    while len(data) < count:
        chunk = conn.recv(count - len(data))
        if not chunk:
            raise OSError("closed early")
        data += chunk
    return data


class FakeSidecarNodeRouteTest(unittest.TestCase):
    """CONNECT -> route=node -> Socks5Upstream -> fake sidecar that
    records the domain (ATYP=domain, far-end DNS) and relays to a
    local echo target. Stands in for the shoes/leaf/Xray sidecar
    until a real core binary is available."""

    def test_node_route_through_fake_sidecar(self):
        echo = socket.socket()
        echo.bind(("127.0.0.1", 0))
        echo.listen(5)
        echo_port = echo.getsockname()[1]

        def echo_loop():
            while True:
                try:
                    conn, _ = echo.accept()
                except OSError:
                    return
                data = conn.recv(4096)
                conn.sendall(b"echo:" + data)
                conn.close()

        threading.Thread(target=echo_loop, daemon=True).start()

        seen = {}
        sidecar = socket.socket()
        sidecar.bind(("127.0.0.1", 0))
        sidecar.listen(1)
        sidecar_port = sidecar.getsockname()[1]

        def sidecar_loop():
            conn, _ = sidecar.accept()
            assert _recv_exact(conn, 3) == b"\x05\x01\x00"
            conn.sendall(b"\x05\x00")
            head = _recv_exact(conn, 4)
            seen["atyp"] = head[3]
            length = _recv_exact(conn, 1)[0]
            seen["host"] = _recv_exact(conn, length).decode()
            seen["port"] = int.from_bytes(_recv_exact(conn, 2), "big")
            conn.sendall(b"\x05\x00\x00\x01\x7f\x00\x00\x01\x00\x00")
            target = socket.create_connection(("127.0.0.1", echo_port))
            data = conn.recv(4096)
            target.sendall(data)
            conn.sendall(target.recv(4096))
            target.close()
            conn.close()

        threading.Thread(target=sidecar_loop, daemon=True).start()

        logs, protected = [], []
        gateway = ConnectGateway(
            GatewayConfig(auth_user="u", auth_password="p",
                          protect=protected.append, log=logs.append),
            direct=DirectUpstream(),
            node=Socks5Upstream("127.0.0.1", sidecar_port))
        gateway.start()
        try:
            import base64 as b64
            token = b64.b64encode(b"u:p").decode()
            sock = socket.create_connection(("127.0.0.1", gateway.port),
                                            timeout=5)
            sock.sendall(
                ("CONNECT example.com:443 HTTP/1.1\r\n"
                 "Host: example.com:443\r\n"
                 f"Proxy-Authorization: Basic {token}\r\n\r\n").encode())
            response = b""
            while b"\r\n\r\n" not in response:
                response += sock.recv(4096)
            self.assertIn(b"200", response.split(b"\r\n")[0])
            sock.sendall(b"ping-node")
            self.assertEqual(sock.recv(4096), b"echo:ping-node")
            sock.close()
        finally:
            gateway.stop()
            sidecar.close()
            echo.close()
        self.assertEqual(seen, {"atyp": 3, "host": "example.com",
                                "port": 443})
        self.assertTrue(protected, "protect(fd) must fire on node dial")
        self.assertTrue(any("route=node" in line and "ok" in line
                            for line in logs))


if __name__ == "__main__":
    unittest.main()
