#!/usr/bin/env python3
"""External observer for the embedded Hand host.

Runs OUTSIDE the app/Hand process (another device or computer). Every
interval it registers with the relay as a control client and records
whether the target Hand device is present, how long registration took,
and the error when it fails. State transitions (present -> absent ->
present) are logged explicitly so a screen-off freeze can be told apart
from a relay/network outage.

The relay secret is read from --token-file or the RELAY_TOKEN env var and
is never written to the log.

Caveats: "absent" lags reality - the relay only evicts a frozen Hand
after its heartbeat timeout (90s in relay_server.py), so freezes shorter
than that show only in the on-device heartbeat gap. Timestamps are this
machine's clock; keep it NTP-synced and note any offset vs the phone.
Each probe registers as a real control client with the shared secret;
that is a visible session on the relay, not a passive tap.

Example:
  RELAY_TOKEN=... python3 tools/hand_host_external_probe.py \
      --relay relay.example.com:18744 --target app-host \
      --interval 5 --log external-probe.log
"""
import argparse
import json
import os
import socket
import sys
import time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)),
                                "..", "server"))
from relay_server import (  # noqa: E402
    KIND_CHALLENGE, KIND_ERROR, KIND_PROOF, KIND_REGISTER,
    KIND_REGISTERED, encode_frame, proof_for, read_relay_frame,
)


def probe_once(relay, secret, target, timeout):
    """Return (result, duration_ms, error). result: present|absent|error|timeout.

    Raw handshake with the timeout applied to every step, so a stuck
    relay cannot leak a thread or socket blocked for 95s.
    """
    host, _, port = relay.rpartition(":")
    device_id = "external-probe-%d" % os.getpid()
    started = time.monotonic()
    conn = None
    try:
        conn = socket.create_connection((host or "127.0.0.1", int(port)),
                                        timeout=timeout)
        conn.settimeout(timeout)
        reg = {"role": "control", "device_id": device_id,
               "target_device_id": target}
        conn.sendall(encode_frame(KIND_REGISTER, json.dumps(reg).encode()))
        kind, body = read_relay_frame(conn)
        if kind == KIND_CHALLENGE:
            proof = proof_for(secret, body, "control", device_id, target)
            conn.sendall(encode_frame(KIND_PROOF, proof.encode()))
            kind, body = read_relay_frame(conn)
        duration_ms = int((time.monotonic() - started) * 1000)
        if kind == KIND_ERROR:
            info = json.loads(body.decode("utf-8", "replace") or "{}")
            return "error", duration_ms, "relay error %s: %s" % (
                info.get("code"), info.get("message"))
        if kind != KIND_REGISTERED:
            return "error", duration_ms, "relay register failed"
        info = json.loads(body.decode("utf-8", "replace") or "{}")
        return ("present" if info.get("target_present") else "absent"), \
            duration_ms, ""
    except (socket.timeout, TimeoutError):
        return "timeout", int((time.monotonic() - started) * 1000), \
            "no reply within %ss" % timeout
    except Exception as exc:  # noqa: BLE001
        return "error", int((time.monotonic() - started) * 1000), \
            ("%s: %s" % (type(exc).__name__, exc))[:200]
    finally:
        if conn is not None:
            try:
                conn.close()
            except OSError:
                pass


def main(argv=None):
    parser = argparse.ArgumentParser(description="External Hand relay probe")
    parser.add_argument("--relay", required=True, help="host:port")
    parser.add_argument("--target", default="app-host")
    parser.add_argument("--token-file", default="")
    parser.add_argument("--interval", type=float, default=5.0)
    parser.add_argument("--timeout", type=float, default=5.0)
    parser.add_argument("--log", default="")
    parser.add_argument("--once", action="store_true")
    args = parser.parse_args(argv)

    secret = os.environ.get("RELAY_TOKEN", "")
    if args.token_file:
        with open(args.token_file, encoding="utf-8") as fh:
            secret = fh.read().strip()
    if not secret:
        parser.error("relay secret required via --token-file or RELAY_TOKEN")

    log_fh = open(args.log, "a", encoding="utf-8") if args.log else None

    def emit(line):
        print(line, flush=True)
        if log_fh:
            log_fh.write(line + "\n")
            log_fh.flush()
            os.fsync(log_fh.fileno())

    emit("probe_start t=%d relay=%s target=%s interval=%s"
         % (int(time.time() * 1000), args.relay, args.target, args.interval))
    prev = None
    while True:
        result, duration_ms, error = probe_once(
            args.relay, secret, args.target, args.timeout)
        line = "t=%d result=%s duration_ms=%d" % (
            int(time.time() * 1000), result, duration_ms)
        if error:
            line += " error=" + error.replace("\n", " ")
        if prev is not None and result != prev:
            line += " transition=%s->%s" % (prev, result)
        emit(line)
        prev = result
        if args.once:
            return 0 if result == "present" else 1
        time.sleep(args.interval)


if __name__ == "__main__":
    raise SystemExit(main())
