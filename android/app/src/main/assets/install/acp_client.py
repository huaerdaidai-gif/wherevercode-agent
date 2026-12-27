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

# Built-in seed snapshot of the official ACP Registry
# (https://cdn.agentclientprotocol.com/registry/v1/latest/registry.json),
# read 2026-12-15: 46 registry entries. Two legacy/compatibility entries are
# deliberately omitted because they resolve to the same local binary as their
# successor and would surface as duplicate Agent cards: "opencode-v2"
# (registry says select "opencode" for new installations) and "kimi"
# (Kimi CLI Legacy, archived; registry says use Kimi Code). The remaining 44
# registry entries are seeded below, plus 5 ACP-native CLIs that Orca/Paseo
# preconfigure but that have no registry entry yet, each with a publicly
# documented ACP command: TRAE CLI (traecli acp serve), Hermes (hermes acp),
# OpenClaw (openclaw acp), DeepSeek Harness (dsh --profile acp) and fx
# (fx acp). No other Orca/Paseo name is seeded: without a documented ACP
# command it would be a guess, and non-ACP CLIs belong to the adapter layer.
#
# Seed rows keep the official registry schema (id/name/version/distribution
# with binary|npx|uvx); archive URLs and checksums are omitted because Hand
# only launches locally installed CLIs, it never downloads registry archives.
# Binary "cmd" values are the registry command basenames, which is what the
# resolver matches against PATH and the common install dirs.
#
# Verification honesty: a seed row is a candidate, not a claim that the agent
# works. Only "opencode" has been verified end to end on a real device
# (discovered, paired and replied through Hand). Every other row stays
# "candidate" until its ACP initialize handshake actually succeeds on the
# host, which is exactly the gate probe_acp_agent already enforces before
# reporting an agent available.
ACP_REGISTRY_SNAPSHOT_DATE = "2026-12-15"
ACP_VERIFIED_IDS = frozenset({"opencode"})


def acp_verification_level(agent_id: str) -> str:
    """Return "verified" only for seed agents proven on a real device."""
    return "verified" if agent_id in ACP_VERIFIED_IDS else "candidate"


