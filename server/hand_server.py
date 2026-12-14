#!/usr/bin/env python3
"""WhereverCode V5 远程 Hand 服务端（阶段 B，VPS 侧最小实现）。

协议与 App 侧 `core/mcp/HandClient`、`core/mcp/HandProtocol`、
`core/security/DeviceKeys`、`core/security/TaskCredential` 同款，
源码自主写（只学老项目 cross_device_mcp.py / cross_device_crypto.py /
cross_device_credentials.py 的协议思路，不复用其代码与 bug）。

传输：TCP（Tailnet 内明文 TCP，认证/加密边界是密封信封本身，
不另做 TLS）。每帧 = 4 字节大端长度 + 负载，最大 4MB。
一次调用一个新连接；一次 run 调用在连接上流式回 progress/result。

握手（明文 JSON，一帧来回，不执行任何操作）：
  App → {"type":"wherevercode_hello","version":1,
         "device_id":…,"public_key_b64":…}
  VPS → 同 type/version + device_id + display_name +
         public_key_b64 + agents:[{agent_id,display_name,kind,
         capabilities,folder,available}]
  available = 服务端检查过该 agent 的入口命令存在。

调用（密封帧，AES-256-GCM：12 字节 nonce 在前，密文，16 字节 tag 在后）：
  信封 {"type":"cross_device_tool_call","version":1,"seq":N,
    "task_id":…,"agent_id":…,"source_device_id":…,
    "target_device_id":…,"folder":…,"action":"list|read|write|run",
    "args":{…}}，其中
    - args["credential"]：v2 任务凭证（Base64url 的 JSON，
      v=2，HMAC-SHA256 签名，密钥 = SHA-256(signingKey)，
      canonical payload 以 "|" 连接
      user_id|task_id|attempt|source_device_id|target_device_id|
      agent_id|folder|iat|exp|jti|scope_agent_id|scope_folder|
      epoch|goal_version）；
    - run 的 argv 走 args["argv"]（JSON 数组），超时走 args["timeout"]；
    - 执行栅栏快照走 args["control"]（JSON：{"goal_version":N,"epoch":N}）。
  会话密钥：X25519 + HKDF-SHA256，salt = SHA-256(两公钥排序拼接)，
  info = "wherevercode-cross-device/v1"。
  凭证签名密钥：HKDF-SHA256(sessionKey,
    salt=SHA-256("wherevercode-credential-signing/v1"),
    info="wherevercode-credential-signing/v1", 32)，双方各自推导，
  不另行交换。

回包（同密封帧，type 三种）：
  cross_device_progress {"message":…,"percent":…?}
  cross_device_result   {"output":…}
  cross_device_error    {"code":…,"message":…}
  服务端随后关闭连接。run 被控制指令停掉时，终态 error 帧的
  code 为 "remote_controlled_stop"（App 侧据此落 cancelled）。

配对（双向、显式、无自动信任）：
  App 的 hello 到达时，若其 device_id 不在 paired_clients.json 里，
  记为 PENDING（只存公钥，不执行）；maintainer 在 VPS 上跑
  `hand_server.py pair-approve <device-id>` 后才算 APPROVED，
  之后该设备的密封调用才会被受理。未配对设备的密封调用
  一律以 cross_device_not_authorized 拒绝。

授权（auth.json）：agent_id → 允许访问的文件夹列表。
  凭证的 folder 必须在该 agent 的授权列表里（词法归一化后比较），
  否则 wrong_folder。run 只允许注册在 agents.json 里的 agent
  命令（argv[0] == "agent"，argv[1] 为 agent_id），或控制命令
  （argv[0] == "__control__"）。不接受任意 shell 命令。

状态文件（--state-dir，默认 ~/.wherevercode/hand-server）：
  server_key.json  服务端 X25519 密钥对（0600 权限，首次启动生成）
  paired_clients.json  device_id → {public_key_b64, status, added_at}
  auth.json        agent_id → [folder, …]
  agents.json      agent_id → {display_name, kind, capabilities,
                    folder, command:[…], env:{…}}
  tasks.json       task_id → {goal_version, epoch, agent_id, folder}
  audit.jsonl      审计日志（JSON 行，绝不写凭证、密钥与正文密钥）

依赖：Python 3.10+ 标准库 + cryptography（pip install cryptography）。
不依赖旧平台服务器/账号/数据库。
"""

from __future__ import annotations

import argparse
import base64
from datetime import datetime, timezone
import glob
import hashlib
import hmac
import json
import os
import re
import secrets
import shutil
import signal
import socket
import socketserver
import subprocess
import sys
import stat
import tempfile
import threading
import time
import urllib.parse
import uuid

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric.x25519 import (
    X25519PrivateKey,
    X25519PublicKey,
)
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

try:
    from .hand_turn_reporter import (
        DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
        HandTurnReporter,
    )
    from .acp_client import (
        ACP_PROTOCOL_VERSION,
        AcpClient,
        AcpError,
        DEFAULT_ACP_REGISTRY,
        load_acp_registry_entries,
        probe_acp_initialize,
        resolve_acp_launch_spec,
    )
except ImportError:
    from hand_turn_reporter import (
        DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
        HandTurnReporter,
    )
    from acp_client import (
        ACP_PROTOCOL_VERSION,
        AcpClient,
        AcpError,
        DEFAULT_ACP_REGISTRY,
        load_acp_registry_entries,
        probe_acp_initialize,
        resolve_acp_launch_spec,
    )

VERSION = 1
HKDF_INFO = b"wherevercode-cross-device/v1"
CREDENTIAL_SIGNING_INFO = b"wherevercode-credential-signing/v1"
MAX_FRAME_BYTES = 4 * 1024 * 1024
MAX_TEXT_BYTES = 2 * 1024 * 1024
MAX_OUTPUT_CHARS = 20_000
MAX_ARTIFACT_BYTES = 1024 * 1024
DEFAULT_PORT = 18743
DEFAULT_TIMEOUT_SECONDS = 600
CREDENTIAL_TTL_SECONDS = 900
DEFAULT_PROBE_INTERVAL_SECONDS = 60.0
DEFAULT_PROBE_TIMEOUT_SECONDS = 8.0
DEFAULT_PROBE_MAX_RETRIES = 3
DEFAULT_PROBE_RETRY_BACKOFF = (0.5, 1.0, 2.0)
DEFAULT_TRANSIENT_FAILURE_THRESHOLD = 3

PROBE_STATUS_AVAILABLE = "available"
PROBE_STATUS_NOT_INSTALLED = "not_installed"
PROBE_STATUS_NOT_LOGGED_IN = "not_logged_in"
PROBE_STATUS_TRANSIENT_FAILURE = "transient_failure"
PROBE_STATUS_VERSION_CHANGED = "version_changed"

# Non-ACP fallback adapter table (empty by default: ACP Registry is primary).
# Entries only declare launch command and probe method, e.g.:
#   {"my-cli": {"display_name": "My CLI", "command": ["my-cli", "--prompt", "{prompt}"],
#               "probe": {"args": ["--version"], "models_args": ["models"]}}}
DEFAULT_NON_ACP_ADAPTERS: dict[str, dict] = {}

ERR_NOT_AUTHORIZED = "cross_device_not_authorized"
ERR_INVALID_CREDENTIAL = "invalid_credential"
ERR_EXPIRED_CREDENTIAL = "expired_credential"
ERR_REVOKED_CREDENTIAL = "revoked_credential"
ERR_WRONG_TASK = "wrong_task"
ERR_WRONG_TARGET = "wrong_target"
ERR_WRONG_FOLDER = "wrong_folder"
ERR_COMMAND_NOT_ALLOWED = "command_not_allowed"
ERR_PATH_NOT_ALLOWED = "path_not_allowed"
ERR_STALE_GOAL_VERSION = "stale_goal_version"
ERR_STALE_EPOCH = "stale_epoch"
ERR_AGENT_NOT_FOUND = "agent_not_found"
ERR_REMOTE_CONTROLLED_STOP = "remote_controlled_stop"
ERR_AGENT_TIMEOUT = "agent_timeout"
ERR_PAIR_CODE_WRONG = "pair_code_wrong"
ERR_PAIR_CODE_EXPIRED = "pair_code_expired"
ERR_PAIR_CODE_CONSUMED = "pair_code_consumed"
ERR_PAIR_CODE_LOCKED = "pair_code_locked"
ERR_DEVICE_REVOKED = "device_revoked"

PAIR_CODE_LENGTH = 6
PAIR_CODE_TTL_SECONDS = 300
PAIR_CODE_MAX_FAILURES = 5
PAIR_CODE_LOCKOUT_SECONDS = 900

HAND_DISCOVERY_PORT = 48766
HAND_DISCOVERY_PROBE = b"WHEREVERCODE-HAND-DISCOVER/1"


# --------------------------------------------------------------------------
# 小工具
# --------------------------------------------------------------------------

def b64e(data: bytes) -> str:
    return base64.b64encode(data).decode("ascii")


def b64d(text: str) -> bytes:
    padded = text + "=" * ((4 - len(text) % 4) % 4)
    return base64.b64decode(padded)


def b64url_e(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def b64url_d(text: str) -> bytes:
    padded = text + "=" * ((4 - len(text) % 4) % 4)
    return base64.urlsafe_b64decode(padded)


def canonical_folder(folder: str) -> str:
    """词法归一化：与 App 侧 TaskCredentialIssuer.canonicalFolderLexical 同款。"""
    folder = folder.replace("\\", "/")
    parts = []
    for part in folder.split("/"):
        if part in ("", "."):
            continue
        if part == "..":
            if parts:
                parts.pop()
        else:
            parts.append(part)
    prefix = "/" if folder.startswith("/") else ""
    return prefix + "/".join(parts)


def hkdf_sha256(ikm: bytes, salt: bytes, info: bytes, length: int = 32) -> bytes:
    return HKDF(
        algorithm=hashes.SHA256(),
        length=length,
        salt=salt,
        info=info,
    ).derive(ikm)


def derive_session_key(own_private: bytes, own_public: bytes, peer_public: bytes) -> bytes:
    """X25519 + HKDF；与 App 侧 DeviceKeys.deriveSessionKey 同款。"""
    private = X25519PrivateKey.from_private_bytes(own_private)
    peer = X25519PublicKey.from_public_bytes(peer_public)
    shared = private.exchange(peer)
    first, second = (
        (own_public, peer_public)
        if own_public <= peer_public
        else (peer_public, own_public)
    )
    salt = hashlib.sha256(first + second).digest()
    return hkdf_sha256(shared, salt, HKDF_INFO, 32)


def derive_signing_key(session_key: bytes) -> bytes:
    """凭证签名密钥：由会话密钥再 HKDF 一次，双方各自推导。"""
    salt = hashlib.sha256(CREDENTIAL_SIGNING_INFO).digest()
    return hkdf_sha256(session_key, salt, CREDENTIAL_SIGNING_INFO, 32)


def seal(session_key: bytes, plaintext: bytes) -> bytes:
    """AES-256-GCM：12 字节 nonce 在前，密文，16 字节 tag 在后。"""
    nonce = os.urandom(12)
    return nonce + AESGCM(session_key).encrypt(nonce, plaintext, None)


def open_sealed(session_key: bytes, sealed: bytes) -> bytes:
    if len(sealed) < 12 + 16:
        raise ValueError("sealed blob too short")
    nonce, ciphertext = sealed[:12], sealed[12:]
    return AESGCM(session_key).decrypt(nonce, ciphertext, None)


def read_frame(conn: socket.socket, timeout: float) -> bytes:
    conn.settimeout(timeout)
    header = b""
    while len(header) < 4:
        chunk = conn.recv(4 - len(header))
        if not chunk:
            raise ConnectionError("connection closed while reading frame header")
        header += chunk
    length = int.from_bytes(header, "big")
    if length <= 0 or length > MAX_FRAME_BYTES:
        raise ValueError(f"frame length out of range: {length}")
    payload = b""
    while len(payload) < length:
        chunk = conn.recv(min(65536, length - len(payload)))
        if not chunk:
            raise ConnectionError("connection closed while reading frame")
        payload += chunk
    return payload


def write_frame(conn: socket.socket, payload: bytes) -> None:
    if len(payload) > MAX_FRAME_BYTES:
        raise ValueError("frame too large")
    conn.sendall(len(payload).to_bytes(4, "big") + payload)


# --------------------------------------------------------------------------
# 任务凭证（v2，与 App 侧 TaskCredential 同款）
# --------------------------------------------------------------------------

def canonical_payload(cred: dict) -> bytes:
    fields = [
        cred.get("user_id", ""),
        cred.get("task_id", ""),
        cred.get("attempt", ""),
        cred.get("source_device_id", ""),
        cred.get("target_device_id", ""),
        cred.get("agent_id", ""),
        cred.get("folder", ""),
        str(cred.get("iat", 0)),
        str(cred.get("exp", 0)),
        cred.get("jti", ""),
        cred.get("scope", {}).get("agent_id", ""),
        cred.get("scope", {}).get("folder", ""),
        str(cred.get("epoch", 1)),
        str(cred.get("goal_version", 1)),
    ]
    return "|".join(fields).encode("utf-8")


def parse_wire_credential(wire: str) -> dict | None:
    try:
        obj = json.loads(b64url_d(wire).decode("utf-8"))
        if obj.get("v") != 2:
            return None
        sig = b64d(obj.get("sig_b64", ""))
        if not sig:
            return None
        cred = {
            "user_id": obj.get("user_id", ""),
            "task_id": obj.get("task_id", ""),
            "attempt": obj.get("attempt", ""),
            "source_device_id": obj.get("source_device_id", ""),
            "target_device_id": obj.get("target_device_id", ""),
            "agent_id": obj.get("agent_id", ""),
            "folder": obj.get("folder", ""),
            "iat": obj.get("iat", 0),
            "exp": obj.get("exp", 0),
            "jti": obj.get("jti", ""),
            "scope": obj.get("scope", {}) or {},
            "epoch": obj.get("epoch", 1),
            "goal_version": obj.get("goal_version", 1),
            "sig": sig,
        }
        if not (cred["task_id"] and cred["jti"] and cred["target_device_id"]
                and cred["folder"] and cred["exp"] > 0):
            return None
        return cred
    except Exception:
        return None


def verify_credential(
    cred: dict,
    signing_key: bytes,
    expected_task_id: str,
    expected_target_device_id: str,
    expected_folder: str,
    expected_agent_id: str,
    authorized_folders: list[str],
    revoked_jtis: set[str],
    revoked_tasks: set[str],
    now: int,
) -> str | None:
    """返回 None 表示通过，否则返回错误码。校验顺序与 App 侧一致：
    签名 → 过期 → 撤销 → 绑定（任务/目标/文件夹）→ 授权仍存在。

    Older paired clients may omit agent_id. When the credential carries
    an agent binding, it must match the requested Agent.
    """
    mac_key = hashlib.sha256(signing_key).digest()
    expected_sig = hmac.new(mac_key, canonical_payload(cred), hashlib.sha256).digest()
    if not hmac.compare_digest(expected_sig, cred["sig"]):
        return ERR_INVALID_CREDENTIAL
    if cred["exp"] <= now:
        return ERR_EXPIRED_CREDENTIAL
    if cred["jti"] in revoked_jtis or cred["task_id"] in revoked_tasks:
        return ERR_REVOKED_CREDENTIAL
    if cred["task_id"] != expected_task_id:
        return ERR_WRONG_TASK
    if cred["target_device_id"] != expected_target_device_id:
        return ERR_WRONG_TARGET
    if canonical_folder(cred["folder"]) != canonical_folder(expected_folder):
        return ERR_WRONG_FOLDER
    if canonical_folder(expected_folder) not in [canonical_folder(f) for f in authorized_folders]:
        return ERR_WRONG_FOLDER
    if cred["agent_id"] and cred["agent_id"] != expected_agent_id:
        return ERR_WRONG_TASK
    return None


# --------------------------------------------------------------------------
# 状态存储
# --------------------------------------------------------------------------

class StateStore:
    """state-dir 下的 JSON 文件集合（小文件，全量读写，加锁）。"""

    def __init__(self, state_dir: str):
        self.dir = os.path.expanduser(state_dir)
        os.makedirs(self.dir, exist_ok=True)
        self.lock = threading.RLock()

    def _path(self, name: str) -> str:
        return os.path.join(self.dir, name)

    def load_json(self, name: str, default):
        path = self._path(name)
        try:
            with open(path, "r", encoding="utf-8") as f:
                return json.load(f)
        except (FileNotFoundError, json.JSONDecodeError):
            return default

    def save_json(self, name: str, data) -> None:
        path = self._path(name)
        tmp = path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=2)
        os.replace(tmp, path)

    def audit(self, event: dict) -> None:
        """审计日志：只记元数据（task/agent/action/结果），绝不记凭证与密钥。"""
        event = dict(event)
        event["ts"] = int(time.time())
        line = json.dumps(event, ensure_ascii=False)
        with self.lock:
            with open(self._path("audit.jsonl"), "a", encoding="utf-8") as f:
                f.write(line + "\n")


# --------------------------------------------------------------------------
# 服务端
# --------------------------------------------------------------------------

def git_repos_for_folder(folder: str) -> list[dict]:
    """P1 能力卡（2026-11-11）：读一个文件夹的 git 检出信息。

    只读 `git rev-parse`（分支 + 12 位短 commit），不写任何东西。
    不是 git 仓库、git 不在、超时、任何异常都返回 []——调用方按
    “未知”处理，绝不编造分支/commit。"""
    if not folder or not os.path.isdir(folder):
        return []
    try:
        branch = subprocess.run(
            ["git", "-C", folder, "rev-parse", "--abbrev-ref", "HEAD"],
            capture_output=True, text=True, timeout=5,
        )
        commit = subprocess.run(
            ["git", "-C", folder, "rev-parse", "--short=12", "HEAD"],
            capture_output=True, text=True, timeout=5,
        )
        if branch.returncode != 0 or commit.returncode != 0:
            return []
        b = branch.stdout.strip()
        c = commit.stdout.strip()
        if not b or not c:
            return []
        return [{"path": folder, "branch": b, "commit": c}]
    except Exception:
        return []


# A detached watchdog owns the read end of a pipe held by Hand. EOF
# means the server exited (including SIGKILL) or finished the run.
_PROCESS_WATCHDOG = """
import os, signal, sys
read_fd = int(sys.argv[1])
group = os.getpgrp()
if os.fork() == 0:
    os.setsid()
    for fd in (0, 1, 2):
        try:
            os.close(fd)
        except OSError:
            pass
    try:
        os.read(read_fd, 1)
        os.killpg(group, signal.SIGKILL)
    except ProcessLookupError:
        pass
    finally:
        os._exit(0)
os.close(read_fd)
os.execv(sys.argv[2], sys.argv[2:])
"""



# Dead-peer detection without waiting for a write: a phone that loses power
# or network never sends FIN, so a paused (SIGSTOP) run would otherwise sit
# until its timeout. Keepalive probes make the socket readable with an error
# within ~35s, and the run loops treat a readable connection as closed.
KEEPALIVE_IDLE_SECONDS = 20
KEEPALIVE_INTERVAL_SECONDS = 5
KEEPALIVE_PROBES = 3


def enable_keepalive(conn) -> None:
    try:
        conn.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
        idle = getattr(socket, "TCP_KEEPIDLE", None) or getattr(socket, "TCP_KEEPALIVE", None)
        if idle is not None:
            conn.setsockopt(socket.IPPROTO_TCP, idle, KEEPALIVE_IDLE_SECONDS)
        if hasattr(socket, "TCP_KEEPINTVL"):
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPINTVL, KEEPALIVE_INTERVAL_SECONDS)
        if hasattr(socket, "TCP_KEEPCNT"):
            conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_KEEPCNT, KEEPALIVE_PROBES)
    except (OSError, AttributeError, ValueError):
        pass  # Best effort: unsupported platforms keep the old behavior.


def spawn_agent(argv, **kwargs):
    read_fd, lease_fd = os.pipe()
    try:
        proc = subprocess.Popen(
            [sys.executable, "-c", _PROCESS_WATCHDOG, str(read_fd), *argv],
            pass_fds=(read_fd,), start_new_session=True, **kwargs,
        )
    except BaseException:
        os.close(lease_fd)
        raise
    finally:
        os.close(read_fd)
    return proc, lease_fd


