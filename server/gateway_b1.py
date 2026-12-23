"""Gateway stage B1 kernel (desktop CLI, no secrets, no node params).

Scope of this module (task e087ac1f, no-key part only):
- HTTP CONNECT inbound on loopback with 407 Proxy-Authorization (Basic).
- Routing: loopback / 100.64.0.0/10 / 10.0.0.0/8 / *.ts.net / platform
  hosts bypass direct; Doubao direct; everything else via node upstream.
  There is deliberately NO addDirect-style fallback: when the node
  upstream is unavailable the request fails closed (502), never direct.
- Replaceable upstream interface: any object with
  ``dial(host, port, protect) -> socket``. ``DirectUpstream`` dials the
  system network; ``Socks5Upstream`` dials through a local SOCKS5 inbound
  (e.g. a leaf/shoes/Xray core running beside this process) and passes
  the destination *domain* through (ATYP=domain) so DNS is resolved at
  the far end, never pinned locally. ``NodeUpstream`` is the placeholder
  for the VLESS+REALITY node: node parameters arrive via a secure
  channel only, so without them it raises ``NodeParamsMissing``.
- ``protect(fd)`` callback hook: invoked with the raw fd of every
  outbound socket before connect, so an Android VpnService host can
  protect() it later. Desktop default is a no-op.

No credentials, node addresses or keys live in this file or its logs.
"""
from __future__ import annotations

import argparse
import base64
import hmac
import ipaddress
import select
import socket
import sys
import threading
from dataclasses import dataclass, field
from typing import Callable, Optional, Protocol

ProtectFn = Callable[[int], None]


def _noop_protect(fd: int) -> None:
    return None


class NodeParamsMissing(RuntimeError):
    """Node upstream requested but no node parameters were supplied."""


class Upstream(Protocol):
    name: str

    def dial(self, host: str, port: int, protect: ProtectFn) -> socket.socket:
        ...


class DirectUpstream:
    name = "direct"

    def dial(self, host: str, port: int, protect: ProtectFn) -> socket.socket:
        # Resolve only for direct/bypass destinations. Node-routed
        # destinations must keep their domain for far-end resolution.
        infos = socket.getaddrinfo(host, port, type=socket.SOCK_STREAM)
        last: Optional[OSError] = None
        for family, socktype, proto, _canon, sockaddr in infos:
            sock = socket.socket(family, socktype, proto)
            try:
                protect(sock.fileno())
                sock.settimeout(10)
                sock.connect(sockaddr)
                sock.settimeout(None)
                return sock
            except OSError as exc:  # try next address
                last = exc
                sock.close()
        raise OSError(f"direct dial {host}:{port} failed: {last}")


class Socks5Upstream:
    """Dial via a local SOCKS5 inbound (leaf/shoes/Xray core sidecar).

    The destination is sent as ATYP=domain for hostnames so DNS stays
    at the far end. No username/password auth to the sidecar: it must
    listen on loopback only.
    """

    name = "socks5"

    def __init__(self, proxy_host: str = "127.0.0.1", proxy_port: int = 1080):
        self.proxy_host = proxy_host
        self.proxy_port = proxy_port

    def dial(self, host: str, port: int, protect: ProtectFn) -> socket.socket:
        # protect(fd) MUST run on the unconnected fd, before connect():
        # on Android VpnService a socket connected before protect() can be
        # captured by the VPN and loop back into the proxy. So create the
        # socket explicitly (never socket.create_connection, which connects
        # first), protect it, then settimeout/connect. Any failure closes
        # the socket.
        sock: Optional[socket.socket] = None
        last: Optional[OSError] = None
        infos = socket.getaddrinfo(
            self.proxy_host, self.proxy_port, type=socket.SOCK_STREAM)
        for family, socktype, proto, _canon, sockaddr in infos:
            candidate = socket.socket(family, socktype, proto)
            try:
                protect(candidate.fileno())
                candidate.settimeout(10)
                candidate.connect(sockaddr)
            except OSError as exc:  # try next address
                last = exc
                candidate.close()
                continue
            except BaseException:
                candidate.close()
                raise
            sock = candidate
            break
        if sock is None:
            raise OSError(
                f"socks5 dial {self.proxy_host}:{self.proxy_port} "
                f"failed: {last}")
        try:
            sock.sendall(b"\x05\x01\x00")
            greeting = _recv_exact(sock, 2)
            if greeting != b"\x05\x00":
                raise OSError(f"socks5 greeting rejected: {greeting!r}")
            try:
                ip = ipaddress.ip_address(host)
            except ValueError:
                encoded = host.encode("idna")
                if len(encoded) > 255:
                    raise OSError("destination hostname too long")
                request = b"\x05\x01\x00\x03" + bytes([len(encoded)]) + encoded
            else:
                if ip.version == 4:
                    request = b"\x05\x01\x00\x01" + ip.packed
                else:
                    request = b"\x05\x01\x00\x04" + ip.packed
            request += port.to_bytes(2, "big")
            sock.sendall(request)
            head = _recv_exact(sock, 4)
            if head[0] != 0x05 or head[1] != 0x00:
                raise OSError(f"socks5 connect refused: rep={head[1]}")
            atyp = head[3]
            if atyp == 0x01:
                _recv_exact(sock, 4 + 2)
            elif atyp == 0x03:
                length = _recv_exact(sock, 1)[0]
                _recv_exact(sock, length + 2)
            elif atyp == 0x04:
                _recv_exact(sock, 16 + 2)
            else:
                raise OSError(f"socks5 bad atyp {atyp}")
            sock.settimeout(None)
            return sock
        except BaseException:
            sock.close()
            raise