# (id, name, version, distribution) where distribution is one of:
#   ("binary", cmd, args[, env])          registry binary distribution
#   ("binary-map", {platform: cmd}, args) cmd basename differs per platform
#   ("npx", package, args[, env])         registry npx distribution
#   ("uvx", package, args[, env])         registry uvx distribution
# A row may carry a second distribution tuple (binary + npx in the registry).
_ACP_SEED_ROWS: tuple = (
    ("amp-acp", "Amp", "0.13.0", ("binary", "amp-acp", ())),
    ("antigravity-acp", "Google Antigravity", "1.5.29",
     ("binary", "antigravity", ("acp", "--process-per-session"))),
    ("auggie", "Auggie CLI", "0.37.0",
     ("npx", "@augmentcode/auggie@0.37.0", ("--acp",),
      {"AUGMENT_DISABLE_AUTO_UPDATE": "1"})),
    ("autohand", "Autohand Code", "0.9.14", ("binary", "autohand", ("--acp",))),
    ("bob", "Bob", "2.1.0", ("npx", "@ibm/bob@2.1.0", ("acp",))),
    ("claude-acp", "Claude Agent", "0.117.1",
     ("binary", "claude-agent-acp", ()),
     ("npx", "@agentclientprotocol/claude-agent-acp@0.117.1", ())),
    ("cline", "Cline", "3.0.76", ("npx", "cline@3.0.76", ("--acp",))),
    ("codebuddy-code", "Codebuddy Code", "2.191.1",
     ("npx", "@tencent-ai/codebuddy-code@2.191.1", ("--acp",))),
    ("codex-acp", "Codex", "2.15.0",
     ("npx", "@agentclientprotocol/codex-acp@2.15.0", ())),
    ("cortex-code", "Cortex Code", "1.0.73", ("binary", "cortex", ("acp", "serve"))),
    ("corust-agent", "Corust Agent", "0.6.0", ("binary", "corust-agent-acp", ())),
    ("crow-cli", "crow-cli", "0.1.52", ("binary", "crow-cli", ("acp",))),
    ("cursor", "Cursor", "2026.12.10", ("binary", "cursor-agent", ("acp",))),
    ("deepagents", "DeepAgents", "0.1.7", ("npx", "deepagents-acp@0.1.7", ())),
    ("devin", "Devin", "3000.17.16", ("binary", "devin", ("acp",))),
    ("dimcode", "DimCode", "0.5.38", ("npx", "dimcode@0.5.38", ("acp",))),
    ("dirac", "Dirac", "0.6.7", ("npx", "dirac-cli@0.6.7", ("--acp",))),
    ("factory-droid", "Factory Droid", "1.33.0",
     ("npx", "droid@1.33.0", ("exec", "--output-format", "acp-daemon"),
      {"DROID_DISABLE_AUTO_UPDATE": "true",
       "FACTORY_DROID_AUTO_UPDATE_ENABLED": "false"})),
    ("fast-agent", "fast-agent", "0.10.66",
     ("uvx", "fast-agent-acp==0.10.66", ("-x",),
      {"FAST_AGENT_MODEL": "codexplan"})),
    ("gemini", "Gemini CLI", "0.73.0",
     ("npx", "@google/gemini-cli@0.73.0", ("--acp",))),
    ("github-copilot-cli", "GitHub Copilot", "1.0.125",
     ("npx", "@github/copilot@1.0.125", ("--acp",))),
    ("gitlab-duo", "GitLab Duo", "10.10.0",
     ("binary-map",
      {"darwin-aarch64": "duo-darwin-arm64",
       "darwin-x86_64": "duo-darwin-x64-baseline",
       "linux-aarch64": "duo-linux-arm64",
       "linux-x86_64": "duo-linux-x64",
       "windows-aarch64": "duo-windows-arm64.exe",
       "windows-x86_64": "duo-windows-x64-baseline.exe"},
      ("acp",))),
    ("glm-acp-agent", "GLM Agent", "1.21.0", ("npx", "glm-acp-agent@1.21.0", ())),
    ("goose", "goose", "1.63.0", ("binary", "goose", ("acp",))),
    ("grok-build", "Grok Build", "1.0.112",
     ("npx", "@xai-official/grok@1.0.112", ("agent", "stdio"))),
    ("harn", "Harn", "0.10.204", ("binary", "harn", ("serve", "acp"))),
    ("junie", "Junie", "4289.3.0", ("binary", "junie", ("--acp=true",))),
    ("kilo", "Kilo", "7.8.32",
     ("binary", "kilo", ("acp",)),
     ("npx", "@kilocode/cli@7.8.32", ("acp",))),
    ("kimchi", "Kimchi", "1.59.0", ("binary", "kimchi", ("--mode", "acp"))),
    ("kimi-code", "Kimi Code", "2.10.0",
     ("npx", "@moonshot-ai/kimi-code@2.10.0", ("acp",))),
    ("kiro", "Kiro CLI", "3.10.2", ("binary", "kiro-cli", ("acp",))),
    ("minimax-code", "MiniMax Code", "0.8.8",
     ("npx", "@minimax-ai/code-acp@0.8.8", ("acp",))),
    ("minion-code", "Minion Code", "0.1.44", ("uvx", "minion-code@0.1.44", ("acp",))),
    ("mistral-vibe", "Mistral Vibe", "3.2.1", ("binary", "vibe-acp", ())),
    ("muse-code", "Muse Code", "1.4.28",
     ("binary", "muse", ("acp",), {"MUSE_EXPERIMENTAL_ACP": "on"})),
    ("nova", "Nova", "1.1.71", ("npx", "@compass-ai/nova@1.1.71", ("acp",))),
    ("opencode", "OpenCode", "2.5.1", ("binary", "opencode", ("acp",))),
    ("pi-acp", "pi ACP", "0.0.36", ("npx", "pi-acp@0.0.36", ())),
    ("poolside", "Poolside", "1.0.16",
     ("binary-map",
      {"darwin-aarch64": "pool-darwin-arm64",
       "darwin-x86_64": "pool-darwin-amd64",
       "linux-aarch64": "pool-linux-arm64",
       "linux-x86_64": "pool-linux-amd64",
       "windows-aarch64": "pool-windows-arm64.exe",
       "windows-x86_64": "pool-windows-amd64.exe"},
      ("acp",))),
    ("qoder", "Qoder CLI", "1.1.111", ("npx", "@qoder-ai/qodercli@1.1.111", ("--acp",))),
    ("qwen-code", "Qwen Code", "0.30.0",
     ("npx", "@qwen-code/qwen-code@0.30.0", ("--acp", "--experimental-skills"))),
    ("sigit", "siGit Code", "1.7.12",
     ("binary-map",
      {"darwin-aarch64": "sigit",
       "darwin-x86_64": "sigit",
       "linux-aarch64": "sigit-linux-arm64",
       "linux-x86_64": "sigit-linux-amd64",
       "windows-aarch64": "sigit-win-arm64.exe",
       "windows-x86_64": "sigit-win-amd64.exe"},
      ()),
     ("npx", "@smbcloud/sigit@1.7.12", ())),
    ("stakpak", "Stakpak", "0.3.88", ("binary", "stakpak", ("acp",))),
    ("vtcode", "VT Code", "0.96.14",
     ("binary", "vtcode", ("acp",),
      {"VT_ACP_ENABLED": "1", "VT_ACP_ZED_ENABLED": "1"})),
    # No registry entry yet; documented ACP command, candidate only.
    ("trae-cli", "TRAE CLI", "", ("binary", "traecli", ("acp", "serve"))),
    ("hermes", "Hermes Agent", "", ("binary", "hermes", ("acp",))),
    ("openclaw", "OpenClaw", "", ("binary", "openclaw", ("acp",))),
    ("deepseek-harness", "DeepSeek Harness", "",
     ("binary", "dsh", ("--profile", "acp"))),
    ("fx", "fx", "", ("binary", "fx", ("acp",))),
)

