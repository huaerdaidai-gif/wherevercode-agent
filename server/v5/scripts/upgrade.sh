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
if [ "$PACKAGE_DIR" = "$INSTALL_DIR" ] || case "$INSTALL_DIR" in "$PACKAGE_DIR"/*) true ;; *) false ;; esac; then
    echo "upgrade: run this script from an extracted release directory" >&2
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
