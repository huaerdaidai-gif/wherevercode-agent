#!/bin/sh
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
PACKAGE_DIR=$(CDPATH= cd -- "$SCRIPT_DIR/.." && pwd)
INSTALL_DIR=${1:-${V5_INSTALL_DIR:-/opt/wherevercode-v5/server/v5}}
CONFIG_FILE=$INSTALL_DIR/config/env

if [ ! -d "$INSTALL_DIR" ]; then
    echo "upgrade: install directory does not exist: $INSTALL_DIR" >&2
    exit 1
fi
contains_path() {
    case "$2" in "$1"/*) return 0 ;; *) return 1 ;; esac
}
if [ "$PACKAGE_DIR" = "$INSTALL_DIR" ] || contains_path "$PACKAGE_DIR" "$INSTALL_DIR" || contains_path "$INSTALL_DIR" "$PACKAGE_DIR"; then
    echo "upgrade: package and install directories must not nest in either direction" >&2
    exit 1
fi
if [ ! -f "$CONFIG_FILE" ]; then
    echo "upgrade: config/env is missing; run install.sh first" >&2
    exit 1
fi

cp -R "$PACKAGE_DIR/." "$INSTALL_DIR/"
rm -rf "$INSTALL_DIR/.git"
find "$INSTALL_DIR" -type d -name __pycache__ -prune -exec rm -rf {} +
chmod 600 "$CONFIG_FILE"
printf 'Scaffold upgraded at %s; config and data were preserved.\n' "$INSTALL_DIR"
printf 'Stop the service during runtime upgrades; verify health after the reviewed server package is installed.\n'
