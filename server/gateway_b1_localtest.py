"""Local VLESS+REALITY+Vision verification with a shoes core (B1).

Test-only: generates a fresh UUID + REALITY keypair at runtime via the
shoes binary, starts a shoes VLESS+REALITY+Vision server on loopback
and a shoes client (SOCKS5 inbound -> REALITY outbound to 127.0.0.1),
then drives this repo's CONNECT gateway through Socks5Upstream.
Generated secrets live only in a temp dir (0600) and are deleted on
exit; they are never a production node. Real exit location is out of
scope and reported as-is.

Usage: python3 gateway_b1_localtest.py --shoes /path/to/shoes
"""
from __future__ import annotations

import argparse
import base64
import os
import re
import socket
import ssl
import subprocess
import sys
import tempfile
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from gateway_b1 import ConnectGateway, DirectUpstream, GatewayConfig, Socks5Upstream

SERVER_PORT = 18443
SOCKS_PORT = 11080
SNI = "www.google.com"
SHORT_ID = "0123456789abcdef"


def _gen(shoes: str, *args: str) -> str:
    out = subprocess.run([shoes, *args], capture_output=True, text=True,
                         timeout=30, check=True).stdout
    return out


def _wait_port(port: int, timeout: float = 10.0) -> None:
    deadline = time.time() + timeout
    while time.time() < deadline:
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=1):
                return
        except OSError:
            time.sleep(0.2)
    raise RuntimeError(f"port {port} never listened")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--shoes", required=True)
    args = parser.parse_args()
    shoes = os.path.abspath(args.shoes)
    version = subprocess.run([shoes, "--version"], capture_output=True,
                             text=True, timeout=30).stdout.strip()
    print(f"core: {version}")
    keys = _gen(shoes, "generate-reality-keypair")
    private = re.search(r"private key:\s*(\S+)", keys).group(1)
    public = re.search(r"public key:\s*(\S+)", keys).group(1)
    uuid = re.search(r"User ID:\s*(\S+)",
                     _gen(shoes, "generate-vless-user-id")).group(1)
    print("test-only params generated at runtime (not printed, not saved to git)")

    server_yaml = f"""- address: "127.0.0.1:{SERVER_PORT}"
  protocol:
    type: tls
    reality_targets:
      "{SNI}":
        private_key: "{private}"
        short_ids: ["{SHORT_ID}"]
        dest: "localhost:18444"
        vision: true
        protocol:
          type: vless
          user_id: "{uuid}"
          udp_enabled: true
"""
    client_yaml = f"""- address: "127.0.0.1:{SOCKS_PORT}"
  protocol:
    type: socks
  rules:
    - masks: "0.0.0.0/0"
      action: allow
      client_chain:
        address: "127.0.0.1:{SERVER_PORT}"
        protocol:
          type: reality
          public_key: "{public}"
          short_id: "{SHORT_ID}"
          sni_hostname: "{SNI}"
          vision: true
          protocol:
            type: vless
            user_id: "{uuid}"
"""
    procs = []
    logs = []
    protected = []
    # Sandbox egress is HTTP-proxy-only: direct TLS to a public dest is
    # intercepted, so the REALITY dest is a local TLS server presenting
    # a self-signed cert for the SNI (test-only), and the tunnel target
    # is a local TLS echo on this host's non-loopback address (which
    # routes via node). Real exit location remains NOT_RUN.
    import threading as _threading
    # REALITY requires a hostname destination; this host's own hostname
    # resolves to loopback locally but is not a bypass name, so the
    # gateway routes it via node while the tunnel stays on-box.
    local_ip = socket.gethostname()  # resolves on-box; not a bypass name, routes via node
    print(f"local target ip: {local_ip} (route=node expected)")
    with tempfile.TemporaryDirectory(prefix="b1-localnode-") as tmp:
        for name, text in (("server.yaml", server_yaml),
                           ("client.yaml", client_yaml)):
            path = os.path.join(tmp, name)
            with open(path, "w") as fh:
                fh.write(text)
            os.chmod(path, 0o600)
            check = subprocess.run([shoes, "check", path], capture_output=True,
                                   text=True, timeout=30)
            print(f"shoes check {name}: exit={check.returncode} "
                  f"{(check.stdout + check.stderr).strip()[:200]}")
            if check.returncode != 0:
                return 1
        # local REALITY dest + tunnel target (self-signed, test-only)
        subprocess.run(
            ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
             "-keyout", os.path.join(tmp, "key.pem"),
             "-out", os.path.join(tmp, "cert.pem"), "-days", "1",
             "-subj", f"/CN={SNI}", "-addext", f"subjectAltName=DNS:{SNI}"],
            capture_output=True, timeout=30, check=True)
        dest_ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        dest_ctx.load_cert_chain(os.path.join(tmp, "cert.pem"),
                                 os.path.join(tmp, "key.pem"))
        dest_ctx.minimum_version = ssl.TLSVersion.TLSv1_3
        dest_srv = socket.socket(); dest_srv.setsockopt(
            socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        dest_srv.bind(("127.0.0.1", 18444)); dest_srv.listen(5)
        target_srv = socket.socket(); target_srv.setsockopt(
            socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        target_srv.bind(("0.0.0.0", 18445)); target_srv.listen(5)
        seen_source = []
        def _serve(srv, ctx, reply):
            while True:
                try:
                    conn, addr = srv.accept()
                except OSError:
                    return
                seen_source.append(addr[0])
                def _one(c=conn):
                    try:
                        tls = ctx.wrap_socket(c, server_side=True)
                        data = tls.recv(65536)
                        if reply and data:
                            tls.sendall(b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
                        tls.close()
                    except (OSError, ssl.SSLError):
                        pass
                _threading.Thread(target=_one, daemon=True).start()
        _threading.Thread(target=_serve, args=(dest_srv, dest_ctx, False),
                          daemon=True).start()
        _threading.Thread(target=_serve, args=(target_srv, dest_ctx, True),
                          daemon=True).start()
        try:
            for name in ("server.yaml", "client.yaml"):
                log = open(os.path.join(tmp, name + ".log"), "w")
                procs.append(subprocess.Popen(
                    [shoes, os.path.join(tmp, name)],
                    stdout=log, stderr=subprocess.STDOUT))
            _wait_port(SERVER_PORT)
            _wait_port(SOCKS_PORT)
            print(f"local node up: reality server 127.0.0.1:{SERVER_PORT} "
                  f"vision=true, client socks 127.0.0.1:{SOCKS_PORT}")

            gateway = ConnectGateway(
                GatewayConfig(auth_user="u", auth_password="test-only",
                              protect=protected.append, log=logs.append),
                direct=DirectUpstream(),
                node=Socks5Upstream("127.0.0.1", SOCKS_PORT))
            gateway.start()
            try:
                def connect(target, auth=None):
                    sock = socket.create_connection(
                        ("127.0.0.1", gateway.port), timeout=15)
                    lines = [f"CONNECT {target} HTTP/1.1", f"Host: {target}"]
                    if auth:
                        token = base64.b64encode(auth.encode()).decode()
                        lines.append(f"Proxy-Authorization: Basic {token}")
                    sock.sendall(("\r\n".join(lines) + "\r\n\r\n").encode())
                    resp = b""
                    while b"\r\n\r\n" not in resp:
                        chunk = sock.recv(4096)
                        if not chunk:
                            break
                        resp += chunk
                    return sock, resp

                sock, resp = connect("example.com:443")
                print("no-auth ->", resp.split(b"\r\n")[0].decode())
                assert b"407" in resp.split(b"\r\n")[0]
                sock.close()

                # Node route through local REALITY+Vision, inner TLS
                sock, resp = connect(f"{local_ip}:18445", "u:test-only")
                print(f"auth {local_ip}:18445 via local node ->",
                      resp.split(b"\r\n")[0].decode())
                assert b"200" in resp.split(b"\r\n")[0]
                ctx = ssl._create_unverified_context()
                tls = ctx.wrap_socket(sock, server_hostname=SNI)
                print(f"inner TLS: {tls.version()} cipher={tls.cipher()[0]} "
                      "(self-signed local target, test-only)")
                tls.sendall(b"GET / HTTP/1.1\r\nHost: local\r\n"
                            b"Connection: close\r\n\r\n")
                body = tls.recv(65536)
                print("inner HTTPS status:", body.split(b"\r\n")[0].decode())
                assert b"200" in body.split(b"\r\n")[0]
                tls.close()
                print(f"tunnel target saw source ip: {seen_source[-1]} "
                      "(local egress; real exit NOT_RUN)")
            finally:
                gateway.stop()
            print("protect(fd) calls:", len(protected))
            for line in logs:
                print("gateway:", line)
            assert protected, "protect(fd) must fire on node dial"
            print("LOCAL NODE TEST PASS")
            return 0
        except BaseException:
            for name in ("server.yaml.log", "client.yaml.log"):
                try:
                    print(name, open(os.path.join(tmp, name)).read()[-3000:])
                except OSError:
                    pass
            for line in logs:
                print("gateway:", line)
            raise
        finally:
            for proc in procs:
                proc.terminate()
            for proc in procs:
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()


if __name__ == "__main__":
    raise SystemExit(main())