class NodeUpstream:
    """VLESS+REALITY node placeholder.

    Real node parameters (server, port, UUID, REALITY public key,
    short id, SNI, flow) are delivered through a secure channel and
    stored in Keystore/Keychain by the host app. They are never read
    from this repository, chat or logs. Until a core (shoes/leaf/Xray)
    is wired behind the Upstream interface with those parameters,
    dialing raises NodeParamsMissing and the inbound fails closed.
    """

    name = "node"

    def dial(self, host: str, port: int, protect: ProtectFn) -> socket.socket:
        raise NodeParamsMissing(
            "node parameters not supplied (secure channel only); "
            "refusing to fall back to direct"
        )


def _recv_exact(sock: socket.socket, count: int) -> bytes:
    data = b""
    while len(data) < count:
        chunk = sock.recv(count - len(data))
        if not chunk:
            raise OSError("connection closed early")
        data += chunk
    return data


@dataclass
class RoutePolicy:
    platform_suffixes: tuple = ("cococolo.xyz",)
    doubao_suffixes: tuple = ("doubao.com", "doubao.cn")
    bypass_suffixes: tuple = ("ts.net",)

    def decide(self, host: str) -> str:
        """Return 'bypass' | 'doubao-direct' | 'node'."""
        h = host.strip().strip("[]").lower().rstrip(".")
        if h in ("localhost",) or h.endswith(".localhost"):
            return "bypass"
        try:
            ip = ipaddress.ip_address(h)
        except ValueError:
            ip = None
        if ip is not None:
            if ip.is_loopback:
                return "bypass"
            if ip in ipaddress.ip_network("100.64.0.0/10"):
                return "bypass"
            if ip in ipaddress.ip_network("10.0.0.0/8"):
                return "bypass"
            return "node"
        for suffix in self.bypass_suffixes:
            if h == suffix or h.endswith("." + suffix):
                return "bypass"
        for suffix in self.platform_suffixes:
            if h == suffix or h.endswith("." + suffix):
                return "bypass"
        for suffix in self.doubao_suffixes:
            if h == suffix or h.endswith("." + suffix):
                return "doubao-direct"
        return "node"


@dataclass
class GatewayConfig:
    listen_host: str = "127.0.0.1"
    listen_port: int = 0
    auth_user: Optional[str] = None
    auth_password: Optional[str] = None  # runtime only, never logged
    policy: RoutePolicy = field(default_factory=RoutePolicy)
    protect: ProtectFn = _noop_protect
    log: Callable[[str], None] = lambda line: print(line, flush=True)


