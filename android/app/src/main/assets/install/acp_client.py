#!/usr/bin/env python3
"""Agent Client Protocol (ACP) client & official ACP Registry consumer for Hand.

Follows the open Agent Client Protocol specification (Zed / JetBrains,
JSON-RPC 2.0 over newline-delimited stdio) and consumes official ACP Registry
entries (https://cdn.agentclientprotocol.com/registry/v1/latest/registry.json)
directly without inventing custom protocol or registry fields.
"""

from __future__ import annotations

import glob
import json
import os
import platform
import select
import shutil
import signal
import threading
import uuid
import subprocess
import time
from typing import Callable

ACP_PROTOCOL_VERSION = 1
ACP_REGISTRY_URL = "https://cdn.agentclientprotocol.com/registry/v1/latest/registry.json"
DEFAULT_ACP_CLIENT_INFO = {
    "name": "wherevercode-hand",
    "version": "1.0.0",
}

# Built-in seed using the exact official ACP Registry schema (version 1.0.0).
# No custom fields are added; any official registry.json file can be loaded
# directly in place of or merged on top of this seed.
DEFAULT_ACP_REGISTRY: dict = {
    "version": "1.0.0",
    "agents": [
        {
            "id": "antigravity-acp",
            "name": "Google Antigravity",
            "version": "1.5.2",
            "description": "Google's AI coding agent",
            "website": "https://antigravity.google/docs/ide/extensions",
            "authors": ["Google LLC"],
            "license": "proprietary",
            "distribution": {
                "binary": {
                    "linux-aarch64": {"cmd": "agy", "args": ["acp", "--stdio"]},
                    "linux-x86_64": {"cmd": "agy", "args": ["acp", "--stdio"]},
                    "darwin-aarch64": {"cmd": "agy", "args": ["acp", "--stdio"]},
                    "darwin-x86_64": {"cmd": "agy", "args": ["acp", "--stdio"]},
                    "windows-x86_64": {"cmd": "agy.exe", "args": ["acp", "--stdio"]},
                }
            },
        },
        {
            "id": "claude-acp",
            "name": "Claude Agent",
            "version": "0.115.1",
            "description": "ACP wrapper for Anthropic's Claude",
            "repository": "https://github.com/agentclientprotocol/claude-agent-acp",
            "authors": ["Anthropic", "Zed Industries", "JetBrains"],
            "license": "proprietary",
            "distribution": {
                "binary": {
                    "linux-aarch64": {"cmd": "./claude-agent-acp"},
                    "linux-x86_64": {"cmd": "./claude-agent-acp"},
                    "darwin-aarch64": {"cmd": "./claude-agent-acp"},
                    "darwin-x86_64": {"cmd": "./claude-agent-acp"},
                    "windows-x86_64": {"cmd": "./claude-agent-acp.exe"},
                },
                "npx": {
                    "package": "@agentclientprotocol/claude-agent-acp@0.115.1",
                },
            },
        },
        {
            "id": "codex-acp",
            "name": "Codex",
            "version": "2.13.0",
            "description": "ACP adapter for OpenAI's coding assistant",
            "repository": "https://github.com/agentclientprotocol/codex-acp",
            "authors": ["OpenAI", "JetBrains s.r.o", "Zed Industries"],
            "license": "Apache-2.0",
            "distribution": {
                "binary": {
                    "linux-aarch64": {"cmd": "./codex-acp"},
                    "linux-x86_64": {"cmd": "./codex-acp"},
                    "darwin-aarch64": {"cmd": "./codex-acp"},
                    "darwin-x86_64": {"cmd": "./codex-acp"},
                },
                "npx": {
                    "package": "@agentclientprotocol/codex-acp@2.13.0",
                },
            },
        },
        {
            "id": "gemini",
            "name": "Gemini CLI",
            "version": "0.72.1",
            "description": "Google's official CLI for Gemini",
            "repository": "https://github.com/google-gemini/gemini-cli",
            "website": "https://geminicli.com",
            "authors": ["Google"],
            "license": "Apache-2.0",
            "distribution": {
                "binary": {
                    "linux-aarch64": {"cmd": "gemini", "args": ["--experimental-acp"]},
                    "linux-x86_64": {"cmd": "gemini", "args": ["--experimental-acp"]},
                    "darwin-aarch64": {"cmd": "gemini", "args": ["--experimental-acp"]},
                    "darwin-x86_64": {"cmd": "gemini", "args": ["--experimental-acp"]},
                },
                "npx": {
                    "package": "@google/gemini-cli@0.72.1",
                    "args": ["--experimental-acp"],
                },
            },
        },
        {
            "id": "github-copilot-cli",
            "name": "GitHub Copilot",
            "version": "0.0.400",
            "description": "GitHub Copilot CLI agent",
            "website": "https://github.com/features/copilot",
            "authors": ["GitHub"],
            "license": "proprietary",
            "distribution": {
                "binary": {
                    "linux-aarch64": {"cmd": "copilot", "args": ["--acp"]},
                    "linux-x86_64": {"cmd": "copilot", "args": ["--acp"]},
                    "darwin-aarch64": {"cmd": "copilot", "args": ["--acp"]},
                    "darwin-x86_64": {"cmd": "copilot", "args": ["--acp"]},
                },
            },
        },
        {
            "id": "opencode",
            "name": "OpenCode",
            "version": "2.4.6",
            "description": "OpenCode AI coding agent",
            "repository": "https://github.com/anomalyco/opencode",
            "website": "https://opencode.ai",
            "authors": ["Anomaly"],
            "license": "MIT",
            "distribution": {
                "binary": {
                    "linux-aarch64": {"cmd": "./opencode", "args": ["acp"]},
                    "linux-x86_64": {"cmd": "./opencode", "args": ["acp"]},
                    "darwin-aarch64": {"cmd": "./opencode", "args": ["acp"]},
                    "darwin-x86_64": {"cmd": "./opencode", "args": ["acp"]},
                    "windows-x86_64": {"cmd": "./opencode.exe", "args": ["acp"]},
                },
            },
        },
        {
            "id": "qwen-code",
            "name": "Qwen Code",
            "version": "0.29.6",
            "description": "Alibaba's Qwen coding assistant",
            "repository": "https://github.com/QwenLM/qwen-code",
            "website": "https://qwenlm.github.io/qwen-code-docs/en/users/overview",
            "authors": ["Alibaba Qwen Team"],
            "license": "Apache-2.0",
            "distribution": {
                "binary": {
                    "linux-aarch64": {"cmd": "qwen", "args": ["--acp"]},
                    "linux-x86_64": {"cmd": "qwen", "args": ["--acp"]},
                    "darwin-aarch64": {"cmd": "qwen", "args": ["--acp"]},
                    "darwin-x86_64": {"cmd": "qwen", "args": ["--acp"]},
                },
                "npx": {
                    "package": "@qwen-code/qwen-code@0.29.6",
                    "args": ["--acp", "--experimental-skills"],
                },
            },
        },
        {
            "id": "grok-build",
            "name": "Grok Build",
            "version": "1.0.107",
            "description": "xAI's coding agent and CLI",
            "website": "https://x.ai/cli",
            "authors": ["xAI"],
            "license": "proprietary",
            "distribution": {
                "npx": {
                    "package": "@xai-official/grok@1.0.107",
                    "args": ["agent", "stdio"],
                },
            },
        },
    ],
}

