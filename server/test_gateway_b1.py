import base64
import socket
import threading
import unittest

from gateway_b1 import (
    ConnectGateway, DirectUpstream, GatewayConfig, NodeParamsMissing,
    NodeUpstream, RoutePolicy, Socks5Upstream,
)


class RoutePolicyTest(unittest.TestCase):
    def setUp(self):
        self.policy = RoutePolicy()

    def test_bypass(self):
        for host in ("127.0.0.1", "::1", "localhost", "100.64.1.2",
                     "100.127.255.1", "10.0.0.5", "10.255.0.1",
                     "box.tail1234.ts.net", "v5.cococolo.xyz"):
            self.assertEqual(self.policy.decide(host), "bypass", host)

    def test_doubao_direct(self):
        for host in ("doubao.com", "www.doubao.com", "api.doubao.cn"):
            self.assertEqual(self.policy.decide(host), "doubao-direct", host)

    def test_rest_goes_node_no_add_direct(self):
        for host in ("example.com", "chatgpt.com", "8.8.8.8",
                     "100.128.0.1", "172.16.0.1", "192.168.1.1",
                     "notdoubao.com", "doubao.com.evil.example"):
            self.assertEqual(self.policy.decide(host), "node", host)


def _echo_server():
    srv = socket.socket()
    srv.bind(("127.0.0.1", 0))
    srv.listen(5)

    def loop():
        while True:
            try:
                conn, _ = srv.accept()
            except OSError:
                return
            data = conn.recv(4096)
            conn.sendall(b"echo:" + data)
            conn.close()

    threading.Thread(target=loop, daemon=True).start()
    return srv, srv.getsockname()[1]


class GatewayTest(unittest.TestCase):
    def setUp(self):
        self.logs = []
        self.protected = []
        self.echo, self.echo_port = _echo_server()
        config = GatewayConfig(auth_user="u", auth_password="p",
                               protect=self.protected.append,
                               log=self.logs.append)
        self.gateway = ConnectGateway(config, DirectUpstream(), NodeUpstream())
        self.gateway.start()

    def tearDown(self):
        self.gateway.stop()
        self.echo.close()

    def _connect(self, target, auth=None):
        sock = socket.create_connection(("127.0.0.1", self.gateway.port), timeout=5)
        lines = [f"CONNECT {target} HTTP/1.1", f"Host: {target}"]
        if auth:
            token = base64.b64encode(auth.encode()).decode()
            lines.append(f"Proxy-Authorization: Basic {token}")
        sock.sendall(("\r\n".join(lines) + "\r\n\r\n").encode())
        response = b""
        while b"\r\n\r\n" not in response:
            chunk = sock.recv(4096)
            if not chunk:
                break
            response += chunk
        return sock, response

    def test_407_without_auth(self):
        sock, response = self._connect(f"127.0.0.1:{self.echo_port}")
        self.assertIn(b"407", response.split(b"\r\n")[0])
        self.assertIn(b"Proxy-Authenticate", response)
        sock.close()

    def test_407_wrong_auth(self):
        sock, response = self._connect(f"127.0.0.1:{self.echo_port}", "u:wrong")
        self.assertIn(b"407", response.split(b"\r\n")[0])
        sock.close()

    def test_bypass_tunnel_and_protect(self):
        sock, response = self._connect(f"127.0.0.1:{self.echo_port}", "u:p")
        self.assertIn(b"200", response.split(b"\r\n")[0])
        sock.sendall(b"ping")
        self.assertEqual(sock.recv(4096), b"echo:ping")
        sock.close()
        self.assertTrue(self.protected, "protect(fd) must be invoked")
        self.assertTrue(any("route=bypass" in line for line in self.logs))

    def test_node_route_fails_closed_without_params(self):
        sock, response = self._connect("example.com:443", "u:p")
        self.assertIn(b"502", response.split(b"\r\n")[0])
        sock.close()
        self.assertTrue(any("route=node" in line and "NodeParamsMissing" in line
                            for line in self.logs))

    def test_non_connect_rejected(self):
        sock = socket.create_connection(("127.0.0.1", self.gateway.port), timeout=5)
        sock.sendall(b"GET http://example.com/ HTTP/1.1\r\nHost: example.com\r\n\r\n")
        self.assertIn(b"405", sock.recv(4096).split(b"\r\n")[0])
        sock.close()


class Socks5UpstreamTest(unittest.TestCase):
    def test_domain_passed_through_for_far_end_dns(self):
        seen = {}
        srv = socket.socket()
        srv.bind(("127.0.0.1", 0))
        srv.listen(1)
        port = srv.getsockname()[1]

        def fake_socks():
            conn, _ = srv.accept()
            assert conn.recv(3) == b"\x05\x01\x00"
            conn.sendall(b"\x05\x00")
            head = conn.recv(4)
            seen["atyp"] = head[3]
            length = conn.recv(1)[0]
            seen["host"] = conn.recv(length).decode()
            seen["port"] = int.from_bytes(conn.recv(2), "big")
            conn.sendall(b"\x05\x00\x00\x01\x7f\x00\x00\x01\x00\x00")
            conn.sendall(b"hello")
            conn.close()

        threading.Thread(target=fake_socks, daemon=True).start()
        protected = []
        sock = Socks5Upstream("127.0.0.1", port).dial(
            "example.com", 443, protected.append)
        self.assertEqual(sock.recv(5), b"hello")
        sock.close()
        srv.close()
        self.assertEqual(seen, {"atyp": 3, "host": "example.com", "port": 443})
        self.assertTrue(protected)


class NodeUpstreamTest(unittest.TestCase):
    def test_missing_params_raise(self):
        with self.assertRaises(NodeParamsMissing):
            NodeUpstream().dial("example.com", 443, lambda fd: None)


if __name__ == "__main__":
    unittest.main()
