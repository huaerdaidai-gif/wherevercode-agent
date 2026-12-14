#!/bin/sh
set -eu

DATA_DIR=${V5_DATA_DIR:-/var/lib/wherevercode-wherevercode}
INSTALL_DIR=${V5_INSTALL_DIR:-/opt/wherevercode-wherevercode/server/wherevercode}
CONFIG_FILE=${V5_CONFIG_FILE:-$INSTALL_DIR/config/env}
DEST=${1:-./wherevercode-wherevercode-backup}

if [ -e "$DEST" ]; then
    echo "backup: destination already exists: $DEST" >&2
    exit 1
fi
for name in v5.db awm/arbiter.db awm/evidence.db awm/relay.db; do
    if [ ! -f "$DATA_DIR/$name" ]; then
        echo "backup: required database is missing: $DATA_DIR/$name" >&2
        exit 1
    fi
done
if [ ! -f "$CONFIG_FILE" ]; then
    echo "backup: config file is missing: $CONFIG_FILE" >&2
    exit 1
fi

mkdir -p "$DEST"
if ! python3 - "$DATA_DIR" "$DEST" <<'PY'
import os
import sqlite3
import sys

source_dir, destination_dir = sys.argv[1:]
for name in ("v5.db", "awm/arbiter.db", "awm/evidence.db", "awm/relay.db"):
    source = os.path.join(source_dir, name)
    destination = os.path.join(destination_dir, name)
    os.makedirs(os.path.dirname(destination), exist_ok=True)
    try:
        with sqlite3.connect(source) as src, sqlite3.connect(destination) as dst:
            src.backup(dst)
            result = dst.execute("PRAGMA quick_check").fetchone()
            if not result or result[0] != "ok":
                raise RuntimeError(f"{name}: SQLite quick_check failed: {result!r}")
    except Exception as exc:
        print(f"backup: cannot copy {source}: {exc}", file=sys.stderr)
        sys.exit(1)
PY
then
    rm -rf "$DEST"
    exit 1
fi
cp "$CONFIG_FILE" "$DEST/env"
chmod 700 "$DEST"
find "$DEST" -type d -exec chmod 700 {} +
find "$DEST" -type f -exec chmod 600 {} +
printf 'Backup created at %s (contains credentials; protect it accordingly).\n' "$DEST"
