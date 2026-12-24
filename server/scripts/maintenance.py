#!/usr/bin/env python3
"""Periodic housekeeping for a self-hosted WhereverCode server.

Three jobs, all conservative and dry-run by default:

1. Log rotation (copytruncate): a ``*.log`` file larger than
   ``--log-max-bytes`` is copied to ``<name>.log.1`` (older rotations
   shift up, at most ``--log-keep`` are kept) and then truncated in
   place. Truncating instead of renaming keeps the inode, so a
   long-running process appending through an already-open descriptor
   (``nohup ... >> server.log``) keeps writing to the same file.
2. Backup retention: keep only the newest ``--keep-backups`` (default
   2) in each backup category and delete the rest:
   ``data/v5.db.bak-*`` sets (a set is the base file plus its
   ``-wal``/``-shm`` sidecars, always kept or deleted together),
   ``backup-*`` directories in the platform root, and entries under
   ``backups/``. The live database itself never matches the pattern.
3. dbus-daemon leak reaping: some agent CLIs spawn a private
   ``dbus-daemon --session`` per invocation and never exit it; on the
   production phone 232 copies accumulated. Keep the newest
   ``--dbus-keep`` (default 1) same-user session daemons and SIGTERM
   the rest. This bounds the leak; it does not fix the spawner.

Safety rules:
- Nothing is changed without ``--apply``; the default is a dry run
  that only prints what would happen.
- Deletions only ever happen under ``--root`` (resolved), only for
  the exact name patterns above, and symlinks are never followed or
  deleted.
- ``--min-interval-seconds`` with a stamp file lets a once-a-minute
  watchdog loop call this safely: runs inside the interval are a
  no-op. ``--force`` bypasses the throttle.
- Individual failures are reported and do not stop the other jobs;
  the exit code is non-zero if any job failed, so callers that must
  not break (the watchdog) should append ``|| true``.

Example (production Termux layout, every 10 minutes via the watchdog loop):
    python3 maintenance.py --root "$HOME/v5-platform" --apply \
        --min-interval-seconds 600 \
        --stamp-file "$HOME/v5-platform/logs/.maintenance.stamp" || true
"""

import argparse
import os
import shutil
import signal
import sys
import time
from pathlib import Path

DEFAULT_LOG_MAX_BYTES = 5 * 1024 * 1024
DEFAULT_LOG_KEEP = 3
DEFAULT_KEEP_BACKUPS = 2
DEFAULT_DBUS_KEEP = 1


# ---------------------------------------------------------------- logs

def rotate_log(path, max_bytes, keep, apply, log):
    """Copytruncate one log file if it exceeds max_bytes."""
    try:
        size = path.stat().st_size
    except OSError as exc:
        log(f"rotate: cannot stat {path}: {exc}")
        return False
    if size <= max_bytes:
        return True
    if keep < 1:
        log(f"rotate: {path} is {size} bytes but --log-keep < 1; skipping")
        return True
    if not apply:
        log(f"rotate: would rotate {path} ({size} bytes, keep {keep})")
        return True
    try:
        oldest = path.with_name(f"{path.name}.{keep}")
        if oldest.exists() or oldest.is_symlink():
            oldest.unlink()
        for index in range(keep - 1, 0, -1):
            src = path.with_name(f"{path.name}.{index}")
            if src.exists() and not src.is_symlink():
                src.replace(path.with_name(f"{path.name}.{index + 1}"))
        shutil.copyfile(path, path.with_name(f"{path.name}.1"))
        # Truncate in place: same inode, open append descriptors in
        # the server process stay valid and keep writing here.
        with open(path, "r+b") as fh:
            fh.truncate(0)
    except OSError as exc:
        log(f"rotate: failed for {path}: {exc}")
        return False
    log(f"rotate: rotated {path} ({size} bytes -> {path.name}.1, truncated)")
    return True


def rotate_logs(logs_dir, max_bytes, keep, apply, log):
    if not logs_dir.is_dir():
        log(f"rotate: logs dir missing, skipping: {logs_dir}")
        return True
    ok = True
    for path in sorted(logs_dir.glob("*.log")):
        if path.is_symlink() or not path.is_file():
            continue
        ok = rotate_log(path, max_bytes, keep, apply, log) and ok
    return ok


