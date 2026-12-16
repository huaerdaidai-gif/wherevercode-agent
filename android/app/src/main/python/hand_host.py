"""P0: run Hand inside the app process (Chaquopy) as a restartable subsystem."""
import os
import threading

_thread = None
_status = "stopped"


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
                try:
                    import p3_opencode
                    # Final dispatch env BEFORE prepare/probe: the ACP
                    # probe must run with the same PATH/search-dirs/HOME
                    # and cwd Hand later dispatches with, or `available`
                    # proves a different environment than dispatch uses.
                    bin_dir = os.path.join(state_dir, "p3", "bin")
                    prev = os.environ.get("WHEREVERCODE_AGENT_SEARCH_DIRS", "")
                    if bin_dir not in prev.split(os.pathsep):
                        os.environ["WHEREVERCODE_AGENT_SEARCH_DIRS"] = (
                            bin_dir + (os.pathsep + prev if prev else ""))
                    # PATH too: adapter resolve_binary uses shutil.which,
                    # ACP discovery uses the search-dirs env above.
                    path = os.environ.get("PATH", "")
                    if bin_dir not in path.split(os.pathsep):
                        os.environ["PATH"] = bin_dir + os.pathsep + path
                    os.environ["HOME"] = state_dir
                    wrapper = p3_opencode.prepare(
                        state_dir, shim_dir,
                        tarball_path=import_path or None,
                        env=dict(os.environ), cwd=state_dir)
                    err = os.path.join(state_dir, "p3-error.txt")
                    if os.path.exists(err):
                        os.remove(err)
                    if import_path and os.path.exists(import_path):
                        os.remove(import_path)
                except Exception as exc:  # noqa: BLE001
                    with open(os.path.join(state_dir, "p3-error.txt"), "w") as fh:
                        fh.write("p3 opencode prepare failed: %s" % exc)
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
