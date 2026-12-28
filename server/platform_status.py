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
_http_5xx_events = deque()  # in-process fallback only, see below
_dropped = 0
_last_dropped_at = None
_last_persistence_failure_at = None
_db_path = None

# Origin 5xx events persist in the platform's own SQLite database
# (same file as the Store, WAL), so the trailing-24h window survives
# a service restart instead of clearing. platform.py wires the path
# at startup via configure_persistence(store.db_path); collect_status
# also configures from its db_path argument. Without a usable path
# (None / ":memory:" / write failure) recording falls back to the
# in-process ring and the payload says so (source/reset_on_restart).
# A persistence failure cannot record itself in the failing DB, so
# it also writes a sidecar marker next to the DB file
# (<db>.platform-status-degraded, epoch of latest failure). On the
# next successful DB access the marker is migrated into the meta
# table (last_persistence_failure_at) and removed, so the degraded
# window survives process restarts and DB recovery instead of
# origin_complete flipping back to True over a lost fallback ring.
# Edge (Cloudflare/tunnel) 530s never reach this process and have no
# verifiable source here, so edge_count_530 stays null and
# complete/edge_530_covered stay False; origin_complete covers only
# the origin window (persistent, nothing dropped/failed in-window).
_SCHEMA = (
    "CREATE TABLE IF NOT EXISTS platform_http_5xx_events ("
    " ts REAL NOT NULL, code INTEGER NOT NULL);"
    "CREATE INDEX IF NOT EXISTS idx_platform_http_5xx_ts"
    " ON platform_http_5xx_events(ts);"
    "CREATE TABLE IF NOT EXISTS platform_http_5xx_meta ("
    " key TEXT PRIMARY KEY, value REAL NOT NULL);"
)


def _connect_locked():
    conn = sqlite3.connect(_db_path, timeout=5)
    try:
        conn.executescript(_SCHEMA)
    except Exception:
        conn.close()
        raise
    return conn


def _degraded_marker_path():
    return (_db_path + ".platform-status-degraded") if _db_path else None


def _note_persistence_failure_locked(stamp):
    """Remember a persistence failure in memory and on disk.

    The sidecar write is best-effort: if the DB directory itself is
    unwritable nothing can persist, and the in-process timestamp
    still degrades this process. Never raises.
    """
    global _last_persistence_failure_at
    if (_last_persistence_failure_at is None
            or stamp > _last_persistence_failure_at):
        _last_persistence_failure_at = stamp
    path = _degraded_marker_path()
    if path:
        try:
            with open(path, "w", encoding="utf-8") as handle:
                handle.write(repr(float(stamp)))
        except OSError:
            pass


def _read_degraded_marker_locked():
    path = _degraded_marker_path()
    if not path:
        return None
    try:
        with open(path, "r", encoding="utf-8") as handle:
            return float(handle.read().strip())
    except (OSError, ValueError):
        try:
            return os.path.getmtime(path)
        except OSError:
            return None


def _absorb_degraded_marker_locked(conn):
    """Stage sidecar marker into meta; return marker path to delete.

    Caller holds _lock and an open connection. The marker file is
    NOT removed here: the caller must unlink the returned path only
    after conn.commit() succeeds, so a crash or commit failure
    between staging and commit keeps the marker for the next start
    instead of losing the degraded window (GPT round-3 blocker).
    Returns None when no marker was present.
    """
    global _last_persistence_failure_at
    latest = _meta_get_locked(conn, "last_persistence_failure_at")
    marker = _read_degraded_marker_locked()
    if marker is not None and (latest is None or marker > latest):
        latest = marker
        _meta_set_locked(conn, "last_persistence_failure_at", latest)
    if latest is not None and (_last_persistence_failure_at is None
                               or latest > _last_persistence_failure_at):
        _last_persistence_failure_at = latest
    return _degraded_marker_path() if marker is not None else None


def _unlink_marker_after_commit(marker_path):
    if marker_path:
        try:
            os.unlink(marker_path)
        except OSError:
            pass


