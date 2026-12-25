"""Read-only platform status for the quota/task dashboard server cell.

GET /api/open/v1/platform/status (wired in platform.py Handler.do_GET).

Auth follows the existing coordinator/token口径 (same as
supervision_stream): Bearer token required, missing/invalid -> 401,
authenticated but neither owner nor coordinator scope -> 403.

The payload is deliberately leak-free: no token values, no filesystem
paths, no node credentials. Disk/backup locations stay server-side;
only sizes and timestamps are returned. Unknown values are null,
never fabricated (e.g. no backup configured -> last_backup_at null).
"""

import os
import shutil
import threading
import time
from collections import deque
from datetime import datetime, timezone

# Import time approximates process start: platform.py imports this
# module at startup, before it begins serving.
PROCESS_STARTED_AT = time.time()

_WINDOW_SECONDS = 24 * 3600
_MAX_EVENTS = 100000
_lock = threading.Lock()
_http_5xx_events = deque()
_dropped = 0


def record_http_status(status, now=None):
    """Record one served HTTP status for the trailing-24h 5xx counts.

    Called from the handler's central _send_json/_send_text. Only 5xx
    codes are kept; 530 is counted separately on read because the
    dashboard tracks tunnel/origin 530s apart from other 5xx.
    """
    try:
        code = int(status)
    except (TypeError, ValueError):
        return
    if not 500 <= code <= 599:
        return
    stamp = time.time() if now is None else float(now)
    with _lock:
        _http_5xx_events.append((stamp, code))
        _prune_locked(stamp)


def _prune_locked(now):
    cutoff = now - _WINDOW_SECONDS
    # Events normally arrive in time order, but filter rather than
    # pop-left so a late/out-of-order stamp cannot hide behind newer
    # entries and survive past the window.
    kept = [event for event in _http_5xx_events if event[0] >= cutoff]
    if len(kept) != len(_http_5xx_events):
        _http_5xx_events.clear()
        _http_5xx_events.extend(kept)
    global _dropped
    while len(_http_5xx_events) > _MAX_EVENTS:
        _http_5xx_events.popleft(); _dropped += 1


def http_error_counts_24h(now=None):
    stamp = time.time() if now is None else float(now)
    with _lock:
        _prune_locked(stamp)
        events = list(_http_5xx_events)
    return {
        "window_hours": 24,
        "origin_count_530": sum(1 for _, code in events if code == 530), "edge_count_530": None,
        "count_5xx": len(events), "source": "origin_in_process", "complete": False, "reset_on_restart": True, "capacity": _MAX_EVENTS, "dropped": _dropped, "edge_530_covered": False,
    }


def _reset_http_error_events():
    """Test hook: clear the in-process 5xx ring."""
    global _dropped
    with _lock:
        _http_5xx_events.clear(); _dropped = 0


def _iso(epoch):
    if epoch is None:
        return None
    return datetime.fromtimestamp(epoch, timezone.utc).isoformat()


def _cpu_fields(getloadavg=os.getloadavg, cpu_count=os.cpu_count):
    try:
        load1, load5, load15 = (float(v) for v in getloadavg())
    except (OSError, ValueError, TypeError):
        return {"cpu_count": cpu_count(), "load_1m": None, "load_5m": None,
                "load_15m": None, "load_ratio_1m": None}
    count = cpu_count() or None
    percent = None
    if count:
        percent = round(load1 / count, 3)
    return {"cpu_count": count, "load_1m": round(load1, 2),
            "load_5m": round(load5, 2), "load_15m": round(load15, 2),
            "load_ratio_1m": percent}


def _memory_fields(meminfo_path="/proc/meminfo"):
    fields = {"total_bytes": None, "available_bytes": None,
              "used_percent": None}
    try:
        values = {}
        with open(meminfo_path, "r", encoding="utf-8") as handle:
            for line in handle:
                key, _, rest = line.partition(":")
                parts = rest.split()
                if parts and parts[0].isdigit():
                    values[key.strip()] = int(parts[0]) * 1024  # kB -> bytes
        total = values.get("MemTotal")
        available = values.get("MemAvailable")
        if total:
            fields["total_bytes"] = total
            fields["available_bytes"] = available
            if available is not None:
                fields["used_percent"] = round(
                    (total - available) / total * 100, 1)
    except OSError:
        pass
    return fields


def _disk_fields(path):
    fields = {"total_bytes": None, "used_bytes": None, "free_bytes": None,
              "used_percent": None}
    try:
        usage = shutil.disk_usage(path or ".")
    except OSError:
        return fields
    fields["total_bytes"] = usage.total
    fields["used_bytes"] = usage.used
    fields["free_bytes"] = usage.free
    if usage.total:
        fields["used_percent"] = round(usage.used / usage.total * 100, 1)
    return fields


def _last_backup_at(environ=None):
    """Epoch of the most recent backup, or None when unconfigured.

    Sources, in order: V5_LAST_BACKUP_AT (epoch seconds or ISO-8601,
    written by the backup job), else the newest file mtime under
    V5_BACKUP_DIR. The directory itself is never returned.
    """
    env = os.environ if environ is None else environ
    raw = (env.get("V5_LAST_BACKUP_AT") or "").strip()
    if raw:
        try:
            return float(raw)
        except ValueError:
            try:
                parsed = datetime.fromisoformat(raw.replace("Z", "+00:00"))
            except ValueError:
                return None
            if parsed.tzinfo is None:
                parsed = parsed.replace(tzinfo=timezone.utc)
            return parsed.timestamp()
    backup_dir = (env.get("V5_BACKUP_DIR") or "").strip()
    if backup_dir:
        newest = None
        try:
            with os.scandir(backup_dir) as entries:
                for entry in entries:
                    try:
                        if entry.is_file():
                            mtime = entry.stat().st_mtime
                            if newest is None or mtime > newest:
                                newest = mtime
                    except OSError:
                        continue
        except OSError:
            return None
        return newest
    return None


def collect_status(server_name, version, db_path=None, now=None,
                   environ=None, started_at=None):
    stamp = time.time() if now is None else float(now)
    started = PROCESS_STARTED_AT if started_at is None else float(started_at)
    disk_path = None
    if db_path:
        disk_path = os.path.dirname(os.path.abspath(db_path))
    return {
        "ok": True,
        "server": server_name,
        "version": version,
        "started_at": _iso(started),
        "uptime_seconds": max(0, int(stamp - started)),
        "cpu": _cpu_fields(),
        "memory": _memory_fields(),
        "disk": _disk_fields(disk_path),
        "backup": {"last_backup_at": _iso(_last_backup_at(environ))},
        "http_errors_24h": http_error_counts_24h(stamp),
    }


def handle_get(handler, store, server_name, version):
    """GET /api/open/v1/platform/status. Read-only; sends one JSON reply."""
    auth = handler.headers.get("Authorization") or ""
    token = auth[len("Bearer "):].strip() if auth.startswith("Bearer ") else ""
    if not token:
        handler._send_json(401, {"ok": False, "error": "need_token"})
        return
    try:
        agent = store.authenticate(token)
    except Exception as exc:  # PlatformError carries code/message
        code = getattr(exc, "code", None) or "invalid_token"
        handler._send_json(401, {"ok": False, "error": code})
        return
    scopes = agent.get("scopes") or []
    if "owner" not in scopes and "coordinator" not in scopes:
        handler._send_json(403, {"ok": False, "error": "status_forbidden"})
        return
    handler._send_json(200, collect_status(
        server_name, version, db_path=getattr(store, "db_path", None)))