# -------------------------------------------------------------- backups

def _is_within(path, root):
    try:
        path.resolve().relative_to(root)
        return True
    except (OSError, ValueError):
        return False


def _delete(path, root, apply, log, label):
    if path.is_symlink():
        log(f"{label}: skipping symlink {path}")
        return True
    if not _is_within(path, root):
        log(f"{label}: refusing path outside root: {path}")
        return False
    if not apply:
        log(f"{label}: would delete {path}")
        return True
    try:
        if path.is_dir():
            shutil.rmtree(path)
        else:
            path.unlink()
    except OSError as exc:
        log(f"{label}: cannot delete {path}: {exc}")
        return False
    log(f"{label}: deleted {path}")
    return True


def _newest_first(entries):
    """entries: list of (mtime, [paths]); newest group first."""
    return sorted(entries, key=lambda item: item[0], reverse=True)


def prune_db_backups(data_dir, root, keep, apply, log):
    """Keep the newest `keep` v5.db.bak-* sets in data_dir."""
    if not data_dir.is_dir():
        log(f"backups: data dir missing, skipping: {data_dir}")
        return True
    groups = {}
    for path in data_dir.glob("v5.db.bak-*"):
        if path.is_symlink() or not path.is_file():
            continue
        name = path.name
        for suffix in ("-wal", "-shm"):
            if name.endswith(suffix):
                name = name[: -len(suffix)]
                break
        groups.setdefault(name, []).append(path)
    entries = []
    for paths in groups.values():
        mtime = max(p.stat().st_mtime for p in paths)
        entries.append((mtime, sorted(paths)))
    ok = True
    for _mtime, paths in _newest_first(entries)[keep:]:
        for path in paths:
            ok = _delete(path, root, apply, log, "backups") and ok
    kept = min(len(entries), keep)
    log(f"backups: db backup sets kept {kept} of {len(entries)}")
    return ok


def prune_backup_dirs(directory, pattern, root, keep, apply, log, label):
    """Keep the newest `keep` entries matching pattern in directory."""
    if not directory.is_dir():
        return True
    entries = []
    for path in directory.glob(pattern):
        if path.is_symlink():
            continue
        try:
            entries.append((path.stat().st_mtime, [path]))
        except OSError:
            continue
    ok = True
    for _mtime, paths in _newest_first(entries)[keep:]:
        for path in paths:
            ok = _delete(path, root, apply, log, label) and ok
    if entries:
        log(f"{label}: kept {min(len(entries), keep)} of {len(entries)}")
    return ok


# ----------------------------------------------------------------- dbus

def select_dbus_victims(processes, keep, uid, protected=()):
    """Pure selection: which dbus-daemon pids to terminate.

    processes: iterable of dicts with pid, uid, argv (list), start
    (monotonic-ish start stamp; larger is newer). Only same-user
    ``dbus-daemon --session`` processes are candidates; the newest
    `keep` survive; protected pids (self, ancestors) never die.
    """
    protected = set(protected)
    candidates = []
    for proc in processes:
        argv = proc.get("argv") or []
        if not argv or Path(argv[0]).name != "dbus-daemon":
            continue
        if "--session" not in argv:
            continue
        if proc.get("uid") != uid:
            continue
        if proc["pid"] in protected or proc["pid"] <= 1:
            continue
        candidates.append(proc)
    candidates.sort(key=lambda p: (p.get("start", 0), p["pid"]), reverse=True)
    return [p["pid"] for p in candidates[max(keep, 0):]]


def list_processes_proc(proc_root="/proc"):
    """Read pid/uid/argv/start from /proc; [] where unavailable."""
    processes = []
    base = Path(proc_root)
    if not base.is_dir():
        return processes
    for entry in base.iterdir():
        if not entry.name.isdigit():
            continue
        pid = int(entry.name)
        try:
            raw = (entry / "cmdline").read_bytes()
            argv = [part.decode(errors="replace")
                    for part in raw.split(b"\0") if part]
            uid = None
            for line in (entry / "status").read_text(errors="replace").splitlines():
                if line.startswith("Uid:"):
                    uid = int(line.split()[1])
                    break
            stat = (entry / "stat").read_text(errors="replace")
            # Field 22 (starttime); comm in parens may contain spaces.
            start = int(stat[stat.rindex(")") + 2:].split()[19])
        except (OSError, ValueError, IndexError):
            continue
        processes.append({"pid": pid, "uid": uid, "argv": argv, "start": start})
    return processes


