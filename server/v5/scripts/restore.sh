#!/bin/sh
set -eu

SOURCE=${1:-}
DATA_DIR=${V5_DATA_DIR:-/var/lib/wherevercode-v5}
INSTALL_DIR=${V5_INSTALL_DIR:-/opt/wherevercode-v5/server/v5}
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
staged = []
rollback = []
try:
    for name in names:
        source = os.path.join(source_dir, name)
        with sqlite3.connect(f"file:{source}?mode=ro", uri=True) as db:
            result = db.execute("PRAGMA quick_check").fetchone()
        if not result or result[0] != "ok":
            raise RuntimeError(f"{name}: SQLite quick_check failed: {result!r}")
        target = os.path.join(data_dir, name)
        os.makedirs(os.path.dirname(target), exist_ok=True)

        # Snapshot the live database and its WAL family before anything is
        # deleted. Every source must validate and stage before the live
        # targets are touched; a later failure restores these copies.
        if os.path.exists(target):
            rollback_base = target + ".restore-rollback"
            for suffix in ("", "-wal", "-shm"):
                old = target + suffix
                if os.path.exists(old):
                    backup = rollback_base + suffix
                    shutil.copyfile(old, backup)
                    rollback.append((backup, old))

        fd, path = tempfile.mkstemp(prefix=".restore.", dir=os.path.dirname(target))
        os.close(fd)
        shutil.copyfile(source, path)
        staged.append((path, target))

    for path, target in staged:
        for stale in (target, target + "-wal", target + "-shm"):
            try:
                os.unlink(stale)
            except FileNotFoundError:
                pass
        os.replace(path, target)

    for backup, _ in rollback:
        try:
            os.unlink(backup)
        except FileNotFoundError:
            pass
except Exception as exc:
    for backup, old in reversed(rollback):
        try:
            shutil.copyfile(backup, old)
        except FileNotFoundError:
            pass
    for path, _ in staged:
        try:
            os.unlink(path)
        except FileNotFoundError:
            pass
    print(f"restore: database restore failed: {exc}", file=sys.stderr)
    sys.exit(1)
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