# Local CLI aliases for official registry IDs when users install the CLI directly
# instead of extracting the registry's standalone archive wrapper.
_LOCAL_CLI_FALLBACKS: dict[str, tuple[str, list[str]]] = {
    "antigravity-acp": ("agy", ["acp", "--stdio"]),
    "grok-build": ("grok", ["agent", "stdio"]),
    "opencode": ("opencode", ["acp"]),
    "gemini": ("gemini", ["--experimental-acp"]),
    "qwen-code": ("qwen", ["--acp"]),
}


def current_acp_platform_keys() -> list[str]:
    """Return ACP Registry platform keys ordered by preference for this host."""
    sys_name = platform.system().lower()
    if sys_name.startswith("darwin"):
        os_key = "darwin"
    elif sys_name.startswith("win"):
        os_key = "windows"
    else:
        os_key = "linux"

    machine = platform.machine().lower()
    if machine in ("arm64", "aarch64"):
        arch_key = "aarch64"
    elif machine in ("x86_64", "amd64"):
        arch_key = "x86_64"
    else:
        arch_key = machine or "x86_64"

    keys = [f"{os_key}-{arch_key}"]
    if os_key == "linux":
        keys.append(f"{os_key}-{arch_key}-musl")
    return keys


def _is_executable_file(path: str) -> bool:
    return bool(path) and os.path.isfile(path) and os.access(path, os.X_OK)


def _resolve_executable(
    cmd: str,
    *,
    search_dirs: tuple[str, ...] = (),
    env: dict[str, str] | None = None,
) -> str | None:
    if not cmd:
        return None
    env_map = os.environ if env is None else env
    expanded = os.path.expanduser(os.path.expandvars(cmd))
    if os.path.isabs(expanded) and _is_executable_file(expanded):
        return expanded

    # Registry binary entries often use "./foo"; resolve by basename in local PATH/search_dirs.
    basename = os.path.basename(expanded)
    if not basename:
        return None
    for d in search_dirs:
        if not d:
            continue
        for candidate_dir in glob.glob(os.path.expanduser(os.path.expandvars(d))) or [d]:
            candidate = os.path.join(candidate_dir, basename)
            if _is_executable_file(candidate):
                return candidate
    # Standard system dirs even when the service PATH is minimal
    # (watchdog/Termux launches): /usr/bin/opencode must be found.
    for d in ("/usr/local/bin", "/usr/bin", "/bin", "/opt/homebrew/bin"):
        candidate = os.path.join(d, basename)
        if _is_executable_file(candidate):
            return candidate
    found = shutil.which(basename, path=env_map.get("PATH"))
    if found and _is_executable_file(found):
        return found
    return None


