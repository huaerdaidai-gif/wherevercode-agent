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
import sqlite3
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
_http_5xx_events = deque()  # in-process fallback / pre-configure buffer
_dropped = 0
_configured_path = None  # sidecar SQLite file, set at startup / collect


def _sidecar_path(db_path):
    """Persistent 5xx window file beside the main DB (never returned)."""
    if not db_path or db_path == ":memory:":
        return None
    return os.path.join(os.path.dirname(os.path.abspath(db_path)),
                        "platform_http_errors.sqlite3")


def _env_sidecar_path(environ=None):
    env = os.environ if environ is None else environ
    explicit = (env.get("V5_HTTP_ERROR_DB") or "").strip()
    if explicit:
        return explicit
    return _sidecar_path((env.get("V5_DB_PATH") or env.get("V5_DB")
                          or "").strip() or None)


def _resolved_path():
    return _configured_path or _env_sidecar_path()


def _connect(path):
    parent = os.path.dirname(os.path.abspath(path))
    os.makedirs(parent, mode=0o700, exist_ok=True)
    conn = sqlite3.connect(path, timeout=2)
    try:
        conn.execute("PRAGMA busy_timeout=2000")
        conn.execute("PRAGMA journal_mode=WAL")
        conn.execute(
            "CREATE TABLE IF NOT EXISTS http_5xx_events "
            "(ts REAL NOT NULL, code INTEGER NOT NULL)")
        conn.execute(
            "CREATE INDEX IF NOT EXISTS idx_http_5xx_ts "
            "ON http_5xx_events(ts)")
        conn.execute(
            "CREATE TABLE IF NOT EXISTS http_5xx_meta "
            "(key TEXT PRIMARY KEY, value INTEGER NOT NULL)")
    except Exception:
        conn.close()
        raise
    return conn


def _persist_locked(path, events, now):
    """Insert events, prune the 24h window and cap; return dropped total.

    Caller holds _lock. Raises on storage failure so the caller can fall
    back to the in-process buffer instead of losing the event silently.
    """
    conn = _connect(path)
    try:
        with conn:
            if events:
                conn.executemany(
                    "INSERT INTO http_5xx_events(ts, code) VALUES (?, ?)",
                    list(events))
            conn.execute("DELETE FROM http_5xx_events WHERE ts < ?",
                         (now - _WINDOW_SECONDS,))
            total = conn.execute(
                "SELECT COUNT(*) FROM http_5xx_events").fetchone()[0]
            excess = total - _MAX_EVENTS
            if excess > 0:
                conn.execute(
                    "DELETE FROM http_5xx_events WHERE rowid IN "
                    "(SELECT rowid FROM http_5xx_events "
                    "ORDER BY ts, rowid LIMIT ?)", (excess,))
                conn.execute(
                    "INSERT INTO http_5xx_meta(key, value) VALUES "
                    "('dropped', ?) ON CONFLICT(key) DO UPDATE SET "
                    "value = value + excluded.value", (excess,))
            row = conn.execute(
                "SELECT value FROM http_5xx_meta WHERE key='dropped'"
            ).fetchone()
        return int(row[0]) if row else 0
    finally:
        conn.close()


def configure_http_error_store(db_path):
    """Point the 24h window at the sidecar beside db_path and flush.

    Called from platform.py startup (args.db) and from collect_status
    (store.db_path), so events buffered before configuration and events
    persisted by a previous process both land in the same window.
    Returns True when persistent storage is usable.
    """
    global _configured_path
    path = _sidecar_path(db_path)
    if path is None:
        return False
    with _lock:
        _configured_path = path
        try:
            _persist_locked(path, list(_http_5xx_events), time.time())
        except Exception:
            return False
        _http_5xx_events.clear()
        return True


def record_http_status(status, now=None):
    """Record one served HTTP status for the trailing-24h 5xx counts.

    Called from the handler's central _send_json/_send_text. Only 5xx
    codes are kept; 530 is counted separately on read because the
    dashboard tracks tunnel/origin 530s apart from other 5xx. Events
    persist in a sidecar SQLite window beside the main DB (configured
    at startup, or derived from V5_DB_PATH/V5_DB), so a process restart
    does not clear the 24h counts. Storage failure falls back to the
    in-process buffer and is reported as such, never as persistent.
    """
    try:
        code = int(status)
    except (TypeError, ValueError):
        return
    if not 500 <= code <= 599:
        return
    stamp = time.time() if now is None else float(now)
    with _lock:
        path = _resolved_path()
        if path:
            try:
                _persist_locked(
                    path, list(_http_5xx_events) + [(stamp, code)], stamp)
                _http_5xx_events.clear()
                return
            except Exception:
                pass  # fall through to the in-process buffer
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
        _http_5xx_events.popleft()
        _dropped += 1


def http_error_counts_24h(now=None):
    """Trailing-24h origin 5xx counts; edge 530 stays null/uncovered.

    Cloudflare/tunnel edge 530s never reach this process, so
    edge_count_530 is null, edge_530_covered is False and complete is
    False even when the origin window itself is persistent and intact.
    """
    stamp = time.time() if now is None else float(now)
    with _lock:
        path = _resolved_path()
        if path:
            try:
                dropped = _persist_locked(
                    path, list(_http_5xx_events), stamp)
                _http_5xx_events.clear()
                conn = _connect(path)
                try:
                    total, count_530 = conn.execute(
                        "SELECT COUNT(*), COALESCE(SUM(code = 530), 0) "
                        "FROM http_5xx_events WHERE ts >= ?",
                        (stamp - _WINDOW_SECONDS,)).fetchone()
                finally:
                    conn.close()
                return {
                    "window_hours": 24,
                    "origin_count_530": int(count_530),
                    "edge_count_530": None,
                    "count_5xx": int(total),
                    "source": "origin_persistent",
                    "persistent": True,
                    "reset_on_restart": False,
                    "origin_window_complete": dropped == 0,
                    "complete": False,
                    "capacity": _MAX_EVENTS,
                    "dropped": dropped,
                    "edge_530_covered": False,
                }
            except Exception:
                pass  # fall through to the in-process buffer
        _prune_locked(stamp)
        events = list(_http_5xx_events)
        dropped = _dropped
    return {
        "window_hours": 24,
        "origin_count_530": sum(1 for _, code in events if code == 530),
        "edge_count_530": None,
        "count_5xx": len(events),
        "source": "origin_in_process",
        "persistent": False,
        "reset_on_restart": True,
        "origin_window_complete": False,
        "complete": False,
        "capacity": _MAX_EVENTS,
        "dropped": dropped,
        "edge_530_covered": False,
    }


def _reset_http_error_events():
    """Test hook: clear the buffer and any configured persistent window."""
    global _dropped, _configured_path
    with _lock:
        _http_5xx_events.clear()
        _dropped = 0
        path, _configured_path = _configured_path, None
        if path:
            try:
                conn = _connect(path)
                try:
                    with conn:
                        conn.execute("DELETE FROM http_5xx_events")
                        conn.execute("DELETE FROM http_5xx_meta")
                finally:
                    conn.close()
            except Exception:
                pass


def _simulate_process_restart_for_test():
    """Test hook: drop in-process state only; persisted events survive."""
    global _dropped, _configured_path
    with _lock:
        _http_5xx_events.clear()
        _dropped = 0
        _configured_path = None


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
        configure_http_error_store(db_path)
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
