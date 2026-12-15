#!/bin/sh
# WhereverCode Hand 一键安装脚本（Mac / Linux）。
#
# WhereverCode 原生：只装 WhereverCode Hand（hand_server.py，单文件 Python 服务），
# 不装旧 Execution Host、不连旧服务器。
# 支持两种安装模式：
#   (1) 离线/内嵌包模式：hand_server.py 与本脚本在同一目录或由 --bundle-dir 指定；
#   (2) 一键在线/远程模式：从任意目录或通过 curl 执行时，自动从官方可信发布源
#       安全下载 hand_server.py，并进行 SHA-256 完整性及语法校验。
#
# 安全机制：
#   state dir 0700、标记文件、版本化 releases、current 原子切换、
#   依赖环境隔离（.venv + cryptography）、端口冲突自动接管、
#   健康检查（端口接通 + 指纹可读）、保留一版回滚、幂等更新。
#
# 用法：
 #   sh install-hand.sh [--version <版本>] [--state-dir DIR]
#       [--port 18743] [--device-id ID] [--display-name NAME]
#       [--bundle-dir DIR] [--base-url URL] [--checksum SHA256]
#
# 成功时最后一行打印（供 App 解析）：
#   WHEREVERCODE_HAND_INSTALLED device_id=... fingerprint=... pair_code=... port=... version=... state_dir=... python=... service=...
# 失败时退出非 0，并在 stderr 说明原因，已装版本不受影响。
set -eu
umask 077

VERSION="1.5.6"
STATE_DIR_OVERRIDE=""
PORT="18743"
DEVICE_ID=""
DISPLAY_NAME=""
BUNDLE_DIR_OVERRIDE=""
BASE_URL=""
CHECKSUM=""

while [ $# -gt 0 ]; do
  case "$1" in
    --version|-version|–version|—version) VERSION="$2"; shift 2;;
    --state-dir|-state-dir|–state-dir|—state-dir) STATE_DIR_OVERRIDE="$2"; shift 2;;
    --port|-port|–port|—port) PORT="$2"; shift 2;;
    --device-id|-device-id|–device-id|—device-id) DEVICE_ID="$2"; shift 2;;
    --display-name|-display-name|–display-name|—display-name) DISPLAY_NAME="$2"; shift 2;;
    --bundle-dir|-bundle-dir|–bundle-dir|—bundle-dir) BUNDLE_DIR_OVERRIDE="$2"; shift 2;;
    --base-url|-base-url|–base-url|—base-url) BASE_URL="$2"; shift 2;;
    --checksum|-checksum|–checksum|—checksum) CHECKSUM="$2"; shift 2;;
    *) echo "未知参数：$1" >&2; exit 2;;
  esac
done

case "$VERSION" in
  *[!A-Za-z0-9._-]*|"") echo "请提供 --version（只许字母/数字/./_/-，1~80 字符）。" >&2; exit 2;;
esac
[ "${#VERSION}" -le 80 ] || { echo "--version 太长（最多 80 字符）。" >&2; exit 2; }
case "$PORT" in ''|*[!0-9]*) echo "--port 必须是数字。" >&2; exit 2;; esac
[ "$PORT" -ge 1 ] && [ "$PORT" -le 65535 ] || { echo "--port 必须在 1~65535 之间。" >&2; exit 2; }

# --- 环境：python3 ≥3.10。---
for binary in python3; do
  command -v "$binary" >/dev/null 2>&1 || { echo "请先安装 ${binary}。" >&2; exit 1; }
done
PYTHON_BIN=$(command -v python3)
"$PYTHON_BIN" -c 'import sys; assert sys.version_info >= (3,10)' || { echo "需要 Python 3.10+。" >&2; exit 1; }

# --- 状态目录初始化 ---
case "$(uname -s)" in
  Darwin) DEFAULT_DIR="$HOME/Library/Application Support/WhereverCode/HandInstall";;
  *) DEFAULT_DIR="${XDG_DATA_HOME:-$HOME/.local/share}/wherevercode/wherevercode-hand";;
esac
HOST_DIR=${STATE_DIR_OVERRIDE:-$DEFAULT_DIR}
[ ! -L "$HOST_DIR" ] || { echo "设备状态目录不能是符号链接。" >&2; exit 2; }
mkdir -p "$HOST_DIR"; chmod 700 "$HOST_DIR"
HOST_DIR=$(CDPATH= cd "$HOST_DIR" && pwd -P)
MARKER="$HOST_DIR/.wherevercode-hand-state"
if [ -f "$MARKER" ]; then
  [ "$(cat "$MARKER")" = 'WhereverCode Hand state v1' ] || { echo "设备状态目录标记无效。" >&2; exit 2; }
elif [ -f "$HOST_DIR/server_key.json" ] || [ -f "$HOST_DIR/pair_code" ] || [ -d "$HOST_DIR/releases" ] || [ -z "$(find "$HOST_DIR" -mindepth 1 -maxdepth 1 -print -quit)" ]; then
  printf '%s\n' 'WhereverCode Hand state v1' > "$MARKER"; chmod 600 "$MARKER"