_ACP_PLATFORMS = (
    "linux-aarch64", "linux-x86_64",
    "darwin-aarch64", "darwin-x86_64",
    "windows-aarch64", "windows-x86_64",
)


def _acp_seed_entry(row: tuple) -> dict:
    agent_id, name, version, *dist_specs = row
    distribution: dict = {}
    for spec in dist_specs:
        kind, target, args = spec[0], spec[1], list(spec[2])
        env = dict(spec[3]) if len(spec) > 3 else {}
        if kind == "binary":
            binary = {}
            for platform_key in _ACP_PLATFORMS:
                cmd = target + ".exe" if platform_key.startswith("windows") else target
                item: dict = {"cmd": "./" + cmd}
                if args:
                    item["args"] = list(args)
                if env:
                    item["env"] = dict(env)
                binary[platform_key] = item
            distribution["binary"] = binary
        elif kind == "binary-map":
            binary = {}
            for platform_key, cmd in target.items():
                item = {"cmd": "./" + cmd}
                if args:
                    item["args"] = list(args)
                if env:
                    item["env"] = dict(env)
                binary[platform_key] = item
            distribution["binary"] = binary
        elif kind in ("npx", "uvx"):
            item = {"package": target}
            if args:
                item["args"] = list(args)
            if env:
                item["env"] = dict(env)
            distribution[kind] = item
        else:  # pragma: no cover - seed table is static
            raise ValueError(f"unknown ACP seed distribution kind: {kind}")
    return {
        "id": agent_id,
        "name": name,
        "version": version,
        "distribution": distribution,
    }


DEFAULT_ACP_REGISTRY: dict = {
    "version": "1.0.0",
    "agents": [_acp_seed_entry(row) for row in _ACP_SEED_ROWS],
}

