#!/usr/bin/env python3
"""WhereverCode TCP relay: outbound Hand registration + control forwarding.

Mainstream shape (Paseo/Orca style): Hand dials OUT to the relay and stays
registered; control clients dial the relay and name a target device. The
relay forwards sealed Hand frames as opaque DATA bodies. It never decrypts,
never logs DATA bodies or tokens, only metadata (device ids, byte counts).

Wire format: 4-byte big-endian length (including kind byte) + kind + body.
Kinds: 1 REGISTER (JSON), 2 REGISTERED (JSON), 3 DATA (raw Hand payload),
4 PING, 5 PONG, 6 ERROR (JSON {code, message}).
Error codes: 1 unauthorized, 2 bad request, 3 duplicate/invalid device id,
4 target not found, 5 frame too large, 6 not registered.
"""
from __future__ import annotations

import argparse
import hmac
import json
import socket
import socketserver
import threading
import time

KIND_REGISTER = 1
KIND_REGISTERED = 2
KIND_DATA = 3
KIND_PING = 4
KIND_PONG = 5
KIND_ERROR = 6
MAX_FRAME_BYTES = 4 * 1024 * 1024 + 1024
HEARTBEAT_TIMEOUT = 90.0


def encode_frame(kind: int, body: bytes = b"") -> bytes:
    return (len(body) + 1).to_bytes(4, "big") + bytes([kind]) + body


def read_exact(conn: socket.socket, n: int) -> bytes:
    buf = b""
    while len(buf) < n:
        chunk = conn.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("closed")
        buf += chunk
    return buf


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

    def __init__(self, addr, shared_secret: str) -> None:
        self._secret = shared_secret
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
        hand.send(KIND_DATA, body)
        self.log_meta(
            f"data control={peer.device_id} -> hand={peer.target} bytes={len(body)}")
        return True

    def forward_from_hand(self, peer: _Peer, body: bytes) -> int:
        with self._lock:
            targets = [c for c in self._controls.values()
                       if c.target == peer.device_id]
        sent = 0
        for control in targets:
            try:
                control.send(KIND_DATA, body)
                sent += 1
            except OSError:
                self.unregister(control)
        if sent:
            self.log_meta(
                f"data hand={peer.device_id} -> controls={sent} bytes={len(body)}")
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
            try:
                reg = json.loads(body.decode("utf-8"))
            except Exception:
                self._error(2, "bad request")
                return
            role = str(reg.get("role", ""))
            device_id = str(reg.get("device_id", "")).strip()
            target = str(reg.get("target_device_id", "")).strip()
            supplied = str(reg.get("token", ""))
            if not hmac.compare_digest(supplied, self.server._secret):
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
        except (ConnectionError, ValueError, OSError, socket.timeout):
            pass
        finally:
            if peer is not None:
                self.server.unregister(peer)
                self.server.log_meta(
                    f"gone role={peer.role} device={peer.device_id}")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="WhereverCode TCP relay")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=18744)
    parser.add_argument("--token", required=True,
                        help="shared relay token (forwarding only, DATA stays sealed)")
    args = parser.parse_args(argv)
    with RelayServer((args.host, args.port), args.token) as server:
        print(f"relay listening on {args.host}:{args.port}", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
