#!/bin/sh
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)
PACKAGE_DIR=$(CDPATH= cd -- "$SCRIPT_DIR/.." && pwd -P)
INSTALL_DIR=${1:-${V5_INSTALL_DIR:-/opt/wherevercode-wherevercode/server/wherevercode}}
CONFIG_DIR=$INSTALL_DIR/config
CONFIG_FILE=$CONFIG_DIR/env
DATA_DIR=${V5_DATA_DIR:-/var/lib/wherevercode-wherevercode}

if ! command -v python3 >/dev/null 2>&1; then
    echo "install: python3 is required but was not found in PATH" >&2
    exit 1
fi
if ! python3 -c 'import sqlite3, sys; sys.exit(0 if sys.version_info[:2] >= (3, 12) else 1)'; then
    echo "install: Python 3.12 with the standard-library sqlite3 module is required" >&2
    exit 1
fi
# Canonicalize before the nesting check below: a relative path or a
# symlinked prefix must not bypass it. realpath resolves relative
# paths against the current directory and follows symlinks in the
# existing prefix, even when the install directory does not exist yet.
INSTALL_DIR=$(python3 -c 'import os, sys; print(os.path.realpath(sys.argv[1]))' "$INSTALL_DIR")
if [ ! -r "$PACKAGE_DIR/config/env.example" ]; then
    echo "install: missing config/env.example in $PACKAGE_DIR" >&2
    exit 1
fi
if [ "$PACKAGE_DIR" = "$INSTALL_DIR" ] || case "$INSTALL_DIR" in "$PACKAGE_DIR"/*) true ;; *) false ;; esac; then
    echo "install: run this script from a release checkout, not from the install directory" >&2
    exit 1
fi

mkdir -p "$CONFIG_DIR" "$DATA_DIR/awm"
cp -R "$PACKAGE_DIR/." "$INSTALL_DIR/"
rm -rf "$INSTALL_DIR/.git"
find "$INSTALL_DIR" -type d -name __pycache__ -prune -exec rm -rf {} +
if [ ! -f "$CONFIG_FILE" ]; then
    cp "$INSTALL_DIR/config/env.example" "$CONFIG_FILE"
fi
chmod 700 "$DATA_DIR" "$DATA_DIR/awm"
chmod 600 "$CONFIG_FILE"
printf 'Package staged at %s; data directory: %s\n' "$INSTALL_DIR" "$DATA_DIR"

SERVICE_ENABLED="none"
if [ "${V5_SKIP_SERVICE_ENABLE:-0}" != "1" ]; then
    OS_NAME=$(uname -s 2>/dev/null || echo "")
    case "$OS_NAME" in
        Linux)
            SYSTEMD_SRC="$INSTALL_DIR/deploy/systemd/wherevercode-server.service.example"
            if [ "$(id -u)" = "0" ] && [ -d /run/systemd/system ] && command -v systemctl >/dev/null 2>&1 \
                && [ -w /etc/systemd/system ] && [ -r "$SYSTEMD_SRC" ]; then
                PYTHON_PATH=$(command -v python3)
                python3 - "$SYSTEMD_SRC" /etc/systemd/system/wherevercode-wherevercode.service "$INSTALL_DIR" "$DATA_DIR" "$PYTHON_PATH" <<'PY'
import sys
src, dst, install_dir, data_dir, py_bin = sys.argv[1:]
text = open(src, "r", encoding="utf-8").read()
text = text.replace("/opt/wherevercode-wherevercode/server/wherevercode", install_dir)
text = text.replace("/var/lib/wherevercode-wherevercode", data_dir)
text = text.replace("/usr/bin/python3", py_bin)
with open(dst, "w", encoding="utf-8") as f:
    f.write(text)
PY
                chmod 644 /etc/systemd/system/wherevercode-wherevercode.service
                if systemctl daemon-reload >/dev/null 2>&1 && systemctl enable --now wherevercode-wherevercode.service >/dev/null 2>&1; then
                    SERVICE_ENABLED="systemd"
                    printf 'Enabled and started systemd service: wherevercode-wherevercode.service\n'
                else
                    printf 'Warning: installed /etc/systemd/system/wherevercode-wherevercode.service, but systemctl enable --now failed; inspect with journalctl.\n' >&2
                fi
            fi
            ;;
        Darwin)
            PLIST_SRC="$INSTALL_DIR/deploy/launchd/com.wherevercode.server.plist.example"
            if [ "$(id -u)" = "0" ]; then
                PLIST_DIR="/Library/LaunchDaemons"
                LAUNCH_DOMAIN="system"
            else
                PLIST_DIR="$HOME/Library/LaunchAgents"
                LAUNCH_DOMAIN="gui/$(id -u)"
            fi
            if command -v launchctl >/dev/null 2>&1 && [ -r "$PLIST_SRC" ] && mkdir -p "$PLIST_DIR" 2>/dev/null && [ -w "$PLIST_DIR" ]; then
                PLIST_DST="$PLIST_DIR/com.wherevercode.wherevercode.plist"
                PYTHON_PATH=$(command -v python3)
                python3 - "$PLIST_SRC" "$PLIST_DST" "$INSTALL_DIR" "$DATA_DIR" "$PYTHON_PATH" <<'PY'
import sys
src, dst, install_dir, data_dir, py_bin = sys.argv[1:]
text = open(src, "r", encoding="utf-8").read()
text = text.replace("/opt/wherevercode-wherevercode/server/wherevercode", install_dir)
text = text.replace("/var/lib/wherevercode-wherevercode", data_dir)
text = text.replace("/usr/local/bin/python3", py_bin)
with open(dst, "w", encoding="utf-8") as f:
    f.write(text)
PY
                chmod 644 "$PLIST_DST"
                launchctl bootout "$LAUNCH_DOMAIN/com.wherevercode.wherevercode" >/dev/null 2>&1 || true
                if launchctl bootstrap "$LAUNCH_DOMAIN" "$PLIST_DST" >/dev/null 2>&1 || launchctl load "$PLIST_DST" >/dev/null 2>&1; then
                    SERVICE_ENABLED="launchd"
                    printf 'Enabled and loaded launchd service: %s\n' "$PLIST_DST"
                else
                    printf 'Warning: installed %s, but launchctl load failed; review config/env and reload.\n' "$PLIST_DST" >&2
                fi
            fi
            ;;
    esac
fi

if [ "$SERVICE_ENABLED" = "none" ]; then
    printf 'Review %s, then issue agent tokens with admin.py and enable one of the deploy/ service examples.\n' "$CONFIG_FILE"
else
    printf 'Review %s and issue agent tokens with admin.py (service auto-enabled via %s).\n' "$CONFIG_FILE" "$SERVICE_ENABLED"
fi
