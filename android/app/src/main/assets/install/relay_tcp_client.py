#!/usr/bin/env python3
"""TCP relay client used by Hand (role=hand) and control clients.

Reconnects with backoff 1/2/4/8/16/30s, heartbeats every 25s, delivers
DATA bodies (sealed Hand payloads, opaque here) to on_data callback.
"""
from __future__ import annotations

import json
import socket
import ssl
import threading
import time
from typing import Callable

from relay_server import (
    KIND_CHALLENGE, KIND_DATA, KIND_ERROR, KIND_PING, KIND_PONG,
    KIND_PROOF, KIND_REGISTER, KIND_REGISTERED, SESSION_ID_BYTES,
    encode_frame, proof_for, read_relay_frame,
)

BACKOFF = (1, 2, 4, 8, 16, 30)
HEARTBEAT_INTERVAL = 25.0


class RelayTcpClient:
    def __init__(self, relay_addr: str, shared_secret: str, role: str,
                 device_id: str, target_device_id: str = "",
                 on_data=None, on_disconnect=None, tls_ca: str = "") -> None:
        host, _, port = relay_addr.rpartition(":")
        self._host = host or "127.0.0.1"
        self._port = int(port)
        self._secret = shared_secret
        self._role = role
        self._device_id = device_id
        self._target = target_device_id
        self._on_data = on_data or (lambda *a: None)
        self._on_disconnect = on_disconnect or (lambda: None)
        self._send_lock = threading.Lock()
        self._last_pong = time.monotonic()
        self._tls_ca = tls_ca
        self._conn: socket.socket | None = None
        self._lock = threading.Lock()
        self._stop = threading.Event()
        self.registered = threading.Event()
        self.target_present = False
        self.last_error = ""

    def connect_once(self, timeout: float = 10.0) -> None:
        conn = socket.create_connection((self._host, self._port), timeout=timeout)
        if self._tls_ca:
            ctx = ssl.create_default_context(cafile=self._tls_ca)
            conn = ctx.wrap_socket(conn, server_hostname=self._host)
        conn.settimeout(95.0)
        reg = {"role": self._role, "device_id": self._device_id,
               "target_device_id": self._target}
        conn.sendall(encode_frame(KIND_REGISTER, json.dumps(reg).encode()))
        kind, body = read_relay_frame(conn)
        if kind == KIND_CHALLENGE:
            proof = proof_for(self._secret, body, self._role,
                              self._device_id, self._target)
            conn.sendall(encode_frame(KIND_PROOF, proof.encode()))
            kind, body = read_relay_frame(conn)
        if kind == KIND_ERROR:
            info = json.loads(body.decode("utf-8", "replace") or "{}")
            conn.close()
            raise ConnectionError(f"relay error {info.get('code')}: {info.get('message')}")
        if kind != KIND_REGISTERED:
            conn.close()
            raise ConnectionError("relay register failed")
        info = json.loads(body.decode("utf-8", "replace") or "{}")
        self.target_present = bool(info.get("target_present"))
        with self._lock:
            self._conn = conn
        self.registered.set()

    def _send(self, kind: int, body: bytes = b"") -> None:
        with self._lock:
            conn = self._conn
        if conn is None:
            raise ConnectionError("relay not connected")
        with self._send_lock:
            conn.sendall(encode_frame(kind, body))

    def send_data(self, body: bytes, session_id: bytes = b"") -> None:
        # Hand role: tag reply with the control session id for routing.
        self._send(KIND_DATA, session_id + body if session_id else body)

    def _heartbeat_loop(self) -> None:
        while not self._stop.wait(HEARTBEAT_INTERVAL):
            with self._lock:
                conn = self._conn
            if conn is None:
                continue
            if time.monotonic() - self._last_pong > 75.0:
                try:
                    conn.close()  # force reconnect loop recovery
                except OSError:
                    pass
                continue
            try:
                with self._send_lock:
                    conn.sendall(encode_frame(KIND_PING))
            except OSError:
                pass

    def run_forever(self) -> None:
        """Blocking reconnect loop; run in a thread."""
        threading.Thread(target=self._heartbeat_loop, daemon=True).start()
        attempt = 0
        while not self._stop.is_set():
            try:
                self.connect_once()
                attempt = 0
                self._last_pong = time.monotonic()
                conn = self._conn
                assert conn is not None
                while not self._stop.is_set():
                    kind, body = read_relay_frame(conn)
                    if kind == KIND_DATA:
                        if self._role == "hand" and len(body) >= SESSION_ID_BYTES:
                            self._on_data(body[:SESSION_ID_BYTES],
                                          body[SESSION_ID_BYTES:])
                        else:
                            self._on_data(body)
                    elif kind == KIND_ERROR:
                        info = json.loads(body.decode("utf-8", "replace") or "{}")
                        self.last_error = f"{info.get('code')}: {info.get('message')}"
                    elif kind == KIND_PONG:
                        self._last_pong = time.monotonic()
            except (OSError, ConnectionError, ValueError) as exc:
                self.last_error = str(exc)
            finally:
                self.registered.clear()
                self._on_disconnect()
                with self._lock:
                    if self._conn is not None:
                        try:
                            self._conn.close()
                        except OSError:
                            pass
                        self._conn = None
            if self._stop.is_set():
                break
            delay = BACKOFF[min(attempt, len(BACKOFF) - 1)]
            attempt += 1
            self._stop.wait(delay)

    def start(self) -> threading.Thread:
        thread = threading.Thread(target=self.run_forever, daemon=True,
                                  name=f"relay-tcp-{self._role}")
        thread.start()
        return thread

    def close(self) -> None:
        self._stop.set()
        with self._lock:
            if self._conn is not None:
                try:
                    self._conn.close()
                except OSError:
                    pass
                self._conn = None
