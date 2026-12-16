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
_p3_lock = threading.Lock()


def _p3_env(state_dir):
    bin_dir = os.path.join(state_dir, "p3", "bin")
    prev = os.environ.get("WHEREVERCODE_AGENT_SEARCH_DIRS", "")
    if bin_dir not in prev.split(os.pathsep):
        os.environ["WHEREVERCODE_AGENT_SEARCH_DIRS"] = (
            bin_dir + (os.pathsep + prev if prev else ""))
    path = os.environ.get("PATH", "")
    if bin_dir not in path.split(os.pathsep):
        os.environ["PATH"] = bin_dir + os.pathsep + path
    os.environ["HOME"] = state_dir
    # Same writable dirs the ACP probe uses, so real dispatch inherits
    # them too (App sandbox has no usable /tmp or XDG dirs).
    try:
        import p3_opencode
        os.environ.update(p3_opencode.ensure_sandbox_env(os.environ,
                                                         state_dir))
    except Exception:
        pass
    return bin_dir


def prepare_p3(state_dir, shim_dir, import_path=""):
    """Run P3 import/download/extract NOW, even while Hand serves.

    Root cause of 308 dead import: start() early-returns while the
    server thread lives, and stop/startService never stops that
    thread, so an imported tarball was never extracted and no
    p3-status.json was ever written. This entry is callable any
    time; serialized so import/refresh cannot race."""
    if not _p3_lock.acquire(blocking=False):
        return "busy"
    try:
        import p3_opencode
        _p3_env(state_dir)
        p3_opencode.prepare(
            state_dir, shim_dir,
            tarball_path=import_path or None,
            env=dict(os.environ), cwd=state_dir)
        err = os.path.join(state_dir, "p3-error.txt")
        if os.path.exists(err):
            os.remove(err)
        if import_path and os.path.exists(import_path):
            os.remove(import_path)
        return "ready"
    except Exception as exc:  # noqa: BLE001 - status file carries it
        with open(os.path.join(state_dir, "p3-error.txt"), "w") as fh:
            fh.write("p3 opencode prepare failed: %s" % exc)
        return "error: %s" % exc
    finally:
        _p3_lock.release()


_applied = None  # (relay_addr, relay_secret) currently in effect
_state_dir = ""
_status_thread_started = False
_log_dir = ""
_session_id = ""
_lock = threading.Lock()
_log_lock = threading.Lock()
_last_beat = [0.0]
_LOG_MAX = 5_000_000
_log_failures = [0]
_faulthandler_fh = None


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
    base = "relay=%s secret=%s status=%s %s updated=%s t=%d log_failures=%d" % (
        addr or "none",
        "set" if secret else "empty",
        _status,
        _relay_state_text(),
        time.strftime("%H:%M:%S"),
        int(time.time() * 1000),
        _log_failures[0],
    ) + " hand_alive=%d" % (1 if (_thread is not None and _thread.is_alive()) else 0)
    try:
        with open(_status_path(), "w", encoding="utf-8") as fh:
            fh.write(base + " " + _pair_code_text() + "\n")
    except Exception:
        pass
    # External copy for adb pull; no pair code outside the app sandbox.
    if _log_dir and os.path.abspath(_log_dir) != os.path.abspath(
            os.path.dirname(_state_dir)):
        try:
            with open(os.path.join(_log_dir, "hand-host-status.txt"),
                      "w", encoding="utf-8") as fh:
                fh.write(base + "\n")
        except Exception:
            pass


def _status_loop():
    last_relay = None
    while True:
        time.sleep(5)
        _write_status()
        current = _relay_state_text()
        if last_relay is None or current != last_relay:
            try:
                _append_event("relay_change t=%d %s\n"
                              % (int(time.time() * 1000), current))
            except Exception:
                pass
        last_relay = current


def _heartbeat_path():
    return os.path.join(_log_dir, "hand-host-heartbeat-python.log")


def _rotate_if_needed(path):
    try:
        if os.path.exists(path) and os.path.getsize(path) > _LOG_MAX:
            old = path + ".1"
            if os.path.exists(old):
                os.remove(old)
            os.replace(path, old)
    except OSError:
        pass


def _append_file(path, text):
    with _log_lock:
        _rotate_if_needed(path)
        try:
            with open(path, "a", encoding="utf-8") as fh:
                fh.write(text)
                fh.flush()
                os.fsync(fh.fileno())
        except Exception:
            _log_failures[0] += 1
            raise


def _append_log(text):
    _append_file(_heartbeat_path(), text)


def _append_event(text):
    _append_file(os.path.join(_log_dir, "hand-host-events.log"), text)