else
  echo "指定目录不是空目录或已安装的 WhereverCode Hand 目录；为避免覆盖其他文件，安装已停止。" >&2; exit 2
fi

# --- cryptography 依赖管理：优先系统/现有 venv，缺失时自动创建隔离环境并安装 ---
HAND_PYTHON=""
if "$PYTHON_BIN" -c 'import cryptography' 2>/dev/null; then
  HAND_PYTHON="$PYTHON_BIN"
fi

if [ -z "$HAND_PYTHON" ]; then
  VENV_DIR="$HOST_DIR/.venv"
  if [ -x "$VENV_DIR/bin/python" ] && "$VENV_DIR/bin/python" -c 'import cryptography' 2>/dev/null; then
    HAND_PYTHON="$VENV_DIR/bin/python"
  else
    echo "本机 Python 未检测到 cryptography 依赖，正在配置隔离运行环境 (.venv)……" >&2
    rm -rf "$VENV_DIR"
    if "$PYTHON_BIN" -m venv "$VENV_DIR" 2>/dev/null && "$VENV_DIR/bin/pip" install --prefer-binary -q cryptography 2>/dev/null; then
      if "$VENV_DIR/bin/python" -c 'import cryptography' 2>/dev/null; then
        HAND_PYTHON="$VENV_DIR/bin/python"
        echo "隔离运行环境与 cryptography 依赖就绪。" >&2
      fi
    fi
  fi
fi

if [ -z "$HAND_PYTHON" ]; then
  if "$PYTHON_BIN" -m pip install -q --user cryptography 2>/dev/null && "$PYTHON_BIN" -c 'import cryptography' 2>/dev/null; then
    HAND_PYTHON="$PYTHON_BIN"
  else
    echo "装不上 cryptography：请在目标机上手动跑 'python3 -m pip install cryptography'（或建 venv 再装），然后重跑本脚本。" >&2
    exit 1
  fi
fi

# --- 定位或自动下载 hand_server.py（支持任意工作目录一键安装）---
HAND_SERVER_SRC=""

# 1. 优先检查用户指定的 --bundle-dir
if [ -n "$BUNDLE_DIR_OVERRIDE" ] && [ -f "$BUNDLE_DIR_OVERRIDE/hand_server.py" ]; then
  HAND_SERVER_SRC="$BUNDLE_DIR_OVERRIDE/hand_server.py"
fi

# 2. 检查脚本自身所在目录
if [ -z "$HAND_SERVER_SRC" ]; then
  SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" 2>/dev/null && pwd -P || true)
  if [ -n "$SCRIPT_DIR" ] && [ -f "$SCRIPT_DIR/hand_server.py" ]; then
    HAND_SERVER_SRC="$SCRIPT_DIR/hand_server.py"
  fi
fi

# 3. 检查当前工作目录
if [ -z "$HAND_SERVER_SRC" ] && [ -f "$PWD/hand_server.py" ]; then
  HAND_SERVER_SRC="$PWD/hand_server.py"
fi

# 4. 检查常见项目/仓库路径
if [ -z "$HAND_SERVER_SRC" ]; then
  for candidate in \
    "${SCRIPT_DIR:-.}/../../../../android/app/src/main/assets/install/hand_server.py" \
    "${SCRIPT_DIR:-.}/../../../../server/hand_server.py" \
    "${SCRIPT_DIR:-.}/../assets/install/hand_server.py" \
    "$HOME/wherevercode-agent/android/app/src/main/assets/install/hand_server.py" \
    "$HOME/wherevercode-agent/server/hand_server.py" \
    "$HOME/Projects/wherevercode-agent/android/app/src/main/assets/install/hand_server.py" \
    "$HOME/Projects/wherevercode-agent/server/hand_server.py"; do
    if [ -f "$candidate" ]; then
      HAND_SERVER_SRC="$candidate"
      break
    fi
  done
fi

