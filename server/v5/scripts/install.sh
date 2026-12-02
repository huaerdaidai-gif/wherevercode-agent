#!/bin/sh
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
PACKAGE_DIR=$(CDPATH= cd -- "$SCRIPT_DIR/.." && pwd)
INSTALL_DIR=${1:-${V5_INSTALL_DIR:-/opt/wherevercode-v5/server/v5}}
CONFIG_DIR=$INSTALL_DIR/config
CONFIG_FILE=$CONFIG_DIR/env
DATA_DIR=${V5_DATA_DIR:-/var/lib/wherevercode-v5}

if ! command -v python3 >/dev/null 2>&1; then
    echo "install: python3 is required but was not found in PATH" >&2
    exit 1
fi
if [ ! -r "$PACKAGE_DIR/config/env.example" ]; then
    echo "install: missing config/env.example in $PACKAGE_DIR" >&2
    exit 1
fi
if [ "$PACKAGE_DIR" = "$INSTALL_DIR" ]; then
    echo "install: run this script from a release checkout, not from the install directory" >&2
    exit 1
fi

mkdir -p "$CONFIG_DIR" "$DATA_DIR"
cp -R "$PACKAGE_DIR/." "$INSTALL_DIR/"
if [ ! -f "$CONFIG_FILE" ]; then
    cp "$INSTALL_DIR/config/env.example" "$CONFIG_FILE"
fi
chmod 700 "$DATA_DIR"
chmod 600 "$CONFIG_FILE"
printf 'Package staged at %s; data directory: %s\n' "$INSTALL_DIR" "$DATA_DIR"
printf 'Review %s, then issue agent tokens with src/v5adm.py and enable one of the deploy/ service examples.\n' "$CONFIG_FILE"
