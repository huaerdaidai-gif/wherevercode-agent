#!/usr/bin/env python3
"""Relay tests: passthrough, supersede, bad token, heartbeat, errors,
token-file loading (stage 0: no token on the command line)."""
import contextlib
import io
import json
import os
import tempfile
import socket
import sys
import threading
import time

sys.path.insert(0, __file__.rsplit("/", 1)[0])
from relay_server import (  # noqa: E402
    KIND_CHALLENGE, KIND_DATA, KIND_ERROR, KIND_PING, KIND_PONG,
    KIND_PROOF, KIND_REGISTER, KIND_REGISTERED, MAX_FRAME_BYTES,
    RelayServer, TOKEN_FILE_ENV, encode_frame, load_devices,
    load_relay_token, proof_for, read_relay_frame,
)
from relay_server import main as relay_main  # noqa: E402
from relay_tcp_client import RelayTcpClient  # noqa: E402

TEST_SHARED_VALUE = "test-secret"
SENTINEL = b"SENTINEL-PLAINTEXT-MUST-NOT-LOG"


def start_server():
    server = RelayServer(("127.0.0.1", 0), TEST_SHARED_VALUE)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server, server.server_address[1]


def raw_register(port, role, device, target="", secret=TEST_SHARED_VALUE):
    conn = socket.create_connection(("127.0.0.1", port), timeout=5)
    conn.settimeout(5)
    reg = {"role": role, "device_id": device, "target_device_id": target}
    conn.sendall(encode_frame(KIND_REGISTER, json.dumps(reg).encode()))
    kind, nonce = read_relay_frame(conn)
    if kind == KIND_CHALLENGE:
        proof = proof_for(secret, nonce, role, device, target)
        conn.sendall(encode_frame(KIND_PROOF, proof.encode()))
    return conn


def test_passthrough_and_heartbeat():
    server, port = start_server()
    try:
        got = []
        sessions = []
        def on_data(session_id, body):
            sessions.append(session_id); got.append(body)
        hand = RelayTcpClient(f"127.0.0.1:{port}", TEST_SHARED_VALUE, "hand", "dev1",
                              on_data=on_data)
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
        hand.send_data(b"reply-bytes", sessions[0])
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




def test_session_isolation_and_abnormal():
    server, port = start_server()
    try:
        replies = []
        def on_data(session_id, body):
            replies.append((session_id, body))
            hand.send_data(b"echo:" + body, session_id)
        hand = RelayTcpClient(f"127.0.0.1:{port}", TEST_SHARED_VALUE, "hand", "dev1",
                              on_data=on_data)
        hand.start(); assert hand.registered.wait(5)
        a = raw_register(port, "control", "ctlA", "dev1")
        read_relay_frame(a)
        b = raw_register(port, "control", "ctlB", "dev1")
        read_relay_frame(b)
        a.sendall(encode_frame(KIND_DATA, b"for-a"))
        b.sendall(encode_frame(KIND_DATA, b"for-b"))
        kind, body = read_relay_frame(a)
        assert body == b"echo:for-a", body
        kind, body = read_relay_frame(b)
        assert body == b"echo:for-b", body
        # abnormal register JSON (array) -> error, server stays up
        raw = socket.create_connection(("127.0.0.1", port), timeout=5)
        raw.settimeout(5)
        raw.sendall(encode_frame(KIND_REGISTER, b"[1,2]"))
        kind, body = read_relay_frame(raw)
        assert kind == KIND_ERROR
        # oversize frame header -> error code 5
        raw2 = socket.create_connection(("127.0.0.1", port), timeout=5)
        raw2.settimeout(5)
        raw2.sendall((99 * 1024 * 1024).to_bytes(4, "big"))
        kind, body = read_relay_frame(raw2)
        assert kind == KIND_ERROR and json.loads(body)["code"] == 5
        hand.close()
        print("[isolation+abnormal] OK")
    finally:
        server.shutdown()

def test_frame_cap_boundary():
    # Canonical cap is exactly 4_194_304 bytes for the length field
    # (kind + body), same as RelayClient/RelayTransport.
    assert MAX_FRAME_BYTES == 4_194_304, MAX_FRAME_BYTES
    # Send side: exactly at cap accepted, one byte over rejected.
    frame = encode_frame(KIND_DATA, b"x" * (MAX_FRAME_BYTES - 1))
    assert len(frame) == MAX_FRAME_BYTES + 4
    try:
        encode_frame(KIND_DATA, b"x" * MAX_FRAME_BYTES)
        raise AssertionError("oversize encode should reject")
    except ValueError:
        pass
    # Receive side: exactly at cap accepted, cap+1 header rejected.
    left, right = socket.socketpair()
    try:
        # Send concurrently: a 4 MiB frame exceeds the socket buffer,
        # so a synchronous sendall before reading would deadlock.
        sender = threading.Thread(target=left.sendall, args=(frame,))
        sender.start()
        kind, body = read_relay_frame(right)
        sender.join(5)
        assert not sender.is_alive(), "frame sender stuck"
        assert kind == KIND_DATA and len(body) == MAX_FRAME_BYTES - 1
        left.sendall((MAX_FRAME_BYTES + 1).to_bytes(4, "big"))
        try:
            read_relay_frame(right)
            raise AssertionError("oversize header should reject")
        except ValueError:
            pass
    finally:
        left.close()
        right.close()
    print("[frame-cap] OK")