def load_acp_registry_entries(
    registry_data: dict | list | None = None,
    *,
    registry_path: str | None = None,
    acp_config_path: str | None = None,
) -> list[dict]:
    """Load ACP agent entries from official Registry JSON and/or Zed/JetBrains acp.json.

    Official ACP Registry format:
      {"version": "1.0.0", "agents": [{"id": ..., "name": ..., "distribution": {...}}, ...]}
    Standard Zed/JetBrains local acp.json format:
      {"agent_servers": {"<name>": {"command": "...", "args": [...], "env": {...}}}}
    """
    entries_by_id: dict[str, dict] = {}

    def _ingest_registry(data: dict | list | None) -> None:
        if isinstance(data, dict):
            agents = data.get("agents", [])
        elif isinstance(data, list):
            agents = data
        else:
            agents = []
        if not isinstance(agents, list):
            return
        for item in agents:
            if not isinstance(item, dict):
                continue
            aid = str(item.get("id") or "").strip()
            if not aid:
                continue
            entries_by_id[aid] = dict(item)

    if registry_data is not None:
        _ingest_registry(registry_data)
    elif registry_path and os.path.isfile(registry_path):
        try:
            with open(registry_path, "r", encoding="utf-8") as f:
                _ingest_registry(json.load(f))
        except (OSError, json.JSONDecodeError):
            _ingest_registry(DEFAULT_ACP_REGISTRY)
    else:
        _ingest_registry(DEFAULT_ACP_REGISTRY)

    # Also support standard Zed/JetBrains local acp.json (`agent_servers`)
    if acp_config_path and os.path.isfile(acp_config_path):
        try:
            with open(acp_config_path, "r", encoding="utf-8") as f:
                cfg = json.load(f)
            servers = cfg.get("agent_servers", {}) if isinstance(cfg, dict) else {}
            if isinstance(servers, dict):
                plat_key = current_acp_platform_keys()[0]
                for server_id, srv in servers.items():
                    if not isinstance(srv, dict):
                        continue
                    cmd = str(srv.get("command") or "").strip()
                    if not cmd:
                        continue
                    args = [str(a) for a in (srv.get("args") or [])]
                    env = dict(srv.get("env") or {}) if isinstance(srv.get("env"), dict) else {}
                    entries_by_id[str(server_id)] = {
                        "id": str(server_id),
                        "name": str(server_id),
                        "version": "",
                        "description": "Local ACP agent server (acp.json)",
                        "distribution": {
                            "binary": {
                                plat_key: {
                                    "cmd": cmd,
                                    "args": args,
                                    "env": env,
                                }
                            }
                        },
                    }
        except (OSError, json.JSONDecodeError):
            pass

    return [entries_by_id[k] for k in entries_by_id]


def resolve_acp_launch_spec(
    entry: dict,
    *,
    search_dirs: tuple[str, ...] = (),
    env: dict[str, str] | None = None,
    platform_keys: list[str] | None = None,
    allow_npx: bool = False,
    allow_uvx: bool = False,
) -> tuple[list[str] | None, dict[str, str]]:
    """Resolve an official ACP Registry entry into (argv, extra_env).

    Returns (None, {}) if no locally runnable executable is found.
    """
    dist = entry.get("distribution")
    if not isinstance(dist, dict):
        return None, {}

    keys = platform_keys or current_acp_platform_keys()

    # 1. distribution.binary
    binary_map = dist.get("binary")
    if isinstance(binary_map, dict):
        selected_spec = None
        for key in keys:
            if isinstance(binary_map.get(key), dict):
                selected_spec = binary_map[key]
                break
        if selected_spec is None and len(binary_map) == 1:
            only_val = next(iter(binary_map.values()))
            if isinstance(only_val, dict):
                selected_spec = only_val
        if selected_spec is not None:
            cmd = str(selected_spec.get("cmd") or "").strip()
            args = [str(a) for a in (selected_spec.get("args") or [])]
            extra_env = (
                {str(k): str(v) for k, v in selected_spec.get("env", {}).items()}
                if isinstance(selected_spec.get("env"), dict)
                else {}
            )
            resolved = _resolve_executable(cmd, search_dirs=search_dirs, env=env)
            if resolved:
                return [resolved, *args], extra_env

    # 2. Local CLI fallback for official registry entries whose standalone archive
    # wrapper isn't extracted locally (e.g. `agy acp --stdio`, `grok agent stdio`).
    agent_id = str(entry.get("id") or "")
    fallback = _LOCAL_CLI_FALLBACKS.get(agent_id)
    if fallback is not None:
        cli_name, cli_args = fallback
        resolved = _resolve_executable(cli_name, search_dirs=search_dirs, env=env)
        if resolved:
            return [resolved, *cli_args], {}

    # 3. distribution.npx (only when explicitly allowed to avoid unintended downloads)
    npx_spec = dist.get("npx")
    if allow_npx and isinstance(npx_spec, dict) and npx_spec.get("package"):
        npx_bin = _resolve_executable("npx", search_dirs=search_dirs, env=env)
        if npx_bin:
            args = [str(a) for a in (npx_spec.get("args") or [])]
            extra_env = (
                {str(k): str(v) for k, v in npx_spec.get("env", {}).items()}
                if isinstance(npx_spec.get("env"), dict)
                else {}
            )
            return [npx_bin, "-y", str(npx_spec["package"]), *args], extra_env

    # 4. distribution.uvx
    uvx_spec = dist.get("uvx")
    if allow_uvx and isinstance(uvx_spec, dict) and uvx_spec.get("package"):
        uvx_bin = _resolve_executable("uvx", search_dirs=search_dirs, env=env)
        if uvx_bin:
            args = [str(a) for a in (uvx_spec.get("args") or [])]
            extra_env = (
                {str(k): str(v) for k, v in uvx_spec.get("env", {}).items()}
                if isinstance(uvx_spec.get("env"), dict)
                else {}
            )
            return [uvx_bin, str(uvx_spec["package"]), *args], extra_env

    return None, {}