def configure_persistence(db_path):
    """Point origin-5xx persistence at the platform DB file.

    Returns True when the persistent store is usable. A falsy or
    ":memory:" path disables persistence (in-process fallback).
    Never raises: status recording must not break serving.
    """
    global _db_path, _last_persistence_failure_at
    with _lock:
        if not db_path or db_path == ":memory:":
            _db_path = None
            return False
        _db_path = str(db_path)
        try:
            conn = _connect_locked()
            try:
                marker_path = _absorb_degraded_marker_locked(conn)
                conn.commit()
                _unlink_marker_after_commit(marker_path)
            finally:
                conn.close()
        except Exception:
            _note_persistence_failure_locked(time.time())
            return False
        return True


def _meta_get_locked(conn, key):
    row = conn.execute(
        "SELECT value FROM platform_http_5xx_meta WHERE key=?",
        (key,)).fetchone()
    return None if row is None else float(row[0])


def _meta_set_locked(conn, key, value):
    conn.execute(
        "INSERT INTO platform_http_5xx_meta(key, value) VALUES(?,?)"
        " ON CONFLICT(key) DO UPDATE SET value=excluded.value",
        (key, float(value)))


def _prune_db_locked(conn, now):
    """Drop out-of-window rows, then cap at _MAX_EVENTS newest.

    Cap-trimmed rows still inside the window count as dropped
    (persisted), so origin_complete can report the undercount.
    """
    cutoff = now - _WINDOW_SECONDS
    conn.execute(
        "DELETE FROM platform_http_5xx_events WHERE ts < ?", (cutoff,))
    total = conn.execute(
        "SELECT COUNT(*) FROM platform_http_5xx_events").fetchone()[0]
    excess = total - _MAX_EVENTS
    if excess > 0:
        conn.execute(
            "DELETE FROM platform_http_5xx_events WHERE rowid IN"
            " (SELECT rowid FROM platform_http_5xx_events"
            "  ORDER BY ts ASC, rowid ASC LIMIT ?)", (excess,))
        dropped = (_meta_get_locked(conn, "dropped") or 0) + excess
        _meta_set_locked(conn, "dropped", dropped)
        _meta_set_locked(conn, "last_dropped_at", now)


def record_http_status(status, now=None):
    """Record one served HTTP status for the trailing-24h 5xx counts.

    Called from the handler's central _send_json/_send_text. Only 5xx
    codes are kept; origin 530 is counted separately on read because
    the dashboard tracks it apart from other 5xx. Persistence
    failures fall back to the in-process ring and are timestamped
    for origin_complete; they never raise into the response path.
    """
    global _last_persistence_failure_at
    try:
        code = int(status)
    except (TypeError, ValueError):
        return
    if not 500 <= code <= 599:
        return
    stamp = time.time() if now is None else float(now)
    with _lock:
        if _db_path:
            try:
                conn = _connect_locked()
                try:
                    conn.execute(
                        "INSERT INTO platform_http_5xx_events(ts, code)"
                        " VALUES(?,?)", (stamp, code))
                    _prune_db_locked(conn, stamp)
                    conn.commit()
                finally:
                    conn.close()
                return
            except Exception:
                _note_persistence_failure_locked(stamp)
        _http_5xx_events.append((stamp, code))
        _prune_locked(stamp)


def _prune_locked(now):
    global _dropped, _last_dropped_at
    cutoff = now - _WINDOW_SECONDS
    # Events normally arrive in time order, but filter rather than
    # pop-left so a late/out-of-order stamp cannot hide behind newer
    # entries and survive past the window.
    kept = [event for event in _http_5xx_events if event[0] >= cutoff]
    if len(kept) != len(_http_5xx_events):
        _http_5xx_events.clear()
        _http_5xx_events.extend(kept)
    while len(_http_5xx_events) > _MAX_EVENTS:
        _http_5xx_events.popleft()
        _dropped += 1
        _last_dropped_at = now