# --------------------------------------------------------------------------
# 动态 CLI Agent 发现与 provider 防误判探测
# --------------------------------------------------------------------------

_LOG_NOISE_PREFIXES = (
    "ERROR: logging before google.Init:",
    "WARNING:",
    "WARN:",
    "INFO:",
    "DEBUG:",
)

_SEMVER_RE = re.compile(r"(?:\b[vV]|(?<![A-Za-z0-9.]))(\d+\.\d+(?:\.\d+)?(?:[-+][A-Za-z0-9._-]+)?)\b")

_NOT_LOGGED_IN_PATTERNS = (
    re.compile(r"\bnot\s+logged\s+in\b", re.IGNORECASE),
    re.compile(r"\blogin\s+required\b", re.IGNORECASE),
    re.compile(r"\bplease\s+(?:log\s*in|sign\s*in)\b", re.IGNORECASE),
    re.compile(r"\bsign\s+in\s+required\b", re.IGNORECASE),
    re.compile(r"\bunauthenticated\b", re.IGNORECASE),
    re.compile(r"\bunauthorized\b", re.IGNORECASE),
    re.compile(r"\bauth(?:entication)?\s+(?:required|failed|expired)\b", re.IGNORECASE),
    re.compile(r"\bno\s+credentials\b", re.IGNORECASE),
    re.compile(r"\bcredentials?\s+(?:missing|expired|invalid)\b", re.IGNORECASE),
    re.compile(r"\btoken\s+expired\b", re.IGNORECASE),
    re.compile(r"\b(?:missing|invalid)\s+api[_\s-]?key\b", re.IGNORECASE),
    re.compile(r"\brun\s+[`'\"]?[a-z0-9._-]+\s+login[`'\"]?\b", re.IGNORECASE),
    re.compile(r"\b401\b.*\bunauthorized\b", re.IGNORECASE),
)

_MODEL_ERROR_PATTERNS = (
    re.compile(r"\bunknown\s+model\b", re.IGNORECASE),
    re.compile(r"\bmodel\s+not\s+found\b", re.IGNORECASE),
    re.compile(r"\binvalid\s+model\b", re.IGNORECASE),
    re.compile(r"\bunsupported\s+model\b", re.IGNORECASE),
    re.compile(r"\bno\s+such\s+model\b", re.IGNORECASE),
    re.compile(r"\bdeprecated\s+model\b", re.IGNORECASE),
    re.compile(r"\bnot\s+a\s+valid\s+model\b", re.IGNORECASE),
    re.compile(r"\bmodel\b[^\n]{0,80}\b(?:not\s+available|does\s+not\s+exist|unavailable)\b", re.IGNORECASE),
)

_MODEL_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:/-]{1,127}$")
_MODEL_HEADER_WORDS = {"id", "model", "models", "name", "available", "usage", "usage:", "error:", "warning:"}


