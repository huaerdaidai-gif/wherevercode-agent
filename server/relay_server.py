#!/usr/bin/env python3
"""WhereverCode TCP relay: outbound Hand registration + control forwarding.

Mainstream shape (Paseo/Orca style): Hand dials OUT to the relay and stays
registered; control clients dial the relay and name a target device. The
relay forwards sealed Hand frames as opaque DATA bodies. It never decrypts,
never logs DATA bodies or tokens, only metadata (device ids, byte counts).
The shared relay token is read from a private file named by the
WHEREVERCODE_TCP_RELAY_TOKEN_FILE environment variable; it is never
accepted on the command line (visible in ps) or logged.

Wire format: 4-byte big-endian length (including kind byte) + kind + body.
Kinds: 1 REGISTER (JSON), 2 REGISTERED (JSON), 3 DATA (raw Hand payload),
4 PING, 5 PONG, 6 ERROR (JSON {code, message}).
Error codes: 1 unauthorized, 2 bad request, 3 duplicate/invalid device id,
4 target not found, 5 frame too large, 6 not registered.
"""
from __future__ import annotations

import argparse
import hashlib
import hmac
import os
import json
import socket
import socketserver
import stat
import threading
import time

KIND_REGISTER = 1
KIND_REGISTERED = 2
KIND_DATA = 3
KIND_PING = 4
KIND_PONG = 5
KIND_ERROR = 6
KIND_CHALLENGE = 7
KIND_PROOF = 8
SESSION_ID_BYTES = 8
MAX_REGISTER_BYTES = 4096
MAX_FRAME_BYTES = 4 * 1024 * 1024
HEARTBEAT_TIMEOUT = 90.0


def encode_frame(kind: int, body: bytes = b"") -> bytes:
    if len(body) + 1 > MAX_FRAME_BYTES:
        raise ValueError("frame too large")
    return (len(body) + 1).to_bytes(4, "big") + bytes([kind]) + body


def proof_for(secret: str, nonce: bytes, role: str, device_id: str,
              target: str) -> str:
    msg = nonce + b"|" + role.encode() + b"|" + device_id.encode() + b"|" + target.encode()
    return hmac.new(secret.encode(), msg, hashlib.sha256).hexdigest()


def read_exact(conn: socket.socket, n: int) -> bytes:
    buf = bytearray(n)
    view = memoryview(buf)
    got = 0
    while got < n:
        chunk = conn.recv_into(view[got:], n - got)
        if not chunk:
            raise ConnectionError("closed")
        got += chunk
    return bytes(buf)


def read_relay_frame(conn: socket.socket) -> tuple[int, bytes]:
    header = read_exact(conn, 4)
    length = int.from_bytes(header, "big")
    if length <= 0 or length > MAX_FRAME_BYTES:
        raise ValueError("frame too large")
    payload = read_exact(conn, length)
    return payload[0], payload[1:]


class _Peer:
    def __init__(self, conn: socket.socket, role: str, device_id: str,
                 target: str = "") -> None:
        self.conn = conn
        self.role = role
        self.device_id = device_id
        self.target = target
        self.lock = threading.Lock()
        self.last_seen = time.monotonic()
        self.session_id = os.urandom(SESSION_ID_BYTES)

    def send(self, kind: int, body: bytes = b"") -> None:
        with self.lock:
            self.conn.sendall(encode_frame(kind, body))

    def close(self) -> None:
        try:
            self.conn.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            self.conn.close()
        except OSError:
            pass


