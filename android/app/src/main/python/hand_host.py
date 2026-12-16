"""P0: run Hand inside the app process (Chaquopy) as a restartable subsystem."""
import os
import threading

_thread = None
_status = "stopped"


def start(state_dir, relay_addr, relay_token):
    global _thread, _status
    if _thread is not None and _thread.is_alive():
        return _status
    os.makedirs(state_dir, exist_ok=True)
    try:
        os.remove(os.path.join(os.path.dirname(state_dir), "hand-host-error.txt"))
    except OSError:
        pass
    try:
        status_path = os.path.join(os.path.dirname(state_dir), "hand-host-status.txt")
        with open(status_path, "w", encoding="utf-8") as fh:
            fh.write("relay=%s token=%s" % (relay_addr or "none", "set" if relay_token else "empty"))
    except Exception:
        pass

    def run():
        global _status
        try:
            import hand_server
            _status = "running"
            hand_server.serve(
                state_dir=state_dir, device_id="app-host", display_name="App Host", host="0.0.0.0", port=18743,
                tcp_relay=relay_addr or "", tcp_relay_secret=relay_token or "",
            )
            _status = "stopped"
        except Exception as exc:  # noqa: BLE001
            _status = "error: %s" % exc
            try:
                import traceback
                err_path = os.path.join(os.path.dirname(state_dir), "hand-host-error.txt")
                with open(err_path, "w", encoding="utf-8") as fh:
                    fh.write(traceback.format_exc())
            except Exception:
                pass

    _thread = threading.Thread(target=run, daemon=True, name="hand-host")
    _thread.start()
    return "starting"


def status():
    return _status
