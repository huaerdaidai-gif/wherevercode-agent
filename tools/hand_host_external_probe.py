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

Example:
  RELAY_TOKEN=... python3 tools/hand_host_external_probe.py \
      --relay relay.example.com:18744 --target app-host \
      --interval 5 --log external-probe.log
"""
import argparse
import os
import sys
import threading
import time

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)),
                                "..", "server"))
from relay_tcp_client import RelayTcpClient  # noqa: E402


def probe_once(relay, secret, target, timeout):
    """Return (result, duration_ms, error). result: present|absent|error|timeout."""
    client = RelayTcpClient(relay, secret, "control",
                            "external-probe-%d" % os.getpid(), target)
    box = {}

    def run():
        try:
            client.connect_once(timeout=timeout)
            box["present"] = client.target_present
        except Exception as exc:  # noqa: BLE001
            box["error"] = "%s: %s" % (type(exc).__name__, exc)

    started = time.monotonic()
    thread = threading.Thread(target=run, daemon=True)
    thread.start()
    thread.join(timeout + 2)
    duration_ms = int((time.monotonic() - started) * 1000)
    try:
        client.close()
    except Exception:
        pass
    if thread.is_alive():
        return "timeout", duration_ms, "no reply within %ss" % (timeout + 2)
    if "error" in box:
        return "error", duration_ms, box["error"][:200]
    return ("present" if box.get("present") else "absent"), duration_ms, ""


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
