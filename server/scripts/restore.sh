#!/bin/sh
set -eu

SOURCE=${1:-}
DATA_DIR=${V5_DATA_DIR:-/var/lib/wherevercode-wherevercode}
INSTALL_DIR=${V5_INSTALL_DIR:-/opt/wherevercode-wherevercode/server/wherevercode}
CONFIG_FILE=${V5_CONFIG_FILE:-$INSTALL_DIR/config/env}
if [ -z "$SOURCE" ] || [ ! -d "$SOURCE" ]; then
    echo "restore: pass an existing backup directory as the first argument" >&2
    exit 1
fi
for name in v5.db awm/arbiter.db awm/evidence.db awm/relay.db; do
    if [ ! -f "$SOURCE/$name" ]; then
        echo "restore: backup database is missing: $SOURCE/$name" >&2
        exit 1
    fi
done
mkdir -p "$DATA_DIR" "$(dirname "$CONFIG_FILE")"

if ! python3 - "$SOURCE" "$DATA_DIR" <<'PY'
import os
import shutil
import sqlite3
import sys
import tempfile

source_dir, data_dir = sys.argv[1:]
names = ("v5.db", "awm/arbiter.db", "awm/evidence.db", "awm/relay.db")
# Fault-injection hook for the hardening tests: when set to N, raise
# after the Nth successful switch replace. Unset in production.
fail_after = os.environ.get("V5_RESTORE_FAIL_AFTER")
fail_after = int(fail_after) if fail_after else None


def temp_copy(source, directory, prefix):
    fd, path = tempfile.mkstemp(prefix=prefix, dir=directory)
    os.close(fd)
    shutil.copyfile(source, path)
    return path


def unlink_quiet(path):
    try:
        os.unlink(path)
    except FileNotFoundError:
        pass


staged = []    # (staged_path, target)
rollback = []  # (target, snapshot_path or None when originally absent)
try:
    for name in names:
        source = os.path.join(source_dir, name)
        with sqlite3.connect(f"file:{source}?mode=ro", uri=True) as db:
            result = db.execute("PRAGMA quick_check").fetchone()
        if not result or result[0] != "ok":
            raise RuntimeError(f"{name}: SQLite quick_check failed: {result!r}")
        target = os.path.join(data_dir, name)
        os.makedirs(os.path.dirname(target), exist_ok=True)
        staged.append((temp_copy(source, os.path.dirname(target), ".restore."), target))
    # Snapshot every target (and its WAL/SHM) before touching anything.
    # Originally-absent targets are recorded as None so a failed switch
    # deletes the newly created file instead of leaving a mixed state.
    for _, target in staged:
        for path in (target, target + "-wal", target + "-shm"):
            if os.path.exists(path):
                rollback.append((path, temp_copy(path, os.path.dirname(path), ".rollback.")))
            else:
                rollback.append((path, None))
    replaced = 0
    for path, target in staged:
        os.replace(path, target)
        replaced += 1
        if fail_after is not None and replaced >= fail_after:
            raise RuntimeError(f"injected failure after {replaced} switch replace(s)")
        unlink_quiet(target + "-wal")
        unlink_quiet(target + "-shm")
except Exception as exc:
    for path, snapshot in rollback:
        if snapshot is None:
            unlink_quiet(path)
        else:
            os.replace(snapshot, path)
    for path, _ in staged:
        unlink_quiet(path)
    for _, snapshot in rollback:
        if snapshot is not None:
            unlink_quiet(snapshot)
    print(f"restore: database restore failed: {exc}", file=sys.stderr)
    sys.exit(1)
for _, snapshot in rollback:
    if snapshot is not None:
        unlink_quiet(snapshot)
PY
then
    exit 1
fi
if [ -f "$SOURCE/env" ]; then
    cp "$SOURCE/env" "$CONFIG_FILE"
    chmod 600 "$CONFIG_FILE"
fi
chmod 700 "$DATA_DIR" "$DATA_DIR/awm"
printf 'Databases restored to %s. Keep the service stopped until health checks pass.\n' "$DATA_DIR"