def http_error_counts_24h(now=None):
    global _last_persistence_failure_at
    stamp = time.time() if now is None else float(now)
    cutoff = stamp - _WINDOW_SECONDS
    persistent = False
    origin_530 = None
    count_5xx = None
    dropped = _dropped
    last_dropped_at = _last_dropped_at
    with _lock:
        if _db_path:
            try:
                conn = _connect_locked()
                try:
                    _prune_db_locked(conn, stamp)
                    row = conn.execute(
                        "SELECT COUNT(*),"
                        " COALESCE(SUM(code=530),0)"
                        " FROM platform_http_5xx_events"
                        " WHERE ts >= ?", (cutoff,)).fetchone()
                    count_5xx, origin_530 = int(row[0]), int(row[1])
                    marker_path = _absorb_degraded_marker_locked(conn)
                    dropped = int(_meta_get_locked(conn, "dropped") or 0)
                    last_dropped_at = _meta_get_locked(
                        conn, "last_dropped_at")
                    conn.commit()
                    _unlink_marker_after_commit(marker_path)
                finally:
                    conn.close()
                # In-process fallback rows (recorded while the DB was
                # unreachable) still count toward the origin total.
                _prune_locked(stamp)
                fallback = list(_http_5xx_events)
                count_5xx += len(fallback)
                origin_530 += sum(1 for _, c in fallback if c == 530)
                persistent = True
            except Exception:
                _note_persistence_failure_locked(stamp)
        if not persistent:
            _prune_locked(stamp)
            events = list(_http_5xx_events)
            origin_530 = sum(1 for _, c in events if c == 530)
            count_5xx = len(events)
            dropped = _dropped
            last_dropped_at = _last_dropped_at
    failed_in_window = (
        _last_persistence_failure_at is not None
        and _last_persistence_failure_at >= cutoff)
    dropped_in_window = (
        last_dropped_at is not None and last_dropped_at >= cutoff)
    return {
        "window_hours": 24,
        "origin_count_530": origin_530,
        "edge_count_530": None,
        "count_5xx": count_5xx,
        "source": "origin_persistent" if persistent
                  else "origin_in_process",
        "persistent": persistent,
        "complete": False,
        "origin_complete": bool(
            persistent and not failed_in_window
            and not dropped_in_window),
        "reset_on_restart": not persistent,
        "capacity": _MAX_EVENTS,
        "dropped": dropped,
        "edge_530_covered": False,
        "degraded": bool(failed_in_window),
        "last_persistence_failure_at": _iso(
            _last_persistence_failure_at),
    }


def _reset_http_error_events():
    """Test hook: clear fallback ring and persisted events/meta."""
    global _dropped, _last_dropped_at, _last_persistence_failure_at
    with _lock:
        _http_5xx_events.clear()
        _dropped = 0
        _last_dropped_at = None
        _last_persistence_failure_at = None
        marker = _degraded_marker_path()
        if marker:
            try:
                os.unlink(marker)
            except OSError:
                pass
        if _db_path:
            try:
                conn = _connect_locked()
                try:
                    conn.execute(
                        "DELETE FROM platform_http_5xx_events")
                    conn.execute(
                        "DELETE FROM platform_http_5xx_meta")
                    conn.commit()
                finally:
                    conn.close()
            except Exception:
                pass


def _simulate_restart_for_test():
    """Test hook: drop all in-process state, keep the DB path.

    Mirrors a service restart: memory clears, persisted rows/meta
    must carry the window. Reconfigures like startup wiring does.
    """
    global _dropped, _last_dropped_at, _last_persistence_failure_at
    with _lock:
        _http_5xx_events.clear()
        _dropped = 0
        _last_dropped_at = None
        _last_persistence_failure_at = None
        db_path = _db_path
    if db_path:
        configure_persistence(db_path)


def _iso(epoch):
    if epoch is None:
        return None
    return datetime.fromtimestamp(epoch, timezone.utc).isoformat()


def _cpu_fields(getloadavg=None, cpu_count=os.cpu_count):
    # Resolve lazily: os.getloadavg does not exist on some platforms
    # (e.g. Termux/Android), and a default argument would raise
    # AttributeError at import time there. Missing -> load fields null.
    if getloadavg is None:
        getloadavg = getattr(os, "getloadavg", None)
    try:
        if getloadavg is None:
            raise OSError("os.getloadavg unavailable on this platform")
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
        if _db_path != str(db_path):
            configure_persistence(db_path)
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