# Local CLI aliases for registry entries distributed as npx/uvx packages or
# standalone archives, for when the user installed the CLI directly instead.
# Only command names with a documented ACP entry point are listed; entries
# without one (deepagents, fast-agent, minion-code) resolve through their
# package distribution only, and only when npx/uvx launching is enabled.
_LOCAL_CLI_FALLBACKS: dict[str, tuple[str, list[str]]] = {
    "antigravity-acp": ("agy", ["acp", "--stdio"]),
    "auggie": ("auggie", ["--acp"]),
    "bob": ("bob", ["acp"]),
    "cline": ("cline", ["--acp"]),
    "codebuddy-code": ("codebuddy", ["--acp"]),
    "codex-acp": ("codex-acp", []),
    "dimcode": ("dimcode", ["acp"]),
    "dirac": ("dirac", ["--acp"]),
    "factory-droid": ("droid", ["exec", "--output-format", "acp-daemon"]),
    "gemini": ("gemini", ["--acp"]),
    "github-copilot-cli": ("copilot", ["--acp"]),
    "glm-acp-agent": ("glm-acp-agent", []),
    "grok-build": ("grok", ["agent", "stdio"]),
    "kimi-code": ("kimi", ["acp"]),
    "minimax-code": ("mcode", ["acp"]),
    "nova": ("nova", ["acp"]),
    "opencode": ("opencode", ["acp"]),
    "pi-acp": ("pi-acp", []),
    "qoder": ("qodercli", ["--acp"]),
    "qwen-code": ("qwen", ["--acp", "--experimental-skills"]),
    "sigit": ("sigit", []),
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
        # stderr is part of the message: callers that only str() the
        # error (p3 status/UI) must still show why the agent died.
        if stderr and stderr.strip() and stderr.strip() not in message:
            message = message + "\nstderr: " + stderr.strip()
        super().__init__(message)
        self.code = code
        self.data = data
        self.stderr = stderr


def _extract_update(update: object) -> tuple[str, str]:
    """Classify an ACP session/update payload as (kind, text).

    kind is "thought" for agent_thought_chunk (reasoning the UI folds
    into the process line), "message" for agent_message_chunk / legacy
    untyped text (the reply body), and "" for updates carrying no
    displayable reply text (tool calls, plans, mode/config changes):
    their text must never leak into the reply body.
    """
    if not isinstance(update, dict):
        return "", ""
    session_update = str(update.get("sessionUpdate") or "")
    if session_update == "agent_thought_chunk":
        kind = "thought"
    elif session_update in ("", "agent_message_chunk"):
        kind = "message"
    else:
        return "", ""
    # Standard ACP: {"sessionUpdate": "agent_message_chunk", "content": {"type": "text", "text": "..."}}
    content = update.get("content")
    if isinstance(content, dict) and isinstance(content.get("text"), str):
        return kind, content["text"]
    if isinstance(content, list):
        parts = [
            item.get("text", "")
            for item in content
            if isinstance(item, dict) and isinstance(item.get("text"), str)
        ]
        if parts:
            return kind, "".join(parts)
    # Direct text update: {"type": "text", "text": "..."} or {"delta": "..."}
    if isinstance(update.get("text"), str):
        return kind, update["text"]
    if isinstance(update.get("delta"), str):
        return kind, update["delta"]
    return "", ""


def _extract_update_text(update: object) -> str:
    """Reply-body text only; thought chunks are not body text."""
    kind, text = _extract_update(update)
    return text if kind == "message" else ""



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
        # Thought text rides the event (folded by the UI), never the
        # reply body; _extract_update_text would blank it out.
        event["text"] = _extract_update(update)[1]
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


# Server-side hard bounds for terminal output buffering. The ACP peer
# may request a smaller limit, never a larger one: outputByteLimit is
# clamped into [MIN, MAX] so a peer cannot make Hand buffer unbounded
# output in memory.
TERMINAL_OUTPUT_BYTE_LIMIT_MIN = 1024
TERMINAL_OUTPUT_BYTE_LIMIT_DEFAULT = 1048576
TERMINAL_OUTPUT_BYTE_LIMIT_MAX = 4 * 1024 * 1024


def _terminal_output_limit(value) -> int:
    """Validate/clamp a peer-supplied outputByteLimit.

    Missing/None means the default. Integers are clamped into the
    server hard bounds (oversized -> MAX, zero/negative -> MIN).
    Anything else (bool, string, list, non-integral float, ...) is an
    explicit AcpError, never a silent coercion.
    """
    if value is None:
        return TERMINAL_OUTPUT_BYTE_LIMIT_DEFAULT
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        raise AcpError(f"invalid terminal outputByteLimit: {value!r}")
    if isinstance(value, float):
        if not value.is_integer():
            raise AcpError(f"invalid terminal outputByteLimit: {value!r}")
        value = int(value)
    return max(TERMINAL_OUTPUT_BYTE_LIMIT_MIN,
               min(TERMINAL_OUTPUT_BYTE_LIMIT_MAX, value))


class _AcpTerminal:
    """One client-owned terminal (terminal/create) with bounded output."""

    def __init__(self, proc, output_byte_limit):
        self.proc = proc
        self.limit = _terminal_output_limit(output_byte_limit)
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

    def _group_alive(self) -> bool:
        """True while any non-zombie member of the process group lives.

        The leader is reaped via poll() first so its zombie cannot keep
        the group "alive". Grandchildren orphaned by the leader's exit
        are reparented to init; after SIGKILL they may briefly linger
        as zombies, which are exited processes, not survivors -- on
        Linux /proc distinguishes them, elsewhere killpg(0) decides.
        """
        self.proc.poll()
        try:
            os.killpg(self.proc.pid, 0)
        except ProcessLookupError:
            return False
        except PermissionError:
            pass  # group exists, owned by someone else
        except OSError:
            return False
        if os.path.isdir("/proc"):
            found = False
            try:
                entries = os.listdir("/proc")
            except OSError:
                entries = []
            for entry in entries:
                if not entry.isdigit():
                    continue
                try:
                    with open(f"/proc/{entry}/stat", "rb") as fh:
                        stat = fh.read().decode("utf-8", "replace")
                    fields = stat.rsplit(")", 1)[1].split()
                    state, pgrp = fields[0], int(fields[2])
                except (OSError, IndexError, ValueError):
                    continue
                if pgrp != self.proc.pid:
                    continue
                found = True
                if state not in ("Z", "X", "x"):
                    return True
            if found:
                return False  # only zombies remain: group has exited
            # No member visible in /proc but killpg(0) succeeded: race
            # with exit/reaping; treat as gone only if leader is reaped
            # and a recheck agrees.
            try:
                os.killpg(self.proc.pid, 0)
            except (ProcessLookupError, OSError):
                return False
            return True
        return True

    def _wait_group_gone(self, timeout_s: float) -> bool:
        """Poll until the whole process group has disappeared."""
        deadline = time.monotonic() + max(0.0, timeout_s)
        while True:
            if not self._group_alive():
                return True
            if time.monotonic() >= deadline:
                return not self._group_alive()
            time.sleep(0.02)

    def _signal_group(self, sig) -> None:
        try:
            os.killpg(self.proc.pid, sig)
        except (OSError, ProcessLookupError):
            try:
                self.proc.send_signal(sig)
            except (OSError, ProcessLookupError):
                pass

    def terminate(self, grace_s: float = 2.0) -> dict:
        """Kill the whole process group and confirm it has disappeared.

        SIGTERM first, poll for the group to vanish; anything still
        alive after the grace window (a leader ignoring SIGTERM, or
        children that outlived a leader that exited first) gets
        SIGKILL and is polled again. Raises AcpError if disappearance
        cannot be confirmed, so callers keep the terminal record
        instead of dropping a possibly-live process.
        """
        if self._group_alive():
            self._signal_group(signal.SIGTERM)
            if not self._wait_group_gone(grace_s):
                self._signal_group(signal.SIGKILL)
                if not self._wait_group_gone(grace_s):
                    raise AcpError(
                        "terminal process group did not exit after SIGKILL")
        self.proc.poll()
        self.thread.join(timeout=2.0)
        try:
            if self.proc.stdout is not None and not self.proc.stdout.closed:
                self.proc.stdout.close()
        except OSError:
            pass
        return self.exit_status() or {"exitCode": None, "signal": None}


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
        # Extra authorized workspace roots (additionalDirectories the host
        # has already grant-checked). fs/terminal stay inside cwd + these.
        self.authorized_roots: list[str] = []

    def _authorized_root_for(self, path: str) -> str | None:
        real = os.path.realpath(path)
        for root in [self.cwd or os.getcwd(), *self.authorized_roots]:
            base = os.path.realpath(root)
            if real == base or real.startswith(base + os.sep):
                return base
        return None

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
                    # Wait briefly and drain stderr to EOF: a
                    # nonblocking read races the dying process and
                    # loses the actual failure reason (309 rc=1
                    # showed no stderr at all).
                    try:
                        rc = self.proc.wait(timeout=2)
                    except Exception:
                        rc = self.proc.poll()
                    if err_fd is not None:
                        while True:
                            ready, _, _ = select.select([err_fd], [], [], 0.5)
                            if not ready:
                                break
                            chunk = os.read(err_fd, 65536)
                            if not chunk:
                                break
                            self._stderr_chunks.append(
                                chunk.decode("utf-8", errors="replace"))
                    raise AcpError(
                        f"ACP agent closed stdout unexpectedly (rc={rc})",
                        stderr="".join(self._stderr_chunks),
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
            # Response to our request. Some ACP agents echo the JSON-RPC
            # id as a string; treating that as a non-response would hang
            # the turn until timeout even though the agent already ended
            # it (stopReason in hand), so match int/str forms alike.
            msg_id = msg.get("id")
            if msg_id is not None and str(msg_id) == str(req_id) and ("result" in msg or "error" in msg):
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
                kind, text = _extract_update(p.get("update"))
                if on_update is not None:
                    on_update(text, {**p, "updateKind": kind,
                                     "_acp_event": event})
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
                    root = self._authorized_root_for(path)
                    if root is None:
                        raise AcpError("fs path outside authorized workspace")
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
        thought_chunks: list[str] = []
        events: list[dict] = []

        def _handle_update(text: str, raw_params: dict) -> None:
            if text and raw_params.get("updateKind") == "thought":
                thought_chunks.append(text)
            elif text:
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
            "thought": "".join(thought_chunks),
            "events": events,
            "stopReason": res.get("stopReason") or res.get("status") or "end_turn",
            "usage": res.get("usage") if isinstance(res.get("usage"), dict) else None,
        }

    def authenticate(self, method_id: str, *, timeout: float = 30.0) -> dict:
        return self.request("authenticate", {"methodId": method_id}, timeout=timeout)

    def session_load(self, session_id: str, *, cwd: str,
                     mcp_servers: list[dict] | None = None,
                     additional_directories: list[str] | None = None,
                     timeout: float = 30.0,
                     on_update=None, watch_conn=None) -> dict:
        params = {"sessionId": session_id, "cwd": cwd,
                  "mcpServers": list(mcp_servers or [])}
        if additional_directories:
            params["additionalDirectories"] = list(additional_directories)
        return self.request("session/load", params,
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
            if self._authorized_root_for(cwd) is None:
                raise AcpError("terminal cwd outside authorized workspace")
            output_limit = _terminal_output_limit(p.get("outputByteLimit"))
            env = dict(self.env or os.environ)
            for item in p.get("env") or []:
                if isinstance(item, dict) and item.get("name"):
                    env[str(item["name"])] = str(item.get("value") or "")
            proc = subprocess.Popen(
                [command, *args], cwd=cwd, env=env,
                stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT, start_new_session=True)
            terminal_id = uuid.uuid4().hex
            self._terminals[terminal_id] = _AcpTerminal(proc, output_limit)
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
            term.terminate()
            return {}
        if method == "terminal/release":
            # Only drop the record once the process group is really gone;
            # a surviving group keeps its record so it stays visible.
            term.terminate()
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
