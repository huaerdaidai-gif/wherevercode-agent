#!/bin/sh
# WhereverCode V5 Hand 一键安装入口（server/ 目录）。
#
# 一条命令装齐本仓库 server/hand_server.py：
#   - Termux：自动申请 termux-wake-lock、安装看门狗（进程崩溃自拉起 + 周期 health 假死探活重启）、
#     注册 ~/.termux/boot/25-wherevercode-v5-hand 开机自启；
#   - Linux (systemd)：自动生成并 enable --now 用户级 systemd 服务；
#   - macOS (launchd)：自动生成并 bootstrap/kickstart LaunchAgent。
#
# 用法：
#   sh server/install-hand.sh [--version VER] [--state-dir DIR] [--port 18743]
#       [--device-id ID] [--display-name NAME]
set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)
INSTALLER="$SCRIPT_DIR/../android/app/src/main/assets/install/v5-install-hand.sh"

if [ ! -f "$INSTALLER" ]; then
  echo "找不到安装脚本：$INSTALLER" >&2
  exit 1
fi

HAS_VERSION=0
HAS_BUNDLE=0
for arg in "$@"; do
  case "$arg" in
    --version|-version) HAS_VERSION=1;;
    --bundle-dir|-bundle-dir) HAS_BUNDLE=1;;
  esac
done

DEFAULT_VERSION=$(date +%Y%m%d.%H%M%S 2>/dev/null || echo "local")

if [ "$HAS_VERSION" -eq 0 ] && [ "$HAS_BUNDLE" -eq 0 ]; then
  exec sh "$INSTALLER" --version "$DEFAULT_VERSION" --bundle-dir "$SCRIPT_DIR" "$@"
elif [ "$HAS_VERSION" -eq 0 ]; then
  exec sh "$INSTALLER" --version "$DEFAULT_VERSION" "$@"
elif [ "$HAS_BUNDLE" -eq 0 ]; then
  exec sh "$INSTALLER" --bundle-dir "$SCRIPT_DIR" "$@"
else
  exec sh "$INSTALLER" "$@"
fi
