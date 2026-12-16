"""P0: run Hand inside the app process (Chaquopy) as a restartable subsystem.

Config changes while the Hand thread is alive are applied to the relay
bridge in place (hand_server.set_tcp_relay); they are never silently
ignored. The status file is rewritten on every start() call and refreshed
every few seconds with the live relay state (registered / last error), so
the diagnostics page always shows current truth instead of a stale line.
"""
import os
import threading
import time

_thread = None
_status = "stopped"
_applied = None  # (relay_addr, relay_secret) currently in effect
_state_dir = ""
_status_thread_started = False
_log_dir = ""
_lock = threading.Lock()


def _status_path():
    return os.path.join(os.path.dirname(_state_dir), "hand-host-status.txt")


def _relay_state_text():
    try:
        import hand_server
        state = hand_server.tcp_relay_state()
    except Exception:
        return "relay_state=unknown"
    if not state.get("addr"):
        return "relay_state=off"
    if state.get("registered"):
        return "relay_state=registered"
    err = (state.get("last_error") or "").replace("\n", " ")[:200]
    return "relay_state=not_registered last_error=%s" % (err or "none_yet")


def _pair_code_text():
    try:
        import json as _json
        path = os.path.join(_state_dir, "pair_code.json")
        data = _json.loads(open(path, encoding="utf-8").read())
        code = str(data.get("code", "")).strip()
        if code and not data.get("consumed") and not data.get("revoked"):
            return "pair_code=%s" % code
    except Exception:
        pass
    return "pair_code=none"


def _write_status():
    if not _state_dir:
        return
    addr, secret = _applied or ("", "")
    try:
        with open(_status_path(), "w", encoding="utf-8") as fh:
            fh.write(
                "relay=%s secret=%s status=%s %s updated=%s"
                % (
                    addr or "none",
                    "set" if secret else "empty",
                    _status,
                    _relay_state_text(),
                    time.strftime("%H:%M:%S"),
                )
                + " " + _pair_code_text() + "\n"
                )
    except Exception:
        pass


def _status_loop():
    while True:
        time.sleep(5)
        _write_status()


_last_beat = [0.0]


def _watchdog_loop():
    import sys, traceback
    path = os.path.join(_log_dir, "hand-host-heartbeat-python.log")
    started = time.monotonic()
    dumped_for = 0.0
    while True:
        time.sleep(1)
        ref = _last_beat[0] or started
        if time.monotonic() - ref > 3 and dumped_for != ref:
            dumped_for = ref
            try:
                with open(path, "a", encoding="utf-8") as fh:
                    fh.write("watchdog stall t=%d\n" % int(time.time() * 1000))
                    for tid, frame in sys._current_frames().items():
                        fh.write("thread %s\n" % tid)
                        fh.write("".join(traceback.format_stack(frame)))
                    fh.flush(); os.fsync(fh.fileno())
            except Exception:
                pass


def _heartbeat_loop():
    path = os.path.join(_log_dir, "hand-host-heartbeat-python.log")
    try:
        with open(path, "a", encoding="utf-8") as fh:
            fh.write("session pid=%d t=%d\n" % (os.getpid(), int(time.time() * 1000)))
    except Exception:
        pass
    while True:
        try:
            boot = time.clock_gettime(time.CLOCK_BOOTTIME)
            mono = time.clock_gettime(time.CLOCK_MONOTONIC)
            stat = open("/proc/self/stat").read().rsplit(") ", 1)[-1].split()
            with open(path, "a", encoding="utf-8") as fh:
                fh.write("t=%d boottime=%.3f monotonic=%.3f pid=%d utime=%s stime=%s\n"
                         % (int(time.time() * 1000), boot, mono, os.getpid(),
                            stat[11], stat[12]))
                fh.flush()
                os.fsync(fh.fileno())
            _last_beat[0] = time.monotonic()
        except Exception:
            pass
        time.sleep(1)


def start(state_dir, relay_addr, relay_secret, log_dir=None):
    global _thread, _status, _applied, _state_dir, _status_thread_started, _log_dir
    _log_dir = log_dir or os.path.dirname(state_dir)
    with _lock:
        _state_dir = state_dir
        wanted = (relay_addr or "", relay_secret or "")
        os.makedirs(state_dir, exist_ok=True)
        if _thread is not None and _thread.is_alive():
            if wanted == _applied:
                _write_status()
                return _status
            # Config changed under a live Hand: re-point the relay bridge
            # instead of pretending the restart applied it.
            try:
                import hand_server
                hand_server.set_tcp_relay(wanted[0], wanted[1])
                _applied = wanted
            except Exception as exc:  # noqa: BLE001
                _status = "error: relay reconfig failed: %s" % exc
            _write_status()
            return _status
        try:
            os.remove(os.path.join(os.path.dirname(state_dir), "hand-host-error.txt"))
        except OSError:
            pass
        _applied = wanted
        _status = "starting"
        _write_status()
        if not _status_thread_started:
            _status_thread_started = True
            threading.Thread(target=_status_loop, daemon=True,
                             name="hand-host-status").start()
            threading.Thread(target=_heartbeat_loop, daemon=True,
                             name="hand-host-heartbeat").start()
            threading.Thread(target=_watchdog_loop, daemon=True,
                             name="hand-host-watchdog").start()

        def run():
            global _status
            try:
                import hand_server
                _status = "running"
                _write_status()
                hand_server.serve(
                    state_dir=state_dir, device_id="app-host",
                    display_name="App Host", host="0.0.0.0", port=18743,
                    tcp_relay=wanted[0], tcp_relay_secret=wanted[1],
                )
                _status = "stopped"
            except Exception as exc:  # noqa: BLE001
                _status = "error: %s" % exc
                try:
                    import traceback
                    err_path = os.path.join(os.path.dirname(state_dir),
                                            "hand-host-error.txt")
                    with open(err_path, "w", encoding="utf-8") as fh:
                        fh.write(traceback.format_exc())
                except Exception:
                    pass
            _write_status()

        _thread = threading.Thread(target=run, daemon=True, name="hand-host")
        _thread.start()
        return "starting"


def status():
    return _status