class ConnectGateway:
    """Loopback HTTP CONNECT inbound. Fail-closed, no direct fallback."""

    def __init__(self, config: GatewayConfig, direct: Upstream, node: Upstream):
        self.config = config
        self.direct = direct
        self.node = node
        self._server: Optional[socket.socket] = None
        self._stopping = threading.Event()
        self.counters = {"connect": 0, "auth_rejected": 0, "failed": 0}

    @property
    def port(self) -> int:
        assert self._server is not None
        return self._server.getsockname()[1]

    def start(self) -> None:
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind((self.config.listen_host, self.config.listen_port))
        srv.listen(64)
        srv.settimeout(0.5)
        self._server = srv
        threading.Thread(target=self._accept_loop, daemon=True).start()
        self.config.log(f"gateway-b1 listening {self.config.listen_host}:{self.port}")

    def stop(self) -> None:
        self._stopping.set()
        if self._server is not None:
            self._server.close()

    def _accept_loop(self) -> None:
        assert self._server is not None
        while not self._stopping.is_set():
            try:
                client, _addr = self._server.accept()
            except socket.timeout:
                continue
            except OSError:
                return
            threading.Thread(target=self._handle, args=(client,), daemon=True).start()

    def _authorized(self, headers: dict) -> bool:
        if self.config.auth_user is None:
            return True
        value = headers.get("proxy-authorization", "")
        if not value.lower().startswith("basic "):
            return False
        try:
            decoded = base64.b64decode(value[6:].strip()).decode("utf-8", "replace")
        except Exception:
            return False
        user, _, password = decoded.partition(":")
        return hmac.compare_digest(user, self.config.auth_user) and hmac.compare_digest(
            password, self.config.auth_password or ""
        )

    def _handle(self, client: socket.socket) -> None:
        try:
            client.settimeout(15)
            request = b""
            while b"\r\n\r\n" not in request and len(request) < 65536:
                chunk = client.recv(4096)
                if not chunk:
                    return
                request += chunk
            head, _, rest = request.partition(b"\r\n\r\n")
            lines = head.decode("iso-8859-1").split("\r\n")
            method, _, target = lines[0].partition(" ")
            target = target.split(" ")[0]
            headers = {}
            for line in lines[1:]:
                name, _, value = line.partition(":")
                headers[name.strip().lower()] = value.strip()
            if method.upper() != "CONNECT":
                client.sendall(b"HTTP/1.1 405 Method Not Allowed\r\nContent-Length: 0\r\n\r\n")
                self.config.log(f"reject method={method} reason=connect-only")
                return
            if not self._authorized(headers):
                self.counters["auth_rejected"] += 1
                client.sendall(
                    b"HTTP/1.1 407 Proxy Authentication Required\r\n"
                    b'Proxy-Authenticate: Basic realm="gateway-b1"\r\n'
                    b"Content-Length: 0\r\n\r\n"
                )
                self.config.log(f"407 CONNECT {target} reason=auth")
                return
            host, _, port_text = target.rpartition(":")
            host = host.strip("[]")
            try:
                port = int(port_text)
            except ValueError:
                client.sendall(b"HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n")
                return
            route = self.config.policy.decide(host)
            upstream = self.direct if route in ("bypass", "doubao-direct") else self.node
            try:
                remote = upstream.dial(host, port, self.config.protect)
            except Exception as exc:
                self.counters["failed"] += 1
                client.sendall(b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n")
                self.config.log(
                    f"502 CONNECT {host}:{port} route={route} upstream={upstream.name} "
                    f"reason={type(exc).__name__}: {exc}"
                )
                return
            self.counters["connect"] += 1
            self.config.log(
                f"CONNECT {host}:{port} route={route} upstream={upstream.name} ok"
            )
            client.sendall(b"HTTP/1.1 200 Connection Established\r\n\r\n")
            client.settimeout(None)
            if rest:
                remote.sendall(rest)
            _relay(client, remote)
        except OSError as exc:
            self.config.log(f"error reason={type(exc).__name__}: {exc}")
        finally:
            try:
                client.close()
            except OSError:
                pass


def _relay(a: socket.socket, b: socket.socket) -> None:
    sockets = [a, b]
    try:
        while sockets:
            readable, _, _ = select.select(sockets, [], [], 60)
            if not readable:
                return
            for src in readable:
                data = src.recv(65536)
                dst = b if src is a else a
                if not data:
                    try:
                        dst.shutdown(socket.SHUT_WR)
                    except OSError:
                        pass
                    sockets.remove(src)
                    continue
                dst.sendall(data)
    except OSError:
        return
    finally:
        for sock in (a, b):
            try:
                sock.close()
            except OSError:
                pass


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(prog="gateway-b1")
    sub = parser.add_subparsers(dest="cmd", required=True)
    serve = sub.add_parser("serve")
    serve.add_argument("--listen", default="127.0.0.1:0")
    serve.add_argument("--upstream", default="node",
                       help="node | direct | socks5://127.0.0.1:1080")
    serve.add_argument("--auth-user")
    serve.add_argument("--auth-pass-env",
                       help="env var holding the proxy password (never argv/log)")
    route = sub.add_parser("route-check")
    route.add_argument("hosts", nargs="+")
    args = parser.parse_args(argv)

    policy = RoutePolicy()
    if args.cmd == "route-check":
        for host in args.hosts:
            print(f"{host} -> {policy.decide(host)}")
        return 0

    import os

    host, _, port = args.listen.rpartition(":")
    password = os.environ.get(args.auth_pass_env) if args.auth_pass_env else None
    if args.auth_user and not password:
        print("auth password env missing; refusing to serve unauthenticated",
              file=sys.stderr)
        return 2
    if args.upstream == "node":
        node: Upstream = NodeUpstream()
    elif args.upstream == "direct":
        node = DirectUpstream()
    elif args.upstream.startswith("socks5://"):
        rest = args.upstream[len("socks5://"):]
        phost, _, pport = rest.rpartition(":")
        node = Socks5Upstream(phost or "127.0.0.1", int(pport))
    else:
        print(f"unknown upstream {args.upstream}", file=sys.stderr)
        return 2
    gateway = ConnectGateway(
        GatewayConfig(listen_host=host, listen_port=int(port),
                      auth_user=args.auth_user, auth_password=password),
        direct=DirectUpstream(), node=node)
    gateway.start()
    try:
        threading.Event().wait()
    except KeyboardInterrupt:
        gateway.stop()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
