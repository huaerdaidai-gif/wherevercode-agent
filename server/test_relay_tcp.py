#!/usr/bin/env python3
"""Relay tests: passthrough, supersede, bad token, heartbeat, errors."""
import json
import socket
import sys
import threading
import time

sys.path.insert(0, __file__.rsplit("/", 1)[0])
from relay_server import (  # noqa: E402
    KIND_DATA, KIND_ERROR, KIND_PING, KIND_PONG, KIND_REGISTER,
    KIND_REGISTERED, RelayServer, encode_frame, read_relay_frame,
)
from relay_tcp_client import RelayTcpClient  # noqa: E402

SECRET = "test-secret"
SENTINEL = b"SENTINEL-PLAINTEXT-MUST-NOT-LOG"


def start_server():
    server = RelayServer(("127.0.0.1", 0), SECRET)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, server.server_address[1]


def raw_register(port, role, device, target="", secret=SECRET):
    conn = socket.create_connection(("127.0.0.1", port), timeout=5)
    conn.settimeout(5)
    reg = {"role": role, "device_id": device,
           "target_device_id": target, "token": secret}
    conn.sendall(encode_frame(KIND_REGISTER, json.dumps(reg).encode()))
    return conn


def test_passthrough_and_heartbeat():
    server, port = start_server()
    try:
        got = []
        hand = RelayTcpClient(f"127.0.0.1:{port}", SECRET, "hand", "dev1",
                              on_data=got.append)
        hand.start()
        assert hand.registered.wait(5), "hand register"
        control = raw_register(port, "control", "ctl1", "dev1")
        kind, body = read_relay_frame(control)
        assert kind == KIND_REGISTERED
        assert json.loads(body)["target_present"] is True
        control.sendall(encode_frame(KIND_DATA, SENTINEL))
        deadline = time.time() + 5
        while not got and time.time() < deadline:
            time.sleep(0.05)
        assert got == [SENTINEL], got
        hand.send_data(b"reply-bytes")
        kind, body = read_relay_frame(control)
        assert (kind, body) == (KIND_DATA, b"reply-bytes")
        control.sendall(encode_frame(KIND_PING))
        kind, _ = read_relay_frame(control)
        assert kind == KIND_PONG
        hand.close()
        control.close()
        print("[passthrough] OK")
    finally:
        server.shutdown()


def test_supersede_and_bad_token():
    server, port = start_server()
    try:
        first = raw_register(port, "hand", "dev1")
        kind, _ = read_relay_frame(first)
        assert kind == KIND_REGISTERED
        second = raw_register(port, "hand", "dev1")
        kind, _ = read_relay_frame(second)
        assert kind == KIND_REGISTERED
        first.settimeout(3)
        try:
            read_relay_frame(first)
            raise AssertionError("old connection should be closed")
        except (ConnectionError, OSError):
            pass
        bad = raw_register(port, "hand", "dev2", secret="wrong")
        kind, body = read_relay_frame(bad)
        assert kind == KIND_ERROR and json.loads(body)["code"] == 1
        print("[supersede] OK")
    finally:
        server.shutdown()


def test_target_not_found_and_unregistered():
    server, port = start_server()
    try:
        control = raw_register(port, "control", "ctl1", "ghost")
        kind, body = read_relay_frame(control)
        assert json.loads(body)["target_present"] is False
        control.sendall(encode_frame(KIND_DATA, b"x"))
        kind, body = read_relay_frame(control)
        assert kind == KIND_ERROR and json.loads(body)["code"] == 4
        raw = socket.create_connection(("127.0.0.1", port), timeout=5)
        raw.settimeout(5)
        raw.sendall(encode_frame(KIND_DATA, b"x"))
        kind, body = read_relay_frame(raw)
        assert kind == KIND_ERROR and json.loads(body)["code"] == 6
        print("[errors] OK")
    finally:
        server.shutdown()


if __name__ == "__main__":
    test_passthrough_and_heartbeat()
    test_supersede_and_bad_token()
    test_target_not_found_and_unregistered()
    print("PASS")
