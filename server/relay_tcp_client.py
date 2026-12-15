#!/usr/bin/env python3
"""TCP relay client used by Hand (role=hand) and control clients.

Reconnects with backoff 1/2/4/8/16/30s, heartbeats every 25s, delivers
DATA bodies (sealed Hand payloads, opaque here) to on_data callback.
"""
from __future__ import annotations

import json
import socket
import threading
import time
from typing import Callable

from relay_server import (
    KIND_DATA, KIND_ERROR, KIND_PING, KIND_PONG, KIND_REGISTER,
    KIND_REGISTERED, encode_frame, read_relay_frame,
)

BACKOFF = (1, 2, 4, 8, 16, 30)
HEARTBEAT_INTERVAL = 25.0


class RelayTcpClient:
    def __init__(self, relay_addr: str, shared_secret: str, role: str,
                 device_id: str, target_device_id: str = "",
                 on_data: Callable[[bytes], None] | None = None) -> None:
        host, _, port = relay_addr.rpartition(":")
        self._host = host or "127.0.0.1"
        self._port = int(port)
        self._secret = shared_secret
        self._role = role
        self._device_id = device_id
        self._target = target_device_id
        self._on_data = on_data or (lambda body: None)
        self._conn: socket.socket | None = None
        self._lock = threading.Lock()
        self._stop = threading.Event()
        self.registered = threading.Event()
        self.target_present = False
        self.last_error = ""

    def connect_once(self, timeout: float = 10.0) -> None:
        conn = socket.create_connection((self._host, self._port), timeout=timeout)
        conn.settimeout(95.0)
        reg = {"role": self._role, "device_id": self._device_id,
               "target_device_id": self._target, "token": self._secret}
        conn.sendall(encode_frame(KIND_REGISTER, json.dumps(reg).encode()))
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

    def send_data(self, body: bytes) -> None:
        with self._lock:
            conn = self._conn
        if conn is None:
            raise ConnectionError("relay not connected")
        conn.sendall(encode_frame(KIND_DATA, body))

    def _heartbeat_loop(self) -> None:
        while not self._stop.wait(HEARTBEAT_INTERVAL):
            with self._lock:
                conn = self._conn
            if conn is None:
                continue
            try:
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
                conn = self._conn
                assert conn is not None
                while not self._stop.is_set():
                    kind, body = read_relay_frame(conn)
                    if kind == KIND_DATA:
                        self._on_data(body)
                    elif kind == KIND_ERROR:
                        info = json.loads(body.decode("utf-8", "replace") or "{}")
                        self.last_error = f"{info.get('code')}: {info.get('message')}"
                    elif kind == KIND_PONG:
                        pass
            except (OSError, ConnectionError, ValueError) as exc:
                self.last_error = str(exc)
            finally:
                self.registered.clear()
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