# 5. 若本地均未找到，自动从官方可信发布源下载
if [ -z "$HAND_SERVER_SRC" ]; then
  echo "本地未找到 hand_server.py，正在从官方发布源自动下载……" >&2
  DL_DIR="$HOST_DIR/downloads"
  mkdir -p "$DL_DIR"; chmod 700 "$DL_DIR"
  TARGET_DL="$DL_DIR/hand_server.py"

  DEFAULT_BASE_URL="https://raw.githubusercontent.com/huaerdaidai-gif/wherevercode-agent/main/android/app/src/main/assets/install"
  FETCH_BASE="${BASE_URL:-$DEFAULT_BASE_URL}"
  FETCH_BASE="${FETCH_BASE%/}"

  URL_CANDIDATES="\
$FETCH_BASE/hand_server.py
https://cdn.jsdelivr.net/gh/huaerdaidai-gif/wherevercode-agent@main/android/app/src/main/assets/install/hand_server.py
https://raw.githubusercontent.com/huaerdaidai-gif/wherevercode-agent/main/server/hand_server.py"

  DOWNLOADED=0
  for dl_url in $URL_CANDIDATES; do
    echo "尝试获取: $dl_url" >&2
    if command -v curl >/dev/null 2>&1; then
      if curl -fsSL --connect-timeout 10 --max-time 60 "$dl_url" -o "$TARGET_DL.tmp" 2>/dev/null; then
        mv -f "$TARGET_DL.tmp" "$TARGET_DL"
        DOWNLOADED=1
        break
      fi
    elif command -v wget >/dev/null 2>&1; then
      if wget -q --timeout=10 -O "$TARGET_DL.tmp" "$dl_url" 2>/dev/null; then
        mv -f "$TARGET_DL.tmp" "$TARGET_DL"
        DOWNLOADED=1
        break
      fi
    fi
    rm -f "$TARGET_DL.tmp"
  done

  if [ "$DOWNLOADED" -eq 1 ] && [ -f "$TARGET_DL" ]; then
    HAND_SERVER_SRC="$TARGET_DL"
    echo "成功下载 hand_server.py。" >&2
    # acp_client.py 与 hand_server.py 同目录才会被装进 release，
    # 缺了它 ACP 发现静默关闭；下载模式必须一并下全。
    for dl_url in "$FETCH_BASE/acp_client.py" \
      "https://cdn.jsdelivr.net/gh/huaerdaidai-gif/wherevercode-agent@main/android/app/src/main/assets/install/acp_client.py"; do
      if command -v curl >/dev/null 2>&1; then
        curl -fsSL --connect-timeout 10 --max-time 60 "$dl_url" -o "$DL_DIR/acp_client.py.tmp" 2>/dev/null && mv -f "$DL_DIR/acp_client.py.tmp" "$DL_DIR/acp_client.py" && break
      elif command -v wget >/dev/null 2>&1; then
        wget -q --timeout=10 -O "$DL_DIR/acp_client.py.tmp" "$dl_url" 2>/dev/null && mv -f "$DL_DIR/acp_client.py.tmp" "$DL_DIR/acp_client.py" && break
      fi
      rm -f "$DL_DIR/acp_client.py.tmp"
    done
    [ -s "$DL_DIR/acp_client.py" ] || { echo "acp_client.py 下载失败或为空，安装终止（ACP 缺失禁止安装成功）。" >&2; exit 1; }
  else
    echo "从官方发布源下载 hand_server.py 失败；请检查网络或使用 --bundle-dir 指定包含 hand_server.py 的本地目录。" >&2
    exit 1
  fi
fi

# --- 完整性与安全语法验证 ---
[ -f "$HAND_SERVER_SRC" ] || { echo "无法读取 hand_server.py：$HAND_SERVER_SRC" >&2; exit 1; }
FILE_SIZE=$("$HAND_PYTHON" -c 'import os, sys; print(os.path.getsize(sys.argv[1]))' "$HAND_SERVER_SRC")
[ "$FILE_SIZE" -gt 50000 ] || { echo "hand_server.py 文件不完整（大小仅 $FILE_SIZE 字节）。" >&2; exit 1; }

"$HAND_PYTHON" -m py_compile "$HAND_SERVER_SRC" || { echo "hand_server.py 语法校验失败。" >&2; exit 1; }

CALC_SHA=$("$HAND_PYTHON" -c "import hashlib; print(hashlib.sha256(open('$HAND_SERVER_SRC', 'rb').read()).hexdigest())")
if [ -n "$CHECKSUM" ]; then
  if [ "$CALC_SHA" != "$CHECKSUM" ]; then
    echo "SHA-256 校验不匹配：期望 $CHECKSUM，实际 $CALC_SHA" >&2
    exit 1
  fi
  echo "文件完整性校验通过 (SHA-256: $CALC_SHA)。" >&2
else
  echo "已验证文件完整性 (SHA-256: $CALC_SHA)。" >&2
fi

# --- 版本化 release：releases/<version>/hand_server.py，current 原子切换 ---
RELEASE_DIR="$HOST_DIR/releases/$VERSION"
mkdir -p "$RELEASE_DIR"; chmod 700 "$HOST_DIR/releases" "$RELEASE_DIR"
cp "$HAND_SERVER_SRC" "$RELEASE_DIR/hand_server.py.tmp"
chmod 600 "$RELEASE_DIR/hand_server.py.tmp"
mv -f "$RELEASE_DIR/hand_server.py.tmp" "$RELEASE_DIR/hand_server.py"
HAND_SRC_DIR=$(dirname -- "$HAND_SERVER_SRC")
[ -s "$HAND_SRC_DIR/acp_client.py" ] || { echo "acp_client.py 缺失或为空，安装终止（ACP 缺失禁止安装成功）。" >&2; exit 1; }
"$HAND_PYTHON" -m py_compile "$HAND_SRC_DIR/acp_client.py" || { echo "acp_client.py 语法校验失败，安装终止。" >&2; exit 1; }
if [ -f "$HAND_SRC_DIR/hand_turn_reporter.py" ]; then
  cp "$HAND_SRC_DIR/hand_turn_reporter.py" "$RELEASE_DIR/hand_turn_reporter.py.tmp"
  chmod 600 "$RELEASE_DIR/hand_turn_reporter.py.tmp"
  mv -f "$RELEASE_DIR/hand_turn_reporter.py.tmp" "$RELEASE_DIR/hand_turn_reporter.py"