class RelayServer(socketserver.ThreadingMixIn, socketserver.TCPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, addr, shared_secret: str,
                 devices: dict | None = None) -> None:
        self._secret = shared_secret
        # None = allowlist not configured; {} = configured empty -> reject all
        self._devices = devices
        self._hands: dict[str, _Peer] = {}
        self._controls: dict[str, _Peer] = {}
        self._lock = threading.Lock()
        super().__init__(addr, _RelayHandler)

    def log_meta(self, msg: str) -> None:
        print(f"relay {msg}", flush=True)

    def register(self, peer: _Peer) -> bool:
        """Register peer; a newer connection supersedes the old one."""
        with self._lock:
            table = self._hands if peer.role == "hand" else self._controls
            old = table.get(peer.device_id)
            table[peer.device_id] = peer
        if old is not None and old is not peer:
            self.log_meta(f"supersede role={peer.role} device={peer.device_id}")
            old.close()
        return True

    def unregister(self, peer: _Peer) -> None:
        with self._lock:
            table = self._hands if peer.role == "hand" else self._controls
            if table.get(peer.device_id) is peer:
                del table[peer.device_id]

    def hand_present(self, device_id: str) -> bool:
        with self._lock:
            return device_id in self._hands

    def forward_from_control(self, peer: _Peer, body: bytes) -> bool:
        with self._lock:
            hand = self._hands.get(peer.target)
        if hand is None:
            return False
        hand.send(KIND_DATA, peer.session_id + body)
        self.log_meta(
            f"data control={peer.device_id} -> hand={peer.target} bytes={len(body)}")
        return True

    def forward_from_hand(self, peer: _Peer, body: bytes) -> int:
        if len(body) < SESSION_ID_BYTES:
            return 0
        session_id, payload = body[:SESSION_ID_BYTES], body[SESSION_ID_BYTES:]
        with self._lock:
            targets = [c for c in self._controls.values()
                       if c.target == peer.device_id
                       and c.session_id == session_id]
        sent = 0
        for control in targets:
            try:
                control.send(KIND_DATA, payload)
                sent += 1
            except OSError:
                self.unregister(control)
        if sent:
            self.log_meta(
                f"data hand={peer.device_id} -> controls={sent} bytes={len(payload)}")
        return sent


class _RelayHandler(socketserver.BaseRequestHandler):
    server: RelayServer

    def _error(self, code: int, message: str) -> None:
        try:
            self.request.sendall(encode_frame(
                KIND_ERROR, json.dumps({"code": code, "message": message}).encode()))
        except OSError:
            pass

    def handle(self) -> None:
        conn: socket.socket = self.request
        conn.settimeout(HEARTBEAT_TIMEOUT)
        peer: _Peer | None = None
        try:
            kind, body = read_relay_frame(conn)
            if kind != KIND_REGISTER:
                self._error(6, "not registered")
                return
            if len(body) > MAX_REGISTER_BYTES:
                self._error(5, "frame too large")
                return
            try:
                reg = json.loads(body.decode("utf-8"))
            except Exception:
                self._error(2, "bad request")
                return
            if not isinstance(reg, dict):
                self._error(2, "bad request")
                return
            role = reg.get("role", "")
            device_id = reg.get("device_id", "")
            target = reg.get("target_device_id", "")
            if not all(isinstance(v, str) for v in (role, device_id, target)):
                self._error(2, "bad request")
                return
            role, device_id, target = role.strip(), device_id.strip(), target.strip()
            if len(device_id) > 128 or len(target) > 128:
                self._error(2, "bad request")
                return
            # Challenge-response: token never crosses the wire.
            nonce = os.urandom(32)
            conn.sendall(encode_frame(KIND_CHALLENGE, nonce))
            kind2, body2 = read_relay_frame(conn)
            if kind2 != KIND_PROOF or len(body2) > 256:
                self._error(1, "unauthorized")
                return
            if self.server._devices is not None:
                secret = self.server._devices.get(f"{role}:{device_id}")
                if not secret:
                    self._error(1, "unauthorized")
                    return
            else:
                secret = self.server._secret
            expected = proof_for(secret, nonce, role, device_id, target)
            if not hmac.compare_digest(body2.decode("utf-8", "replace"), expected):
                self._error(1, "unauthorized")
                return
            if role not in ("hand", "control") or not device_id:
                self._error(3, "invalid device id")
                return
            if role == "control" and not target:
                self._error(2, "target required")
                return
            peer = _Peer(conn, role, device_id, target)
            self.server.register(peer)
            present = self.server.hand_present(target) if role == "control" else True
            peer.send(KIND_REGISTERED, json.dumps({
                "type": "registered", "device_id": device_id,
                "target_device_id": target, "target_present": present,
            }).encode())
            self.server.log_meta(
                f"registered role={role} device={device_id} target={target or '-'}")
            while True:
                kind, body = read_relay_frame(conn)
                peer.last_seen = time.monotonic()
                if kind == KIND_PING:
                    peer.send(KIND_PONG)
                elif kind == KIND_DATA:
                    if role == "control":
                        if not self.server.forward_from_control(peer, body):
                            self._error(4, "target not found")
                    else:
                        self.server.forward_from_hand(peer, body)
                elif kind == KIND_REGISTER:
                    self._error(3, "duplicate register")
                else:
                    self._error(2, "bad request")
        except ValueError:
            self._error(5, "frame too large")
        except (ConnectionError, OSError, socket.timeout):
            pass
        finally:
            if peer is not None:
                self.server.unregister(peer)
                self.server.log_meta(
                    f"gone role={peer.role} device={peer.device_id}")