def _watchdog_loop():
    import sys, traceback
    started = time.monotonic()
    dumped_for = None
    while True:
        time.sleep(1)
        ref = _last_beat[0] or started
        now = time.monotonic()
        if dumped_for is not None and _last_beat[0] > dumped_for:
            try:
                _append_event("watchdog recovered t=%d stall_s=%.1f\n"
                            % (int(time.time() * 1000), _last_beat[0] - dumped_for))
            except Exception:
                pass
            dumped_for = None
        if now - ref > 3 and dumped_for != ref:
            names = {t.ident: t.name for t in threading.enumerate()}
            chunks = ["watchdog stall t=%d first_beat=%s\n"
                      % (int(time.time() * 1000), bool(_last_beat[0]))]
            for tid, frame in sys._current_frames().items():
                chunks.append("thread %s name=%s\n" % (tid, names.get(tid, "?")))
                chunks.append("".join(traceback.format_stack(frame)))
            try:
                _append_event("".join(chunks))
                dumped_for = ref
            except Exception:
                pass  # retry next second; do not mark dumped on failure


def _heartbeat_loop():
    try:
        _append_event("session src=py session_id=%s pid=%d t=%d dir=%s\n"
                    % (_session_id, os.getpid(), int(time.time() * 1000), _log_dir))
    except Exception:
        pass
    while True:
        try:
            boot = time.clock_gettime(time.CLOCK_BOOTTIME)
            mono = time.clock_gettime(time.CLOCK_MONOTONIC)
            stat = open("/proc/self/stat").read().rsplit(") ", 1)[-1].split()
            _append_log(
                "t=%d boottime=%.3f monotonic=%.3f pid=%d utime=%s stime=%s\n"
                % (int(time.time() * 1000), boot, mono, os.getpid(),
                   stat[11], stat[12]))
            _last_beat[0] = time.monotonic()
            if _faulthandler_fh is not None:
                try:
                    import faulthandler
                    faulthandler.cancel_dump_traceback_later()
                    faulthandler.dump_traceback_later(
                        10, repeat=False, file=_faulthandler_fh)
                except Exception:
                    pass
        except Exception:
            pass
        time.sleep(1)


def start(state_dir, relay_addr, relay_secret, shim_dir="", import_path="", log_dir=None, session_id=""):
    global _thread, _status, _applied, _state_dir, _status_thread_started
    global _log_dir, _session_id
    _log_dir = log_dir or os.path.dirname(state_dir)
    if session_id and session_id != _session_id:
        _session_id = session_id
        if _status_thread_started:
            try:
                _append_event("session src=py session_id=%s pid=%d t=%d dir=%s\n"
                            % (_session_id, os.getpid(),
                               int(time.time() * 1000), _log_dir))
            except Exception:
                pass
    with _lock:
        _state_dir = state_dir
        wanted = (relay_addr or "", relay_secret or "")
        os.makedirs(state_dir, exist_ok=True)
        if _thread is not None and _thread.is_alive():
            if shim_dir:
                prepare_p3(state_dir, shim_dir, import_path)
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
        global _faulthandler_fh
        if _faulthandler_fh is None:
            try:
                _faulthandler_fh = open(
                    os.path.join(_log_dir, "hand-host-faulthandler.log"),
                    "a", encoding="utf-8")
                _faulthandler_fh.write(
                    "session session_id=%s pid=%d t=%d\n"
                    % (_session_id, os.getpid(), int(time.time() * 1000)))
                _faulthandler_fh.flush()
            except Exception:
                _faulthandler_fh = None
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
                # P3: register bundled opencode for ACP discovery.
                # Failure is recorded, never blocks Hand itself.
                if shim_dir:
                    prepare_p3(state_dir, shim_dir, import_path)
                _status = "running"
                _write_status()
                hand_server.serve(
                    state_dir=state_dir, device_id="app-host",
                    display_name="App Host", host="0.0.0.0", port=18743,
                    tcp_relay=wanted[0], tcp_relay_secret=wanted[1],
                )
                _status = "stopped"
                _append_event("hand_exit t=%d session_id=%s status=stopped\n"
                              % (int(time.time() * 1000), _session_id))
            except Exception as exc:  # noqa: BLE001
                _append_event("hand_exit t=%d session_id=%s status=error err=%s\n"
                              % (int(time.time() * 1000), _session_id, exc))
                _status = "error: %s" % exc
                try:
                    import traceback
                    text = "error t=%d session_id=%s\n%s" % (
                        int(time.time() * 1000), _session_id,
                        traceback.format_exc())
                    for base in {os.path.dirname(state_dir), _log_dir}:
                        if not base:
                            continue
                        try:
                            err = os.path.join(base, "hand-host-error.txt")
                            _rotate_if_needed(err)
                            with open(err, "a", encoding="utf-8") as fh:
                                fh.write(text)
                        except Exception:
                            pass
                except Exception:
                    pass
            _write_status()

        _thread = threading.Thread(target=run, daemon=True, name="hand-host")
        _thread.start()
        return "starting"


def status():
    return _status