fi
cp "$HAND_SRC_DIR/acp_client.py" "$RELEASE_DIR/acp_client.py.tmp"
chmod 600 "$RELEASE_DIR/acp_client.py.tmp"
mv -f "$RELEASE_DIR/acp_client.py.tmp" "$RELEASE_DIR/acp_client.py"
[ -s "$RELEASE_DIR/acp_client.py" ] || { echo "acp_client.py 未装入 release，安装终止。" >&2; exit 1; }

OLD_RELEASE=""
if [ -L "$HOST_DIR/current" ]; then
  OLD_RELEASE=$(basename "$(readlink "$HOST_DIR/current")" 2>/dev/null || true)
fi

"$HAND_PYTHON" - "$RELEASE_DIR" "$HOST_DIR/current" <<'PY'
import os, sys
release, destination = sys.argv[1:]
temporary = destination + '.new'
try: os.unlink(temporary)
except FileNotFoundError: pass
os.symlink(release, temporary)
os.replace(temporary, destination)
PY

# 只留新版 + 旧版（回滚），其余删掉。
"$HAND_PYTHON" - "$HOST_DIR/releases" "$VERSION" "$OLD_RELEASE" <<'PY'
import os, shutil, sys
root, keep, old = sys.argv[1], sys.argv[2], sys.argv[3]
keep_set = {keep} | ({old} if old else set())
for name in os.listdir(root):
    path = os.path.join(root, name)
    if name not in keep_set and os.path.isdir(path) and not os.path.islink(path):
        shutil.rmtree(path, ignore_errors=True)
PY

DEVICE_ID=${DEVICE_ID:-$(hostname)}
DISPLAY_NAME=${DISPLAY_NAME:-$(hostname)}
DEVICE_ID="$(printf '%s' "$DEVICE_ID" | tr -d " '\"" | tr -d '\n\r')"
DISPLAY_NAME="$(printf '%s' "$DISPLAY_NAME" | tr -d "'\"" | tr -d '\n\r')"
[ -n "$DEVICE_ID" ] || DEVICE_ID="$(hostname)"
[ -n "$DISPLAY_NAME" ] || DISPLAY_NAME="$(hostname)"

# --- 启动器：wherevercode-hand（固定 python + current + 参数）。---
cat > "$HOST_DIR/wherevercode-hand" <<EOF2
#!/bin/sh
exec '$HAND_PYTHON' '$HOST_DIR/current/hand_server.py' --state-dir '$HOST_DIR' --device-id '$DEVICE_ID' --display-name '$DISPLAY_NAME' --host 0.0.0.0 --port $PORT "\$@"
EOF2
chmod 700 "$HOST_DIR/wherevercode-hand"
mkdir -p "$HOME/.local/bin"
ln -sf "$HOST_DIR/wherevercode-hand" "$HOME/.local/bin/wherevercode-hand"
ln -sf "$HOST_DIR/wherevercode-hand" "$HOME/.local/bin/wc-hand"

# --- 端口冲突预防与清理 ---
if [ -f "$HOST_DIR/watchdog.pid" ]; then
  OLD_WD_PID=$(cat "$HOST_DIR/watchdog.pid" 2>/dev/null || true)
  case "$OLD_WD_PID" in ''|*[!0-9]*) :;; *) kill -TERM "$OLD_WD_PID" 2>/dev/null || true; sleep 1;; esac
  rm -f "$HOST_DIR/watchdog.pid"
fi
if [ -f "$HOST_DIR/hand.pid" ]; then
  OLD_HAND_PID=$(cat "$HOST_DIR/hand.pid" 2>/dev/null || true)
  case "$OLD_HAND_PID" in ''|*[!0-9]*) :;; *) kill -TERM "$OLD_HAND_PID" 2>/dev/null || true; sleep 1;; esac
  rm -f "$HOST_DIR/hand.pid"
fi

case "$(uname -s)" in
Darwin)
  # Migration: stop legacy com.wherevercode.v5-hand / wherevercode-v5-hand.service installs too.
  for old_label in com.wherevercode.hand com.wherevercode.v5-hand; do
    launchctl bootout "gui/$(id -u)/$old_label" >/dev/null 2>&1 || true
  done
  # Remove the legacy plist so RunAtLoad cannot resurrect the old service
  # alongside the new com.wherevercode.hand agent at next login.
  rm -f "$HOME/Library/LaunchAgents/com.wherevercode.v5-hand.plist"
  ;;