class AcpError(RuntimeError):
    """Error raised during ACP JSON-RPC communication."""

    def __init__(self, message: str, *, code: int | None = None, data=None, stderr: str = ""):
        super().__init__(message)
        self.code = code
        self.data = data
        self.stderr = stderr


def _extract_update_text(update: object) -> str:
    """Extract displayable text from a standard ACP session/update payload."""
    if not isinstance(update, dict):
        return ""
    # Standard ACP: {"sessionUpdate": "agent_message_chunk", "content": {"type": "text", "text": "..."}}
    content = update.get("content")
    if isinstance(content, dict) and isinstance(content.get("text"), str):
        return content["text"]
    if isinstance(content, list):
        parts = [
            item.get("text", "")
            for item in content
            if isinstance(item, dict) and isinstance(item.get("text"), str)
        ]
        if parts:
            return "".join(parts)
    # Direct text update: {"type": "text", "text": "..."} or {"delta": "..."}
    if isinstance(update.get("text"), str):
        return update["text"]
    if isinstance(update.get("delta"), str):
        return update["delta"]
    return ""



ACP_UPDATE_KINDS = (
    "user_message_chunk", "agent_message_chunk", "agent_thought_chunk",
    "tool_call", "tool_call_update", "plan", "plan_update", "plan_removed",
    "available_commands_update", "current_mode_update",
    "config_option_update", "session_info_update", "usage_update",
)


def classify_acp_update(params: object) -> dict:
    """Normalize a session/update notification into a structured event.

    Only agent_message_chunk text is answer text; thought/user/tool/plan/
    commands/mode/config updates keep their own kind so callers never mix
    reasoning or replayed history into the final answer.
    """
    p = params if isinstance(params, dict) else {}
    update = p.get("update") if isinstance(p.get("update"), dict) else {}
    kind = str(update.get("sessionUpdate") or "unknown")
    event = {"kind": kind, "sessionId": str(p.get("sessionId") or ""), "update": update}
    if kind in ("agent_message_chunk", "agent_thought_chunk", "user_message_chunk"):
        event["text"] = _extract_update_text(update)
    elif kind == "plan" or kind == "plan_update":
        event["entries"] = update.get("entries") if isinstance(update.get("entries"), list) else []
    elif kind == "available_commands_update":
        event["availableCommands"] = (
            update.get("availableCommands")
            if isinstance(update.get("availableCommands"), list) else [])
    elif kind == "current_mode_update":
        event["currentModeId"] = str(update.get("currentModeId") or "")
    elif kind == "config_option_update":
        event["configOptions"] = (
            update.get("configOptions")
            if isinstance(update.get("configOptions"), list) else [])
    elif kind in ("tool_call", "tool_call_update"):
        event["toolCallId"] = str(update.get("toolCallId") or "")
        event["title"] = str(update.get("title") or "")
        event["status"] = str(update.get("status") or "")
    return event


class _AcpTerminal:
    """One client-owned terminal (terminal/create) with bounded output."""

    def __init__(self, proc, output_byte_limit):
        self.proc = proc
        self.limit = max(1024, int(output_byte_limit or 1048576))
        self.buf = bytearray()
        self.truncated = False
        self.lock = threading.Lock()
        self.thread = threading.Thread(target=self._pump, daemon=True)
        self.thread.start()

    def _pump(self):
        try:
            while True:
                chunk = os.read(self.proc.stdout.fileno(), 65536)
                if not chunk:
                    break
                with self.lock:
                    self.buf += chunk
                    if len(self.buf) > self.limit:
                        del self.buf[: len(self.buf) - self.limit]
                        self.truncated = True
        except OSError:
            pass

    def output(self):
        with self.lock:
            return bytes(self.buf).decode("utf-8", errors="replace"), self.truncated

    def exit_status(self):
        rc = self.proc.poll()
        if rc is None:
            return None
        if rc < 0:
            return {"exitCode": None, "signal": signal.Signals(-rc).name}
        return {"exitCode": rc, "signal": None}


