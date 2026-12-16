"""P0: run Hand inside the app process (Chaquopy) as a restartable subsystem."""
import os
import threading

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


def start(state_dir, relay_addr, relay_token, shim_dir="", import_path=""):
    global _thread, _status
    if _thread is not None and _thread.is_alive():
        return _status
    os.makedirs(state_dir, exist_ok=True)

    def run():
        global _status
        try:
            import hand_server
            # P3: register bundled opencode for ACP discovery. Failure is
            # recorded, never blocks Hand itself.
            if shim_dir:
                prepare_p3(state_dir, shim_dir, import_path)
            _status = "running"
            hand_server.serve(
                state_dir=state_dir, device_id="app-host", display_name="App Host", host="0.0.0.0", port=18743,
                tcp_relay=relay_addr or "", tcp_relay_secret=relay_token or "",
            )
            _status = "stopped"
        except Exception as exc:  # noqa: BLE001
            _status = "error: %s" % exc

    _thread = threading.Thread(target=run, daemon=True, name="hand-host")
    _thread.start()
    return "starting"


def status():
    return _status