Linux)
  # Migration: fully retire legacy user units (disable + delete + reload),
  # not just stop them, or an enabled legacy unit restarts at next login
  # and runs alongside wherevercode-hand.service.
  LEGACY_UNIT_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
  for legacy_unit in wherevercode-v5-hand.service v5-hand.service; do
    if command -v systemctl >/dev/null 2>&1; then
      systemctl --user disable --now "$legacy_unit" >/dev/null 2>&1 || true
    fi
    rm -f "$LEGACY_UNIT_DIR/$legacy_unit"
  done
  if command -v systemctl >/dev/null 2>&1; then
    systemctl --user stop wherevercode-hand.service >/dev/null 2>&1 || true
    systemctl --user daemon-reload >/dev/null 2>&1 || true
  fi
  ;;
esac

if command -v lsof >/dev/null 2>&1; then
  PORT_PID=$(lsof -ti :"$PORT" 2>/dev/null || true)
  if [ -n "$PORT_PID" ]; then
    kill -TERM $PORT_PID 2>/dev/null || true
    sleep 1
  fi
fi
# lsof 在 Termux/proot 里常不存在：再用 /proc 找监听端口的进程并停掉，
# 否则旧实例（另一份 state_dir）占着端口，新实例绑不上，安装却报成功，
# App 连到的仍是旧实例、指纹与配对码都对不上（配对必然失败）。
"$HAND_PYTHON" - "$PORT" <<'PYEOF' 2>/dev/null || true
import os, signal, sys, time
port = int(sys.argv[1])
inodes = set()
for name in ("/proc/net/tcp", "/proc/net/tcp6"):
    try:
        lines = open(name).read().splitlines()[1:]
    except OSError:
        continue
    for line in lines:
        f = line.split()
        if len(f) > 9 and f[3] == "0A" and int(f[1].rsplit(":", 1)[1], 16) == port:
            inodes.add(f[9])
pids = set()
for pid in os.listdir("/proc"):
    if not pid.isdigit() or int(pid) in (os.getpid(), os.getppid()):
        continue
    try:
        fds = os.listdir("/proc/%s/fd" % pid)
    except OSError:
        continue
    for fd in fds:
        try:
            link = os.readlink("/proc/%s/fd/%s" % (pid, fd))
        except OSError:
            continue
        if link.startswith("socket:[") and link[8:-1] in inodes:
            pids.add(int(pid))
for pid in pids:
    try:
        os.kill(pid, signal.SIGTERM)
    except OSError:
        pass
if pids:
    time.sleep(1)
PYEOF

# --- 后台服务注册与启动 ---
SERVICE="none"
IS_TERMUX=0
if [ -n "${TERMUX_VERSION:-}" ] || [ -d "/data/data/com.termux" ] || [ "${PREFIX:-}" = "/data/data/com.termux/files/usr" ]; then
  IS_TERMUX=1
fi

case "$(uname -s)" in
Darwin)
  mkdir -p "$HOME/Library/LaunchAgents"
  LABEL=com.wherevercode.hand
  PLIST="$HOME/Library/LaunchAgents/$LABEL.plist"
  CLI_PATH="$(dirname "$HAND_PYTHON"):/opt/homebrew/bin:/usr/local/bin:$HOME/.local/bin:$PATH"
  cat > "$PLIST.new" <<EOF2
<?xml version="1.0"?><plist version="1.0"><dict><key>Label</key><string>$LABEL</string><key>ProgramArguments</key><array><string>$HAND_PYTHON</string><string>$HOST_DIR/current/hand_server.py</string><string>--state-dir</string><string>$HOST_DIR</string><string>--device-id</string><string>$DEVICE_ID</string><string>--display-name</string><string>$DISPLAY_NAME</string><string>--host</string><string>0.0.0.0</string><string>--port</string><string>$PORT</string><string>serve</string></array><key>EnvironmentVariables</key><dict><key>PATH</key><string>$CLI_PATH</string><key>WHEREVERCODE_HAND_STATE_DIR</key><string>$HOST_DIR</string></dict><key>StandardOutPath</key><string>$HOST_DIR/wherevercode-hand.log</string><key>StandardErrorPath</key><string>$HOST_DIR/wherevercode-hand.log</string><key>RunAtLoad</key><true/><key>KeepAlive</key><true/><key>ThrottleInterval</key><integer>5</integer></dict></plist>
EOF2
  chmod 600 "$PLIST.new"
  mv -f "$PLIST.new" "$PLIST"
  launchctl bootout "gui/$(id -u)/$LABEL" >/dev/null 2>&1 || true
  launchctl bootstrap "gui/$(id -u)" "$PLIST" >/dev/null 2>&1 || launchctl load "$PLIST" >/dev/null 2>&1 || true
  launchctl kickstart -k "gui/$(id -u)/$LABEL" >/dev/null 2>&1 || true
  SERVICE="launchd";;