def _open_workspace_file(root, path, write):
    """Open path under root via dir_fd walk with O_NOFOLLOW: no symlink
    component (static or swapped in) can escape the workspace."""
    if not hasattr(os, "O_NOFOLLOW"):
        raise AcpError("fs workspace boundary unsupported on this platform")
    root = os.path.realpath(root)
    real = os.path.realpath(path)
    if os.path.commonpath([root, real]) != root:
        raise AcpError("fs path outside authorized workspace")
    rel = os.path.relpath(real, root)
    parts = [] if rel == "." else rel.split(os.sep)
    # Anchor root by walking from / with O_NOFOLLOW per component.
    fd = os.open("/", os.O_RDONLY | getattr(os, "O_DIRECTORY", 0))
    try:
        for comp in root.split(os.sep):
            if not comp:
                continue
            nfd = os.open(comp, os.O_RDONLY | os.O_NOFOLLOW | getattr(os, "O_DIRECTORY", 0), dir_fd=fd)
            os.close(fd); fd = nfd
        for part in parts[:-1]:
            try:
                nfd = os.open(part, os.O_RDONLY | os.O_NOFOLLOW | getattr(os, "O_DIRECTORY", 0), dir_fd=fd)
            except FileNotFoundError:
                if not write:
                    raise
                os.mkdir(part, dir_fd=fd)
                nfd = os.open(part, os.O_RDONLY | os.O_NOFOLLOW | getattr(os, "O_DIRECTORY", 0), dir_fd=fd)
            os.close(fd); fd = nfd
        name = parts[-1] if parts else "."
        flags = (os.O_WRONLY | os.O_CREAT | os.O_TRUNC) if write else os.O_RDONLY
        ffd = os.open(name, flags | os.O_NOFOLLOW, 0o644, dir_fd=fd)
        return os.fdopen(ffd, "w" if write else "r", encoding="utf-8")
    finally:
        os.close(fd)