def _write_private(path, text, mode=0o600):
    with open(path, "w", encoding="utf-8") as fh:
        fh.write(text)
    os.chmod(path, mode)
    return path


def test_token_file_loading():
    with tempfile.TemporaryDirectory() as tmp:
        good = _write_private(os.path.join(tmp, "relay-token"),
                              "  file-secret\n")
        env = {TOKEN_FILE_ENV: good}
        loaded = load_relay_token(env)
        assert loaded == "file-" + "secret"
        # The loaded secret actually gates registration.
        server = RelayServer(("127.0.0.1", 0), loaded)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            port = server.server_address[1]
            conn = raw_register(port, "hand", "dev-file", secret=loaded)
            kind, _ = read_relay_frame(conn)
            assert kind == KIND_REGISTERED
            conn.close()
            bad = raw_register(port, "hand", "dev-file2", secret="wrong")
            kind, body = read_relay_frame(bad)
            assert kind == KIND_ERROR and json.loads(body)["code"] == 1
            bad.close()
        finally:
            server.shutdown(); server.server_close()
        # Missing env: path must come from the environment, never argv.
        try:
            load_relay_token({})
            raise AssertionError("missing token file env should reject")
        except ValueError as exc:
            assert TOKEN_FILE_ENV in str(exc)
        # Empty and multi-token files reject without echoing contents.
        for name, text in (("empty", " \n"), ("multi", "alpha-secret beta-secret\n")):
            path = _write_private(os.path.join(tmp, name), text)
            try:
                load_relay_token({TOKEN_FILE_ENV: path})
                raise AssertionError(f"{name} token file should reject")
            except ValueError as exc:
                assert "alpha-secret" not in str(exc) and "beta-secret" not in str(exc)
        if os.name != "nt":
            # Group/world-readable token file rejects (0600 enforced).
            loose = _write_private(os.path.join(tmp, "loose"),
                                   "file-secret\n", mode=0o644)
            try:
                load_relay_token({TOKEN_FILE_ENV: loose})
                raise AssertionError("0644 token file should reject")
            except ValueError as exc:
                assert "chmod 600" in str(exc)
                assert "file-secret" not in str(exc)
            # Symlink to a private file rejects (O_NOFOLLOW).
            link = os.path.join(tmp, "link")
            os.symlink(good, link)
            try:
                load_relay_token({TOKEN_FILE_ENV: link})
                raise AssertionError("symlinked token file should reject")
            except ValueError:
                pass
            # Devices secrets file follows the same private-file rules.
            dev = _write_private(os.path.join(tmp, "devices.json"),
                                 '{"hand:dev1": "dev-secret"}', mode=0o644)
            try:
                load_devices(dev)
                raise AssertionError("0644 devices file should reject")
            except ValueError:
                pass
            os.chmod(dev, 0o600)
            assert load_devices(dev) == {"hand:dev1": "dev-secret"}
    print("[token-file] OK")


def test_token_arg_rejected_without_echo():
    sentinel = "SENTINEL-ARGV-VALUE-MUST-NOT-ECHO"
    err = io.StringIO()
    try:
        with contextlib.redirect_stderr(err):
            relay_main(["--token", sentinel])
        raise AssertionError("--token should be rejected")
    except SystemExit as exc:
        assert exc.code == 2, exc.code
    assert sentinel not in err.getvalue(), err.getvalue()
    assert TOKEN_FILE_ENV in err.getvalue()
    # No token file env and no --devices: startup refuses, naming the env.
    err = io.StringIO()
    saved = os.environ.pop(TOKEN_FILE_ENV, None)
    try:
        with contextlib.redirect_stderr(err):
            relay_main(["--port", "0"])
        raise AssertionError("missing token file env should refuse startup")
    except SystemExit as exc:
        assert exc.code == 2, exc.code
    finally:
        if saved is not None:
            os.environ[TOKEN_FILE_ENV] = saved
    assert TOKEN_FILE_ENV in err.getvalue()
    print("[token-argv] OK")


import unittest  # noqa: E402


class RelayTcpTest(unittest.TestCase):
    """unittest entry points; the plain functions above stay runnable
    directly (python3 server/test_relay_tcp.py). Without this wrapper
    `python -m unittest server.test_relay_tcp` loads zero tests."""

    def test_passthrough_and_heartbeat(self):
        test_passthrough_and_heartbeat()

    def test_supersede_and_bad_token(self):
        test_supersede_and_bad_token()

    def test_target_not_found_and_unregistered(self):
        test_target_not_found_and_unregistered()

    def test_session_isolation_and_abnormal(self):
        test_session_isolation_and_abnormal()

    def test_frame_cap_boundary(self):
        test_frame_cap_boundary()

    def test_token_file_loading(self):
        test_token_file_loading()

    def test_token_arg_rejected_without_echo(self):
        test_token_arg_rejected_without_echo()


if __name__ == "__main__":
    test_passthrough_and_heartbeat()
    test_supersede_and_bad_token()
    test_target_not_found_and_unregistered()
    test_session_isolation_and_abnormal()
    test_frame_cap_boundary()
    test_token_file_loading()
    test_token_arg_rejected_without_echo()
    print("PASS")