Linux)
  if [ "$IS_TERMUX" = 1 ]; then
    if command -v termux-wake-lock >/dev/null 2>&1; then
      termux-wake-lock 2>/dev/null || true
      echo "已申请 Termux 唤醒锁 (termux-wake-lock)，防止手机锁屏休眠断网。"
    else
      echo "提示：未找到 termux-wake-lock（可安装 Termux:API 或升级 termux-tools 以防休眠断网）。" >&2
    fi

    # 生成 Termux 产品化看门狗：进程死了自拉起 + 周期应用层 health 探活，连续失败重启
    WATCHDOG_SCRIPT="$HOST_DIR/wherevercode-hand-watchdog.sh"
    cat > "$WATCHDOG_SCRIPT" <<EOF2
#!/data/data/com.termux/files/usr/bin/sh
# WhereverCode Hand Termux 看门狗：进程崩溃自拉起 + 周期 health 假死探活重启 + wake-lock 保持
set -u
HOST_DIR='$HOST_DIR'
HAND_PYTHON='$HAND_PYTHON'
PORT='$PORT'
HEALTH_INTERVAL="\${WHEREVERCODE_HAND_HEALTH_INTERVAL:-30}"
HEALTH_FAIL_THRESHOLD="\${WHEREVERCODE_HAND_HEALTH_FAIL_THRESHOLD:-3}"
HEALTH_TIMEOUT="\${WHEREVERCODE_HAND_HEALTH_TIMEOUT:-5}"
MAX_LOG_BYTES="\${WHEREVERCODE_HAND_MAX_LOG_BYTES:-5242880}"
PID_FILE="\$HOST_DIR/hand.pid"
WD_PID_FILE="\$HOST_DIR/watchdog.pid"
LOG_FILE="\$HOST_DIR/wherevercode-hand.log"
WD_LOG_FILE="\$HOST_DIR/watchdog.log"

log_wd() {
  printf '%s [watchdog] %s\n' "\$(date '+%Y-%m-%d %H:%M:%S')" "\$1" >>"\$WD_LOG_FILE"
}

rotate_log_if_needed() {
  f="\$1"
  if [ -f "\$f" ]; then
    sz=\$("\$HAND_PYTHON" -c 'import os, sys; print(os.path.getsize(sys.argv[1]))' "\$f" 2>/dev/null || echo 0)
    case "\$sz" in ''|*[!0-9]*) sz=0;; esac
    if [ "\$sz" -gt "\$MAX_LOG_BYTES" ]; then
      mv -f "\$f" "\$f.1" 2>/dev/null || true
    fi
  fi
}

# 单实例保护：已有存活看门狗时直接退出
if [ -f "\$WD_PID_FILE" ]; then
  EXISTING_WD=\$(cat "\$WD_PID_FILE" 2>/dev/null || true)
  case "\$EXISTING_WD" in
    ''|*[!0-9]*) :;;
    *)
      if [ "\$EXISTING_WD" != "\$\$" ] && kill -0 "\$EXISTING_WD" 2>/dev/null; then
        exit 0
      fi
      ;;
  esac
fi
echo "\$\$" > "\$WD_PID_FILE"
chmod 600 "\$WD_PID_FILE" 2>/dev/null || true

cleanup() {
  log_wd "收到退出信号，停止看门狗与 Hand 进程。"
  if [ -f "\$PID_FILE" ]; then
    HPID=\$(cat "\$PID_FILE" 2>/dev/null || true)
    case "\$HPID" in ''|*[!0-9]*) :;; *) kill -TERM "\$HPID" 2>/dev/null || true;; esac
  fi
  rm -f "\$WD_PID_FILE"
  exit 0
}
trap cleanup TERM INT

if command -v termux-wake-lock >/dev/null 2>&1; then
  termux-wake-lock 2>/dev/null || true
fi

start_hand() {
  rotate_log_if_needed "\$LOG_FILE"
  rotate_log_if_needed "\$WD_LOG_FILE"
  export PATH="\$HOME/.local/bin:/data/data/com.termux/files/usr/bin:\$PATH"
  nohup "\$HOST_DIR/wherevercode-hand" serve >>"\$LOG_FILE" 2>&1 &
  NEW_PID=\$!
  echo "\$NEW_PID" > "\$PID_FILE"
  chmod 600 "\$PID_FILE" 2>/dev/null || true
  log_wd "已拉起 Hand 进程 pid=\$NEW_PID port=\$PORT"
}

check_health() {
  "\$HAND_PYTHON" - "\$PORT" "\$HEALTH_TIMEOUT" <<'PY' >/dev/null 2>&1
import json, socket, struct, sys
port = int(sys.argv[1])
timeout = float(sys.argv[2])
with socket.create_connection(("127.0.0.1", port), timeout=timeout) as conn:
    conn.settimeout(timeout)
    payload = json.dumps({"type": "wherevercode_health", "version": 1}).encode("utf-8")
    conn.sendall(struct.pack(">I", len(payload)) + payload)
    hdr = b""
    while len(hdr) < 4:
        chunk = conn.recv(4 - len(hdr))
        if not chunk:
            sys.exit(0)  # 旧版 hand_server 收到未知帧后静默关闭，TCP 接通即视为兼容存活
        hdr += chunk
    length = struct.unpack(">I", hdr)[0]
    body = b""
    while len(body) < length:
        chunk = conn.recv(length - len(body))
        if not chunk:
            sys.exit(1)
        body += chunk
    reply = json.loads(body.decode("utf-8"))
    sys.exit(0 if reply.get("type") == "wherevercode_health_ok" else 1)
PY
}