def reap_dbus(keep, apply, log):
    processes = list_processes_proc()
    if not processes:
        log("dbus: /proc unavailable, skipping")
        return True
    victims = select_dbus_victims(
        processes, keep, os.getuid(), protected={os.getpid(), os.getppid()})
    total = len(select_dbus_victims(processes, 0, os.getuid(),
                                     protected={os.getpid(), os.getppid()}))
    if not victims:
        log(f"dbus: {total} session daemon(s), nothing to reap")
        return True
    ok = True
    for pid in victims:
        if not apply:
            log(f"dbus: would SIGTERM excess dbus-daemon pid {pid}")
            continue
        try:
            os.kill(pid, signal.SIGTERM)
            log(f"dbus: SIGTERM excess dbus-daemon pid {pid}")
        except OSError as exc:
            log(f"dbus: cannot signal pid {pid}: {exc}")
            ok = False
    log(f"dbus: {total} session daemon(s), keeping newest {keep}")
    return ok


# ----------------------------------------------------------------- main

def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--root", default=os.environ.get(
        "V5_PLATFORM_ROOT", str(Path.home() / "v5-platform")),
        help="platform root containing logs/, data/ (default ~/v5-platform)")
    parser.add_argument("--apply", action="store_true",
                        help="actually rotate/delete/signal (default: dry run)")
    parser.add_argument("--keep-backups", type=int, default=DEFAULT_KEEP_BACKUPS)
    parser.add_argument("--log-max-bytes", type=int, default=DEFAULT_LOG_MAX_BYTES)
    parser.add_argument("--log-keep", type=int, default=DEFAULT_LOG_KEEP)
    parser.add_argument("--dbus-keep", type=int, default=DEFAULT_DBUS_KEEP)
    parser.add_argument("--no-dbus", action="store_true",
                        help="skip dbus-daemon reaping")
    parser.add_argument("--min-interval-seconds", type=int, default=0,
                        help="skip if the stamp file is younger than this")
    parser.add_argument("--stamp-file", default=None)
    parser.add_argument("--force", action="store_true",
                        help="ignore --min-interval-seconds")
    args = parser.parse_args(argv)

    def log(message):
        print(f"maintenance: {message}", flush=True)

    if args.keep_backups < 0 or args.log_keep < 0 or args.dbus_keep < 0:
        parser.error("keep counts must be >= 0")

    root = Path(args.root).expanduser().resolve()
    if not root.is_dir():
        log(f"root does not exist: {root}")
        return 1

    stamp = Path(args.stamp_file).expanduser() if args.stamp_file else None
    if stamp and args.min_interval_seconds > 0 and not args.force:
        try:
            age = time.time() - stamp.stat().st_mtime
        except OSError:
            age = None
        if age is not None and age < args.min_interval_seconds:
            log(f"skipping, last run {int(age)}s ago "
                f"(interval {args.min_interval_seconds}s)")
            return 0

    if not args.apply:
        log("dry run (pass --apply to make changes)")

    ok = True
    ok = rotate_logs(root / "logs", args.log_max_bytes, args.log_keep,
                     args.apply, log) and ok
    ok = prune_db_backups(root / "data", root, args.keep_backups,
                          args.apply, log) and ok
    ok = prune_backup_dirs(root, "backup-*", root, args.keep_backups,
                           args.apply, log, "backups") and ok
    ok = prune_backup_dirs(root / "backups", "*", root, args.keep_backups,
                           args.apply, log, "backups") and ok
    if not args.no_dbus:
        ok = reap_dbus(args.dbus_keep, args.apply, log) and ok

    if stamp and args.apply:
        try:
            stamp.parent.mkdir(parents=True, exist_ok=True)
            stamp.touch()
        except OSError as exc:
            log(f"cannot write stamp file {stamp}: {exc}")
            ok = False
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