TOKEN_FILE_ENV = "WHEREVERCODE_TCP_RELAY_TOKEN_FILE"


def _read_private_file(path: str, what: str) -> bytes:
    """Read a secret-bearing file, refusing anything group/world can touch.

    O_NOFOLLOW (where available) so a symlink cannot redirect the read to a
    file whose permissions were never checked; fstat on the open fd so the
    mode checked is the mode of the file actually read. Error messages name
    the path and mode only, never file contents.
    """
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0)
    try:
        fd = os.open(path, flags)
    except OSError as exc:
        raise ValueError(
            f"{what} file cannot be opened: {path} ({exc.strerror or exc})"
        ) from None
    with os.fdopen(fd, "rb") as fh:
        info = os.fstat(fh.fileno())
        if not stat.S_ISREG(info.st_mode):
            raise ValueError(f"{what} file is not a regular file: {path}")
        if os.name != "nt" and info.st_mode & 0o077:
            raise ValueError(
                f"{what} file must be private (chmod 600): {path} has mode "
                f"{oct(stat.S_IMODE(info.st_mode))}")
        return fh.read()


def load_relay_token(env=None) -> str:
    """Shared relay token from the file named by TOKEN_FILE_ENV.

    The environment carries only the path; the token itself never appears
    in argv, the environment, or logs.
    """
    env = os.environ if env is None else env
    path = (env.get(TOKEN_FILE_ENV, "") or "").strip()
    if not path:
        raise ValueError(
            f"set {TOKEN_FILE_ENV} to a private (chmod 600) file containing "
            "the shared relay token; the token is never taken from the "
            "command line")
    raw = _read_private_file(path, "relay token")
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError:
        raise ValueError("relay token file is not valid UTF-8") from None
    value = text.strip()
    if not value:
        raise ValueError("relay token file is empty")
    if any(ch.isspace() for ch in value):
        raise ValueError(
            "relay token file must contain exactly one token (no whitespace)")
    return value


def load_devices(path: str) -> dict:
    """Per-device secrets JSON; same private-file rules as the token file."""
    raw = _read_private_file(path, "devices")
    try:
        devices = json.loads(raw.decode("utf-8"))
    except (UnicodeDecodeError, json.JSONDecodeError):
        raise ValueError(
            "--devices must be a JSON object of non-empty secrets") from None
    if not isinstance(devices, dict) or not all(
            isinstance(k, str) and isinstance(v, str) and v
            for k, v in devices.items()):
        raise ValueError("--devices must be a JSON object of non-empty secrets")
    return devices


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="WhereverCode TCP relay")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=18744)
    # Accepted only to reject it without echoing its value: argparse's
    # "unrecognized arguments" error would print the token to stderr/logs.
    parser.add_argument("--token", default=None, help=argparse.SUPPRESS)
    parser.add_argument("--devices", default="",
                        help="private (chmod 600) JSON file mapping role:device_id to per-device secret; when set, unlisted identities are rejected and no shared token file is required")
    parser.add_argument("--tls-cert", default="")
    parser.add_argument("--tls-key", default="")
    args = parser.parse_args(argv)
    if args.token is not None:
        parser.error(
            "--token is no longer accepted (command lines are visible in "
            "ps); put the shared relay token in a chmod 600 file and set "
            f"{TOKEN_FILE_ENV} to its path")
    devices = None
    if args.devices:
        try:
            devices = load_devices(args.devices)
        except ValueError as exc:
            parser.error(str(exc))
    shared_secret = ""
    if devices is None or os.environ.get(TOKEN_FILE_ENV, "").strip():
        try:
            shared_secret = load_relay_token()
        except ValueError as exc:
            parser.error(str(exc))
    if bool(args.tls_cert) != bool(args.tls_key):
        parser.error("--tls-cert and --tls-key must be configured together")
    server = RelayServer((args.host, args.port), shared_secret, devices)
    if args.tls_cert and args.tls_key:
        import ssl
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.load_cert_chain(args.tls_cert, args.tls_key)
        server.socket = ctx.wrap_socket(server.socket, server_side=True)
    with server:
        print(f"relay listening on {args.host}:{args.port}", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