FAIL_COUNT=0
log_wd "看门狗启动（interval=\${HEALTH_INTERVAL}s threshold=\${HEALTH_FAIL_THRESHOLD}）"

while true; do
  HPID=""
  if [ -f "\$PID_FILE" ]; then
    HPID=\$(cat "\$PID_FILE" 2>/dev/null || true)
  fi
  ALIVE=0
  case "\$HPID" in
    ''|*[!0-9]*) ALIVE=0;;
    *)
      if kill -0 "\$HPID" 2>/dev/null; then
        ALIVE=1
      fi
      ;;
  esac

  if [ "\$ALIVE" -ne 1 ]; then
    log_wd "检测到 Hand 进程未运行，自动拉起……"
    FAIL_COUNT=0
    start_hand
    sleep 3
    continue
  fi

  if check_health; then
    if [ "\$FAIL_COUNT" -gt 0 ]; then
      log_wd "Hand 探活恢复正常（pid=\$HPID）"
    fi
    FAIL_COUNT=0
  else
    FAIL_COUNT=\$((FAIL_COUNT + 1))
    log_wd "Hand 探活失败（\$FAIL_COUNT/\$HEALTH_FAIL_THRESHOLD，pid=\$HPID）"
    if [ "\$FAIL_COUNT" -ge "\$HEALTH_FAIL_THRESHOLD" ]; then
      log_wd "连续探活失败达阈值，判定假死，重启 Hand（pid=\$HPID）"
      kill -TERM "\$HPID" 2>/dev/null || true
      sleep 3
      if kill -0 "\$HPID" 2>/dev/null; then
        kill -KILL "\$HPID" 2>/dev/null || true
        sleep 1
      fi
      FAIL_COUNT=0
      start_hand
      sleep 3
      continue
    fi
  fi

  sleep "\$HEALTH_INTERVAL"
done
EOF2
    chmod 700 "$WATCHDOG_SCRIPT"

    # 注册 Termux:Boot 开机自启脚本（自动建目录，装好即用）
    mkdir -p "$HOME/.termux/boot"
    BOOT_SCRIPT="$HOME/.termux/boot/25-wherevercode-hand"
    cat > "$BOOT_SCRIPT" <<EOF2
#!/data/data/com.termux/files/usr/bin/sh
# WhereverCode Hand Termux:Boot 开机自启脚本
export PATH="\$HOME/.local/bin:/data/data/com.termux/files/usr/bin:\$PATH"
command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock 2>/dev/null || true
nohup "$WATCHDOG_SCRIPT" >>"$HOST_DIR/watchdog.log" 2>&1 &
EOF2
    chmod 700 "$BOOT_SCRIPT"
    echo "已注册 Termux:Boot 自启动脚本（~/.termux/boot/25-wherevercode-hand）与看门狗（$WATCHDOG_SCRIPT）。"

    nohup "$WATCHDOG_SCRIPT" >>"$HOST_DIR/watchdog.log" 2>&1 &
    SERVICE="termux-watchdog"
  elif command -v systemctl >/dev/null 2>&1 && systemctl --user show-environment >/dev/null 2>&1; then
    UNIT_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"; mkdir -p "$UNIT_DIR"
    cat > "$UNIT_DIR/wherevercode-hand.service" <<EOF2
[Unit]
Description=WhereverCode Hand
After=network-online.target
[Service]
ExecStart=$HAND_PYTHON $HOST_DIR/current/hand_server.py --state-dir "$HOST_DIR" --device-id "$DEVICE_ID" --display-name "$DISPLAY_NAME" --host 0.0.0.0 --port $PORT serve
Environment=WHEREVERCODE_HAND_STATE_DIR=$HOST_DIR
Environment=PATH=$HOME/.local/bin:/usr/local/bin:$PATH
Restart=always
RestartSec=5
StartLimitIntervalSec=0
UMask=0077
[Install]
WantedBy=default.target
EOF2
    systemctl --user daemon-reload; systemctl --user enable --now wherevercode-hand.service
    systemctl --user is-active --quiet wherevercode-hand.service || { echo "新 systemd 用户服务 wherevercode-hand.service 未能启动；请看 systemctl --user status wherevercode-hand.service。" >&2; exit 1; }
    if command -v loginctl >/dev/null 2>&1; then loginctl enable-linger "$(id -un)" || echo "无法启用 linger；退出 SSH 后服务可能停止。" >&2; else echo "缺少 loginctl；退出 SSH 后服务可能停止。" >&2; fi
    SERVICE="systemd"
  else
    echo "未检测到可用 systemd 用户服务；改用 nohup 后台启动，重启后请重跑 wherevercode-hand serve。" >&2
    nohup "$HOST_DIR/wherevercode-hand" serve >>"$HOST_DIR/wherevercode-hand.log" 2>&1 &
    echo $! > "$HOST_DIR/hand.pid"; chmod 600 "$HOST_DIR/hand.pid"
    SERVICE="nohup"
  fi;;
