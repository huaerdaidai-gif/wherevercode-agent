#!/usr/bin/env python3
"""WhereverCode 远程 Hand 服务端（阶段 B，VPS 侧最小实现）。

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
  记为 PENDING（只存公钥，不执行）。两种方式批准：
  (1) App 内配对：用户在 App 里核对服务端指纹一致后，填入 6 位
      配对码（安装时已显示，或在服务端跑 `hand_server.py pair-code`
      查看），App 发密封 cross_device_pair_confirm，服务端验码通过
      即 APPROVED；码错 5 次锁定该设备 1 小时（防暴力破解）。
  (2) 服务端命令行：`hand_server.py pair-approve <device-id>`。
  之后该设备的密封调用才会被受理。未配对设备的密封调用
  一律以 cross_device_not_authorized 拒绝（配对确认帧除外）。
  hello 回包带 client_status（本机在该 Hand 上的批准状态），
  App 由此显示“对方待批准”，不再靠猜。

局域网发现（mDNS）：Hand 启动后以 stdlib 最小实现广播
  `_wherevercode._tcp`（PTR/SRV/TXT/A），App 的 NsdManager
  发现即列出；广播失败不影响主服务（记日志继续跑）。

授权（auth.json）：agent_id → 允许访问的文件夹列表；或字典形
  {"folders": […], "authorized_project_folders": […]}，后者是
  逐项授权的项目文件夹（任务/项目定工作目录，见
  authorize_project_folder 密封动作）。
  凭证的 folder 必须在该 agent 的授权列表里（词法归一化后比较），
  否则 wrong_folder。run 只允许注册在 agents.json 里的 agent
  命令（argv[0] == "agent"，argv[1] 为 agent_id），或控制命令
  （argv[0] == "__control__"）。不接受任意 shell 命令。

状态文件（--state-dir，默认 ~/.wherevercode/hand-server）：
  server_key.json  服务端 X25519 密钥对（0600 权限，首次启动生成）
  paired_clients.json  device_id → {public_key_b64, status, added_at}
  auth.json        agent_id → [folder, …] 或
                    {folders:[…], authorized_project_folders:[…]}
  agents.json      agent_id → {display_name, kind, capabilities,
                    folder, command:[…], env:{…}}
  tasks.json       task_id → {goal_version, epoch, agent_id, folder}
  audit.jsonl      审计日志（JSON 行，绝不写凭证、密钥与正文密钥）

依赖：Python 3.10+ 标准库 + cryptography（pip install cryptography）。
不依赖旧平台服务器/账号/数据库。

统一扩展注册表（2026-11-11，通用适配器）：
  七类扩展——adapter（Agent 适配器）、connector（连接器）、plugin
  （插件）、mcp（MCP 服务）、wakeup（唤醒机制）、protocol（通信协议）、
  brain（推理后端）——同走一套注册/发现/启用机制。核心代码不认识
  具体扩展，只认注册表：内置注册（本文件 BUILTIN_EXTENSIONS，纯数据）
  + 各设备 state-dir 下 extensions.json（用户自定义行，声明即注册，
  不改代码、不重启）。自定义行与内置行同等对待：注册、发现、启用
  三步全通；停用只改 enabled 标志，行保留；代码里没有任何自动清理
  自定义行的逻辑，部署也不会碰 extensions.json / agents.json / auth.json。
  Agent 通用适配器是注册表上第一个落地的扩展类型：已知 Agent 表
  就是 adapter 这一类的注册内容；hello 时自动发现（扫描已装 CLI）
  报出可用 Agent；通用 runner run_cli_agent() 一个函数跑任意 CLI，
  stdout 直接抓回，不再为每个 Agent 写 wrapper。
  App 自己也是注册表里一等的 Agent（adapter 行 wherevercode-agent，
  execution=internal）：id 取自 App 的 applicationId
  "wherevercode.agent"（AgentRecord id 形状不许点，点改横线，与仓库
  名同形），执行走 App 内任务引擎（BrainEngine + TaskScheduler +
  ChatTaskDispatcher + 泵），不是外部二进制；Hand 只实现 cli 执行器，
  internal 行在 Hand 上不执行、只登记（见 run_agent_entry）。
  App 作为 Agent 消费推理后端：brain 是独立一类扩展（使用者与后端
  的关系，不是同一回事）。大脑扫描 = 给 App 自己找推理后端，发现
  来源是 (a) App BrainConfig 里的 API Key 模型与会员、(b) Hand 发现
  的设备上已装已登录 CLI 的会员额度；绝不探沙箱目录——探沙箱目录找
  第三方 CLI 当成员是已删的错误方向（BrainBootstrap 的
  CLI_CANDIDATE_BINARIES + seedCliBinary），不是大脑扫描。
  MCP 是 protocol 的一种实现（与 direct-transport、WACF 并列），
  不是唯一协议；webhook 是 wakeup 的一种实现（与 polling 并列），
  按老项目两段式（webhook 只叫醒，执行走 MCP 领单）设计；A2A
  不引入（maintainer 已定），只是不把 MCP 写死成唯一协议。
"""

from __future__ import annotations

import argparse
import base64
import glob
from datetime import datetime, timezone
import hashlib
import hmac
import ipaddress
import json
import os
import queue
import re
import secrets
import shutil
import signal
import socket
import socketserver
import struct
import subprocess
import sys
import stat
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric.x25519 import (
    X25519PrivateKey,
    X25519PublicKey,
)
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

# Optional neighbours, imported independently: a standalone install may
# ship acp_client.py without hand_turn_reporter.py (or vice versa); one
# missing module must not disable the other (ACP discovery silently off
# meant ACP-only CLIs like opencode never appeared in hello).
try:
    from .hand_turn_reporter import DEFAULT_HEARTBEAT_INTERVAL_SECONDS, HandTurnReporter
except ImportError:
    try:
        from hand_turn_reporter import DEFAULT_HEARTBEAT_INTERVAL_SECONDS, HandTurnReporter
    except ImportError:
        DEFAULT_HEARTBEAT_INTERVAL_SECONDS = 30.0
        HandTurnReporter = None  # type: ignore
try:
    from .acp_client import (
        ACP_PROTOCOL_VERSION, AcpClient, AcpError, DEFAULT_ACP_REGISTRY,
        load_acp_registry_entries, probe_acp_initialize, resolve_acp_launch_spec,
    )
except ImportError:
    try:
        from acp_client import (
            ACP_PROTOCOL_VERSION, AcpClient, AcpError, DEFAULT_ACP_REGISTRY,
            load_acp_registry_entries, probe_acp_initialize, resolve_acp_launch_spec,
        )
    except ImportError:
        # Standalone bundled install: ACP discovery is unavailable until
        # acp_client.py sits beside this file; core Hand still runs.
        ACP_PROTOCOL_VERSION = 1
        AcpClient = None  # type: ignore
        class AcpError(RuntimeError):
            pass
        DEFAULT_ACP_REGISTRY = {"agents": []}
        def load_acp_registry_entries(*a, **k):
            return []
        def probe_acp_initialize(*a, **k):
            raise AcpError("acp_client.py not installed beside hand_server.py")
        def resolve_acp_launch_spec(*a, **k):
            return [], {}

VERSION = 1
HKDF_INFO = b"wherevercode-cross-device/v1"
CREDENTIAL_SIGNING_INFO = b"wherevercode-credential-signing/v1"
MAX_FRAME_BYTES = 4 * 1024 * 1024
MAX_TEXT_BYTES = 2 * 1024 * 1024
# Hand 自更新（2026-11-12，App 更新后自动同步已连接设备）：
# 更新文件大小上限 2MB（live 文件约 160KB，留足余量；过大拒绝，
# 防止误传/撑爆）。暂存、备份、看门狗文件都以 live 文件路径派生。
MAX_HAND_UPDATE_BYTES = 2 * 1024 * 1024
# acp_client.py 随 Hand 自更新同批下发时的大小上限（现约 39KB，同留余量）。
MAX_ACP_CLIENT_UPDATE_BYTES = 2 * 1024 * 1024


def hand_code_version() -> str:
    """Hand 代码版本 = 本文件内容 SHA-256 前 12 位。

    与 App 的 HandInstallBundle.versionOf() 同款定义，两边直接比：
    文件改了版本就变，不用手动维护版本号。算不到时返回 ""，
    调用方按“未知版本”处理（不把未知当成最新、也不当成落后）。
    """
    try:
        digest = hashlib.sha256()
        with open(os.path.realpath(__file__), "rb") as f:
            for chunk in iter(lambda: f.read(65536), b""):
                digest.update(chunk)
        return digest.hexdigest()[:12]
    except OSError:
        return ""


def acp_code_version(path: str | None = None) -> str:
    """acp_client.py 代码版本 = 文件内容 SHA-256 前 12 位（同 hand 口径）。

    默认取本文件同目录的 acp_client.py；文件不存在/读不到返回 ""，
    调用方按“未知/未装”处理，不把未知当成最新。
    """
    target = path or os.path.join(
        os.path.dirname(os.path.realpath(__file__)), "acp_client.py")
    try:
        digest = hashlib.sha256()
        with open(target, "rb") as f:
            for chunk in iter(lambda: f.read(65536), b""):
                digest.update(chunk)
        return digest.hexdigest()[:12]
    except OSError:
        return ""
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
PROBE_STATUS_INSTALLED_UNVERIFIED = "installed_unverified"
# 内置非 ACP 适配（真实 CLI、公开命令面；没装时探针如实 not_installed，
# 绝不显示可用。用户 non_acp_adapters.json / 环境变量同 id 可覆盖本表）。
# - aider：`aider --version` 探针；`aider --message <prompt>` 单条非交互
#   运行并退出（aider 官方 scripting 用法）；模型走 `--model <model>`。
#   aider 不在 ACP 注册表里，非 ACP 路径不与 ACP 席位重复。
# - ollama：`ollama --version` 探针；`ollama list` 列本地已拉模型；
#   `ollama run <model> <prompt>` 单条非交互运行。命令含 {model} 占位：
#   探不到已拉模型（未 pull / 服务没起）时不报可用（见 probe_adapter_agent）。
#   ollama 同样不在 ACP 注册表里。Copilot CLI 已有 ACP 注册
#   （github-copilot-cli / copilot --acp），不在此重复造非 ACP 席位。
DEFAULT_NON_ACP_ADAPTERS: dict[str, dict] = {
    "aider": {
        "display_name": "Aider",
        "kind": "cli",
        "capabilities": ["dev", "code", "agent"],
        "binary_names": ["aider"],
        # 非交互 fail-closed：关 shell 建议/URL 抓取/自动提交，绝不
        # --yes-always；stdin EOF 即使被 aider 当默认 yes，也无 shell
        # 建议可执行。env 双保险关 yes-always（用户配置/env 可覆盖）。
        "command": ["aider", "--no-suggest-shell-commands",
                    "--no-detect-urls", "--no-auto-commits",
                    "--message", "{prompt}"],
        "probe": {"args": ["--version"]},
        "model_flag": "--model",
        "env": {"AIDER_YES_ALWAYS": "false"},
        # 已装 != 可运行：无模型/凭证证据时只报 installed_unverified。
        "requires_runnable_evidence": True,
        "runnable_env": ["AIDER_MODEL", "OPENAI_API_KEY",
                         "ANTHROPIC_API_KEY", "GEMINI_API_KEY",
                         "OPENROUTER_API_KEY", "DEEPSEEK_API_KEY",
                         "GROQ_API_KEY", "MISTRAL_API_KEY"],
        "runnable_files": ["~/.aider.conf.yml", "~/.aider.conf.yaml"],
    },
    "ollama": {
        "display_name": "Ollama",
        "kind": "cli",
        "capabilities": ["chat", "code"],
        "binary_names": ["ollama"],
        "command": ["ollama", "run", "{model}", "{prompt}"],
        "probe": {"args": ["--version"], "models_args": ["list"]},
    },
}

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
ERR_EXECUTION_FAILED = "execution_failed"
ERR_DEVICE_REVOKED = "device_revoked"
ERR_REMOTE_CONTROLLED_STOP = "remote_controlled_stop"
ERR_AGENT_TIMEOUT = "agent_timeout"
ERR_PAIR_CODE_WRONG = "pair_code_wrong"
ERR_PAIR_CODE_EXPIRED = "pair_code_expired"
ERR_PAIR_CODE_CONSUMED = "pair_code_consumed"
ERR_PAIR_CODE_LOCKED = "pair_code_locked"
ERR_PAIR_REVOKED = "device_revoked"

# 配对码安全规范（2026-11-15 整改）：
# 1. 密码学安全随机生成的 6 位数字短码（secrets.randbelow）；
# 2. 默认 5 分钟有效，成功使用后立即作废（一次性）；刷新新码时旧码失效；
# 3. 连续输错 5 次临时锁定该设备 15 分钟（pair_attempts.json）；
# 4. 全部操作（生成/轮换/撤销/消费/失败/锁定）写入审计日志；
# 5. 设备身份使用持久化公钥指纹，不因刷新配对码而改变。
PAIR_CODE_LENGTH = 6
PAIR_CODE_TTL_SECONDS = 300
PAIR_CODE_MAX_FAILS = 5
PAIR_CODE_LOCK_SECONDS = 900

# mDNS 广播：局域网发现用的服务类型（与 App 侧 Discovery.SERVICE_TYPE 同款）。
MDNS_SERVICE_TYPE = "_wherevercode._tcp.local"
MDNS_GROUP = "224.0.0.251"
MDNS_PORT = 5353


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
    if shared == bytes(32):
        raise ValueError('all-zero shared secret rejected')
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


CONNECTION_INFO = b"wherevercode-hand-connection/v2"
SESSION_ID_BYTES = 16
CHALLENGE_BYTES = 32


def derive_connection_key(session_key: bytes, session_id: bytes,
                          transcript: bytes) -> bytes:
    """连接密钥（更正定版）：session_id+transcript 参与派生，跨连接隔离。

    同一对设备重连得到相同 session_key 时，随机 session_id 与绑定
    challenge 的 transcript 仍使连接密钥不同；旧连接帧在新连接下
    AEAD 必然失败，GCM 额度也不能靠换 session 重置同一把密钥。
    """
    if len(session_id) != SESSION_ID_BYTES or not transcript:
        raise ValueError("v2 connection key needs 16B session_id and transcript")
    salt = hashlib.sha256(session_id + transcript).digest()
    return hkdf_sha256(session_key, salt, CONNECTION_INFO, 32)


def derive_direction_key(connection_key: bytes, direction: str) -> bytes:
    """方向密钥隔离：h2c=hand->control，c2h=control->hand。

    输入是 derive_connection_key 的连接密钥，不是会话密钥。
    """
    if direction not in ("h2c", "c2h"):
        raise ValueError("bad direction")
    info = CONNECTION_INFO + b"/" + direction.encode()
    salt = hashlib.sha256(info).digest()
    return hkdf_sha256(connection_key, salt, info, 32)


def build_aad(session_id: bytes, device_id: str, direction: str, version: int, seq: int) -> bytes:
    parts = [session_id, device_id.encode(), direction.encode(), str(version).encode(), str(seq).encode()]
    return b"".join(len(x).to_bytes(2, "big") + x for x in parts)


def _v2_direction_key(session_key: bytes, direction: str,
                      session_id: bytes, transcript: bytes) -> bytes:
    return derive_direction_key(
        derive_connection_key(session_key, session_id, transcript), direction)


def seal_v2(session_key: bytes, plaintext: bytes, aad: bytes, direction: str,
            session_id: bytes = b"", transcript: bytes = b"",
            seq: int = 1, _nonce: bytes | None = None) -> bytes:
    """v2 帧（更正定版）：9B 头 [version=2][seq 8B BE] + 12B 随机
    nonce + AES-256-GCM 密文 + 16B tag。version/seq 同时进 AAD。

    AAD 由调用方按发送方 device 构造（build_aad）；额度按真实方向
    密钥计（SHA256(方向密钥) 为键），加密前同锁原子预留，超限
    fail closed。_nonce 仅供 golden vectors 复算，生产恒为 CSPRNG。
    """
    global _GCM_QUOTA
    if _GCM_QUOTA is None:
        _GCM_QUOTA = GcmQuota()
    if seq < 1:
        raise ValueError("v2 seq must be >= 1")
    direction_key = _v2_direction_key(session_key, direction, session_id, transcript)
    if not _GCM_QUOTA.reserve(len(plaintext), direction,
                              hashlib.sha256(direction_key).digest()):
        raise ValueError('gcm quota exceeded, rotate key')
    nonce = os.urandom(12) if _nonce is None else _nonce
    if len(nonce) != 12:
        raise ValueError("v2 nonce must be 12 bytes")
    header = bytes([2]) + seq.to_bytes(8, "big")
    return header + nonce + AESGCM(direction_key).encrypt(nonce, plaintext, aad)


def parse_v2_header(sealed: bytes) -> int:
    """解析 9B 帧头并返回 seq；version!=2 或帧太短直接拒绝，不回退 v1。"""
    if len(sealed) < 9 + 12 + 16:
        raise ValueError("v2 sealed blob too short")
    if sealed[0] != 2:
        raise ValueError("unsupported seal version in frame header")
    seq = int.from_bytes(sealed[1:9], "big")
    if seq < 1:
        raise ValueError("bad v2 seq in frame header")
    return seq


def open_sealed_v2(session_key: bytes, sealed: bytes, aad: bytes, direction: str,
                   session_id: bytes = b"", transcript: bytes = b"",
                   expected_seq: int | None = None) -> bytes:
    seq = parse_v2_header(sealed)
    if expected_seq is not None and seq != expected_seq:
        raise ValueError("v2 frame seq mismatch")
    nonce, ciphertext = sealed[9:21], sealed[21:]
    direction_key = _v2_direction_key(session_key, direction, session_id, transcript)
    return AESGCM(direction_key).decrypt(nonce, ciphertext, aad)


class ReplayGuard:
    """每会话每方向单调序号：同锁检查推进，最大前跳 1024，重复/倒退/
    乱序（seq<=已见最大值）一律拒绝。条目数有界，防长跑内存增长。"""
    def __init__(self):
        import threading
        self._lock = threading.Lock()
        self._last = {}
    def check_and_advance(self, session_id: bytes, direction: str, seq: int) -> bool:
        with self._lock:
            key = (session_id, direction)
            last = self._last.get(key, 0)
            if seq <= last or seq - last > 1024:
                return False
            self._last[key] = seq
            while len(self._last) > 8192:
                self._last.pop(next(iter(self._last)))
            return True


def build_transcript(device_a: str, device_b: str, pub_a: bytes, pub_b: bytes, session_id: bytes, version: int, role: str, challenge: bytes) -> bytes:
    parts = [device_a.encode(), device_b.encode(), hashlib.sha256(pub_a).digest(), hashlib.sha256(pub_b).digest(), session_id, str(version).encode(), role.encode(), challenge]
    return b"".join(len(x).to_bytes(2, "big") + x for x in parts)


SEAL_VERSION = 2  # v2=9B帧头+发送方AAD+连接密钥隔离+重放（更正定版）


def allow_v1_compat() -> bool:
    """v1 兼容显式开关：双密钥窗口内默认开，窗口到期置 0 拒绝旧客户端。

    只影响 hello 未声明 seal_version 或声明为 1 的旧客户端；声明 v2
    的连接永不降级（见 _handle_connection 协商与 open_sealed_any）。
    """
    return os.environ.get("WHEREVERCODE_HAND_ALLOW_V1", "1").strip().lower() \
        not in ("0", "false", "no", "off")


def parse_seal_version(hello: dict):
    """hello seal_version 严格解析：只接受 JSON 整数 1/2。

    缺失字段 = 旧客户端，按 v1 兼容路径返回 1。显式字段类型错误
    （bool/float/string/null 等）或未知整数一律返回 None 拒绝连接，
    绝不把 true 当 1、2.0 当 2，也绝不把类型错误当 v1 兼容降级。
    """
    if "seal_version" not in hello:
        return 1
    value = hello["seal_version"]
    if type(value) is int and value in (1, 2):
        return value
    return None


def seal_negotiated(session_key: bytes, plaintext: bytes, peer_version: int, session_id: bytes, device_id: str, direction: str, seq: int, transcript: bytes = b"") -> bytes:
    """device_id 一律发送方（outbound=自己）。未知版本拒绝，不降级。"""
    if type(peer_version) is not int:
        raise ValueError(f"unknown seal_version: {peer_version!r}")
    if peer_version == 2:
        return seal_v2(session_key, plaintext, build_aad(session_id, device_id, direction, 2, seq), direction,
                       session_id=session_id, transcript=transcript, seq=seq)
    if peer_version == 1:
        return seal(session_key, plaintext)
    raise ValueError(f"unknown seal_version: {peer_version}")


_REPLAY_GUARD = ReplayGuard() if 'ReplayGuard' in globals() else None


def open_sealed_any(session_key: bytes, sealed: bytes, session_id: bytes = b"", device_id: str = "", direction: str = "c2h", seq: int = 0, guard='default', seal_version: int = 1, transcript: bytes = b"") -> bytes:
    """主链路解密：显式版本分支，禁止异常触发降级。v2 失败即拒绝。

    v2 必须带真实 session_id（16B）/device_id（发送方）/direction/
    seq/transcript（hello 协商产生，见 _handle_connection）：缺任一
    直接拒绝。9B 帧头 version 必须为 2、帧头 seq 必须等于 seq。
    重放检查在 AEAD 验证通过之后、返回明文（即任何副作用）之前
    同锁推进，未认证的帧烧不掉序号。
    """
    if type(seal_version) is not int:
        raise ValueError(f"unknown seal_version: {seal_version!r}")
    if seal_version == 2:
        if len(session_id) != SESSION_ID_BYTES or not device_id \
                or direction not in ("h2c", "c2h") or seq < 1 or not transcript:
            raise ValueError("v2 frame missing session/device/direction/seq/transcript")
        pt = open_sealed_v2(session_key, sealed, build_aad(session_id, device_id, direction, 2, seq), direction,
                            session_id=session_id, transcript=transcript, expected_seq=seq)
        g = _REPLAY_GUARD if guard == 'default' else guard
        if g is None or not g.check_and_advance(session_id, direction, seq):
            raise ValueError("replay rejected")
        return pt
    if seal_version == 1:
        return open_sealed(session_key, sealed)
    raise ValueError(f"unknown seal_version: {seal_version}")


class RevocationGuard:
    """撤销线性化：撤销与执行决策同锁。线性化点是 execute_if_allowed
    在锁内判定未撤销的那一刻：撤销在此之前完成则 fn 绝不运行；在此
    之后撤销，执行已先行线性化（长任务不持锁阻塞撤销，靠 stop 控制
    调用终止，审计记录已发生的动作）。fn 开头应再复查落盘状态，
    覆盖 CLI 跨进程撤销。
    """
    def __init__(self):
        import threading
        self._lock = threading.RLock()
        self._revoked = set()
    def revoke(self, device_id: str) -> None:
        with self._lock:
            self._revoked.add(device_id)
    def clear(self, device_id: str) -> None:
        """重新配对批准后解除撤销（与 revoke 同锁线性化）。"""
        with self._lock:
            self._revoked.discard(device_id)
    def is_revoked(self, device_id: str) -> bool:
        with self._lock:
            return device_id in self._revoked
    def execute_if_allowed(self, device_id: str, fn):
        with self._lock:
            if device_id in self._revoked:
                return None
        return fn()


_GCM_QUOTA = None


class GcmQuota:
    """GCM 额度原子预留：按真实方向密钥独立计数（key_id=
    SHA256(方向密钥)，方向密钥由连接密钥派生、每连接必换），
    2^36 字节或 2^32 次先到者 fail closed 强制重握手。额度对应
    真实密钥生命周期：换 session 必换密钥，不能重置同一把密钥的
    计数；h2c 用满不误伤 c2h。
    """
    def __init__(self, max_bytes=1 << 36, max_calls=1 << 32):
        import threading
        self._lock = threading.Lock()
        self._usage: dict[tuple[bytes, str], list[int]] = {}
        self.max_bytes = max_bytes; self.max_calls = max_calls
    def reserve(self, nbytes: int, direction: str = "h2c",
                key_id: bytes = b"") -> bool:
        if direction not in ("h2c", "c2h"):
            return False
        with self._lock:
            key = (bytes(key_id), direction)
            used_bytes, used_calls = self._usage.get(key, (0, 0))
            if used_bytes + nbytes > self.max_bytes or used_calls + 1 > self.max_calls:
                return False
            self._usage[key] = [used_bytes + nbytes, used_calls + 1]
            return True
    def usage(self, direction: str = "h2c", key_id: bytes = b"") -> tuple[int, int]:
        with self._lock:
            used = self._usage.get((bytes(key_id), direction), (0, 0))
            return used[0], used[1]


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


def read_frame_with_prefix(conn: socket.socket, prefix: bytes, timeout: float) -> bytes:
    conn.settimeout(timeout)
    header = prefix
    while len(header) < 4:
        chunk = conn.recv(4 - len(header))
        if not chunk:
            raise ConnectionError("connection closed while reading frame header")
        header += chunk
    length = int.from_bytes(header[:4], "big")
    if length <= 0 or length > MAX_FRAME_BYTES:
        raise ValueError(f"frame length out of range: {length}")
    payload = header[4:]
    while len(payload) < length:
        chunk = conn.recv(min(65536, length - len(payload)))
        if not chunk:
            raise ConnectionError("connection closed while reading frame")
        payload += chunk
    return payload[:length]


def write_frame(conn: socket.socket, payload: bytes) -> None:
    if len(payload) > MAX_FRAME_BYTES:
        raise ValueError("frame too large")
    conn.sendall(len(payload).to_bytes(4, "big") + payload)

# --------------------------------------------------------------------------
# WebSocket 事件流（2026-11-11 控制台 WebSocket，控制台实时推送的服务端一半）
# --------------------------------------------------------------------------
# 零新依赖：Python 标准库自己实现最小 WebSocket 服务端（握手 + 帧
# 编解码）。服务端只发 text 帧（JSON，不掩码）、ping/pong、close；
# 读客户端帧要处理掩码、分片、ping→pong；单条消息上限 1MB。
# 事件信封（定死，App 侧按这个接）：
#   {"v":1,"type":"event","event":"<名>","ts":<unix 秒>,
#    "device_id":"<Hand 设备 id>","data":{...}}

WS_MAGIC_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
WS_TOKEN_TTL_SECONDS = 120
WS_MAX_MESSAGE_BYTES = 1024 * 1024
WS_PING_INTERVAL_SECONDS = 30.0
WS_QUEUE_MAX = 100

WS_OP_CONTINUATION = 0x0
WS_OP_TEXT = 0x1
WS_OP_BINARY = 0x2
WS_OP_CLOSE = 0x8
WS_OP_PING = 0x9
WS_OP_PONG = 0xA


class WsClosed(Exception):
    """对端已关闭 WebSocket 连接（收到 close 帧或连接断开）。"""


class _WsSubscriber:
    """一个 WS 订阅者：有界队列，上限 WS_QUEUE_MAX 条；满了丢最旧的，
    慢订阅者绝不能堵住 Agent 执行（offer 永不阻塞）。"""

    def __init__(self, client_id: str) -> None:
        self.client_id = client_id
        self.queue: queue.Queue = queue.Queue(maxsize=WS_QUEUE_MAX)

    def offer(self, payload: bytes) -> None:
        try:
            self.queue.put_nowait(payload)
        except queue.Full:
            try:
                self.queue.get_nowait()
            except queue.Empty:
                return
            try:
                self.queue.put_nowait(payload)
            except queue.Full:
                pass


def ws_compute_accept(key: str) -> str:
    digest = hashlib.sha1((key + WS_MAGIC_GUID).encode("ascii")).digest()
    return base64.b64encode(digest).decode("ascii")


def ws_encode_frame(payload: bytes, opcode: int = WS_OP_TEXT) -> bytes:
    header = bytes([0x80 | (opcode & 0x0F)])
    n = len(payload)
    if n < 126:
        header += bytes([n])
    elif n < 65536:
        header += bytes([126]) + n.to_bytes(2, "big")
    else:
        header += bytes([127]) + n.to_bytes(8, "big")
    return header + payload


def _ws_recv_exact(conn: socket.socket, n: int, timeout: float) -> bytes:
    conn.settimeout(timeout)
    buf = b""
    while len(buf) < n:
        chunk = conn.recv(n - len(buf))
        if not chunk:
            raise WsClosed("connection closed while reading websocket frame")
        buf += chunk
    return buf


def ws_read_message(conn: socket.socket, timeout: float = 5.0) -> tuple[int, bytes]:
    """读一条完整客户端消息：处理掩码、分片；ping 当场回 pong；
    收到 close 帧时回一个 close 帧再抛 WsClosed。返回 (opcode, payload)，
    opcode 只会是 TEXT 或 BINARY。单条消息超过上限抛 ValueError。"""
    fragments: list[bytes] = []
    message_opcode: int | None = None
    while True:
        head = _ws_recv_exact(conn, 2, timeout)
        b1, b2 = head[0], head[1]
        fin = bool(b1 & 0x80)
        opcode = b1 & 0x0F
        masked = bool(b2 & 0x80)
        length = b2 & 0x7F
        if length == 126:
            length = int.from_bytes(_ws_recv_exact(conn, 2, timeout), "big")
        elif length == 127:
            length = int.from_bytes(_ws_recv_exact(conn, 8, timeout), "big")
        if length > WS_MAX_MESSAGE_BYTES:
            raise ValueError("websocket message too large")
        mask = _ws_recv_exact(conn, 4, timeout) if masked else b""
        payload = _ws_recv_exact(conn, length, timeout) if length else b""
        if masked:
            payload = bytes(byte ^ mask[i % 4] for i, byte in enumerate(payload))
        if opcode == WS_OP_PING:
            conn.sendall(ws_encode_frame(payload, WS_OP_PONG))
            continue
        if opcode == WS_OP_PONG:
            continue
        if opcode == WS_OP_CLOSE:
            try:
                conn.sendall(ws_encode_frame(payload, WS_OP_CLOSE))
            except OSError:
                pass
            raise WsClosed("close frame received")
        if opcode in (WS_OP_TEXT, WS_OP_BINARY):
            if message_opcode is not None:
                raise ValueError("unexpected data frame during fragmentation")
            message_opcode = opcode
            fragments = [payload]
        elif opcode == WS_OP_CONTINUATION:
            if message_opcode is None:
                raise ValueError("continuation without start")
            fragments.append(payload)
        else:
            raise ValueError(f"unknown websocket opcode: {opcode}")
        if fin:
            total = sum(len(f) for f in fragments)
            if total > WS_MAX_MESSAGE_BYTES:
                raise ValueError("websocket message too large")
            assert message_opcode is not None
            return message_opcode, b"".join(fragments)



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


def is_folder_authorized(folder: str, authorized_folders: list[str]) -> bool:
    """校验目标目录是否在授权范围内（严格门禁：精确匹配或授权目录下的子项目目录；越权与逃逸一律拒绝）。"""
    if not isinstance(folder, str) or not folder:
        return False
    target = os.path.realpath(folder)
    if not target or target == "/" or not os.path.isdir(target):
        return False
    for grant in authorized_folders:
        if not isinstance(grant, str) or not grant:
            continue
        base = os.path.realpath(grant)
        if not base or base == "/" or not os.path.isdir(base):
            continue
        if target == base or target.startswith(base + os.sep):
            return True
    return False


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
    if not is_folder_authorized(expected_folder, authorized_folders):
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




# --- ACP agent discovery (merged from server copy; single Hand implementation) ---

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


_GIT_REPOS_CACHE: dict[str, tuple[float, list[dict]]] = {}
_GIT_REPOS_CACHE_LOCK = threading.Lock()
_GIT_REPOS_CACHE_TTL_SECONDS = 60.0


def git_repos_for_folder(folder: str) -> list[dict]:
    """Read a folder's git checkout info (branch + 12-char commit).

    Read-only `git rev-parse`; not a repo / no git / timeout / any
    error returns [] (unknown), never fabricated branch/commit.

    2026-12-15 handshake fix: this runs synchronously while building
    the hello reply, and the App hello timeout is 5 seconds. The old
    implementation ran git twice per agent with a 5s timeout each --
    in proot/Termux-like environments where git startup is slow, one
    hello could block past the App timeout and surface as a failed
    handshake; the watchdog health probe could likewise false-positive
    and restart Hand in a loop. Now branch+commit are read from .git
    files directly (no subprocess at all) and cached 60s.
    """
    if not folder or not os.path.isdir(folder):
        return []
    now = time.time()
    with _GIT_REPOS_CACHE_LOCK:
        cached = _GIT_REPOS_CACHE.get(folder)
        if cached is not None and now - cached[0] < _GIT_REPOS_CACHE_TTL_SECONDS:
            return [dict(r) for r in cached[1]]
    repos: list[dict] = []
    try:
        info = _git_head_info(folder)
        if info is not None:
            branch, commit = info
            repos = [{"path": folder, "branch": branch, "commit": commit[:12]}]
    except Exception:
        repos = []
    with _GIT_REPOS_CACHE_LOCK:
        _GIT_REPOS_CACHE[folder] = (now, [dict(r) for r in repos])
    return repos

def _git_head_info(folder: str) -> tuple[str, str] | None:
    """(branch, full commit sha) by reading .git files directly.

    No git subprocess: hello must never wait on git startup (slow in
    proot/Termux). Walks up from folder to find .git (dir, or file
    with `gitdir: <path>` for worktrees/submodules), reads HEAD,
    resolves the ref file or packed-refs. Detached HEAD reports
    branch "HEAD", matching `git rev-parse --abbrev-ref HEAD`.
    Returns None when not a repo / unreadable -- never fabricated.
    """
    current = os.path.abspath(folder)
    git_dir = None
    while True:
        candidate = os.path.join(current, ".git")
        if os.path.isdir(candidate):
            git_dir = candidate
            break
        if os.path.isfile(candidate):
            with open(candidate, "r", encoding="utf-8", errors="replace") as f:
                first = f.readline().strip()
            if first.startswith("gitdir:"):
                target = first[len("gitdir:"):].strip()
                git_dir = target if os.path.isabs(target) else os.path.normpath(
                    os.path.join(current, target))
                break
            return None
        parent = os.path.dirname(current)
        if parent == current:
            return None
        current = parent
    # Worktrees keep HEAD in the per-worktree gitdir but refs in the
    # common dir named by the `commondir` file.
    common_dir = git_dir
    commondir_file = os.path.join(git_dir, "commondir")
    if os.path.isfile(commondir_file):
        with open(commondir_file, "r", encoding="utf-8", errors="replace") as f:
            target = f.read().strip()
        if target:
            common_dir = target if os.path.isabs(target) else os.path.normpath(
                os.path.join(git_dir, target))
    with open(os.path.join(git_dir, "HEAD"), "r", encoding="utf-8",
              errors="replace") as f:
        head = f.read().strip()
    if not head.startswith("ref:"):
        # Detached HEAD: the file holds the commit sha itself.
        return ("HEAD", head) if len(head) >= 12 else None
    ref = head[len("ref:"):].strip()
    branch = ref[len("refs/heads/"):] if ref.startswith("refs/heads/") else ref
    ref_path = os.path.join(common_dir, *ref.split("/"))
    if os.path.isfile(ref_path):
        with open(ref_path, "r", encoding="utf-8", errors="replace") as f:
            sha = f.read().strip()
        return (branch, sha) if len(sha) >= 12 else None
    packed = os.path.join(common_dir, "packed-refs")
    if os.path.isfile(packed):
        with open(packed, "r", encoding="utf-8", errors="replace") as f:
            for line in f:
                line = line.strip()
                if not line or line.startswith("#") or line.startswith("^"):
                    continue
                sha, _, name = line.partition(" ")
                if name.strip() == ref and len(sha) >= 12:
                    return (branch, sha)
    return None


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
        "/usr/bin",
        "/bin",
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



def _acp_model_state(payload: dict | None) -> tuple[list[dict], str | None]:
    """Parse ACP model state from session/new (or a session/update).

    Standard shapes, all optional per agent:
    - {"models": {"availableModels": [{"modelId","name"}], "currentModelId"}}
    - {"configOptions": [{"id"/"category": "model", "currentValue",
       "options": [{"value","name"}]}]}
    - update {"sessionUpdate": "current_model_update", "currentModelId"}
    Returns ([{"modelId","name"}], current_model_id_or_None). Unknown or
    malformed shapes yield ([], None): never invent a model list.
    """
    if not isinstance(payload, dict):
        return [], None
    models: list[dict] = []
    current: str | None = None

    def _add(model_id, name=None):
        mid = str(model_id or "").strip()
        if mid and all(m["modelId"] != mid for m in models):
            models.append({"modelId": mid, "name": str(name or mid).strip() or mid})

    raw_models = payload.get("models")
    if isinstance(raw_models, dict):
        for item in raw_models.get("availableModels") or []:
            if isinstance(item, dict):
                _add(item.get("modelId") or item.get("id"), item.get("name"))
            else:
                _add(item)
        cur = str(raw_models.get("currentModelId") or "").strip()
        if cur:
            current = cur
    for opt in payload.get("configOptions") or []:
        if not isinstance(opt, dict):
            continue
        if str(opt.get("category") or "") != "model" and str(opt.get("id") or "") != "model":
            continue
        for item in opt.get("options") or []:
            if isinstance(item, dict):
                _add(item.get("value") or item.get("modelId") or item.get("id"),
                     item.get("name"))
            else:
                _add(item)
        cur = str(opt.get("currentValue") or "").strip()
        if cur:
            current = cur
    update = payload.get("update") if isinstance(payload.get("update"), dict) else payload
    if isinstance(update, dict) and str(update.get("sessionUpdate") or "") == "current_model_update":
        cur = str(update.get("currentModelId") or "").strip()
        if cur:
            current = cur
    # currentModelId 只表示当前模型状态，不是可选清单：清单只能来自
    # availableModels / model configOptions 的 options。current-only
    # 时返回空清单，双端据此不展示选择器，不伪造完整目录。
    return models, current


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
        "requires_runnable_evidence": bool(
            cfg.get("requires_runnable_evidence")),
        "runnable_env": list(cfg.get("runnable_env") or []),
        "runnable_files": list(cfg.get("runnable_files") or []),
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
                "acp_models": [],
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
                    "acp_models": list(prev.get("acp_models") or []),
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
        known_models = list(prev.get("acp_models") or [])
        selected_model = prev.get("selected_model")
        model_attempted_at = float(prev.get("acp_model_probe_attempted_at") or 0)
        if not known_models and now - model_attempted_at >= 3600.0:
            model_attempted_at = now
            try:
                learned, learned_current = self._probe_acp_session_models(launch_argv, run_env)
            except Exception:
                # 模型探测失败隔离：不影响 initialize 已证明的可用性。
                learned, learned_current = [], None
            if learned:
                known_models = learned
            if learned_current:
                selected_model = learned_current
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
            "models": [m["modelId"] for m in known_models],
            "acp_models": known_models,
            "selected_model": selected_model,
            "acp_model_probe_attempted_at": model_attempted_at,
            "model_probe_source": "acp-session" if known_models else "acp",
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
                    "acp_models": list(prev.get("acp_models") or []),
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

        if "{model}" in spec_obj.get("command", []) and not model_info.get("selected_model"):
            # 命令必须带模型名（如 ollama run <model>）：CLI 装了但探不到
            # 已拉模型/服务没起时如实不可用，不许显示可用却跑不起来。
            record = {
                "agent_id": agent_id,
                "display_name": spec_obj.get("display_name", agent_id),
                "kind": spec_obj.get("kind", "cli"),
                "protocol": "adapter",
                "capabilities": list(spec_obj.get("capabilities", ["dev"])),
                "binary": binary,
                "launch_argv": [],
                "extra_env": dict(spec_obj.get("env") or {}),
                "installed": True,
                "available": False,
                "version": version,
                "previous_version": prev_version if version_changed else prev.get("previous_version"),
                "probe_status": PROBE_STATUS_TRANSIENT_FAILURE,
                "probe_reason": "CLI 已装，但未探到可用模型（命令需要模型名，如 ollama 需先 pull 模型且服务在跑），暂不可用",
                "probed_at": now_iso,
                "probed_at_ts": now,
                "probe_attempts": attempts,
                "consecutive_transient_failures": int(prev.get("consecutive_transient_failures", 0)) + 1,
                "models": list(model_info.get("models") or []),
                "selected_model": None,
                "model_probe_source": model_info.get("model_probe_source", "none"),
            }
            self._save_record(agent_id, record, prev)
            return record

        if spec_obj.get("requires_runnable_evidence"):
            evidence = bool(model_info.get("selected_model")) or any(
                str(run_env.get(k) or "").strip()
                for k in spec_obj.get("runnable_env") or []) or any(
                os.path.isfile(os.path.expanduser(str(f)))
                for f in spec_obj.get("runnable_files") or [])
            if not evidence:
                record = {
                    "agent_id": agent_id,
                    "display_name": spec_obj.get("display_name", agent_id),
                    "kind": spec_obj.get("kind", "cli"),
                    "protocol": "adapter",
                    "capabilities": list(spec_obj.get("capabilities", ["dev"])),
                    "binary": binary,
                    "launch_argv": [],
                    "extra_env": dict(spec_obj.get("env") or {}),
                    "installed": True,
                    "available": False,
                    "version": version,
                    "previous_version": prev_version if version_changed else prev.get("previous_version"),
                    "probe_status": PROBE_STATUS_INSTALLED_UNVERIFIED,
                    "probe_reason": "已安装、运行能力未验证：未探到模型或凭证证据（配置模型/API key 后自动复探）",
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


    def note_acp_models(self, agent_id: str, models: list[dict],
                        current: str | None) -> None:
        """Cache ACP session model state into the discovery record so
        hello can offer the picker before the next turn. No-op when the
        agent has no record yet or nothing was learned."""
        if not models and not current:
            return
        with self._lock:
            prev = dict(self._records.get(agent_id) or {})
            if not prev:
                return
            record = dict(prev)
            if models:
                record["acp_models"] = list(models)
                record["models"] = [m["modelId"] for m in models]
            if current:
                record["selected_model"] = current
            record["model_probe_source"] = "acp-session"
            self._records[agent_id] = record
            self.state.save_json("discovered_agents.json", self._records)

    def _probe_acp_session_models(self, launch_argv, run_env):
        """One throwaway ACP session to learn the model list.

        Only called when no models are known yet and throttled by the
        caller; failures return ([], None) and never affect agent
        availability (initialize already proved the agent works).
        """
        if AcpClient is None:
            return [], None
        client = AcpClient(launch_argv, cwd=os.path.expanduser("~"), env=run_env)
        session_id = None
        try:
            init = client.initialize(timeout=min(15.0, self.probe_timeout + 7.0))
            auth_methods = init.get("authMethods") if isinstance(init, dict) else None
            if auth_methods:
                first = auth_methods[0] if isinstance(auth_methods[0], dict) else {}
                if first.get("id"):
                    client.authenticate(str(first["id"]), timeout=30.0)
            sess = client.session_new(cwd=os.path.expanduser("~"), timeout=30.0)
            if isinstance(sess, dict):
                session_id = str(sess.get("sessionId") or "").strip() or None
            return _acp_model_state(sess)
        except Exception:
            return [], None
        finally:
            # 临时会话显式清理：协议支持 session/close 就先关会话，
            # 清理失败不影响探测结果，最后总关客户端进程。
            if session_id:
                try:
                    close_session = getattr(client, "session_close", None)
                    if callable(close_session):
                        close_session(session_id, timeout=5.0)
                except Exception:
                    pass
            try:
                client.close()
            except Exception:
                pass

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
        if "{model}" in cmd:
            if not selected_model:
                # 占位模型名没着落（如 ollama 未探到已拉模型）：不拼
                # 半截命令，调用方按不可用处理。
                return []
            cmd = [part.replace("{model}", selected_model) for part in cmd]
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


def running_hand_mismatch(port: int, own_fingerprint: str, timeout: float = 2.0) -> dict | None:
    """端口上正在跑的 Hand 若不是本 state_dir 的实例，返回其 health 信息。

    同一台机器装两份 Hand（例如 Termux 本体一份、proot 容器一份）时，
    两份 state_dir 不同、密钥不同，却抢同一个端口：先绑上的那份对外
    应答，后装的那份绑不上。此时在后装环境里 pair-code --rotate 生成
    的码属于后装实例，App 连的却是先跑实例，填码必然被拒（指纹也对
    不上）。调用方据此明确警告，而不是让用户对着「握手失败」猜。
    端口没人跑、或跑的正是本实例时返回 None。旧版 Hand 的 health
    回包没有 fingerprint 字段：只要端口有人应答且无法证明是本实例，
    同样按不一致返回（device_id 可能相同，fingerprint 为空）。"""
    try:
        reply = probe_hand_health("127.0.0.1", port, timeout=timeout)
    except Exception:
        return None
    if str(reply.get("fingerprint", "")).lower() == own_fingerprint.lower():
        return None
    return reply


def warn_if_running_hand_mismatch(hand: "HandServer") -> None:
    mismatch = running_hand_mismatch(hand.port, hand.fingerprint())
    if mismatch is None:
        return
    print(
        "警告：端口 %d 上正在运行的是另一个 Hand 实例"
        "（device_id=%s fingerprint=%s），与本机状态目录的指纹 %s 不一致。"
        "上面这个配对码属于本状态目录，App 连到正在运行的那个实例时填此码"
        "会被拒绝。请先停掉另一个实例再重装，或到那个实例所在环境里"
        "运行 pair-code --rotate 生成配对码。"
        % (hand.port, mismatch.get("device_id", "?"),
           str(mismatch.get("fingerprint", ""))[:16] or "未知(旧版)",
           hand.fingerprint()[:16]),
        file=sys.stderr,
    )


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


class HandServer:
    def __init__(self, state_dir: str, device_id: str, display_name: str, port: int = DEFAULT_PORT,
                 turn_reporter=None, *, auto_discover: bool = False,
                 acp_registry=None, acp_registry_path: str | None = None,
                 non_acp_adapters: dict | None = None, discovery_specs: dict | None = None,
                 probe_interval: float = DEFAULT_PROBE_INTERVAL_SECONDS,
                 probe_timeout: float = DEFAULT_PROBE_TIMEOUT_SECONDS,
                 search_dirs: tuple[str, ...] = (), discovery_manager=None):
        self.state = StateStore(state_dir)
        self.device_id = device_id
        self.display_name = display_name
        self.port = port
        self.private_key, self.public_key = self._load_or_create_key()
        self.processes: dict[str, subprocess.Popen] = {}  # task_id → 进程
        self.process_lock = threading.RLock()
        # 统一对话：key -> (AcpClient, session_id, proc, last_used)
        # 仅 continuity=same 入缓存；independent 轮末即关。
        self.acp_conversations = {}
        self._acp_conversations_lock = threading.RLock()
        self._acp_key_locks = {}  # key -> [lock, refcount]
        self.acp_conversation_ttl_s = 1800.0
        self.acp_conversation_capacity = 8
        self.starting_tasks: set[str] = set()
        self.task_meta: dict[str, dict] = {}  # task_id → {goal_version, epoch}
        self.revoked_jtis: set[str] = set()
        self.revoked_tasks: set[str] = set(self.state.load_json("stopped_tasks.json", []))
        # task_id -> attempt id of the process currently registered for it.
        self.process_attempts: dict[str, str] = {}
        # pids killed because their attempt was superseded (not a user stop).
        self.superseded_pids: set[int] = set()
        # 2026-11-11 控制台 WebSocket：事件订阅者集合与票据表。
        # 票据只放内存（token → {client_id, expires_at}），绝不落盘、
        # 绝不记日志；订阅者队列有界，慢订阅者不堵 Agent 执行。
        self.ws_subscribers: set[_WsSubscriber] = set()
        self.ws_subscribers_lock = threading.Lock()
        self.ws_tokens: dict[str, dict] = {}
        self.ws_tokens_lock = threading.Lock()
        self.started_at = time.time()
        self._pair_lock = threading.RLock()
        self._pair_failures: dict[str, list[float]] = {}
        self._pair_lockouts: dict[str, float] = {}
        # 原生 Hand 阶段1（muse2）：重放/撤销守卫真实实例化并接入主链路。
        # 撤销集合从 paired_clients.json 的 REVOKED 记录播种，重启不复活；
        # 执行前还会复查落盘状态（覆盖 CLI pair-revoke 跨进程撤销）。
        self.replay_guard = ReplayGuard()
        self.revocation_guard = RevocationGuard()
        try:
            for _cid, _entry in self.state.load_json("paired_clients.json", {}).items():
                if isinstance(_entry, dict) and _entry.get("status") == "REVOKED":
                    self.revocation_guard.revoke(_cid)
        except Exception:
            pass
        # 每连接密封上下文：id(conn) -> {session_id, seal_version, client_id}，
        # hello 协商时写入，_send/_open_client_frame 读取。
        self._seal_ctx_lock = threading.Lock()
        self._seal_ctx: dict[int, dict] = {}
        self.turn_reporter = turn_reporter
        self.discovery = discovery_manager if discovery_manager is not None else AgentDiscoveryManager(
            self.state, acp_registry=acp_registry, acp_registry_path=acp_registry_path,
            non_acp_adapters=non_acp_adapters, specs=discovery_specs,
            probe_interval=probe_interval, probe_timeout=probe_timeout, search_dirs=search_dirs)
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

    def nat_info(self) -> dict:
        nat_server = getattr(self, "nat_server", None)
        if nat_server is not None:
            return nat_server.info()
        return {"udp_port": self.port, "reflexive": "", "candidates": [], "relay": ""}

    # -- 配对码 ------------------------------------------------------------
    # 6 位数字短码：App 内配对的第二道验证（第一道是指纹核对）。
    # 2026-11-15 整改安全规范：
    # 1. 密码学安全随机生成（secrets.randbelow）；
    # 2. 默认 5 分钟有效，成功使用后立即作废（一次性）；刷新新码时旧码失效；
    # 3. 兼容升级：旧版长期静态配对码（缺少 expires_at）强制安全失效；
    # 4. 输错 5 次临时锁定该设备 15 分钟，所有尝试记录审计日志。

    def _load_pair_code_data(self) -> dict:
        path = os.path.join(self.state.dir, "pair_code.json")
        try:
            with open(path, "r", encoding="utf-8") as f:
                data = json.load(f)
            if not isinstance(data, dict):
                return {}
            # 兼容与安全检查：若缺少 expires_at 或 created_at（旧版长期配对码），一律视为已失效
            if "expires_at" not in data or "created_at" not in data:
                return {}
            return data
        except Exception:
            return {}

    def _save_pair_code_data(self, data: dict) -> None:
        path = os.path.join(self.state.dir, "pair_code.json")
        tmp = path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(data, f, ensure_ascii=False, indent=2)
        os.chmod(tmp, 0o600)
        os.replace(tmp, path)

    def rotate_pair_code(self) -> str:
        """密码学安全生成新一次性配对码（5 分钟有效），旧码立即作废。
        返回 6 位数字配对码。
        """
        code = f"{secrets.randbelow(1_000_000):06d}"
        now = int(time.time())
        expires_at = now + PAIR_CODE_TTL_SECONDS
        data = {
            "code": code,
            "created_at": now,
            "expires_at": expires_at,
            "consumed": False,
            "consumed_at": None,
            "consumed_by": None,
            "revoked": False,
            "revoked_at": None,
        }
        with self.state.lock:
            self._save_pair_code_data(data)
        self.state.audit({
            "event": "pair_code_rotated",
            "code_suffix": code[-2:],
            "expires_at": expires_at,
            "ttl": PAIR_CODE_TTL_SECONDS,
        })
        return code

    def revoke_pair_code(self) -> None:
        """撤销当前配对码（立即作废）。"""
        now = int(time.time())
        with self.state.lock:
            data = self._load_pair_code_data()
            if data:
                data["revoked"] = True
                data["revoked_at"] = now
                self._save_pair_code_data(data)
            else:
                self._save_pair_code_data({
                    "code": "",
                    "created_at": now,
                    "expires_at": 0,
                    "consumed": False,
                    "consumed_at": None,
                    "consumed_by": None,
                    "revoked": True,
                    "revoked_at": now,
                })
        self.state.audit({"event": "pair_code_revoked"})

    def get_pair_code_info(self) -> dict:
        """获取当前配对码状态详情：
        status: ACTIVE | EXPIRED | CONSUMED | REVOKED | NONE
        """
        now = int(time.time())
        with self.state.lock:
            data = self._load_pair_code_data()
        if not data:
            return {"status": "NONE", "code": "", "remaining_seconds": 0}
        code = str(data.get("code", "")).strip()
        if data.get("revoked"):
            return {"status": "REVOKED", "code": code, "remaining_seconds": 0}
        if data.get("consumed"):
            return {
                "status": "CONSUMED",
                "code": code,
                "consumed_by": data.get("consumed_by", ""),
                "consumed_at": data.get("consumed_at", 0),
                "remaining_seconds": 0,
            }
        expires_at = int(data.get("expires_at", 0) or 0)
        remaining = expires_at - now
        if remaining <= 0:
            return {"status": "EXPIRED", "code": code, "remaining_seconds": 0}
        return {
            "status": "ACTIVE",
            "code": code,
            "created_at": data.get("created_at", 0),
            "expires_at": expires_at,
            "remaining_seconds": remaining,
        }

    def get_or_create_pair_code(self) -> str:
        """取当前有效配对码；若无有效码（过期/已使用/撤销/旧版升级），自动生成新码。"""
        info = self.get_pair_code_info()
        if info["status"] == "ACTIVE":
            return info["code"]
        return self.rotate_pair_code()

    def check_pair_code(self, code: str, client_id: str) -> tuple[bool, str, str]:
        """校验配对码。返回 (是否通过, 错误码, 中文原因)。
        - 限流：错误 5 次锁定 15 分钟；
        - 时效：5 分钟有效，过期报 pair_code_expired；
        - 一次性：使用后立即作废，重复使用报 pair_code_consumed；
        - 审计：全部尝试记录审计日志。
        """
        now = int(time.time())
        clean_code = code.strip()

        with self.state.lock:
            # 1. 限流与锁定检查
            attempts = self.state.load_json("pair_attempts.json", {})
            entry = attempts.get(client_id) or {}
            locked_until = int(entry.get("locked_until", 0) or 0)
            if locked_until > now:
                remaining_lock = locked_until - now
                self.state.audit({
                    "event": "pair_code_locked_attempt",
                    "client": client_id,
                    "remaining_lock": remaining_lock,
                })
                return (
                    False,
                    ERR_PAIR_CODE_LOCKED,
                    f"配对尝试次数过多，设备已被临时锁定（剩余锁定时间 {remaining_lock} 秒）；如需立即解锁，请在目标机运行 wherevercode-hand pair-code --rotate",
                )

            # 2. 读取配对码数据
            data = self._load_pair_code_data()
            if not data or not data.get("code"):
                self.state.audit({"event": "pair_code_not_found", "client": client_id})
                return False, ERR_PAIR_CODE_EXPIRED, "目标机当前无有效配对码，请在目标机终端运行 wherevercode-hand pair-code --rotate 获取新码"

            expected_code = str(data.get("code", "")).strip()

            if data.get("revoked"):
                self.state.audit({"event": "pair_code_rejected_revoked", "client": client_id})
                return False, ERR_PAIR_CODE_EXPIRED, "配对码已被手动撤销作废，请在目标机运行 wherevercode-hand pair-code --rotate 重新生成"

            if data.get("consumed"):
                self.state.audit({"event": "pair_code_rejected_consumed", "client": client_id})
                return False, ERR_PAIR_CODE_CONSUMED, "该配对码已被其他设备配对使用并作废（一次性安全配对码），请在目标机运行 wherevercode-hand pair-code --rotate 重新生成"

            expires_at = int(data.get("expires_at", 0) or 0)
            if now > expires_at:
                self.state.audit({
                    "event": "pair_code_rejected_expired",
                    "client": client_id,
                    "expired_at": expires_at,
                    "now": now,
                })
                return False, ERR_PAIR_CODE_EXPIRED, "配对码已过期（超过 5 分钟有效时间），请在目标机运行 wherevercode-hand pair-code --rotate 获取新码"

            # 3. 校验码
            if hmac.compare_digest(clean_code, expected_code):
                # 成功：一次性配对码立即作废！
                data["consumed"] = True
                data["consumed_at"] = now
                data["consumed_by"] = client_id
                self._save_pair_code_data(data)
                attempts.pop(client_id, None)
                self.state.save_json("pair_attempts.json", attempts)
                self.state.audit({
                    "event": "pair_code_consumed_success",
                    "client": client_id,
                    "code_suffix": clean_code[-2:],
                })
                return True, "", ""

            # 4. 码错：记录失败次数
            fails = int(entry.get("fails", 0) or 0) + 1
            entry = {"fails": fails, "last_failed_at": now, "locked_until": 0}
            if fails >= PAIR_CODE_MAX_FAILS:
                locked_until = now + PAIR_CODE_LOCK_SECONDS
                entry["locked_until"] = locked_until
                attempts[client_id] = entry
                self.state.save_json("pair_attempts.json", attempts)
                self.state.audit({
                    "event": "pair_code_locked",
                    "client": client_id,
                    "fails": fails,
                    "locked_until": locked_until,
                })
                return (
                    False,
                    ERR_PAIR_CODE_LOCKED,
                    f"配对码连续输错 {fails} 次，已锁定 15 分钟；请在目标机运行 wherevercode-hand pair-code --rotate 解锁并生成新码",
                )

            attempts[client_id] = entry
            self.state.save_json("pair_attempts.json", attempts)
            remaining_attempts = PAIR_CODE_MAX_FAILS - fails
            self.state.audit({
                "event": "pair_code_failed",
                "client": client_id,
                "fails": fails,
                "remaining": remaining_attempts,
            })
            return (
                False,
                ERR_PAIR_CODE_WRONG,
                f"配对码不对（已错误 {fails} 次，剩余尝试次数：{remaining_attempts} 次）：请核对目标机终端输出的 6 位数字",
            )

    def provider_probes(self) -> list[dict]:
            """Return full probe records for all known CLI providers (including not_installed)."""
            snap = self.discovery.snapshot()
            return [snap[k] for k in sorted(snap.keys())]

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
                "expires_in": info.get("expires_in", info.get("remaining_seconds", 0)),
                "expires_at": int(info.get("expires_at", 0) or 0),
                "host": resolved_host,
                "port": self.port,
                "public_host": (public_host or "").strip(),
                "fingerprint": self.fingerprint(),
                "device_id": self.device_id,
                "display_name": self.display_name,
                "pairing_link": link,
            }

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
            self.revocation_guard.clear(device_id)

    def _acp_key_lock_acquire(self, key):
        with self._acp_conversations_lock:
            entry = self._acp_key_locks.setdefault(key, [threading.Lock(), 0])
            entry[1] += 1
            lock = entry[0]
        lock.acquire()
        return lock

    def _acp_key_lock_release(self, key, lock):
        lock.release()
        with self._acp_conversations_lock:
            entry = self._acp_key_locks.get(key)
            if entry is not None and entry[0] is lock:
                entry[1] -= 1
                if entry[1] <= 0:
                    self._acp_key_locks.pop(key, None)

    def _evict_acp_conversations(self, exclude=None):
        now = time.time()
        victims = []
        with self._acp_conversations_lock:
            for key, entry in list(self.acp_conversations.items()):
                if key == exclude or key in self._acp_key_locks:
                    continue
                if entry[2].poll() is not None or now - entry[3] > self.acp_conversation_ttl_s:
                    victims.append(self.acp_conversations.pop(key))
            while len(self.acp_conversations) > self.acp_conversation_capacity:
                idle = [(e[3], k) for k, e in self.acp_conversations.items()
                        if k != exclude and k not in self._acp_key_locks]
                if not idle:
                    break
                victims.append(self.acp_conversations.pop(min(idle)[1]))
        for entry in victims:
            try:
                entry[0].close()
            except Exception:
                pass

    def close_acp_conversations(self):
        with self._acp_conversations_lock:
            entries = list(self.acp_conversations.values())
            self.acp_conversations.clear()
        for entry in entries:
            try:
                entry[0].close()
            except Exception:
                pass

    def _do_run_acp(self, conn, session_key, envelope, seq, task_id,
                    run_agent_id, folder, prompt, command, env, timeout_s,
                    attempt_id, client_id, staging, conversation_id="",
                    conversation_continuity="", model_id="",
                    acp_options=None):
        cache_key = ((run_agent_id, folder, conversation_id)
                     if conversation_id and conversation_continuity == "same" else None)
        lock = self._acp_key_lock_acquire(cache_key) if cache_key else None
        try:
            self._evict_acp_conversations(exclude=cache_key)
            self._do_run_acp_inner(
                conn, session_key, envelope, seq, task_id, run_agent_id,
                folder, prompt, command, env, timeout_s, attempt_id,
                client_id, staging, cache_key=cache_key, model_id=model_id,
                acp_options=acp_options or {})
        finally:
            if lock is not None:
                self._acp_key_lock_release(cache_key, lock)
            self._evict_acp_conversations()

    def _validate_acp_options(self, acp_options, run_agent_id, client_id, folder):
        """Validate acp_options before any session work.

        Unknown session_op, lifecycle ops without session_id, bad
        permission_policy and unauthorized additionalDirectories are
        explicit errors -- never a silent fall-through to session/new
        or a silently dropped directory.
        Returns (op, op_explicit, session_id, policy, additional_dirs).
        """
        op_explicit = "session_op" in acp_options
        op = str(acp_options.get("session_op") or "new")
        src_id = str(acp_options.get("session_id") or "")
        if op not in ("new", "load", "resume", "fork", "list",
                      "close", "delete", "logout"):
            raise AcpError(f"unsupported ACP session_op: {op!r}")
        if op in ("load", "resume", "fork", "close", "delete") and not src_id:
            raise AcpError(f"ACP session_op {op!r} requires session_id")
        # Only a missing field defaults to "auto". An explicitly
        # provided value must be exactly "auto" or "deny": explicit
        # empty string / null / non-string is an error, never a
        # silent upgrade to the permissive default.
        if "permission_policy" not in acp_options:
            policy = "auto"
        else:
            policy = acp_options.get("permission_policy")
            if policy not in ("auto", "deny"):
                raise AcpError(
                    f"unsupported ACP permission_policy: {policy!r}")
        raw_additional = (acp_options.get("additional_directories")
                          or acp_options.get("additionalDirectories") or [])
        if not isinstance(raw_additional, list):
            raise AcpError("ACP additional_directories must be a list")
        additional_dirs = []
        grants = self.authorized_folders(run_agent_id, client_id) + [folder]
        for entry in raw_additional:
            entry = str(entry or "")
            if not entry or not is_folder_authorized(entry, grants):
                raise AcpError(
                    f"ACP additional directory not authorized: {entry!r}")
            additional_dirs.append(os.path.realpath(entry))
        return op, op_explicit, src_id, policy, additional_dirs

    def _do_run_acp_inner(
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
            cache_key=None,
            model_id: str = "",
            acp_options=None,
        ) -> None:
            """ACP turn; cache_key 非空（同一对话）复用会话，独立对话轮末释放。"""
            acp_options = acp_options or {}
            try:
                _validated = self._validate_acp_options(acp_options, run_agent_id, client_id, folder)
            except AcpError as exc:
                with self.process_lock:
                    self.starting_tasks.discard(task_id)
                if staging is not None:
                    staging.cleanup()
                self._error(conn, session_key, envelope, seq + 1, ERR_AGENT_NOT_FOUND, f"ACP 执行失败：{exc}"[:2000])
                return
            op, op_explicit, src_id, policy, additional_dirs = _validated
            with self._acp_conversations_lock:
                cached = self.acp_conversations.get(cache_key) if cache_key else None
            cached_model_state: dict = {}
            if cached is not None and cached[2].poll() is None:
                client, cached_session_id, proc = cached[0], cached[1], cached[2]
                if len(cached) > 4 and isinstance(cached[4], dict):
                    cached_model_state = dict(cached[4])
            else:
                if cached is not None:
                    with self._acp_conversations_lock:
                        self.acp_conversations.pop(cache_key, None)
                    cached[0].close()
                cached_session_id = ""
                client = AcpClient(command, cwd=folder, env=env, start_new_session=True)
                proc = None
            # Every turn re-applies this request's permission policy and
            # authorized roots, cached session or not: a cached client
            # must never keep a previous turn's policy.
            client.permission_policy = policy
            client.authorized_roots = list(additional_dirs)
            acp_meta: dict = {}
            session_id = ""
            try:
                if proc is None:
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
            turn_ok = False
            output_chunks: list[str] = []
            thought_chunks: list[str] = []
            deadline = time.time() + timeout_s
            try:
                if revoked_before_start:
                    raise AcpError("revoked before start")
                tmo = min(30.0, max(1.0, deadline - time.time()))
                if not cached_session_id:
                    init = client.initialize(timeout=min(15.0, max(1.0, deadline - time.time())))
                    auth_methods = init.get("authMethods") if isinstance(init, dict) else None
                    if auth_methods:
                        first = auth_methods[0] if isinstance(auth_methods[0], dict) else {}
                        if first.get("id"):
                            client.authenticate(str(first["id"]),
                                                timeout=min(30.0, max(1.0, deadline - time.time())))
                    acp_meta = {"agentCapabilities": init.get("agentCapabilities") or {},
                                "authMethods": init.get("authMethods") or []}
                # Lifecycle ops run even on a cached session; the cache
                # never bypasses them into a plain prompt.
                if op == "list":
                    listed = client.session_list(cwd=folder, timeout=tmo)
                    result = {"output": json.dumps(listed, ensure_ascii=False),
                              "acp": {**acp_meta, "sessions": listed.get("sessions") or []}}
                    turn_ok = True
                    self._send(conn, session_key, envelope,
                               "cross_device_result", result, next_seq)
                    return
                if op in ("close", "delete"):
                    getattr(client, f"session_{op}")(src_id, timeout=tmo)
                    if cache_key and src_id == cached_session_id:
                        with self._acp_conversations_lock:
                            self.acp_conversations.pop(cache_key, None)
                    result = {"output": f"ACP session {op} done: {src_id}",
                              "acp": {**acp_meta, "sessionId": src_id}}
                    turn_ok = True
                    self._send(conn, session_key, envelope,
                               "cross_device_result", result, next_seq)
                    return
                if op == "logout":
                    client.logout(timeout=tmo)
                    if cache_key:
                        with self._acp_conversations_lock:
                            self.acp_conversations.pop(cache_key, None)
                    result = {"output": "ACP logout done", "acp": acp_meta}
                    turn_ok = True
                    self._send(conn, session_key, envelope,
                               "cross_device_result", result, next_seq)
                    return
                if op in ("load", "resume", "fork"):
                    sess = getattr(client, f"session_{op}")(
                        src_id, cwd=folder, timeout=tmo, watch_conn=conn,
                        additional_directories=additional_dirs or None)
                    session_id = str(sess.get("sessionId") or src_id)
                elif op == "new" and (op_explicit or not cached_session_id):
                    sess = client.session_new(
                        cwd=folder, timeout=tmo, watch_conn=conn,
                        additional_directories=additional_dirs or None)
                    session_id = str(sess.get("sessionId") or "")
                else:
                    # Same-conversation turn without an explicit op:
                    # reuse the cached session (config below still runs).
                    sess = {}
                    session_id = cached_session_id
                if not session_id:
                    raise AcpError("ACP session establishment returned empty sessionId")
                acp_meta.update({
                    "sessionId": session_id,
                    "modes": sess.get("modes"),
                    "models": sess.get("models"),
                    "configOptions": sess.get("configOptions"),
                })
                # 通用模型切换：从会话回包学习可选清单与当前模型
                # （current-only 不转可选清单，见 _acp_model_state）。
                learned_models, learned_current = _acp_model_state(sess)
                if learned_models or learned_current:
                    cached_model_state = {
                        "models": learned_models or cached_model_state.get("models") or [],
                        "current": learned_current or cached_model_state.get("current"),
                    }
                    self.discovery.note_acp_models(
                        run_agent_id, cached_model_state["models"],
                        cached_model_state["current"])
                # Mode/model/config apply on every turn, cached or fresh.
                if acp_options.get("mode_id"):
                    client.session_set_mode(session_id, str(acp_options["mode_id"]),
                                            timeout=tmo)
                if acp_options.get("model_id"):
                    try:
                        client.session_set_config_option(
                            session_id, "model", str(acp_options["model_id"]), timeout=tmo)
                    except AcpError:
                        client.session_set_model(session_id,
                                                 str(acp_options["model_id"]), timeout=tmo)
                    cached_model_state["current"] = str(acp_options["model_id"])
                    self.discovery.note_acp_models(
                        run_agent_id, cached_model_state.get("models") or [],
                        cached_model_state["current"])
                else:
                    # App 单聊选模型走顶层 model_id：prompt 前调
                    # session/set_model，已是当前模型不重复调用，切换
                    # 失败明确报错，绝不静默用旧模型冒充已切换。
                    requested_model = str(model_id or "").strip()
                    if requested_model and requested_model != cached_model_state.get("current"):
                        try:
                            client.session_set_model(
                                session_id, requested_model,
                                timeout=min(15.0, max(1.0, deadline - time.time())))
                        except Exception as exc:
                            raise AcpError(
                                f"模型切换失败（{requested_model}）：{exc}") from exc
                        cached_model_state["current"] = requested_model
                        self.discovery.note_acp_models(
                            run_agent_id, cached_model_state.get("models") or [],
                            requested_model)
                for cfg_id, cfg_val in (acp_options.get("config_options") or {}).items():
                    client.session_set_config_option(session_id, str(cfg_id),
                                                     cfg_val, timeout=tmo)
                if cache_key:
                    with self._acp_conversations_lock:
                        self.acp_conversations[cache_key] = (
                            client, session_id, proc, time.time(),
                            dict(cached_model_state))

                def _on_update(text: str, _raw: dict) -> None:
                    nonlocal next_seq
                    _models, _current = _acp_model_state(_raw)
                    if _current:
                        cached_model_state["current"] = _current
                    if _models:
                        cached_model_state["models"] = _models
                    event = _raw.get("_acp_event") if isinstance(_raw, dict) else None
                    # ACP thought/reasoning is process, not reply body:
                    # tag it so both apps fold it into the process line
                    # and keep the body to the conclusion only.
                    kind = "thought" if _raw.get("updateKind") == "thought" else "message"
                    if text and kind == "thought":
                        thought_chunks.append(text)
                    elif text:
                        output_chunks.append(text)
                        if self.turn_reporter is not None:
                            self.turn_reporter.on_agent_output_line(run_agent_id, text)
                    if not text and not event:
                        return
                    args = {"message": text[-1000:], "kind": kind}
                    if isinstance(event, dict):
                        slim = {k: v for k, v in event.items() if k != "update"}
                        args["acp_event"] = json.dumps(slim, ensure_ascii=False)[:4000]
                    self._send(conn, session_key, envelope,
                               "cross_device_progress", args, next_seq)
                    next_seq += 1

                prompt_res = client.session_prompt(
                    session_id,
                    prompt,
                    prompt_blocks=acp_options.get("prompt_blocks") or None,
                    timeout=max(1.0, deadline - time.time()),
                    on_update=_on_update,
                    watch_conn=conn,
                )
                turn_ok = True
                final_output = prompt_res.get("output") or "".join(output_chunks)
                result = {"output": final_output[-MAX_OUTPUT_CHARS:],
                          "acp": {**(acp_meta if 'acp_meta' in locals() else {}),
                                  "sessionId": session_id,
                                  "stopReason": prompt_res.get("stopReason"),
                                  "usage": prompt_res.get("usage"),
                                  "events": [e for e in prompt_res.get("events", [])
                                             if e.get("kind") != "agent_message_chunk"][-50:]}}
                final_thought = prompt_res.get("thought") or "".join(thought_chunks)
                if final_thought:
                    result["thought"] = final_thought[-MAX_OUTPUT_CHARS:]
                if cached_model_state.get("models"):
                    result["acp_models_json"] = json.dumps(
                        cached_model_state["models"], ensure_ascii=False)
                if cached_model_state.get("current"):
                    result["acp_current_model"] = str(cached_model_state["current"])
                if staging is not None:
                    with self.process_lock:
                        if not self._was_control_stopped(task_id):
                            _model_fields = {k: result[k] for k in
                                ("acp_models_json", "acp_current_model",
                                 "thought") if k in result}
                        result = self._save_artifact(
                                envelope, client_id, attempt_id, staging.name, result["output"]
                            )
                        result.update(_model_fields)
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
                # 同一对话保留 ACP 进程/会话供下一轮；独立对话即关。
                with self._acp_conversations_lock:
                    cached_now = self.acp_conversations.get(cache_key) if cache_key else None
                    retain = bool(turn_ok and cache_key and cached_now is not None
                                  and cached_now[0] is client and proc.poll() is None)
                    if retain:
                        self.acp_conversations[cache_key] = (
                            client, cached_now[1], proc, time.time(),
                            dict(cached_model_state))
                    elif cache_key and cached_now is not None and cached_now[0] is client:
                        self.acp_conversations.pop(cache_key, None)
                if not retain:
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

    def agents(self) -> list[dict]:
        """hello 用的 Agent 列表：注册表（内置 + 自定义行）解析出的
        Agent + agents.json 里独有的遗留条目，合成一张表。
        字段形状与旧版完全兼容（agent_id、display_name、kind、
        capabilities、folder、available 一个不少），只加两个可选字段：
        source（builtin/custom/agents-json）与 discovered（二进制
        是否在本机找到）。自动发现的 Agent 在这里出现，不用改
        agents.json、不用重启。"""
        out = []
        seen: set[str] = set()
        resolved = resolve_adapters(self.state.dir, self.device_id)
        for agent_id, reg in resolved.items():
            if not reg["discovered"]:
                # 注册表里已知、但本机没装的 Agent 不进 hello（App 只需
                # 看到本机能用的）；完整已知表走 extensions / discover 查。
                continue
            cfg = self.agent_config(agent_id) or {}
            command = cfg.get("command", []) or reg["command"]
            available = bool(command) and os.path.exists(command[0])
            out.append({
                "agent_id": agent_id,
                "display_name": cfg.get("display_name", reg["display_name"]),
                "kind": cfg.get("kind", "agent"),
                "capabilities": cfg.get("capabilities", []),
                "folder": cfg.get("folder", reg["folder"]),
                "available": available,
                "source": reg["source"],
                "discovered": reg["discovered"],
                "repos": git_repos_for_folder(cfg.get("folder", reg["folder"])),
            })
            seen.add(agent_id)
        raw = self.state.load_json("agents.json", {})
        for agent_id, cfg in raw.items():
            if agent_id in seen or not isinstance(cfg, dict):
                continue
            command = cfg.get("command", [])
            available = bool(command) and os.path.exists(command[0])
            out.append({
                "agent_id": agent_id,
                "display_name": cfg.get("display_name", agent_id),
                "kind": cfg.get("kind", "agent"),
                "capabilities": cfg.get("capabilities", []),
                "folder": cfg.get("folder", ""),
                "available": available,
                "source": "agents-json",
                "discovered": available,
                "repos": git_repos_for_folder(cfg.get("folder", "")),
            })
        # ACP-discovered agents: merge probe fields into listed entries,
        # append the rest.
        try:
            for agent_id, probe in self.discovery.snapshot().items():
                if not probe.get("installed"):
                    continue
                if agent_id in seen:
                    for entry in out:
                        if entry["agent_id"] == agent_id:
                            entry.update({
                                "protocol": probe.get("protocol", "adapter"),
                                "binary": probe.get("binary"),
                                "version": probe.get("version"),
                                "probe_status": probe.get("probe_status"),
                                "probed_at": probe.get("probed_at"),
                                "models": list(probe.get("models") or []),
                                "acp_models": list(probe.get("acp_models") or []),
                                "selected_model": probe.get("selected_model"),
                                "model_probe_source": probe.get("model_probe_source", "none"),
                                "previous_version": probe.get("previous_version"),
                                "probe_reason": probe.get("probe_reason"),
                                "source": "acp-registry" if probe.get("protocol") == "acp" else "non-acp-adapter",
                            })
                    continue
                out.append({
                    "agent_id": agent_id,
                    "display_name": probe.get("display_name", agent_id),
                    "kind": probe.get("kind", "cli"),
                    "protocol": probe.get("protocol", "adapter"),
                    "capabilities": list(probe.get("capabilities", ["dev"])),
                    "folder": os.path.expanduser("~"),
                    "available": bool(probe.get("available")),
                    "source": "acp-registry" if probe.get("protocol") == "acp" else "non-acp-adapter",
                    "discovered": True,
                    "binary": probe.get("binary"), "version": probe.get("version"),
                    "probe_status": probe.get("probe_status"),
                    "models": list(probe.get("models") or []),
                    "acp_models": list(probe.get("acp_models") or []),
                    "selected_model": probe.get("selected_model"),
                    "probed_at": probe.get("probed_at"),
                    "model_probe_source": probe.get("model_probe_source", "none"),
                    "previous_version": probe.get("previous_version"),
                    "probe_reason": probe.get("probe_reason"),
                    "repos": [],
                })
                seen.add(agent_id)
        except Exception:
            pass
        return out

    def agent_config(self, agent_id: str) -> dict | None:
        """解析后的 Agent 配置：注册表是“怎么跑”的事实来源
        （argv 模板 + 二进制解析 + 登录检查）；agents.json 是遗留
        的设备层覆盖，只覆盖 display_name/kind/capabilities/
        folder/env，以及注册表里没有的 Agent 的整条 command。
        注册表已有的 Agent，agents.json 里的 command 不再生效
        （避免 wrapper 脚本死灰复燃；冲突时记一条审计，不静默覆盖）。"""
        raw = self.state.load_json("agents.json", {})
        legacy = raw.get(agent_id) if isinstance(raw, dict) else None
        reg = resolve_adapters(self.state.dir, self.device_id).get(agent_id)
        cfg: dict = {}
        if reg is not None:
            cfg = {
                "display_name": reg["display_name"],
                "kind": reg.get("kind", "agent"),
                "execution": reg.get("execution", "cli"),
                "executor": reg.get("executor", ""),
                "capabilities": reg.get("capabilities", []),
                "folder": reg["folder"],
                "command": list(reg["command"]),
                "env": dict(reg.get("env", {}) or {}),
            }
        if isinstance(legacy, dict):
            for key in ("display_name", "kind", "capabilities", "folder", "env"):
                if legacy.get(key) not in (None, "", {}):
                    cfg[key] = legacy[key]
            if reg is None:
                if legacy.get("command"):
                    cfg["command"] = legacy["command"]
            elif legacy.get("command") and legacy["command"] != reg["command"]:
                self.state.audit({
                    "event": "legacy_command_ignored", "agent": agent_id,
                    "note": "agents.json command ignored; registry argv wins"})
        if cfg:
            probe = self.discovery.snapshot().get(agent_id)
            if probe and probe.get("installed"):
                cfg["protocol"] = probe.get("protocol", "adapter")
                cmd = self.discovery.build_command(agent_id, probe)
                if cmd:
                    cfg["command"] = cmd
                cfg["_discovered"] = True
                cfg["_selected_model"] = probe.get("selected_model")
            return cfg
        probe = self.discovery.snapshot().get(agent_id)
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
        raw_folders = []
        if isinstance(entry, list):
            raw_folders.extend(entry)
        elif isinstance(entry, dict):
            raw_folders.extend(entry.get("folders", []) or [])
            raw_folders.extend(entry.get("authorized_project_folders", []) or [])
        global_auth = auth.get("*", []) if isinstance(auth, dict) else []
        if isinstance(global_auth, list):
            raw_folders.extend(global_auth)
        elif isinstance(global_auth, dict):
            raw_folders.extend(global_auth.get("folders", []) or [])
            raw_folders.extend(global_auth.get("authorized_project_folders", []) or [])
        folders = list(raw_folders)
        reg = resolve_adapters(self.state.dir, self.device_id).get(agent_id)
        if reg is not None and reg.get("folder"):
            folders.append(reg["folder"])
        cfg_folder = (self.agent_config(agent_id) or {}).get("folder", "")
        if cfg_folder:
            folders.append(cfg_folder)
        if client_id:
            grants = self.state.load_json("project_grants.json", {})
            client_grants = grants.get(client_id, {})
            folders.extend(client_grants.get(agent_id, []) or [])
            folders.extend(client_grants.get("*", []) or [])
            all_grants = grants.get("*", {})
            folders.extend(all_grants.get(agent_id, []) or [])
        seen: set[str] = set()
        out: list[str] = []
        for folder in folders:
            if not isinstance(folder, str) or not folder:
                continue
            canon = canonical_folder(folder)
            if canon not in seen and os.path.isdir(canon):
                seen.add(canon)
                out.append(canon)
        return out

    # -- 配对 --------------------------------------------------------------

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

    def _set_seal_ctx(self, conn, session_id: bytes, seal_version: int,
                      client_id: str, transcript: bytes = b"") -> None:
        with self._seal_ctx_lock:
            self._seal_ctx[id(conn)] = {
                "session_id": session_id,
                "seal_version": seal_version,
                "client_id": client_id,
                "transcript": transcript,
            }

    def _get_seal_ctx(self, conn) -> dict:
        with self._seal_ctx_lock:
            return dict(self._seal_ctx.get(id(conn), {}))

    def _open_client_frame(self, conn, session_key: bytes, sealed: bytes,
                           client_id: str) -> bytes:
        """主链路解密入口：传 hello 协商出的真实 seal_version/session/
        transcript，direction 恒为 c2h，AAD device=发送方 client_id。
        每连接只收一帧密封请求，seq 恒为 1（9B 帧头与 AAD 双绑；
        信封内若带 seq 必须与之相等，解密后复查）。v2 时
        ReplayGuard 在返回明文前检查推进，重复帧在副作用前被拒。"""
        ctx = self._get_seal_ctx(conn)
        return open_sealed_any(
            session_key, sealed,
            session_id=ctx.get("session_id", b""),
            device_id=client_id,
            direction="c2h",
            seq=1,
            guard=self.replay_guard,
            seal_version=int(ctx.get("seal_version", 1)),
            transcript=ctx.get("transcript", b""),
        )

    def _revoked_for_execution(self, client_id: str) -> bool:
        """副作用前撤销复查：内存守卫 + 落盘状态双查（CLI 跨进程撤销
        只改文件，内存集合看不到）。入口 hello 已保证 APPROVED 才进
        主链路，这里只拦明确 REVOKED，不把无记录误判为撤销。"""
        if self.revocation_guard.is_revoked(client_id):
            return True
        return self.client_status(client_id) == "REVOKED"

    def _safe_hello_agents(self):
        try:
            return self.agents()
        except Exception:
            return []

    def _hello_agents_count(self) -> int:
        # Health probe must stay fast: count installed entries in the
        # discovery snapshot only, never run agents() (git subprocess)
        # synchronously, or a slow environment makes the watchdog
        # false-positive a hang and restart Hand in a loop.
        try:
            return sum(1 for r in self.discovery.snapshot().values() if r.get("installed"))
        except Exception:
            return 0

    def _safe_hello_probes(self):
        try:
            return self.provider_probes()
        except Exception:
            return []

    def _safe_hello_extensions(self):
        try:
            return registry_summary(self.state.dir, self.device_id)
        except Exception:
            return {}

    def handle_connection(self, conn: socket.socket, addr) -> None:
        enable_keepalive(conn)
        try:
            # 2026-11-11 控制台 WebSocket：同端口复用，先偷看前 4 字节。
            # 是 "GET " 走 WebSocket 路径，否则走原有密封协议（一字不动）。
            conn.settimeout(30)
            prefix = b""
            while len(prefix) < 4:
                chunk = conn.recv(4 - len(prefix))
                if not chunk:
                    return
                prefix += chunk
            if prefix.startswith(b"GET"):
                self._handle_websocket(conn, addr, prefix)
            else:
                self._handle_connection(conn, addr, prefix)
        except (ConnectionError, ValueError, OSError) as e:
            self.state.audit({"event": "connection_error", "from": str(addr), "error": str(e)[:200]})
        except Exception as e:  # 绝不让一个连接杀死服务进程
            self.state.audit({"event": "connection_error", "from": str(addr), "error": repr(e)[:200]})
        finally:
            try:
                conn.close()
            except OSError:
                pass

    def _handle_connection(self, conn: socket.socket, addr, prefix: bytes = b"") -> None:
        # 1. hello（明文 JSON，一帧来回，不执行）。
        hello_raw = read_frame_with_prefix(conn, prefix, timeout=30)
        try:
            hello = json.loads(hello_raw.decode("utf-8"))
        except Exception:
            return
        if hello.get("type") == "wherevercode_health" and hello.get("version") == VERSION:
            write_frame(conn, json.dumps({
                "type": "wherevercode_health_ok", "version": VERSION,
                "device_id": self.device_id, "pid": os.getpid(),
                "fingerprint": self.fingerprint(),
                "uptime_seconds": round(max(0.0, time.time() - getattr(self, "started_at", time.time())), 3),
                "agents_count": self._hello_agents_count(),
            }, ensure_ascii=False).encode("utf-8"))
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
        # 原生 Hand 密封 v2 更正定版：服务端随机 16B session_id；
        # 客户端声明 seal_version=2 必须带 32B challenge，否则拒绝
        # 连接、绝不静默降级 v1。未声明/声明 1 的旧客户端只在 v1
        # 兼容开关开启（双密钥窗口）时进入隔离的 v1 路径。transcript
        # 绑定双方 device/公钥指纹/session/challenge 并参与连接
        # 密钥派生（跨连接隔离）。
        client_seal_version = parse_seal_version(hello)
        if client_seal_version is None:
            return  # seal_version 类型错误/未知：拒绝，不当 v1 兼容
        try:
            challenge = b64d(str(hello.get("challenge_b64", "")))
        except Exception:
            challenge = b""
        if client_seal_version == 2:
            if len(challenge) != CHALLENGE_BYTES:
                return  # v2 无 32B challenge：拒绝，不降级
            seal_version = 2
        elif client_seal_version == 1:
            if not allow_v1_compat():
                return  # v1 窗口已关闭
            seal_version = 1
            if len(challenge) != CHALLENGE_BYTES:
                challenge = b""
        else:
            return  # 未知 seal_version：拒绝，不协商降级
        session_id = os.urandom(SESSION_ID_BYTES)
        transcript = build_transcript(self.device_id, client_id, self.public_key, client_pub, session_id, VERSION, "hand", challenge)
        self._set_seal_ctx(conn, session_id, seal_version, client_id, transcript)
        reply = {
            "type": "wherevercode_hello",
            "version": VERSION,
            "device_id": self.device_id,
            "display_name": self.display_name,
            "public_key_b64": b64e(self.public_key),
            "agents": self._safe_hello_agents(),
            "provider_probes": self._safe_hello_probes(),
            # 修复（2026-11-11，hello 通、run 就 reset）：
            # 把调用方在本设备上的配对状态也告诉客户端。旧版 hello
            # 不含这一项，App 只能凭“hello 有回包”就标“远端可用”，
            # 但 PENDING 的客户端 hello 通、run 调用会被拒——hello 与
            # run 的结论对不上，用户只看到 reset。App 凭此项在探测
            # 时就能报“待批准”，不用等到 run 失败才知道。
            "client_status": status,
            # Hand 自更新（2026-11-12）：把本 Hand 的代码版本告诉 App，
            # App 由此判断远端 Hand 落不落后（与 App 内置安装包的版本
            # 同款定义：文件内容 SHA-256 前 12 位）。旧版 App 不识这
            # 两个字段，直接忽略，hello 兼容不变。
            "hand_version": hand_code_version(),
            "update_supported": True,
            # acp_client.py 同目录版本（自更新同批下发后 App 凭此验
            # 两件套都到位）；没装 acp_client.py 时不带此字段。
            **({"acp_version": acp_code_version()}
               if acp_code_version() else {}),
            # 可选字段：注册表摘要（App 由此列出七类扩展与自定义项；
            # 不识该字段的旧版 App 直接忽略，hello 兼容不变）。
            "seal_version": seal_version,
            "session_id_b64": b64e(session_id),
            "transcript_hash": hashlib.sha256(transcript).hexdigest(),
            "extensions": self._safe_hello_extensions(),
            # 设备控制能力自报（吸收 power-king）：旧版 App 不识直接忽略。
            "device_control": device_capabilities(self, wait_probe=False),
            # NAT 打洞自报：旧版 App 不识直接忽略。
            "nat": self.nat_info(),
        }
        write_frame(conn, json.dumps(reply, ensure_ascii=False).encode("utf-8"))
        self.state.audit({"event": "hello", "client": client_id, "status": status})

        # 会话密钥先派生：PENDING 也要靠它回一个密封的拒绝错误。
        session_key = derive_session_key(self.private_key, self.public_key, client_pub)
        # 2. 密封调用：未批准（PENDING）只接受一帧密封配对确认
        # （cross_device_pair_confirm，带 6 位配对码）；除此以外
        # 一律拒绝，不执行。已撤销（REVOKED）的不接受配对确认，
        # 须先在服务端解除撤销（pair-approve）。
        if status != "APPROVED":
            self._handle_pending_pairing(conn, client_id, client_pub, status)
            return
        signing_key = derive_signing_key(session_key)
        try:
            sealed = read_frame(conn, timeout=DEFAULT_TIMEOUT_SECONDS + 60)
        except (ConnectionError, OSError):
            return
        except Exception:
            return
        try:
            plaintext = self._open_client_frame(conn, session_key, sealed, client_id)
        except Exception:
            return  # 验签失败：静默关闭，不泄露原因细节
        try:
            envelope = json.loads(plaintext.decode("utf-8"))
        except Exception:
            return
        # v2：信封内 seq 若存在必须等于 AAD 绑定的首帧 seq=1，防止
        # 明文层序号与密码学绑定序号不一致时被下游误用。
        _ctx = self._get_seal_ctx(conn)
        if int(_ctx.get("seal_version", 1)) >= 2 and "seq" in envelope:
            try:
                if int(envelope.get("seq")) != 1:
                    return
            except (TypeError, ValueError):
                return
        # 2026-11-15 幂等配对确认：已批准（APPROVED）客户端再次发送配对确认时，
        # 直接回 cross_device_pair_approved，防止连接过早关闭导致「远端过早关闭连接」
        if envelope.get("type") == "cross_device_pair_confirm" \
                and envelope.get("version") == VERSION:
            code = str(envelope.get("code", "")).strip()
            if code:
                ok, err_code, reason = self.check_pair_code(code, client_id)
                if not ok and err_code == ERR_PAIR_CODE_LOCKED:
                    self._send(
                        conn, session_key, envelope, "cross_device_error",
                        {"code": err_code, "message": reason}, 1,
                    )
                    return
            self.state.audit({"event": "pair_approved", "client": client_id, "via": "already_approved"})
            self._send(
                conn, session_key, envelope, "cross_device_pair_approved",
                {"device_id": self.device_id}, 1,
            )
            return
        if envelope.get("type") == "wherevercode_ws_token" \
                and envelope.get("version") == VERSION:
            # 2026-11-11 控制台 WebSocket：签发 WS 票据。这条分支仍在
            # APPROVED 检查之后——只有已配对客户端能领票。票据不记日志。
            # 签发前复查撤销（hello 后被撤销的连接不得领票）。
            if self._revoked_for_execution(client_id):
                return
            token, expires_in = self.issue_ws_token(client_id)
            self._send(conn, session_key, envelope,
                       "wherevercode_ws_token_reply",
                       {"token": token, "expires_in": expires_in},
                       int(envelope.get("seq", 1)) + 1)
            return
        if envelope.get("type") == "wherevercode_device_admin" \
                and envelope.get("version") == VERSION:
            # Hand 自更新（2026-11-12）：设备管理动作。这条分支同样在
            # APPROVED 检查之后——只有已配对客户端能调；另要求
            # confirmed（见 _handle_device_admin）。
            self._handle_device_admin(conn, session_key, client_id, envelope)
            return
        self._dispatch(conn, session_key, signing_key, client_id, envelope)

    def _reject_pending(self, conn: socket.socket, session_key: bytes,
                        client_id: str) -> None:
        """拒绝一个未批准（PENDING）客户端的密封调用。

        只做三件事：排空、回错、关连接。绝不解密执行、绝不泄露
        原因以外的任何细节。
        - 排空：客户端 hello 与密封帧常在一次 flush 里发出，密封帧
          很可能已在接收缓冲里；不读掉就关连接，内核会发 RST，
          客户端只看到 "Connection reset"。读掉帧只排空缓冲。
        - 回错：若密封帧能打开（会话密钥对得上），取里面的
          task_id/seq 回包对齐，让客户端把错误归到这次调用上；
          打不开就用空 task_id 与 seq=2（客户端首帧 seq 恒为 1，
          2 是未用过的新序号，防重放守卫不会丢弃）。
        - 关连接：由外层 handle_connection 的 finally 正常关闭
          （FIN），客户端能收到错误帧，不再是 reset。
        只有 hello、没有密封帧的探测连接：读帧会因对方已关闭而
        立即报 ConnectionError，或短超时后返回，直接 return。
        """
        task_id = ""
        seq = 2
        try:
            sealed = read_frame(conn, timeout=10)
        except Exception:
            return
        try:
            plaintext = self._open_client_frame(conn, session_key, sealed, client_id)
            envelope = json.loads(plaintext.decode("utf-8"))
            if isinstance(envelope, dict):
                task_id = str(envelope.get("task_id", "") or "")
                req_seq = envelope.get("seq", 1)
                seq = int(req_seq) + 1 if isinstance(req_seq, (int, float)) else 2
        except Exception:
            pass
        try:
            self._error(
                conn, session_key,
                {"task_id": task_id, "agent_id": "",
                 "source_device_id": client_id,
                 "target_device_id": self.device_id,
                 "folder": "", "action": ""},
                seq, ERR_NOT_AUTHORIZED,
                "远端设备尚未批准此手机（配对状态 PENDING）：请在远端设备上"
                "批准此手机后再试（在设备上运行 hand_server.py "
                "pair-approve " + client_id + "）。",
            )
        except Exception:
            pass


    # -- WebSocket 事件流（2026-11-11 控制台 WebSocket） ---------------------
    # 同端口 18743 复用：handle_connection 先偷看前 4 字节，是 "GET "
    # 才走 WebSocket，否则走原有密封协议。鉴权复用密封通道：已配对
    # 客户端经密封信封领一张 120 秒、单次使用的 token，WS 握手只认
    # 这张票，不另搞一套加密、不记 token 日志。事件只发真实事件，
    # 绝不造假；没有事件就不发（liveness 靠 WS ping 帧，不靠心跳事件）。

    def publish_event(self, client_id: str, event: str, data: dict) -> None:
        """往所有 WS 订阅者发一条事件（定死的事件信封格式）。"""
        payload = json.dumps({
            "v": 1, "type": "event", "event": event,
            "ts": int(time.time()), "device_id": self.device_id,
            "data": data,
        }, ensure_ascii=False).encode("utf-8")
        with self.ws_subscribers_lock:
            subscribers = list(self.ws_subscribers)
        for sub in subscribers:
            if sub.client_id == client_id:
                sub.offer(payload)

    def _ws_subscribe(self, client_id: str) -> _WsSubscriber:
        sub = _WsSubscriber(client_id)
        with self.ws_subscribers_lock:
            self.ws_subscribers.add(sub)
        return sub

    def _ws_unsubscribe(self, sub: _WsSubscriber) -> None:
        with self.ws_subscribers_lock:
            self.ws_subscribers.discard(sub)

    def issue_ws_token(self, client_id: str) -> tuple[str, int]:
        """签发一张 WS 票据：32 字节随机数 hex（64 字符），绑 client_id，
        120 秒过期，单次使用。返回值以外的地方绝不记录 token。"""
        token = secrets.token_hex(32)
        now = time.time()
        with self.ws_tokens_lock:
            expired = [t for t, rec in self.ws_tokens.items()
                       if rec["expires_at"] <= now]
            for t in expired:
                del self.ws_tokens[t]
            self.ws_tokens[token] = {"client_id": client_id,
                                     "expires_at": now + WS_TOKEN_TTL_SECONDS}
        return token, WS_TOKEN_TTL_SECONDS

    def consume_ws_token(self, token: str | None) -> str | None:
        """握手时核销票据：通过返回绑定的 client_id，否则返回 None。
        无论通过与否票据都只用一次（查到即删，过期也删）。"""
        if not isinstance(token, str) or len(token) != 64:
            return None
        try:
            int(token, 16)
        except ValueError:
            return None
        with self.ws_tokens_lock:
            rec = self.ws_tokens.pop(token, None)
        if rec is None or rec["expires_at"] <= time.time():
            return None
        client_id = rec["client_id"]
        return client_id if self.client_status(client_id) == "APPROVED" else None

    def _read_http_request(self, conn: socket.socket, prefix: bytes = b""):
        """读一个 HTTP 请求头（上限 8KB，10 秒超时）。返回
        (method, target, headers)；headers 的键全小写。读不到/超限/
        格式不对返回 None。"""
        conn.settimeout(10.0)
        buf = prefix
        while b"\r\n\r\n" not in buf:
            if len(buf) > 8192:
                return None
            try:
                chunk = conn.recv(4096)
            except (OSError, ValueError):
                return None
            if not chunk:
                return None
            buf += chunk
        head, _ = buf.split(b"\r\n\r\n", 1)
        try:
            lines = head.decode("iso-8859-1").split("\r\n")
            method, target, _version = lines[0].split(" ", 2)
            headers: dict[str, str] = {}
            for line in lines[1:]:
                if ":" not in line:
                    continue
                name, value = line.split(":", 1)
                headers[name.strip().lower()] = value.strip()
            return method, target, headers
        except (ValueError, IndexError):
            return None

    def _send_http_error(self, conn: socket.socket, status: int,
                         reason: str, message: str) -> None:
        body = message.encode("utf-8")
        resp = (f"HTTP/1.1 {status} {reason}\r\n"
                "Content-Type: text/plain; charset=utf-8\r\n"
                f"Content-Length: {len(body)}\r\n"
                "Connection: close\r\n\r\n").encode("ascii") + body
        try:
            conn.sendall(resp)
        except OSError:
            pass

    def _ws_send_json(self, conn: socket.socket, event: dict) -> None:
        payload = json.dumps(event, ensure_ascii=False).encode("utf-8")
        conn.sendall(ws_encode_frame(payload, WS_OP_TEXT))

    def _handle_websocket(self, conn: socket.socket, addr, prefix: bytes = b"") -> None:
        """WebSocket 路径：握手 → 订阅事件流。外层 handle_connection
        负责关连接，这里只管握手与事件循环。"""
        from urllib.parse import parse_qs, urlparse

        request = self._read_http_request(conn, prefix)
        if request is None:
            return
        method, target, headers = request
        parsed = urlparse(target)
        if method != "GET" or parsed.path != "/events":
            self._send_http_error(conn, 400, "Bad Request",
                                  "Bad Request: expected GET /events")
            return
        if (headers.get("upgrade", "").lower() != "websocket"
                or "upgrade" not in headers.get("connection", "").lower()
                or headers.get("sec-websocket-version", "") != "13"
                or not headers.get("sec-websocket-key", "")):
            self._send_http_error(conn, 400, "Bad Request",
                                  "Bad Request: expected WebSocket upgrade")
            return
        token = (parse_qs(parsed.query).get("token") or [None])[0]
        client_id = self.consume_ws_token(token)
        if client_id is None:
            self._send_http_error(conn, 403, "Forbidden",
                                  "Forbidden: invalid or expired token")
            return
        accept = ws_compute_accept(headers["sec-websocket-key"])
        try:
            conn.sendall(
                ("HTTP/1.1 101 Switching Protocols\r\n"
                 "Upgrade: websocket\r\n"
                 "Connection: Upgrade\r\n"
                 f"Sec-WebSocket-Accept: {accept}\r\n\r\n").encode("ascii"))
        except OSError:
            return
        self.state.audit({"event": "ws_connected", "client": client_id,
                          "from": str(addr)})
        sub = self._ws_subscribe(client_id)
        try:
            # 连上先发一次 device.info，再补发当前正在跑的任务。
            agents = [{"agent_id": a.get("agent_id", ""),
                       "display_name": a.get("display_name", ""),
                       "kind": a.get("kind", "")}
                      for a in self.agents()]
            now = int(time.time())
            self._ws_send_json(conn, {
                "v": 1, "type": "event", "event": "device.info",
                "ts": now, "device_id": self.device_id,
                "data": {"device_id": self.device_id,
                         "display_name": self.display_name,
                         "agents": agents, "server_time": now}})
            with self.process_lock:
                running = [(tid, proc) for tid, proc in self.processes.items()
                           if proc.poll() is None]
            for task_id, _proc in running:
                meta = self.task_meta.get(task_id, {})
                if meta.get("owner", (None,))[0] != client_id:
                    continue
                self._ws_send_json(conn, {
                    "v": 1, "type": "event", "event": "agent.run.started",
                    "ts": int(time.time()), "device_id": self.device_id,
                    "data": {"task_id": task_id,
                             "agent_id": meta.get("agent_id", ""),
                             "folder": meta.get("folder", "")}})
            self._ws_loop(conn, sub)
        except OSError:
            pass
        finally:
            self._ws_unsubscribe(sub)
            self.state.audit({"event": "ws_disconnected", "client": client_id})

    def _ws_loop(self, conn: socket.socket, sub: _WsSubscriber) -> None:
        """事件循环：队列有事件就发；空闲 30 秒发一个 ping；客户端
        发来的消息一律忽略（控制台只订阅事件，不接受指令）。"""
        import select as _select

        last_send = time.time()
        while self.client_status(sub.client_id) == "APPROVED":
            try:
                while True:
                    payload = sub.queue.get_nowait()
                    conn.sendall(ws_encode_frame(payload, WS_OP_TEXT))
                    last_send = time.time()
            except queue.Empty:
                pass
            if time.time() - last_send >= WS_PING_INTERVAL_SECONDS:
                conn.sendall(ws_encode_frame(b"", WS_OP_PING))
                last_send = time.time()
            try:
                readable, _, _ = _select.select([conn], [], [], 0.5)
            except (OSError, ValueError):
                return
            if not readable:
                continue
            try:
                ws_read_message(conn, timeout=5.0)
            except WsClosed:
                return
            except (ValueError, OSError):
                return

    def _handle_pending_pairing(
        self, conn: socket.socket, client_id: str, client_pub: bytes, status: str
    ) -> None:
        """未批准客户端的唯一入口：等一帧密封配对确认，别的不执行。

        流程（App 内配对）：App 发 hello → 本机记 PENDING → 用户在
        App 里核对指纹、填入 6 位配对码 → App 在同一连接上发密封
        cross_device_pair_confirm {code} → 码对即 APPROVED，回密封
        cross_device_pair_approved；码不对回密封 cross_device_error
       （code=pair_code_wrong，含中文原因与剩余次数）。
        不是配对确认帧（旧版 App 直接发的 tool_call 等）→ 回密封
        cross_device_not_authorized，与此前 live 版 _reject_pending
        的行为一致；解不开的帧静默关闭，不泄露原因细节。
        已撤销（REVOKED）的客户端不接受配对确认，须先在服务端
        pair-approve 解除撤销。只等 15 秒：App 的配对确认紧跟 hello
        发出，超时即关，不占线程。
        """
        session_key = derive_session_key(self.private_key, self.public_key, client_pub)
        if status == "KEY_MISMATCH":
            try:
                self._send(
                    conn, session_key, {"task_id": ""}, "cross_device_error",
                    {"code": "key_mismatch", "message": "设备身份公钥与已记录公钥不一致，请在目标机运行 wherevercode-hand pair-revoke 撤销旧记录后再试。"}, 1
                )
            except Exception:
                pass
            return

        try:
            sealed = read_frame(conn, timeout=15)
        except Exception:
            return

        try:
            plaintext = self._open_client_frame(conn, session_key, sealed, client_id)
            envelope = json.loads(plaintext.decode("utf-8"))
        except Exception:
            return  # 解不开：静默关闭

        if envelope.get("type") != "cross_device_pair_confirm" or envelope.get("version") != VERSION:
            if status == "REVOKED":
                err_code = ERR_PAIR_REVOKED
                err_msg = "本设备在目标机上的访问权限已被撤销；如需重新使用，请在 App 中输入新的 5 分钟配对码完成重新配对。"
            else:
                err_code = ERR_NOT_AUTHORIZED
                err_msg = "远端尚未批准此手机：请先在 App 里完成配对（核对指纹 + 输入 5 分钟配对码），或在服务端运行 wherevercode-hand pair-approve 批准。"
            try:
                self._send(
                    conn, session_key, envelope, "cross_device_error",
                    {"code": err_code, "message": err_msg}, 1,
                )
            except Exception:
                pass
            return

        code = str(envelope.get("code", "")).strip()
        ok, err_code, reason = self.check_pair_code(code, client_id)
        if ok:
            now = int(time.time())
            with self.state.lock:
                clients = self.state.load_json("paired_clients.json", {})
                entry = clients.get(client_id)
                if not isinstance(entry, dict):
                    entry = {"public_key_b64": b64e(client_pub), "status": "APPROVED", "added_at": now, "approved_at": now}
                else:
                    entry["status"] = "APPROVED"
                    entry["approved_at"] = now
                clients[client_id] = entry
                self.state.save_json("paired_clients.json", clients)
            self.revocation_guard.clear(client_id)
            self.state.audit({"event": "pair_approved", "client": client_id, "via": "pair_code"})
            try:
                self._send(
                    conn, session_key, envelope, "cross_device_pair_approved",
                    {"device_id": self.device_id}, 1,
                )
            except Exception:
                pass
        else:
            self.state.audit({"event": "pair_code_failed", "client": client_id, "code": err_code, "reason": reason})
            try:
                self._send(
                    conn, session_key, envelope, "cross_device_error",
                    {"code": err_code, "message": reason}, 1,
                )
            except Exception:
                pass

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
        ctx = self._get_seal_ctx(conn)
        if ctx:
            resp["seal_version"] = int(ctx.get("seal_version", 1))
        payload = json.dumps(resp, ensure_ascii=False).encode("utf-8")
        if int(ctx.get("seal_version", 1)) >= 2:
            # AAD device 一律发送方：h2c 发送方是 Hand 自己
            # （self.device_id），不是接收方 client_id（更正定版）。
            aad = build_aad(ctx.get("session_id", b""),
                            self.device_id,
                            "h2c", 2, seq)
            write_frame(conn, seal_v2(session_key, payload, aad, "h2c",
                                      session_id=ctx.get("session_id", b""),
                                      transcript=ctx.get("transcript", b""),
                                      seq=seq))
        elif int(envelope.get("seal_version", 1)) >= 2:
            # 无连接上下文却声称 v2：缺 session/transcript 无法按定版
            # 密封，fail closed，绝不用空 session 凑帧或降级 v1。
            raise ValueError("v2 reply without seal context")
        else:
            write_frame(conn, seal(session_key, payload))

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
            self._error(conn, session_key, envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        f"不支持的信封类型：{envelope.get('type')}")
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
        if action == "run" and self.agent_config(agent_id) is None:
            self._error(conn, session_key, envelope, seq + 1, ERR_AGENT_NOT_FOUND,
                        f"该设备上没有这个 Agent（{agent_id}）：请先在设备上确认 Agent 已安装。")
            return
        # 凭证校验。
        wire = args.get("credential", "")
        cred = parse_wire_credential(wire) if wire else None
        if cred is None:
            self._error(conn, session_key, envelope, seq + 1, ERR_INVALID_CREDENTIAL,
                        "任务连接凭证无效，请重新下达任务。")
            return
        # 授权动作仍须以凭证绑定的现有 Agent 目录作为信封 folder。
        # 新项目目录仅从 args.folder 读取；绝不能把信封目录临时加入
        # 授权列表来绕过凭证的现有目录授权检查。
        authorized = self.authorized_folders(agent_id, client_id)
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
            authorized_folders=authorized,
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
        if not is_folder_authorized(folder, self.authorized_folders(agent_id, client_id)):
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
        # 撤销线性化：副作用（写文件/启动 CLI/授权目录/读工件）执行前
        # 在撤销锁内复查内存守卫与落盘状态；撤销先胜则命令不执行。
        # stop 控制调用例外：撤销后仍须能停掉已启动的进程。
        def _execute() -> None:
            if not self._is_stop_call(action, args) \
                    and self._revoked_for_execution(client_id):
                self._error(conn, session_key, envelope, seq + 1,
                            ERR_DEVICE_REVOKED, "设备配对已被撤销，命令未执行。")
                return
            if action == "authorize_project_folder":
                self._do_authorize_project_folder(
                    conn, session_key, envelope, seq, task_id, agent_id, args, client_id)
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
        self.revocation_guard.execute_if_allowed(client_id, _execute) \
            if not self._is_stop_call(action, args) else _execute()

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

    # -- 项目文件夹授权 --------------------------------------------------------

    def _do_authorize_project_folder(self, conn, session_key, envelope, seq,
                                     task_id, agent_id, args, client_id) -> None:
        """Save a project grant for the authenticated device and Agent."""
        requested = args.get("folder", "") if isinstance(args, dict) else ""
        if not isinstance(requested, str) or not os.path.isabs(requested):
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        "项目文件夹必须是已存在的绝对路径")
            return
        canon = os.path.realpath(canonical_folder(requested))
        if not canon or canon == "/" or not os.path.isdir(canon):
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        f"文件夹不存在或不是目录：{requested}")
            return
        with self.state.lock:
            grants = self.state.load_json("project_grants.json", {})
            folders = grants.setdefault(client_id, {}).setdefault(agent_id, [])
            already = canon in folders
            if not already:
                folders.append(canon)
                self.state.save_json("project_grants.json", grants)
        self.state.audit({"event": "authorize_project_folder", "agent": agent_id,
                          "folder": canon, "task": task_id, "already": already})
        self._send(conn, session_key, envelope, "cross_device_result",
                   {"output": json.dumps(
                       {"authorized": True, "agent_id": agent_id,
                        "requested_folder": requested,
                        "folder": canon, "already": already},
                       ensure_ascii=False)}, seq + 1)

    # -- Hand 自更新（App 更新后自动同步已连接设备，2026-11-12）--------------
    #
    # 管理消息 wherevercode_device_admin（_handle_connection 里与
    # wherevercode_ws_token 并列的分支，只在 APPROVED 之后）：设备级动作，
    # 没有 task，不验任务凭证。认证就是密封信封本身（只有配对 App 持有
    # 会话密钥）+ APPROVED 检查 + confirmed 标志（App 只在用户确认或
    # 自动同步开关开时才置 true；没它一律拒绝，防误触）。
    # 三段式：stage（暂存并校验）→ apply（备份→原子替换→重载）→
    # App poll hello 验版本；失败时 watchdog 自动回滚，App 也可发 rollback。
    def _handle_device_admin(self, conn, session_key, client_id, envelope) -> None:
        seq = int(envelope.get("seq", 1))
        action = str(envelope.get("action", ""))
        # 撤销复查在副作用前：已撤销设备除 unpair/revoke 本身外，
        # 不得刷新配对码、设备控制或自更新。
        if action not in ("unpair", "revoke") and self._revoked_for_execution(client_id):
            self._error(conn, session_key, envelope, seq + 1,
                        ERR_DEVICE_REVOKED, "设备配对已被撤销，管理动作未执行。")
            return
        if action in ("unpair", "revoke"):
            if envelope.get("confirmed") is not True:
                self._error(conn, session_key, envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                            "取消配对需要确认（confirmed 缺失）")
                return
            now = int(time.time())
            # 撤销先失效（内存守卫立即生效）再清理落盘记录。
            self.revocation_guard.revoke(client_id)
            with self.state.lock:
                clients = self.state.load_json("paired_clients.json", {})
                entry = clients.get(client_id)
                if isinstance(entry, dict):
                    entry["status"] = "REVOKED"
                    entry["revoked_at"] = now
                    clients[client_id] = entry
                    self.state.save_json("paired_clients.json", clients)
            self.state.audit({"event": "pair_revoked", "client": client_id, "via": "client_admin_unpair"})
            self._send(conn, session_key, envelope, "wherevercode_device_admin_reply",
                       {"unpaired": True, "status": "REVOKED"}, seq + 1)
            return
        if action == "rotate_pair_code":
            if envelope.get("confirmed") is not True:
                self._error(conn, session_key, envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                            "远程刷新配对码需要用户确认（confirmed 缺失）：请在已认证 App 里确认后再试")
                return
            new_code = self.rotate_pair_code()
            self.state.audit({"event": "pair_code_rotated_remote", "by_client": client_id})
            self._send(conn, session_key, envelope, "wherevercode_device_admin_reply",
                       {"rotated": True, "pair_code": new_code, "expires_in": PAIR_CODE_TTL_SECONDS}, seq + 1)
            return
        if action in DEVICE_CONTROL_ACTIONS:
            # 设备控制（吸收 power-king 独有能力）：已配对 APPROVED 通道，
            # GUI 写动作另须 confirmed=true（device_control_call 内执法）。
            dc_args = envelope.get("args", {}) or {}
            if not isinstance(dc_args, dict):
                dc_args = {}
            try:
                result = device_control_call(
                    self, action, dc_args,
                    confirmed=envelope.get("confirmed") is True,
                    via="device_admin:" + client_id)
            except DeviceControlError as e:
                self._error(conn, session_key, envelope, seq + 1,
                            ERR_COMMAND_NOT_ALLOWED, e.message)
                return
            self._send(conn, session_key, envelope,
                       "wherevercode_device_admin_reply", result, seq + 1)
            return
        if action != "update_hand":
            self._error(conn, session_key, envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        "不支持的管理操作：只允许 update_hand / rotate_pair_code / unpair / revoke / 设备控制动作")
            return
        if envelope.get("confirmed") is not True:
            self._error(conn, session_key, envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        "更新 Hand 需要用户确认（confirmed 缺失）：请在 App 里确认后再试")
            return
        args = envelope.get("args", {}) or {}
        if not isinstance(args, dict):
            args = {}
        phase = str(args.get("phase", ""))
        if phase == "stage":
            self._update_stage(conn, session_key, envelope, seq, args)
        elif phase == "apply":
            self._update_apply(conn, session_key, envelope, seq)
        elif phase == "rollback":
            self._update_rollback(conn, session_key, envelope, seq)
        else:
            self._error(conn, session_key, envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        "update_hand 需要 phase=stage|apply|rollback")

    def _live_hand_path(self) -> str:
        """本 Hand 文件的真实路径（解掉 releases/current 这类符号链接）。"""
        return os.path.realpath(__file__)

    def _live_acp_path(self) -> str:
        """与 live Hand 同目录的 acp_client.py 路径（自更新同批下发目标）。"""
        return os.path.join(os.path.dirname(self._live_hand_path()),
                            "acp_client.py")

    @staticmethod
    def _decode_update_payload(content_b64: str, expect_sha: str,
                               label: str, max_bytes: int) -> bytes:
        """解码并校验一份自更新载荷：base64、大小上限、sha256、语法。

        任一不过抛 ValueError（消息可直接回给 App）；只校验不落盘，
        两件套都验完才暂存，stage 失败不留半套暂存。
        """
        try:
            padded = content_b64 + "=" * (-len(content_b64) % 4)
            content = base64.urlsafe_b64decode(padded)
        except Exception:
            raise ValueError(f"新 {label} 文件不是合法 base64")
        if len(content) > max_bytes:
            raise ValueError(
                f"新 {label} 文件太大（{len(content)} 字节，上限 {max_bytes} 字节）")
        digest = hashlib.sha256(content).hexdigest()
        if digest != expect_sha:
            raise ValueError(
                f"新 {label} 文件 sha256 与声明不一致（传输可能损坏），请重试")
        try:
            compile(content, label, "exec")
        except SyntaxError as e:
            raise ValueError(
                f"新 {label} 文件语法不对（{e}），已丢弃暂存，未动正在跑的版本")
        return content

    @staticmethod
    def _write_staged_tmp(staged: str, content: bytes) -> str:
        tmp = staged + ".tmp"
        with open(tmp, "wb") as f:
            f.write(content)
            f.flush()
            os.fsync(f.fileno())
        os.chmod(tmp, 0o600)
        return tmp

    @staticmethod
    def _restore_file_atomic(src: str, dst: str) -> None:
        tmp = dst + ".rollback-tmp"
        shutil.copy2(src, tmp)
        os.chmod(tmp, 0o600)
        with open(tmp, "rb") as f:
            os.fsync(f.fileno())
        os.replace(tmp, dst)
        HandServer._fsync_dir(os.path.dirname(dst) or ".")

    @staticmethod
    def _fsync_dir(path: str) -> None:
        try:
            fd = os.open(path, os.O_RDONLY)
        except OSError:
            return
        try:
            os.fsync(fd)
        except OSError:
            pass
        finally:
            os.close(fd)

    def _txn_path(self) -> str:
        return os.path.join(self.state.dir, "update-transaction.json")

    def _write_txn(self, txn: dict) -> None:
        """事务 manifest/journal 原子落盘+fsync（断电后仍可恢复判定）。"""
        path = self._txn_path()
        tmp = path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump(txn, f, ensure_ascii=False, sort_keys=True)
            f.flush()
            os.fsync(f.fileno())
        os.chmod(tmp, 0o600)
        os.replace(tmp, path)
        self._fsync_dir(os.path.dirname(path) or ".")

    def _read_txn(self) -> dict | None:
        try:
            with open(self._txn_path(), encoding="utf-8") as f:
                txn = json.load(f)
            return txn if isinstance(txn, dict) else None
        except (OSError, ValueError):
            return None

    def _clear_txn(self) -> None:
        try:
            os.unlink(self._txn_path())
        except OSError:
            pass
        self._fsync_dir(self.state.dir)

    @staticmethod
    def _file_sha256(path: str) -> str:
        h = hashlib.sha256()
        with open(path, "rb") as f:
            for chunk in iter(lambda: f.read(65536), b""):
                h.update(chunk)
        return h.hexdigest()

    def recover_update_transaction(self) -> str:
        """启动恢复：apply 中断/断电留下的半套在此收口。

        journal phase=applying 且 live 两件套 != manifest 新版对 ->
        原子恢复两份备份（acp 原本不存在则删除），清 journal，
        返回 "rolled_back"（调用方应退出让 supervisor 拉起旧版）。
        两件套已是新版对 -> 清 journal 返回 "committed"。
        无 journal / 仅 staged -> "none"（staged 不动 live）。
        恢复失败保留 journal 并抛 OSError，绝不假装恢复成功。
        """
        txn = self._read_txn()
        if not txn or txn.get("phase") != "applying":
            return "none"
        live = self._live_hand_path()
        acp_live = self._live_acp_path()
        def ver(path):
            try:
                return self._file_sha256(path)[:12]
            except OSError:
                return ""
        hand_ok = ver(live) == txn.get("new_version")
        acp_ok = True
        if txn.get("acp_version"):
            acp_ok = ver(acp_live) == txn.get("acp_version")
        if hand_ok and acp_ok:
            self._clear_txn()
            return "committed"
        backup = str(txn.get("backup") or "")
        if not backup or not os.path.isfile(backup):
            raise OSError("update transaction backup missing: " + backup)
        if txn.get("acp_version"):
            if txn.get("acp_was_absent"):
                try:
                    os.unlink(acp_live)
                except FileNotFoundError:
                    pass
                self._fsync_dir(os.path.dirname(acp_live) or ".")
            else:
                acp_backup = str(txn.get("acp_backup") or "")
                if not acp_backup or not os.path.isfile(acp_backup):
                    raise OSError(
                        "update transaction acp backup missing: " + acp_backup)
                self._restore_file_atomic(acp_backup, acp_live)
                if ver(acp_live) != txn.get("old_acp_version"):
                    raise OSError("acp restore version mismatch")
        self._restore_file_atomic(backup, live)
        if ver(live) != txn.get("old_version"):
            raise OSError("hand restore version mismatch")
        self._clear_txn()
        self.state.audit({"event": "hand_update_txn_recovered_rollback",
                          "txn": txn.get("txn_id", ""),
                          "to": txn.get("old_version", "")})
        return "rolled_back"

    def _update_stage(self, conn, session_key, envelope, seq, args) -> None:
        """暂存新版 Hand（可同批带 acp_client.py）：验 sha256 + 语法后落 .new。

        只暂存、不替换、不重启；stage 失败不影响正在跑的版本，也不留
        半套暂存。旧 App 只发 hand 本体（无 acp_* 参数）时保持兼容，
        且会清掉上一轮遗留的 acp_client.py.new，避免 apply 把新 hand
        与陈旧 acp 拼成一套。回 wherevercode_device_admin_reply：
        {"staged": true, "version", "size"}，带 acp 时另加
        {"acp_version", "acp_size"}。
        """
        content_b64 = str(args.get("content_b64", "") or "")
        expect_sha = str(args.get("sha256", "") or "").lower()
        version = str(args.get("version", "") or "")
        acp_b64 = str(args.get("acp_content_b64", "") or "")
        acp_sha = str(args.get("acp_sha256", "") or "").lower()
        acp_version_arg = str(args.get("acp_version", "") or "")
        if not content_b64 or not expect_sha or not version:
            self._error(conn, session_key, envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        "stage 参数不完整：需要 content_b64 + sha256 + version")
            return
        if bool(acp_b64) != bool(acp_sha):
            self._error(conn, session_key, envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        "stage 参数不完整：acp_content_b64 与 acp_sha256 必须同时提供（或都不提供）")
            return
        try:
            content = self._decode_update_payload(
                content_b64, expect_sha, "Hand", MAX_HAND_UPDATE_BYTES)
            if hashlib.sha256(content).hexdigest()[:12] != version:
                raise ValueError(
                    "新 Hand 文件 sha256 与声明不一致（传输可能损坏），请重试")
            acp_content = None
            acp_version = ""
            if acp_b64:
                acp_content = self._decode_update_payload(
                    acp_b64, acp_sha, "acp_client.py",
                    MAX_ACP_CLIENT_UPDATE_BYTES)
                acp_version = acp_sha[:12]
                if acp_version_arg and acp_version_arg != acp_version:
                    raise ValueError(
                        "新 acp_client.py 文件 sha256 与声明不一致（传输可能损坏），请重试")
        except ValueError as e:
            self._error(conn, session_key, envelope, seq + 1,
                        ERR_COMMAND_NOT_ALLOWED, str(e))
            return
        staged = self._live_hand_path() + ".new"
        acp_staged = self._live_acp_path() + ".new"
        tmps: list[str] = []
        try:
            if acp_content is None:
                # 旧 App 只更新本体：清陈旧 acp 暂存，apply 只换 hand。
                try:
                    os.unlink(acp_staged)
                except FileNotFoundError:
                    pass
            tmps.append(self._write_staged_tmp(staged, content))
            if acp_content is not None:
                tmps.append(self._write_staged_tmp(acp_staged, acp_content))
            # 两份 tmp 都写好再逐个原子改名；任一失败清掉本轮暂存，
            # 不留半套 .new 给 apply。
            os.replace(tmps[0], staged)
            if acp_content is not None:
                os.replace(tmps[1], acp_staged)
            self._fsync_dir(os.path.dirname(staged) or ".")
            # manifest 最后原子落盘：崩溃在两份 replace 之间时，
            # manifest 缺失/与暂存 sha 不符，apply 必拒，不拼半套。
            self._write_txn({
                "txn_id": uuid.uuid4().hex,
                "phase": "staged",
                "new_version": version,
                "hand_sha256": expect_sha,
                "acp_version": acp_version or None,
                "acp_sha256": acp_sha or None,
                "staged_at": int(time.time()),
            })
        except OSError as e:
            self._clear_txn()
            for path in (*tmps, staged, acp_staged):
                try:
                    os.unlink(path)
                except OSError:
                    pass
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        f"暂存新版失败（写不进 {staged}）：{e}")
            return
        audit = {"event": "hand_update_stage",
                 "client": envelope.get("source_device_id", ""),
                 "version": version, "size": len(content)}
        reply = {"staged": True, "version": version, "size": len(content)}
        if acp_content is not None:
            audit["acp_version"] = acp_version
            audit["acp_size"] = len(acp_content)
            reply["acp_version"] = acp_version
            reply["acp_size"] = len(acp_content)
        self.state.audit(audit)
        self._send(conn, session_key, envelope,
                   "wherevercode_device_admin_reply", reply, seq + 1)

    def _update_watchdog_script(self, backup_path: str, new_version: str,
                                acp_backup_path: str | None = None,
                                acp_was_absent: bool = False,
                                old_version: str = "",
                                old_acp_version: str = "") -> str:
        """写自更新看门狗（state dir/update-watchdog.sh，detach 运行）。

        看门狗在 apply 后 25 秒开始检查：新版起来时会在 state dir 写
        update-health-<新版本>；文件在且是 2 分钟内写的 = 健康，退出。
        三次都看不到 = 新版没起来：把备份拷回 live（同批更新的
        acp_client.py 一并恢复：有备份拷回、更新前不存在则删掉新装
        的），重启服务（先试
        launchd，再试 systemd，最后 nohup 原命令兜底），并留
        update-rollback-<新版本> 标记，App poll hello 时能看到回滚。
        """
        import shlex
        live = self._live_hand_path()
        state_dir = self.state.dir
        watchdog = os.path.join(state_dir, "update-watchdog.sh")
        log = os.path.join(state_dir, "update-watchdog.log")
        restart_cmd = " ".join(shlex.quote(a) for a in
                               [sys.executable, live, "--state-dir", state_dir,
                                "--device-id", self.device_id,
                                "--display-name", self.display_name,
                                "--host", "0.0.0.0", "--port", str(self.port), "serve"])
        sh = []
        sh.append('#!/bin/sh')
        sh.append('# Hand 自更新看门狗（apply 时生成，检查完自删）。')
        sh.append('LIVE=${WHEREVERCODE_WATCHDOG_LIVE:-' + shlex.quote(live) + '}')
        sh.append('BACKUP=' + shlex.quote(backup_path))
        sh.append('ACP_LIVE=${WHEREVERCODE_WATCHDOG_ACP_LIVE:-'
                  + shlex.quote(self._live_acp_path()) + '}')
        sh.append('ACP_BACKUP=' + shlex.quote(acp_backup_path or ''))
        sh.append('ACP_ABSENT=' + ('1' if acp_was_absent else '0'))
        sh.append('STATE=' + shlex.quote(state_dir))
        sh.append('PORT=%d' % self.port)
        sh.append('VERSION=' + shlex.quote(new_version))
        sh.append('OLD_VERSION=' + shlex.quote(old_version))
        sh.append('OLD_ACP_VERSION=' + shlex.quote(old_acp_version))
        sh.append('RESTART=${WHEREVERCODE_WATCHDOG_RESTART:-' + shlex.quote(restart_cmd) + '}')
        sh.append('sleep ${WHEREVERCODE_WATCHDOG_INITIAL_SLEEP:-25}')
        sh.append('i=0')
        sh.append('while [ "$i" -lt 3 ]; do')
        sh.append('  if [ -f "$STATE/update-health-$VERSION" ] && [ -n "$(find "$STATE/update-health-$VERSION" -mmin -2 2>/dev/null)" ]; then')
        sh.append('    rm -f "$STATE/update-watchdog.sh" "$STATE/update-transaction.json"')
        sh.append('    exit 0')
        sh.append('  fi')
        sh.append('  sleep ${WHEREVERCODE_WATCHDOG_POLL_SLEEP:-5}; i=$((i + 1))')
        sh.append('done')
        sh.append('# 新版没起来：原子恢复两份备份并验版本，任一失败保留看门狗。')
        sh.append('restore_atomic() {')
        sh.append('  _src="$1"; _dst="$2"; _tmp="$_dst.watchdog-tmp"')
        sh.append('  cp "$_src" "$_tmp" || return 1')
        sh.append('  chmod 600 "$_tmp" || { rm -f "$_tmp"; return 1; }')
        sh.append('  mv -f "$_tmp" "$_dst" || { rm -f "$_tmp"; return 1; }')
        sh.append('}')
        sh.append('verify_version() {')
        sh.append('  [ -z "$2" ] && return 0')
        sh.append('  _v=$(python3 -c "import hashlib,sys; print(hashlib.sha256(open(sys.argv[1],\"rb\").read()).hexdigest()[:12])" "$1" 2>/dev/null) || return 1')
        sh.append('  [ "$_v" = "$2" ]')
        sh.append('}')
        sh.append('if [ "$ACP_ABSENT" = "1" ]; then rm -f "$ACP_LIVE" || exit 1; '
                  'elif [ -n "$ACP_BACKUP" ]; then '
                  '[ -f "$ACP_BACKUP" ] || exit 1; '
                  'restore_atomic "$ACP_BACKUP" "$ACP_LIVE" || exit 1; '
                  'verify_version "$ACP_LIVE" "$OLD_ACP_VERSION" || exit 1; fi')
        sh.append('restore_atomic "$BACKUP" "$LIVE" || exit 1')
        sh.append('verify_version "$LIVE" "$OLD_VERSION" || exit 1')
        sh.append('rm -f "$STATE/update-health-$VERSION" "$STATE/update-transaction.json"')
        sh.append('date -u +%Y-%m-%dT%H:%M:%SZ > "$STATE/update-rollback-$VERSION"')
        # 端口可连不等于恢复成功：不以 connect 作为成功依据，
        # 继续走重启路径并以进程存活判定。
        # Restart order: new user service first; legacy units only when
        # they verifiably exist AND the new service is unavailable or
        # failed to restart. Existence is proven by `systemctl cat`
        # (non-zero when the unit is not found) plus an exact match in
        # list-unit-files output -- never by that command's exit code
        # alone. A failed restart keeps this watchdog and falls through
        # to the next candidate instead of deleting itself.
        sh.append('unit_exists() {')
        sh.append('  # $1 = scope flags ("" or "--user"), $2 = unit name')
        sh.append('  systemctl $1 cat "$2" >/dev/null 2>&1 || return 1')
        sh.append('  systemctl $1 list-unit-files "$2" 2>/dev/null | grep -q "^$2[[:space:]]"')
        sh.append('}')
        sh.append('try_systemd() {')
        sh.append('  # $1 = scope flags, $2 = unit name; success only if restart')
        sh.append('  # succeeds AND the unit is active afterwards.')
        sh.append('  unit_exists "$1" "$2" || return 1')
        sh.append('  systemctl $1 restart "$2" >/dev/null 2>&1 || return 1')
        sh.append('  systemctl $1 is-active --quiet "$2" >/dev/null 2>&1')
        sh.append('}')
        # launchd: kickstart exit 0 only proves the request was accepted,
        # not that Hand stayed up. Success requires the same pid reported
        # by `launchctl print` to be alive on two consecutive checks;
        # otherwise keep this watchdog and try the next candidate.
        sh.append('launchd_pid() {')
        sh.append('  launchctl print "gui/$(id -u)/$1" 2>/dev/null | sed -n \'s/^[[:space:]]*pid = \\([0-9][0-9]*\\)$/\\1/p\' | head -n 1')
        sh.append('}')
        sh.append('try_launchd() {')
        sh.append('  launchctl print "gui/$(id -u)/$1" >/dev/null 2>&1 || return 1')
        sh.append('  launchctl kickstart -k "gui/$(id -u)/$1" >/dev/null 2>&1 || return 1')
        sh.append('  _try=0')
        sh.append('  while [ "$_try" -lt 5 ]; do')
        sh.append('    sleep ${WHEREVERCODE_WATCHDOG_LAUNCHD_CHECK_SLEEP:-1}')
        sh.append('    _pid=$(launchd_pid "$1")')
        sh.append('    if [ -n "$_pid" ] && kill -0 "$_pid" 2>/dev/null; then')
        sh.append('      sleep ${WHEREVERCODE_WATCHDOG_LAUNCHD_CHECK_SLEEP:-1}')
        sh.append('      _pid2=$(launchd_pid "$1")')
        sh.append('      if [ "$_pid2" = "$_pid" ] && kill -0 "$_pid" 2>/dev/null; then')
        sh.append('        return 0')
        sh.append('      fi')
        sh.append('    fi')
        sh.append('    _try=$((_try + 1))')
        sh.append('  done')
        sh.append('  return 1')
        sh.append('}')
        sh.append('for LABEL in com.wherevercode.hand com.wherevercode.v5-hand; do')
        sh.append('  if try_launchd "$LABEL"; then')
        sh.append('    rm -f "$STATE/update-watchdog.sh"')
        sh.append('    exit 0')
        sh.append('  fi')
        sh.append('done')
        sh.append('if try_systemd --user wherevercode-hand.service; then')
        sh.append('  rm -f "$STATE/update-watchdog.sh"')
        sh.append('  exit 0')
        sh.append('fi')
        sh.append('for UNIT in wherevercode-v5-hand.service v5-hand.service; do')
        sh.append('  if try_systemd --user "$UNIT"; then')
        sh.append('    rm -f "$STATE/update-watchdog.sh"')
        sh.append('    exit 0')
        sh.append('  fi')
        sh.append('done')
        sh.append('if try_systemd "" v5-hand.service; then')
        sh.append('  rm -f "$STATE/update-watchdog.sh"')
        sh.append('  exit 0')
        sh.append('fi')
        sh.append('nohup sh -c "$RESTART" >> "$STATE/wherevercode-hand.log" 2>&1 &')
        sh.append('NPID=$!')
        sh.append('sleep ${WHEREVERCODE_WATCHDOG_NOHUP_CHECK_SLEEP:-2}')
        sh.append('if [ -n "$NPID" ] && kill -0 "$NPID" 2>/dev/null && [ "$(cut -d" " -f3 /proc/$NPID/stat 2>/dev/null)" != "Z" ]; then')
        sh.append('  rm -f "$STATE/update-watchdog.sh"')
        sh.append('  exit 0')
        sh.append('fi')
        sh.append('# Every restart path failed: keep the watchdog for retry/inspection.')
        sh.append('exit 1')
        return chr(10).join(sh) + chr(10)

    def _write_update_watchdog(self, backup_path: str, new_version: str,
                               acp_backup_path: str | None = None,
                               acp_was_absent: bool = False,
                               old_version: str = "",
                               old_acp_version: str = "") -> str:
        state_dir = self.state.dir
        watchdog = os.path.join(state_dir, "update-watchdog.sh")
        log = os.path.join(state_dir, "update-watchdog.log")
        with open(watchdog, 'w', encoding='utf-8') as f:
            f.write(self._update_watchdog_script(
                backup_path, new_version,
                acp_backup_path=acp_backup_path,
                acp_was_absent=acp_was_absent,
                old_version=old_version,
                old_acp_version=old_acp_version))
        os.chmod(watchdog, 0o700)
        with open(log, 'ab') as lf:
            subprocess.Popen(['/bin/sh', watchdog], start_new_session=True,
                             stdin=subprocess.DEVNULL, stdout=lf, stderr=subprocess.STDOUT)
        return watchdog
    def mark_healthy_start(self) -> None:
        """启动成功后在 state dir 写 update-health-<版本>。

        serve() 在监听起来后调一次；看门狗凭它判断新版是不是真的
        起来了（只看文件存在不够，还要看 mtime 在 2 分钟内）。
        """
        try:
            path = os.path.join(self.state.dir, "update-health-" + hand_code_version())
            with open(path, "w", encoding="utf-8") as f:
                f.write(str(int(time.time())))
            os.chmod(path, 0o600)
        except OSError:
            pass
        txn = self._read_txn()
        if txn and txn.get("phase") == "applying" \
                and txn.get("new_version") == hand_code_version():
            acp_ok = True
            if txn.get("acp_version"):
                acp_ok = acp_code_version(self._live_acp_path()) == txn["acp_version"]
            if acp_ok:
                self._clear_txn()

    def _update_apply(self, conn, session_key, envelope, seq) -> None:
        """应用已暂存的新版：备份齐 → 原子替换（acp 先、hand 后）→ 看门狗。

        带 acp 暂存时两件套一起换：先把两份备份都落好（acp 原本不
        存在时落 .absent 标记，回滚即删掉新装的 acp），再替换；hand
        替换失败则把 acp 恢复原样，不留半套。备份后缀统一用更新前
        hand 版本，rollback/watchdog 凭同一后缀配对恢复两者。
        退出后由 supervisor 或看门狗拉起新版；回包先发再退出，带
        acp 时回复另加 acp_version / acp_backup。
        """
        live = self._live_hand_path()
        staged = live + ".new"
        acp_live = self._live_acp_path()
        acp_staged = acp_live + ".new"
        if not os.path.isfile(staged):
            self._error(conn, session_key, envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        "没有已暂存的新版本，请先 stage")
            return
        has_acp = os.path.isfile(acp_staged)
        try:
            with open(staged, "rb") as f:
                new_content = f.read()
            compile(new_content, staged, "exec")
            new_version = hashlib.sha256(new_content).hexdigest()[:12]
            acp_version = ""
            if has_acp:
                with open(acp_staged, "rb") as f:
                    acp_content = f.read()
                compile(acp_content, acp_staged, "exec")
                acp_version = hashlib.sha256(acp_content).hexdigest()[:12]
        except (OSError, SyntaxError) as e:
            self._error(conn, session_key, envelope, seq + 1, ERR_COMMAND_NOT_ALLOWED,
                        f"已暂存的新版本不可用（{e}），未动正在跑的版本，请重新 stage")
            return
        txn = self._read_txn()
        manifest_ok = bool(
            txn and txn.get("phase") in ("staged", "applying")
            and txn.get("new_version") == new_version
            and txn.get("hand_sha256") == hashlib.sha256(new_content).hexdigest()
            and bool(txn.get("acp_version")) == has_acp
            and (not has_acp or (
                txn.get("acp_version") == acp_version
                and txn.get("acp_sha256")
                == hashlib.sha256(acp_content).hexdigest())))
        if not manifest_ok:
            self._error(conn, session_key, envelope, seq + 1,
                        ERR_COMMAND_NOT_ALLOWED,
                        "暂存事务 manifest 缺失或与暂存文件不一致（可能 stage 中断），未动正在跑的版本，请重新 stage")
            return
        old_version = hand_code_version()
        try:
            old_live_version = self._file_sha256(live)[:12]
        except OSError:
            old_live_version = ""
        old_acp_version = acp_code_version(acp_live) if has_acp else ""
        suffix = old_version or "unknown"
        backup = live + ".bak-" + suffix
        acp_backup = acp_live + ".bak-" + suffix if has_acp else None
        acp_absent_marker = (acp_backup + ".absent"
                             if has_acp and not os.path.isfile(acp_live)
                             else None)
        # 先备份齐再替换：任一备份失败都不动 live。
        try:
            shutil.copy2(live, backup)
            os.chmod(backup, 0o600)
            if has_acp:
                if acp_absent_marker:
                    with open(acp_absent_marker, "w", encoding="utf-8") as f:
                        f.write("acp_client.py absent before update\n")
                    os.chmod(acp_absent_marker, 0o600)
                    # 同后缀旧备份与标记不能并存（回滚会配错对）。
                    try:
                        os.unlink(acp_backup)
                    except OSError:
                        pass
                else:
                    shutil.copy2(acp_live, acp_backup)
                    os.chmod(acp_backup, 0o600)
                    try:
                        os.unlink(acp_backup + ".absent")
                    except OSError:
                        pass
        except OSError as e:
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        f"备份正在跑的版本失败：{e}")
            return
        for _bp in (backup, acp_backup, acp_absent_marker):
            if _bp and os.path.isfile(_bp):
                with open(_bp, "rb") as _bf:
                    os.fsync(_bf.fileno())
        self._fsync_dir(os.path.dirname(live) or ".")
        # journal + watchdog 必须在第一次 replace 之前就位：两份
        # replace 之间进程中断/断电，启动恢复与 watchdog 都能凭
        # journal 原子恢复两份备份，不留半套无保护窗口。
        txn.update({
            "phase": "applying",
            "old_version": old_version,
            "old_acp_version": old_acp_version or None,
            "backup": backup,
            "acp_backup": acp_backup,
            "acp_was_absent": bool(acp_absent_marker),
            "applying_at": int(time.time()),
        })
        try:
            self._write_txn(txn)
            self._write_update_watchdog(
                backup, new_version,
                acp_backup_path=acp_absent_marker or acp_backup,
                acp_was_absent=bool(acp_absent_marker),
                old_version=old_version,
                old_acp_version=old_acp_version)
        except OSError as e:
            self._error(conn, session_key, envelope, seq + 1,
                        ERR_PATH_NOT_ALLOWED,
                        f"写更新事务 journal/watchdog 失败，未替换正在跑的版本：{e}")
            return
        try:
            if has_acp:
                os.replace(acp_staged, acp_live)
                self._fsync_dir(os.path.dirname(acp_live) or ".")
            os.replace(staged, live)
            self._fsync_dir(os.path.dirname(live) or ".")
        except OSError as e:
            # hand 没换上而 acp 已换：把 acp 恢复原样，不留半套。
            # journal/watchdog 是唯一自动恢复保障：只有确认 acp 已
            # 恢复到旧版本（或原本不存在且已确认删除）、且 hand live
            # 仍是旧版时才允许清除；恢复失败/无法确认必须保留两者，
            # 并明确报「回滚失败」，不能只报 Hand 替换失败。
            acp_replaced = has_acp and not os.path.isfile(acp_staged)
            try:
                hand_still_old = bool(old_live_version) and \
                    self._file_sha256(live)[:12] == old_live_version
            except OSError:
                hand_still_old = False
            recovered = hand_still_old
            recovery_error = "" if hand_still_old else \
                "Hand live 已替换或状态无法确认"
            if recovered and acp_replaced:
                try:
                    if acp_absent_marker:
                        os.unlink(acp_live)
                        self._fsync_dir(os.path.dirname(acp_live) or ".")
                        if os.path.exists(acp_live):
                            raise OSError("acp_client.py 删除后仍存在")
                    elif acp_backup and old_acp_version:
                        self._restore_file_atomic(acp_backup, acp_live)
                        if acp_code_version(acp_live) != old_acp_version:
                            raise OSError("acp 恢复后版本与旧版本不一致")
                    else:
                        raise OSError("acp 备份或旧版本缺失，无法确认恢复")
                except OSError as restore_error:
                    recovered = False
                    recovery_error = str(restore_error)
            if not recovered:
                self.state.audit({
                    "event": "hand_update_apply_rollback_failed",
                    "client": envelope.get("source_device_id", ""),
                    "to": new_version, "error": str(e),
                    "recovery_error": recovery_error})
                self._error(
                    conn, session_key, envelope, seq + 1,
                    ERR_PATH_NOT_ALLOWED,
                    f"替换 Hand 文件失败且回滚失败：{e}；"
                    f"恢复未确认（{recovery_error}），"
                    "已保留 journal/watchdog 待自动恢复")
                return
            self._clear_txn()
            try:
                os.unlink(os.path.join(self.state.dir, "update-watchdog.sh"))
            except OSError:
                pass
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        f"替换 Hand 文件失败：{e}")
            return
        # 删掉同版本旧的健康标记，看门狗只认这次更新后新写的。
        try:
            os.unlink(os.path.join(self.state.dir, "update-health-" + new_version))
        except OSError:
            pass
        # watchdog 已在 replace 前启动；journal 保留到新版健康
        # （mark_healthy_start / watchdog 健康判定清 journal）。
        audit = {"event": "hand_update_apply",
                 "client": envelope.get("source_device_id", ""),
                 "from": old_version, "to": new_version, "backup": backup}
        reply = {"applied": True, "version": new_version, "backup": backup}
        if has_acp:
            audit["acp_version"] = acp_version
            audit["acp_backup"] = acp_absent_marker or acp_backup
            reply["acp_version"] = acp_version
            reply["acp_backup"] = acp_absent_marker or acp_backup
        self.state.audit(audit)
        self._send(conn, session_key, envelope, "wherevercode_device_admin_reply",
                   reply, seq + 1)
        # 1 秒后退出进程（回包先走完）：supervisor 或看门狗拉起新版。
        # 注意：这里是连接处理线程，sys.exit 只会退出本线程，必须用
        # os._exit 才能结束整个进程。
        threading.Timer(1.0, lambda: os._exit(0)).start()

    def _update_rollback(self, conn, session_key, envelope, seq) -> None:
        """从备份恢复 hand（同后缀 acp 备份在则一并恢复），退出重载。

        备份不存在 = 没东西可回滚，如实报错，不碰正在跑的版本。
        acp 侧：同后缀 .absent 标记在 = 更新前本无 acp，回滚删掉
        新装的 acp；同后缀备份在 = 拷回；两者皆无（旧 App 只更新
        本体的那次）= acp 不动。回复带 acp_version（如恢复了 acp）。
        """
        live = self._live_hand_path()
        acp_live = self._live_acp_path()
        args = envelope.get("args", {}) or {}
        version = str(args.get("version", "")) if isinstance(args, dict) else ""
        candidates = []
        if version:
            candidates.append(live + ".bak-" + version)
        candidates += sorted(glob.glob(live + ".bak-*"), reverse=True)
        backup = next((c for c in candidates if os.path.isfile(c)), None)
        if backup is None:
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        "没有可用的备份（未找到 .bak-* 文件），无法回滚")
            return
        suffix = backup[len(live) + len(".bak-"):]
        acp_backup = acp_live + ".bak-" + suffix
        acp_absent_marker = acp_backup + ".absent"
        restore_acp = os.path.isfile(acp_backup)
        remove_acp = os.path.isfile(acp_absent_marker)
        # 先快照当前 acp，hand 恢复失败时把 acp 放回原样，不留半套。
        acp_snapshot = None
        acp_was_present = os.path.isfile(acp_live)
        try:
            if (restore_acp or remove_acp) and acp_was_present:
                acp_snapshot = acp_live + ".rollback-snapshot"
                shutil.copy2(acp_live, acp_snapshot)
            if remove_acp:
                try:
                    os.unlink(acp_live)
                except FileNotFoundError:
                    pass
            elif restore_acp:
                self._restore_file_atomic(acp_backup, acp_live)
            self._restore_file_atomic(backup, live)
        except OSError as e:
            try:
                if acp_snapshot and os.path.isfile(acp_snapshot):
                    self._restore_file_atomic(acp_snapshot, acp_live)
                elif (restore_acp or remove_acp) and not acp_was_present:
                    os.unlink(acp_live)
            except OSError:
                pass
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        f"恢复备份失败：{e}")
            return
        finally:
            if acp_snapshot:
                try:
                    os.unlink(acp_snapshot)
                except OSError:
                    pass
        self._clear_txn()
        audit = {"event": "hand_update_rollback",
                 "client": envelope.get("source_device_id", ""),
                 "backup": backup}
        reply = {"rolled_back": True, "backup": backup}
        if restore_acp and not remove_acp:
            audit["acp_backup"] = acp_backup
            reply["acp_backup"] = acp_backup
            restored = acp_code_version(acp_live)
            if restored:
                audit["acp_version"] = restored
                reply["acp_version"] = restored
        elif remove_acp:
            audit["acp_removed"] = True
            reply["acp_removed"] = True
        self.state.audit(audit)
        self._send(conn, session_key, envelope, "wherevercode_device_admin_reply",
                   reply, seq + 1)
        threading.Timer(1.0, lambda: os._exit(0)).start()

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
        encoding = args.get("encoding", "utf-8")
        if not rel:
            self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                        "写入需要指定 path。")
            return
        if encoding == "base64":
            try:
                raw_bytes = base64.b64decode(content)
            except Exception as e:
                self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                            f"Base64 解码失败：{e}")
                return
            if len(raw_bytes) > MAX_TEXT_BYTES:
                self._error(conn, session_key, envelope, seq + 1, ERR_PATH_NOT_ALLOWED,
                            f"内容太大（上限 {MAX_TEXT_BYTES} 字节）。")
                return
        else:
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
            if encoding == "base64":
                with open(target, "wb") as f:
                    f.write(raw_bytes)
            else:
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
        reg = resolve_adapters(self.state.dir, self.device_id).get(run_agent_id, {})
        if reg.get("execution", "cli") == "internal":
            # App 自身：执行在 App 内，不经过设备 Hand。
            self._error(conn, session_key, envelope, seq + 1, ERR_AGENT_NOT_FOUND,
                        "该 Agent 在 App 内执行（BrainEngine + TaskScheduler + "
                        "ChatTaskDispatcher），不经过设备 Hand；"
                        "请在 App 内直接指派。")
            return
        command = cfg.get("command", [])
        if not command or not os.path.exists(command[0]):
            self._error(conn, session_key, envelope, seq + 1, ERR_AGENT_NOT_FOUND,
                        f"Agent 入口不存在（{run_agent_id}）：请先在设备上确认 Agent 已安装。")
            return
        # 执行：走统一分派（按注册行 execution：cli 走子进程，
        # internal 走 App 内任务引擎——后者在 Hand 上抛错，见上）。
        # 旧的 run-grok.sh / run-codex.sh wrapper 不再使用：grok 直接调
        # 二进制（--always-approve --sandbox workspace --output-format plain，
        # $2 为空的 bug 不再存在），codex 直接调二进制（-s workspace-write
        # 保留，stdin 恒为 /dev/null）。日志副本只对 grok 写一份（见
        # 注册表的 log_template），不是 shell 重定向。
        log_path = adapter_log_path(reg, self.device_id, task_id) if reg else None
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
                        epoch=int(snap.get("epoch", 1)), control_stopped=False,
                        agent_id=run_agent_id, folder=folder)
        next_seq = seq + 1
        # 2026-11-11 控制台 WebSocket：run 真正开始（只发真实事件）。
        # finished 用守卫保证所有出口只发一次。
        self.publish_event(client_id, "agent.run.started",
                           {"task_id": task_id, "agent_id": run_agent_id,
                            "folder": folder})
        finished_sent = False

        def _finish_run(status: str, detail: str) -> None:
            nonlocal finished_sent
            if finished_sent:
                return
            finished_sent = True
            self.publish_event(client_id, "agent.run.finished",
                               {"task_id": task_id, "agent_id": run_agent_id,
                                "status": status, "detail": detail})

        def _on_line(line: str) -> None:
            nonlocal next_seq
            message = line.rstrip("\n")[-1000:]
            # 先发 WS 事件再回密封 progress：密封连接断了 WS 侧也不丢行。
            self.publish_event(client_id, "agent.run.progress",
                               {"task_id": task_id, "agent_id": run_agent_id,
                                "message": message})
            self._send(conn, session_key, envelope, "cross_device_progress",
                       {"message": message}, next_seq)
            next_seq += 1

        owned_proc = []

        def _register_proc(proc) -> None:
            with self.process_lock:
                owned_proc.append(proc)
                self.processes[task_id] = proc
                self.process_attempts[task_id] = attempt_id
                if task_id in self.revoked_tasks:
                    self.task_meta[task_id]["control_stopped"] = True
                    self._kill_process(task_id)

        if cfg.get("protocol") == "acp":
            env = dict(os.environ); env.update(cfg.get("env", {}) or {})
            self._do_run_acp(conn, session_key, envelope, seq, task_id, run_agent_id,
                             folder, prompt, command, env, timeout_s, attempt_id,
                             client_id, staging,
                             conversation_id=str(args.get("conversation_id") or ""),
                             conversation_continuity=str(args.get("conversation_continuity") or ""),
                             model_id=str(args.get("model_id") or ""),
                             acp_options=(json.loads(args["acp_options"])
                                          if str(args.get("acp_options") or "").strip().startswith("{")
                                          else {}))
            return
        try:
            entry = dict(reg)
            entry["command"] = command
            returncode, output, timed_out = run_agent_entry(
                entry, prompt, task_id, folder,
                env_extra=cfg.get("env", {}) or {}, timeout_s=timeout_s,
                on_line=_on_line, log_path=log_path,
                register_proc=_register_proc, connection=conn)
            result = {"output": output[-MAX_OUTPUT_CHARS:]}
            if returncode == 0 and not timed_out and staging is not None:
                with self.process_lock:
                    if not self._was_control_stopped(task_id):
                        result = self._save_artifact(envelope, client_id, attempt_id, staging.name, result["output"])
        except ValueError:
            _finish_run("error", "产物类型或大小不受支持。")
            self._error(conn, session_key, envelope, next_seq, "artifact_invalid", "产物类型或大小不受支持。")
            return
        except InternalAgentExecution as e:
            _finish_run("error", str(e)[:200])
            self._error(conn, session_key, envelope, seq + 1, ERR_AGENT_NOT_FOUND,
                        str(e))
            return
        except (BrokenPipeError, ConnectionError):
            # 客户端已断开：杀掉子进程，不再回包。
            # 注意顺序：BrokenPipeError/ConnectionError 都是 OSError 的
            # 子类，必须放在 except OSError 之前，否则这个分支永远是
            # 死代码（旧版就是这个 bug：断开时 _kill_process 没跑到，
            # _error 里再抛一次才由外层关连接）。
            _finish_run("stopped", "客户端已断开，执行已终止。")
            # 只杀本次执行自己的进程：任务可能已被新轮次接管。
            for own in owned_proc:
                self._kill_proc(own)
            return
        except OSError as e:
            _finish_run("error", f"无法启动 Agent：{e}"[:200])
            self._error(conn, session_key, envelope, seq + 1, ERR_AGENT_NOT_FOUND,
                        f"无法启动 Agent：{e}")
            return
        finally:
            if staging is not None:
                staging.cleanup()
            with self.process_lock:
                mine = owned_proc[0] if owned_proc else None
                self._release_if_owned(task_id, mine)
                superseded = mine is not None and mine.pid in self.superseded_pids
                if mine is not None:
                    self.superseded_pids.discard(mine.pid)
        if superseded:
            _finish_run("stopped", "此执行轮次已被新的轮次取代，已终止。")
            self._error(conn, session_key, envelope, next_seq, "stale_attempt",
                        "此执行轮次已被新的轮次取代，已终止。")
            return
        if timed_out:
            _finish_run("timeout", f"Agent 执行超时（{int(timeout_s)} 秒）：已终止。")
            self._error(conn, session_key, envelope, next_seq, ERR_AGENT_TIMEOUT,
                        f"Agent 执行超时（{int(timeout_s)} 秒）：已终止。")
            return
        if returncode is not None and returncode < 0:
            # 负退出码 = 被信号杀死。SIGTERM/SIGKILL 且是控制停掉的，
            # 走 remote_controlled_stop；否则按失败。
            if self._was_control_stopped(task_id):
                _finish_run("stopped", "已按控制指令停止。")
                self._error(conn, session_key, envelope, next_seq,
                            ERR_REMOTE_CONTROLLED_STOP, "已按控制指令停止。")
                return
            _finish_run("error", f"Agent 被信号终止（退出码 {returncode}）。")
            self._error(conn, session_key, envelope, next_seq, ERR_EXECUTION_FAILED,
                        f"Agent 被信号终止（退出码 {returncode}）。")
            return
        if returncode != 0 and cfg.get("_discovered") and is_model_error_output(output):
            new_model = self.discovery.reprobe_models_for(run_agent_id)
            if new_model and new_model != cfg.get("_selected_model"):
                retry_cfg = self.agent_config(run_agent_id) or {}
                retry_cmd = retry_cfg.get("command", [])
                if retry_cmd and os.path.exists(retry_cmd[0]):
                    entry2 = dict(reg); entry2["command"] = retry_cmd
                    rc2, out2, to2 = run_agent_entry(
                        entry2, prompt, task_id, folder,
                        env_extra=cfg.get("env", {}) or {}, timeout_s=timeout_s,
                        on_line=_on_line, log_path=log_path,
                        register_proc=_register_proc, connection=conn)
                    if rc2 == 0 and not to2:
                        _finish_run("ok", "执行完成。")
                        self._send(conn, session_key, envelope, "cross_device_result",
                                   {"output": out2[-MAX_OUTPUT_CHARS:]}, next_seq)
                        return
        if returncode != 0:
            _finish_run("error", f"Agent 执行失败（退出码 {returncode}）。")
            self._error(conn, session_key, envelope, next_seq, ERR_EXECUTION_FAILED,
                        f"Agent 执行失败（退出码 {returncode}）：\n"
                        + output[-2000:])
            return
        _finish_run("ok", "执行完成。")
        if self._was_control_stopped(task_id):
            self._error(conn, session_key, envelope, next_seq, ERR_REMOTE_CONTROLLED_STOP, "已按控制指令停止。")
            return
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


# --------------------------------------------------------------------------
# mDNS 广播（局域网发现，stdlib-only，无第三方依赖）
# --------------------------------------------------------------------------
# Hand 启动后广播 `_wherevercode._tcp`，App 的 NsdManager 发现即列出。
# 只做最小实现：响应 PTR/SRV/TXT/A 查询 + 启动时与每 120 秒主动宣告。
# TXT 只含设备 id 与公钥指纹（可公开显示的摘要，不是密钥）与能力；
# 配对码绝不进 TXT。广播失败（端口被占、无组播等）只记日志，
# 绝不影响主服务。


def _dns_encode_name(name: str) -> bytes:
    out = b""
    for label in name.split("."):
        if not label:
            continue
        raw = label.encode("utf-8")
        out += bytes([len(raw)]) + raw
    return out + b"\x00"


def _dns_decode_name(msg: bytes, off: int) -> tuple[str, int]:
    labels: list[str] = []
    jumped = False
    next_off = off
    for _ in range(32):
        if off >= len(msg):
            break
        length = msg[off]
        if length == 0:
            off += 1
            if not jumped:
                next_off = off
            break
        if length & 0xC0 == 0xC0:
            if off + 1 >= len(msg):
                break
            pointer = ((length & 0x3F) << 8) | msg[off + 1]
            if not jumped:
                next_off = off + 2
            off = pointer
            jumped = True
            continue
        off += 1
        if off + length > len(msg):
            break
        labels.append(msg[off:off + length].decode("utf-8", "replace"))
        off += length
    return ".".join(labels), next_off


def _mdns_build_response(
    instance: str, hostname: str, lan_ip: str | None, port: int,
    device_id: str, fingerprint: str,
) -> bytes:
    """宣告/应答共用的 DNS 报文：PTR + SRV + TXT (+ A)。不用名字压缩。"""
    service = MDNS_SERVICE_TYPE
    records: list[bytes] = []
    # PTR: _wherevercode._tcp.local → <instance>._wherevercode._tcp.local
    target = _dns_encode_name(instance + "." + service)
    records.append(
        _dns_encode_name(service) + struct.pack(">HHIH", 12, 1, 120, len(target)) + target
    )
    # SRV: <instance> → 0 0 <port> <hostname>.local
    srv_target = _dns_encode_name(hostname + ".local")
    srv_rdata = struct.pack(">HHH", 0, 0, port) + srv_target
    records.append(
        _dns_encode_name(instance + "." + service)
        + struct.pack(">HHIH", 33, 1, 120, len(srv_rdata)) + srv_rdata
    )
    # TXT: id / fp / caps（长度字节 + 键值串）。
    txt_parts = []
    for kv in (f"id={device_id}", f"fp={fingerprint}", "caps=hand"):
        raw = kv.encode("utf-8")
        txt_parts.append(bytes([len(raw)]) + raw)
    txt_rdata = b"".join(txt_parts)
    records.append(
        _dns_encode_name(instance + "." + service)
        + struct.pack(">HHIH", 16, 1, 120, len(txt_rdata)) + txt_rdata
    )
    # A: <hostname>.local → LAN IP（拿不到 IP 时不发 A 记录）。
    if lan_ip:
        try:
            a_rdata = socket.inet_aton(lan_ip)
            records.append(
                _dns_encode_name(hostname + ".local")
                + struct.pack(">HHIH", 1, 1, 120, len(a_rdata)) + a_rdata
            )
        except OSError:
            pass
    header = struct.pack(">HHHHHH", 0, 0x8400, 0, len(records), 0, 0)
    return header + b"".join(records)


def _mdns_lan_ip() -> str | None:
    """本机 LAN IP（只建 UDP socket 问路由，不发任何流量）。"""
    for target in ("192.168.1.1", "10.0.0.1", "8.8.8.8"):
        try:
            s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            try:
                s.connect((target, 80))
                ip = s.getsockname()[0]
            finally:
                s.close()
            if ip and not ip.startswith("127."):
                return ip
        except OSError:
            continue
    return None


def _mdns_safe_label(value: str) -> str:
    """DNS label 安全化：只留字母数字与 -/_，其余改 -，空了回落 host。"""
    out = "".join(c if c.isalnum() or c in ("-", "_") else "-" for c in value).strip("-")
    return out or "hand"


class MdnsAdvertiser(threading.Thread):
    """mDNS 广播线程（daemon，失败自停，不杀主服务）。

    行为：绑定 224.0.0.251:5353，收查询、回 PTR/SRV/TXT/A；
    启动时宣告一次、之后每 120 秒再宣告一次（被动发现者也能看到）。
    """

    def __init__(self, hand: "HandServer") -> None:
        super().__init__(daemon=True, name="mdns-advertiser")
        self.hand = hand
        self.instance = _mdns_safe_label(hand.device_id)
        self.hostname = _mdns_safe_label(socket.gethostname())
        self.lan_ip = _mdns_lan_ip()
        self.sock: socket.socket | None = None
        self.stopped = threading.Event()

    def _announce(self) -> None:
        if self.sock is None:
            return
        try:
            packet = _mdns_build_response(
                self.instance, self.hostname, self.lan_ip, self.hand.port,
                self.hand.device_id, self.hand.fingerprint(),
            )
            self.sock.sendto(packet, (MDNS_GROUP, MDNS_PORT))
        except OSError:
            pass

    def _answer(self, msg: bytes, addr) -> None:
        if len(msg) < 12 or (msg[2] & 0x80):
            return  # 不是查询不回
        qdcount = struct.unpack(">H", msg[4:6])[0]
        off = 12
        asked = False
        for _ in range(qdcount):
            name, off = _dns_decode_name(msg, off)
            if off + 4 > len(msg):
                return
            qtype = struct.unpack(">H", msg[off:off + 2])[0]
            off += 4
            if qtype in (12, 33, 16, 1, 255) and name in (
                MDNS_SERVICE_TYPE,
                self.instance + "." + MDNS_SERVICE_TYPE,
                self.hostname + ".local",
            ):
                asked = True
        if not asked:
            return
        self._announce()

    def run(self) -> None:
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                sock.bind(("", MDNS_PORT))
            except OSError:
                # 5353 已被系统 mDNS 服务占住：广播不了，只记日志、不报错。
                print("mDNS: 端口 5353 已被占用，局域网广播停用（手动 IP 配对仍可用）", flush=True)
                return
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 255)
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_LOOP, 1)
            mreq = socket.inet_aton(MDNS_GROUP) + socket.inet_aton("0.0.0.0")
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_ADD_MEMBERSHIP, mreq)
            sock.settimeout(5)
            self.sock = sock
        except OSError as e:
            print(f"mDNS: 广播启动失败（{e}），局域网发现停用", flush=True)
            return
        self._announce()
        last_announce = time.monotonic()
        while not self.stopped.is_set():
            try:
                msg, addr = self.sock.recvfrom(2048)
                self._answer(msg, addr)
            except socket.timeout:
                pass
            except OSError:
                break
            if time.monotonic() - last_announce >= 120:
                self._announce()
                last_announce = time.monotonic()
        try:
            self.sock.close()
        except OSError:
            pass


def start_mdns_advertiser(hand: "HandServer") -> MdnsAdvertiser | None:
    """启动 mDNS 广播（best-effort）：任何异常都只记日志、不抛错。"""
    try:
        adv = MdnsAdvertiser(hand)
        adv.start()
        return adv
    except Exception as e:  # noqa: BLE001 - 广播绝不能拖垮主服务
        print(f"mDNS: 广播启动失败（{e}），局域网发现停用", flush=True)
        return None


HAND_DISCOVERY_PORT = 48766
HAND_DISCOVERY_PROBE = b"WHEREVERCODE-HAND-DISCOVER/1"


def detect_lan_ip(peer_host: str | None = None) -> str:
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
        raise ValueError("QR payload too long")
    _, ec_len, b1, d1, b2, d2 = _QR_EC_L_TABLE[version]
    total_data_cw = b1 * d1 + b2 * d2
    count_bits = 8 if version < 10 else 16
    bits: list[int] = []

    def _push_bits(val: int, length: int) -> None:
        for shift in range(length - 1, -1, -1):
            bits.append((val >> shift) & 1)

    _push_bits(0b0100, 4)
    _push_bits(len(payload), count_bits)
    for byte in payload:
        _push_bits(byte, 8)
    cap_bits = total_data_cw * 8
    _push_bits(0, min(4, cap_bits - len(bits)))
    while len(bits) % 8 != 0:
        bits.append(0)
    data_cw = [sum(bits[i + k] << (7 - k) for k in range(8)) for i in range(0, len(bits), 8)]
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
    for r0 in _QR_ALIGNMENT_CENTERS[version]:
        for c0 in _QR_ALIGNMENT_CENTERS[version]:
            if is_func[r0][c0]:
                continue
            for dr in range(-2, 3):
                for dc in range(-2, 3):
                    _set_func(r0 + dr, c0 + dc, max(abs(dr), abs(dc)) != 1)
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
                    score += 3 if run == 5 else (1 if run > 5 else 0)
                else:
                    run = 1
        for c in range(size):
            run = 1
            for r in range(1, size):
                if mat[r][c] == mat[r - 1][c]:
                    run += 1
                    score += 3 if run == 5 else (1 if run > 5 else 0)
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
            [(not modules[r][c]) if (not is_func[r][c] and _mask_cond(mask_id, r, c)) else modules[r][c] for c in range(size)]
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
    matrix = encode_qr_matrix(text)
    size = len(matrix)
    padded_w = size + quiet_zone * 2
    grid: list[list[bool]] = [[False] * padded_w for _ in range(quiet_zone)]
    for row in matrix:
        grid.append([False] * quiet_zone + list(row) + [False] * quiet_zone)
    for _ in range(quiet_zone):
        grid.append([False] * padded_w)
    if len(grid) % 2 == 1:
        grid.append([False] * padded_w)
    lines: list[str] = []
    for r in range(0, len(grid), 2):
        top = grid[r]
        bot = grid[r + 1]
        chars = []
        for c in range(padded_w):
            t_white = not top[c]
            b_white = not bot[c]
            if t_white and b_white:
                chars.append("\u2588")
            elif t_white and not b_white:
                chars.append("\u2580")
            elif not t_white and b_white:
                chars.append("\u2584")
            else:
                chars.append(" ")
        lines.append("".join(chars))
    return "\n".join(lines)


class HandDiscoveryResponder:
    def __init__(self, hand=None, host: str = "0.0.0.0", port: int = HAND_DISCOVERY_PORT,
                 *, device_id: str = "", display_name: str = "", hand_port: int = DEFAULT_PORT,
                 fingerprint: str = "", advertise_host: str = ""):
        self.hand = hand
        self._device_id = device_id or (hand.device_id if hand else "")
        self._display_name = display_name or (hand.display_name if hand else "")
        self._hand_port = hand_port if hand is None else hand.port
        self._fingerprint = fingerprint or (hand.fingerprint() if hand else "")
        self._advertise_host = advertise_host
        self.host = host
        self.port = int(port)
        self._sock: socket.socket | None = None
        self._thread: threading.Thread | None = None
        self._stop = threading.Event()

    def start(self) -> None:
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
        self._thread = threading.Thread(target=self._loop, name="hand-lan-discovery", daemon=True)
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
        t = self._thread
        self._thread = None
        if t is not None and t.is_alive():
            t.join(timeout=2.0)

    def announcement_for(self, peer_addr) -> dict:
        peer_ip = peer_addr[0] if peer_addr else ""
        ann_host = self._advertise_host or (self.host if self.host and self.host != "0.0.0.0" else detect_lan_ip(peer_ip))
        return build_hand_discovery_announcement(
            device_id=self._device_id, display_name=self._display_name,
            host=ann_host, port=int(self._hand_port), fingerprint=self._fingerprint)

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
            if bytes(data).strip() != HAND_DISCOVERY_PROBE:
                continue
            peer_ip = peer_addr[0] if peer_addr else ""
            ann_host = self.host if self.host and self.host != "0.0.0.0" else detect_lan_ip(peer_ip)
            ann = {
                "type": "wherevercode-hand",
                "version": 1,
                "device_id": self._device_id,
                "display_name": self._display_name,
                "host": ann_host,
                "port": int(self._hand_port),
                "fingerprint": self._fingerprint.lower(),
                "capabilities": ["hand"],
            }
            try:
                sock.sendto(json.dumps(ann, ensure_ascii=False).encode("utf-8"), peer_addr)
            except OSError:
                continue


# --------------------------------------------------------------------------
# NAT 打洞（WCN1）：STUN 反射候选 + UDP 可靠流 + 中继信令/转发兜底。
# 线协议见 server/HAND_NAT_PROTOCOL.md。帧内容与 TCP 完全一致
# （4 字节大端长度 + hello/密封信封），加密边界不变；中继只转发
# 密封帧与 hello，打不开信封。未配中继时只开 UDP 直连监听。
# --------------------------------------------------------------------------

NAT_MAGIC = b"WCN1"
NAT_VERSION = 1
NAT_DATA, NAT_ACK, NAT_FIN, NAT_PING, NAT_PONG, NAT_PROBE, NAT_PROBE_ACK = 1, 2, 3, 4, 5, 6, 7
NAT_HEADER = struct.Struct(">4sBBH8sIIH")
NAT_MAX_PAYLOAD = 1100
NAT_WINDOW_BYTES = 64 * NAT_MAX_PAYLOAD
NAT_REORDER_MAX = 256
NAT_RTO_INITIAL = 0.3
NAT_RTO_MAX = 2.0
NAT_KEEPALIVE_SECONDS = 15.0
NAT_SESSION_IDLE_SECONDS = 180.0
STUN_MAGIC_COOKIE = 0x2112A442
DEFAULT_STUN_SERVERS = ("stun.l.google.com:19302", "stun1.l.google.com:19302")
RELAY_REGISTER_TTL = 30.0
# punch_id 统一定义（三端一致）：16 字节随机数，信令里 hex 编码为 32 字符，
# PROBE/PROBE_ACK payload 为 16 字节原始值。Android/iOS 生成端同此长度。
NAT_PUNCH_ID_BYTES = 16


def nat_encode_packet(ptype: int, session_id: bytes, seq: int, ack: int, payload: bytes = b"") -> bytes:
    return NAT_HEADER.pack(NAT_MAGIC, NAT_VERSION, ptype, 0, session_id,
                           seq & 0xFFFFFFFF, ack & 0xFFFFFFFF, len(payload)) + payload


def nat_decode_packet(data: bytes):
    if len(data) < NAT_HEADER.size:
        return None
    magic, version, ptype, _flags, session_id, seq, ack, plen = NAT_HEADER.unpack(data[:NAT_HEADER.size])
    if magic != NAT_MAGIC or version != NAT_VERSION or plen != len(data) - NAT_HEADER.size:
        return None
    return ptype, session_id, seq, ack, data[NAT_HEADER.size:]


def parse_host_port(text: str, default_port: int = DEFAULT_PORT):
    text = (text or "").strip()
    if not text:
        return None
    if text.startswith("["):
        host, _, rest = text[1:].partition("]")
        port = int(rest[1:]) if rest.startswith(":") and rest[1:].isdigit() else default_port
        return host, port
    host, sep, port = text.rpartition(":")
    if sep and port.isdigit():
        return host, int(port)
    return text, default_port


def format_host_port(addr) -> str:
    return f"{addr[0]}:{addr[1]}"


def stun_build_binding_request(transaction_id: bytes) -> bytes:
    return struct.pack(">HHI12s", 0x0001, 0, STUN_MAGIC_COOKIE, transaction_id)


def stun_parse_binding_response(data: bytes, transaction_id: bytes):
    """解析 STUN Binding Success Response，返回反射 (ip, port) 或 None。"""
    if len(data) < 20:
        return None
    mtype, mlen, cookie, tid = struct.unpack(">HHI12s", data[:20])
    if mtype != 0x0101 or cookie != STUN_MAGIC_COOKIE or tid != transaction_id:
        return None
    body = data[20:20 + mlen]
    mapped = None
    offset = 0
    while offset + 4 <= len(body):
        atype, alen = struct.unpack(">HH", body[offset:offset + 4])
        value = body[offset + 4:offset + 4 + alen]
        if len(value) < alen:
            break
        if atype in (0x0020, 0x0001) and alen >= 8 and value[1] == 0x01:
            port = struct.unpack(">H", value[2:4])[0]
            ip_bytes = value[4:8]
            if atype == 0x0020:
                port ^= (STUN_MAGIC_COOKIE >> 16)
                ip_bytes = bytes(b ^ c for b, c in zip(ip_bytes, struct.pack(">I", STUN_MAGIC_COOKIE)))
                return socket.inet_ntoa(ip_bytes), port
            mapped = (socket.inet_ntoa(ip_bytes), port)
        offset += 4 + ((alen + 3) // 4) * 4
    return mapped


def stun_reflexive_endpoint(sock: socket.socket, servers, timeout: float = 2.0):
    """用已有 UDP socket 向 STUN 服务器查询反射地址（映射与监听端口一致）。"""
    for entry in servers or ():
        target = parse_host_port(entry, 19302)
        if not target:
            continue
        try:
            addr = (socket.gethostbyname(target[0]), target[1])
        except OSError:
            continue
        tid = os.urandom(12)
        deadline = time.time() + timeout
        try:
            sock.sendto(stun_build_binding_request(tid), addr)
        except OSError:
            continue
        # 注意：此函数只在专用查询 socket 上调用，不与数据面共用 recv。
        while time.time() < deadline:
            sock.settimeout(max(0.05, deadline - time.time()))
            try:
                data, _src = sock.recvfrom(2048)
            except OSError:
                break
            result = stun_parse_binding_response(data, tid)
            if result:
                return result
    return None


class UdpStreamChannel:
    """WCN1 可靠字节流，伪装成 socket 接口（recv/sendall/settimeout/close），
    使 handle_connection 的帧处理逻辑原样复用。send_packet 由传输层注入
    （直连地址或经中继转发）。"""

    def __init__(self, session_id: bytes, send_packet):
        self.session_id = session_id
        self._send_packet = send_packet
        self._cond = threading.Condition()
        self._recv_buf = bytearray()
        self._reorder: dict[int, bytes] = {}
        self._recv_next = 0
        self._peer_fin = False
        self._closed = False
        self._timeout = None
        self._send_next = 0
        self._unacked: dict[int, tuple[bytes, float]] = {}
        self._acked = 0
        self._rto = NAT_RTO_INITIAL
        self.last_activity = time.time()
        self._pump = threading.Thread(target=self._pump_loop, daemon=True)
        self._pump.start()

    # socket 接口 -------------------------------------------------------
    def settimeout(self, timeout) -> None:
        self._timeout = timeout

    def setsockopt(self, *args) -> None:
        pass

    def recv(self, n: int) -> bytes:
        deadline = None if self._timeout is None else time.time() + self._timeout
        with self._cond:
            while not self._recv_buf:
                if self._peer_fin or self._closed:
                    return b""
                wait = 0.5
                if deadline is not None:
                    wait = deadline - time.time()
                    if wait <= 0:
                        raise socket.timeout("udp stream recv timeout")
                self._cond.wait(min(wait, 0.5))
            chunk = bytes(self._recv_buf[:n])
            del self._recv_buf[:n]
            return chunk

    def sendall(self, data: bytes) -> None:
        offset = 0
        while offset < len(data):
            with self._cond:
                while (self._send_next - self._acked) >= NAT_WINDOW_BYTES and not self._closed:
                    self._cond.wait(0.5)
                if self._closed:
                    raise ConnectionError("udp stream closed")
                piece = data[offset:offset + NAT_MAX_PAYLOAD]
                seq = self._send_next
                self._send_next += len(piece)
                self._unacked[seq] = (piece, 0.0)
                offset += len(piece)
                self._cond.notify_all()
        # 等全部确认，保证帧真正到达对端（与 TCP sendall 可靠性对齐）。
        deadline = time.time() + max(30.0, self._timeout or 0)
        with self._cond:
            while self._acked < self._send_next:
                if self._closed:
                    raise ConnectionError("udp stream closed while waiting ack")
                if time.time() > deadline:
                    raise socket.timeout("udp stream ack timeout")
                self._cond.wait(0.5)

    def close(self) -> None:
        with self._cond:
            if self._closed:
                return
            self._closed = True
            self._cond.notify_all()
        try:
            self._send_packet(nat_encode_packet(NAT_FIN, self.session_id, self._send_next, self._recv_next))
        except Exception:
            pass

    # 传输层喂包 --------------------------------------------------------
    def feed(self, ptype: int, seq: int, ack: int, payload: bytes) -> None:
        self.last_activity = time.time()
        with self._cond:
            if ack > self._acked:
                self._acked = ack
                for s in [s for s in self._unacked if s + len(self._unacked[s][0]) <= ack]:
                    del self._unacked[s]
                self._rto = NAT_RTO_INITIAL
            if ptype == NAT_DATA and payload:
                if seq == self._recv_next:
                    self._recv_buf += payload
                    self._recv_next += len(payload)
                    while self._recv_next in self._reorder:
                        nxt = self._reorder.pop(self._recv_next)
                        self._recv_buf += nxt
                        self._recv_next += len(nxt)
                elif seq > self._recv_next and len(self._reorder) < NAT_REORDER_MAX:
                    self._reorder.setdefault(seq, payload)
                self._send_packet(nat_encode_packet(NAT_ACK, self.session_id, 0, self._recv_next))
            elif ptype == NAT_FIN:
                if seq <= self._recv_next:
                    self._peer_fin = True
            elif ptype == NAT_PING:
                self._send_packet(nat_encode_packet(NAT_PONG, self.session_id, 0, self._recv_next))
            self._cond.notify_all()

    def _pump_loop(self) -> None:
        last_ping = time.time()
        while True:
            with self._cond:
                if self._closed:
                    return
                now = time.time()
                due = [(s, p) for s, (p, sent_at) in sorted(self._unacked.items())
                       if now - sent_at >= self._rto]
                ack_now = self._recv_next
                self._cond.wait(0.05)
            for seq, piece in due:
                self._send_packet(nat_encode_packet(NAT_DATA, self.session_id, seq, ack_now, piece))
                with self._cond:
                    if seq in self._unacked:
                        self._unacked[seq] = (piece, time.time())
            if due and all(time.time() - sent >= self._rto for _p, sent in
                           [self._unacked[s] for s, _ in due if s in self._unacked] or [(b"", 0)]):
                self._rto = min(NAT_RTO_MAX, self._rto * 1.5)
            if time.time() - last_ping >= NAT_KEEPALIVE_SECONDS and not self._closed:
                last_ping = time.time()
                self._send_packet(nat_encode_packet(NAT_PING, self.session_id, 0, ack_now))


def load_nat_config(state_dir: str) -> dict:
    cfg = {}
    try:
        with open(os.path.join(os.path.expanduser(state_dir), "nat.json"), encoding="utf-8") as f:
            loaded = json.load(f)
            if isinstance(loaded, dict):
                cfg.update(loaded)
    except (OSError, ValueError):
        pass
    env_map = {"stun_servers": "WHEREVERCODE_HAND_STUN", "relay": "WHEREVERCODE_HAND_RELAY",
               "relay_token": "WHEREVERCODE_HAND_RELAY_TOKEN"}
    for key, env_name in env_map.items():
        if env_name in os.environ:
            cfg[key] = os.environ[env_name]
    return cfg


class NatUdpServer:
    """Hand 侧 UDP 数据面：直连监听 + STUN 反射 + 中继注册/信令/转发。"""

    def __init__(self, hand: "HandServer", host: str, port: int, config: dict | None = None):
        self.hand = hand
        self.host = host
        self.port = port
        cfg = config if config is not None else load_nat_config(hand.state.dir)
        stun_cfg = cfg.get("stun_servers", None)
        if stun_cfg is None:
            self.stun_servers = list(DEFAULT_STUN_SERVERS)
        elif isinstance(stun_cfg, str):
            self.stun_servers = [s.strip() for s in stun_cfg.split(",") if s.strip()]
        else:
            self.stun_servers = list(stun_cfg)
        self.relay_addr = parse_host_port(str(cfg.get("relay", "") or ""), DEFAULT_PORT)
        self._relay_secret = str(cfg.get("relay_token", "") or "")
        self.sock: socket.socket | None = None
        self.reflexive = None
        self._channels: dict[bytes, UdpStreamChannel] = {}
        self._channel_routes: dict[bytes, tuple] = {}  # session -> ("direct", addr)|("relay", device_id)
        self._expected_punches: dict[bytes, tuple[str, float]] = {}
        self._lock = threading.Lock()
        self._stopped = threading.Event()
        self._relay_registered_until = 0.0
        self._probe_reply_times: dict[str, float] = {}

    def candidates(self) -> list[str]:
        out = []
        if self.reflexive:
            out.append(format_host_port(self.reflexive))
        try:
            lan = detect_lan_ip()
            if lan:
                out.append(f"{lan}:{self.port}")
        except Exception:
            pass
        return list(dict.fromkeys(out))

    def info(self) -> dict:
        return {"udp_port": self.port,
                "reflexive": format_host_port(self.reflexive) if self.reflexive else "",
                "candidates": self.candidates(),
                "relay": format_host_port(self.relay_addr) if self.relay_addr else ""}

    def start(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind((self.host if self.host else "0.0.0.0", self.port))
        sock.settimeout(0.5)
        self.sock = sock
        threading.Thread(target=self._recv_loop, daemon=True).start()
        threading.Thread(target=self._maintenance_loop, daemon=True).start()

    def stop(self) -> None:
        self._stopped.set()
        with self._lock:
            channels = list(self._channels.values())
            self._channels.clear()
        for channel in channels:
            channel.close()
        if self.sock is not None:
            try:
                self.sock.close()
            except OSError:
                pass

    # 发送路由 ----------------------------------------------------------
    def _send_raw(self, data: bytes, addr) -> None:
        if self.sock is None:
            return
        try:
            self.sock.sendto(data, addr)
        except OSError:
            pass

    def _channel_sender(self, session_id: bytes):
        def send(data: bytes) -> None:
            with self._lock:
                route = self._channel_routes.get(session_id)
            if not route:
                return
            if route[0] == "direct":
                self._send_raw(data, route[1])
            elif route[0] == "relay" and self.relay_addr:
                header = json.dumps({"type": "forward", "from": self.hand.device_id,
                                     "to": route[1]}).encode("utf-8")
                self._send_raw(header + b"\n" + data, self.relay_addr)
        return send

    def _get_channel(self, session_id: bytes, route: tuple, addr) -> UdpStreamChannel:
        with self._lock:
            channel = self._channels.get(session_id)
            if channel is None:
                channel = UdpStreamChannel(session_id, self._channel_sender(session_id))
                self._channels[session_id] = channel
                self._channel_routes[session_id] = route
                threading.Thread(target=self._run_channel, args=(channel, addr),
                                 daemon=True).start()
            elif route[0] == "direct":
                # 直连包到达即升级路由（打洞成功后从中继切直连）。
                self._channel_routes[session_id] = route
            return channel

    def _run_channel(self, channel: UdpStreamChannel, addr) -> None:
        try:
            self.hand.handle_connection(channel, addr)
        finally:
            with self._lock:
                self._channels.pop(channel.session_id, None)
                self._channel_routes.pop(channel.session_id, None)

    # 收包 --------------------------------------------------------------
    def _recv_loop(self) -> None:
        while not self._stopped.is_set():
            try:
                data, addr = self.sock.recvfrom(65535)
            except socket.timeout:
                continue
            except OSError:
                return
            try:
                self._handle_datagram(data, addr)
            except Exception:
                continue  # 单个坏包不杀数据面

    def _handle_datagram(self, data: bytes, addr) -> None:
        if self.relay_addr and addr == self._resolved_relay():
            if self._handle_relay_datagram(data):
                return
        packet = nat_decode_packet(data)
        if packet is None:
            self._maybe_stun_response(data)
            return
        ptype, session_id, seq, ack, payload = packet
        if ptype == NAT_PROBE:
            self._handle_probe(payload, addr)
            return
        if ptype == NAT_PROBE_ACK:
            return  # 本端主动打洞的确认，路由由后续 DATA 建立
        channel = self._get_channel(session_id, ("direct", addr), addr)
        channel.feed(ptype, seq, ack, payload)

    def _handle_probe(self, punch_id: bytes, addr) -> None:
        now = time.time()
        with self._lock:
            expected = self._expected_punches.get(punch_id)
            if expected and expected[1] < now:
                self._expected_punches.pop(punch_id, None)
                expected = None
            # 限速：同一源 1 秒至多回一个 PROBE_ACK，防反射放大。
            last = self._probe_reply_times.get(addr[0], 0.0)
            if now - last < 1.0:
                return
            self._probe_reply_times[addr[0]] = now
        if not expected:
            return  # 未经中继信令约定的 punch_id 不应答
        self._send_raw(nat_encode_packet(NAT_PROBE_ACK, b"\x00" * 8, 0, 0, punch_id), addr)

    # 中继 --------------------------------------------------------------
    _relay_resolved = None

    def _resolved_relay(self):
        if not self.relay_addr:
            return None
        if self._relay_resolved is None:
            try:
                self._relay_resolved = (socket.gethostbyname(self.relay_addr[0]), self.relay_addr[1])
            except OSError:
                return None
        return self._relay_resolved

    def _relay_send_json(self, obj: dict) -> None:
        target = self._resolved_relay()
        if target:
            self._send_raw(json.dumps(obj).encode("utf-8"), target)

    def _handle_relay_datagram(self, data: bytes) -> bool:
        head, sep, raw = data.partition(b"\n")
        try:
            msg = json.loads(head.decode("utf-8"))
        except Exception:
            return False
        if not isinstance(msg, dict):
            return False
        mtype = msg.get("type")
        if mtype == "challenge":
            nonce = bytes.fromhex(str(msg.get("nonce", "")))
            proof = hmac.new(self._relay_secret.encode("utf-8"),
                             nonce + self.hand.device_id.encode("utf-8"),
                             hashlib.sha256).hexdigest()
            self._relay_send_json({"type": "register_auth", "device_id": self.hand.device_id,
                                   "role": "hand", "proof": proof})
            return True
        if mtype == "registered":
            self._relay_registered_until = time.time() + RELAY_REGISTER_TTL
            observed = parse_host_port(str(msg.get("observed", "")), self.port)
            if observed:
                self.reflexive = observed
            return True
        if mtype == "punch_request":
            self._on_punch_request(msg)
            return True
        if mtype == "forward" and sep:
            packet = nat_decode_packet(raw)
            if packet is None:
                return True
            ptype, session_id, seq, ack, payload = packet
            if ptype in (NAT_PROBE, NAT_PROBE_ACK):
                return True
            from_device = str(msg.get("from", ""))
            channel = self._get_channel(session_id, ("relay", from_device),
                                         ("relay", from_device))
            channel.feed(ptype, seq, ack, payload)
            return True
        return False

    def _on_punch_request(self, msg: dict) -> None:
        try:
            punch_id = bytes.fromhex(str(msg.get("punch_id", "")))
        except ValueError:
            return
        if len(punch_id) != NAT_PUNCH_ID_BYTES:
            return  # punch_id 长度不符协议（16 字节）：不回 accept、不登记预期
        from_device = str(msg.get("from", ""))
        with self._lock:
            self._expected_punches[punch_id] = (from_device, time.time() + 30.0)
        # 回 punch_accept（经中继），并主动向 App 候选打洞（同时打开）。
        self._relay_send_json({"type": "punch_accept", "from": self.hand.device_id,
                               "to": from_device, "punch_id": punch_id.hex(),
                               "candidates": self.candidates()})
        targets = list(msg.get("candidates") or [])
        if msg.get("observed"):
            targets.append(str(msg["observed"]))
        for entry in dict.fromkeys(targets):
            target = parse_host_port(str(entry), self.port)
            if target:
                for _ in range(3):
                    self._send_raw(nat_encode_packet(NAT_PROBE, b"\x00" * 8, 0, 0, punch_id),
                                   target)

    def _maintenance_loop(self) -> None:
        last_stun = 0.0
        last_register = 0.0
        while not self._stopped.wait(1.0):
            now = time.time()
            if self.stun_servers and now - last_stun >= 300.0:
                last_stun = now
                # STUN 必须从监听 socket 发出映射才对；响应在 _recv_loop
                # 里被忽略，故这里用临时 socket 绑同端口不可行，改用
                # 监听 socket 发请求、专用等待表收响应。
                self._stun_via_listener()
            if self.relay_addr and now - last_register >= 15.0:
                last_register = now
                self._relay_send_json({"type": "register", "device_id": self.hand.device_id,
                                       "role": "hand"})
            with self._lock:
                idle = [sid for sid, ch in self._channels.items()
                        if now - ch.last_activity > NAT_SESSION_IDLE_SECONDS]
                channels = [self._channels.pop(sid) for sid in idle]
                for sid in idle:
                    self._channel_routes.pop(sid, None)
            for channel in channels:
                channel.close()

    def _stun_via_listener(self) -> None:
        # 从监听 socket 发 STUN 请求，响应由 _recv_loop 的 STUN 分支回收。
        for entry in self.stun_servers:
            target = parse_host_port(entry, 19302)
            if not target:
                continue
            try:
                addr = (socket.gethostbyname(target[0]), target[1])
            except OSError:
                continue
            tid = os.urandom(12)
            with self._lock:
                self._stun_pending = (tid, time.time() + 3.0)
            self._send_raw(stun_build_binding_request(tid), addr)
            return

    _stun_pending = None

    def _maybe_stun_response(self, data: bytes) -> bool:
        with self._lock:
            pending = self._stun_pending
        if not pending or pending[1] < time.time():
            return False
        result = stun_parse_binding_response(data, pending[0])
        if result:
            self.reflexive = result
            with self._lock:
                self._stun_pending = None
            return True
        return False


class NatRelayServer:
    """中继服务：注册表 + 打洞信令转发 + 数据转发兜底。不解密任何帧。"""

    def __init__(self, host: str, port: int, secret: str):
        self.host = host
        self.port = port
        self._secret = secret
        self.sock: socket.socket | None = None
        self._registry: dict[str, tuple[tuple, float]] = {}
        self._challenges: dict[str, tuple[bytes, float]] = {}
        self._lock = threading.Lock()
        self._stopped = threading.Event()
        self._rate: dict[str, list[float]] = {}

    def start(self) -> None:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind((self.host if self.host else "0.0.0.0", self.port))
        sock.settimeout(0.5)
        self.sock = sock
        threading.Thread(target=self._loop, daemon=True).start()

    def stop(self) -> None:
        self._stopped.set()
        if self.sock is not None:
            try:
                self.sock.close()
            except OSError:
                pass

    def _send_json(self, obj: dict, addr) -> None:
        try:
            self.sock.sendto(json.dumps(obj).encode("utf-8"), addr)
        except OSError:
            pass

    def _rate_ok(self, ip: str) -> bool:
        now = time.time()
        with self._lock:
            hits = [t for t in self._rate.get(ip, []) if now - t < 10.0]
            hits.append(now)
            self._rate[ip] = hits
            return len(hits) <= 600

    def _loop(self) -> None:
        while not self._stopped.is_set():
            try:
                data, addr = self.sock.recvfrom(65535)
            except socket.timeout:
                continue
            except OSError:
                return
            if not self._rate_ok(addr[0]):
                continue
            try:
                self._handle(data, addr)
            except Exception:
                continue

    def _registered_addr(self, device_id: str):
        with self._lock:
            entry = self._registry.get(device_id)
            if entry and entry[1] > time.time():
                return entry[0]
            self._registry.pop(device_id, None)
            return None

    def _handle(self, data: bytes, addr) -> None:
        head, sep, raw = data.partition(b"\n")
        try:
            msg = json.loads(head.decode("utf-8"))
        except Exception:
            return
        if not isinstance(msg, dict):
            return
        mtype = msg.get("type")
        if mtype == "register":
            device_id = str(msg.get("device_id", ""))
            if not device_id:
                return
            nonce = os.urandom(16)
            with self._lock:
                self._challenges[device_id] = (nonce, time.time() + 30.0)
            self._send_json({"type": "challenge", "nonce": nonce.hex()}, addr)
            return
        if mtype == "register_auth":
            device_id = str(msg.get("device_id", ""))
            with self._lock:
                challenge = self._challenges.pop(device_id, None)
            if not challenge or challenge[1] < time.time():
                return
            expected = hmac.new(self._secret.encode("utf-8"),
                                challenge[0] + device_id.encode("utf-8"),
                                hashlib.sha256).hexdigest()
            if not hmac.compare_digest(expected, str(msg.get("proof", ""))):
                return
            with self._lock:
                self._registry[device_id] = (addr, time.time() + RELAY_REGISTER_TTL)
            self._send_json({"type": "registered", "observed": format_host_port(addr)}, addr)
            return
        if mtype in ("punch_request", "punch_accept"):
            from_device = str(msg.get("from", ""))
            to_device = str(msg.get("to", ""))
            # 信令只认已注册且源地址与注册一致的发送方。
            if self._registered_addr(from_device) != addr:
                return
            target = self._registered_addr(to_device)
            if not target:
                self._send_json({"type": "peer_offline", "to": to_device}, addr)
                return
            forwarded = dict(msg)
            forwarded["observed"] = format_host_port(addr)
            self._send_json(forwarded, target)
            return
        if mtype == "forward" and sep:
            from_device = str(msg.get("from", ""))
            to_device = str(msg.get("to", ""))
            if self._registered_addr(from_device) != addr:
                return
            target = self._registered_addr(to_device)
            if target:
                try:
                    self.sock.sendto(data, target)
                except OSError:
                    pass
            return



def start_tcp_relay_bridge(hand: "HandServer", relay_addr: str,
                           shared_secret: str) -> None:
    """Outbound TCP relay: register device_id, bridge DATA frames into
    handle_connection via per-control-session socketpairs. Replies are
    tagged with the session id so the relay routes them only to the
    originating control. Disconnect closes every session both ends."""
    try:
        from relay_tcp_client import RelayTcpClient
    except ImportError:
        print("tcp relay unavailable: relay_tcp_client missing", flush=True)
        return None
    lock = threading.Lock()
    sessions: dict = {}  # session_id -> relay_end socket
    client_holder: dict = {}

    def close_session(session_id: bytes) -> None:
        with lock:
            sock = sessions.pop(session_id, None)
        if sock is not None:
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                sock.close()
            except OSError:
                pass

    def ensure_session(session_id: bytes) -> socket.socket:
        with lock:
            existing = sessions.get(session_id)
            if existing is not None:
                return existing
            relay_end, conn_end = socket.socketpair()
            sessions[session_id] = relay_end
        threading.Thread(
            target=hand.handle_connection,
            args=(conn_end, ("tcp-relay", relay_addr)),
            daemon=True, name="tcp-relay-hand").start()

        def reply_pump() -> None:
            try:
                while True:
                    payload = read_frame(relay_end, timeout=3600)
                    client_holder["client"].send_data(payload, session_id)
            except (ConnectionError, ValueError, OSError):
                pass
            finally:
                close_session(session_id)

        threading.Thread(target=reply_pump, daemon=True,
                         name="tcp-relay-reply").start()
        return relay_end

    def on_data(session_id: bytes, body: bytes) -> None:
        sock = ensure_session(session_id)
        try:
            write_frame(sock, body)
        except OSError:
            close_session(session_id)

    def on_disconnect() -> None:
        with lock:
            ids = list(sessions)
        for session_id in ids:
            close_session(session_id)

    client = RelayTcpClient(relay_addr, shared_secret, "hand",
                            hand.device_id, on_data=on_data,
                            on_disconnect=on_disconnect)
    client_holder["client"] = client
    client.start()
    print(f"tcp relay outbound to {relay_addr} device={hand.device_id}",
          flush=True)
    return client


_active_hand = None
_tcp_relay_client = None
_tcp_relay_lock = threading.Lock()


def set_tcp_relay(relay_addr: str, shared_secret: str) -> dict:
    global _tcp_relay_client
    with _tcp_relay_lock:
        old = _tcp_relay_client
        _tcp_relay_client = None
        if old is not None:
            try:
                old.close()
            except Exception:
                pass
        hand = _active_hand
        if hand is None:
            return {"addr": "", "registered": False,
                    "last_error": "hand not running"}
        hand.tcp_relay_addr = relay_addr or ""
        hand.tcp_relay_secret = shared_secret or ""
        if relay_addr:
            _tcp_relay_client = start_tcp_relay_bridge(
                hand, relay_addr, shared_secret or "")
    return tcp_relay_state()


def tcp_relay_state() -> dict:
    hand = _active_hand
    addr = getattr(hand, "tcp_relay_addr", "") if hand is not None else ""
    client = _tcp_relay_client
    return {
        "addr": addr or "",
        "registered": bool(client is not None and client.registered.is_set()),
        "last_error": getattr(client, "last_error", "") if client else "",
    }

def resolve_tcp_relay_config(tcp_relay: str = "", tcp_relay_secret: str = "",
                             env=None) -> tuple:
    """Relay auto-config source for device_status.

    Explicit serve args win. Otherwise fall back to environment so a
    boot script can point at the relay token file without putting the
    secret on the command line:
      WHEREVERCODE_TCP_RELAY_ADDR=host:port
      WHEREVERCODE_TCP_RELAY_TOKEN_FILE=/path/to/token.txt
    (WHEREVERCODE_TCP_RELAY_TOKEN is also accepted.)
    Without this, a Hand started bare (Xiaomi 12, 2026-12-17) has
    tcp_relay_addr empty, device_status supplies nothing, and the
    App host auto-fetch stays missing_secret forever.
    """
    env = os.environ if env is None else env
    addr = (tcp_relay or env.get("WHEREVERCODE_TCP_RELAY_ADDR", "")).strip()
    secret = (tcp_relay_secret or "").strip()
    if not secret:
        secret = env.get("WHEREVERCODE_TCP_RELAY_TOKEN", "").strip()
    if not secret:
        token_file = env.get("WHEREVERCODE_TCP_RELAY_TOKEN_FILE", "").strip()
        if token_file:
            try:
                with open(token_file, encoding="utf-8") as fh:
                    secret = fh.read().strip()
            except OSError:
                secret = ""
    return addr, secret


def serve(state_dir: str, device_id: str, display_name: str, host: str, port: int, tcp_relay: str = "", tcp_relay_secret: str = "") -> None:
    tcp_relay, tcp_relay_secret = resolve_tcp_relay_config(
        tcp_relay, tcp_relay_secret)
    hand = HandServer(state_dir, device_id, display_name, port)
    global _active_hand, _tcp_relay_client
    _active_hand = hand
    try:
        recovered = hand.recover_update_transaction()
    except OSError as e:
        print(f"update transaction recovery failed: {e}", flush=True)
        raise
    if recovered == "rolled_back":
        # 文件已恢复旧版对，但本进程加载的可能是半套代码：
        # 退出让 supervisor/watchdog 以旧版文件重新拉起。
        print("update transaction rolled back; exiting for restart",
              flush=True)
        os._exit(0)
    hand.discovery.start()
    nat_server = None
    try:
        nat_server = NatUdpServer(hand, host, port)
        nat_server.start()
        hand.nat_server = nat_server
        print(f"nat udp listening on {host}:{port} (STUN 打洞 + 中继兜底）", flush=True)
    except OSError as e:
        nat_server = None
        print(f"nat udp unavailable ({e})", flush=True)
    lan_responder: HandDiscoveryResponder | None = None
    try:
        lan_responder = HandDiscoveryResponder(
            hand,
            host="0.0.0.0" if host in ("", "0.0.0.0") else host,
            port=HAND_DISCOVERY_PORT,
        )
        lan_responder.start()
    except OSError as e:
        lan_responder = None
        print(f"UDP discovery unavailable ({e})", flush=True)
    try:
        with ThreadedHandServer((host, port), HandConnectionHandler, hand) as server:
            print(f"hand server listening on {host}:{port} device={device_id}", flush=True)
            print(f"fingerprint: {hand.fingerprint()}", flush=True)
            code = hand.rotate_pair_code()
            print(f"pair code: {code}（5 分钟一次性有效，成功配对后立即作废；刷新：wherevercode-hand pair-code --rotate）", flush=True)
            try:
                lan_ip = host if host not in ("", "0.0.0.0") else detect_lan_ip()
                pair_link = build_hand_pairing_link(
                    host=lan_ip,
                    port=port,
                    fingerprint=hand.fingerprint(),
                    code=code,
                    display_name=hand.display_name,
                    device_id=hand.device_id,
                )
                print(f"pairing link: {pair_link}", flush=True)
                print(render_qr_terminal(pair_link), flush=True)
            except Exception as e:
                print(f"pairing qr unavailable: {e}", flush=True)
            print(f"state dir: {hand.state.dir}", flush=True)
            if lan_responder is not None:
                print(f"lan discovery enabled: udp/{lan_responder.port}", flush=True)
            # 自更新看门狗凭它判断新版是不是真的起来了。
            hand.mark_healthy_start()
            hand.tcp_relay_addr = tcp_relay
            hand.tcp_relay_secret = tcp_relay_secret
            if tcp_relay:
                _tcp_relay_client = start_tcp_relay_bridge(
                    hand, tcp_relay, tcp_relay_secret)
            # 局域网发现：mDNS 广播（best-effort，失败不影响主服务）。
            start_mdns_advertiser(hand)
            try:
                server.serve_forever()
            except KeyboardInterrupt:
                pass
    finally:
        if nat_server is not None:
            nat_server.stop()
        hand.close_acp_conversations()
        if lan_responder is not None:
            lan_responder.stop()


# --------------------------------------------------------------------------
# CLI
# --------------------------------------------------------------------------

def default_agents_path(state_dir: str) -> str:
    return os.path.join(os.path.expanduser(state_dir), "agents.json")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="WhereverCode remote Hand server")
    parser.add_argument("--state-dir", default="~/.wherevercode/hand-server")
    parser.add_argument("--device-id", default=socket.gethostname())
    parser.add_argument("--display-name", default=socket.gethostname())
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT)
    sub = parser.add_subparsers(dest="command")

    serve_cmd = sub.add_parser("serve", help="启动 Hand 服务")
    serve_cmd.add_argument("--tcp-relay", default="", help="TCP 中继 host:port（出站注册，代理 VPN 下可用）")
    serve_cmd.add_argument("--tcp-relay-token", default="", help="TCP 中继共享令牌")
    relay_cmd = sub.add_parser("relay", help="启动 NAT 中继（打洞信令 + 转发兜底）")
    relay_cmd.add_argument("--token", default="", help="中继共享令牌（或环境变量 WHEREVERCODE_HAND_RELAY_TOKEN）")
    sub.add_parser("fingerprint", help="打印服务端公钥指纹（SHA-256）")
    sub.add_parser("pair-list", help="列出已记录的客户端配对状态")
    approve = sub.add_parser("pair-approve", help="批准一个待配对的客户端")
    approve.add_argument("device_id")
    pc = sub.add_parser("pair-code", help="查看、轮换或撤销 5 分钟一次性配对码")
    pc.add_argument("--rotate", "--new", action="store_true", dest="rotate", help="生成新一次性配对码（5 分钟有效，旧码立即失效）")
    pc.add_argument("--revoke", action="store_true", help="撤销当前配对码（立即失效）")
    pc.add_argument("--raw", action="store_true", help="只输出 6 位数字配对码")
    pqr = sub.add_parser("pair-qr", help="生成零摩擦配对二维码与配对链接")
    pqr.add_argument("--rotate", action="store_true", help="强制刷新新的 6 位配对码")
    pqr.add_argument("--advertise-host", default="", help="配对链接中对外通告的 IP/主机名")
    pqr.add_argument("--public-host", default="", help="可选公网直连地址")
    pqr.add_argument("--link-only", action="store_true", help="只输出配对链接")
    revoke = sub.add_parser("pair-revoke", help="撤销一个客户端的配对")
    revoke.add_argument("device_id")
    grant = sub.add_parser("grant", help="授权某 agent 访问某文件夹")
    grant.add_argument("agent_id")
    grant.add_argument("folder")
    sub.add_parser("agents", help="列出已注册的 agent 及其可用性")
    sub.add_parser("init-agents", help="写入默认 agents.json（example-agent）")
    sub.add_parser("doctor", help="一键自检：服务探活、指纹、配对状态、Agent 探测")
    # 统一扩展注册表 CLI：注册 / 发现 / 启用三步的入口。
    ext_list = sub.add_parser("extensions", help="列出注册表里的全部扩展（七类）")
    ext_list.add_argument("--kind", default=None,
                          choices=list(EXTENSION_KINDS))
    ext = sub.add_parser("extension", help="注册 / 启用 / 停用 / 删除一个扩展")
    ext_sub = ext.add_subparsers(dest="ext_action")
    reg = ext_sub.add_parser("register", help="注册一个扩展（写自定义行）")
    reg.add_argument("--kind", required=True, choices=list(EXTENSION_KINDS))
    reg.add_argument("--id", required=True)
    reg.add_argument("--json", required=True, help="扩展行 JSON 对象")
    ena = ext_sub.add_parser("enable", help="启用一个扩展")
    ena.add_argument("--kind", required=True, choices=list(EXTENSION_KINDS))
    ena.add_argument("--id", required=True)
    dis = ext_sub.add_parser("disable", help="停用一个扩展（行保留，随时可再启用）")
    dis.add_argument("--kind", required=True, choices=list(EXTENSION_KINDS))
    dis.add_argument("--id", required=True)
    rem = ext_sub.add_parser("remove", help="删除一个自定义行（只能手动删）")
    rem.add_argument("--kind", required=True, choices=list(EXTENSION_KINDS))
    rem.add_argument("--id", required=True)
    sub.add_parser("discover", help="扫描本机已装的 Agent CLI（自动发现）")
    plug = sub.add_parser("plugin", help="运行一个插件")
    plug_sub = plug.add_subparsers(dest="plugin_action")
    plug_run = plug_sub.add_parser("run", help="运行插件")
    plug_run.add_argument("name")
    wh = sub.add_parser("webhook", help="webhook 唤醒（出站叫醒）")
    wh_sub = wh.add_subparsers(dest="webhook_action")
    wh_probe = wh_sub.add_parser("probe", help="发一条 test 唤醒事件探针")
    wh_probe.add_argument("url")
    wh_probe.add_argument("--event", default="task.assigned")
    sub.add_parser("mcp", help="启动 stdio MCP 服务（list/read/write/run）")

    args = parser.parse_args(argv)
    if args.command == "relay":
        relay_secret = args.token or os.environ.get("WHEREVERCODE_HAND_RELAY_TOKEN", "")
        if not relay_secret:
            print("relay 需要 --token 或环境变量 WHEREVERCODE_HAND_RELAY_TOKEN", file=sys.stderr)
            return 2
        relay_server = NatRelayServer(args.host, args.port, relay_secret)
        relay_server.start()
        print(f"nat relay listening on udp {args.host}:{args.port}", flush=True)
        try:
            while True:
                time.sleep(3600)
        except KeyboardInterrupt:
            relay_server.stop()
        return 0
    hand = HandServer(args.state_dir, args.device_id, args.display_name, args.port)

    if args.command in (None, "serve"):
        serve(args.state_dir, args.device_id, args.display_name, args.host,
              args.port, getattr(args, "tcp_relay", ""),
              getattr(args, "tcp_relay_token", ""))
        return 0
    if args.command == "doctor":
        checks = []
        try:
            with socket.create_connection(("127.0.0.1", args.port), timeout=3.0):
                pass
            checks.append(("服务探活", True, f"127.0.0.1:{args.port} 可连接"))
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
    if args.command == "pair-list":
        clients = hand.state.load_json("paired_clients.json", {})
        if not clients:
            print("暂无已记录的客户端。")
            return 0
        print(f"{'DEVICE ID':<25} {'STATUS':<12} {'ADDED AT':<20} {'APPROVED AT'}")
        print("-" * 75)
        for cid, entry in clients.items():
            st = entry.get("status", "UNKNOWN")
            added = time.strftime('%Y-%m-%d %H:%M:%S', time.localtime(entry.get('added_at', 0))) if entry.get('added_at') else '-'
            appr = time.strftime('%Y-%m-%d %H:%M:%S', time.localtime(entry.get('approved_at', 0))) if entry.get('approved_at') else '-'
            print(f"{cid:<25} {st:<12} {added:<20} {appr}")
        return 0
    if args.command == "pair-approve":
        with hand.state.lock:
            clients = hand.state.load_json("paired_clients.json", {})
            entry = clients.get(args.device_id)
            if entry is None:
                print(f"未知设备：{args.device_id}（先让 App 发一次 hello）", file=sys.stderr)
                return 1
            now = int(time.time())
            entry["status"] = "APPROVED"
            entry["approved_at"] = now
            clients[args.device_id] = entry
            hand.state.save_json("paired_clients.json", clients)
            hand.state.audit({"event": "pair_approved", "client": args.device_id, "via": "cli_approve"})
        print(f"已批准设备配对：{args.device_id}")
        return 0
    if args.command == "pair-qr":
        code = hand.rotate_pair_code() if args.rotate else hand.get_or_create_pair_code()
        resolved_host = (args.advertise_host or args.host or "").strip()
        if not resolved_host or resolved_host == "0.0.0.0":
            resolved_host = detect_lan_ip()
        link = build_hand_pairing_link(
            host=resolved_host,
            port=hand.port,
            fingerprint=hand.fingerprint(),
            code=code,
            display_name=hand.display_name,
            device_id=hand.device_id,
            public_host=args.public_host,
        )
        if args.link_only:
            print(link)
            return 0
        print(f"配对码: {code}")
        print(f"配对链接: {link}")
        print(render_qr_terminal(link))
        return 0
    if args.command == "pair-code":
        if not args.revoke:
            warn_if_running_hand_mismatch(hand)
        if args.revoke:
            hand.revoke_pair_code()
            print("当前配对码已撤销作废。")
            return 0
        if args.rotate:
            code = hand.rotate_pair_code()
            if args.raw:
                print(code)
            else:
                print(code)
                print(f"状态：新配对码已生成（{PAIR_CODE_TTL_SECONDS} 秒 / 5 分钟有效，成功使用即作废）")
                print("提示：刷新新码运行 wherevercode-hand pair-code --rotate")
                print("      撤销配对码运行 wherevercode-hand pair-code --revoke")
            return 0
        info = hand.get_pair_code_info()
        st = info["status"]
        if st == "ACTIVE":
            if args.raw:
                print(info["code"])
            else:
                print(info["code"])
                print(f"状态：有效（剩余 {info['remaining_seconds']} 秒，5 分钟一次性）")
                print("提示：刷新新码运行 wherevercode-hand pair-code --rotate")
                print("      撤销配对码运行 wherevercode-hand pair-code --revoke")
        elif st == "EXPIRED":
            if args.raw:
                print("EXPIRED")
            else:
                print("EXPIRED")
                print("配对码已过期（超过 5 分钟有效时间）。")
                print("请运行 wherevercode-hand pair-code --rotate 生成新配对码。")
        elif st == "CONSUMED":
            if args.raw:
                print("CONSUMED")
            else:
                print("CONSUMED")
                print(f"配对码已使用并作废（已被 {info.get('consumed_by', '客户端')} 配对成功）。")
                print("请运行 wherevercode-hand pair-code --rotate 生成新配对码。")
        elif st == "REVOKED":
            if args.raw:
                print("REVOKED")
            else:
                print("REVOKED")
                print("配对码已被手动撤销作废。")
                print("请运行 wherevercode-hand pair-code --rotate 生成新配对码。")
        else:
            code = hand.rotate_pair_code()
            if args.raw:
                print(code)
            else:
                print(code)
                print(f"状态：新配对码已生成（{PAIR_CODE_TTL_SECONDS} 秒 / 5 分钟有效，成功使用即作废）")
        return 0
    if args.command == "pair-revoke":
        with hand.state.lock:
            clients = hand.state.load_json("paired_clients.json", {})
            entry = clients.get(args.device_id)
            if entry is None:
                print(f"未知设备：{args.device_id}", file=sys.stderr)
                return 1
            now = int(time.time())
            entry["status"] = "REVOKED"
            entry["revoked_at"] = now
            clients[args.device_id] = entry
            hand.state.save_json("paired_clients.json", clients)
            hand.state.audit({"event": "pair_revoked", "client": args.device_id})
        print(f"已撤销设备配对：{args.device_id}")
        return 0
    if args.command == "grant":
        with hand.state.lock:
            auth = hand.state.load_json("auth.json", {})
            if not isinstance(auth, dict):
                auth = {}
            entry = auth.get(args.agent_id)
            if isinstance(entry, dict):
                # 字典形：授权文件夹在 "folders" 键下（authorize 动作
                # 写入 authorized_project_folders 后仍走这里）。
                folders = entry.get("folders", [])
                if not isinstance(folders, list):
                    folders = []
                entry["folders"] = folders
            else:
                folders = list(entry) if isinstance(entry, list) else []
                auth[args.agent_id] = folders
            if args.folder not in folders:
                folders.append(args.folder)
            hand.state.save_json("auth.json", auth)
        print(f"已授权：{args.agent_id} → {args.folder}")
        return 0
    if args.command == "agents":
        print(json.dumps(hand.agents(), ensure_ascii=False, indent=2))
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
                # 直接调 grok 二进制（stdout 直抓）；旧的 run-grok.sh
                # wrapper（输出重定向到日志文件）已废弃，见通用 runner。
                "command": ["/usr/local/bin/grok", "-p", "{prompt}",
                            "--always-approve", "--sandbox", "workspace",
                            "--output-format", "plain"],
                "env": {},
            }
        }
        hand.state.save_json("agents.json", default)
        print(f"已写入默认 agents.json：{path}")
        return 0
    if args.command == "extensions":
        print(json.dumps(registry_list(args.state_dir, args.kind, args.device_id),
                         ensure_ascii=False, indent=2))
        return 0
    if args.command == "extension":
        if args.ext_action == "register":
            try:
                entry = json.loads(args.json)
            except Exception as e:
                print(f"注册内容不是合法 JSON：{e}", file=sys.stderr)
                return 1
            try:
                saved = registry_register(args.state_dir, args.kind, args.id, entry)
            except (ValueError, KeyError) as e:
                print(f"注册失败：{e}", file=sys.stderr)
                return 1
            print(json.dumps(saved, ensure_ascii=False, indent=2))
            return 0
        if args.ext_action in ("enable", "disable"):
            try:
                saved = registry_set_enabled(args.state_dir, args.kind, args.id,
                                             args.ext_action == "enable",
                                             args.device_id)
            except (ValueError, KeyError) as e:
                print(f"操作失败：{e}", file=sys.stderr)
                return 1
            print(json.dumps(saved, ensure_ascii=False, indent=2))
            return 0
        if args.ext_action == "remove":
            removed = registry_remove(args.state_dir, args.kind, args.id)
            print("已删除自定义行。" if removed else
                  "没有可删的自定义行（内置行删不掉）。")
            return 0 if removed else 1
        print("用法：extension {register|enable|disable|remove} …", file=sys.stderr)
        return 1
    if args.command == "discover":
        resolved = resolve_adapters(args.state_dir, args.device_id)
        out = []
        for ext_id, reg in resolved.items():
            out.append({
                "agent_id": ext_id,
                "display_name": reg["display_name"],
                "binary": reg["binary_path"],
                "discovered": reg["discovered"],
                "folder": reg["folder"],
                "login_check": reg["login_check"],
                "login": check_login(reg),
                "source": reg["source"],
                "verified": reg["verified"],
            })
        brains = [{"brain_id": bid,
                   "display_name": brow.get("display_name", bid),
                   "backend_type": brow.get("backend_type", ""),
                   "source_adapter": brow.get("source_adapter", ""),
                   "login": brow.get("login"),
                   "status": brow.get("status", ""),
                   "enabled": brow.get("enabled", True)}
                  for bid, brow in registry_all(
                      args.state_dir, args.device_id).get("brain", {}).items()
                  if brow.get("source") == "discovered"]
        print(json.dumps({"agents": out, "brains": brains},
                         ensure_ascii=False, indent=2))
        return 0
    if args.command == "plugin":
        if args.plugin_action == "run" and args.name == "healthcheck":
            print(json.dumps(run_healthcheck(hand), ensure_ascii=False, indent=2))
            return 0
        print(f"未知插件：{args.name}", file=sys.stderr)
        return 1
    if args.command == "webhook":
        if args.webhook_action == "probe":
            secret = os.environ.get("WHSEC", "")
            result = webhook_deliver(args.url, secret, "test", {},
                                     "这是一条测试通知，说明通知地址可用。")
            print(json.dumps(result, ensure_ascii=False, indent=2))
            return 0 if result["ok"] else 1
        print("用法：webhook probe <url>（secret 走环境变量 WHSEC）",
              file=sys.stderr)
        return 1
    if args.command == "mcp":
        return mcp_serve(hand)
    parser.print_help()
    return 1


# --------------------------------------------------------------------------
# 统一扩展注册表：七类扩展同一套注册 / 发现 / 启用机制
# --------------------------------------------------------------------------
# 种类：adapter（Agent 适配器）、connector（连接器）、plugin（插件）、
# mcp（MCP 服务）、wakeup（唤醒机制）、protocol（通信协议）、
# brain（推理后端——App 给自己找的推理后端，不是成员 Agent）。
# 核心代码不认识具体扩展，只认注册表。注册表 = 内置注册（下表，纯数据）
# + 各设备 state-dir 下 extensions.json（用户自定义行）。
# 自定义行与内置行同等对待：注册、发现、启用三步全通；停用只改
# enabled 标志，行保留；代码里没有任何自动清理自定义行的逻辑，
# 部署也不会碰 extensions.json。加新扩展 = 注册表里加一行，
# 不写新脚本、不改核心、不重启（注册表每次调用都重新读文件）。
# 功能种类一个不减：七类分开留着，不合并；MCP 是 protocol 的一种
# 实现，不是唯一协议；webhook 是 wakeup 的一种实现，不是唯一唤醒。
# 大脑扫描的发现来源（只写真实来源，不探沙箱目录）：
#   (a) App BrainConfig：API Key 的模型（OpenAI 兼容、Cloudflare、
#       DeepSeek、自定义添加）与会员（ChatGPT 会员等）；
#   (b) Hand 发现：设备上已装已登录的 CLI，其会员额度可作推理后端
#       （见 derived_brains()，由 adapter 发现结果派生）。
# 沙箱成员 Agent 扫描（探沙箱目录找第三方 CLI 当成员）是已删的错误
# 方向，与大脑扫描无关，本文件任何地方都不探沙箱目录。

EXTENSION_KINDS = ("adapter", "connector", "plugin", "mcp", "wakeup",
                   "protocol", "brain")
REGISTRY_VERSION = 1
OVERLAY_FILENAME = "extensions.json"

DEVICE_ALIASES = {"MacBook-Air": "mac"}


def canonical_device_id(device_id: str) -> str:
    return DEVICE_ALIASES.get(device_id, device_id)


# 内置注册：只写“已知”的扩展（检测方法、调用模板、实现指向）。
# 其中 adapter 行是“已知 Agent 表”：加新 Agent = 表里加一行。
# claude 不在内置表里——它是本次“只加表一行”的证明对象，见 Mac
# 的 extensions.json overlay（设备上已装、OAuth 已过期，见 DELIVERY）。
# App 自己也是 adapter 表里一等的行（wherevercode-agent，
# execution=internal）：id 不是凭空发明的——取自 App 的 applicationId
# "wherevercode.agent"（android/app/build.gradle.kts:35，namespace
# 同值），AgentRecord 的 id 形状（^[a-z0-9][a-z0-9_-]*$，见
# AgentRecord.kt）不许点，点改横线，与仓库名 wherevercode-agent 同形；
# 显示名“本机 · WhereverCode”是 App 内默认对话方（代码里今天用
# ChatViewModel selectedAgent==null 表示“不选 Agent、直接走大脑”，
# 尚无自我 AgentRecord；本行就是把这个默认对话方登记在册）。
# 执行方式 internal：BrainEngine（聊天/大脑）+ TaskScheduler（任务引擎）
# + ChatTaskDispatcher（聊天→任务行）+ 泵（远端走 RemoteTaskPump），
# 全在 App 内，不 spawn 外部二进制，不经过设备 Hand。
BUILTIN_EXTENSIONS: dict[str, dict[str, dict]] = {
    "adapter": {
        "wherevercode-agent": {
            "display_name": "本机 · WhereverCode",
            "execution": "internal",
            "executor": "BrainEngine + TaskScheduler + ChatTaskDispatcher + 泵（App 内）",
            "app_identity": "applicationId wherevercode.agent（build.gradle.kts:35）",
            "addressable_as": "默认对话方（ChatViewModel selectedAgent==null 即指它）；"
                              "任务行 assignedAgentId/memberId 可填本 id",
            "login_check": {"type": "none", "how": "App 自身，无需登录"},
            "folders_by_device": {},
            "capabilities": ["chat", "dev"],
            "consumes": "brain（推理后端）：App 作为 Agent 消费大脑——扫描、"
                        "注册、切换大脑；大脑是独立一类扩展，不是 App 自己。",
            "env": {}, "verified": False,
            "note": "App-as-Agent：能聊天、能执行（经任务引擎+工具）、能协作，"
                    "与外部 CLI Agent 地位相同，区别只在执行方式。"
                    "Hand 不执行 internal 行（见 run_agent_entry）；"
                    "App 侧 AgentRecord/TeamMember 落册是后续 App 工作，见 DELIVERY。",
        },
        "codex": {
            "display_name": "Codex", "binary": "codex",
            "binary_candidates": ["/usr/bin/codex", "~/.local/bin/codex"],
            "argv": ["codex", "exec", "--skip-git-repo-check", "-s",
                     "workspace-write", "{prompt}"],
            "login_check": {"type": "file", "path": "~/.codex/auth.json"},
            "folders_by_device": {
                "remote-device": ["/workspace/codex"],
                "mac": ["/Users/example-user/codex-work"],
            },
            "capabilities": ["dev"], "env": {}, "verified": True,
        },
        "codebuddy": {
            "display_name": "CodeBuddy", "binary": "codebuddy",
            "binary_candidates": ["/usr/bin/codebuddy"],
            "argv": ["codebuddy", "-p", "-y", "{prompt}"],
            "login_check": {"type": "smoke",
                            "how": "无本地凭证文件可查；以一次真实小提示冒烟为准"},
            "folders_by_device": {"remote-device": ["/workspace/codebuddy"]},
            "capabilities": ["dev"], "env": {}, "verified": True,
        },
        # 注册表 id = App 侧 agentId（与已配对的 agents.json / App 记录
        # 一致），binary 是另外的字段。grok 行的 id 是 example-agent
        #（VPS 上一直用的 id，App 已按此配对），不是二进制名 grok。
        "example-agent": {
            "display_name": "Example Agent", "binary": "grok",
            "binary_candidates": ["/usr/local/bin/grok", "~/.local/bin/grok"],
            "argv": ["grok", "-p", "{prompt}", "--always-approve",
                     "--sandbox", "workspace", "--output-format", "plain"],
            "login_check": {"type": "file", "path": "~/.grok/auth.json"},
            "folders_by_device": {
                "remote-device": ["/workspace/example-project"],
                "mac": ["/Users/example-user/grok-work"],
            },
            "log_template": {
                "remote-device": "/workspace/example-project/log-grok-{task_id}.txt",
                "mac": "/Users/example-user/grok-work/log-grok-{task_id}.txt",
            },
            "capabilities": ["dev"], "env": {}, "verified": True,
        },
        "gemini": {
            "display_name": "Gemini", "binary": "gemini",
            "binary_candidates": ["gemini"],
            "argv": ["gemini", "-p", "{prompt}"],
            "login_check": {"type": "file",
                            "path": "~/.gemini/oauth_creds.json"},
            "folders_by_device": {},
            "capabilities": ["dev"], "env": {}, "verified": False,
            "note": "已知行，未在 VPS/Mac 上装过；argv 与凭证路径待真机核实。",
        },
        "agy": {
            "display_name": "agy", "binary": "agy",
            "binary_candidates": ["~/.local/bin/agy", "agy"],
            "argv": ["agy", "-p", "{prompt}", "--model", "Gemini 3.8 Flash (Low)", "--dangerously-skip-permissions"],
            "login_check": {"type": "smoke",
                            "how": "无头模式冒烟为准；凭证位置待小米 12 上核实"},
            "folders_by_device": {},
            "capabilities": ["dev"], "env": {}, "verified": True,
            "note": "Android Termux 本地 Antigravity Agent（-p 非交互模式执行）。",
        },
    },
    "connector": {
        "hand-tcp-transport": {
            "display_name": "Hand 直连传输",
            "implementation": "hand_server.py 本进程：TCP 18743 + 密封信封"
                              "（X25519+HKDF 会话，AES-256-GCM，v2 任务凭证）",
            "status": "live",
            "note": "Hand 正在用的传输本身；VPS/Mac 两边都在跑。",
        },
        "tailscale": {
            "display_name": "Tailscale 组网",
            "implementation": "Tailnet：VPS 192.0.2.10，Mac 198.51.100.10；"
                              "Hand 经该网络可达，2026-11-10/11 实测连通。",
            "status": "live",
        },
    },
    "plugin": {
        "healthcheck": {
            "display_name": "健康检查",
            "implementation": "run_healthcheck()（本文件）；"
                              "CLI：hand_server.py plugin run healthcheck",
            "status": "live",
        },
    },
    "mcp": {
        "hand-mcp-stdio": {
            "display_name": "Hand MCP 服务（stdio）",
            "implementation": "mcp_serve()（本文件）：stdio JSON-RPC 2.0，"
                              "协议 2024-11-05，工具 list/read/write/run；"
                              "run 走通用 runner，文件夹须在授权表里。",
            "status": "live",
        },
    },
    "wakeup": {
        "webhook": {
            "display_name": "Webhook 唤醒",
            "implementation": "webhook_deliver()（本文件）：出站 POST，"
                              "Standard Webhooks HMAC 签名，https-only，"
                              "重试 (0, 5, 30, 120) 秒；设计见老项目 C3 审计 §3.2 "
                              "（两段式：webhook 只叫醒，执行走 MCP 领单）。",
            "status": "mechanism-live",
            "gap": "端到端接线（派单→webhook→Agent 经 MCP 认领）依赖 maintainer 对"
                   "两段式口径的确认（2026-11-10 13:10 已报、未回）；"
                   "手机无公网地址，直接收公网 webhook 的可达方案也未定。",
        },
        "polling": {
            "display_name": "轮询唤醒",
            "implementation": "已有机制：App HandClient hello 轮询 + "
                              "WhereverCode 队列 10 分钟轮询；"
                              "webhook 失败时的兜底也是轮询（老项目同款规则）。",
            "status": "live",
        },
    },
    "protocol": {
        "mcp": {
            "display_name": "MCP（通信协议）",
            "implementation": "JSON-RPC 2.0，protocolVersion 2024-11-05；"
                              "由 hand-mcp-stdio 提供；工具 list/read/write/run。",
            "status": "live",
            "note": "MCP 只是协议之一，与 direct-transport、WACF 并列，"
                    "不是唯一协议；A2A 不引入（maintainer 已定）。",
        },
        "direct-transport": {
            "display_name": "Hand 直连协议",
            "implementation": "hand_server.py 本进程的密封信封协议："
                              "wherevercode_hello 握手 + cross_device_tool_call "
                              "信封（X25519+HKDF，AES-256-GCM，v2 凭证，"
                              "epoch/goal_version 栅栏）。",
            "status": "live",
        },
        "wacf": {
            "display_name": "WACF 自有总线",
            "implementation": "WACF 设计（2026-11-08，U1–U12 已定：控制 + "
                              "消息账本，凭证 v2 + AES-GCM v2）；"
                              "Hand 内暂无实现代码。",
            "status": "design-only",
            "gap": "只登记设计，未实现；实现时按 WACF 设计接进注册表，不改核心。",
        },
    },
    # brain（推理后端）：App 给自己找的推理后端。两类来源——
    # (a) 下表是 App 侧 BrainConfig 里已配置的模型后端（K70 C3 实测：
    #     ChatGPT 会员已接、Cloudflare/DeepSeek 已配、自定义添加走
    #     OpenRouter；Key 在 App BrainKeyStore，Hand 不存 Key、不验证，
    #     只登记类型与配置位置，status=app-configured）；
    # (b) CLI 会员额度后端由 Hand 发现派生（见 derived_brains()），
    #     不在下表里写死——设备上新装已登录的 CLI，brain 行自动出现。
    # 消费方：wherevercode-agent（App 自己）——使用者与后端的关系。
    "brain": {
        "openai-compatible": {
            "display_name": "OpenAI 兼容模型",
            "backend_type": "model-api",
            "implementation": "App BrainConfig：OpenAI 兼容 /v1/models；"
                              "Key 在 BrainKeyStore；自定义添加走同一入口。",
            "status": "app-configured",
            "consumed_by": "wherevercode-agent",
            "verified": False,
            "note": "在 App 侧配置与验证；Hand 只登记，不存 Key。",
        },
        "cloudflare": {
            "display_name": "Cloudflare Workers AI",
            "backend_type": "model-api",
            "implementation": "App BrainConfig：Workers AI（免费 10,000 "
                              "Neurons/天）；默认模型待 maintainer 在控制台核对"
                              "免费资格后切换；绝不自动切付费。",
            "status": "app-configured",
            "consumed_by": "wherevercode-agent",
            "verified": False,
        },
        "deepseek": {
            "display_name": "DeepSeek",
            "backend_type": "model-api",
            "implementation": "App BrainConfig：DeepSeek API；Key 在 BrainKeyStore。",
            "status": "app-configured",
            "consumed_by": "wherevercode-agent",
            "verified": False,
        },
        "chatgpt-membership": {
            "display_name": "ChatGPT 会员",
            "backend_type": "membership",
            "implementation": "App BrainConfig：ChatGPT 会员（SIWC；"
                              "K70 上已接通，模型 gpt-6.1-sol）；"
                              "会员额度，非 API Key。",
            "status": "app-configured",
            "consumed_by": "wherevercode-agent",
            "verified": False,
        },
        "custom-model-api": {
            "display_name": "自定义模型 API",
            "backend_type": "model-api",
            "implementation": "App BrainConfig 自定义添加（如 OpenRouter；"
                              "Key 由 maintainer 在 App 内自己填，绝不经手 Muse）。",
            "status": "app-configured",
            "consumed_by": "wherevercode-agent",
            "verified": False,
        },
    },
}


def _overlay_path(state_dir: str) -> str:
    return os.path.join(os.path.expanduser(state_dir), OVERLAY_FILENAME)


def load_overlay_extensions(state_dir: str) -> dict:
    """读用户自定义行（extensions.json）。文件不存在或损坏返回空表，
    损坏时不删文件、不覆盖——宁可读不到，不可丢自定义。"""
    try:
        with open(_overlay_path(state_dir), "r", encoding="utf-8") as f:
            data = json.load(f)
        exts = data.get("extensions", {}) if isinstance(data, dict) else {}
        return exts if isinstance(exts, dict) else {}
    except (FileNotFoundError, json.JSONDecodeError, OSError):
        return {}


def save_overlay_extensions(state_dir: str, extensions: dict) -> None:
    path = _overlay_path(state_dir)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump({"version": REGISTRY_VERSION, "extensions": extensions},
                  f, ensure_ascii=False, indent=2)
    os.replace(tmp, path)


def _derived_brains(state_dir: str, device_id: str, merged: dict) -> dict[str, dict]:
    """Hand 发现派生的推理后端：设备上已装的 CLI adapter，其会员额度
    可作 App 的推理后端。每发现一个已装 CLI，brain 行自动出现一条；
    设备上新装已登录的 CLI，下次发现自动多一条，不用改表。
    login 证据优先用行里的 smoke_status（冒烟实测），其次用
    login_check（文件/命令 cheap 检查）；smoke 型且无实测记录时为
    None（未知，不猜）。internal 行（App 自身）不派生——它消费大脑，
    不是大脑。"""
    brains: dict[str, dict] = {}
    for ext_id, adapter in resolve_adapters(state_dir, device_id).items():
        if adapter.get("execution", "cli") != "cli":
            continue
        if not adapter.get("discovered"):
            continue
        raw = merged.get("adapter", {}).get(ext_id, {})
        smoke = raw.get("smoke_status", "") or ""
        if isinstance(smoke, str) and smoke.startswith("passed"):
            login: bool | None = True
        elif isinstance(smoke, str) and smoke.startswith("failed"):
            login = False
        else:
            login = check_login(adapter)
        brains[f"{ext_id}-membership"] = {
            "kind": "brain",
            "id": f"{ext_id}-membership",
            "display_name": f"{adapter['display_name']} 会员额度",
            "backend_type": "cli-membership",
            "source_adapter": ext_id,
            "login": login,
            "login_check": adapter.get("login_check", {}) or {},
            "smoke_status": smoke,
            "implementation": f"经 {adapter['display_name']} CLI 的会员额度推理；"
                              "Hand 在本设备上发现已装 CLI。",
            "status": "live" if login else "login-unconfirmed",
            "consumed_by": "wherevercode-agent",
            "source": "discovered",
            "enabled": True,
        }
    return brains


def registry_all(state_dir: str, device_id: str | None = None) -> dict[str, dict[str, dict]]:
    """合并后的注册表：内置 + 自定义行（自定义同 id 覆盖内置行其余字段
    保留合并；自定义独有 id 直接加入）+ device_id 给出时派生的 brain 行。
    每次调用都重新读文件，所以加一行不用重启。注意：resolve_adapters
    内部调本函数时不传 device_id（只取 adapter 行），避免派生递归。"""
    merged: dict[str, dict[str, dict]] = {}
    for kind in EXTENSION_KINDS:
        merged[kind] = {}
        for ext_id, entry in BUILTIN_EXTENSIONS.get(kind, {}).items():
            item = dict(entry)
            item["kind"] = kind
            item["id"] = ext_id
            item["source"] = "builtin"
            item.setdefault("enabled", True)
            merged[kind][ext_id] = item
    overlay = load_overlay_extensions(state_dir)
    for kind, items in overlay.items():
        if kind not in EXTENSION_KINDS or not isinstance(items, dict):
            continue
        for ext_id, entry in items.items():
            if not isinstance(entry, dict):
                continue
            base = merged[kind].get(ext_id, {})
            item = dict(base)
            item.update(entry)
            item["kind"] = kind
            item["id"] = ext_id
            item["source"] = "custom"
            item.setdefault("enabled", True)
            merged[kind][ext_id] = item
    if device_id is not None:
        for brain_id, row in _derived_brains(state_dir, device_id, merged).items():
            base = merged["brain"].get(brain_id, {})
            item = dict(row)
            item.update(base)  # 用户 overlay / 内置行优先于派生默认值
            item.setdefault("enabled", True)
            merged["brain"][brain_id] = item
    return merged


def registry_list(state_dir: str, kind: str | None = None,
                  device_id: str | None = None) -> dict:
    all_exts = registry_all(state_dir, device_id)
    if kind is None:
        return all_exts
    return {kind: all_exts.get(kind, {})} if kind in EXTENSION_KINDS else {}


def registry_register(state_dir: str, kind: str, ext_id: str, entry: dict) -> dict:
    """注册一个扩展（写自定义行）。只写 overlay 文件，绝不改内置表；
    同名自定义行整体替换（用户自己动手才删，见 registry_remove）。"""
    if kind not in EXTENSION_KINDS:
        raise ValueError(f"未知的扩展类型：{kind}（应为 {EXTENSION_KINDS} 之一）")
    if not ext_id or not all(c.isalnum() or c in "-_" for c in ext_id):
        raise ValueError(f"扩展 id 非法：{ext_id!r}（只许字母数字、-、_）")
    if not isinstance(entry, dict):
        raise ValueError("注册内容须为 JSON 对象")
    overlay = load_overlay_extensions(state_dir)
    overlay.setdefault(kind, {})[ext_id] = dict(entry)
    overlay[kind][ext_id]["added_at"] = int(time.time())
    save_overlay_extensions(state_dir, overlay)
    return registry_all(state_dir)[kind][ext_id]


def registry_set_enabled(state_dir: str, kind: str, ext_id: str, enabled: bool,
                         device_id: str | None = None) -> dict:
    """启用 / 停用。停用只写 enabled=false 覆盖行，行保留、随时可再启用；
    对内置行同样只写 overlay 覆盖，不动内置表。device_id 给出时，
    派生的 brain 行也能被停用/启用。"""
    if kind not in EXTENSION_KINDS:
        raise ValueError(f"未知的扩展类型：{kind}")
    current = registry_all(state_dir, device_id)
    if ext_id not in current.get(kind, {}):
        raise KeyError(f"未注册的扩展：{kind}/{ext_id}")
    overlay = load_overlay_extensions(state_dir)
    row = dict(overlay.get(kind, {}).get(ext_id, {}))
    row["enabled"] = bool(enabled)
    overlay.setdefault(kind, {})[ext_id] = row
    save_overlay_extensions(state_dir, overlay)
    return registry_all(state_dir, device_id)[kind][ext_id]


def registry_remove(state_dir: str, kind: str, ext_id: str) -> bool:
    """删自定义行：只能用户自己动手调这一个函数删；代码里任何地方
    都不自动调它，不自动清理自定义行。内置行删不掉（只会清掉 overlay
    覆盖，内置行恢复）。"""
    overlay = load_overlay_extensions(state_dir)
    items = overlay.get(kind, {})
    if ext_id in items:
        del items[ext_id]
        if not items:
            del overlay[kind]
        save_overlay_extensions(state_dir, overlay)
        return True
    return False


def registry_summary(state_dir: str, device_id: str | None = None) -> dict:
    """hello 里带的注册表摘要（只读、可选字段）：App 由此列出七类扩展与自定义项。"""
    all_exts = registry_all(state_dir, device_id)
    custom = [{"kind": k, "id": i} for k in EXTENSION_KINDS
              for i, e in all_exts[k].items() if e.get("source") == "custom"]
    disabled = [{"kind": k, "id": i} for k in EXTENSION_KINDS
                for i, e in all_exts[k].items() if not e.get("enabled", True)]
    return {
        "kinds": list(EXTENSION_KINDS),
        "counts": {k: len(all_exts[k]) for k in EXTENSION_KINDS},
        "custom": custom,
        "disabled": disabled,
    }


def resolve_binary(entry: dict) -> str | None:
    """按 binary_candidates 找二进制：绝对路径先验存在，~ 展开，
    否则按 binary 名查 PATH。找不到返回 None。"""
    seen: list[str] = []
    for cand in entry.get("binary_candidates", []) or []:
        seen.append(os.path.expanduser(str(cand)))
    if entry.get("binary"):
        seen.append(str(entry["binary"]))
    for cand in seen:
        if os.path.isabs(cand):
            if os.path.isfile(cand) and os.access(cand, os.X_OK):
                return cand
        else:
            found = shutil.which(cand)
            if found:
                return found
    return None


def adapter_folder(entry: dict, device_id: str) -> str:
    dev = canonical_device_id(device_id)
    by_device = entry.get("folders_by_device", {}) or {}
    folders = by_device.get(dev) or by_device.get(device_id) or []
    folder = folders[0] if folders else ((entry.get("folders", []) or [""])[0])
    if not folder:
        # 默认工作目录：优先家目录下的 workspace 或家目录本身
        home = os.path.expanduser("~")
        ws = os.path.join(home, "workspace")
        folder = ws if os.path.isdir(ws) else home
    if folder:
        if folder.startswith("/Users/example-user/"):
            home = os.path.expanduser("~")
            folder = os.path.join(home, folder[len("/Users/example-user/"):])
        elif folder.startswith("~"):
            folder = os.path.expanduser(folder)
    return folder


def adapter_log_path(entry: dict, device_id: str, task_id: str) -> str | None:
    dev = canonical_device_id(device_id)
    tmpl = entry.get("log_template", {}) or {}
    raw = tmpl.get(dev) or tmpl.get(device_id)
    if raw:
        if raw.startswith("/Users/example-user/"):
            home = os.path.expanduser("~")
            raw = os.path.join(home, raw[len("/Users/example-user/"):])
        elif raw.startswith("~"):
            raw = os.path.expanduser(raw)
    safe_id = hashlib.sha256(task_id.encode("utf-8")).hexdigest()
    return raw.replace("{task_id}", safe_id) if raw else None


def resolve_adapters(state_dir: str, device_id: str) -> dict[str, dict]:
    """已启用的 adapter 行 + 本机解析结果（二进制绝对路径、文件夹）。
    新装一个 Agent 只要注册表里有它的行，hello 里自动出现。"""
    out: dict[str, dict] = {}
    for ext_id, entry in registry_all(state_dir).get("adapter", {}).items():
        if not entry.get("enabled", True):
            continue
        execution = entry.get("execution", "cli")
        binary_path = resolve_binary(entry) if execution == "cli" else None
        argv = list(entry.get("argv", []) or [])
        if argv and binary_path:
            argv = [binary_path] + argv[1:]
        out[ext_id] = {
            "id": ext_id,
            "display_name": entry.get("display_name", ext_id),
            "kind": "agent",
            "execution": execution,
            "executor": entry.get("executor", ""),
            "capabilities": entry.get("capabilities", []),
            "folder": adapter_folder(entry, device_id),
            "command": argv,
            "env": entry.get("env", {}) or {},
            "binary_path": binary_path,
            "discovered": binary_path is not None if execution == "cli" else False,
            "source": entry.get("source", "builtin"),
            "login_check": entry.get("login_check", {}) or {},
            "log_template": entry.get("log_template", {}) or {},
            "verified": entry.get("verified", False),
        }
    return out


def check_login(entry: dict, timeout: float = 10.0) -> bool | None:
    """按注册行声明的方式确认登录。返回 True/False；smoke 型返回 None
    （只有一次真实运行才能证明，不在 hello 里跑模型调用）。"""
    lc = entry.get("login_check", {}) or {}
    kind = lc.get("type")
    if kind == "file":
        path = os.path.expanduser(lc.get("path", ""))
        try:
            return os.path.isfile(path) and os.path.getsize(path) > 0
        except OSError:
            return False
    if kind == "command":
        argv = lc.get("argv", []) or []
        if not argv:
            return None
        try:
            result = subprocess.run(
                argv, stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                timeout=timeout)
            return result.returncode == 0
        except Exception:
            return False
    return None


# --------------------------------------------------------------------------
# 通用 runner：一个函数跑任意 CLI Agent
# --------------------------------------------------------------------------

def run_cli_agent(binary: str, argv_template: list[str], prompt: str,
                  task_id: str, cwd: str, env_extra: dict | None = None,
                  timeout_s: float = 600.0,
                  on_line=None, log_path: str | None = None,
                  register_proc=None, connection=None,
                  ) -> tuple[int | None, str, bool]:
    """通用 runner：输入（二进制、argv 模板含 {prompt}/{task_id}、
    工作目录、env），跑任意 CLI Agent，stdout 直接抓回。
    不经 shell，不把输出重定向到日志文件再倒读（run-grok.sh 的
    `> logfile 2>&1` 是反模式，是 Grok 空响应的根因之一）；
    log_path 给出时，把抓到的完整输出另外写一份日志副本（可选）。
    返回 (returncode, 完整输出, 是否超时)。超时时进程组已杀掉。
    on_line 抛错（客户端已断开）时杀掉进程组再原样抛出。"""
    import select as _select

    argv = [part.replace("{prompt}", prompt).replace("{task_id}", task_id)
            for part in argv_template]
    if argv:
        argv[0] = binary
    env = dict(os.environ)
    env.update(env_extra or {})
    proc, lease_fd = spawn_agent(
        argv,
        cwd=cwd or None,
        stdin=subprocess.DEVNULL,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        bufsize=0,  # 二进制无缓冲：下文用 os.read + select 直接读 fd
        env=env,
    )
    try:
        if register_proc is not None:
            register_proc(proc)
        output_lines: list[str] = []
        timed_out = False
        try:
            deadline = time.time() + timeout_s
            assert proc.stdout is not None
            out_fd = proc.stdout.fileno()
            buf = ""
            while True:
                if proc.poll() is not None and not buf:
                    # 2026-11-11 控制台 WebSocket 顺带修：进程已退出时先看
                    # 管道里还有没有残留输出。旧版这里直接 break，快退出的
                    # 进程（输出已进管道、父进程还没读）会整段丢输出：
                    # progress 全丢、result 为空（实测 fake-agent 3/5 次
                    # 空输出）。残留数据读完后，下面的 os.read 读到 EOF
                    #（b""）再退出；管道已空才直接 break。
                    ready_now, _, _ = _select.select([out_fd], [], [], 0)
                    if not ready_now:
                        break
                if time.time() > deadline:
                    timed_out = True
                    break
                sources = [out_fd] if connection is None else [out_fd, connection]
                ready, _, _ = _select.select(sources, [], [], 0.2)
                if connection in ready:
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
                        if on_line is not None:
                            on_line(line)
                elif proc.poll() is not None:
                    break
            if buf:
                output_lines.append(buf)
                if on_line is not None:
                    on_line(buf)
        except OSError:
            try:
                os.killpg(proc.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            proc.wait(timeout=5)
            proc.stdout.close()
            raise
        if not timed_out:
            try:
                proc.wait(timeout=max(0.0, deadline - time.time()))
            except subprocess.TimeoutExpired:
                timed_out = True
        if timed_out:
            try:
                os.killpg(proc.pid, signal.SIGKILL)
            except ProcessLookupError:
                pass
            proc.wait(timeout=5)
        output = "".join(output_lines)
        try:
            if proc.stdout is not None:
                proc.stdout.close()
        except OSError:
            pass
        return proc.returncode, output, timed_out

    finally:
        os.close(lease_fd)


class InternalAgentExecution(Exception):
    """internal 执行行的调用：须在 App 内走任务引擎，本 Hand 不执行。"""


def run_agent_entry(resolved: dict, prompt: str, task_id: str, cwd: str,
                    env_extra: dict | None = None,
                    timeout_s: float = 600.0,
                    on_line=None, log_path: str | None = None,
                    register_proc=None, connection=None,
                    ) -> tuple[int | None, str, bool]:
    """统一分派：按注册行的 execution 分派执行方式，两条都是一等路径。
    - cli：子进程跑 CLI（run_cli_agent）。
    - internal：App 自身（BrainEngine + TaskScheduler +
      ChatTaskDispatcher + 泵）。Hand（本进程）没有 App 的任务引擎，
      调它抛 InternalAgentExecution——绝不假装执行成功；App 侧
      （Kotlin）实现 internal 执行器后，同名分派走 App 内引擎。"""
    if resolved.get("execution", "cli") == "internal":
        raise InternalAgentExecution(
            "该 Agent 在 App 内执行（BrainEngine + TaskScheduler + "
            "ChatTaskDispatcher），不经过设备 Hand；请在 App 内直接指派。")
    command = resolved.get("command", []) or []
    if not command:
        raise ValueError(f"Agent {resolved.get('id', '?')} 没有可执行命令")
    return run_cli_agent(command[0], command, prompt, task_id, cwd,
                         env_extra=env_extra, timeout_s=timeout_s,
                         on_line=on_line, log_path=log_path,
                         register_proc=register_proc, connection=connection)


# --------------------------------------------------------------------------
# Webhook 唤醒（wakeup 扩展点的一种实现）
# --------------------------------------------------------------------------
# 两段式（老项目 C3 审计 §3.2，只学思路、源码自主写）：webhook 只叫醒，
# 不带执行载荷、不触发执行；Agent 收到后经 MCP 工具领单执行。
# 事件只有 task.assigned / review.assigned / channel.message 三种，
# 不发暂停/停止/取消（控制走 MCP 控制工具）。
# 发送规则（照抄老项目 outbound_notifier 的安全形状）：只许 https，
# 每次发送重解析 DNS、只连公网 IP、不跟随重定向、单次超时 10 秒、
# Standard Webhooks HMAC 签名、重试 (0, 5, 30, 120) 秒最多 4 次、
# 410 订阅失效、413 不重试；日志只记 host/状态码/错误类型，
# 不记完整 URL、正文、secret。

WEBHOOK_RETRY_DELAYS = (0, 5, 30, 120)
WEBHOOK_TIMEOUT_SECONDS = 10


def webhook_event_id(event_name: str, data: dict) -> str:
    task_id = str(data.get("task_id", ""))
    round_no = data.get("round", "")
    if task_id and round_no != "":
        prefix = "rev" if event_name == "review.assigned" else "task"
        return f"{prefix}_{task_id}_{round_no}"
    return f"{event_name}_{uuid.uuid4().hex[:12]}"


def webhook_deliver(url: str, secret: str, event_name: str, data: dict,
                    message: str, timeout: float = WEBHOOK_TIMEOUT_SECONDS,
                    allow_private: bool = False,
                    max_attempts: int = 4) -> dict:
    """出站叫醒：POST 一个事件通知。返回 {ok, status, attempts, event_id, error?}。
    注意：这只是“叫醒”，2xx 不等于执行完成；执行完成以 MCP 侧的认领 +
    回传为准。allow_private 只给本地测试用，生产路径必须 https + 公网 IP。"""
    from urllib.parse import urlparse

    event_id = webhook_event_id(event_name, data)
    body = json.dumps({
        "eventId": event_id, "name": event_name,
        "timestamp": int(time.time()), "data": data,
        "message": message, "cursor": None,
    }, ensure_ascii=False).encode("utf-8")
    if len(body) > 256 * 1024:
        return {"ok": False, "status": None, "attempts": 0,
                "event_id": event_id, "error": "body_too_large"}
    parsed = urlparse(url)
    is_loopback_http = (parsed.scheme == "http" and allow_private
                        and parsed.hostname in ("localhost", "127.0.0.1", "::1"))
    if (parsed.scheme != "https" and not is_loopback_http) or not parsed.hostname \
            or parsed.username:
        return {"ok": False, "status": None, "attempts": 0,
                "event_id": event_id, "error": "url_must_be_public_https"}
    try:
        infos = socket.getaddrinfo(parsed.hostname, parsed.port or 443,
                                   proto=socket.IPPROTO_TCP)
    except OSError as e:
        return {"ok": False, "status": None, "attempts": 0,
                "event_id": event_id, "error": f"dns_failed: {e}"}
    if not allow_private:
        for info in infos:
            try:
                ip = ipaddress.ip_address(info[4][0])
            except ValueError:
                continue
            if not ip.is_global:
                return {"ok": False, "status": None, "attempts": 0,
                        "event_id": event_id, "error": "url_must_be_public_ip"}
    ts = str(int(time.time()))
    headers = {
        "Content-Type": "application/json",
        "webhook-id": event_id,
        "webhook-timestamp": ts,
    }
    if secret:
        sig = hmac.new(secret.encode("utf-8"),
                       f"{event_id}.{ts}.".encode("utf-8") + body,
                       hashlib.sha256).digest()
        headers["webhook-signature"] = "v1," + base64.b64encode(sig).decode("ascii")
    attempts = 0
    last_status: int | None = None
    last_error = ""
    for delay in WEBHOOK_RETRY_DELAYS[:max_attempts]:
        if delay:
            time.sleep(delay)
        attempts += 1
        req = urllib.request.Request(url, data=body, headers=headers, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                last_status = resp.status
                if 200 <= resp.status < 300:
                    return {"ok": True, "status": resp.status,
                            "attempts": attempts, "event_id": event_id}
                if resp.status in (410, 413):
                    return {"ok": False, "status": resp.status,
                            "attempts": attempts, "event_id": event_id,
                            "error": "no_retry_status"}
        except urllib.error.HTTPError as e:
            last_status = e.code
            last_error = f"http_{e.code}"
            if e.code in (410, 413):
                break
        except (urllib.error.URLError, OSError, ValueError) as e:
            last_error = str(e)[:200]
    return {"ok": False, "status": last_status, "attempts": attempts,
            "event_id": event_id, "error": last_error or "delivery_failed"}


# --------------------------------------------------------------------------
# 健康检查插件（plugin 扩展点的一个例子）
# --------------------------------------------------------------------------

def run_healthcheck(hand: "HandServer") -> dict:
    checks: list[dict] = []
    state_dir = hand.state.dir
    checks.append({"name": "state_dir_writable",
                   "ok": os.access(state_dir, os.W_OK),
                   "detail": state_dir})
    key_path = os.path.join(state_dir, "server_key.json")
    checks.append({"name": "server_key_present",
                   "ok": os.path.isfile(key_path), "detail": key_path})
    try:
        probe = socket.create_connection(("127.0.0.1", hand.port), timeout=2)
        probe.close()
        checks.append({"name": "port_listening", "ok": True,
                       "detail": f"127.0.0.1:{hand.port}"})
    except OSError as e:
        checks.append({"name": "port_listening", "ok": False, "detail": str(e)})
    # Agent 行：internal 行（App 自身）没有二进制是设计如此，只核对
    # 声明；已装的 CLI 核对二进制；未装的已知行不是故障，单列在
    # not_installed 里，不拉低整体 ok（Hand 健康 ≠ 全量 Agent 在场）。
    not_installed: list[str] = []
    for agent_id, reg in resolve_adapters(state_dir, hand.device_id).items():
        if reg.get("execution", "cli") == "internal":
            checks.append({"name": f"agent_internal:{agent_id}", "ok": True,
                           "detail": reg.get("executor", "") or "internal (App)"})
        elif reg["binary_path"] is not None:
            checks.append({"name": f"agent_binary:{agent_id}", "ok": True,
                           "detail": reg["binary_path"]})
        else:
            not_installed.append(agent_id)
    try:
        free = shutil.disk_usage(state_dir).free
        checks.append({"name": "disk_free_mb", "ok": free > 100 * 1024 * 1024,
                       "detail": f"{free // (1024 * 1024)} MB"})
    except OSError as e:
        checks.append({"name": "disk_free_mb", "ok": False, "detail": str(e)})
    return {"ok": all(c["ok"] for c in checks),
            "device_id": hand.device_id, "checks": checks,
            "not_installed": not_installed}


# --------------------------------------------------------------------------
# 设备控制（吸收 power-king / gpt-bridge 的独有能力，2026-12-15）
# --------------------------------------------------------------------------
# power-king（Mac 上的 gpt-bridge，27 工具）与 Hand 的重叠部分
# （文件 list/read/write、Agent 发现/运行、任务控制、hello 状态）
# Hand 本来就有，不重复造。Hand 缺的是 power-king 独有的四块：
#   1. 屏幕/GUI：screen_capture/click/type/key/scroll/drag
#   2. 窗口：window_list/app_activate
#   3. 设备状态/能力自报：device_status/device_capabilities
#   4. 事件队列与心跳：events_list/events_ack/events_test/agent_heartbeat
# 本节把这四块收进 Hand 本体（能力吸收、桥不搬：不带 GPT 专用
# OAuth/Funnel 入口，入口复用 Hand 既有的两条已认证通道）：
#   - MCP stdio 工具（本机可信调用方，如 Muse 经 Hand MCP 调用）
#   - wherevercode_device_admin 密封动作（已配对 APPROVED 客户端）
# 安全口径与 power-king 一致：GUI 写动作（click/type/key/scroll/
# drag/app_activate）必须 confirmed=true，否则结构化拒绝；每次调用
# 写审计（只记动作与结果，绝不记输入文本内容）；后端缺失/无权限
# 时如实报 unavailable，绝不假装成功。桥长在哪台设备就控哪台，
# 随那台设备睡醒；各平台后端见 _dc_backend()。

DEVICE_CONTROL_ACTIONS = (
    "device_status", "device_capabilities", "adb_pair",
    "screen_capture", "screen_click", "screen_type", "screen_key",
    "screen_scroll", "screen_drag",
    "screen_rotate", "screen_lock", "screen_wake",
    "window_list", "app_activate",
    "app_list", "app_force_stop", "app_uninstall",
    "wifi_status", "wifi_toggle", "bluetooth_status", "bluetooth_toggle",
    "events_list", "events_ack", "events_test", "agent_heartbeat",
)
DEVICE_CONTROL_GUI_MUTATING = frozenset({
    "screen_click", "screen_type", "screen_key", "screen_scroll",
    "screen_drag", "app_activate", "adb_pair",
    "screen_rotate", "screen_lock", "screen_wake",
})
_DC_ROTATIONS = {"portrait": "0", "0": "0", "landscape": "1", "1": "1",
                "reverse_portrait": "2", "reverse-portrait": "2", "2": "2",
                "reverse_landscape": "3", "reverse-landscape": "3", "3": "3"}
    "app_force_stop", "app_uninstall", "wifi_toggle",
    "bluetooth_toggle",
})
_DC_PACKAGE_RE = r"[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+"
_DC_OWN_PACKAGE = "wherevercode.agent"
_DC_EVENTS_FILE = "device_events.json"
_DC_HEARTBEATS_FILE = "device_heartbeats.json"
_DC_MAX_EVENTS = 500
_DC_MAX_SCREENSHOT_BYTES = 3 * 1024 * 1024
_DC_HEARTBEAT_STALE_SECONDS = 600
_DC_ANDROID_BIN = "/system/bin"
_DC_ADB_FILE = "device_adb.json"
# 探针缓存：hello 每次都带 capabilities，adb shell id / 直连
# screencap 探针不能每帧真跑；TTL 内复用，执行失败主动清缓存。
_DC_ADB_PROBE_TTL = 60.0
_DC_DIRECT_PROBE_TTL = 300.0
_dc_probe_cache: dict = {}
_dc_probe_lock = threading.Lock()
_dc_probe_inflight: set = set()
_DC_PROBE_FAILURE_TTL = 10.0


class DeviceControlError(RuntimeError):
    def __init__(self, code: str, message: str):
        super().__init__(message)
        self.code = code
        self.message = message


def _dc_platform() -> str:
    if sys.platform == "darwin":
        return "macos"
    if sys.platform.startswith("win"):
        return "windows"
    if os.environ.get("TERMUX_VERSION") or os.path.exists("/system/bin/input"):
        return "android"
    if sys.platform.startswith("linux"):
        return "linux"
    return sys.platform or "unknown"


def _dc_clear_probe_cache() -> None:
    with _dc_probe_lock:
        _dc_probe_cache.clear()


def _dc_probe_fresh(hit, ttl: float) -> bool:
    result = hit[1]
    failed = result.get("ok") is False or (
        "shot_ok" in result and not result.get("shot_ok")
        and not result.get("gui_ok"))
    effective = min(ttl, _DC_PROBE_FAILURE_TTL) if failed else ttl
    return time.monotonic() - hit[0] < effective


def _dc_cached_probe(key: str, ttl: float, fn, *, wait: bool = True,
                     placeholder: dict | None = None) -> dict:
    """探针缓存：wait=False（hello）绝不同步等 adb 子进程——返回
    现有缓存（哪怕已过期）或占位，并后台单飞刷新；wait=True
    （真正执行截图/点击/capabilities 动作）才同步真探。失败结果
    只缓存 10 秒，允许快速重试，不让一次超时拖住后续握手。"""
    with _dc_probe_lock:
        hit = _dc_probe_cache.get(key)
        if hit and _dc_probe_fresh(hit, ttl):
            return dict(hit[1])
        if not wait:
            if key not in _dc_probe_inflight:
                _dc_probe_inflight.add(key)

                def _refresh():
                    try:
                        result = fn()
                    except Exception as e:  # 后台探针绝不拖垮 hello
                        result = dict(placeholder or {})
                        result.setdefault("ok", False)
                        result["note"] = f"探针失败：{e}"
                    with _dc_probe_lock:
                        _dc_probe_cache[key] = (time.monotonic(),
                                                dict(result))
                        _dc_probe_inflight.discard(key)

                threading.Thread(target=_refresh, daemon=True,
                                 name="hand-dc-probe").start()
            if hit:
                return dict(hit[1])
            return dict(placeholder or {"ok": False, "note": "探针进行中"})
    result = fn()
    with _dc_probe_lock:
        _dc_probe_cache[key] = (time.monotonic(), dict(result))
    return result


def _dc_adb_binary() -> str | None:
    """adb 客户端定位：显式 env > PATH > Termux 前缀。只认真实可执行文件。"""
    env = os.environ.get("WHEREVERCODE_HAND_ADB", "").strip()
    candidates = [env] if env else []
    found = shutil.which("adb")
    if found:
        candidates.append(found)
    prefix = os.environ.get("PREFIX", "").strip()
    if prefix:
        candidates.append(os.path.join(prefix, "bin", "adb"))
    candidates.append("/data/data/com.termux/files/usr/bin/adb")
    for cand in candidates:
        if cand and os.path.isfile(cand) and os.access(cand, os.X_OK):
            return cand
    return None


def _dc_adb_target_ok(target: str) -> bool:
    """无线调试目标只许 host:port（IP/主机名），拒绝 shell 元字符与路径。"""
    m = re.fullmatch(r"([A-Za-z0-9._-]{1,253}):([0-9]{1,5})", target or "")
    return bool(m) and 1 <= int(m.group(2)) <= 65535


def _dc_local_prop(name: str) -> str:
    getprop = os.path.join(_DC_ANDROID_BIN, "getprop")
    if not os.path.exists(getprop):
        return ""
    try:
        proc = _dc_run([getprop, name], timeout=5)
    except DeviceControlError:
        return ""
    return proc.stdout.strip() if proc.returncode == 0 else ""


def _dc_local_serial() -> str:
    return _dc_local_prop("ro.serialno") or _dc_local_prop("ro.boot.serialno")


def _dc_local_identity() -> dict:
    """本机身份：序列号优先；读不到时用指纹+android_id 双因子。

    回环地址本身不证明是本机（localhost 端口可被转发/代理到别的
    设备），序列号缺失时也必须有可靠本机身份校验才认目标。"""
    android_id = ""
    settings = os.path.join(_DC_ANDROID_BIN, "settings")
    if os.path.exists(settings):
        try:
            proc = _dc_run([settings, "get", "secure", "android_id"],
                           timeout=5)
            if proc.returncode == 0:
                android_id = proc.stdout.strip()
                if android_id.lower() == "null":
                    android_id = ""
        except DeviceControlError:
            android_id = ""
    return {"serial": _dc_local_serial(),
            "fingerprint": _dc_local_prop("ro.build.fingerprint"),
            "android_id": android_id}


def _dc_identity_matches(local: dict, remote: dict) -> tuple:
    """(是否本机, 说明)。序列号双方都有时必须相等；任一缺失时
    退到指纹+android_id 双因子都相等；证据不足一律拒绝。"""
    ls, rs = local.get("serial", ""), remote.get("serial", "")
    if ls and rs:
        if ls == rs:
            return True, ""
        return False, "序列号与本机不一致，拒绝控制"
    lf, rf = local.get("fingerprint", ""), remote.get("fingerprint", "")
    la, ra = local.get("android_id", ""), remote.get("android_id", "")
    if lf and rf and la and ra:
        if lf == rf and la == ra:
            return True, ""
        return False, "指纹/android_id 与本机不一致，拒绝控制"
    return False, ("本机身份证据不足（序列号读不到且指纹/android_id "
                   "不全），无法自证是本机，拒绝控制")


def _dc_adb_remote_identity(adb: str, target: str) -> dict:
    def prop(name):
        proc = _dc_adb_shell(adb, target, "/system/bin/getprop", name,
                             timeout=5)
        return proc.stdout.strip() if proc.returncode == 0 else ""
    serial = prop("ro.serialno") or prop("ro.boot.serialno")
    android_id = ""
    proc = _dc_adb_shell(adb, target, "/system/bin/settings", "get",
                         "secure", "android_id", timeout=5)
    if proc.returncode == 0:
        android_id = proc.stdout.strip()
        if android_id.lower() == "null":
            android_id = ""
    return {"serial": serial,
            "fingerprint": prop("ro.build.fingerprint"),
            "android_id": android_id}


def _dc_adb_capability_probe(adb: str, target: str) -> dict:
    """截图与输入分别实测，不用一个身份探针推断全部 GUI 能力。"""
    shot_ok = gui_ok = windows_ok = False
    notes = []
    try:
        proc = _dc_run_binary(
            [adb, "-s", target, "exec-out", "/system/bin/screencap", "-p"],
            timeout=15)
        shot_ok = proc.returncode == 0 and \
            (proc.stdout or b"").startswith(b"\x89PNG")
        if not shot_ok:
            notes.append("adb screencap 实测失败（ROM 未允许截图）")
    except DeviceControlError:
        notes.append("adb screencap 实测失败")
    try:
        proc = _dc_adb_shell(adb, target, "/system/bin/input",
                             "keyevent", "0", timeout=10)
        out = (proc.stderr or "") + (proc.stdout or "")
        gui_ok = proc.returncode == 0 and "SecurityException" not in out \
            and "INJECT_EVENTS" not in out
        if not gui_ok:
            notes.append("adb input 实测被拒（ROM 未允许注入）")
    except DeviceControlError:
        notes.append("adb input 实测失败")
    try:
        proc = _dc_adb_shell(adb, target, "/system/bin/ls",
                             "/system/bin/dumpsys", timeout=5)
        windows_ok = proc.returncode == 0
    except DeviceControlError:
        windows_ok = False
    return {"shot_ok": shot_ok, "gui_ok": gui_ok,
            "windows_ok": windows_ok, "note": "；".join(notes)}


def _dc_adb_shell(adb: str, target: str, *args: str,
                  timeout: float = 10.0) -> subprocess.CompletedProcess:
    return _dc_run([adb, "-s", target, "shell", *args], timeout=timeout)


def _dc_adb_probe_uncached(hand: "HandServer | None" = None,
                           only_target: str = "") -> dict:
    """无线 adb 自连真探：身份自证 + 截图/输入分别实测。

    目标来源严格区分：用户声明（env / 配对落盘 / only_target 指定）
    优先且只认声明目标；无声明时 adb devices 自动候选只在恰好
    一个时才考虑，多个不擅自挑。任何目标（含回环）都必须过本机
    身份校验（序列号，或指纹+android_id 双因子），防连错设备。
    """
    adb = _dc_adb_binary()
    if not adb:
        return {"ok": False, "adb": None, "target": None,
                "shot_ok": False, "gui_ok": False, "windows_ok": False,
                "note": "未找到 adb 客户端（Termux 里 pkg install android-tools），"
                        "无线调试自连不可用"}
    declared: list[str] = []
    if only_target:
        if not _dc_adb_target_ok(only_target):
            return {"ok": False, "adb": adb, "target": None,
                    "shot_ok": False, "gui_ok": False, "windows_ok": False,
                    "note": "指定 adb 目标不是合法 host:port"}
        declared.append(only_target)
    else:
        env_target = os.environ.get("WHEREVERCODE_HAND_ADB_TARGET",
                                    "").strip()
        if env_target:
            if not _dc_adb_target_ok(env_target):
                return {"ok": False, "adb": adb, "target": None,
                        "shot_ok": False, "gui_ok": False,
                        "windows_ok": False,
                        "note": "WHEREVERCODE_HAND_ADB_TARGET 不是合法 host:port"}
            declared.append(env_target)
        if hand is not None:
            saved = hand.state.load_json(_DC_ADB_FILE, {})
            saved_target = str(saved.get("target", "")).strip() \
                if isinstance(saved, dict) else ""
            if saved_target and _dc_adb_target_ok(saved_target) \
                    and saved_target not in declared:
                declared.append(saved_target)
    for target in list(declared):
        try:
            _dc_run([adb, "connect", target], timeout=5)
        except DeviceControlError:
            pass
    try:
        proc = _dc_run([adb, "devices"], timeout=10)
    except DeviceControlError as e:
        return {"ok": False, "adb": adb, "target": None,
                "shot_ok": False, "gui_ok": False, "windows_ok": False,
                "note": f"adb devices 失败：{e.message}"}
    connected = []
    for line in proc.stdout.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device" \
                and _dc_adb_target_ok(parts[0]):
            connected.append(parts[0])
    if declared:
        targets = declared
    elif len(connected) == 1:
        targets = connected
    elif len(connected) > 1:
        return {"ok": False, "adb": adb, "target": None,
                "shot_ok": False, "gui_ok": False, "windows_ok": False,
                "note": "adb 已连接多个设备且未声明目标，拒绝擅自挑选；"
                        "用 adb_pair 指定 connect_target"}
    else:
        targets = []
    if not targets:
        return {"ok": False, "adb": adb, "target": None,
                "shot_ok": False, "gui_ok": False, "windows_ok": False,
                "note": "adb 未连接本机：开无线调试后用 adb_pair 配对，"
                        "或在 Termux 里 adb pair/connect 后重试"}
    local_identity = _dc_local_identity()
    last_note = ""
    for target in targets:
        if target not in connected:
            last_note = f"adb 目标 {target} 未连接（无线调试端口可能已变）"
            continue
        try:
            state = _dc_run([adb, "-s", target, "get-state"], timeout=10)
            if state.stdout.strip() != "device":
                last_note = f"adb 目标 {target} 状态 {state.stdout.strip() or '未知'}"
                continue
            ident = _dc_adb_shell(adb, target, "/system/bin/id")
            if not re.search(r"uid=(0|2000)\b", ident.stdout):
                last_note = (f"adb shell uid 不是 shell/root："
                             f"{ident.stdout.strip()[:80]}")
                continue
            remote_identity = _dc_adb_remote_identity(adb, target)
            matched, why = _dc_identity_matches(local_identity,
                                                remote_identity)
            if not matched:
                last_note = f"adb 目标 {target} {why}"
                continue
        except DeviceControlError as e:
            last_note = e.message
            continue
        caps = _dc_adb_capability_probe(adb, target)
        return {"ok": True, "adb": adb, "target": target,
                "shot_ok": caps["shot_ok"], "gui_ok": caps["gui_ok"],
                "windows_ok": caps["windows_ok"], "note": caps["note"]}
    return {"ok": False, "adb": adb, "target": None,
            "shot_ok": False, "gui_ok": False, "windows_ok": False,
            "note": last_note or "adb 自连探针未通过"}


def _dc_adb_probe(hand: "HandServer | None" = None, *,
                  wait: bool = True, only_target: str = "") -> dict:
    env_target = os.environ.get("WHEREVERCODE_HAND_ADB_TARGET", "").strip()
    saved_target = ""
    if hand is not None:
        saved = hand.state.load_json(_DC_ADB_FILE, {})
        if isinstance(saved, dict):
            saved_target = str(saved.get("target", ""))
    key = (f"adb:{_dc_adb_binary()}:{env_target}:{saved_target}:"
           f"{only_target}")
    return _dc_cached_probe(
        key, _DC_ADB_PROBE_TTL,
        lambda: _dc_adb_probe_uncached(hand, only_target),
        wait=wait,
        placeholder={"ok": False, "adb": _dc_adb_binary(),
                     "target": None, "shot_ok": False, "gui_ok": False,
                     "windows_ok": False,
                     "note": "adb 自连探针进行中（hello 不等待）"})


def _dc_android_direct_probe_uncached() -> dict:
    """直连 /system/bin 真探权限，不再只看二进制存在就报 available。

    shell/root uid 直连可用；App uid（Termux）真跑一次 screencap
    到 /dev/null 与 input keyevent 0（KEYCODE_UNKNOWN，无副作用）
    验权限，探针结果缓存 5 分钟。
    """
    shot_bin = os.path.join(_DC_ANDROID_BIN, "screencap")
    input_bin = os.path.join(_DC_ANDROID_BIN, "input")
    if not os.path.exists(shot_bin) and not os.path.exists(input_bin):
        return {"shot_ok": False, "gui_ok": False,
                "note": "/system/bin/screencap 与 input 都不存在"}
    # root/shell 直连也不只查二进制存在：与 App uid 一样真跑探针，
    # ROM 拒绝时如实报不可用，不保留误报路径。
    shot_ok = gui_ok = False
    notes = []
    if os.path.exists(shot_bin):
        try:
            proc = _dc_run([shot_bin, "-p", "/dev/null"], timeout=10)
            shot_ok = proc.returncode == 0 and \
                "Capturing failed" not in (proc.stderr + proc.stdout)
            if not shot_ok:
                notes.append("直连 screencap 被拒（App uid 无截图权限）")
        except DeviceControlError:
            notes.append("直连 screencap 探针失败")
    if os.path.exists(input_bin):
        try:
            proc = _dc_run([input_bin, "keyevent", "0"], timeout=10)
            gui_ok = proc.returncode == 0 and \
                "SecurityException" not in (proc.stderr + proc.stdout) and \
                "INJECT_EVENTS" not in (proc.stderr + proc.stdout)
            if not gui_ok:
                notes.append("直连 input 被拒（App uid 无 INJECT_EVENTS 权限）")
        except DeviceControlError:
            notes.append("直连 input 探针失败")
    return {"shot_ok": shot_ok, "gui_ok": gui_ok, "note": "；".join(notes)}


def _dc_android_direct_probe(*, wait: bool = True) -> dict:
    return _dc_cached_probe(
        "android-direct", _DC_DIRECT_PROBE_TTL,
        _dc_android_direct_probe_uncached, wait=wait,
        placeholder={"shot_ok": False, "gui_ok": False,
                     "note": "直连探针进行中（hello 不等待）"})


def _dc_backend(hand: "HandServer | None" = None, *,
                wait_probe: bool = True) -> dict:
    """本机 GUI 后端实探：有什么报什么，没有就如实 unavailable。

    wait_probe=False 只用于 hello/device_status 快照：返回缓存或
    占位并后台刷新，绝不同步等 adb 探针拖住握手。"""
    plat = _dc_platform()
    if plat == "macos":
        gui = bool(shutil.which("swiftc") or shutil.which("osascript"))
        return {"platform": plat,
                "screenshot": "screencapture" if shutil.which("screencapture") else None,
                "gui": "swift-helper" if shutil.which("swiftc") else
                       ("osascript" if shutil.which("osascript") else None),
                "windows": "osascript" if shutil.which("osascript") else None,
                "available": bool(gui and shutil.which("screencapture"))}
    if plat == "linux":
        shot = next((t for t in ("scrot", "gnome-screenshot", "import")
                     if shutil.which(t)), None)
        return {"platform": plat, "screenshot": shot,
                "gui": "xdotool" if shutil.which("xdotool") else None,
                "windows": "wmctrl" if shutil.which("wmctrl") else
                           ("xdotool" if shutil.which("xdotool") else None),
                "available": bool(shot and shutil.which("xdotool"))}
    if plat == "android":
        # 优先无线 adb 自连（shell uid + 身份自证 + 截图/输入分别
        # 实测）；不行才直连 /system/bin 绝对路径真探权限。
        adb_probe = _dc_adb_probe(hand, wait=wait_probe)
        if adb_probe["ok"] and (adb_probe.get("shot_ok")
                                or adb_probe.get("gui_ok")):
            return {"platform": plat,
                    "screenshot": "adb-screencap"
                    if adb_probe.get("shot_ok") else None,
                    "gui": "adb-input" if adb_probe.get("gui_ok") else None,
                    "windows": "adb-dumpsys"
                    if adb_probe.get("windows_ok") else None,
                    "available": bool(adb_probe.get("shot_ok")
                                      and adb_probe.get("gui_ok")),
                    "adb": adb_probe["adb"],
                    "adb_target": adb_probe["target"],
                    "note": adb_probe.get("note", "")}
        direct = _dc_android_direct_probe(wait=wait_probe)
        note = "；".join(n for n in (adb_probe["note"], direct["note"]) if n)
        return {"platform": plat,
                "screenshot": "screencap" if direct["shot_ok"] else None,
                "gui": "input" if direct["gui_ok"] else None,
                "windows": "dumpsys" if direct["gui_ok"] and
                           os.path.exists("/system/bin/dumpsys") else None,
                "available": bool(direct["shot_ok"] and direct["gui_ok"]),
                "adb": adb_probe["adb"], "adb_target": None, "note": note}
    return {"platform": plat, "screenshot": None, "gui": None,
            "windows": None, "available": False}


def _dc_android_prefix(backend: dict) -> list:
    """Android 命令前缀：adb 自连走 adb shell，直连走绝对路径。"""
    if backend.get("gui") == "adb-input" or \
            backend.get("screenshot") == "adb-screencap":
        return [backend["adb"], "-s", backend["adb_target"], "shell"]
    return []


def device_capabilities(hand: "HandServer", *,
                        wait_probe: bool = True) -> dict:
    backend = _dc_backend(hand, wait_probe=wait_probe)
    gui_ok = bool(backend["gui"])
    shot_ok = bool(backend["screenshot"])
    win_ok = bool(backend["windows"])

    def cap(ok, via, note=""):
        return {"available": ok, "backend": via if ok else None,
                **({"note": note} if note else {})}

    plat = backend["platform"]
    android_note = backend.get("note", "") if plat == "android" else ""
    shot_note = ("macOS 屏幕录制未授权时截图只有壁纸+菜单栏："
                 "系统设置→隐私与安全性→屏幕录制给 python3 开开关"
                 if plat == "macos" else android_note)
    return {
        "device_id": hand.device_id, "display_name": hand.display_name,
        "platform": plat, "hand_version": hand_code_version(),
        "tools": {
            "device_status": cap(True, "hand"),
            "device_capabilities": cap(True, "hand"),
            "screen_capture": cap(shot_ok, backend["screenshot"], shot_note),
            "screen_click": cap(gui_ok, backend["gui"], android_note),
            "screen_type": cap(gui_ok, backend["gui"],
                               "Android input 仅 ASCII" if plat == "android" and gui_ok
                               else android_note),
            "screen_key": cap(gui_ok, backend["gui"], android_note),
            "screen_scroll": cap(gui_ok, backend["gui"], android_note),
            "screen_drag": cap(gui_ok, backend["gui"], android_note),
            "screen_rotate": cap(plat == "android" and gui_ok,
                                  "settings" if plat == "android" else None,
                                  "旋转仅 Android（settings put system user_rotation）"
                                  if plat != "android" else android_note),
            "screen_lock": cap(gui_ok, backend["gui"], android_note),
            "screen_wake": cap(gui_ok, backend["gui"], android_note),
            "adb_pair": cap(plat == "android" and bool(_dc_adb_binary()),
                            "adb" if plat == "android" else None,
                            "" if plat == "android" and _dc_adb_binary()
                            else ("非 Android 无 adb 配对" if plat != "android"
                                  else "未找到 adb 客户端（Termux 里 "
                                       "pkg install android-tools）")),
            "window_list": cap(win_ok, backend["windows"]),
            "app_activate": cap(win_ok or gui_ok,
                                backend["windows"] or backend["gui"]),
            **{name: cap(plat == "android" and gui_ok,
                         "pm/svc" if plat == "android" else None,
                         "" if plat == "android" else "仅 Android")
               for name in ("app_list", "app_force_stop", "app_uninstall",
                            "wifi_status", "wifi_toggle",
                            "bluetooth_status", "bluetooth_toggle")},
            "events_list": cap(True, "hand"),
            "events_ack": cap(True, "hand"),
            "events_test": cap(True, "hand"),
            "agent_heartbeat": cap(True, "hand"),
        },
        "gui_mutating_requires_confirm": True,
    }


def _dc_events(hand: "HandServer") -> list:
    events = hand.state.load_json(_DC_EVENTS_FILE, [])
    return events if isinstance(events, list) else []


def _dc_publish_event(hand: "HandServer", event_type: str, data: dict) -> dict:
    event = {"id": "evt-" + uuid.uuid4().hex[:12], "ts": int(time.time()),
             "type": event_type, "data": data, "acked": False}
    with hand.state.lock:
        events = _dc_events(hand)
        events.append(event)
        hand.state.save_json(_DC_EVENTS_FILE, events[-_DC_MAX_EVENTS:])
    try:
        hand.publish_event("", "device." + event_type, event)
    except Exception:
        pass
    return event


def _dc_check_heartbeats(hand: "HandServer") -> None:
    now = int(time.time())
    stale = []
    with hand.state.lock:
        beats = hand.state.load_json(_DC_HEARTBEATS_FILE, {})
        if not isinstance(beats, dict):
            return
        changed = False
        for agent_id, rec in beats.items():
            if not isinstance(rec, dict):
                continue
            last = int(rec.get("last_seen", 0) or 0)
            if last and now - last > _DC_HEARTBEAT_STALE_SECONDS \
                    and rec.get("stale_reported_for") != last:
                # 先在锁内落去重标记并持久化，并发检查只会有一方
                # 收集到这条过期心跳；事件发布移到锁外（见下）。
                rec["stale_reported_for"] = last
                changed = True
                stale.append((agent_id, last))
        if changed:
            hand.state.save_json(_DC_HEARTBEATS_FILE, beats)
    # 发布在 state.lock 之外：_dc_publish_event 自己要取 state.lock
    # 写事件队列、还要往 WS 订阅者投递，持锁发布会把所有 state
    # 操作堵在投递后面（锁嵌套 + 长持锁）。
    for agent_id, last in stale:
        _dc_publish_event(hand, "heartbeat_missed",
                          {"agent_id": agent_id, "last_seen": last,
                           "stale_seconds": now - last})


def device_status(hand: "HandServer") -> dict:
    _dc_check_heartbeats(hand)
    events = _dc_events(hand)
    beats = hand.state.load_json(_DC_HEARTBEATS_FILE, {})
    return {
        "device_id": hand.device_id, "display_name": hand.display_name,
        "platform": _dc_platform(), "pid": os.getpid(),
        "hand_version": hand_code_version(),
        "uptime_seconds": round(max(0.0, time.time() -
                                    getattr(hand, "started_at", time.time())), 3),
        "agents_count": hand._hello_agents_count(),
        "gui_available": _dc_backend(hand, wait_probe=False)["available"],
        "events_pending": sum(1 for e in events
                              if isinstance(e, dict) and not e.get("acked")),
        "heartbeats": beats if isinstance(beats, dict) else {},
    }


def _dc_num(args: dict, key: str) -> float:
    try:
        value = float(args.get(key))
    except (TypeError, ValueError):
        raise DeviceControlError("invalid", f"参数 {key} 必须是数字")
    if not (-100000 <= value <= 100000):
        raise DeviceControlError("invalid", f"参数 {key} 超出范围")
    return value


def _dc_run(argv: list, timeout: float = 20.0,
            stdin_text: str | None = None) -> subprocess.CompletedProcess:
    try:
        return subprocess.run(argv, capture_output=True, text=True,
                              input=stdin_text, timeout=timeout)
    except (OSError, subprocess.TimeoutExpired) as e:
        raise DeviceControlError("unavailable", f"后端命令失败：{e}")


def _dc_run_binary(argv: list, timeout: float = 20.0) -> subprocess.CompletedProcess:
    try:
        return subprocess.run(argv, capture_output=True, timeout=timeout)
    except (OSError, subprocess.TimeoutExpired) as e:
        raise DeviceControlError("unavailable", f"后端命令失败：{e}")


# macOS GUI helper：与 power-king 同思路（CGEvent），源码内嵌、
# 首次使用时 swiftc 编译到 state-dir 缓存；无 swiftc 时退 osascript
# 只做窗口/App，坐标动作如实 unavailable。
_DC_SWIFT_HELPER = r'''
import Cocoa
let a = CommandLine.arguments
func post(_ e: CGEvent?) { e?.post(tap: .cghidEventTap) }
func mouse(_ type: CGEventType, _ x: Double, _ y: Double,
           _ btn: CGMouseButton = .left, _ clicks: Int64 = 1) {
    let e = CGEvent(mouseEventSource: nil, mouseType: type,
                    mouseCursorPosition: CGPoint(x: x, y: y), mouseButton: btn)
    e?.setIntegerValueField(.mouseEventClickState, value: clicks)
    post(e)
}
switch a.count > 1 ? a[1] : "" {
case "click":
    let x = Double(a[2])!, y = Double(a[3])!
    let btn: CGMouseButton = a.count > 4 && a[4] == "right" ? .right : .left
    let n = a.count > 5 ? Int(a[5])! : 1
    mouse(.mouseMoved, x, y)
    for i in 1...n {
        mouse(btn == .right ? .rightMouseDown : .leftMouseDown, x, y, btn, Int64(i))
        mouse(btn == .right ? .rightMouseUp : .leftMouseUp, x, y, btn, Int64(i))
    }
case "drag":
    let x1 = Double(a[2])!, y1 = Double(a[3])!, x2 = Double(a[4])!, y2 = Double(a[5])!
    mouse(.mouseMoved, x1, y1)
    mouse(.leftMouseDown, x1, y1)
    for i in 1...10 {
        let t = Double(i) / 10.0
        mouse(.leftMouseDragged, x1 + (x2 - x1) * t, y1 + (y2 - y1) * t)
        Thread.sleep(forTimeInterval: 0.02)
    }
    mouse(.leftMouseUp, x2, y2)
case "scroll":
    let dx = Int32(a[2])!, dy = Int32(a[3])!
    post(CGEvent(scrollWheelEvent2Source: nil, units: .pixel,
                 wheelCount: 2, wheel1: dy, wheel2: dx, wheel3: 0))
case "type":
    let text = a[2]
    for ch in text {
        var units = Array(String(ch).utf16)
        let down = CGEvent(keyboardEventSource: nil, virtualKey: 0, keyDown: true)
        down?.keyboardSetUnicodeString(stringLength: units.count, unicodeString: &units)
        post(down)
        let up = CGEvent(keyboardEventSource: nil, virtualKey: 0, keyDown: false)
        up?.keyboardSetUnicodeString(stringLength: units.count, unicodeString: &units)
        post(up)
    }
case "key":
    let codes: [String: CGKeyCode] = ["return": 36, "enter": 36, "tab": 48,
        "space": 49, "escape": 53, "esc": 53, "delete": 51, "backspace": 51,
        "left": 123, "right": 124, "down": 125, "up": 126, "home": 115,
        "end": 119, "pageup": 116, "pagedown": 121]
    guard let code = codes[a[2].lowercased()] else { exit(2) }
    post(CGEvent(keyboardEventSource: nil, virtualKey: code, keyDown: true))
    post(CGEvent(keyboardEventSource: nil, virtualKey: code, keyDown: false))
default:
    exit(2)
}
'''


def _dc_mac_helper(hand: "HandServer") -> str:
    helper = os.path.join(hand.state.dir, "gui-helper")
    if os.path.isfile(helper) and os.access(helper, os.X_OK):
        return helper
    if not shutil.which("swiftc"):
        raise DeviceControlError(
            "unavailable", "macOS GUI 坐标动作需要 swiftc 编译 helper，本机没有")
    src = os.path.join(hand.state.dir, "gui-helper.swift")
    with open(src, "w", encoding="utf-8") as f:
        f.write(_DC_SWIFT_HELPER)
    proc = _dc_run(["swiftc", "-O", src, "-o", helper], timeout=180)
    if proc.returncode != 0 or not os.path.isfile(helper):
        raise DeviceControlError(
            "unavailable", "gui-helper 编译失败：" + (proc.stderr or "")[-500:])
    return helper


def _dc_screenshot(hand: "HandServer") -> dict:
    backend = _dc_backend(hand)
    if not backend["screenshot"]:
        raise DeviceControlError(
            "unavailable",
            f"{backend['platform']} 无截图后端"
            + (f"：{backend['note']}" if backend.get("note") else
               "（装 scrot/xdotool 或在 Mac/Android 上跑 Hand）"))
    tool = backend["screenshot"]
    if tool == "adb-screencap":
        # adb exec-out 直接回 PNG 字节，不落设备文件（shell 写不了
        # Termux 目录、/sdcard 又要权限）；校验 PNG 魔数防把错误
        # 文本当图片回。
        proc = _dc_run_binary(
            [backend["adb"], "-s", backend["adb_target"], "exec-out",
             "/system/bin/screencap", "-p"])
        data = proc.stdout or b""
        if proc.returncode != 0 or not data.startswith(b"\x89PNG"):
            _dc_clear_probe_cache()
            raise DeviceControlError(
                "unavailable",
                "adb screencap 失败（无线调试可能已关/端口已变）："
                + (proc.stderr or b"").decode("utf-8", "replace")[-300:])
        if len(data) > _DC_MAX_SCREENSHOT_BYTES:
            raise DeviceControlError(
                "unavailable",
                f"截图 {len(data)} 字节超过上限 {_DC_MAX_SCREENSHOT_BYTES}")
        return {"format": "png", "bytes": len(data), "backend": tool,
                "image_b64": base64.b64encode(data).decode("ascii")}
    with tempfile.NamedTemporaryFile(suffix=".png", delete=False) as tmp:
        path = tmp.name
    try:
        if tool == "screencapture":
            proc = _dc_run(["screencapture", "-x", "-t", "png", path])
        elif tool == "scrot":
            proc = _dc_run(["scrot", "-o", path])
        elif tool == "gnome-screenshot":
            proc = _dc_run(["gnome-screenshot", "-f", path])
        elif tool == "import":
            proc = _dc_run(["import", "-window", "root", path])
        elif tool == "screencap":
            proc = _dc_run(["/system/bin/screencap", "-p", path])
        else:
            raise DeviceControlError("unavailable", f"未知截图后端 {tool}")
        if proc.returncode != 0 or not os.path.isfile(path) \
                or os.path.getsize(path) == 0:
            if tool == "screencap":
                _dc_clear_probe_cache()
            raise DeviceControlError(
                "unavailable",
                "截图失败（macOS 多为屏幕录制未授权）：" +
                (proc.stderr or proc.stdout or "")[-300:])
        size = os.path.getsize(path)
        if size > _DC_MAX_SCREENSHOT_BYTES:
            raise DeviceControlError(
                "unavailable", f"截图 {size} 字节超过上限 {_DC_MAX_SCREENSHOT_BYTES}")
        with open(path, "rb") as f:
            data = f.read()
        return {"format": "png", "bytes": len(data),
                "image_b64": base64.b64encode(data).decode("ascii")}
    finally:
        try:
            os.unlink(path)
        except OSError:
            pass


def _dc_gui(hand: "HandServer", action: str, args: dict) -> dict:
    backend = _dc_backend(hand)
    plat = backend["platform"]
    if not backend["gui"]:
        raise DeviceControlError(
            "unavailable", f"{plat} 无 GUI 后端，{action} 不可用"
            + (f"：{backend['note']}" if backend.get("note") else ""))
    android_input = _dc_android_prefix(backend) + ["/system/bin/input"]
    runs = 1  # argv 实际执行次数（仅 Android 双击为 2，其余恒 1）
    if action == "screen_click":
        x, y = _dc_num(args, "x"), _dc_num(args, "y")
        button = str(args.get("button", "left"))
        if button not in ("left", "right"):
            raise DeviceControlError("invalid", "button 只许 left/right")
        clicks = int(args.get("clicks", 1) or 1)
        if clicks not in (1, 2):
            raise DeviceControlError("invalid", "clicks 只许 1/2")
        if plat == "macos":
            argv = [_dc_mac_helper(hand), "click", str(x), str(y), button, str(clicks)]
        elif plat == "linux":
            argv = ["xdotool", "mousemove", str(int(x)), str(int(y)),
                    "click", "--repeat", str(clicks),
                    "3" if button == "right" else "1"]
        elif plat == "android":
            # input tap 一次命令恰好一次点击：双击就是把同一 argv
            # 在函数尾统一执行 clicks 次，不在分支里先偷跑一次
            # （旧写法分支内跑一次 + 尾部再跑一次，次数虽对但
            # 首击退出码没人查、结构也易被误读成四次）。
            argv = android_input + ["tap", str(int(x)), str(int(y))]
            runs = clicks
        else:
            raise DeviceControlError("unavailable", f"{plat} 不支持 {action}")
    elif action == "screen_drag":
        x1, y1 = _dc_num(args, "x1"), _dc_num(args, "y1")
        x2, y2 = _dc_num(args, "x2"), _dc_num(args, "y2")
        if plat == "macos":
            argv = [_dc_mac_helper(hand), "drag", str(x1), str(y1), str(x2), str(y2)]
        elif plat == "linux":
            argv = ["xdotool", "mousemove", str(int(x1)), str(int(y1)),
                    "mousedown", "1", "mousemove", str(int(x2)), str(int(y2)),
                    "mouseup", "1"]
        elif plat == "android":
            argv = android_input + ["swipe", str(int(x1)), str(int(y1)),
                    str(int(x2)), str(int(y2)), "300"]
        else:
            raise DeviceControlError("unavailable", f"{plat} 不支持 {action}")
    elif action == "screen_scroll":
        dx, dy = int(_dc_num(args, "dx")), int(_dc_num(args, "dy"))
        if plat == "macos":
            argv = [_dc_mac_helper(hand), "scroll", str(dx), str(dy)]
        elif plat == "linux":
            btn = "5" if dy < 0 else "4"
            argv = ["xdotool", "click", "--repeat",
                    str(max(1, abs(dy) // 100 or 1)), btn]
        elif plat == "android":
            argv = android_input + ["swipe", "500", "800", "500",
                    str(800 + dy), "200"]
        else:
            raise DeviceControlError("unavailable", f"{plat} 不支持 {action}")
    elif action == "screen_type":
        text = str(args.get("text", ""))
        if not text or len(text) > 10000:
            raise DeviceControlError("invalid", "text 为空或超过 10000 字")
        if plat == "macos":
            argv = [_dc_mac_helper(hand), "type", text]
        elif plat == "linux":
            argv = ["xdotool", "type", "--", text]
        elif plat == "android":
            if not text.isascii():
                raise DeviceControlError(
                    "unavailable", "Android input text 仅 ASCII，中文请走剪贴板/App 内输入")
            argv = android_input + ["text", text.replace(" ", "%s")]
        else:
            raise DeviceControlError("unavailable", f"{plat} 不支持 {action}")
    elif action == "screen_key":
        key = str(args.get("key", "")).strip().lower()
        if not re.fullmatch(r"[a-z0-9_+-]{1,32}", key):
            raise DeviceControlError("invalid", "key 名称不合法")
        if plat == "macos":
            argv = [_dc_mac_helper(hand), "key", key]
        elif plat == "linux":
            argv = ["xdotool", "key", key]
        elif plat == "android":
            codes = {"return": "66", "enter": "66", "tab": "61",
                     "space": "62", "escape": "111", "esc": "111",
                     "delete": "67", "backspace": "67", "left": "21",
                     "right": "22", "down": "20", "up": "19",
                     "home": "3", "back": "4"}
            if key not in codes:
                raise DeviceControlError("invalid", f"Android 不支持按键 {key}")
            argv = android_input + ["keyevent", codes[key]]
        else:
            raise DeviceControlError("unavailable", f"{plat} 不支持 {action}")
    elif action == "screen_rotate":
        direction = str(args.get("direction", "")).strip().lower()
        rotation = _DC_ROTATIONS.get(direction)
        if rotation is None:
            raise DeviceControlError(
                "invalid",
                "direction 须为 portrait/landscape/reverse_portrait/"
                "reverse_landscape（或 0/1/2/3）")
        if plat != "android":
            raise DeviceControlError(
                "unavailable", f"{plat} 不支持 {action}（仅 Android）")
        argv = _dc_android_prefix(backend) + [
            "/system/bin/settings", "put", "system",
            "accelerometer_rotation", "0"]
        proc = _dc_run(argv)
        out = (proc.stderr or "") + (proc.stdout or "")
        if proc.returncode != 0 or "SecurityException" in out \
                or "INJECT_EVENTS" in out:
            _dc_clear_probe_cache()
            raise DeviceControlError(
                "execution_failed",
                f"{action} 关闭自动旋转失败（退出码 {proc.returncode}）："
                + out[-300:])
        argv = _dc_android_prefix(backend) + [
            "/system/bin/settings", "put", "system",
            "user_rotation", rotation]
    elif action == "screen_lock":
        if plat == "android":
            argv = android_input + ["keyevent", "26"]
        elif plat == "linux":
            argv = ["xdotool", "key", "XF86PowerOff"]
        elif plat == "macos":
            argv = ["pmset", "displaysleepnow"]
        else:
            raise DeviceControlError("unavailable", f"{plat} 不支持 {action}")
    elif action == "screen_wake":
        # 仅点亮屏幕：有 PIN 锁屏时系统仍显示安全锁，不绕过认证。
        if plat == "android":
            argv = android_input + ["keyevent", "224"]
        elif plat == "linux":
            argv = ["xdotool", "key", "XF86WakeUp"]
        elif plat == "macos":
            argv = ["caffeinate", "-u", "-t", "2"]
        else:
            raise DeviceControlError("unavailable", f"{plat} 不支持 {action}")
    else:
        raise DeviceControlError("invalid", f"未知 GUI 动作 {action}")
    for _ in range(runs):
        proc = _dc_run(argv)
        out = (proc.stderr or "") + (proc.stdout or "")
        if proc.returncode != 0 or "SecurityException" in out \
                or "INJECT_EVENTS" in out:
            if plat == "android":
                _dc_clear_probe_cache()
            raise DeviceControlError(
                "execution_failed",
                f"{action} 失败（退出码 {proc.returncode}）："
                + out[-300:])
    return {"ok": True, "action": action, "backend": backend["gui"]}


def _dc_window_list(hand: "HandServer") -> dict:
    backend = _dc_backend(hand)
    plat = backend["platform"]
    if not backend["windows"]:
        raise DeviceControlError("unavailable", f"{plat} 无窗口列表后端")
    if plat == "macos":
        script = ('tell application "System Events" to get name of '
                  'every process whose visible is true')
        proc = _dc_run(["osascript", "-e", script])
        front = _dc_run(["osascript", "-e",
                         'tell application "System Events" to get name of '
                         'first process whose frontmost is true'])
        if proc.returncode != 0:
            raise DeviceControlError("execution_failed",
                                     "window_list 失败：" + (proc.stderr or "")[-300:])
        apps = [a.strip() for a in proc.stdout.split(",") if a.strip()]
        return {"apps": apps, "frontmost": front.stdout.strip(),
                "backend": "osascript"}
    if plat == "linux" and backend["windows"] == "wmctrl":
        proc = _dc_run(["wmctrl", "-l"])
        if proc.returncode != 0:
            raise DeviceControlError("execution_failed",
                                     "window_list 失败：" + (proc.stderr or "")[-300:])
        windows = []
        for line in proc.stdout.splitlines():
            parts = line.split(None, 3)
            if len(parts) == 4:
                windows.append({"id": parts[0], "desktop": parts[1],
                                "host": parts[2], "title": parts[3]})
        return {"windows": windows, "backend": "wmctrl"}
    if plat == "android":
        proc = _dc_run(_dc_android_prefix(backend) +
                       ["/system/bin/dumpsys", "window", "windows"])
        focus = ""
        for line in proc.stdout.splitlines():
            if "mCurrentFocus" in line or "mFocusedApp" in line:
                focus = line.strip()
                break
        return {"focused": focus, "backend": backend["windows"]}
    raise DeviceControlError("unavailable", f"{plat} 不支持 window_list")


def _dc_app_activate(hand: "HandServer", args: dict) -> dict:
    name = str(args.get("app", "")).strip()
    if not name or len(name) > 200:
        raise DeviceControlError("invalid", "app 名称为空或太长")
    backend = _dc_backend(hand)
    plat = backend["platform"]
    if plat == "macos":
        proc = _dc_run(["osascript", "-e",
                        "on run argv\n"
                        "tell application (item 1 of argv) to activate\n"
                        "end run", name])
    elif plat == "linux" and backend["windows"] == "wmctrl":
        proc = _dc_run(["wmctrl", "-a", name])
    elif plat == "android":
        if not re.fullmatch(r"[a-zA-Z0-9_.]+", name):
            raise DeviceControlError("invalid", "Android app 须为包名")
        proc = _dc_run(_dc_android_prefix(backend) +
                       ["/system/bin/monkey", "-p", name, "-c",
                        "android.intent.category.LAUNCHER", "1"])
    else:
        raise DeviceControlError("unavailable", f"{plat} 不支持 app_activate")
    if proc.returncode != 0:
        raise DeviceControlError(
            "execution_failed",
            f"app_activate 失败：{(proc.stderr or proc.stdout or '')[-300:]}")
    result = {"ok": True, "app": name,
              "backend": backend["windows"] or backend["gui"]}
    if plat == "macos":
        try:
            result["frontmost"] = _dc_window_list(hand).get("frontmost", "")
        except DeviceControlError:
            pass
    return result


def _dc_app_manage(hand: "HandServer", action: str, args: dict) -> dict:
    """应用管理 + WiFi/蓝牙开关（仅 Android，pm/am/svc/settings）。

    app_force_stop 走 am force-stop（adb shell 权限，真强停，
    含前台 App）；屏幕腿 screen_app_kill_background 只是
    killBackgroundProcesses（杀后台、不能停前台），两条路径
    命名/语义严格拆分，不得互称。uninstall 走
    pm uninstall 并核 Success 回执；自家包 wherevercode.agent
    拒绝 stop/uninstall（不杀控制腿本身）。开关切换后回读
    settings global 状态核对，不一致如实报 execution_failed。
    """
    backend = _dc_backend(hand)
    plat = backend["platform"]
    if plat != "android" or not backend["gui"]:
        raise DeviceControlError(
            "unavailable", f"{plat} 不支持 {action}（仅 Android）")
    prefix = _dc_android_prefix(backend)

    def run(argv):
        proc = _dc_run(prefix + argv)
        out = (proc.stdout or "") + (proc.stderr or "")
        if proc.returncode != 0 or "SecurityException" in out:
            _dc_clear_probe_cache()
            raise DeviceControlError(
                "execution_failed",
                f"{action} 失败（退出码 {proc.returncode}）：{out[-300:]}")
        return out

    def package_arg():
        pkg = str(args.get("package", "")).strip()
        if not re.fullmatch(_DC_PACKAGE_RE, pkg) or len(pkg) > 200:
            raise DeviceControlError("invalid", "package 须为合法包名")
        if pkg == _DC_OWN_PACKAGE:
            raise DeviceControlError(
                "invalid", "拒绝 stop/uninstall 自家包 wherevercode.agent")
        return pkg

    def radio_state(key):
        out = run(["/system/bin/settings", "get", "global", key]).strip()
        return {"1": True, "0": False}.get(out)

    if action == "app_list":
        argv = ["/system/bin/pm", "list", "packages"]
        if args.get("third_party_only", True) is not False:
            argv.append("-3")
        pkgs = [line.split(":", 1)[1].strip()
                for line in run(argv).splitlines()
                if line.startswith("package:")]
        pkgs = sorted(p for p in pkgs if re.fullmatch(_DC_PACKAGE_RE, p))
        return {"ok": True, "packages": pkgs[:500], "count": len(pkgs),
                "truncated": len(pkgs) > 500}
    if action == "app_force_stop":
        pkg = package_arg()
        run(["/system/bin/am", "force-stop", pkg])
        return {"ok": True, "package": pkg,
                "outcome": "FORCE_STOPPED", "semantics": "force_stop"}
    if action == "app_uninstall":
        pkg = package_arg()
        out = run(["/system/bin/pm", "uninstall", pkg])
        if "Success" not in out:
            raise DeviceControlError(
                "execution_failed", f"pm uninstall 未成功：{out[-300:]}")
        return {"ok": True, "package": pkg, "outcome": "UNINSTALLED"}
    if action in ("wifi_status", "bluetooth_status"):
        key = "wifi_on" if action == "wifi_status" else "bluetooth_on"
        return {"ok": True, "radio": key[:-3], "enabled": radio_state(key)}
    if action in ("wifi_toggle", "bluetooth_toggle"):
        radio = "wifi" if action == "wifi_toggle" else "bluetooth"
        raw = args.get("enabled")
        if isinstance(raw, bool):
            on = raw
        elif str(raw).strip().lower() in ("on", "true", "1", "enable"):
            on = True
        elif str(raw).strip().lower() in ("off", "false", "0", "disable"):
            on = False
        else:
            raise DeviceControlError("invalid", "enabled 须为 true/false")
        key = radio + "_on"
        before = radio_state(key)
        if before is on:
            return {"ok": True, "radio": radio, "enabled": on,
                    "outcome": "DONE_ALREADY"}
        run(["/system/bin/svc", radio, "enable" if on else "disable"])
        after = radio_state(key)
        if after is not on:
            raise DeviceControlError(
                "execution_failed",
                f"{radio} 切换后回读 enabled={after}，与目标 {on} 不一致")
        return {"ok": True, "radio": radio, "enabled": after,
                "enabled_before": before, "outcome": "DONE"}
    raise DeviceControlError("invalid", f"未知应用管理动作 {action}")


def _dc_adb_host(target: str) -> str:
    host = target.rsplit(":", 1)[0].lower()
    return "127.0.0.1" if host == "localhost" else host


def _dc_adb_pair(hand: "HandServer", args: dict) -> dict:
    """无线调试配对+连接：Funk 开无线调试给配对码，Agent 在本机配。

    connect_target 必填且与 pair_target 同主机（只许端口不同），
    自证只针对本次 connect_target，不许配对 A 却控制 B。配对码
    走 stdin 不进 argv、不落盘、不进审计；只落盘 connect target。
    身份自证失败就断开本次连接并清落盘。"""
    if _dc_platform() != "android":
        raise DeviceControlError("unavailable", "adb_pair 只在 Android Hand 上可用")
    adb = _dc_adb_binary()
    if not adb:
        raise DeviceControlError(
            "unavailable",
            "未找到 adb 客户端（Termux 里 pkg install android-tools）")
    pair_target = str(args.get("pair_target", "")).strip()
    connect_target = str(args.get("connect_target", "")).strip()
    code = str(args.get("code", "")).strip()
    if not _dc_adb_target_ok(pair_target):
        raise DeviceControlError("invalid", "pair_target 须为 host:port")
    if not connect_target:
        raise DeviceControlError(
            "invalid",
            "connect_target 必填（无线调试主页面 IP:端口，与配对端口不同）")
    if not _dc_adb_target_ok(connect_target):
        raise DeviceControlError("invalid", "connect_target 须为 host:port")
    if _dc_adb_host(pair_target) != _dc_adb_host(connect_target):
        raise DeviceControlError(
            "invalid",
            "pair_target 与 connect_target 必须同主机（只许端口不同），"
            "不许配对 A 却控制 B")
    if not re.fullmatch(r"[0-9]{6}", code):
        raise DeviceControlError("invalid", "code 须为无线调试 6 位配对码")
    proc = _dc_run([adb, "pair", pair_target], timeout=30,
                   stdin_text=code + "\n")
    out = (proc.stdout or "") + (proc.stderr or "")
    if proc.returncode != 0 or "Successfully paired" not in out:
        raise DeviceControlError(
            "execution_failed",
            "adb pair 失败（配对码过期/端口不对最常见）："
            + out.replace(code, "***")[-300:])
    proc = _dc_run([adb, "connect", connect_target], timeout=30)
    out = (proc.stdout or "") + (proc.stderr or "")
    if "connected" not in out:
        raise DeviceControlError(
            "execution_failed",
            "已配对但 adb connect 失败：" + out[-300:])
    with hand.state.lock:
        hand.state.save_json(_DC_ADB_FILE, {"target": connect_target})
    _dc_clear_probe_cache()
    # 自证只针对本次 connect_target，不由其他已连接候选替代。
    probe = _dc_adb_probe(hand, only_target=connect_target)
    if not probe["ok"] or probe["target"] != connect_target:
        try:
            _dc_run([adb, "disconnect", connect_target], timeout=10)
        except DeviceControlError:
            pass
        with hand.state.lock:
            hand.state.save_json(_DC_ADB_FILE, {})
        _dc_clear_probe_cache()
        raise DeviceControlError(
            "execution_failed",
            "已配对但本机身份自证未通过：" + probe["note"])
    return {"ok": True, "paired": True, "adb_target": connect_target,
            "backend": "adb-input",
            "shot_ok": bool(probe.get("shot_ok")),
            "gui_ok": bool(probe.get("gui_ok")),
            "note": probe.get("note", "")}


def device_control_call(hand: "HandServer", action: str, args: dict,
                        *, confirmed: bool, via: str) -> dict:
    """设备控制统一入口：确认门 + 审计 + 结构化结果。"""
    if action not in DEVICE_CONTROL_ACTIONS:
        raise DeviceControlError("invalid", f"未知设备控制动作 {action}")
    if not isinstance(args, dict):
        args = {}
    if action in DEVICE_CONTROL_GUI_MUTATING and confirmed is not True:
        hand.state.audit({"event": "device_control", "action": action,
                          "via": via, "ok": False, "reason": "confirm_required"})
        raise DeviceControlError(
            "confirm_required",
            f"{action} 是 GUI 写动作，需要 confirmed=true（与 power-king 同口径）")
    try:
        if action == "device_status":
            result = device_status(hand)
            # 中继自动配置：已批准客户端经密封 admin 通道拿到中继
            # 地址+令牌，App 配对后自动保存，用户不用手填。
            if getattr(hand, "tcp_relay_addr", ""):
                result["tcp_relay_address"] = hand.tcp_relay_addr
                result["tcp_relay_token"] = hand.tcp_relay_secret
        elif action == "device_capabilities":
            result = device_capabilities(hand)
        elif action == "adb_pair":
            result = _dc_adb_pair(hand, args)
        elif action == "screen_capture":
            result = _dc_screenshot(hand)
        elif action in ("app_list", "app_force_stop", "app_uninstall",
                        "wifi_status", "wifi_toggle",
                        "bluetooth_status", "bluetooth_toggle"):
            result = _dc_app_manage(hand, action, args)
        elif action in DEVICE_CONTROL_GUI_MUTATING and action != "app_activate":
            result = _dc_gui(hand, action, args)
        elif action == "window_list":
            result = _dc_window_list(hand)
        elif action == "app_activate":
            result = _dc_app_activate(hand, args)
        elif action == "events_list":
            _dc_check_heartbeats(hand)
            pending_only = args.get("pending_only", True) is not False
            events = [e for e in _dc_events(hand) if isinstance(e, dict)
                      and (not pending_only or not e.get("acked"))]
            result = {"events": events[-100:], "pending":
                      sum(1 for e in events if not e.get("acked"))}
        elif action == "events_ack":
            ids = args.get("ids") or ([args["id"]] if args.get("id") else [])
            if not isinstance(ids, list) or not ids:
                raise DeviceControlError("invalid", "events_ack 需要 ids 列表")
            acked = 0
            with hand.state.lock:
                events = _dc_events(hand)
                for e in events:
                    if isinstance(e, dict) and e.get("id") in ids \
                            and not e.get("acked"):
                        e["acked"] = True
                        acked += 1
                hand.state.save_json(_DC_EVENTS_FILE, events)
            result = {"ok": True, "acked": acked}
        elif action == "events_test":
            result = {"ok": True, "event": _dc_publish_event(
                hand, "test", {"message": str(args.get("message", "ping"))[:200]})}
        elif action == "agent_heartbeat":
            agent_id = str(args.get("agent_id", "")).strip()
            if not agent_id or len(agent_id) > 128:
                raise DeviceControlError("invalid", "agent_heartbeat 需要 agent_id")
            now = int(time.time())
            with hand.state.lock:
                beats = hand.state.load_json(_DC_HEARTBEATS_FILE, {})
                if not isinstance(beats, dict):
                    beats = {}
                beats[agent_id] = {"last_seen": now,
                                   "status": str(args.get("status", "alive"))[:64]}
                hand.state.save_json(_DC_HEARTBEATS_FILE, beats)
            result = {"ok": True, "agent_id": agent_id, "last_seen": now}
        else:  # pragma: no cover - 上面已穷举
            raise DeviceControlError("invalid", f"未知设备控制动作 {action}")
    except DeviceControlError:
        hand.state.audit({"event": "device_control", "action": action,
                          "via": via, "ok": False})
        raise
    hand.state.audit({"event": "device_control", "action": action,
                      "via": via, "ok": True})
    return result


# --------------------------------------------------------------------------
# MCP 服务（mcp 扩展点；同时是 protocol/mcp 的一个实现）
# --------------------------------------------------------------------------
# 只学老项目 cross_device_mcp.py 的协议思路（stdio JSON-RPC 2.0、
# protocolVersion 2024-11-05、四工具 list/read/write/run），源码自主写。
# 工具语义与 Hand 的 list/read/write/run 同款；run 走通用 runner；
# 文件夹门禁与 Hand 一致（须在授权表里），绝不本地回落、绝不执行
# 白名单外的命令。

MCP_PROTOCOL_VERSION = "2024-11-05"
MCP_SERVER_NAME = "wherevercode-hand-mcp"
MCP_SERVER_VERSION = "1"


def mcp_tool_defs() -> list[dict]:
    return [
        {"name": "list",
         "description": "列出项目所在设备上文件夹里的文件和子文件夹。"
                        "这些操作发生在项目所在设备上，不在本机执行。",
         "inputSchema": {"type": "object",
                         "properties": {"folder": {"type": "string"},
                                        "path": {"type": "string"}},
                         "required": ["folder"],
                         "additionalProperties": False}},
        {"name": "read",
         "description": "读项目所在设备上一个文本文件的内容。",
         "inputSchema": {"type": "object",
                         "properties": {"folder": {"type": "string"},
                                        "path": {"type": "string"}},
                         "required": ["folder", "path"],
                         "additionalProperties": False}},
        {"name": "write",
         "description": "在项目所在设备上新建或覆盖一个文本文件。",
         "inputSchema": {"type": "object",
                         "properties": {"folder": {"type": "string"},
                                        "path": {"type": "string"},
                                        "content": {"type": "string"}},
                         "required": ["folder", "path", "content"],
                         "additionalProperties": False}},
        {"name": "run",
         "description": "在项目所在设备上经已注册的 Agent 执行一条提示。"
                        "Agent 由注册表解析，不接受任意 shell 命令。",
         "inputSchema": {"type": "object",
                         "properties": {"agent_id": {"type": "string"},
                                        "folder": {"type": "string"},
                                        "prompt": {"type": "string"},
                                        "timeout": {"type": "number"}},
                         "required": ["agent_id", "folder", "prompt"],
                         "additionalProperties": False}},
    ] + _dc_mcp_tool_defs()


def _dc_mcp_tool_defs() -> list[dict]:
    """设备控制 MCP 工具（吸收 power-king 独有能力）。

    GUI 写动作的 inputSchema 带 confirm，执法在 device_control_call；
    截图回 MCP image content，其余回 JSON 文本。
    """
    def tool(name, desc, props=None, required=None):
        return {"name": name, "description": desc,
                "inputSchema": {"type": "object",
                                "properties": props or {},
                                "required": required or [],
                                "additionalProperties": False}}
    confirm = {"confirm": {"type": "boolean",
                           "description": "GUI 写动作必须 true"}}
    num = {"type": "number"}
    return [
        tool("device_status", "本设备状态：平台/版本/运行时长/Agent 数/事件与心跳。"),
        tool("device_capabilities", "本设备能力自报：每个设备控制工具是否可用及后端。"),
        tool("adb_pair", "Android 无线调试配对+连接本机 adb（配对码不落盘不记审计）。",
             {"pair_target": {"type": "string"},
              "connect_target": {"type": "string"},
              "code": {"type": "string"}, **confirm},
             ["pair_target", "connect_target", "code"]),
        tool("screen_capture", "截取本设备屏幕（PNG）。"),
        tool("screen_click", "在本设备屏幕坐标点击。",
             {"x": num, "y": num, "button": {"type": "string"},
              "clicks": {"type": "integer"}, **confirm}, ["x", "y"]),
        tool("screen_type", "在本设备当前焦点输入文本（不记审计正文）。",
             {"text": {"type": "string"}, **confirm}, ["text"]),
        tool("screen_key", "在本设备发送按键（return/tab/escape/方向键等）。",
             {"key": {"type": "string"}, **confirm}, ["key"]),
        tool("screen_scroll", "在本设备滚动（dx/dy 像素）。",
             {"dx": num, "dy": num, **confirm}, ["dx", "dy"]),
        tool("screen_drag", "在本设备从 (x1,y1) 拖到 (x2,y2)。",
             {"x1": num, "y1": num, "x2": num, "y2": num, **confirm},
             ["x1", "y1", "x2", "y2"]),
        tool("screen_rotate", "旋转本设备屏幕（仅 Android）。",
             {"direction": {"type": "string"}, **confirm}, ["direction"]),
        tool("screen_lock", "锁屏本设备。", {**confirm}),
        tool("screen_wake", "唤醒本设备屏幕（不绕过 PIN 锁屏）。", {**confirm}),
        tool("window_list", "列出本设备可见 App/窗口与前台 App。"),
        tool("app_activate", "把本设备上的 App 切到前台（Android 传包名）。",
             {"app": {"type": "string"}, **confirm}, ["app"]),
        tool("app_list", "列出本设备已装应用包名（仅 Android，默认第三方）。",
             {"third_party_only": {"type": "boolean"}}),
        tool("app_force_stop",
             "强停本设备上的 App（am force-stop，含前台；仅 Android，"
             "自家包拒绝。只杀后台走屏幕腿 "
             "screen_app_kill_background，两者语义不同）。",
             {"package": {"type": "string"}, **confirm}, ["package"]),
        tool("app_uninstall", "卸载本设备上的 App（仅 Android，自家包拒绝）。",
             {"package": {"type": "string"}, **confirm}, ["package"]),
        tool("wifi_status", "读本设备 WiFi 开关状态（仅 Android）。"),
        tool("wifi_toggle", "开/关本设备 WiFi（仅 Android，切换后回读核对）。",
             {"enabled": {"type": "boolean"}, **confirm}, ["enabled"]),
        tool("bluetooth_status", "读本设备蓝牙开关状态（仅 Android）。"),
        tool("bluetooth_toggle", "开/关本设备蓝牙（仅 Android，切换后回读核对）。",
             {"enabled": {"type": "boolean"}, **confirm}, ["enabled"]),
        tool("events_list", "读设备事件队列（默认只看未 ack）。",
             {"pending_only": {"type": "boolean"}}),
        tool("events_ack", "确认已处理事件（ids 列表）。",
             {"ids": {"type": "array", "items": {"type": "string"}}}, ["ids"]),
        tool("events_test", "往事件队列发一条测试事件。",
             {"message": {"type": "string"}}),
        tool("agent_heartbeat", "上报 Agent 心跳（超时未报生成 heartbeat_missed 事件）。",
             {"agent_id": {"type": "string"}, "status": {"type": "string"}},
             ["agent_id"]),
    ]


def _mcp_text(text: str, is_error: bool = False) -> dict:
    return {"content": [{"type": "text", "text": text}], "isError": is_error}


def _mcp_error_text(message: str, code: str) -> dict:
    return _mcp_text(f"{message}（{code}）", is_error=True)


def _servable_folders(hand: "HandServer") -> list[str]:
    """Hand 能服务的文件夹全集：auth.json 全部 + 注册表声明的全部。"""
    folders: list[str] = []
    auth = hand.state.load_json("auth.json", {})
    if isinstance(auth, dict):
        for items in auth.values():
            if isinstance(items, list):
                folders.extend(items)
            elif isinstance(items, dict):
                vals = items.get("folders", [])
                if isinstance(vals, list):
                    folders.extend(vals)
    for agent_id in resolve_adapters(hand.state.dir, hand.device_id):
        folders.extend(hand.authorized_folders(agent_id))
    seen: set[str] = set()
    out: list[str] = []
    for folder in folders:
        canon = canonical_folder(folder)
        if canon not in seen:
            seen.add(canon)
            out.append(canon)
    return out


def _mcp_call_tool(hand: "HandServer", name: str, args: dict) -> dict:
    if name in DEVICE_CONTROL_ACTIONS:
        try:
            result = device_control_call(
                hand, name, args,
                confirmed=args.get("confirm") is True, via="mcp")
        except DeviceControlError as e:
            return _mcp_error_text(e.message, e.code)
        if name == "screen_capture":
            return {"content": [{"type": "image", "data": result["image_b64"],
                                 "mimeType": "image/png"}],
                    "isError": False}
        return _mcp_text(json.dumps(result, ensure_ascii=False))
    if name == "list":
        folder = str(args.get("folder", ""))
        if canonical_folder(folder) not in _servable_folders(hand):
            return _mcp_error_text("该文件夹不在授权列表里", "wrong_folder")
        target = hand._resolve_path(folder, str(args.get("path", "")))
        if target is None or not os.path.isdir(target):
            return _mcp_error_text("不允许的路径：该路径不在授权文件夹内。",
                                   "path_not_allowed")
        try:
            entries = sorted(os.listdir(target))
        except OSError as e:
            return _mcp_error_text(f"无法列出文件夹：{e.strerror or e}",
                                   "path_not_allowed")
        out = [{"name": n, "is_dir": os.path.isdir(os.path.join(target, n))}
               for n in entries]
        return _mcp_text(json.dumps(out, ensure_ascii=False))
    if name == "read":
        folder = str(args.get("folder", ""))
        if canonical_folder(folder) not in _servable_folders(hand):
            return _mcp_error_text("该文件夹不在授权列表里", "wrong_folder")
        target = hand._resolve_path(folder, str(args.get("path", "")))
        if target is None or not os.path.isfile(target):
            return _mcp_error_text("不允许的路径：该路径不在授权文件夹内。",
                                   "path_not_allowed")
        try:
            if os.path.getsize(target) > MAX_TEXT_BYTES:
                return _mcp_error_text("文件太大，请分段读取。", "path_not_allowed")
            with open(target, "r", encoding="utf-8", errors="strict") as f:
                return _mcp_text(f.read())
        except (OSError, UnicodeDecodeError) as e:
            return _mcp_error_text(f"无法读取文件：{e}", "path_not_allowed")
    if name == "write":
        folder = str(args.get("folder", ""))
        if canonical_folder(folder) not in _servable_folders(hand):
            return _mcp_error_text("该文件夹不在授权列表里", "wrong_folder")
        rel, content = str(args.get("path", "")), str(args.get("content", ""))
        if not rel:
            return _mcp_error_text("写入需要指定 path。", "path_not_allowed")
        if len(content.encode("utf-8")) > MAX_TEXT_BYTES:
            return _mcp_error_text("内容太大。", "path_not_allowed")
        target = hand._resolve_path(folder, rel)
        if target is None:
            return _mcp_error_text("不允许的路径：该路径不在授权文件夹内。",
                                   "path_not_allowed")
        try:
            os.makedirs(os.path.dirname(target), exist_ok=True)
            with open(target, "w", encoding="utf-8") as f:
                f.write(content)
        except OSError as e:
            return _mcp_error_text(f"无法写入文件：{e}", "path_not_allowed")
        return _mcp_text(f"已写入 {rel}")
    if name == "run":
        agent_id = str(args.get("agent_id", ""))
        folder = str(args.get("folder", ""))
        prompt = str(args.get("prompt", ""))
        if not agent_id or not prompt:
            return _mcp_error_text("run 需要 agent_id 与 prompt。", "invalid")
        cfg = hand.agent_config(agent_id)
        if cfg is None:
            return _mcp_error_text(f"该设备上没有这个 Agent（{agent_id}）。",
                                   "agent_not_found")
        reg = resolve_adapters(hand.state.dir, hand.device_id).get(agent_id, {})
        if reg.get("execution", "cli") == "internal":
            # App 自身：先报“App 内执行”，不要让文件夹门禁抢先报 wrong_folder
            #（internal 行本来就没有设备文件夹）。
            return _mcp_error_text(
                "该 Agent 在 App 内执行（BrainEngine + TaskScheduler + "
                "ChatTaskDispatcher），不经过设备 Hand；请在 App 内直接指派。",
                "agent_not_found")
        if canonical_folder(folder) not in [
                canonical_folder(f) for f in hand.authorized_folders(agent_id)]:
            return _mcp_error_text("连接凭证不允许访问该项目文件夹。",
                                   "wrong_folder")
        command = cfg.get("command", [])
        if not command or not os.path.exists(command[0]):
            return _mcp_error_text(f"Agent 入口不存在（{agent_id}）。",
                                   "agent_not_found")
        task_id = f"mcp-{uuid.uuid4().hex[:12]}"
        timeout_s = args.get("timeout", "") or DEFAULT_TIMEOUT_SECONDS
        try:
            timeout_s = float(timeout_s)
        except (TypeError, ValueError):
            timeout_s = DEFAULT_TIMEOUT_SECONDS
        timeout_s = max(1.0, min(timeout_s, 3600.0))
        log_path = adapter_log_path(reg, hand.device_id, task_id) if reg else None
        try:
            entry = dict(reg)
            entry["command"] = command
            returncode, output, timed_out = run_agent_entry(
                entry, prompt, task_id, folder,
                env_extra=cfg.get("env", {}) or {}, timeout_s=timeout_s,
                log_path=log_path)
        except InternalAgentExecution as e:
            return _mcp_error_text(str(e), "agent_not_found")
        except OSError as e:
            return _mcp_error_text(f"无法启动 Agent：{e}", "agent_not_found")
        if timed_out:
            return _mcp_error_text(f"Agent 执行超时（{int(timeout_s)} 秒）：已终止。",
                                   "agent_timeout")
        if returncode != 0:
            return _mcp_error_text(
                f"Agent 执行失败（退出码 {returncode}）：\n" + output[-2000:],
                "execution_failed")
        return _mcp_text(output[-MAX_OUTPUT_CHARS:])
    return _mcp_error_text(f"未知工具：{name}", "invalid")


def mcp_serve(hand: "HandServer") -> int:
    """stdio MCP 服务：stdin 读一行一条 JSON-RPC，stdout 回一行一条。
    方法：initialize / ping / tools/list / tools/call；notifications/* 无回复；
    未知方法 -32601；解析失败 -32700；非法请求 -32600。"""
    for line in sys.stdin:
        line = line.strip()
        if not line:
            continue
        try:
            req = json.loads(line)
        except Exception:
            sys.stdout.write(json.dumps(
                {"jsonrpc": "2.0", "id": None,
                 "error": {"code": -32700, "message": "Parse error"}},
                ensure_ascii=False) + "\n")
            sys.stdout.flush()
            continue
        if not isinstance(req, dict) or "method" not in req:
            sys.stdout.write(json.dumps(
                {"jsonrpc": "2.0", "id": req.get("id") if isinstance(req, dict) else None,
                 "error": {"code": -32600, "message": "Invalid Request"}},
                ensure_ascii=False) + "\n")
            sys.stdout.flush()
            continue
        req_id = req.get("id")
        method = req.get("method", "")
        if method.startswith("notifications/"):
            continue
        if method == "initialize":
            result = {"protocolVersion": MCP_PROTOCOL_VERSION,
                      "capabilities": {"tools": {"listChanged": False}},
                      "serverInfo": {"name": MCP_SERVER_NAME,
                                     "version": MCP_SERVER_VERSION}}
        elif method == "ping":
            result = {}
        elif method == "tools/list":
            result = {"tools": mcp_tool_defs()}
        elif method == "tools/call":
            params = req.get("params", {}) or {}
            result = _mcp_call_tool(hand, str(params.get("name", "")),
                                    params.get("arguments", {}) or {})
        else:
            sys.stdout.write(json.dumps(
                {"jsonrpc": "2.0", "id": req_id,
                 "error": {"code": -32601, "message": f"Method not found: {method}"}},
                ensure_ascii=False) + "\n")
            sys.stdout.flush()
            continue
        sys.stdout.write(json.dumps({"jsonrpc": "2.0", "id": req_id,
                                     "result": result}, ensure_ascii=False) + "\n")
        sys.stdout.flush()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