def _utc_iso(ts: float) -> str:
    return datetime.fromtimestamp(ts, tz=timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _expand_path_with_env(raw_path: str, env: dict[str, str]) -> str:
    home = env.get("HOME", os.path.expanduser("~"))
    expanded = raw_path
    if expanded.startswith("~/"):
        expanded = os.path.join(home, expanded[2:])
    elif expanded == "~":
        expanded = home

    def _repl(match: re.Match) -> str:
        key = match.group(1) or match.group(2)
        return env.get(key, "")

    expanded = re.sub(r"\$\{([A-Za-z_][A-Za-z0-9_]*)\}|\$([A-Za-z_][A-Za-z0-9_]*)", _repl, expanded)
    return expanded


def _is_executable_file(path: str) -> bool:
    try:
        return bool(path) and os.path.isfile(path) and os.access(path, os.X_OK)
    except OSError:
        return False


def _default_search_dirs(env: dict[str, str]) -> list[str]:
    home = env.get("HOME", os.path.expanduser("~"))
    prefix = env.get("PREFIX", "")
    extra_env = env.get("WHEREVERCODE_AGENT_SEARCH_DIRS", "")
    dirs: list[str] = []
    if extra_env:
        for item in extra_env.split(os.pathsep):
            item = item.strip()
            if item:
                dirs.append(_expand_path_with_env(item, env))
    path_val = env.get("PATH", "")
    if path_val:
        for item in path_val.split(os.pathsep):
            item = item.strip()
            if item:
                dirs.append(item)
    for fallback in (
        os.path.join(home, ".local", "bin"),
        os.path.join(home, ".opencode", "bin"),
        os.path.join(home, ".antigravity", "bin"),
        os.path.join(home, ".npm-global", "bin"),
        "/usr/local/bin",
        "/opt/homebrew/bin",
    ):
        dirs.append(fallback)
    if prefix:
        dirs.append(os.path.join(prefix, "bin"))
    seen: set[str] = set()
    out: list[str] = []
    for d in dirs:
        if d and d not in seen:
            seen.add(d)
            out.append(d)
    return out


def resolve_cli_binary(
    binary_names: list[str] | tuple[str, ...],
    extra_paths: list[str] | tuple[str, ...] = (),
    search_dirs: list[str] | tuple[str, ...] = (),
    env: dict[str, str] | None = None,
) -> str | None:
    """Resolve a CLI binary even when ~/.local/bin is not on PATH."""
    effective_env = dict(os.environ) if env is None else dict(env)
    candidate_dirs = [_expand_path_with_env(d, effective_env) for d in search_dirs if d]
    candidate_dirs.extend(_default_search_dirs(effective_env))
    seen_dirs: set[str] = set()
    ordered_dirs: list[str] = []
    for d in candidate_dirs:
        if d and d not in seen_dirs:
            seen_dirs.add(d)
            ordered_dirs.append(d)

    for name in binary_names:
        if not name:
            continue
        for directory in ordered_dirs:
            candidate = os.path.join(directory, name)
            if _is_executable_file(candidate):
                return os.path.abspath(candidate)

    for raw in extra_paths:
        if not raw:
            continue
        expanded = _expand_path_with_env(raw, effective_env)
        if not expanded:
            continue
        if any(ch in expanded for ch in ("*", "?", "[")):
            matches = sorted(glob.glob(expanded), reverse=True)
            for match in matches:
                if _is_executable_file(match):
                    return os.path.abspath(match)
        elif _is_executable_file(expanded):
            return os.path.abspath(expanded)
    return None


def _clean_output_lines(text: str) -> list[str]:
    lines: list[str] = []
    for raw in (text or "").splitlines():
        line = raw.strip()
        if not line:
            continue
        if any(line.startswith(prefix) for prefix in _LOG_NOISE_PREFIXES):
            continue
        lines.append(line)
    return lines


def parse_version_output(stdout: str, stderr: str = "") -> str | None:
    """Extract a clean version string while ignoring google.Init/log noise."""
    for source in (stdout, stderr):
        lines = _clean_output_lines(source)
        for line in lines:
            m = _SEMVER_RE.search(line)
            if m:
                return m.group(1)
        if lines:
            return lines[0][:64]
    return None


def is_not_logged_in_output(text: str) -> bool:
    if not text:
        return False
    return any(pat.search(text) for pat in _NOT_LOGGED_IN_PATTERNS)


def is_model_error_output(text: str) -> bool:
    if not text:
        return False
    return any(pat.search(text) for pat in _MODEL_ERROR_PATTERNS)


def parse_models_output(stdout: str) -> list[str]:
    """Parse CLI model list output (JSON array/object or aligned table like `agy models`)."""
    raw = (stdout or "").strip()
    if not raw:
        return []
    models: list[str] = []
    seen: set[str] = set()

    def _add(mid: str) -> None:
        mid = mid.strip()
        if not mid or mid in seen:
            return
        if mid.lower() in _MODEL_HEADER_WORDS:
            return
        if set(mid) <= {"-", "=", "_"}:
            return
        if _MODEL_ID_RE.match(mid):
            seen.add(mid)
            models.append(mid)

    # 1. JSON format
    if raw.startswith("[") or raw.startswith("{"):
        try:
            parsed = json.loads(raw)
            items = parsed if isinstance(parsed, list) else parsed.get("models", []) if isinstance(parsed, dict) else []
            if isinstance(items, list):
                for item in items:
                    if isinstance(item, str):
                        _add(item)
                    elif isinstance(item, dict):
                        for key in ("id", "model", "name"):
                            val = item.get(key)
                            if isinstance(val, str) and val.strip():
                                _add(val)
                                break
                if models:
                    return models
        except Exception:
            pass

    # 2. Line / aligned-column format (e.g. `agy models`)
    for line in _clean_output_lines(raw):
        tokens = line.split()
        if not tokens:
            continue
        _add(tokens[0])
    return models


def _choose_preferred_model(models: list[str], previous_model: str | None = None) -> str | None:
    if not models:
        return None
    if previous_model and previous_model in models:
        return previous_model
    for mid in models:
        if "orchestrator" not in mid.lower():
            return mid
    return models[0]


def _capabilities_from_acp(agent_caps: dict | None) -> list[str]:
    """Derive unified Hand capability tags from standard ACP agentCapabilities."""
    caps = ["acp", "dev", "code", "agent"]
    if not isinstance(agent_caps, dict):
        return caps
    if agent_caps.get("loadSession") or agent_caps.get("load_session"):
        caps.append("loadSession")
    prompt_caps = agent_caps.get("promptCapabilities") or agent_caps.get("prompt_capabilities") or {}
    if isinstance(prompt_caps, dict):
        for k, v in prompt_caps.items():
            if v:
                caps.append(f"prompt.{k}")
    mcp_caps = agent_caps.get("mcpCapabilities") or agent_caps.get("mcp_capabilities") or {}
    if isinstance(mcp_caps, dict):
        for k, v in mcp_caps.items():
            if v:
                caps.append(f"mcp.{k}")
    return caps


def _normalize_adapter_config(agent_id: str, raw: dict | str) -> dict:
    """Normalize a minimal non-ACP adapter config (command path or launch command + probe)."""
    if isinstance(raw, str):
        path = raw.strip()
        cfg: dict = {"command": [path, "{prompt}"], "binary_names": [path]} if path else {}
    else:
        cfg = dict(raw)
    probe_cfg = cfg.get("probe") if isinstance(cfg.get("probe"), dict) else {}
    raw_cmd = cfg.get("command") or cfg.get("command_template")
    if isinstance(raw_cmd, str) and raw_cmd.strip():
        command = [raw_cmd.strip(), "{prompt}"]
    elif isinstance(raw_cmd, (list, tuple)):
        command = [str(x) for x in raw_cmd]
    else:
        command = []
    path_hint = str(cfg.get("path") or "").strip()
    binary_names = list(cfg.get("binary_names") or [])
    if path_hint and path_hint not in binary_names:
        binary_names.insert(0, path_hint)
    if not binary_names and command:
        first = str(command[0])
        if first != "{binary}":
            binary_names = [first]
    if not binary_names:
        binary_names = [agent_id]
    if not command:
        command = [path_hint or "{binary}", "{prompt}"]
    return {
        "display_name": cfg.get("display_name", agent_id),
        "kind": cfg.get("kind", "cli"),
        "capabilities": list(cfg.get("capabilities") or ["dev", "code", "agent"]),
        "binary_names": binary_names,
        "extra_paths": list(cfg.get("extra_paths") or []),
        "command": command,
        "env": dict(cfg.get("env") or {}) if isinstance(cfg.get("env"), dict) else {},
        "version_args": list(probe_cfg.get("args") or cfg.get("version_args") or ["--version"]),
        "models_args": list(probe_cfg.get("models_args") or cfg.get("models_args") or []),
        "model_flag": probe_cfg.get("model_flag") or cfg.get("model_flag"),
        "model_probe_args": list(probe_cfg.get("model_probe_args") or cfg.get("model_probe_args") or []),
        "candidate_models": list(probe_cfg.get("candidate_models") or cfg.get("candidate_models") or []),
    }


class AgentDiscoveryManager:
    """ACP-first local Agent discovery & anti-false-negative probing.

    Primary route: consumes official ACP Registry JSON (plus optional standard
    acp.json `agent_servers`) and probes each installed agent via an ACP
    JSON-RPC 2.0 `initialize` handshake over stdio.

    Fallback route: non-ACP CLI adapters configured via `non_acp_adapters.json`
    (only launch command + probe method), normalized into the exact same
    registration and status model.
    """

    def __init__(
        self,
        state: StateStore,
        *,
        acp_registry: dict | list | None = None,
        acp_registry_path: str | None = None,
        acp_config_path: str | None = None,
        non_acp_adapters: dict[str, dict] | None = None,
        specs: dict[str, dict] | None = None,
        allow_npx: bool = False,
        allow_uvx: bool = False,
        probe_interval: float = DEFAULT_PROBE_INTERVAL_SECONDS,
        probe_timeout: float = DEFAULT_PROBE_TIMEOUT_SECONDS,
        max_retries: int = DEFAULT_PROBE_MAX_RETRIES,
        retry_backoff: tuple[float, ...] = DEFAULT_PROBE_RETRY_BACKOFF,
        transient_failure_threshold: int = DEFAULT_TRANSIENT_FAILURE_THRESHOLD,
        search_dirs: tuple[str, ...] = (),
        env_provider=None,
        sleep_fn=time.sleep,
        now_fn=time.time,
    ):
        self.state = state
        self.acp_registry_path = (
            acp_registry_path
            or os.environ.get("WHEREVERCODE_ACP_REGISTRY")
            or os.path.join(self.state.dir, "acp_registry.json")
        )
        self.acp_config_path = (
            acp_config_path
            or os.environ.get("WHEREVERCODE_ACP_CONFIG")
            or os.path.join(self.state.dir, "acp.json")
        )
        self.allow_npx = bool(allow_npx)
        self.allow_uvx = bool(allow_uvx)
        self.acp_entries: dict[str, dict] = {}
        if acp_registry is not None or specs is None:
            for entry in load_acp_registry_entries(
                acp_registry,
                registry_path=self.acp_registry_path,
                acp_config_path=self.acp_config_path,
            ):
                self.acp_entries[str(entry["id"])] = entry

        # Non-ACP fallback adapter layer (config table: launch command + probe method).
        adapters_source: dict[str, dict] = {}
        if non_acp_adapters is not None:
            adapters_source.update(non_acp_adapters)
        elif specs is not None:
            adapters_source.update(specs)
        else:
            adapters_source.update(DEFAULT_NON_ACP_ADAPTERS)
            disk_adapters = self.state.load_json("non_acp_adapters.json", {})
            if isinstance(disk_adapters, dict):
                adapters_source.update(disk_adapters)
            env_adapters_path = os.environ.get("WHEREVERCODE_NON_ACP_ADAPTERS", "").strip()
            if env_adapters_path and os.path.isfile(env_adapters_path):
                try:
                    with open(env_adapters_path, "r", encoding="utf-8") as f:
                        extra_adapters = json.load(f)
                    if isinstance(extra_adapters, dict):
                        adapters_source.update(extra_adapters)
                except (OSError, json.JSONDecodeError):
                    pass
        self.non_acp_adapters: dict[str, dict] = {
            k: _normalize_adapter_config(k, v)
            for k, v in adapters_source.items()
            if isinstance(v, (dict, str))
        }
        # Compatibility alias for callers inspecting adapter specs.
        self.specs = self.non_acp_adapters

        self.probe_interval = max(1.0, float(probe_interval))
        self.probe_timeout = max(0.5, float(probe_timeout))
        self.max_retries = max(1, int(max_retries))
        self.retry_backoff = tuple(float(x) for x in retry_backoff) if retry_backoff else (0.5,)
        self.transient_failure_threshold = max(1, int(transient_failure_threshold))
        self.search_dirs = tuple(search_dirs)
        self._env_provider = env_provider
        self._sleep = sleep_fn
        self._now = now_fn
        self._lock = threading.RLock()
        self._stop_event = threading.Event()
        self._thread: threading.Thread | None = None
        loaded = self.state.load_json("discovered_agents.json", {})
        self._records: dict[str, dict] = loaded if isinstance(loaded, dict) else {}

    def _effective_env(self) -> dict[str, str]:
        env = dict(self._env_provider()) if self._env_provider is not None else dict(os.environ)
        # Ensure standard bin dirs are on PATH for child CLI invocations too.
        dirs = _default_search_dirs(env)
        if self.search_dirs:
            dirs = [*self.search_dirs, *dirs]
        seen: set[str] = set()
        merged: list[str] = []
        for d in dirs:
            if d and d not in seen:
                seen.add(d)
                merged.append(d)
        env["PATH"] = os.pathsep.join(merged)
        return env

    def _run_probe_cmd(
        self,
        argv: list[str],
        env: dict[str, str],
        *,
        retries: int | None = None,
    ) -> tuple[bool, int | None, str, str, int, str]:
        """Run a non-ACP probe subprocess with retry + backoff.

        Returns (ok, returncode, stdout, stderr, attempts, failure_kind)
        where failure_kind is '', 'not_logged_in', or 'transient'.
        """
        max_attempts = self.max_retries if retries is None else max(1, int(retries))
        last_rc: int | None = None
        last_out = ""
        last_err = ""
        for attempt in range(1, max_attempts + 1):
            try:
                proc = subprocess.run(
                    argv,
                    stdin=subprocess.DEVNULL,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                    timeout=self.probe_timeout,
                    env=env,
                )
                last_rc = proc.returncode
                last_out = proc.stdout or ""
                last_err = proc.stderr or ""
                combined = f"{last_out}\n{last_err}"
                if proc.returncode == 0:
                    if is_not_logged_in_output(combined):
                        return False, proc.returncode, last_out, last_err, attempt, "not_logged_in"
                    return True, 0, last_out, last_err, attempt, ""
                if is_not_logged_in_output(combined):
                    return False, proc.returncode, last_out, last_err, attempt, "not_logged_in"
            except subprocess.TimeoutExpired as exc:
                last_rc = None
                last_out = (exc.stdout or "") if isinstance(exc.stdout, str) else ""
                last_err = f"probe timeout after {self.probe_timeout}s"
            except OSError as exc:
                last_rc = None
                last_out = ""
                last_err = str(exc)
            if attempt < max_attempts:
                delay_idx = min(attempt - 1, len(self.retry_backoff) - 1)
                delay = self.retry_backoff[delay_idx]
                if delay > 0:
                    self._sleep(delay)
        return False, last_rc, last_out, last_err, max_attempts, "transient"

    def _run_acp_initialize_probe(
        self,
        argv: list[str],
        env: dict[str, str],
        *,
        retries: int | None = None,
    ) -> tuple[bool, dict | None, str, int, str]:
        """Run ACP `initialize` handshake with retry + backoff.

        Returns (ok, init_info, error_text, attempts, failure_kind)
        where failure_kind is '', 'not_logged_in', or 'transient'.
        """
        max_attempts = self.max_retries if retries is None else max(1, int(retries))
        last_err = ""
        for attempt in range(1, max_attempts + 1):
            try:
                info = probe_acp_initialize(argv, env=env, timeout=self.probe_timeout)
                return True, info, "", attempt, ""
            except AcpError as exc:
                combined = f"{exc}\n{exc.stderr}"
                last_err = combined.strip()
                # ACP auth_required (-32000) or explicit login/auth error text
                if exc.code == -32000 or is_not_logged_in_output(combined):
                    return False, None, last_err, attempt, "not_logged_in"
            except TimeoutError:
                last_err = f"ACP initialize timeout after {self.probe_timeout}s"
            except OSError as exc:
                last_err = str(exc)
            if attempt < max_attempts:
                delay_idx = min(attempt - 1, len(self.retry_backoff) - 1)
                delay = self.retry_backoff[delay_idx]
                if delay > 0:
                    self._sleep(delay)
        return False, None, last_err, max_attempts, "transient"

    def _probe_models(
        self,
        agent_id: str,
        binary: str,
        spec: dict,
        prev: dict,
        env: dict[str, str],
    ) -> dict:
        prev_models = list(prev.get("models") or [])
        prev_selected = prev.get("selected_model")
        models_args = spec.get("models_args")
        if models_args:
            ok, _rc, out, err, _attempts, failure_kind = self._run_probe_cmd(
                [binary, *models_args], env
            )
            if failure_kind == "not_logged_in":
                return {
                    "auth_error": (err or out or "not logged in").strip()[:200],
                    "models": prev_models,
                    "selected_model": prev_selected,
                    "model_probe_source": "auth_failed",
                }
            if ok:
                parsed = parse_models_output(out)
                if parsed:
                    selected = _choose_preferred_model(parsed, prev_selected)
                    return {
                        "auth_error": None,
                        "models": parsed,
                        "selected_model": selected,
                        "model_probe_source": "cli_models_list",
                    }

        # Fallback: try candidate models when CLI lacks `models` or `models` failed/returned empty.
        env_candidates = env.get(f"WHEREVERCODE_{agent_id.upper()}_CANDIDATE_MODELS", "")
        if env_candidates.strip():
            candidates = [c.strip() for c in env_candidates.split(",") if c.strip()]
        else:
            candidates = list(spec.get("candidate_models") or [])
        probe_template = spec.get("model_probe_args")
        if candidates and probe_template:
            for candidate in candidates:
                argv = [binary, *(part.replace("{model}", candidate) for part in probe_template)]
                ok, _rc, out, err, _attempts, failure_kind = self._run_probe_cmd(
                    argv, env, retries=1
                )
                combined = f"{out}\n{err}"
                if failure_kind == "not_logged_in":
                    return {
                        "auth_error": (err or out or "not logged in").strip()[:200],
                        "models": prev_models,
                        "selected_model": prev_selected,
                        "model_probe_source": "auth_failed",
                    }
                if ok and not is_model_error_output(combined):
                    return {
                        "auth_error": None,
                        "models": [candidate],
                        "selected_model": candidate,
                        "model_probe_source": "candidate_fallback",
                    }

        return {
            "auth_error": None,
            "models": prev_models,
            "selected_model": prev_selected,
            "model_probe_source": prev.get("model_probe_source", "none"),
        }

    def probe_acp_agent(self, agent_id: str, entry: dict | None = None) -> dict:
        """Probe an ACP Registry agent using JSON-RPC `initialize` over stdio."""
        entry_obj = entry if entry is not None else self.acp_entries.get(agent_id)
        if entry_obj is None:
            raise KeyError(f"unknown ACP registry entry: {agent_id}")
        now = float(self._now())
        now_iso = _utc_iso(now)
        env = self._effective_env()

        with self._lock:
            prev = dict(self._records.get(agent_id) or {})

        display_name = str(entry_obj.get("name") or agent_id)
        registry_version = str(entry_obj.get("version") or "") or None
        search_dirs = tuple([*self.search_dirs, *_default_search_dirs(env)])
        launch_argv, extra_env = resolve_acp_launch_spec(
            entry_obj,
            search_dirs=search_dirs,
            env=env,
            allow_npx=self.allow_npx,
            allow_uvx=self.allow_uvx,
        )
        if not launch_argv:
            record = {
                "agent_id": agent_id,
                "display_name": display_name,
                "kind": "acp",
                "protocol": "acp",
                "capabilities": ["acp", "dev", "code", "agent"],
                "binary": None,
                "launch_argv": [],
                "extra_env": {},
                "installed": False,
                "available": False,
                "version": None,
                "previous_version": prev.get("version"),
                "probe_status": PROBE_STATUS_NOT_INSTALLED,
                "probe_reason": "未在 PATH 及常见安装路径找到 ACP Agent 可执行文件",
                "probed_at": now_iso,
                "probed_at_ts": now,
                "consecutive_transient_failures": 0,
                "models": [],
                "selected_model": None,
                "model_probe_source": "acp",
                "acp": {
                    "registry_id": agent_id,
                    "registry_version": registry_version,
                },
            }
            self._save_record(agent_id, record, prev)
            return record

        run_env = dict(env)
        run_env.update(extra_env)
        ok, info, err_text, attempts, failure_kind = self._run_acp_initialize_probe(
            launch_argv, run_env
        )
        if not ok:
            if failure_kind == "not_logged_in":
                record = {
                    "agent_id": agent_id,
                    "display_name": display_name,
                    "kind": "acp",
                    "protocol": "acp",
                    "capabilities": list(prev.get("capabilities") or ["acp", "dev", "code", "agent"]),
                    "binary": launch_argv[0],
                    "launch_argv": launch_argv,
                    "extra_env": extra_env,
                    "installed": True,
                    "available": False,
                    "version": prev.get("version"),
                    "previous_version": prev.get("previous_version"),
                    "probe_status": PROBE_STATUS_NOT_LOGGED_IN,
                    "probe_reason": (err_text or "ACP Agent 尚未登录或凭证已失效")[:200],
                    "probed_at": now_iso,
                    "probed_at_ts": now,
                    "probe_attempts": attempts,
                    "consecutive_transient_failures": 0,
                    "models": list(prev.get("models") or []),
                    "selected_model": prev.get("selected_model"),
                    "model_probe_source": "acp",
                    "acp": dict(prev.get("acp") or {"registry_id": agent_id, "registry_version": registry_version}),
                }
                self._save_record(agent_id, record, prev)
                return record

            fails = int(prev.get("consecutive_transient_failures", 0)) + 1
            was_healthy = bool(prev.get("available")) and prev.get("probe_status") in (
                PROBE_STATUS_AVAILABLE,
                PROBE_STATUS_VERSION_CHANGED,
                PROBE_STATUS_TRANSIENT_FAILURE,
            )
            keep_available = was_healthy and fails < self.transient_failure_threshold
            record = {
                "agent_id": agent_id,
                "display_name": display_name,
                "kind": "acp",
                "protocol": "acp",
                "capabilities": list(prev.get("capabilities") or ["acp", "dev", "code", "agent"]),
                "binary": launch_argv[0],
                "launch_argv": launch_argv,
                "extra_env": extra_env,
                "installed": True,
                "available": keep_available,
                "version": prev.get("version"),
                "previous_version": prev.get("previous_version"),
                "probe_status": PROBE_STATUS_TRANSIENT_FAILURE,
                "probe_reason": (
                    f"ACP initialize 暂时失败（重试 {attempts} 次，连续失败 {fails}/{self.transient_failure_threshold}）："
                    f"{(err_text or 'handshake failed')[:160]}"
                ),
                "probed_at": now_iso,
                "probed_at_ts": now,
                "probe_attempts": attempts,
                "consecutive_transient_failures": fails,
                "models": list(prev.get("models") or []),
                "selected_model": prev.get("selected_model"),
                "model_probe_source": "acp",
                "acp": dict(prev.get("acp") or {"registry_id": agent_id, "registry_version": registry_version}),
            }
            self._save_record(agent_id, record, prev)
            return record

        assert info is not None
        agent_info = info.get("agentInfo") or {}
        agent_caps = info.get("agentCapabilities") or {}
        version = str(agent_info.get("version") or registry_version or "") or None
        resolved_name = str(agent_info.get("name") or display_name)
        prev_version = prev.get("version")
        version_changed = bool(prev_version and version and prev_version != version)
        status = PROBE_STATUS_VERSION_CHANGED if version_changed else PROBE_STATUS_AVAILABLE
        reason = (
            f"ACP 版本变化：{prev_version} -> {version}（已通过 initialize 刷新能力）"
            if version_changed
            else f"ACP initialize 握手成功（protocolVersion={info.get('protocolVersion')}）"
        )
        record = {
            "agent_id": agent_id,
            "display_name": resolved_name,
            "kind": "acp",
            "protocol": "acp",
            "capabilities": _capabilities_from_acp(agent_caps),
            "binary": launch_argv[0],
            "launch_argv": launch_argv,
            "extra_env": extra_env,
            "installed": True,
            "available": True,
            "version": version,
            "previous_version": prev_version if version_changed else None,
            "probe_status": status,
            "probe_reason": reason,
            "probed_at": now_iso,
            "probed_at_ts": now,
            "probe_attempts": attempts,
            "consecutive_transient_failures": 0,
            "models": list(prev.get("models") or []),
            "selected_model": prev.get("selected_model"),
            "model_probe_source": "acp",
            "acp": {
                "registry_id": agent_id,
                "registry_version": registry_version,
                "protocolVersion": info.get("protocolVersion"),
                "agentInfo": agent_info,
                "agentCapabilities": agent_caps,
                "authMethods": info.get("authMethods") or [],
            },
        }
        self._save_record(agent_id, record, prev)
        return record

    def probe_adapter_agent(self, agent_id: str, spec: dict | None = None) -> dict:
        """Probe a non-ACP fallback adapter agent into the unified status model."""
        raw_spec = spec if spec is not None else self.non_acp_adapters.get(agent_id)
        if raw_spec is None:
            raise KeyError(f"unknown non-ACP adapter: {agent_id}")
        spec_obj = _normalize_adapter_config(agent_id, raw_spec)
        now = float(self._now())
        now_iso = _utc_iso(now)
        env = self._effective_env()

        with self._lock:
            prev = dict(self._records.get(agent_id) or {})

        binary = resolve_cli_binary(
            spec_obj.get("binary_names", [agent_id]),
            extra_paths=spec_obj.get("extra_paths", ()),
            search_dirs=self.search_dirs,
            env=env,
        )
        if not binary:
            first_cmd = spec_obj.get("command", [""])[0] if spec_obj.get("command") else ""
            if first_cmd and os.path.isabs(first_cmd) and _is_executable_file(first_cmd):
                binary = first_cmd
        if not binary:
            record = {
                "agent_id": agent_id,
                "display_name": spec_obj.get("display_name", agent_id),
                "kind": spec_obj.get("kind", "cli"),
                "protocol": "adapter",
                "capabilities": list(spec_obj.get("capabilities", ["dev"])),
                "binary": None,
                "launch_argv": [],
                "extra_env": dict(spec_obj.get("env") or {}),
                "installed": False,
                "available": False,
                "version": None,
                "previous_version": prev.get("version"),
                "probe_status": PROBE_STATUS_NOT_INSTALLED,
                "probe_reason": "未在 PATH 及常见安装路径找到可执行文件",
                "probed_at": now_iso,
                "probed_at_ts": now,
                "consecutive_transient_failures": 0,
                "models": [],
                "selected_model": None,
                "model_probe_source": "none",
            }
            self._save_record(agent_id, record, prev)
            return record

        run_env = dict(env)
        run_env.update(spec_obj.get("env") or {})
        version_args = list(spec_obj.get("version_args", ["--version"]))
        ok, _rc, out, err, attempts, failure_kind = self._run_probe_cmd(
            [binary, *version_args], run_env
        )
        if not ok:
            if failure_kind == "not_logged_in":
                record = {
                    "agent_id": agent_id,
                    "display_name": spec_obj.get("display_name", agent_id),
                    "kind": spec_obj.get("kind", "cli"),
                    "protocol": "adapter",
                    "capabilities": list(spec_obj.get("capabilities", ["dev"])),
                    "binary": binary,
                    "launch_argv": self._build_adapter_command(spec_obj, binary, prev.get("selected_model")),
                    "extra_env": dict(spec_obj.get("env") or {}),
                    "installed": True,
                    "available": False,
                    "version": prev.get("version"),
                    "previous_version": prev.get("previous_version"),
                    "probe_status": PROBE_STATUS_NOT_LOGGED_IN,
                    "probe_reason": (err or out or "CLI 尚未登录或凭证已失效").strip()[:200],
                    "probed_at": now_iso,
                    "probed_at_ts": now,
                    "probe_attempts": attempts,
                    "consecutive_transient_failures": 0,
                    "models": list(prev.get("models") or []),
                    "selected_model": prev.get("selected_model"),
                    "model_probe_source": prev.get("model_probe_source", "none"),
                }
                self._save_record(agent_id, record, prev)
                return record

            fails = int(prev.get("consecutive_transient_failures", 0)) + 1
            was_healthy = bool(prev.get("available")) and prev.get("probe_status") in (
                PROBE_STATUS_AVAILABLE,
                PROBE_STATUS_VERSION_CHANGED,
                PROBE_STATUS_TRANSIENT_FAILURE,
            )
            keep_available = was_healthy and fails < self.transient_failure_threshold
            record = {
                "agent_id": agent_id,
                "display_name": spec_obj.get("display_name", agent_id),
                "kind": spec_obj.get("kind", "cli"),
                "protocol": "adapter",
                "capabilities": list(spec_obj.get("capabilities", ["dev"])),
                "binary": binary,
                "launch_argv": self._build_adapter_command(spec_obj, binary, prev.get("selected_model")),
                "extra_env": dict(spec_obj.get("env") or {}),
                "installed": True,
                "available": keep_available,
                "version": prev.get("version"),
                "previous_version": prev.get("previous_version"),
                "probe_status": PROBE_STATUS_TRANSIENT_FAILURE,
                "probe_reason": (
                    f"暂时探测失败（重试 {attempts} 次，连续失败 {fails}/{self.transient_failure_threshold}）："
                    f"{(err or out or 'exit non-zero').strip()[:160]}"
                ),
                "probed_at": now_iso,
                "probed_at_ts": now,
                "probe_attempts": attempts,
                "consecutive_transient_failures": fails,
                "models": list(prev.get("models") or []),
                "selected_model": prev.get("selected_model"),
                "model_probe_source": prev.get("model_probe_source", "none"),
            }
            self._save_record(agent_id, record, prev)
            return record

        version = parse_version_output(out, err)
        prev_version = prev.get("version")
        version_changed = bool(prev_version and version and prev_version != version)

        model_info = {
            "auth_error": None,
            "models": list(prev.get("models") or []),
            "selected_model": prev.get("selected_model"),
            "model_probe_source": prev.get("model_probe_source", "none"),
        }
        if spec_obj.get("models_args") or spec_obj.get("candidate_models"):
            model_info = self._probe_models(agent_id, binary, spec_obj, prev, run_env)

        if model_info.get("auth_error"):
            record = {
                "agent_id": agent_id,
                "display_name": spec_obj.get("display_name", agent_id),
                "kind": spec_obj.get("kind", "cli"),
                "protocol": "adapter",
                "capabilities": list(spec_obj.get("capabilities", ["dev"])),
                "binary": binary,
                "launch_argv": self._build_adapter_command(spec_obj, binary, model_info.get("selected_model")),
                "extra_env": dict(spec_obj.get("env") or {}),
                "installed": True,
                "available": False,
                "version": version,
                "previous_version": prev_version if version_changed else prev.get("previous_version"),
                "probe_status": PROBE_STATUS_NOT_LOGGED_IN,
                "probe_reason": str(model_info["auth_error"])[:200],
                "probed_at": now_iso,
                "probed_at_ts": now,
                "probe_attempts": attempts,
                "consecutive_transient_failures": 0,
                "models": list(model_info.get("models") or []),
                "selected_model": model_info.get("selected_model"),
                "model_probe_source": model_info.get("model_probe_source", "none"),
            }
            self._save_record(agent_id, record, prev)
            return record

        status = PROBE_STATUS_VERSION_CHANGED if version_changed else PROBE_STATUS_AVAILABLE
        reason = (
            f"版本变化：{prev_version} -> {version}（已自动刷新可用性与模型目录）"
            if version_changed
            else "适配层探测正常"
        )
        record = {
            "agent_id": agent_id,
            "display_name": spec_obj.get("display_name", agent_id),
            "kind": spec_obj.get("kind", "cli"),
            "protocol": "adapter",
            "capabilities": list(spec_obj.get("capabilities", ["dev"])),
            "binary": binary,
            "launch_argv": self._build_adapter_command(spec_obj, binary, model_info.get("selected_model")),
            "extra_env": dict(spec_obj.get("env") or {}),
            "installed": True,
            "available": True,
            "version": version,
            "previous_version": prev_version if version_changed else None,
            "probe_status": status,
            "probe_reason": reason,
            "probed_at": now_iso,
            "probed_at_ts": now,
            "probe_attempts": attempts,
            "consecutive_transient_failures": 0,
            "models": list(model_info.get("models") or []),
            "selected_model": model_info.get("selected_model"),
            "model_probe_source": model_info.get("model_probe_source", "none"),
        }
        self._save_record(agent_id, record, prev)
        return record

    def probe_agent(self, agent_id: str, spec: dict | None = None) -> dict:
        if spec is None and agent_id in self.acp_entries:
            return self.probe_acp_agent(agent_id)
        return self.probe_adapter_agent(agent_id, spec)

    def reprobe_models_for(self, agent_id: str) -> str | None:
        """Re-probe available models for an installed non-ACP adapter agent."""
        spec_obj = self.non_acp_adapters.get(agent_id)
        if spec_obj is None:
            return None
        with self._lock:
            prev = dict(self._records.get(agent_id) or {})
        binary = prev.get("binary") or resolve_cli_binary(
            spec_obj.get("binary_names", [agent_id]),
            extra_paths=spec_obj.get("extra_paths", ()),
            search_dirs=self.search_dirs,
            env=self._effective_env(),
        )
        if not binary:
            return None
        prev_for_reprobe = dict(prev)
        prev_for_reprobe["selected_model"] = None
        info = self._probe_models(agent_id, binary, spec_obj, prev_for_reprobe, self._effective_env())
        if info.get("auth_error"):
            return None
        selected = info.get("selected_model")
        if selected:
            now = float(self._now())
            updated = dict(prev)
            updated.update({
                "models": list(info.get("models") or []),
                "selected_model": selected,
                "launch_argv": self._build_adapter_command(spec_obj, binary, selected),
                "model_probe_source": info.get("model_probe_source", "none"),
                "probed_at": _utc_iso(now),
                "probed_at_ts": now,
            })
            self._save_record(agent_id, updated, prev)
        return selected

    def _save_record(self, agent_id: str, record: dict, prev: dict) -> None:
        with self._lock:
            self._records[agent_id] = record
            self.state.save_json("discovered_agents.json", self._records)
        if (
            prev.get("probe_status") != record.get("probe_status")
            or prev.get("version") != record.get("version")
            or prev.get("selected_model") != record.get("selected_model")
        ):
            self.state.audit({
                "event": "agent_probe",
                "agent_id": agent_id,
                "protocol": record.get("protocol", "adapter"),
                "probe_status": record.get("probe_status"),
                "available": record.get("available"),
                "version": record.get("version"),
                "selected_model": record.get("selected_model"),
            })

    def probe_all(self) -> dict[str, dict]:
        results: dict[str, dict] = {}
        for agent_id, entry in list(self.acp_entries.items()):
            results[agent_id] = self.probe_acp_agent(agent_id, entry)
        for agent_id, spec in list(self.non_acp_adapters.items()):
            if agent_id in results:
                continue
            results[agent_id] = self.probe_adapter_agent(agent_id, spec)
        return results

    def snapshot(self) -> dict[str, dict]:
        with self._lock:
            return {k: dict(v) for k, v in self._records.items()}

    @staticmethod
    def _build_adapter_command(spec: dict, binary: str, selected_model: str | None = None) -> list[str]:
        template = list(spec.get("command") or ["{binary}", "{prompt}"])
        if template and template[0] != "{binary}":
            cmd = [binary, *template[1:]]
        else:
            cmd = [part.replace("{binary}", binary) for part in template]
        model_flag = spec.get("model_flag")
        if model_flag and selected_model and model_flag not in cmd:
            cmd = [cmd[0], model_flag, selected_model, *cmd[1:]]
        return cmd

    def build_command(self, agent_id: str, record: dict) -> list[str]:
        if record.get("protocol") == "acp":
            return list(record.get("launch_argv") or [])
        spec = self.non_acp_adapters.get(agent_id, {})
        binary = record.get("binary")
        if not binary:
            return []
        return self._build_adapter_command(spec, binary, record.get("selected_model"))

    def start(self, *, sync_initial: bool = False) -> None:
        if sync_initial:
            self.probe_all()
        with self._lock:
            if self._thread is not None and self._thread.is_alive():
                return
            self._stop_event.clear()
            self._thread = threading.Thread(
                target=self._loop,
                args=(not sync_initial,),
                name="hand-agent-discovery",
                daemon=True,
            )
            self._thread.start()

    def stop(self) -> None:
        self._stop_event.set()
        thread = self._thread
        if thread is not None and thread.is_alive():
            thread.join(timeout=2.0)
        self._thread = None

    def _loop(self, probe_immediately: bool = False) -> None:
        if probe_immediately and not self._stop_event.is_set():
            try:
                self.probe_all()
            except Exception as exc:
                self.state.audit({"event": "agent_probe_error", "error": str(exc)[:200]})
        while not self._stop_event.wait(self.probe_interval):
            try:
                self.probe_all()
            except Exception as exc:
                self.state.audit({"event": "agent_probe_error", "error": str(exc)[:200]})


def probe_hand_health(host: str = "127.0.0.1", port: int = DEFAULT_PORT, timeout: float = 5.0) -> dict:
    """Application-level liveness check against a running HandServer."""
    with socket.create_connection((host, port), timeout=timeout) as conn:
        conn.settimeout(timeout)
        req = json.dumps({"type": "wherevercode_health", "version": VERSION}).encode("utf-8")
        write_frame(conn, req)
        raw = read_frame(conn, timeout=timeout)
        reply = json.loads(raw.decode("utf-8"))
        if reply.get("type") != "wherevercode_health_ok" or reply.get("version") != VERSION:
            raise ValueError(f"unexpected health reply: {reply!r}")
        return reply


def detect_lan_ip(peer_host: str | None = None) -> str:
    """Detect best-effort local LAN IPv4 address reachable by peer_host (or default route)."""
    targets = []
    if peer_host and peer_host not in ("0.0.0.0", ""):
        if peer_host in ("127.0.0.1", "localhost", "::1"):
            return "127.0.0.1"
        targets.append((peer_host, 9))
    targets.extend([("192.0.2.1", 80), ("10.255.255.255", 1), ("8.8.8.8", 80)])
    for target in targets:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            sock.connect(target)
            ip = sock.getsockname()[0]
            if ip and not ip.startswith("127.") and ip != "0.0.0.0":
                return ip
        except OSError:
            continue
        finally:
            sock.close()
    try:
        ip = socket.gethostbyname(socket.gethostname())
        if ip and not ip.startswith("127.") and ip != "0.0.0.0":
            return ip
    except OSError:
        pass
    return "127.0.0.1"


def build_hand_pairing_link(
    host: str,
    port: int,
    fingerprint: str,
    code: str,
    display_name: str = "",
    device_id: str = "",
    public_host: str = "",
) -> str:
    """Build zero-friction Hand pairing deep link (no long-lived secret/token)."""
    clean_host = (host or "").strip()
    if not clean_host:
        raise ValueError("host is required")
    if not (1 <= int(port) <= 65535):
        raise ValueError("port must be in 1..65535")
    clean_fp = (fingerprint or "").strip().lower()
    if not re.fullmatch(r"[0-9a-f]{64}", clean_fp):
        raise ValueError("fingerprint must be 64-char hex SHA-256")
    clean_code = (code or "").strip()
    if not re.fullmatch(r"[0-9]{6}", clean_code):
        raise ValueError("code must be 6 digits")
    params: list[tuple[str, str]] = [
        ("h", clean_host),
        ("p", str(int(port))),
        ("fp", clean_fp),
        ("c", clean_code),
    ]
    if display_name and display_name.strip():
        params.append(("n", display_name.strip()))
    if device_id and device_id.strip():
        params.append(("d", device_id.strip()))
    clean_pub = (public_host or "").strip()
    if clean_pub and clean_pub != clean_host:
        params.append(("ph", clean_pub))
    return "wherevercode://pair-hand?" + urllib.parse.urlencode(params, quote_via=urllib.parse.quote)


# --------------------------------------------------------------------------
# 纯 Python 零依赖 QR Code 编码器（ISO/IEC 18004, Byte mode, EC Level L, v1-v14）
# --------------------------------------------------------------------------

# (version): (total_codewords, ec_cw_per_block, blocks_g1, data_cw_g1, blocks_g2, data_cw_g2)
_QR_EC_L_TABLE: dict[int, tuple[int, int, int, int, int, int]] = {
    1:  (26,   7, 1,  19, 0,  0),
    2:  (44,  10, 1,  34, 0,  0),
    3:  (70,  15, 1,  55, 0,  0),
    4:  (100, 20, 1,  80, 0,  0),
    5:  (134, 26, 1, 108, 0,  0),
    6:  (172, 18, 2,  68, 0,  0),
    7:  (196, 20, 2,  78, 0,  0),
    8:  (242, 24, 2,  97, 0,  0),
    9:  (292, 30, 2, 116, 0,  0),
    10: (346, 18, 2,  68, 2, 69),
    11: (404, 20, 4,  81, 0,  0),
    12: (466, 24, 2,  92, 2, 93),
    13: (532, 26, 4, 107, 0,  0),
    14: (581, 30, 3, 115, 1, 116),
}

_QR_ALIGNMENT_CENTERS: dict[int, tuple[int, ...]] = {
    1: (),
    2: (6, 18),
    3: (6, 22),
    4: (6, 26),
    5: (6, 30),
    6: (6, 34),
    7: (6, 22, 38),
    8: (6, 24, 42),
    9: (6, 26, 46),
    10: (6, 28, 50),
    11: (6, 30, 54),
    12: (6, 32, 58),
    13: (6, 34, 62),
    14: (6, 26, 46, 66),
}


def _qr_gf_mul(a: int, b: int) -> int:
    res = 0
    while b:
        if b & 1:
            res ^= a
        a <<= 1
        if a & 0x100:
            a ^= 0x11D
        b >>= 1
    return res


def _qr_rs_generator(degree: int) -> list[int]:
    poly = [1]
    root = 1
    for _ in range(degree):
        nxt = [0] * (len(poly) + 1)
        for i, coef in enumerate(poly):
            nxt[i] ^= coef
            nxt[i + 1] ^= _qr_gf_mul(coef, root)
        poly = nxt
        root = _qr_gf_mul(root, 2)
    return poly


def _qr_rs_encode(data: list[int], ec_len: int) -> list[int]:
    gen = _qr_rs_generator(ec_len)
    rem = list(data) + [0] * ec_len
    for i in range(len(data)):
        factor = rem[i]
        if factor:
            for j in range(1, len(gen)):
                rem[i + j] ^= _qr_gf_mul(gen[j], factor)
    return rem[len(data):]


def _qr_bch_format(ec_bits: int, mask: int) -> int:
    data = (ec_bits << 3) | mask
    rem = data << 10
    for i in range(4, -1, -1):
        if rem & (1 << (i + 10)):
            rem ^= 0x537 << i
    return ((data << 10) | rem) ^ 0x5412


def _qr_bch_version(version: int) -> int:
    rem = version << 12
    for i in range(5, -1, -1):
        if rem & (1 << (i + 12)):
            rem ^= 0x1F25 << i
    return (version << 12) | rem


def encode_qr_matrix(text: str) -> list[list[bool]]:
    """Encode UTF-8 text into a standard QR Code boolean matrix (True = dark)."""
    payload = text.encode("utf-8")
    version = None
    for v in range(1, 15):
        _, _, b1, d1, b2, d2 = _QR_EC_L_TABLE[v]
        data_cap_bits = (b1 * d1 + b2 * d2) * 8
        count_bits = 8 if v < 10 else 16
        if 4 + count_bits + len(payload) * 8 <= data_cap_bits:
            version = v
            break
    if version is None:
        raise ValueError("QR payload too long (exceeds version 14 EC-L capacity)")

    _, ec_len, b1, d1, b2, d2 = _QR_EC_L_TABLE[version]
    total_data_cw = b1 * d1 + b2 * d2
    count_bits = 8 if version < 10 else 16

    bits: list[int] = []

    def _push_bits(val: int, length: int) -> None:
        for shift in range(length - 1, -1, -1):
            bits.append((val >> shift) & 1)

    _push_bits(0b0100, 4)  # Byte mode
    _push_bits(len(payload), count_bits)
    for byte in payload:
        _push_bits(byte, 8)
    cap_bits = total_data_cw * 8
    term = min(4, cap_bits - len(bits))
    _push_bits(0, term)
    while len(bits) % 8 != 0:
        bits.append(0)
    data_cw = [
        sum(bits[i + k] << (7 - k) for k in range(8))
        for i in range(0, len(bits), 8)
    ]
    pad_idx = 0
    while len(data_cw) < total_data_cw:
        data_cw.append(0xEC if pad_idx % 2 == 0 else 0x11)
        pad_idx += 1

    blocks_data: list[list[int]] = []
    blocks_ec: list[list[int]] = []
    pos = 0
    for count, size in ((b1, d1), (b2, d2)):
        for _ in range(count):
            blk = data_cw[pos:pos + size]
            pos += size
            blocks_data.append(blk)
            blocks_ec.append(_qr_rs_encode(blk, ec_len))

    interleaved: list[int] = []
    max_data_len = max(len(b) for b in blocks_data)
    for i in range(max_data_len):
        for blk in blocks_data:
            if i < len(blk):
                interleaved.append(blk[i])
    for i in range(ec_len):
        for ec in blocks_ec:
            interleaved.append(ec[i])

    size = 17 + 4 * version
    modules: list[list[bool]] = [[False] * size for _ in range(size)]
    is_func: list[list[bool]] = [[False] * size for _ in range(size)]

    def _set_func(r: int, c: int, val: bool) -> None:
        modules[r][c] = val
        is_func[r][c] = True

    def _draw_finder(top: int, left: int) -> None:
        for dr in range(-1, 8):
            for dc in range(-1, 8):
                r, c = top + dr, left + dc
                if 0 <= r < size and 0 <= c < size:
                    in_outer = 0 <= dr <= 6 and 0 <= dc <= 6
                    on_border = dr in (0, 6) or dc in (0, 6)
                    in_center = 2 <= dr <= 4 and 2 <= dc <= 4
                    _set_func(r, c, in_outer and (on_border or in_center))

    _draw_finder(0, 0)
    _draw_finder(0, size - 7)
    _draw_finder(size - 7, 0)

    for i in range(8, size - 8):
        _set_func(6, i, i % 2 == 0)
        _set_func(i, 6, i % 2 == 0)

    centers = _QR_ALIGNMENT_CENTERS[version]
    for r0 in centers:
        for c0 in centers:
            if is_func[r0][c0]:
                continue
            for dr in range(-2, 3):
                for dc in range(-2, 3):
                    _set_func(r0 + dr, c0 + dc, max(abs(dr), abs(dc)) != 1)

    # Reserve format info & dark module
    for i in range(9):
        if i != 6:
            _set_func(8, i, False)
            _set_func(i, 8, False)
    for i in range(8):
        _set_func(8, size - 1 - i, False)
        _set_func(size - 1 - i, 8, False)
    _set_func(size - 8, 8, True)

    if version >= 7:
        vbits = _qr_bch_version(version)
        for i in range(18):
            bit = bool((vbits >> i) & 1)
            a, b = size - 11 + (i % 3), i // 3
            _set_func(a, b, bit)
            _set_func(b, a, bit)

    # Place data bits in zigzag
    bit_stream: list[bool] = []
    for cw in interleaved:
        for shift in range(7, -1, -1):
            bit_stream.append(bool((cw >> shift) & 1))

    bit_idx = 0
    upward = True
    col = size - 1
    while col > 0:
        if col == 6:
            col -= 1
        rows = range(size - 1, -1, -1) if upward else range(size)
        for r in rows:
            for dc in (0, -1):
                c = col + dc
                if not is_func[r][c]:
                    modules[r][c] = bit_stream[bit_idx] if bit_idx < len(bit_stream) else False
                    bit_idx += 1
        upward = not upward
        col -= 2

    def _mask_cond(mask_id: int, r: int, c: int) -> bool:
        if mask_id == 0:
            return (r + c) % 2 == 0
        if mask_id == 1:
            return r % 2 == 0
        if mask_id == 2:
            return c % 3 == 0
        if mask_id == 3:
            return (r + c) % 3 == 0
        if mask_id == 4:
            return (r // 2 + c // 3) % 2 == 0
        if mask_id == 5:
            return ((r * c) % 2 + (r * c) % 3) == 0
        if mask_id == 6:
            return (((r * c) % 2 + (r * c) % 3) % 2) == 0
        return (((r + c) % 2 + (r * c) % 3) % 2) == 0

    def _apply_format(mat: list[list[bool]], mask_id: int) -> None:
        # EC Level L => format indicator 0b01
        fmt = _qr_bch_format(0b01, mask_id)
        for i in range(6):
            mat[8][i] = bool((fmt >> i) & 1)
        mat[8][7] = bool((fmt >> 6) & 1)
        mat[8][8] = bool((fmt >> 7) & 1)
        mat[7][8] = bool((fmt >> 8) & 1)
        for i in range(9, 15):
            mat[14 - i][8] = bool((fmt >> i) & 1)
        for i in range(8):
            mat[size - 1 - i][8] = bool((fmt >> i) & 1)
        for i in range(8, 15):
            mat[8][size - 15 + i] = bool((fmt >> i) & 1)
        mat[size - 8][8] = True

    def _penalty(mat: list[list[bool]]) -> int:
        score = 0
        for r in range(size):
            run = 1
            for c in range(1, size):
                if mat[r][c] == mat[r][c - 1]:
                    run += 1
                    if run == 5:
                        score += 3
                    elif run > 5:
                        score += 1
                else:
                    run = 1
        for c in range(size):
            run = 1
            for r in range(1, size):
                if mat[r][c] == mat[r - 1][c]:
                    run += 1
                    if run == 5:
                        score += 3
                    elif run > 5:
                        score += 1
                else:
                    run = 1
        for r in range(size - 1):
            for c in range(size - 1):
                v = mat[r][c]
                if v == mat[r][c + 1] == mat[r + 1][c] == mat[r + 1][c + 1]:
                    score += 3
        dark = sum(1 for row in mat for cell in row if cell)
        score += abs(dark * 20 - size * size * 10) // (size * size) * 10
        return score

    best_mat = None
    best_score = None
    for mask_id in range(8):
        cand = [
            [
                (not modules[r][c]) if (not is_func[r][c] and _mask_cond(mask_id, r, c)) else modules[r][c]
                for c in range(size)
            ]
            for r in range(size)
        ]
        _apply_format(cand, mask_id)
        sc = _penalty(cand)
        if best_score is None or sc < best_score:
            best_score = sc
            best_mat = cand
    assert best_mat is not None
    return best_mat


def render_qr_terminal(text: str, quiet_zone: int = 2) -> str:
    """Render QR code using compact Unicode half-blocks (dark-on-light for dark terminals)."""
    matrix = encode_qr_matrix(text)
    size = len(matrix)
    padded_w = size + quiet_zone * 2
    # Pad with white (False) quiet zone so mobile cameras scan reliably on any terminal theme
    grid: list[list[bool]] = [[False] * padded_w for _ in range(quiet_zone)]
    for row in matrix:
        grid.append([False] * quiet_zone + list(row) + [False] * quiet_zone)
    for _ in range(quiet_zone):
        grid.append([False] * padded_w)
    if len(grid) % 2 == 1:
        grid.append([False] * padded_w)

    lines: list[str] = []
    # Invert visually (white = full block █, black = space) so standard dark terminals show crisp black modules on bright white background
    for r in range(0, len(grid), 2):
        top = grid[r]
        bot = grid[r + 1]
        chars = []
        for c in range(padded_w):
            t_white = not top[c]
            b_white = not bot[c]
            if t_white and b_white:
                chars.append("\u2588")  # █
            elif t_white and not b_white:
                chars.append("\u2580")  # ▀
            elif not t_white and b_white:
                chars.append("\u2584")  # ▄
            else:
                chars.append(" ")
        lines.append("".join(chars))
    return "\n".join(lines)


# --------------------------------------------------------------------------
# Hand 局域网发现（UDP 广播响应，零依赖）
# --------------------------------------------------------------------------

def is_hand_discovery_probe(data) -> bool:
    if not isinstance(data, (bytes, bytearray)):
        return False
    return bytes(data).strip() == HAND_DISCOVERY_PROBE


def build_hand_discovery_announcement(
    device_id: str,
    display_name: str,
    host: str,
    port: int,
    fingerprint: str,
    capabilities: list[str] | tuple[str, ...] = ("hand",),
) -> dict:
    return {
        "type": "wherevercode-hand",
        "version": 1,
        "device_id": device_id,
        "display_name": display_name,
        "host": host,
        "port": int(port),
        "fingerprint": fingerprint.lower(),
        "capabilities": list(capabilities),
    }


class HandDiscoveryResponder:
    """UDP LAN discovery responder for HandServer (default UDP 48766)."""

    def __init__(
        self,
        *,
        device_id: str,
        display_name: str,
        hand_port: int,
        fingerprint: str,
        host: str = "0.0.0.0",
        port: int = HAND_DISCOVERY_PORT,
        advertise_host: str = "",
        capabilities: tuple[str, ...] = ("hand",),
    ):
        self.device_id = device_id
        self.display_name = display_name
        self.hand_port = int(hand_port)
        self.fingerprint = fingerprint.lower()
        self.host = host
        self.port = int(port)
        self.advertise_host = (advertise_host or "").strip()
        self.capabilities = capabilities
        self._sock: socket.socket | None = None
        self._thread: threading.Thread | None = None
        self._stop = threading.Event()

    def announcement_for(self, peer_addr: tuple[str, int]) -> dict:
        peer_ip = peer_addr[0] if peer_addr else ""
        if self.advertise_host and self.advertise_host != "0.0.0.0":
            ann_host = self.advertise_host
        elif self.host and self.host != "0.0.0.0":
            ann_host = self.host
        else:
            ann_host = detect_lan_ip(peer_ip)
        return build_hand_discovery_announcement(
            device_id=self.device_id,
            display_name=self.display_name,
            host=ann_host,
            port=self.hand_port,
            fingerprint=self.fingerprint,
            capabilities=self.capabilities,
        )

    def start(self) -> None:
        if self._thread is not None and self._thread.is_alive():
            return
        self._stop.clear()
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        if hasattr(socket, "SO_REUSEPORT"):
            try:
                sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEPORT, 1)
            except OSError:
                pass
        sock.bind((self.host, self.port))
        sock.settimeout(0.5)
        self.port = sock.getsockname()[1]
        self._sock = sock
        self._thread = threading.Thread(
            target=self._loop,
            name="hand-lan-discovery",
            daemon=True,
        )
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        sock = self._sock
        self._sock = None
        if sock is not None:
            try:
                sock.close()
            except OSError:
                pass
        thread = self._thread
        self._thread = None
        if thread is not None and thread.is_alive():
            thread.join(timeout=2.0)

    def _loop(self) -> None:
        while not self._stop.is_set():
            sock = self._sock
            if sock is None:
                break
            try:
                data, peer_addr = sock.recvfrom(4096)
            except socket.timeout:
                continue
            except OSError:
                break
            if not is_hand_discovery_probe(data):
                continue
            try:
                ann = self.announcement_for(peer_addr)
                payload = json.dumps(ann, ensure_ascii=False).encode("utf-8")
                sock.sendto(payload, peer_addr)
            except OSError:
                continue


class HandServer:
    def __init__(
        self,
        state_dir: str,
        device_id: str,
        display_name: str,
        port: int = DEFAULT_PORT,
        turn_reporter: HandTurnReporter | None = None,
        *,
        auto_discover: bool = False,
        acp_registry: dict | list | None = None,
        acp_registry_path: str | None = None,
        non_acp_adapters: dict[str, dict] | None = None,
        discovery_specs: dict[str, dict] | None = None,
        probe_interval: float = DEFAULT_PROBE_INTERVAL_SECONDS,
        probe_timeout: float = DEFAULT_PROBE_TIMEOUT_SECONDS,
        search_dirs: tuple[str, ...] = (),
        discovery_manager: AgentDiscoveryManager | None = None,
    ):
        self.state = StateStore(state_dir)
        self.device_id = device_id
        self.display_name = display_name
        self.port = port
        self.started_at = time.time()
        self.private_key, self.public_key = self._load_or_create_key()
        self.processes: dict[str, subprocess.Popen] = {}  # task_id → 进程
        self.process_lock = threading.RLock()
        self.starting_tasks: set[str] = set()
        self.task_meta: dict[str, dict] = {}  # task_id → {goal_version, epoch}
        self.revoked_jtis: set[str] = set()
        self.revoked_tasks: set[str] = set(self.state.load_json("stopped_tasks.json", []))
        # task_id -> attempt id of the process currently registered for it.
        self.process_attempts: dict[str, str] = {}
        # pids killed because their attempt was superseded (not a user stop).
        self.superseded_pids: set[int] = set()
        self._pair_lock = threading.RLock()
        self._pair_failures: dict[str, list[float]] = {}
        self._pair_lockouts: dict[str, float] = {}
        self.turn_reporter: HandTurnReporter | None = turn_reporter
        self.discovery: AgentDiscoveryManager = (
            discovery_manager
            if discovery_manager is not None
            else AgentDiscoveryManager(
                self.state,
                acp_registry=acp_registry,
                acp_registry_path=acp_registry_path,
                non_acp_adapters=non_acp_adapters,
                specs=discovery_specs,
                probe_interval=probe_interval,
                probe_timeout=probe_timeout,
                search_dirs=search_dirs,
            )
        )
        if auto_discover:
            self.discovery.probe_all()

    # -- 密钥与状态 -------------------------------------------------------

    def _load_or_create_key(self) -> tuple[bytes, bytes]:
        key_path = os.path.join(self.state.dir, "server_key.json")
        try:
            with open(key_path, "r", encoding="utf-8") as f:
                data = json.load(f)
            private = b64d(data["private_key_b64"])
            public = b64d(data["public_key_b64"])
            if len(private) == 32 and len(public) == 32:
                return private, public
        except (FileNotFoundError, KeyError, ValueError, json.JSONDecodeError):
            pass
        private_obj = X25519PrivateKey.generate()
        private = private_obj.private_bytes_raw()
        public = private_obj.public_key().public_bytes_raw()
        tmp = key_path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(
                {"private_key_b64": b64e(private), "public_key_b64": b64e(public)},
                f,
            )
        os.chmod(tmp, 0o600)
        os.replace(tmp, key_path)
        return private, public

    def fingerprint(self) -> str:
        return hashlib.sha256(self.public_key).hexdigest()

    def provider_probes(self) -> list[dict]:
        """Return full probe records for all known CLI providers (including not_installed)."""
        snap = self.discovery.snapshot()
        return [snap[k] for k in sorted(snap.keys())]

    def agents(self) -> list[dict]:
        raw = self.state.load_json("agents.json", {})
        if not isinstance(raw, dict):
            raw = {}
        discovered = self.discovery.snapshot()
        out: list[dict] = []
        seen: set[str] = set()

        # 1. Explicit entries in agents.json (enriched with probe metadata if also discovered).
        for agent_id, cfg in raw.items():
            if not isinstance(cfg, dict):
                continue
            probe = discovered.get(agent_id)
            command = cfg.get("command", [])
            if not command and probe and probe.get("installed"):
                command = self.discovery.build_command(agent_id, probe)
            if probe and probe.get("installed"):
                available = bool(probe.get("available"))
            else:
                available = bool(command) and os.path.exists(command[0])
            entry = {
                "agent_id": agent_id,
                "display_name": cfg.get("display_name", probe.get("display_name", agent_id) if probe else agent_id),
                "kind": cfg.get("kind", probe.get("kind", "agent") if probe else "agent"),
                "capabilities": cfg.get("capabilities", probe.get("capabilities", []) if probe else []),
                "folder": cfg.get("folder", ""),
                "available": available,
                # P1 能力卡：工作文件夹的 git 检出（分支/commit），不是
                # git 仓库时为空数组。
                "repos": git_repos_for_folder(cfg.get("folder", "")),
                "source": "discovered+override" if probe and probe.get("installed") else "agents-json",
            }
            if probe:
                entry.update({
                    "protocol": probe.get("protocol", "adapter"),
                    "binary": probe.get("binary"),
                    "version": probe.get("version"),
                    "previous_version": probe.get("previous_version"),
                    "probe_status": probe.get("probe_status"),
                    "probe_reason": probe.get("probe_reason"),
                    "probed_at": probe.get("probed_at"),
                    "models": probe.get("models", []),
                    "selected_model": probe.get("selected_model"),
                    "model_probe_source": probe.get("model_probe_source", "none"),
                })
                if "acp" in probe:
                    entry["acp"] = probe["acp"]
            else:
                entry["protocol"] = cfg.get("protocol", "adapter")
            out.append(entry)
            seen.add(agent_id)

        # 2. Dynamically discovered local agents (ACP Registry primary + non-ACP adapters fallback).
        for agent_id, probe in discovered.items():
            if agent_id in seen or not probe.get("installed"):
                continue
            folder = os.path.expanduser("~")
            discovered_entry = {
                "agent_id": agent_id,
                "display_name": probe.get("display_name", agent_id),
                "kind": probe.get("kind", "cli"),
                "protocol": probe.get("protocol", "adapter"),
                "capabilities": list(probe.get("capabilities", ["dev"])),
                "folder": folder,
                "available": bool(probe.get("available")),
                "repos": git_repos_for_folder(folder),
                "source": "acp-registry" if probe.get("protocol") == "acp" else "non-acp-adapter",
                "binary": probe.get("binary"),
                "version": probe.get("version"),
                "previous_version": probe.get("previous_version"),
                "probe_status": probe.get("probe_status"),
                "probe_reason": probe.get("probe_reason"),
                "probed_at": probe.get("probed_at"),
                "models": list(probe.get("models") or []),
                "selected_model": probe.get("selected_model"),
                "model_probe_source": probe.get("model_probe_source", "none"),
            }
            if "acp" in probe:
                discovered_entry["acp"] = probe["acp"]
            out.append(discovered_entry)
            seen.add(agent_id)

        return out

    def agent_config(self, agent_id: str) -> dict | None:
        raw = self.state.load_json("agents.json", {})
        cfg = raw.get(agent_id) if isinstance(raw, dict) else None
        probe = self.discovery.snapshot().get(agent_id)
        if isinstance(cfg, dict):
            merged = dict(cfg)
            if not merged.get("command") and probe and probe.get("installed"):
                merged["command"] = self.discovery.build_command(agent_id, probe)
            if "protocol" not in merged and probe:
                merged["protocol"] = probe.get("protocol", "adapter")
            return merged
        if probe and probe.get("installed"):
            return {
                "display_name": probe.get("display_name", agent_id),
                "kind": probe.get("kind", "cli"),
                "protocol": probe.get("protocol", "adapter"),
                "capabilities": list(probe.get("capabilities", ["dev"])),
                "folder": os.path.expanduser("~"),
                "command": self.discovery.build_command(agent_id, probe),
                "env": dict(probe.get("extra_env") or {}),
                "_discovered": True,
                "_selected_model": probe.get("selected_model"),
            }
        return None

    def authorized_folders(self, agent_id: str, client_id: str | None = None) -> list[str]:
        """Host-configured folders are shared; project grants belong to a paired client."""
        auth = self.state.load_json("auth.json", {})
        entry = auth.get(agent_id, []) if isinstance(auth, dict) else []
        folders = list(entry) if isinstance(entry, list) else []
        if client_id:
            grants = self.state.load_json("project_grants.json", {})
            folders.extend(grants.get(client_id, {}).get(agent_id, []))
        return folders

    # -- 配对 --------------------------------------------------------------

    def _load_pair_code_data(self) -> dict:
        data = self.state.load_json("pair_code.json", {})
        return data if isinstance(data, dict) else {}

    def _save_pair_code_data(self, data: dict) -> None:
        self.state.save_json("pair_code.json", data)

    def rotate_pair_code(self, ttl_seconds: int = PAIR_CODE_TTL_SECONDS) -> str:
        """Generate a fresh 6-digit one-time pairing code and clear lockouts."""
        code = f"{secrets.randbelow(10 ** PAIR_CODE_LENGTH):0{PAIR_CODE_LENGTH}d}"
        now = time.time()
        ttl = max(30, min(int(ttl_seconds), 3600))
        data = {
            "code": code,
            "created_at": now,
            "expires_at": now + ttl,
            "consumed": False,
            "revoked": False,
        }
        with self._pair_lock:
            self._pair_failures.clear()
            self._pair_lockouts.clear()
            with self.state.lock:
                self._save_pair_code_data(data)
        self.state.audit({"event": "pair_code_rotated", "expires_at": int(data["expires_at"])})
        return code

    def revoke_pair_code(self) -> None:
        now = time.time()
        with self._pair_lock:
            with self.state.lock:
                data = self._load_pair_code_data()
                data["revoked"] = True
                data["revoked_at"] = now
                self._save_pair_code_data(data)
        self.state.audit({"event": "pair_code_revoked"})

    def get_pair_code_info(self) -> dict:
        now = time.time()
        with self._pair_lock:
            data = self._load_pair_code_data()
            code = str(data.get("code", "")).strip()
            expires_at = float(data.get("expires_at", 0) or 0)
            consumed = bool(data.get("consumed", False))
            revoked = bool(data.get("revoked", False))
            valid = (
                bool(re.fullmatch(r"[0-9]{6}", code))
                and not consumed
                and not revoked
                and expires_at > now
            )
            return {
                "valid": valid,
                "code": code if valid else "",
                "expires_at": expires_at,
                "expires_in": max(0, int(expires_at - now)) if valid else 0,
                "consumed": consumed,
                "revoked": revoked,
            }

    def get_or_create_pair_code(self) -> str:
        info = self.get_pair_code_info()
        if info["valid"]:
            return info["code"]
        return self.rotate_pair_code()

    def pairing_link(
        self,
        *,
        host: str = "",
        public_host: str = "",
        rotate: bool = False,
    ) -> dict:
        code = self.rotate_pair_code() if rotate else self.get_or_create_pair_code()
        info = self.get_pair_code_info()
        resolved_host = (host or "").strip()
        if not resolved_host or resolved_host == "0.0.0.0":
            resolved_host = detect_lan_ip()
        link = build_hand_pairing_link(
            host=resolved_host,
            port=self.port,
            fingerprint=self.fingerprint(),
            code=code,
            display_name=self.display_name,
            device_id=self.device_id,
            public_host=public_host,
        )
        return {
            "code": code,
            "expires_in": info["expires_in"],
            "expires_at": int(info["expires_at"]),
            "host": resolved_host,
            "port": self.port,
            "public_host": (public_host or "").strip(),
            "fingerprint": self.fingerprint(),
            "device_id": self.device_id,
            "display_name": self.display_name,
            "pairing_link": link,
        }

    def check_pair_code(self, code: str, client_id: str) -> tuple[bool, str, str]:
        now = time.time()
        clean_code = (code or "").strip()
        with self._pair_lock:
            lock_until = self._pair_lockouts.get(client_id, 0.0)
            if lock_until > now:
                remaining = max(1, int(lock_until - now))
                self.state.audit({"event": "pair_code_locked_attempt", "client": client_id})
                return (
                    False,
                    ERR_PAIR_CODE_LOCKED,
                    f"配对尝试次数过多，设备已被临时锁定（剩余锁定时间 {remaining} 秒）；请在目标机运行 hand_server.py pair-code --rotate 解锁",
                )
            with self.state.lock:
                data = self._load_pair_code_data()
                stored_code = str(data.get("code", "")).strip()
                if not stored_code:
                    self.state.audit({"event": "pair_code_not_found", "client": client_id})
                    return (
                        False,
                        ERR_PAIR_CODE_EXPIRED,
                        "目标机当前无有效配对码，请在目标机终端运行 hand_server.py pair-code --rotate 获取新码",
                    )
                if data.get("revoked"):
                    self.state.audit({"event": "pair_code_rejected_revoked", "client": client_id})
                    return (
                        False,
                        ERR_PAIR_CODE_EXPIRED,
                        "配对码已被撤销，请在目标机运行 hand_server.py pair-code --rotate 重新生成",
                    )
                if data.get("consumed"):
                    self.state.audit({"event": "pair_code_rejected_consumed", "client": client_id})
                    return (
                        False,
                        ERR_PAIR_CODE_CONSUMED,
                        "该配对码已被使用并作废（一次性配对码），请在目标机运行 hand_server.py pair-code --rotate 重新生成",
                    )
                expires_at = float(data.get("expires_at", 0) or 0)
                if expires_at <= now:
                    self.state.audit({"event": "pair_code_rejected_expired", "client": client_id})
                    return (
                        False,
                        ERR_PAIR_CODE_EXPIRED,
                        "配对码已过期（超过 5 分钟有效期），请在目标机运行 hand_server.py pair-code --rotate 获取新码",
                    )
                if hmac.compare_digest(stored_code, clean_code):
                    data["consumed"] = True
                    data["consumed_by"] = client_id
                    data["consumed_at"] = now
                    self._save_pair_code_data(data)
                    self._pair_failures.pop(client_id, None)
                    self._pair_lockouts.pop(client_id, None)
                    self.state.audit({"event": "pair_code_consumed_success", "client": client_id})
                    return True, "", ""

            fails_list = [ts for ts in self._pair_failures.get(client_id, []) if now - ts < PAIR_CODE_LOCKOUT_SECONDS]
            fails_list.append(now)
            self._pair_failures[client_id] = fails_list
            if len(fails_list) >= PAIR_CODE_MAX_FAILURES:
                self._pair_lockouts[client_id] = now + PAIR_CODE_LOCKOUT_SECONDS
                self.state.audit({"event": "pair_code_locked", "client": client_id, "fails": len(fails_list)})
                return (
                    False,
                    ERR_PAIR_CODE_LOCKED,
                    f"配对码连续输错 {len(fails_list)} 次，已锁定 15 分钟；请在目标机运行 hand_server.py pair-code --rotate 解锁并生成新码",
                )
            remaining_tries = PAIR_CODE_MAX_FAILURES - len(fails_list)
            self.state.audit({"event": "pair_code_failed", "client": client_id, "remaining": remaining_tries})
            return (
                False,
                ERR_PAIR_CODE_WRONG,
                f"配对码不正确（还可重试 {remaining_tries} 次）。",
            )

    def _approve_client(self, device_id: str, public_key_b64: str) -> None:
        with self.state.lock:
            clients = self.state.load_json("paired_clients.json", {})
            entry = clients.get(device_id)
            if not isinstance(entry, dict):
                entry = {
                    "public_key_b64": public_key_b64,
                    "added_at": int(time.time()),
                }
            entry["status"] = "APPROVED"
            entry["approved_at"] = int(time.time())
            clients[device_id] = entry
            self.state.save_json("paired_clients.json", clients)

    def _handle_pending_pairing(
        self,
        conn: socket.socket,
        client_id: str,
        client_pub: bytes,
        client_pub_b64: str,
        status: str,
    ) -> None:
        session_key = derive_session_key(self.private_key, self.public_key, client_pub)
        try:
            sealed = read_frame(conn, timeout=15.0)
        except (ConnectionError, OSError):
            return
        except Exception:
            return
        try:
            plaintext = open_sealed(session_key, sealed)
            envelope = json.loads(plaintext.decode("utf-8"))
        except Exception:
            return
        if not isinstance(envelope, dict):
            return
        if envelope.get("type") != "cross_device_pair_confirm" or envelope.get("version") != VERSION:
            # 未批准客户端发送非配对确认帧：直接静默关闭连接，不执行、不回包。
            return
        if status == "REVOKED":
            self._error(
                conn,
                session_key,
                envelope,
                1,
                ERR_DEVICE_REVOKED,
                "该设备配对已被撤销，请在目标机解除撤销后再配对。",
            )
            return
        if status == "KEY_MISMATCH":
            self._error(
                conn,
                session_key,
                envelope,
                1,
                ERR_NOT_AUTHORIZED,
                "设备公钥与历史配对记录不一致，请在目标机检查配对状态。",
            )
            return
        code = str(envelope.get("code", "")).strip()
        ok, err_code, reason = self.check_pair_code(code, client_id)
        if ok:
            self._approve_client(client_id, client_pub_b64)
            self.state.audit({"event": "pair_approved", "client": client_id, "via": "pair_code"})
            self._send(
                conn,
                session_key,
                envelope,
                "cross_device_pair_approved",
                {"device_id": self.device_id},
                1,
            )
        else:
            self._error(conn, session_key, envelope, 1, err_code, reason)

    def _handle_device_admin(
        self,
        conn: socket.socket,
        session_key: bytes,
        client_id: str,
        envelope: dict,
    ) -> None:
        seq = int(envelope.get("seq", 1))
        action = str(envelope.get("action", "")).strip()
        if not envelope.get("confirmed"):
            self._error(conn, session_key, envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED, "管理操作缺少确认标志。")
            return
        if action == "rotate_pair_code":
            new_code = self.rotate_pair_code()
            self.state.audit({"event": "pair_code_rotated_remote", "by_client": client_id})
            self._send(
                conn,
                session_key,
                envelope,
                "wherevercode_device_admin_reply",
                {"rotated": True, "pair_code": new_code, "expires_in": PAIR_CODE_TTL_SECONDS},
                seq + 1,
            )
            return
        if action == "unpair":
            with self.state.lock:
                clients = self.state.load_json("paired_clients.json", {})
                if client_id in clients and isinstance(clients[client_id], dict):
                    clients[client_id]["status"] = "REVOKED"
                    self.state.save_json("paired_clients.json", clients)
            self.state.audit({"event": "client_unpaired", "client": client_id})
            self._send(
                conn,
                session_key,
                envelope,
                "wherevercode_device_admin_reply",
                {"unpaired": True},
                seq + 1,
            )
            return
        self._error(conn, session_key, envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED, f"不支持的管理操作：{action}")

    def note_client_hello(self, device_id: str, public_key_b64: str) -> str:
        """记录来访设备；已 APPROVED 的保持，已 PENDING 的保持，
        新设备记为 PENDING。返回当前状态。"""
        with self.state.lock:
            clients = self.state.load_json("paired_clients.json", {})
            entry = clients.get(device_id)
            if entry is None:
                entry = {
                    "public_key_b64": public_key_b64,
                    "status": "PENDING",
                    "added_at": int(time.time()),
                }
                clients[device_id] = entry
                self.state.save_json("paired_clients.json", clients)
            elif not hmac.compare_digest(entry.get("public_key_b64", ""), public_key_b64):
                return "KEY_MISMATCH"
            return entry.get("status", "PENDING")

    def client_status(self, device_id: str) -> str | None:
        clients = self.state.load_json("paired_clients.json", {})
        entry = clients.get(device_id)
        return entry.get("status") if isinstance(entry, dict) else None

    def client_public_key(self, device_id: str) -> bytes | None:
        clients = self.state.load_json("paired_clients.json", {})
        entry = clients.get(device_id)
        if not isinstance(entry, dict):
            return None
        try:
            return b64d(entry.get("public_key_b64", ""))
        except Exception:
            return None

    # -- 连接处理 ------------------------------------------------------------

    def handle_connection(self, conn: socket.socket, addr) -> None:
        enable_keepalive(conn)
        try:
            self._handle_connection(conn, addr)
        except (ConnectionError, ValueError, OSError) as e:
            self.state.audit({"event": "connection_error", "from": str(addr), "error": str(e)[:200]})
        except Exception as e:  # 绝不让一个连接杀死服务进程
            self.state.audit({"event": "connection_error", "from": str(addr), "error": repr(e)[:200]})
        finally:
            try:
                conn.close()
            except OSError:
                pass

    def _handle_connection(self, conn: socket.socket, addr) -> None:
        # 1. hello（明文 JSON，一帧来回，不执行）。
        hello_raw = read_frame(conn, timeout=30)
        try:
            hello = json.loads(hello_raw.decode("utf-8"))
        except Exception:
            return
        if hello.get("type") == "wherevercode_health" and hello.get("version") == VERSION:
            health_reply = {
                "type": "wherevercode_health_ok",
                "version": VERSION,
                "device_id": self.device_id,
                "pid": os.getpid(),
                "uptime_seconds": round(max(0.0, time.time() - self.started_at), 3),
                "agents_count": len(self.agents()),
            }
            write_frame(conn, json.dumps(health_reply, ensure_ascii=False).encode("utf-8"))
            return
        if hello.get("type") != "wherevercode_hello" or hello.get("version") != VERSION:
            return
        client_id = str(hello.get("device_id", ""))
        client_pub_b64 = str(hello.get("public_key_b64", ""))
        if not client_id or not client_pub_b64:
            return
        try:
            client_pub = b64d(client_pub_b64)
            if len(client_pub) != 32:
                return
        except Exception:
            return
        status = self.note_client_hello(client_id, client_pub_b64)
        reply = {
            "type": "wherevercode_hello",
            "version": VERSION,
            "device_id": self.device_id,
            "display_name": self.display_name,
            "public_key_b64": b64e(self.public_key),
            "agents": self.agents(),
            "provider_probes": self.provider_probes(),
            "client_status": status,
        }
        write_frame(conn, json.dumps(reply, ensure_ascii=False).encode("utf-8"))
        self.state.audit({"event": "hello", "client": client_id, "status": status})

        # 2. 密封调用：未配对（PENDING）只接受密封配对确认帧（cross_device_pair_confirm），
        #    验码通过即批准；除此以外一律拒绝，不执行。
        if status != "APPROVED":
            self._handle_pending_pairing(conn, client_id, client_pub, client_pub_b64, status)
            return
        session_key = derive_session_key(self.private_key, self.public_key, client_pub)
        signing_key = derive_signing_key(session_key)
        try:
            sealed = read_frame(conn, timeout=DEFAULT_TIMEOUT_SECONDS + 60)
        except (ConnectionError, OSError):
            return
        except Exception:
            return
        try:
            plaintext = open_sealed(session_key, sealed)
        except Exception:
            return  # 验签失败：静默关闭，不泄露原因细节
        try:
            envelope = json.loads(plaintext.decode("utf-8"))
        except Exception:
            return
        if envelope.get("type") == "cross_device_pair_confirm" \
                and envelope.get("version") == VERSION:
            self.state.audit({"event": "pair_approved", "client": client_id, "via": "already_approved"})
            self._send(
                conn, session_key, envelope, "cross_device_pair_approved",
                {"device_id": self.device_id}, 1,
            )
            return
        if envelope.get("type") == "wherevercode_device_admin" \
                and envelope.get("version") == VERSION:
            self._handle_device_admin(conn, session_key, client_id, envelope)
            return
        self._dispatch(conn, session_key, signing_key, client_id, envelope)

    # -- 调用分发 ------------------------------------------------------------

    def _send(self, conn, session_key, envelope, resp_type, args, seq) -> None:
        resp = {
            "type": resp_type,
            "version": VERSION,
            "seq": seq,
            "task_id": envelope.get("task_id", ""),
            "agent_id": envelope.get("agent_id", ""),
            "source_device_id": envelope.get("target_device_id", ""),
            "target_device_id": envelope.get("source_device_id", ""),
            "folder": envelope.get("folder", ""),
            "action": envelope.get("action", ""),
            "args": args,
        }
        write_frame(conn, seal(session_key, json.dumps(resp, ensure_ascii=False).encode("utf-8")))

    def _error(self, conn, session_key, envelope, seq, code, message) -> None:
        self._send(conn, session_key, envelope, "cross_device_error",
                   {"code": code, "message": message}, seq)

    def _dispatch(self, conn, session_key, signing_key, client_id, envelope) -> None:
        seq = int(envelope.get("seq", 1))
        task_id = str(envelope.get("task_id", ""))
        agent_id = str(envelope.get("agent_id", ""))
        folder = str(envelope.get("folder", ""))
        action = str(envelope.get("action", ""))
        args = envelope.get("args", {}) or {}
        if not isinstance(args, dict):
            args = {}
        if envelope.get("type") != "cross_device_tool_call" or envelope.get("version") != VERSION:
            return
        if action not in ("list", "read", "write", "run", "authorize_project_folder", "get_artifact"):
            self._error(conn, session_key, envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        "不支持的操作：跨设备只允许 list/read/write/run/authorize_project_folder")
            return
        if not task_id or not agent_id or not folder:
            self._error(conn, session_key, envelope, seq + 1, ERR_INVALID_CREDENTIAL,
                        "信封缺少 task_id / agent_id / folder")
            return
        if str(envelope.get("target_device_id", "")) != self.device_id:
            self._error(conn, session_key, envelope, seq + 1, ERR_WRONG_TARGET,
                        "连接凭证不属于本设备，请重新选择设备。")
            return
        # 凭证校验。
        wire = args.get("credential", "")
        cred = parse_wire_credential(wire) if wire else None
        if cred is None:
            self._error(conn, session_key, envelope, seq + 1, ERR_INVALID_CREDENTIAL,
                        "任务连接凭证无效，请重新下达任务。")
            return
        if (cred["source_device_id"] != client_id
                or envelope.get("source_device_id") != client_id
                or cred["agent_id"] != agent_id):
            self._error(conn, session_key, envelope, seq + 1, ERR_WRONG_TASK,
                        "连接凭证不属于此设备。")
            return
        err = verify_credential(
            cred, signing_key,
            expected_task_id=task_id,
            expected_target_device_id=self.device_id,
            expected_folder=folder,
            expected_agent_id=agent_id,
            authorized_folders=self.authorized_folders(agent_id, client_id),
            revoked_jtis=self.revoked_jtis,
            revoked_tasks=set() if self._is_stop_call(action, args) else self.revoked_tasks,
            now=int(time.time()),
        )
        if err is not None:
            self._error(conn, session_key, envelope, seq + 1, err,
                        _credential_error_message(err))
            return
        if not os.path.isabs(folder) or os.path.realpath(folder) != os.path.realpath(cred["folder"]):
            self._error(conn, session_key, envelope, seq + 1, ERR_WRONG_FOLDER,
                        _credential_error_message(ERR_WRONG_FOLDER))
            return
        if not any(os.path.realpath(folder) == os.path.realpath(grant) for grant in
                   self.authorized_folders(agent_id, client_id)):
            self._error(conn, session_key, envelope, seq + 1, ERR_WRONG_FOLDER,
                        _credential_error_message(ERR_WRONG_FOLDER))
            return
        if action == "run":
            # Reserve the task identity before a run or control can touch its process.
            owner = (client_id, agent_id, os.path.realpath(folder))
            with self.process_lock:
                meta = self.task_meta.setdefault(task_id, {})
                if meta.setdefault("owner", owner) != owner:
                    control_err = (ERR_WRONG_TASK, _credential_error_message(ERR_WRONG_TASK))
                else:
                    control_err = self._check_fence(task_id, args)
            if control_err is not None:
                code, message = control_err
                self._error(conn, session_key, envelope, seq + 1, code, message)
                return
        self.state.audit({"event": "call", "task": task_id, "agent": agent_id,
                          "action": action, "client": client_id})
        if action == "authorize_project_folder":
            self._do_authorize_project_folder(
                conn, session_key, envelope, seq, agent_id, args, client_id)
        elif action == "get_artifact":
            self._get_artifact(conn, session_key, envelope, seq, client_id, args)
        elif action == "list":
            self._do_list(conn, session_key, envelope, seq, folder, args)
        elif action == "read":
            self._do_read(conn, session_key, envelope, seq, folder, args)
        elif action == "write":
            self._do_write(conn, session_key, envelope, seq, folder, args)
        else:
            self._do_run(conn, session_key, envelope, seq, task_id, agent_id, folder, args, client_id)

    def _do_authorize_project_folder(
        self, conn, session_key, envelope, seq, agent_id, args, client_id,
    ) -> None:
        """Save a project grant for the authenticated device and Agent."""
        requested = args.get("folder", "")
        if not isinstance(requested, str) or not requested or not os.path.isabs(requested):
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        "授权目录必须是已存在的绝对路径。")
            return
        canonical = os.path.realpath(requested)
        if canonical == os.path.abspath(os.sep) or not os.path.isdir(canonical):
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        "授权目录不存在或不是文件夹。")
            return
        with self.state.lock:
            grants = self.state.load_json("project_grants.json", {})
            folders = grants.setdefault(client_id, {}).setdefault(agent_id, [])
            already = canonical in folders
            if not already:
                folders.append(canonical)
                self.state.save_json("project_grants.json", grants)
        self.state.audit({"event": "folder_authorized", "agent": agent_id,
                          "folder": canonical, "already": already,
                          "task": envelope.get("task_id", "")})
        self._send(conn, session_key, envelope, "cross_device_result",
                   {"output": json.dumps({"authorized": True,
                                          "requested_folder": requested,
                                          "agent_id": agent_id,
                                          "already": already,
                                          "folder": canonical}, ensure_ascii=False)},
                   seq + 1)

    @staticmethod
    def _is_stop_call(action: str, args: dict) -> bool:
        if action != "run":
            return False
        try:
            argv = json.loads(args.get("argv", "[]"))
        except (TypeError, ValueError):
            return False
        return isinstance(argv, list) and argv[:2] == ["__control__", "stop"]

    def _check_fence(self, task_id: str, args: dict) -> tuple[str, str] | None:
        """goal_version/epoch 快照：旧于服务端记录即拒绝（改目标后旧执行不复活）。"""
        try:
            snap = json.loads(args.get("control") or "{}")
            epoch = int(snap.get("epoch", 1))
            goal_version = int(snap.get("goal_version", 1))
        except (AttributeError, TypeError, ValueError, OverflowError):
            return (ERR_STALE_GOAL_VERSION, "控制快照格式不对，请重新下达任务。")
        meta = self.task_meta.get(task_id, {})
        if epoch < meta.get("epoch", 1):
            return (ERR_STALE_EPOCH, "凭证已过期（授权已变更）：授权版本已更新，请重新发起任务")
        if goal_version < meta.get("goal_version", 1):
            return (ERR_STALE_GOAL_VERSION, "凭证已过期（目标已变更）：任务目标已更新，请重新发起任务")
        return None

    # -- list/read/write --------------------------------------------------------

    def _resolve_path(self, folder: str, rel: str) -> str | None:
        """把相对路径解析到 folder 内；越界（.. 逃出）返回 None。"""
        if not isinstance(rel, str) or os.path.isabs(rel) or ".." in rel.split(os.sep):
            return None
        base = os.path.realpath(folder)
        target = os.path.realpath(os.path.join(base, rel or ""))
        if target != base and not target.startswith(base + os.sep):
            return None
        return target

    def _do_list(self, conn, session_key, envelope, seq, folder, args) -> None:
        target = self._resolve_path(folder, args.get("path", ""))
        if target is None or not os.path.isdir(target):
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        "不允许的路径：该路径不在授权文件夹内。")
            return
        try:
            entries = sorted(os.listdir(target))
        except OSError as e:
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        f"无法列出文件夹：{e.strerror or e}")
            return
        out = []
        for name in entries:
            path = os.path.join(target, name)
            out.append({"name": name, "is_dir": os.path.isdir(path)})
        self._send(conn, session_key, envelope, "cross_device_result",
                   {"output": json.dumps(out, ensure_ascii=False)}, seq + 1)

    def _do_read(self, conn, session_key, envelope, seq, folder, args) -> None:
        rel = args.get("path", "")
        if not rel:
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        "读取需要指定 path。")
            return
        target = self._resolve_path(folder, rel)
        if target is None or not os.path.isfile(target):
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        "不允许的路径：该路径不在授权文件夹内。")
            return
        try:
            size = os.path.getsize(target)
            if size > MAX_TEXT_BYTES:
                self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                            f"文件太大（{size} 字节，上限 {MAX_TEXT_BYTES} 字节），请分段读取。")
                return
            with open(target, "r", encoding="utf-8", errors="strict") as f:
                content = f.read()
        except (OSError, UnicodeDecodeError) as e:
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        f"无法读取文件：{e}")
            return
        self._send(conn, session_key, envelope, "cross_device_result",
                   {"output": content}, seq + 1)

    def _do_write(self, conn, session_key, envelope, seq, folder, args) -> None:
        rel = args.get("path", "")
        content = args.get("content", "")
        if not rel:
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        "写入需要指定 path。")
            return
        if len(content.encode("utf-8")) > MAX_TEXT_BYTES:
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        f"内容太大（上限 {MAX_TEXT_BYTES} 字节）。")
            return
        target = self._resolve_path(folder, rel)
        if target is None:
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        "不允许的路径：该路径不在授权文件夹内。")
            return
        try:
            os.makedirs(os.path.dirname(target), exist_ok=True)
            with open(target, "w", encoding="utf-8") as f:
                f.write(content)
        except OSError as e:
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        f"无法写入文件：{e}")
            return
        self._send(conn, session_key, envelope, "cross_device_result",
                   {"output": f"已写入 {rel}"}, seq + 1)

    # -- run -------------------------------------------------------------------

    def _do_run(self, conn, session_key, envelope, seq, task_id, agent_id, folder, args, client_id) -> None:
        try:
            argv = json.loads(args.get("argv", "[]"))
        except Exception:
            self._error(conn, session_key, envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        "argv 格式不对：应为 JSON 数组。")
            return
        if not isinstance(argv, list) or not argv or not all(isinstance(x, str) for x in argv):
            self._error(conn, session_key, envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        "argv 格式不对：应为非空字符串数组。")
            return
        timeout = args.get("timeout", "")
        try:
            timeout_s = float(timeout) if timeout else DEFAULT_TIMEOUT_SECONDS
        except ValueError:
            timeout_s = DEFAULT_TIMEOUT_SECONDS
        timeout_s = max(1.0, min(timeout_s, 3600.0))
        if argv[0] == "__control__":
            self._do_control(conn, session_key, envelope, seq, task_id, argv, args)
            return
        if argv[0] != "agent" or len(argv) < 3:
            self._error(conn, session_key, envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        "不允许的命令：请使用白名单内的命令（构建、测试、查看类命令）。")
            return
        run_agent_id = argv[1]
        prompt = argv[2]
        if run_agent_id != agent_id:
            self._error(conn, session_key, envelope, seq + 1, ERR_WRONG_TASK,
                        "连接凭证不属于本任务，请重新下达任务。")
            return
        cfg = self.agent_config(run_agent_id)
        if cfg is None:
            self._error(conn, session_key, envelope, seq + 1, ERR_AGENT_NOT_FOUND,
                        f"该设备上没有这个 Agent（{run_agent_id}）：请先在设备上确认 Agent 已安装。")
            return
        command = cfg.get("command", [])
        if not command or not os.path.exists(command[0]):
            self._error(conn, session_key, envelope, seq + 1, ERR_AGENT_NOT_FOUND,
                        f"Agent 入口不存在（{run_agent_id}）：请先在设备上确认 Agent 已安装。")
            return
        env = self.discovery._effective_env() if cfg.get("_discovered") else dict(os.environ)
        env.update(cfg.get("env", {}) or {})
        attempt_id = args.get("attempt", "")
        if not isinstance(attempt_id, str) or len(attempt_id) > 64:
            self._error(conn, session_key, envelope, seq + 1, "artifact_invalid", "执行轮次格式错误。")
            return
        staging = None
        with self.process_lock:
            if task_id in self.revoked_tasks:
                self._error(conn, session_key, envelope, seq + 1, ERR_REVOKED_CREDENTIAL,
                            "任务已停止。")
                return
            # A new attempt id means the App released the old attempt (its
            # ledger only re-claims after the old lease is gone): the old
            # process, possibly SIGSTOPped, must not survive next to it.
            if (attempt_id and task_id in self.processes
                    and self.process_attempts.get(task_id, "") != attempt_id
                    and self._check_fence(task_id, args) is None):
                self._supersede_stale_process(task_id, "new_attempt")
            if task_id in self.starting_tasks or task_id in self.processes:
                self._error(conn, session_key, envelope, seq + 1, "task_in_flight",
                            "该任务已有执行正在进行。")
                return
            meta = self.task_meta.get(task_id, {})
            if meta.get("paused") and attempt_id and meta.get("paused_attempt", "") != attempt_id:
                # The pause belonged to an earlier attempt; the App only
                # claims a new attempt after resuming the task.
                meta["paused"] = False
                meta.pop("paused_attempt", None)
            if meta.get("paused"):
                self._error(conn, session_key, envelope, seq + 1, "task_paused", "任务已暂停。")
                return
            fence_error = self._check_fence(task_id, args)
            if fence_error is not None:
                self._error(conn, session_key, envelope, seq + 1, *fence_error)
                return
            if attempt_id:
                path = self._artifact_path(envelope, client_id, attempt_id)
                if os.path.isfile(path):
                    self._get_artifact(conn, session_key, envelope, seq, client_id, args)
                    return
                os.makedirs(os.path.dirname(path), mode=0o700, exist_ok=True)
                try:
                    fd = os.open(path + ".started", os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
                except FileExistsError:
                    self._error(conn, session_key, envelope, seq + 1, "stale_attempt",
                                "此轮次已执行且没有成功回执，请重新认领。")
                    return
                os.close(fd)
                staging = tempfile.TemporaryDirectory(prefix="hand-delivery-")
                prompt += ("\n\n如有文件产物，把单个文件写入以下绝对路径（最多 1 MiB）："
                           + os.path.join(staging.name, "delivery.bin"))
            self.starting_tasks.add(task_id)
            meta = self.task_meta.setdefault(task_id, {})
            snap = json.loads(args.get("control") or "{}")
            meta.update(goal_version=int(snap.get("goal_version", 1)),
                        epoch=int(snap.get("epoch", 1)), control_stopped=False)
        declared_steps = None
        if args.get("steps"):
            try:
                parsed_steps = json.loads(args.get("steps", "[]"))
                if isinstance(parsed_steps, list):
                    declared_steps = parsed_steps
            except (TypeError, ValueError):
                declared_steps = None
        lease_until = None
        if args.get("lease_until"):
            try:
                lease_until = float(args.get("lease_until"))
            except (TypeError, ValueError):
                lease_until = None
        if self.turn_reporter is not None:
            self.turn_reporter.on_turn_accepted(
                agent_id=run_agent_id,
                task_id=task_id,
                attempt_id=attempt_id or None,
                lease_until=lease_until,
                steps=declared_steps,
                stage="preparing",
                agent_name=cfg.get("display_name", run_agent_id),
                agent_kind=cfg.get("kind", "cli"),
            )
        if cfg.get("protocol") == "acp":
            self._do_run_acp(
                conn,
                session_key,
                envelope,
                seq,
                task_id,
                run_agent_id,
                folder,
                prompt,
                command,
                env,
                timeout_s,
                attempt_id,
                client_id,
                staging,
            )
            return
        full_argv = [
            part.replace("{prompt}", prompt).replace("{task_id}", task_id)
            for part in command
        ]
        try:
            proc, lease_fd = spawn_agent(
                full_argv,
                cwd=folder,
                stdout=subprocess.PIPE,
                stdin=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                bufsize=0,  # 二进制无缓冲：下文用 os.read + select 直接读 fd
                env=env,
            )
        except OSError as e:
            with self.process_lock:
                self.starting_tasks.discard(task_id)
            if staging is not None:
                staging.cleanup()
            if self.turn_reporter is not None:
                self.turn_reporter.on_state_transition(
                    run_agent_id,
                    "failed",
                    task_id=task_id,
                    stage="spawn_failed",
                    message=f"无法启动 Agent：{e}",
                )
            self._error(conn, session_key, envelope, seq + 1, ERR_AGENT_NOT_FOUND,
                        f"无法启动 Agent：{e}")
            return
        with self.process_lock:
            self.processes[task_id] = proc
            self.process_attempts[task_id] = attempt_id
            revoked_before_start = task_id in self.revoked_tasks
            if revoked_before_start:
                self.task_meta[task_id]["control_stopped"] = True
                self._kill_process(task_id)
        if self.turn_reporter is not None and not revoked_before_start:
            self.turn_reporter.on_state_transition(
                run_agent_id,
                "running",
                task_id=task_id,
                stage="executing",
            )
        output_lines: list[str] = []
        next_seq = seq + 1
        try:
            deadline = time.time() + timeout_s
            assert proc.stdout is not None
            # select 循环读行：无输出的挂起进程也能按时超时被杀，
            # 不会被阻塞在 stdout 读上。
            import select as _select

            out_fd = proc.stdout.fileno()
            buf = ""
            timed_out = False
            while True:
                # An exited child may still have unread bytes in the pipe.
                # Only EOF (or the deadline) ends draining stdout.
                if time.time() > deadline:
                    timed_out = True
                    break
                exited = proc.poll() is not None
                ready, _, _ = _select.select([out_fd, conn], [], [], 0 if exited else 0.2)
                if exited and out_fd not in ready:
                    break
                if conn in ready:
                    raise ConnectionError("Hand run connection closed")
                if out_fd in ready:
                    chunk = os.read(out_fd, 65536).decode("utf-8", errors="replace")
                    if not chunk:
                        break
                    buf += chunk
                    while "\n" in buf:
                        line, buf = buf.split("\n", 1)
                        line += "\n"
                        output_lines.append(line)
                        if self.turn_reporter is not None:
                            self.turn_reporter.on_agent_output_line(run_agent_id, line)
                        self._send(conn, session_key, envelope, "cross_device_progress",
                                   {"message": line.rstrip("\n")[-1000:]}, next_seq)
                        next_seq += 1
            if buf:
                output_lines.append(buf)
                if self.turn_reporter is not None:
                    self.turn_reporter.on_agent_output_line(run_agent_id, buf)
                self._send(conn, session_key, envelope, "cross_device_progress",
                           {"message": buf[-1000:]}, next_seq)
                next_seq += 1
            if timed_out:
                self._kill_proc(proc)
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()
                if self.turn_reporter is not None:
                    self.turn_reporter.on_state_transition(
                        run_agent_id,
                        "failed",
                        task_id=task_id,
                        stage="timeout",
                        message=f"Agent 执行超时（{int(timeout_s)} 秒）：已终止。",
                    )
                self._error(conn, session_key, envelope, next_seq, ERR_AGENT_TIMEOUT,
                            f"Agent 执行超时（{int(timeout_s)} 秒）：已终止。")
                return
            try:
                proc.wait(timeout=max(0.0, deadline - time.time()))
            except subprocess.TimeoutExpired:
                self._kill_proc(proc)
                proc.wait(timeout=5)
                if self.turn_reporter is not None:
                    self.turn_reporter.on_state_transition(
                        run_agent_id,
                        "failed",
                        task_id=task_id,
                        stage="timeout",
                        message="Agent 执行超时。",
                    )
                self._error(conn, session_key, envelope, next_seq, ERR_AGENT_TIMEOUT, "Agent 执行超时。")
                return
            result = {"output": "".join(output_lines)[-MAX_OUTPUT_CHARS:]}
            if proc.returncode == 0 and staging is not None:
                with self.process_lock:
                    if not self._was_control_stopped(task_id):
                        result = self._save_artifact(envelope, client_id, attempt_id, staging.name, result["output"])

        except ValueError:
            if self.turn_reporter is not None:
                self.turn_reporter.on_state_transition(
                    run_agent_id,
                    "failed",
                    task_id=task_id,
                    stage="artifact_invalid",
                    message="产物类型或大小不受支持。",
                )
            self._error(conn, session_key, envelope, next_seq, "artifact_invalid", "产物类型或大小不受支持。")
            return
        except (BrokenPipeError, ConnectionError, OSError):
            # 客户端已断开：杀掉子进程，不再回包。只杀本次执行自己的进程。
            self._kill_proc(proc)
            proc.wait(timeout=5)
            if self.turn_reporter is not None:
                self.turn_reporter.on_state_transition(
                    run_agent_id,
                    "cancelled",
                    task_id=task_id,
                    stage="client_disconnected",
                    message="客户端断开连接，已终止执行。",
                )
            return
        finally:
            os.close(lease_fd)
            if staging is not None:
                staging.cleanup()
            if proc.stdout is not None:
                proc.stdout.close()
            with self.process_lock:
                self._release_if_owned(task_id, proc)
                superseded = proc.pid in self.superseded_pids
                self.superseded_pids.discard(proc.pid)
        if superseded:
            if self.turn_reporter is not None:
                self.turn_reporter.on_state_transition(
                    run_agent_id,
                    "cancelled",
                    task_id=task_id,
                    stage="superseded",
                    message="此执行轮次已被新的轮次取代，已终止。",
                )
            self._error(conn, session_key, envelope, next_seq, "stale_attempt",
                        "此执行轮次已被新的轮次取代，已终止。")
            return
        if proc.returncode is not None and proc.returncode < 0:
            # 负退出码 = 被信号杀死。SIGTERM/SIGKILL 且是控制停掉的，
            # 走 remote_controlled_stop；否则按失败。
            if self._was_control_stopped(task_id):
                if self.turn_reporter is not None:
                    self.turn_reporter.on_state_transition(
                        run_agent_id,
                        "cancelled",
                        task_id=task_id,
                        stage="control_stopped",
                        message="已按控制指令停止。",
                    )
                self._error(conn, session_key, envelope, next_seq,
                            ERR_REMOTE_CONTROLLED_STOP, "已按控制指令停止。")
                return
            if self.turn_reporter is not None:
                self.turn_reporter.on_state_transition(
                    run_agent_id,
                    "failed",
                    task_id=task_id,
                    stage="signaled",
                    message=f"Agent 被信号终止（退出码 {proc.returncode}）。",
                )
            self._error(conn, session_key, envelope, next_seq, ERR_AGENT_NOT_FOUND,
                        f"Agent 被信号终止（退出码 {proc.returncode}）。")
            return
        output = "".join(output_lines)
        if proc.returncode != 0:
            if cfg.get("_discovered") and is_model_error_output(output):
                old_model = cfg.get("_selected_model")
                new_model = self.discovery.reprobe_models_for(run_agent_id)
                if new_model and new_model != old_model:
                    retry_cfg = self.agent_config(run_agent_id) or {}
                    retry_cmd = retry_cfg.get("command", [])
                    if retry_cmd and os.path.exists(retry_cmd[0]):
                        retry_argv = [
                            part.replace("{prompt}", prompt).replace("{task_id}", task_id)
                            for part in retry_cmd
                        ]
                        try:
                            retry_proc = subprocess.run(
                                retry_argv,
                                cwd=folder,
                                stdin=subprocess.DEVNULL,
                                stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT,
                                text=True,
                                timeout=min(timeout_s, 120.0),
                                env=env,
                            )
                            if retry_proc.returncode == 0:
                                retry_output = (retry_proc.stdout or "")[-MAX_OUTPUT_CHARS:]
                                if self.turn_reporter is not None:
                                    self.turn_reporter.on_state_transition(
                                        run_agent_id,
                                        "succeeded",
                                        task_id=task_id,
                                        stage="completed",
                                    )
                                self._send(conn, session_key, envelope, "cross_device_result",
                                           {"output": retry_output}, next_seq)
                                return
                        except Exception:
                            pass
            if self.turn_reporter is not None:
                self.turn_reporter.on_state_transition(
                    run_agent_id,
                    "failed",
                    task_id=task_id,
                    stage="nonzero_exit",
                    message=f"Agent 执行失败（退出码 {proc.returncode}）",
                )
            self._error(conn, session_key, envelope, next_seq, ERR_AGENT_NOT_FOUND,
                        f"Agent 执行失败（退出码 {proc.returncode}）："
                        + output[-2000:])
            return
        if self._was_control_stopped(task_id):
            if self.turn_reporter is not None:
                self.turn_reporter.on_state_transition(
                    run_agent_id,
                    "cancelled",
                    task_id=task_id,
                    stage="control_stopped",
                    message="已按控制指令停止。",
                )
            self._error(conn, session_key, envelope, next_seq, ERR_REMOTE_CONTROLLED_STOP, "已按控制指令停止。")
            return
        if self.turn_reporter is not None:
            self.turn_reporter.on_state_transition(
                run_agent_id,
                "completed",
                task_id=task_id,
                stage="completed",
            )
        self._send(conn, session_key, envelope, "cross_device_result", result, next_seq)

    def _do_run_acp(
        self,
        conn,
        session_key,
        envelope,
        seq: int,
        task_id: str,
        run_agent_id: str,
        folder: str,
        prompt: str,
        command: list[str],
        env: dict[str, str],
        timeout_s: float,
        attempt_id: str,
        client_id: str,
        staging,
    ) -> None:
        """Dispatch a prompt turn via ACP (initialize -> session/new -> session/prompt)."""
        client = AcpClient(command, cwd=folder, env=env, start_new_session=True)
        try:
            proc = client.start()
        except OSError as e:
            with self.process_lock:
                self.starting_tasks.discard(task_id)
            if staging is not None:
                staging.cleanup()
            if self.turn_reporter is not None:
                self.turn_reporter.on_state_transition(
                    run_agent_id,
                    "failed",
                    task_id=task_id,
                    stage="spawn_failed",
                    message=f"无法启动 ACP Agent：{e}",
                )
            self._error(conn, session_key, envelope, seq + 1, ERR_AGENT_NOT_FOUND,
                        f"无法启动 ACP Agent：{e}")
            return

        with self.process_lock:
            self.processes[task_id] = proc
            self.process_attempts[task_id] = attempt_id
            revoked_before_start = task_id in self.revoked_tasks
            if revoked_before_start:
                self.task_meta[task_id]["control_stopped"] = True
                self._kill_process(task_id)
        if self.turn_reporter is not None and not revoked_before_start:
            self.turn_reporter.on_state_transition(
                run_agent_id,
                "running",
                task_id=task_id,
                stage="executing",
            )

        next_seq = seq + 1
        output_chunks: list[str] = []
        deadline = time.time() + timeout_s
        try:
            if revoked_before_start:
                raise AcpError("revoked before start")
            init = client.initialize(timeout=min(15.0, max(1.0, deadline - time.time())))
            auth_methods = init.get("authMethods") if isinstance(init, dict) else None
            if auth_methods:
                first = auth_methods[0] if isinstance(auth_methods[0], dict) else {}
                if first.get("id"):
                    client.authenticate(str(first["id"]),
                                        timeout=min(30.0, max(1.0, deadline - time.time())))
            sess = client.session_new(
                cwd=folder,
                timeout=min(30.0, max(1.0, deadline - time.time())),
                watch_conn=conn,
            )
            session_id = str(sess.get("sessionId") or "")
            if not session_id:
                raise AcpError("ACP session/new returned empty sessionId")

            def _on_update(text: str, _raw: dict) -> None:
                nonlocal next_seq
                if not text:
                    return
                output_chunks.append(text)
                if self.turn_reporter is not None:
                    self.turn_reporter.on_agent_output_line(run_agent_id, text)
                self._send(
                    conn,
                    session_key,
                    envelope,
                    "cross_device_progress",
                    {"message": text[-1000:]},
                    next_seq,
                )
                next_seq += 1

            prompt_res = client.session_prompt(
                session_id,
                prompt,
                timeout=max(1.0, deadline - time.time()),
                on_update=_on_update,
                watch_conn=conn,
            )
            final_output = prompt_res.get("output") or "".join(output_chunks)
            result = {"output": final_output[-MAX_OUTPUT_CHARS:]}
            if staging is not None:
                with self.process_lock:
                    if not self._was_control_stopped(task_id):
                        result = self._save_artifact(
                            envelope, client_id, attempt_id, staging.name, result["output"]
                        )
        except TimeoutError:
            try:
                if 'session_id' in locals() and session_id:
                    client.session_cancel(session_id)
            except Exception:
                pass
            if self.turn_reporter is not None:
                self.turn_reporter.on_state_transition(
                    run_agent_id,
                    "failed",
                    task_id=task_id,
                    stage="timeout",
                    message=f"ACP Agent 执行超时（{int(timeout_s)} 秒）：已终止。",
                )
            self._error(conn, session_key, envelope, next_seq, ERR_AGENT_TIMEOUT,
                        f"ACP Agent 执行超时（{int(timeout_s)} 秒）：已终止。")
            return
        except ValueError:
            if self.turn_reporter is not None:
                self.turn_reporter.on_state_transition(
                    run_agent_id,
                    "failed",
                    task_id=task_id,
                    stage="artifact_invalid",
                    message="产物类型或大小不受支持。",
                )
            self._error(conn, session_key, envelope, next_seq, "artifact_invalid", "产物类型或大小不受支持。")
            return
        except (BrokenPipeError, ConnectionError, OSError):
            if self.turn_reporter is not None:
                self.turn_reporter.on_state_transition(
                    run_agent_id,
                    "cancelled",
                    task_id=task_id,
                    stage="client_disconnected",
                    message="客户端断开连接，已终止执行。",
                )
            return
        except AcpError as exc:
            with self.process_lock:
                superseded = proc.pid in self.superseded_pids
                control_stopped = self._was_control_stopped(task_id)
            if superseded:
                if self.turn_reporter is not None:
                    self.turn_reporter.on_state_transition(
                        run_agent_id, "cancelled", task_id=task_id, stage="superseded",
                        message="此执行轮次已被新的轮次取代，已终止。",
                    )
                self._error(conn, session_key, envelope, next_seq, "stale_attempt",
                            "此执行轮次已被新的轮次取代，已终止。")
                return
            if control_stopped:
                if self.turn_reporter is not None:
                    self.turn_reporter.on_state_transition(
                        run_agent_id, "cancelled", task_id=task_id, stage="control_stopped",
                        message="已按控制指令停止。",
                    )
                self._error(conn, session_key, envelope, next_seq,
                            ERR_REMOTE_CONTROLLED_STOP, "已按控制指令停止。")
                return
            if self.turn_reporter is not None:
                self.turn_reporter.on_state_transition(
                    run_agent_id,
                    "failed",
                    task_id=task_id,
                    stage="acp_error",
                    message=f"ACP 执行失败：{exc}"[:300],
                )
            self._error(conn, session_key, envelope, next_seq, ERR_AGENT_NOT_FOUND,
                        f"ACP 执行失败：{exc}"[:2000])
            return
        finally:
            client.close()
            if staging is not None:
                staging.cleanup()
            with self.process_lock:
                self._release_if_owned(task_id, proc)
                superseded_after = proc.pid in self.superseded_pids
                self.superseded_pids.discard(proc.pid)

        if superseded_after:
            if self.turn_reporter is not None:
                self.turn_reporter.on_state_transition(
                    run_agent_id, "cancelled", task_id=task_id, stage="superseded",
                    message="此执行轮次已被新的轮次取代，已终止。",
                )
            self._error(conn, session_key, envelope, next_seq, "stale_attempt",
                        "此执行轮次已被新的轮次取代，已终止。")
            return
        if self._was_control_stopped(task_id):
            if self.turn_reporter is not None:
                self.turn_reporter.on_state_transition(
                    run_agent_id, "cancelled", task_id=task_id, stage="control_stopped",
                    message="已按控制指令停止。",
                )
            self._error(conn, session_key, envelope, next_seq,
                        ERR_REMOTE_CONTROLLED_STOP, "已按控制指令停止。")
            return
        if self.turn_reporter is not None:
            self.turn_reporter.on_state_transition(
                run_agent_id,
                "completed",
                task_id=task_id,
                stage="completed",
            )
        self._send(conn, session_key, envelope, "cross_device_result", result, next_seq)

    def _artifact_path(self, envelope, client_id, attempt_id):
        identity = [client_id, envelope["agent_id"], envelope["task_id"],
                    os.path.realpath(envelope["folder"]), attempt_id]
        key = hashlib.sha256(json.dumps(identity).encode("utf-8")).hexdigest()
        return os.path.join(self.state.dir, "artifacts", key + ".json")

    # Bounded retry for transient local I/O while persisting/reading a
    # delivery record (e.g. a busy or briefly unavailable state disk).
    ARTIFACT_IO_RETRY_DELAYS = (0.05, 0.1, 0.2)

    @staticmethod
    def _verify_artifact_record(record) -> str | None:
        """Integrity check of a stored delivery record; returns a reason or None."""
        if not isinstance(record, dict) or not isinstance(record.get("output"), str):
            return "record"
        if record.get("artifact_present") != "true":
            return None
        encoded, digest = record.get("artifact_b64"), record.get("artifact_sha256")
        if not isinstance(encoded, str) or not isinstance(digest, str):
            return "fields"
        try:
            content = base64.b64decode(encoded, validate=True)
        except (ValueError, TypeError):
            return "encoding"
        if len(content) > MAX_ARTIFACT_BYTES:
            return "size"
        size = record.get("artifact_size")
        if size is not None and str(size) != str(len(content)):
            return "size"
        if not hmac.compare_digest(hashlib.sha256(content).hexdigest(), digest):
            return "sha256"
        return None

    def _get_artifact(self, conn, session_key, envelope, seq, client_id, args):
        attempt = args.get("attempt", "")
        if not isinstance(attempt, str) or not 1 <= len(attempt) <= 64:
            self._error(conn, session_key, envelope, seq + 1, "artifact_invalid", "产物请求缺少执行轮次。")
            return
        path = self._artifact_path(envelope, client_id, attempt)
        record = None
        for delay in (0.0, *self.ARTIFACT_IO_RETRY_DELAYS):
            if delay:
                time.sleep(delay)
            try:
                with open(path, encoding="utf-8") as f:
                    record = json.load(f)
                break
            except FileNotFoundError:
                self._error(conn, session_key, envelope, seq + 1, "artifact_missing", "此轮次没有已交付产物。")
                return
            except (OSError, ValueError):
                record = None
        if record is None:
            self._error(conn, session_key, envelope, seq + 1, "artifact_unavailable", "暂时无法读取已交付产物。")
            return
        problem = self._verify_artifact_record(record)
        if problem is not None:
            self.state.audit({"event": "artifact_corrupt", "task": envelope.get("task_id", ""),
                              "attempt": attempt, "check": problem})
            self._error(conn, session_key, envelope, seq + 1, "artifact_corrupt",
                        "已交付产物校验失败，无法安全交付。")
            return
        self._send(conn, session_key, envelope, "cross_device_result", record, seq + 1)

    def _save_artifact(self, envelope, client_id, attempt_id, staging, output):
        # Open the fixed name relative to a directory descriptor. A symlink,
        # directory or FIFO supplied by the runner is never a delivery.
        directory = os.open(staging, os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            try:
                fd = os.open("delivery.bin", os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK,
                             dir_fd=directory)
            except FileNotFoundError:
                fd = None
            except OSError as e:
                raise ValueError("cannot open artifact") from e
            content = None
            if fd is not None:
                with os.fdopen(fd, "rb") as artifact:
                    info = os.fstat(artifact.fileno())
                    if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1:
                        raise ValueError("invalid artifact type")
                    content = artifact.read(MAX_ARTIFACT_BYTES + 1)
                if len(content) > MAX_ARTIFACT_BYTES:
                    raise ValueError("artifact too large")
        finally:
            os.close(directory)
        record = {"output": output, "artifact_present": "false"}
        if content is not None:
            record.update(artifact_present="true", artifact_b64=b64e(content),
                          artifact_sha256=hashlib.sha256(content).hexdigest(),
                          artifact_size=str(len(content)))
        path = self._artifact_path(envelope, client_id, attempt_id)
        last_error = None
        for delay in (0.0, *self.ARTIFACT_IO_RETRY_DELAYS):
            if delay:
                time.sleep(delay)
            try:
                self._write_artifact_record(path, record)
                last_error = None
                break
            except OSError as e:
                last_error = e
        if last_error is not None:
            raise last_error
        return record

    def _write_artifact_record(self, path, record) -> None:
        """Atomic, durable write; the stored record is re-read and verified."""
        os.makedirs(os.path.dirname(path), mode=0o700, exist_ok=True)
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8",
                                         dir=os.path.dirname(path), delete=False) as f:
            tmp = f.name
            try:
                json.dump(record, f)
                f.flush()
                os.fsync(f.fileno())
                os.replace(tmp, path)
            finally:
                if os.path.exists(tmp):
                    os.unlink(tmp)
        try:
            dir_fd = os.open(os.path.dirname(path), os.O_RDONLY)
            try:
                os.fsync(dir_fd)
            finally:
                os.close(dir_fd)
        except OSError:
            pass  # Directory fsync is not supported everywhere.
        with open(path, encoding="utf-8") as f:
            if json.load(f) != record:
                raise OSError("delivery record verification failed")

    def _was_control_stopped(self, task_id: str) -> bool:
        meta = self.task_meta.get(task_id, {})
        return bool(meta.get("control_stopped"))

    def _kill_process(self, task_id: str) -> None:
        with self.process_lock:
            proc = self.processes.get(task_id)
        if proc is not None and proc.poll() is None:
            try:
                # SIGTERM remains pending while a process is SIGSTOP'ed.
                # Kill the group without resuming paused user code.
                os.killpg(proc.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass

    # -- 控制 -------------------------------------------------------------------


    # -- Dead-attempt process cleanup ------------------------------------------

    def _kill_proc(self, proc) -> None:
        """Kill exactly this process group (never whatever now runs the task)."""
        if proc is not None and proc.poll() is None:
            try:
                os.killpg(proc.pid, signal.SIGKILL)
            except (ProcessLookupError, PermissionError):
                pass

    def _supersede_stale_process(self, task_id: str, reason: str) -> bool:
        """Kill the process of a dead attempt so it can never be resumed or
        keep running next to a newer attempt. Caller holds process_lock."""
        proc = self.processes.get(task_id)
        if proc is None:
            return False
        self.superseded_pids.add(proc.pid)
        self._kill_proc(proc)
        try:
            proc.wait(timeout=5)
        except subprocess.TimeoutExpired:
            pass
        self.processes.pop(task_id, None)
        self.process_attempts.pop(task_id, None)
        self.starting_tasks.discard(task_id)
        meta = self.task_meta.setdefault(task_id, {})
        meta["paused"] = False
        meta.pop("paused_attempt", None)
        self.state.audit({"event": "stale_attempt_killed", "task": task_id, "reason": reason})
        return True

    def _release_if_owned(self, task_id: str, proc) -> None:
        """Run-thread cleanup: only release bookkeeping this run still owns."""
        if self.processes.get(task_id) is proc:
            self.processes.pop(task_id, None)
            self.process_attempts.pop(task_id, None)
            self.starting_tasks.discard(task_id)

    def _do_control(self, conn, session_key, envelope, seq, task_id, argv, args=None) -> None:
        """argv = ["__control__", pause|resume|stop|change_goal, operationId, newGoal?]
        回执是 result 帧，output 为 JSON {"control":…,"confirmed":bool,"message":…}。"""
        if len(argv) < 3:
            self._error(conn, session_key, envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        "控制指令格式不对：需要操作与 operationId。")
            return
        action = argv[1]
        operation_id = argv[2]
        new_goal = argv[3] if len(argv) > 3 else ""
        if action not in ("pause", "resume", "stop", "change_goal"):
            self._error(conn, session_key, envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        f"不支持的控制操作：{action}。")
            return
        with self.process_lock:
            proc = self.processes.get(task_id)
            if action == "stop":
                self.task_meta.setdefault(task_id, {})["control_stopped"] = True
                self.revoked_tasks.add(task_id)
                self.state.save_json("stopped_tasks.json", sorted(self.revoked_tasks))
            if task_id in self.starting_tasks and proc is None:
                self._send(conn, session_key, envelope, "cross_device_result",
                           {"output": json.dumps({"control": action, "confirmed": False,
                                                  "message": "任务正在启动，请重试。"})}, seq + 1)
                return
            running = proc is not None and proc.poll() is None
            try:
                snap = json.loads((args or {}).get("control") or "{}")
            except (AttributeError, TypeError, ValueError):
                snap = {}
            # Newer Apps name the live attempt in the control snapshot. A
            # running process of any other attempt is a leftover of a dead
            # attempt: kill it instead of pausing or waking it (SIGCONT would
            # let it run next to the re-dispatched attempt).
            if (running and action in ("pause", "resume") and isinstance(snap, dict)
                    and "attempt" in snap
                    and self.process_attempts.get(task_id, "") != str(snap.get("attempt") or "")):
                self._supersede_stale_process(task_id, f"control_{action}")
                self._send(conn, session_key, envelope, "cross_device_result",
                           {"output": json.dumps({"control": action, "confirmed": True,
                                                  "message": "旧执行轮次已作废并终止，不会被继续。"},
                                                 ensure_ascii=False)}, seq + 1)
                return
            confirmed = True
            message = ""
            if action == "pause":
                if running:
                    assert proc is not None
                    try:
                        os.killpg(proc.pid, signal.SIGSTOP)
                        message = "远端执行已暂停。"
                    except (OSError, ProcessLookupError):
                        confirmed = False
                        message = "暂停失败：进程已不存在。"
                else:
                    message = "任务未在运行，无需暂停。"
            elif action == "resume":
                if running:
                    assert proc is not None
                    try:
                        os.killpg(proc.pid, signal.SIGCONT)
                        message = "远端执行已继续。"
                    except (OSError, ProcessLookupError):
                        confirmed = False
                        message = "继续失败：进程已不存在。"
                else:
                    message = "任务未在运行，无需继续。"
            elif action == "stop":
                if running:
                    assert proc is not None
                    self.task_meta.setdefault(task_id, {})["control_stopped"] = True
                    self._kill_process(task_id)
                    try:
                        proc.wait(timeout=5)
                        message = "远端执行已停止。"
                    except subprocess.TimeoutExpired:
                        confirmed = False
                        message = "执行进程尚未退出，请重试。"
                else:
                    message = "任务未在运行，无需停止。"
            else:  # change_goal
                if running:
                    self.task_meta.setdefault(task_id, {})["control_stopped"] = True
                    self._kill_process(task_id)
                    try:
                        proc.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        confirmed = False
                meta = self.task_meta.setdefault(task_id, {})
                meta["goal_version"] = int(meta.get("goal_version", 1)) + 1
                if new_goal:
                    meta["new_goal"] = new_goal
                message = f"目标已更新（goal_version={meta['goal_version']}），旧执行已停止，请按新目标重新派发。"
                self.state.audit({"event": "change_goal", "task": task_id,
                                  "operation": operation_id,
                                  "goal_version": meta["goal_version"]})
            if confirmed and action in ("pause", "resume"):
                meta = self.task_meta.setdefault(task_id, {})
                meta["paused"] = action == "pause"
                if action == "pause":
                    meta["paused_attempt"] = self.process_attempts.get(task_id, "")
                else:
                    meta.pop("paused_attempt", None)
                if self.turn_reporter is not None and running:
                    self.turn_reporter.on_paused_changed(
                        task_id,
                        paused=(action == "pause"),
                        message=message,
                    )
            result = {"control": action, "confirmed": confirmed, "message": message}
        self._send(conn, session_key, envelope, "cross_device_result",
                   {"output": json.dumps(result, ensure_ascii=False)}, seq + 1)


def _credential_error_message(code: str) -> str:
    return {
        ERR_INVALID_CREDENTIAL: "任务连接凭证无效，请重新下达任务。",
        ERR_EXPIRED_CREDENTIAL: "任务连接已过期，请重新下达任务。",
        ERR_REVOKED_CREDENTIAL: "凭证已被收回：任务已结束或设备授权已被收回。",
        ERR_WRONG_TASK: "连接凭证不属于本任务，请重新下达任务。",
        ERR_WRONG_TARGET: "连接凭证不属于本设备，请重新选择设备。",
        ERR_WRONG_FOLDER: "连接凭证不允许访问该项目文件夹。",
        ERR_STALE_GOAL_VERSION: "凭证已过期（目标已变更）：任务目标已更新，请重新发起任务",
        ERR_STALE_EPOCH: "凭证已过期（授权已变更）：授权版本已更新，请重新发起任务",
    }.get(code, "跨设备调用失败：请稍后重试。")


# --------------------------------------------------------------------------
# TCP 服务
# --------------------------------------------------------------------------

class ThreadedHandServer(socketserver.ThreadingMixIn, socketserver.TCPServer):
    daemon_threads = True
    allow_reuse_address = True

    def __init__(self, server_address, handler_class, hand_server: HandServer):
        self.hand_server = hand_server
        super().__init__(server_address, handler_class)


class HandConnectionHandler(socketserver.BaseRequestHandler):
    def handle(self) -> None:
        self.server.hand_server.handle_connection(self.request, self.client_address)


def serve(
    state_dir: str,
    device_id: str,
    display_name: str,
    host: str,
    port: int,
    *,
    platform_url: str = "",
    device_token: str = "",
    platform_ca_cert: str = "",
    turn_heartbeat_interval: float = DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
    allow_insecure_turn_report_http: bool = False,
    probe_interval: float = DEFAULT_PROBE_INTERVAL_SECONDS,
    acp_registry_path: str = "",
    discovery_port: int | None = HAND_DISCOVERY_PORT,
    advertise_host: str = "",
    public_host: str = "",
    show_pairing_qr: bool = True,
) -> None:
    hand = HandServer(
        state_dir,
        device_id,
        display_name,
        port,
        probe_interval=probe_interval,
        acp_registry_path=acp_registry_path or None,
    )
    hand.discovery.start()
    lan_responder: HandDiscoveryResponder | None = None
    if discovery_port is not None:
        try:
            lan_responder = HandDiscoveryResponder(
                device_id=hand.device_id,
                display_name=hand.display_name,
                hand_port=port,
                fingerprint=hand.fingerprint(),
                host="0.0.0.0" if host in ("", "0.0.0.0") else host,
                port=discovery_port,
                advertise_host=advertise_host,
            )
            lan_responder.start()
        except OSError as exc:
            lan_responder = None
            hand.state.audit({"event": "lan_discovery_unavailable", "error": str(exc)[:200]})
    if platform_url and device_token:
        hand.turn_reporter = HandTurnReporter.from_endpoint(
            state_dir=hand.state.dir,
            device_id=hand.device_id,
            device_name=hand.display_name,
            platform_url=platform_url,
            device_token=device_token,
            agents_provider=hand.agents,
            audit_fn=hand.state.audit,
            ca_cert_path=platform_ca_cert or None,
            allow_insecure_http=allow_insecure_turn_report_http,
            heartbeat_interval=turn_heartbeat_interval,
        )
        hand.turn_reporter.start()
    try:
        with ThreadedHandServer((host, port), HandConnectionHandler, hand) as server:
            print(f"hand server listening on {host}:{port} device={device_id}", flush=True)
            print(f"fingerprint: {hand.fingerprint()}", flush=True)
            print(f"state dir: {hand.state.dir}", flush=True)
            if lan_responder is not None:
                print(f"lan discovery enabled: udp/{lan_responder.port}", flush=True)
            print(
                f"agent discovery enabled: interval={probe_interval}s discovered={len(hand.agents())}",
                flush=True,
            )
            if hand.turn_reporter is not None:
                print(
                    f"turn reporter enabled: interval={turn_heartbeat_interval}s",
                    flush=True,
                )
            if show_pairing_qr:
                try:
                    pair_info = hand.pairing_link(host=advertise_host or host, public_host=public_host)
                    print(
                        f"pairing code: {pair_info['code']} (expires in {pair_info['expires_in']}s)",
                        flush=True,
                    )
                    print(f"pairing link: {pair_info['pairing_link']}", flush=True)
                    print(render_qr_terminal(pair_info["pairing_link"]), flush=True)
                except Exception as exc:
                    print(f"pairing qr unavailable: {exc}", flush=True)
            try:
                server.serve_forever()
            except KeyboardInterrupt:
                pass
    finally:
        if lan_responder is not None:
            lan_responder.stop()
        if hand.turn_reporter is not None:
            hand.turn_reporter.stop()
        hand.discovery.stop()


# --------------------------------------------------------------------------
# CLI
# --------------------------------------------------------------------------

def default_agents_path(state_dir: str) -> str:
    return os.path.join(os.path.expanduser(state_dir), "agents.json")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="WhereverCode V5 remote Hand server")
    parser.add_argument("--state-dir", default="~/.wherevercode/hand-server")
    parser.add_argument("--device-id", default=socket.gethostname())
    parser.add_argument("--display-name", default=socket.gethostname())
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT)
    parser.add_argument(
        "--platform-url",
        default=os.environ.get("WHEREVERCODE_PLATFORM_URL", ""),
        help="平台基地址或轮次状态接收端完整 HTTPS URL（也可用环境变量 WHEREVERCODE_PLATFORM_URL）",
    )
    parser.add_argument(
        "--device-token",
        default=os.environ.get("WHEREVERCODE_DEVICE_TOKEN", ""),
        help="设备上报令牌（也可用环境变量 WHEREVERCODE_DEVICE_TOKEN）",
    )
    parser.add_argument(
        "--platform-ca-cert",
        default=os.environ.get("WHEREVERCODE_PLATFORM_CA_CERT", ""),
        help="平台自签 TLS CA 证书路径（自托管 HTTPS 演练用）",
    )
    parser.add_argument(
        "--turn-heartbeat-interval",
        type=float,
        default=DEFAULT_HEARTBEAT_INTERVAL_SECONDS,
        help="轮次状态心跳上报周期（秒，默认 30）",
    )
    parser.add_argument(
        "--allow-insecure-turn-report-http",
        action="store_true",
        help="仅允许环回地址（127.0.0.1/localhost）走明文 HTTP，供本地测试用",
    )
    parser.add_argument(
        "--probe-interval",
        type=float,
        default=float(os.environ.get("WHEREVERCODE_PROBE_INTERVAL", DEFAULT_PROBE_INTERVAL_SECONDS)),
        help="本机 Agent 周期探测间隔（秒，默认 60）",
    )
    parser.add_argument(
        "--acp-registry",
        default=os.environ.get("WHEREVERCODE_ACP_REGISTRY", ""),
        help="官方 ACP Registry JSON 文件路径（默认消费内置标准种子或 state-dir/acp_registry.json）",
    )
    sub = parser.add_subparsers(dest="command")

    sub.add_parser("serve", help="启动 Hand 服务")
    sub.add_parser("fingerprint", help="打印服务端公钥指纹（SHA-256）")
    pair_code_cmd = sub.add_parser("pair-code", help="查看或刷新 6 位一次性配对码及配对二维码/链接")
    pair_code_cmd.add_argument("--rotate", action="store_true", help="强制刷新新的 6 位配对码并解除锁定")
    pair_code_cmd.add_argument("--revoke", action="store_true", help="撤销当前配对码")
    pair_code_cmd.add_argument("--advertise-host", default="", help="配对链接中对外通告的 IP/主机名")
    pair_code_cmd.add_argument("--public-host", default="", help="可选公网直连地址")
    pair_code_cmd.add_argument("--json", action="store_true", help="以 JSON 格式输出")
    pair_qr_cmd = sub.add_parser("pair-qr", help="生成零摩擦配对二维码与配对链接")
    pair_qr_cmd.add_argument("--rotate", action="store_true", help="强制刷新新的 6 位配对码")
    pair_qr_cmd.add_argument("--advertise-host", default="", help="配对链接中对外通告的 IP/主机名")
    pair_qr_cmd.add_argument("--public-host", default="", help="可选公网直连地址")
    pair_qr_cmd.add_argument("--link-only", action="store_true", help="只输出配对链接（不打印二维码）")
    pair_qr_cmd.add_argument("--json", action="store_true", help="以 JSON 格式输出")
    sub.add_parser("pair-list", help="列出已记录的客户端配对")
    approve = sub.add_parser("pair-approve", help="批准一个待配对的客户端")
    approve.add_argument("device_id")
    revoke = sub.add_parser("pair-revoke", help="撤销一个客户端的配对")
    revoke.add_argument("device_id")
    grant = sub.add_parser("grant", help="授权某 agent 访问某文件夹")
    grant.add_argument("agent_id")
    grant.add_argument("folder")
    sub.add_parser("agents", help="动态探测并列出已注册的 agent 及其可用性")
    sub.add_parser("discover", help="立即执行一次本机 CLI Agent 探测并输出完整状态")
    health_cmd = sub.add_parser("health", help="对运行中的 Hand 服务执行应用层探活检查")
    health_cmd.add_argument("--target-host", default="127.0.0.1")
    health_cmd.add_argument("--timeout", type=float, default=5.0)
    sub.add_parser("init-agents", help="写入默认 agents.json（example-agent）")
    sub.add_parser("doctor", help="一键自检：服务探活、指纹、配对状态、Agent 探测")

    args = parser.parse_args(argv)
    if args.command == "health":
        try:
            reply = probe_hand_health(args.target_host, args.port, timeout=args.timeout)
            print(json.dumps(reply, ensure_ascii=False))
            return 0
        except Exception as exc:
            print(f"health check failed: {exc}", file=sys.stderr)
            return 1

    hand = HandServer(
        args.state_dir,
        args.device_id,
        args.display_name,
        args.port,
        probe_interval=args.probe_interval,
        acp_registry_path=args.acp_registry or None,
    )

    if args.command in (None, "serve"):
        serve(
            args.state_dir,
            args.device_id,
            args.display_name,
            args.host,
            args.port,
            platform_url=args.platform_url,
            device_token=args.device_token,
            platform_ca_cert=args.platform_ca_cert,
            turn_heartbeat_interval=args.turn_heartbeat_interval,
            allow_insecure_turn_report_http=args.allow_insecure_turn_report_http,
            probe_interval=args.probe_interval,
            acp_registry_path=args.acp_registry,
        )
        return 0
    if args.command == "doctor":
        checks = []
        try:
            reply = probe_hand_health("127.0.0.1", args.port, timeout=3.0)
            checks.append(("服务探活", True, str(reply.get("type", "ok"))))
        except Exception as exc:
            checks.append(("服务探活", False, f"{exc}（服务没在跑？运行 wc-hand serve）"))
        checks.append(("指纹", True, hand.fingerprint()))
        info = hand.get_pair_code_info()
        checks.append(("配对码", bool(info.get("valid")), "有效" if info.get("valid") else "无有效码，运行 wc-hand pair-code --rotate"))
        try:
            agents = hand.agents()
            names = [a.get("agent_id") or a.get("id", "?") for a in agents] if isinstance(agents, list) else list(agents)
            checks.append(("Agent 探测", bool(names), ", ".join(names) or "未探测到 Agent"))
        except Exception as exc:
            checks.append(("Agent 探测", False, str(exc)))
        ok_all = True
        for name, ok, detail in checks:
            ok_all = ok_all and ok
            print(f"{'✅' if ok else '❌'} {name}: {detail}")
        return 0 if ok_all else 1
    if args.command == "fingerprint":
        print(hand.fingerprint())
        return 0
    if args.command == "pair-code":
        if args.revoke:
            hand.revoke_pair_code()
            print("已撤销当前配对码。")
            return 0
        info = hand.pairing_link(
            host=args.advertise_host or args.host,
            public_host=args.public_host,
            rotate=args.rotate,
        )
        if args.json:
            print(json.dumps(info, ensure_ascii=False, indent=2))
            return 0
        print(f"配对码: {info['code']}（有效期剩余 {info['expires_in']} 秒）")
        print(f"指纹: {info['fingerprint']}")
        print(f"配对链接: {info['pairing_link']}")
        print(render_qr_terminal(info["pairing_link"]))
        return 0
    if args.command == "pair-qr":
        info = hand.pairing_link(
            host=args.advertise_host or args.host,
            public_host=args.public_host,
            rotate=args.rotate,
        )
        if args.json:
            print(json.dumps(info, ensure_ascii=False, indent=2))
            return 0
        if args.link_only:
            print(info["pairing_link"])
            return 0
        print(f"设备: {info['display_name']} ({info['device_id']})")
        print(f"地址: {info['host']}:{info['port']}")
        print(f"配对码: {info['code']}（有效期剩余 {info['expires_in']} 秒）")
        print(f"配对链接: {info['pairing_link']}")
        print(render_qr_terminal(info["pairing_link"]))
        return 0
    if args.command == "pair-list":
        clients = hand.state.load_json("paired_clients.json", {})
        print(json.dumps(clients, ensure_ascii=False, indent=2))
        return 0
    if args.command == "pair-approve":
        with hand.state.lock:
            clients = hand.state.load_json("paired_clients.json", {})
            entry = clients.get(args.device_id)
            if entry is None:
                print(f"未知设备：{args.device_id}（先让 App 发一次 hello）", file=sys.stderr)
                return 1
            entry["status"] = "APPROVED"
            hand.state.save_json("paired_clients.json", clients)
        print(f"已批准：{args.device_id}")
        return 0
    if args.command == "pair-revoke":
        with hand.state.lock:
            clients = hand.state.load_json("paired_clients.json", {})
            entry = clients.get(args.device_id)
            if entry is None:
                print(f"未知设备：{args.device_id}", file=sys.stderr)
                return 1
            entry["status"] = "REVOKED"
            hand.state.save_json("paired_clients.json", clients)
        print(f"已撤销：{args.device_id}")
        return 0
    if args.command == "grant":
        with hand.state.lock:
            auth = hand.state.load_json("auth.json", {})
            folders = auth.setdefault(args.agent_id, [])
            if args.folder not in folders:
                folders.append(args.folder)
            hand.state.save_json("auth.json", auth)
        print(f"已授权：{args.agent_id} → {args.folder}")
        return 0
    if args.command == "agents":
        hand.discovery.probe_all()
        print(json.dumps(hand.agents(), ensure_ascii=False, indent=2))
        return 0
    if args.command == "discover":
        probes = hand.discovery.probe_all()
        print(json.dumps(probes, ensure_ascii=False, indent=2))
        return 0
    if args.command == "init-agents":
        path = default_agents_path(args.state_dir)
        if os.path.exists(path):
            print(f"agents.json 已存在：{path}（不覆盖）")
            return 0
        default = {
            "example-agent": {
                "display_name": "Example Agent",
                "kind": "agent",
                "capabilities": ["dev"],
                "folder": "/workspace/example-project",
                "command": ["/workspace/example-project/run-grok.sh", "{prompt}"],
                "env": {},
            }
        }
        hand.state.save_json("agents.json", default)
        print(f"已写入默认 agents.json：{path}")
        return 0
    parser.print_help()
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