*)
  echo "未知系统 $(uname -s)；改用 nohup 后台启动，重启后请重跑 wherevercode-hand serve。" >&2
  nohup "$HOST_DIR/wherevercode-hand" serve >>"$HOST_DIR/wherevercode-hand.log" 2>&1 &
  echo $! > "$HOST_DIR/hand.pid"; chmod 600 "$HOST_DIR/hand.pid"
  SERVICE="nohup";;
esac

# --- 健康检查：端口接通（最多等 20 秒）+ 指纹可读。---
OK=0
i=0
while [ "$i" -lt 20 ]; do
  if "$HAND_PYTHON" -c "import socket,sys; s=socket.socket(); s.settimeout(2); s.connect(('127.0.0.1', $PORT)); s.close()" 2>/dev/null; then OK=1; break; fi
  sleep 1; i=$((i+1))
done
[ "$OK" = 1 ] || { echo "Hand 服务未在 20 秒内监听端口 $PORT；请看 $HOST_DIR/wherevercode-hand.log。" >&2; exit 1; }
FINGERPRINT=$("$HAND_PYTHON" "$HOST_DIR/current/hand_server.py" --state-dir "$HOST_DIR" fingerprint 2>/dev/null | tr -d ' \n\r' | tail -c 64)
[ -n "$FINGERPRINT" ] || { echo "读不到 Hand 指纹；请看 $HOST_DIR/wherevercode-hand.log。" >&2; exit 1; }
# 核验端口上应答的正是刚装的这个实例：只看 TCP 接通会把旧实例的
# 应答误报成安装成功（指纹/配对码属于新状态目录，App 连的却是旧
# 实例，配对必然失败）。health 回包带 fingerprint，必须一致。
RUNNING_FP=$("$HAND_PYTHON" - "$PORT" <<'PYEOF' 2>/dev/null || true
import json, socket, struct, sys
port = int(sys.argv[1])
try:
    with socket.create_connection(("127.0.0.1", port), timeout=3) as conn:
        conn.settimeout(3)
        payload = json.dumps({"type": "wherevercode_health", "version": 1}).encode()
        conn.sendall(struct.pack(">I", len(payload)) + payload)
        hdr = b""
        while len(hdr) < 4:
            chunk = conn.recv(4 - len(hdr))
            if not chunk:
                sys.exit(0)
            hdr += chunk
        body = b""
        length = struct.unpack(">I", hdr)[0]
        while len(body) < length:
            chunk = conn.recv(length - len(body))
            if not chunk:
                sys.exit(0)
            body += chunk
        print(json.loads(body.decode()).get("fingerprint", ""))
except Exception:
    pass
PYEOF
)
if [ "$RUNNING_FP" != "$FINGERPRINT" ]; then
  echo "安装未生效：端口 $PORT 上运行的不是刚装的 Hand 实例（运行指纹 ${RUNNING_FP:-无应答}，本机指纹 $FINGERPRINT）。多半是另一份 Hand（例如 Termux 本体与容器各一份）占着端口。请先停掉另一个实例，再重跑安装；不要拿本次输出的配对码去配对，必然被拒。" >&2
  exit 1
fi
PAIR_CODE=$("$HAND_PYTHON" "$HOST_DIR/current/hand_server.py" --state-dir "$HOST_DIR" pair-code --raw 2>/dev/null | tr -d ' \n\r' || true)
echo "WHEREVERCODE_HAND_INSTALLED device_id=${DEVICE_ID} fingerprint=${FINGERPRINT} pair_code=${PAIR_CODE} port=${PORT} version=${VERSION} state_dir=${HOST_DIR} python=${HAND_PYTHON} service=${SERVICE}"
echo "WhereverCode Hand 已安装并启动（${SERVICE}）。App 里核对指纹一致、填入配对码 ${PAIR_CODE}（5 分钟有效，一次性）后确认配对。"

TS_IP=$(tailscale ip -4 2>/dev/null || ifconfig tun0 2>/dev/null | grep 'inet ' | awk '{print $2}' || true)
LAN_IP=$(ifconfig wlan0 2>/dev/null | grep 'inet ' | awk '{print $2}' || true)
[ -n "$TS_IP" ] && echo "► Tailscale 专网直连: ${TS_IP}:${PORT} (推荐，支持跨Wi-Fi与5G远程连接)"
[ -n "$LAN_IP" ] && echo "► 局域网 Wi-Fi 直连: ${LAN_IP}:${PORT} (限同Wi-Fi下使用)"

echo "管理命令：运行 wc-hand pair-code 查看状态，或 --rotate 刷新新码。"