class AcpClient:
    """JSON-RPC 2.0 over stdio client implementing the Agent Client Protocol."""

    def __init__(
        self,
        argv: list[str],
        *,
        cwd: str | None = None,
        env: dict[str, str] | None = None,
        client_info: dict | None = None,
        start_new_session: bool = True,
    ):
        self.argv = list(argv)
        self.cwd = cwd
        self.env = env
        self.client_info = dict(client_info or DEFAULT_ACP_CLIENT_INFO)
        self.start_new_session = start_new_session
        self.proc: subprocess.Popen | None = None
        self._next_id = 1
        self._stdout_buf = b""
        self._stderr_chunks: list[str] = []
        self._terminals: dict[str, _AcpTerminal] = {}
        self.on_elicitation: Callable[[dict], dict] | None = None
        self.permission_policy: str = "auto"  # auto | deny

    def start(self) -> subprocess.Popen:
        if self.proc is not None:
            return self.proc
        self.proc = subprocess.Popen(
            self.argv,
            cwd=self.cwd,
            env=self.env,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            bufsize=0,
            start_new_session=self.start_new_session,
        )
        return self.proc

    def _send_json(self, msg: dict) -> None:
        if self.proc is None or self.proc.stdin is None:
            raise AcpError("ACP process is not running")
        payload = (json.dumps(msg, ensure_ascii=False) + "\n").encode("utf-8")
        try:
            self.proc.stdin.write(payload)
            self.proc.stdin.flush()
        except OSError as exc:
            raise AcpError(f"failed to write to ACP stdin: {exc}", stderr=self.read_stderr()) from exc

    def _drain_stderr_nonblocking(self) -> None:
        if self.proc is None or self.proc.stderr is None:
            return
        err_fd = self.proc.stderr.fileno()
        while True:
            ready, _, _ = select.select([err_fd], [], [], 0)
            if not ready:
                break
            chunk = os.read(err_fd, 65536)
            if not chunk:
                break
            self._stderr_chunks.append(chunk.decode("utf-8", errors="replace"))

    def read_stderr(self) -> str:
        self._drain_stderr_nonblocking()
        return "".join(self._stderr_chunks)

    def _read_message(
        self,
        *,
        deadline: float,
        watch_conn=None,
    ) -> dict:
        if self.proc is None or self.proc.stdout is None:
            raise AcpError("ACP process is not running")
        out_fd = self.proc.stdout.fileno()
        err_fd = self.proc.stderr.fileno() if self.proc.stderr is not None else None

        while True:
            # First process any buffered complete lines.
            while b"\n" in self._stdout_buf:
                raw_line, self._stdout_buf = self._stdout_buf.split(b"\n", 1)
                line = raw_line.decode("utf-8", errors="replace").strip()
                if not line:
                    continue
                try:
                    parsed = json.loads(line)
                except json.JSONDecodeError:
                    # Ignore stray non-JSON startup logs if an agent writes them to stdout.
                    continue
                if isinstance(parsed, dict):
                    return parsed

            remaining = deadline - time.time()
            if remaining <= 0:
                raise TimeoutError("ACP read timed out")

            fds = [out_fd]
            if err_fd is not None:
                fds.append(err_fd)
            if watch_conn is not None:
                fds.append(watch_conn)

            ready, _, _ = select.select(fds, [], [], min(0.2, remaining))
            if watch_conn is not None and watch_conn in ready:
                raise ConnectionError("client connection closed")
            if err_fd is not None and err_fd in ready:
                chunk = os.read(err_fd, 65536)
                if chunk:
                    self._stderr_chunks.append(chunk.decode("utf-8", errors="replace"))
            if out_fd in ready:
                chunk = os.read(out_fd, 65536)
                if not chunk:
                    # EOF on stdout
                    if self._stdout_buf.strip():
                        tail = self._stdout_buf.decode("utf-8", errors="replace").strip()
                        self._stdout_buf = b""
                        try:
                            parsed = json.loads(tail)
                            if isinstance(parsed, dict):
                                return parsed
                        except json.JSONDecodeError:
                            pass
                    rc = self.proc.poll()
                    raise AcpError(
                        f"ACP agent closed stdout unexpectedly (rc={rc})",
                        stderr=self.read_stderr(),
                    )
                self._stdout_buf += chunk

    def request(
        self,
        method: str,
        params: dict | None = None,
        *,
        timeout: float = 15.0,
        on_update: Callable[[str, dict], None] | None = None,
        on_permission: Callable[[dict], dict] | None = None,
        watch_conn=None,
    ) -> dict:
        req_id = self._next_id
        self._next_id += 1
        self._send_json({
            "jsonrpc": "2.0",
            "id": req_id,
            "method": method,
            "params": params if params is not None else {},
        })
        deadline = time.time() + max(0.5, float(timeout))
        while True:
            msg = self._read_message(deadline=deadline, watch_conn=watch_conn)
            # Response to our request
            if msg.get("id") == req_id and ("result" in msg or "error" in msg):
                if "error" in msg and msg["error"] is not None:
                    err = msg["error"]
                    if isinstance(err, dict):
                        raise AcpError(
                            str(err.get("message") or "ACP JSON-RPC error"),
                            code=err.get("code"),
                            data=err.get("data"),
                            stderr=self.read_stderr(),
                        )
                    raise AcpError(str(err), stderr=self.read_stderr())
                res = msg.get("result")
                return res if isinstance(res, dict) else {"value": res}

            # Notification from agent (e.g. session/update)
            msg_method = msg.get("method")
            if msg_method == "session/update":
                p = msg.get("params") if isinstance(msg.get("params"), dict) else {}
                event = classify_acp_update(p)
                text = event.get("text", "") if event["kind"] == "agent_message_chunk" else ""
                if on_update is not None:
                    on_update(text, {**p, "_acp_event": event})
                continue

            # Bidirectional server->client request (e.g. session/request_permission)
            if msg_method == "session/request_permission" and "id" in msg:
                p = msg.get("params") if isinstance(msg.get("params"), dict) else {}
                if on_permission is not None:
                    perm_result = on_permission(p)
                elif self.permission_policy == "deny":
                    perm_result = {"outcome": {"outcome": "cancelled"}}
                else:
                    # Pick first allow option if provided, otherwise return cancelled.
                    options = p.get("options") if isinstance(p.get("options"), list) else []
                    chosen = None
                    for opt in options:
                        if isinstance(opt, dict) and str(opt.get("kind", "")).startswith("allow"):
                            chosen = opt.get("optionId")
                            break
                    if chosen:
                        perm_result = {"outcome": {"outcome": "selected", "optionId": chosen}}
                    else:
                        perm_result = {"outcome": {"outcome": "cancelled"}}
                self._send_json({
                    "jsonrpc": "2.0",
                    "id": msg["id"],
                    "result": perm_result,
                })
                continue

            if msg_method in ("fs/read_text_file", "fs/write_text_file") and "id" in msg:
                p = msg.get("params") if isinstance(msg.get("params"), dict) else {}
                try:
                    path = str(p.get("path") or "")
                    if not os.path.isabs(path):
                        raise AcpError("fs path must be absolute")
                    root = self.cwd or os.getcwd()
                    if msg_method == "fs/read_text_file":
                        with _open_workspace_file(root, path, False) as fh:
                            lines = fh.read().splitlines(keepends=True)
                        start = max(1, int(p.get("line") or 1))
                        limit = p.get("limit")
                        sel = lines[start - 1:(start - 1 + int(limit)) if limit else None]
                        result = {"content": "".join(sel)}
                    else:
                        with _open_workspace_file(root, path, True) as fh:
                            fh.write(str(p.get("content") or ""))
                        result = {}
                    self._send_json({"jsonrpc": "2.0", "id": msg["id"], "result": result})
                except Exception as exc:
                    self._send_json({"jsonrpc": "2.0", "id": msg["id"],
                                     "error": {"code": -32603, "message": str(exc)}})
                continue


            if msg_method and msg_method.startswith("terminal/") and "id" in msg:
                p = msg.get("params") if isinstance(msg.get("params"), dict) else {}
                try:
                    result = self._handle_terminal(msg_method, p)
                    self._send_json({"jsonrpc": "2.0", "id": msg["id"], "result": result})
                except Exception as exc:
                    self._send_json({"jsonrpc": "2.0", "id": msg["id"],
                                     "error": {"code": -32603, "message": str(exc)}})
                continue

            if msg_method == "elicitation/create" and "id" in msg:
                p = msg.get("params") if isinstance(msg.get("params"), dict) else {}
                try:
                    result = (self.on_elicitation(p) if self.on_elicitation is not None
                              else {"action": "cancel"})
                except Exception:
                    result = {"action": "cancel"}
                self._send_json({"jsonrpc": "2.0", "id": msg["id"], "result": result})
                continue

            if msg_method == "elicitation/complete":
                continue

            # Any other unknown server->client request gets a standard Method Not Found error
            if msg_method and "id" in msg:
                self._send_json({
                    "jsonrpc": "2.0",
                    "id": msg["id"],
                    "error": {"code": -32601, "message": f"Method not supported by client: {msg_method}"},
                })

    def initialize(
        self,
        *,
        protocol_version: int = ACP_PROTOCOL_VERSION,
        client_capabilities: dict | None = None,
        timeout: float = 10.0,
    ) -> dict:
        self.start()
        return self.request(
            "initialize",
            {
                "protocolVersion": protocol_version,
                "clientCapabilities": client_capabilities if client_capabilities is not None else {"fs": {"readTextFile": True, "writeTextFile": True}, "terminal": True, "elicitation": {"form": {}}},
                "clientInfo": self.client_info,
            },
            timeout=timeout,
        )

    def session_new(
        self,
        *,
        cwd: str,
        mcp_servers: list[dict] | None = None,
        additional_directories: list[str] | None = None,
        timeout: float = 15.0,
        watch_conn=None,
    ) -> dict:
        params = {"cwd": cwd, "mcpServers": list(mcp_servers or [])}
        if additional_directories:
            params["additionalDirectories"] = list(additional_directories)
        return self.request("session/new", params, timeout=timeout,
                            watch_conn=watch_conn)

    def session_prompt(
        self,
        session_id: str,
        prompt_text: str,
        *,
        prompt_blocks: list[dict] | None = None,
        timeout: float = 600.0,
        on_update: Callable[[str, dict], None] | None = None,
        on_permission: Callable[[dict], dict] | None = None,
        watch_conn=None,
    ) -> dict:
        collected: list[str] = []
        events: list[dict] = []

        def _handle_update(text: str, raw_params: dict) -> None:
            if text:
                collected.append(text)
            event = raw_params.get("_acp_event") if isinstance(raw_params, dict) else None
            if isinstance(event, dict):
                events.append(event)
            if on_update is not None:
                on_update(text, raw_params)

        res = self.request(
            "session/prompt",
            {
                "sessionId": session_id,
                "prompt": list(prompt_blocks) if prompt_blocks else [{"type": "text", "text": prompt_text}],
            },
            timeout=timeout,
            on_update=_handle_update,
            on_permission=on_permission,
            watch_conn=watch_conn,
        )
        output = "".join(collected)
        if not output and isinstance(res.get("output"), str):
            output = res["output"]
        return {
            "result": res,
            "output": output,
            "events": events,
            "stopReason": res.get("stopReason") or res.get("status") or "end_turn",
            "usage": res.get("usage") if isinstance(res.get("usage"), dict) else None,
        }

    def authenticate(self, method_id: str, *, timeout: float = 30.0) -> dict:
        return self.request("authenticate", {"methodId": method_id}, timeout=timeout)

    def session_load(self, session_id: str, *, cwd: str,
                     mcp_servers: list[dict] | None = None, timeout: float = 30.0,
                     on_update=None, watch_conn=None) -> dict:
        return self.request("session/load",
                            {"sessionId": session_id, "cwd": cwd,
                             "mcpServers": list(mcp_servers or [])},
                            timeout=timeout, on_update=on_update, watch_conn=watch_conn)

    def session_cancel(self, session_id: str) -> None:
        self._send_json({"jsonrpc": "2.0", "method": "session/cancel",
                         "params": {"sessionId": session_id}})

    def session_set_mode(self, session_id: str, mode_id: str, *, timeout: float = 15.0) -> dict:
        return self.request("session/set_mode",
                            {"sessionId": session_id, "modeId": mode_id}, timeout=timeout)

    def session_set_model(self, session_id: str, model_id: str, *, timeout: float = 15.0) -> dict:
        return self.request("session/set_model",
                            {"sessionId": session_id, "modelId": model_id}, timeout=timeout)


    def _handle_terminal(self, method: str, p: dict) -> dict:
        if method == "terminal/create":
            command = str(p.get("command") or "")
            if not command:
                raise AcpError("terminal/create requires command")
            args = [str(a) for a in p.get("args") or []]
            cwd = str(p.get("cwd") or self.cwd or os.getcwd())
            root = os.path.realpath(self.cwd or os.getcwd())
            if os.path.commonpath([root, os.path.realpath(cwd)]) != root:
                raise AcpError("terminal cwd outside authorized workspace")
            env = dict(self.env or os.environ)
            for item in p.get("env") or []:
                if isinstance(item, dict) and item.get("name"):
                    env[str(item["name"])] = str(item.get("value") or "")
            proc = subprocess.Popen(
                [command, *args], cwd=cwd, env=env,
                stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT, start_new_session=True)
            terminal_id = uuid.uuid4().hex
            self._terminals[terminal_id] = _AcpTerminal(proc, p.get("outputByteLimit"))
            return {"terminalId": terminal_id}
        term = self._terminals.get(str(p.get("terminalId") or ""))
        if term is None:
            raise AcpError("unknown terminalId")
        if method == "terminal/output":
            text, truncated = term.output()
            return {"output": text, "truncated": truncated,
                    "exitStatus": term.exit_status()}
        if method == "terminal/wait_for_exit":
            term.proc.wait()
            term.thread.join(timeout=2.0)
            return term.exit_status() or {"exitCode": None, "signal": None}
        if method == "terminal/kill":
            if term.proc.poll() is None:
                try:
                    os.killpg(term.proc.pid, signal.SIGTERM)
                except (OSError, ProcessLookupError):
                    pass
            return {}
        if method == "terminal/release":
            if term.proc.poll() is None:
                try:
                    os.killpg(term.proc.pid, signal.SIGTERM)
                except (OSError, ProcessLookupError):
                    pass
            self._terminals.pop(str(p.get("terminalId") or ""), None)
            return {}
        raise AcpError(f"unsupported terminal method: {method}")

    def logout(self, *, timeout: float = 15.0) -> dict:
        return self.request("logout", {}, timeout=timeout)

    def session_list(self, *, cwd: str | None = None, cursor: str | None = None,
                     timeout: float = 15.0) -> dict:
        params: dict = {}
        if cwd:
            params["cwd"] = cwd
        if cursor:
            params["cursor"] = cursor
        return self.request("session/list", params, timeout=timeout)

    def session_resume(self, session_id: str, *, cwd: str,
                       mcp_servers: list[dict] | None = None,
                       additional_directories: list[str] | None = None,
                       timeout: float = 30.0, on_update=None, watch_conn=None) -> dict:
        params = {"sessionId": session_id, "cwd": cwd,
                  "mcpServers": list(mcp_servers or [])}
        if additional_directories:
            params["additionalDirectories"] = list(additional_directories)
        return self.request("session/resume", params, timeout=timeout,
                            on_update=on_update, watch_conn=watch_conn)

    def session_fork(self, session_id: str, *, cwd: str,
                     mcp_servers: list[dict] | None = None,
                     additional_directories: list[str] | None = None,
                     timeout: float = 30.0, on_update=None, watch_conn=None) -> dict:
        params = {"sessionId": session_id, "cwd": cwd,
                  "mcpServers": list(mcp_servers or [])}
        if additional_directories:
            params["additionalDirectories"] = list(additional_directories)
        return self.request("session/fork", params, timeout=timeout,
                            on_update=on_update, watch_conn=watch_conn)

    def session_close(self, session_id: str, *, timeout: float = 15.0) -> dict:
        return self.request("session/close", {"sessionId": session_id}, timeout=timeout)

    def session_delete(self, session_id: str, *, timeout: float = 15.0) -> dict:
        return self.request("session/delete", {"sessionId": session_id}, timeout=timeout)

    def session_set_config_option(self, session_id: str, config_id: str, value,
                                  *, timeout: float = 15.0) -> dict:
        return self.request("session/set_config_option",
                            {"sessionId": session_id, "configId": config_id,
                             "value": value}, timeout=timeout)

    def cancel_request(self, request_id) -> None:
        self._send_json({"jsonrpc": "2.0", "method": "$/cancel_request",
                         "params": {"requestId": request_id}})

    def close(self) -> int | None:
        for terminal_id in list(self._terminals):
            try:
                self._handle_terminal('terminal/release', {'terminalId': terminal_id})
            except Exception:
                pass
        proc = self.proc
        if proc is None:
            return None
        try:
            if proc.stdin is not None and not proc.stdin.closed:
                proc.stdin.close()
        except OSError:
            pass
        if proc.poll() is None:
            try:
                if self.start_new_session:
                    os.killpg(proc.pid, signal.SIGTERM)
                else:
                    proc.terminate()
            except (OSError, ProcessLookupError):
                pass
            try:
                proc.wait(timeout=2.0)
            except subprocess.TimeoutExpired:
                try:
                    if self.start_new_session:
                        os.killpg(proc.pid, signal.SIGKILL)
                    else:
                        proc.kill()
                except (OSError, ProcessLookupError):
                    pass
                try:
                    proc.wait(timeout=2.0)
                except subprocess.TimeoutExpired:
                    pass
        for stream in (proc.stdout, proc.stderr):
            try:
                if stream is not None and not stream.closed:
                    stream.close()
            except OSError:
                pass
        rc = proc.returncode
        self.proc = None
        return rc


def probe_acp_initialize(
    argv: list[str],
    *,
    cwd: str | None = None,
    env: dict[str, str] | None = None,
    timeout: float = 8.0,
) -> dict:
    """Spawn an ACP agent, run `initialize` handshake, and cleanly terminate it."""
    client = AcpClient(argv, cwd=cwd, env=env)
    try:
        result = client.initialize(timeout=timeout)
        return {
            "protocolVersion": result.get("protocolVersion"),
            "agentInfo": result.get("agentInfo") if isinstance(result.get("agentInfo"), dict) else {},
            "agentCapabilities": (
                result.get("agentCapabilities")
                if isinstance(result.get("agentCapabilities"), dict)
                else {}
            ),
            "authMethods": result.get("authMethods") if isinstance(result.get("authMethods"), list) else [],
            "raw": result,
        }
    finally:
        client.close()
