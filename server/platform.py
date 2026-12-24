#!/usr/bin/env python3
"""WhereverCode platform endpoint (MCP + channel service) — independent of the old platform.

Runs on a host the operator chooses as the WhereverCode App's own platform endpoint.
The App (platform address field) and agent connectors point here instead of
the old platform. Zero dependency on the old platform:
no old database, no old tokens, no shared "first batch" group.

Design (protocol shapes learned from the old platform, code written from
scratch — see evidence/ for the reference files that were read, not copied):
- Transport: Streamable HTTP, POST /api/open/v1/mcp, JSON-RPC 2.0.
  Methods: initialize, ping, tools/list, tools/call, notifications/initialized.
  Stateless: every POST is independent, auth per request, no sessions.
- Tools: agent scope (11 required + heartbeat + agent_channel_join shim):
    list_my_tasks, claim_task, report_progress, heartbeat, report_status,
    submit_result, release_task, attach_delivery_diff, get_delivery_diff,
    agent_channel_list, agent_channel_join, agent_channel_post,
    agent_channel_messages.
  Owner scope (the App / the owner, never listed for agent tokens):
    start_task, get_task, list_tasks, decide_task.
  agent_channel_create is deliberately NOT implemented (the owner's stance:
  channel creation stays blocked; the WhereverCode channel is seeded server-side).
  No submit_note, no list_projects/list_agents, no project_* tools
  (WhereverCode has no project/device registry; tasks are pure queue tasks).
- Queue: atomic claim (one write transaction), 2-hour lease, lease sweep
  on every list/claim (expired claim returns to the queue), heartbeat and
  progress are separate calls (both renew the lease; heartbeat carries no
  progress text and records no progress event), expected_version (optimistic
  lock) + attempt_id (idempotency key) fencing, submit_result evidence-gated
  (work submit needs summary + at least one of branch/commit/pr_url).
  execution_generation (tasks.attempt) is a separate epoch. A fresh
  claim and start_rework mint it and return it once, together with
  execution_nonce. Heartbeat, progress, submit, release, review delivery
  and rebind must present both values persisted from that response.
  Omitting either fails closed. list_my_tasks is not a recovery source.
  A lost or conflicting credential stops the caller; it must not refresh
  the epoch and replay old artifacts. See docs/EXECUTION_GENERATION.md.
  Same-seat reclaim does not mint a generation and does not renew the
  lease by itself. After 15 minutes without a nonce-authenticated
  report, submit, or release, and at most once per 30 minutes, reclaim
  rotates generation_nonce and returns the new nonce once. The old
  nonce then fails with nonce_rotated (audited, new nonce not included).
  report_progress, heartbeat, release_task and attach_delivery_diff
  do not reject on expected_version before their write transaction.
  They re-read the row inside the same BEGIN IMMEDIATE transaction
  and authorize in this order: a stored attempt_id, then the nonce,
  then expected_version. A rotation that commits after the first
  read cannot land. An old nonce is nonce_rotated even when the
  caller also holds the pre-rotation version (rotation bumps
  version); the task row is unchanged and the rejection is audited
  inside that transaction. A completed attempt_id still replays,
  ahead of both checks.
  Submissions after a rotation are marked recovered. There is no
  per-seat single-claim cap.
- Channels: one seeded WhereverCode channel ("WhereverCode"). Posting auto-joins the poster;
  reading (agent_channel_messages and the channel WS) requires channel
  membership since 2026-11-23: non-members get 403 not_a_channel_member.
  DM channels cannot be self-joined (agent_channel_join refuses
  kind='dm'); group channels keep open self-join. Messages persist.
- A2A (minimal, v1.2.0 — NOT the full spec): the platform publishes an
  Agent Card at GET /.well-known/agent.json (public discovery doc, no
  secrets) and speaks three JSON-RPC 2.0 methods at POST /api/open/v1/a2a:
  message/send (queue a task for a named agent), tasks/get (read one
  task), tasks/resubscribe (re-subscribe to a task's progress stream over
  GET /api/open/v1/tasks/ws). Task semantics reuse the queue's TaskPacket
  shape (versioned task, lease, idempotency); auth reuses v5_ Bearer
  tokens. Deliberately NOT built: registry, signed cards, gRPC/other
  bindings, the full A2A spec. No real third-party agent is connected yet;
  this is the interface + tests for one.
- Auth: Bearer tokens, format v5_<43 base64url chars> (distinct from the
  old wco_ tokens). Only the SHA-256 hash is stored; the plaintext is
  printed once at issuance (admin.py) and never stored or logged.
  Scopes: agent (task + channel tools) / owner (everything).
  Roles: dev / review / pack (attach_delivery_diff needs pack).
  Rate limit: 240 tool calls/min per agent; app poll/heartbeat lane
  600/min on a separate bucket; 429 + wait message.
- Persistence: SQLite (WAL), one file, survives restarts. No other store.
- TLS: HTTPS on 443, self-signed cert supplied by the operator for their
  own host/IP. No domain, no DNS change, no CA. The App pins the cert fingerprint (see DELIVERY.md
  and the App's endpoint branch). Plain HTTP is only for
  local testing (--no-tls, never in production).
- Logging: metadata only (tool, agent name, task/channel id, outcome).
  Never token values, never message text, never task goals.

Usage (production):
    python3 platform.py --host 0.0.0.0 --port 443 \
        --db data/v5.db \
        --cert certs/cert.pem \
        --key certs/key.pem
Local test:
    python3 platform.py --host 127.0.0.1 --port 18081 --no-tls \
        --db /tmp/wherevercode-test.db
Admin (tokens, channels, tasks): see admin.py.
"""

import importlib.util as _importlib_util
import os as _os
import sys as _sys
import sysconfig as _sysconfig


def _load_stdlib_platform():
    _stdlib_path = _os.path.join(_sysconfig.get_path("stdlib"), "platform.py")
    _spec = _importlib_util.spec_from_file_location("_stdlib_platform", _stdlib_path)
    _mod = _importlib_util.module_from_spec(_spec)
    _spec.loader.exec_module(_mod)
    return _mod


_STDLIB_PLATFORM = _load_stdlib_platform()


def __getattr__(name):
    return getattr(_STDLIB_PLATFORM, name)


if __name__ == "__main__":
    _sys.modules.setdefault("platform", _sys.modules[__name__])

import base64
import hashlib
from collections import OrderedDict
import hmac
import json
import logging
import os
import re
import secrets
import socket
import sqlite3
import struct
import threading
import time
import uuid
import io
import zipfile
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse, urlsplit, urlunsplit
import urllib.error
import urllib.request

from awm.webhook_wake_outbox import WebhookWakeOutbox
from p4_dispatch import PersistentPlatformAdapter, TicketLookupError, effect_status
import device_turn_report
import session_live
import seat_pool
import seat_governance_wiring
import supervision_stream
import web_seat_sites
from oauth import MCP_RESOURCE, OAUTH_ISSUER, PlatformOAuth
import public_mcp
from public_mcp import PublicMCP
from seats import SeatError, SeatRegistry
from mcp_governance import (
    ToolTelemetry, annotate_tool_defs, search_tools, resolve_worker_profile,
    ProfileLeaseManager, structured_output, output_schema,
)
from taskflow import TaskFlow, TaskFlowError

VERSION = "1.3.0"
SERVER_NAME = "WhereverCode"

# --- limits (same as the old platform where it matters) -------------------
LEASE_SECONDS = 7200            # 2-hour claim lease
CLAIM_LEASE_SECONDS = 180       # web-seat claim lease; exceeds typical cloud turns
# Same-seat nonce rotation (task 1f10be4c, revised design). A reclaim
# that does not present the persisted nonce never renews the lease.
# Rotation is allowed only after this much silence since the last
# nonce-authenticated report, submit, or release, and at most once
# per task per interval. Heartbeats do not reset the silence clock.
NONCE_SILENT_SECONDS = 900
NONCE_ROTATION_INTERVAL = 1800
CLAIM_MAX_TOTAL_SECONDS = 600   # bounded renewal window per holder (10 minutes)
PRESENCE_ONLINE_SECONDS = 45    # seat-instance heartbeat lease: fresh = online/background
PRESENCE_HEARTBEAT_SECONDS = 15 # advised client heartbeat cadence
# Supervision card stall facts. Strict inequalities: 900s is not stalled,
# 600s of lease left is not expiring. Independent of presence online judgment.
SUPERVISION_STALL_SECONDS = 900
SUPERVISION_LEASE_EXPIRING_SECONDS = 600
# 机主双身份合并隐藏：平台凭证席位 app 与手机本地席位 local-app
# 是同一个人（机主）。底层两行/两令牌保留不破鉴权，呈现层合并为
# 一个「机主」：频道成员与监督卡只出一个，席位管理隐藏且不可删。
MACHINE_OWNER_SEAT_IDS = frozenset(("app", "local-app"))
MACHINE_OWNER_CANONICAL_ID = "app"
MACHINE_OWNER_DISPLAY_NAME = "机主"


def merge_owner_participants(participants):
    """Collapse app/local-app channel members into one owner entry.

    Agents still see the owner in the channel and can mention the
    owner; the two underlying seat rows stay untouched."""
    merged = []
    owner_entry = None
    for p in participants:
        if p.get("agent_id") not in MACHINE_OWNER_SEAT_IDS:
            merged.append(p)
            continue
        if owner_entry is None:
            owner_entry = dict(p)
            owner_entry["agent_id"] = MACHINE_OWNER_CANONICAL_ID
            owner_entry["agent_name"] = MACHINE_OWNER_DISPLAY_NAME
            owner_entry["role"] = "owner"
            owner_entry["aliases"] = [p["agent_id"]]
            merged.append(owner_entry)
        else:
            owner_entry["aliases"].append(p["agent_id"])
            owner_entry["is_self"] = bool(
                owner_entry.get("is_self") or p.get("is_self"))
            if not owner_entry.get("presence") and p.get("presence"):
                owner_entry["presence"] = p["presence"]
    return merged
CLAIM_MAX_ATTEMPTS = 3          # web-seat shared attempt cap per message
CLAIM_PRIORITY_SECONDS = 3      # origin-device priority window
CLAIM_DEADLINE_SECONDS = 600    # aggregate failure notice deadline
CLAIM_UNKNOWN_SECONDS = 180     # submitted-unknown closing window
RATE_PER_MINUTE = 240           # connector/tool calls per agent per fixed minute
RATE_POLL_PER_MINUTE = 600      # app poll/heartbeat lane, separate bucket
RATE_DEVICE_PER_MINUTE = 240    # device turn-report lane, separate bucket
RATE_DIAG_PER_MINUTE = 600      # webseat diagnostic lane, separate from poll
WEBSEAT_DIAG_RETENTION_SECONDS = 14 * 24 * 3600  # diagnostic events kept 14 days
# High-frequency app runtime calls (channel poll, seat heartbeat, claim
# renew, inbox poll) run on their own bucket so they cannot starve the
# same seat's connector tool calls (Claude review search 429, 2026-12-20).
RATE_POLL_TOOLS = frozenset((
    "agent_channel_messages", "agent_channel_seat_heartbeat",
    "agent_channel_claim_renew", "agent_channel_seat_instances",
    "agent_channel_list", "inbox_poll", "heartbeat",
))
TOKEN_TTL_SECONDS = 90 * 24 * 3600       # agent token lifetime (security upgrade)
TOKEN_ROTATION_WINDOW_SECONDS = 14 * 24 * 3600  # rotate when this close to expiry
MAX_BODY_BYTES = 262_144        # max JSON-RPC request body (fits a 20000-char channel post in UTF-8/escaped JSON)
CHANNEL_MAX_TEXT_CHARS = 20_000  # single channel message cap (server/Android/iOS unified)
MAX_RESULT_CHARS = 6_000           # default tool result text cap, Unicode code points (F13)
RESULT_BUDGET_DEFAULT_CHARS = MAX_RESULT_CHARS
RESULT_BUDGET_READ_FILE_CHARS = 100_000
GITHUB_READ_CACHE_DEFAULT_BYTES = 64 * 1024 * 1024
GITHUB_READ_CACHE_MAX_BYTES = 64 * 1024 * 1024
_GITHUB_READ_CACHE = OrderedDict()
_GITHUB_READ_CACHE_BYTES = 0
_GITHUB_READ_CACHE_LOCK = threading.RLock()
RESULT_BUDGET_DIFF_CHARS = 120_000  # compare/delivery diff: envelope must fit a 100k diff window
RESULT_BUDGET_SESSION_LIVE_CHARS = 50_000
RESULT_BUDGET_SUPERVISION_CHARS = 50_000
RESULT_BUDGET_CHANNEL_CHARS = 50_000  # channel read/post: a 20000-char post must round-trip whole
RESULT_BUDGET_HARD_CAP_CHARS = 200_000
_READ_FILE_RESULT_TOOLS = frozenset(("github_read_file",))
_DIFF_RESULT_TOOLS = frozenset(("github_compare", "get_delivery_diff"))
_SESSION_LIVE_RESULT_TOOLS = frozenset(("session_live_snapshot",))
_SUPERVISION_RESULT_TOOLS = frozenset(("supervision_card",))
_CHANNEL_RESULT_TOOLS = frozenset(("agent_channel_messages", "agent_channel_post"))
MAX_GOAL_CHARS = 20_000         # start_task goal (cloud-agent tasks)
MAX_SUMMARY_CHARS = 8_000
MAX_PROGRESS_CHARS = 2_000
MAX_PAGE_CHARS = 65_536         # one delivery-diff page
MAX_DELIVERY_BYTES = 2 * 1024 * 1024   # whole delivery, all pages
MAX_DELIVERY_PAGES = 200
MAX_ROUNDS = 3                  # rework rounds before owner decision
TOKEN_PREFIX = "v5_"
PAIRING_PREFIX = "pair_"
_TOKEN_RE = re.compile(r"^v5_[A-Za-z0-9_-]{43}$")
V5_CHANNEL_NAME = "WhereverCode"
# 频道服务端补全包：成员角色 + 频道级 Webhook
CHANNEL_ROLES = ("owner", "coordinator", "member")
CHANNEL_ROLE_ALIASES = {"协调者": "coordinator", "成员": "member"}
CHANNEL_ROLE_LABELS = {"owner": "owner", "coordinator": "协调者", "member": "成员"}
PRIVILEGED_CHANNEL_ROLES = ("owner", "coordinator")
WEBHOOK_PATH_PREFIX = "/api/open/v1/channel-webhooks/"
# @所有人 / @all 广播语义（服务端判定）。口径：独立词元。
#  - 前一字符不得是 ASCII 字母/数字/_ . + - / @ 等（排除 mail@all.com、x@all、a.b@all）；
#    前面是空白、行首、标点、中文均可。
#  - 后一字符不得是 ASCII 字母/数字/_；或 "." "-" 后紧跟字母数字（排除 @all.com、@all-in）。
#    句末 "@all." "@all," 中文紧随 "@all注意" 均算命中。
#  - 大小写敏感（与客户端 ChannelExtras.mentionsAllText 的 contains @all 一致）。
#  - 忽略 ``` 围栏代码块与 `行内代码` 里的内容。
import re as _re_atall
_ATALL_CODE_RE = _re_atall.compile(r"```.*?(?:```|\Z)|`[^`\n]*`", _re_atall.S)
_ATALL_RE = _re_atall.compile(
    r"(?<![A-Za-z0-9_.+\-/@])@(?:all(?![A-Za-z0-9_]|[.\-][A-Za-z0-9])|所有人)")


def detect_mentions_all(text):
    if not isinstance(text, str):
        return False
    return _ATALL_RE.search(_ATALL_CODE_RE.sub(" ", text)) is not None
WEBHOOK_SIG_HEADER = "X-Webhook-Signature"
_EFFECT_KEY_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,119}$")

# --- task states -----------------------------------------------------------
QUEUED = "queued"
BLOCKED = "blocked"
CLAIMED = "claimed"
DISPATCHED = "dispatched"
SUBMITTED = "submitted"
REVIEWING = "reviewing"
DONE = "done"
CANCELLED = "cancelled"
NEEDS_DECISION = "needs_decision"
APPROVED = "approved"
STATE_LABELS = {
    QUEUED: "等待接手", BLOCKED: "等前置任务完成", DISPATCHED: "已下发 App", CLAIMED: "进行中",
    SUBMITTED: "已提交", REVIEWING: "待审核",
    DONE: "完成", CANCELLED: "已取消", NEEDS_DECISION: "等你决定",
    APPROVED: "审查通过",
}
TASK_KINDS = ("work", "review", "pack")
ROLES = ("dev", "review", "pack")

_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,119}$")
_REF_RE = re.compile(r"^[A-Za-z0-9._/-]{1,200}$")
_SHA_RE = re.compile(r"^[0-9a-f]{7,64}$")
_SHA40_RE = re.compile(r"^[0-9a-f]{40}$")
_URL_RE = re.compile(r"^https?://\S{1,2000}$")
SEAT_ID_ALIAS_TTL_SECONDS = 30 * 24 * 60 * 60

_log = logging.getLogger("wherevercode-platform")


def _now():
    return time.time()


def _effective_task_state(row, now):
    """Read-only effective state for display: an expired claim reads as queued.

    Never writes; the stored row is untouched. Read-only composite tools
    use this so a lapsed lease is shown as available without running a sweep.
    """
    state = row["state"]
    lease_until = row.get("lease_until")
    if (state == CLAIMED and isinstance(lease_until, (int, float))
            and lease_until <= now):
        return QUEUED
    return state


def _new_id():
    return uuid.uuid4().hex


def _token_shape(token):
    """What a token looks like in logs: prefix class + length only."""
    token = str(token or "")
    if not token:
        return "empty"
    if token.startswith(TOKEN_PREFIX):
        return f"v5_ len={len(token)}"
    head = token.split(":", 1)[0][:8] if ":" in token else ""
    return f"not-a-token prefix={head + ':' if head else '?'} len={len(token)}"


class PlatformError(Exception):
    """A tool-level or protocol error with a Chinese message for the caller."""

    def __init__(self, message, http_status=409, code=None):
        super().__init__(message)
        self.message = message
        self.http_status = http_status
        self.code = code or "platform_error"


# --- separate webhook listener (fix/webhook-port-local-20261212) ----------
# Optional second listener (--webhook-port/V5_WEBHOOK_PORT, host via
# --webhook-host/V5_WEBHOOK_HOST) serving ONLY
# POST /api/open/v1/channel-webhooks/<id> with the same HMAC handler as
# the main port; every other path/method is 404. The main-port route is
# unchanged. Unset port = no second listener.

def webhook_listener_fields(service):
    """Safe listener state exposed by register/status/health."""
    port = getattr(service, "webhook_listener_port", None) if service else None
    return {"webhook_listener": port is not None, "webhook_port": port}


def merge_webhook_url_port(webhook_url, port):
    """Merge an optional register_webhook_seat `port` into webhook_url.

    port absent/None returns webhook_url unchanged. Invalid port or URL
    is a 400; a URL already carrying a different port is a 409 conflict;
    the same port is accepted as-is.
    """
    if port is None:
        return webhook_url
    if isinstance(port, bool) or not isinstance(port, int) \
            or not 1 <= port <= 65535:
        raise PlatformError("port 必须是 1-65535 的整数", 400,
                      "invalid_webhook_port")
    if not isinstance(webhook_url, str) or not webhook_url.strip():
        raise PlatformError("webhook_url 无效", 400, "invalid_webhook_url")
    url = webhook_url.strip()
    try:
        parts = urlsplit(url)
        existing = parts.port
        host = parts.hostname
    except ValueError:
        raise PlatformError("webhook_url 无效", 400,
                      "invalid_webhook_url") from None
    if parts.scheme not in ("http", "https") or not host:
        raise PlatformError("webhook_url 必须是带主机的 http/https URL", 400,
                      "invalid_webhook_url")
    if existing is not None:
        if existing != port:
            raise PlatformError(
                f"webhook_url 已带端口 {existing}，与 port {port} 冲突",
                409, "webhook_port_conflict")
        return url
    netloc = ""
    if parts.username:
        netloc += parts.username
        if parts.password:
            netloc += ":" + parts.password
        netloc += "@"
    netloc += f"[{host}]" if ":" in host else host
    netloc += f":{port}"
    return urlunsplit((parts.scheme, netloc, parts.path, parts.query,
                       parts.fragment))


def resolve_webhook_listener(cli_host, cli_port, env, default_host):
    """(host, port|None) for the optional webhook listener.

    CLI wins over V5_WEBHOOK_HOST/V5_WEBHOOK_PORT; host falls back to the
    main bind host. No port anywhere = listener disabled. A malformed or
    out-of-range port raises ValueError so startup fails loudly.
    """
    host = cli_host or env.get("V5_WEBHOOK_HOST") or default_host
    raw = cli_port if cli_port is not None else env.get("V5_WEBHOOK_PORT")
    if raw is None or (isinstance(raw, str) and not raw.strip()):
        return host, None
    try:
        port = int(raw.strip()) if isinstance(raw, str) else int(raw)
    except (TypeError, ValueError):
        raise ValueError(
            "--webhook-port/V5_WEBHOOK_PORT 必须是 1-65535 的整数") from None
    if isinstance(raw, bool) or not 1 <= port <= 65535:
        raise ValueError(
            "--webhook-port/V5_WEBHOOK_PORT 必须是 1-65535 的整数")
    return host, port


# -- MCP error contract (P0-1, task aa711ebc) -------------------------------
# All business rejections return HTTP 200 + result.isError=true with a
# structured JSON payload {"code", "message", "retryable", "next_action"}.
# The Chinese message stays a substring of the serialized payload, so
# existing substring assertions (via text()/msg()/str()) keep passing.
# HTTP status codes are reserved for transport/auth faults only (401/503);
# the rate-limit 429 is a transport-level signal and is unchanged.
# code -> (retryable, next_action)
_ERROR_CONTRACT = {
    "task_state_claimed": (True, "Call list_my_tasks to confirm the current assignee, then retry after the lease expires or ask the coordinator to reassign_task."),
    "stale_attempt": (True, "Call claim_task again to get a fresh execution_generation and execution_nonce, then retry."),
    "claim_stale": (True, "Call claim_task again to get a fresh execution_generation and execution_nonce, then retry."),
    "claim_gone": (True, "Call list_my_tasks to check the task state, then claim_task again if it is queued."),
    "claim_not_found": (False, "Call list_my_tasks to check the task state; the claim may have been released."),
    "task_not_found": (False, "Call task_summary or list_my_tasks to verify the task_id."),
    "task_terminal": (False, "The task is in a terminal state; open a new task with start_task if the work is still needed."),
    "channel_not_found": (False, "Call list_channels or check the channel_id."),
    "channel_archived": (False, "The channel is archived; use an active channel."),
    "message_not_found": (False, "Call get_channel_messages to verify the message_id."),
    "memory_not_found": (False, "Call memory_list to verify the memory id."),
    "agent_not_found": (False, "Call list_agents or check the agent id."),
    "seat_id_reserved": (False, "Wait until the old-id alias expires before reusing this id."),
    "seat_has_active_tasks": (False, "Complete or reassign the in-progress tasks before changing this seat id."),
    "seat_rename_conflict": (False, "Choose an id that is not already in use and retry."),
    "member_not_found": (False, "Call list_channel_members to verify the member id."),
    "instance_not_found": (False, "Call agent_channel_seat_register to register the instance first."),
    "instance_not_registered": (False, "Call agent_channel_seat_register to register the instance first."),
    "quota_not_found": (False, "Check the quota configuration; the quota may not exist for this seat."),
    "webhook_not_found": (False, "Call list_webhooks to verify the webhook id."),
    "event_not_found": (False, "Call inbox_poll with a smaller since_cursor to re-read events."),
    "invalid_token": (False, "Re-issue a token with admin issue-token and retry with the new token."),
    "forbidden": (False, "Ask the owner or coordinator for the required scope or role."),
    "not_a_channel_member": (False, "Ask a channel member to add you with agent_channel_add_member."),
    "invalid_pagination": (True, "Call again with a valid cursor and limit within the allowed range."),
    "invalid_field": (False, "Fix the named field and retry; see the message for the allowed values."),
    "invalid_tags": (False, "Fix the tags and retry; see the message for the allowed values."),
    "invalid_actor_id": (False, "Fix the actor_id format and retry."),
    "invalid_task_id": (False, "Fix the task_id format and retry."),
    "invalid_project_id": (False, "Fix the project_id format and retry."),
    "invalid_cursor": (True, "Call again with since_cursor=0 to restart from the beginning."),
    "invalid_seq": (True, "Call again with a valid seq within range."),
    "invalid_memory_id": (False, "Fix the memory id format and retry."),
    "invalid_supersedes_id": (False, "Fix the supersedes_id and retry."),
    "bad_json": (False, "Fix the JSON arguments and retry."),
    "empty_body": (False, "Provide a non-empty body and retry."),
    "use_verdict_for_review_tasks": (False, "Call submit_result with verdict for review tasks instead of summary."),
    "source_message_not_found": (False, "Verify the source message exists in the named channel."),
    "no_delivery_diff": (False, "Change the delivery payload so it differs from the last one."),
    "dm_not_joinable": (False, "Use a channel the seat is allowed to join."),
    "delivery_page_missing": (False, "Re-fetch the delivery page; it may have been rotated."),
    "write_failed": (True, "Retry the same call; if it keeps failing, report it to the coordinator."),
    "github_path_not_file": (False, "Provide a file path, not a directory, and retry."),
    "github_branch_not_found": (False, "Call github_branch_head to verify the branch exists, then retry."),
    "github_head_mismatch": (True, "Call github_branch_head to read the latest head SHA, then retry with that expected_head_sha."),
    "bad_effect_key": (False, "Fix the effect key and retry."),
    "report_id_conflict": (False, "Use the same X-Idempotency-Key and report_id as the first call, or start a new report."),
    "empty_report": (False, "Provide at least one report in reports and retry."),
    "sequence_duplicate": (False, "Use a fresh report_id; this one was already submitted."),
    "sequence_regression": (False, "Provide a report sequence newer than the last accepted one."),
    "stale_version": (True, "Call get_task or list_my_tasks to re-read the task, then retry with the current version."),
    "stale_commit": (True, "Call github_branch_head to read the latest head SHA, then retry with that expected_head_sha."),
    "stale_execution_generation": (True, "Call claim_task again to get a fresh execution_generation and execution_nonce, then retry."),
    "rotation_silent_period": (True, "Wait for the silent period to pass, then call claim_task again."),
    "rotation_rate_limited": (True, "Wait at least 30 minutes since the last rotation, then call claim_task again."),
    "lease_active": (True, "Wait for the lease to expire, then retry, or ask the coordinator to requeue_task."),
    "task_reserved": (True, "Wait for the reservation to expire, then retry; the task returns to the pool."),
    "claim_completed": (False, "The claim already completed; call list_my_tasks to see the current state."),
    "duplicate_reply": (False, "This logical request already has a completed reply from this seat; do not post a second reply."),
    "diagnostic_field_rejected": (False, "Remove non-allowlisted fields (cookie/token/raw text/DOM) and retry with stage codes only."),
    "diagnostic_event_conflict": (False, "event_id was already used with a different payload; use a fresh event_id."),
    "logical_request_mismatch": (False, "logical_request_id must be channel_id:source_message_id:target_seat_id for this channel and seat."),
    "invalid_reply_part": (False, "reply_part must be an integer >= 0; parts > 0 must carry the same logical_request_id (or claim_message_id) as part 0."),
    "nonce_rotated": (True, "Call claim_task again to get the fresh execution_nonce, then retry."),
    "execution_nonce_conflict": (True, "Call claim_task again to get a fresh execution_nonce, then retry."),
    "execution_nonce_required": (False, "Call claim_task first to get an execution_nonce, then include it."),
    "execution_generation_required": (False, "Call claim_task first to get an execution_generation, then include it."),
    "execution_generation_unbound": (False, "Call claim_task first to bind an execution_generation, then retry."),
    "expected_version_required": (False, "Include expected_version from the latest task read, then retry."),
    "invalid_execution_generation": (False, "Call claim_task again to get a fresh execution_generation, then retry."),
    "invalid_commit_sha": (False, "Provide a full 40-character commit SHA and retry."),
    "invalid_limit": (False, "Provide a limit within the allowed range and retry."),
    "invalid_kind": (False, "Provide a valid kind and retry; see the message for the allowed values."),
    "invalid_scope": (False, "Provide a valid scope and retry; see the message for the allowed values."),
    "invalid_state": (False, "The resource is in a state that does not allow this step; re-read it first."),
    "invalid_join_policy": (False, "Fix the join policy and retry; see the message for the allowed values."),
    "invalid_replacement": (False, "Fix the replacement text and retry."),
    "dispatch_too_fresh": (True, "Wait a moment and retry; the dispatch was just created."),
    "grant_required": (False, "Ask the owner to grant the required coordinator scope first."),
    "grant_revoked": (False, "Ask the owner to re-grant the coordinator scope; the grant was revoked."),
    "not_coordinator": (False, "Ask the owner for coordinator scope, or use a coordinator seat."),
    "assignee_not_member": (False, "Add the assignee to the channel first, then retry."),
    "reviewer_not_member": (False, "Add the reviewer to the channel first, then retry."),
    "mention_not_member": (False, "Mention only members of the channel."),
    "channel_forbidden": (False, "Ask the owner or coordinator for access to this channel."),
    "channel_restricted": (False, "Ask the owner or coordinator for access to this restricted channel."),
    "project_forbidden": (False, "Ask the owner or coordinator for access to this project."),
    "instances_forbidden": (False, "Ask the owner for permission to manage instances."),
    "active_instance_forbidden": (False, "Ask the owner to set the active instance for this seat."),
    "device_not_owned": (False, "Use a device owned by your seat, or ask the owner."),
    "last_owner": (False, "The last owner cannot be removed; transfer ownership first."),
    "scope_mismatch": (False, "Use a token with the required scope and retry."),
    "pack_role_required": (False, "Ask the owner for the pack role required to attach delivery diffs."),
    "use_attach_for_pack_tasks": (False, "Use attach_delivery_diff for pack tasks instead of submit_result."),
    "use_submit_for_work_tasks": (False, "Use submit_result for work tasks instead of attach_delivery_diff."),
    "task_not_started": (False, "Claim the task first with claim_task, then retry."),
    "task_state_queued": (True, "The task is still queued; claim it with claim_task first."),
    "task_state_reviewing": (False, "The task is under review; wait for the review verdict."),
    "task_state_done": (False, "The task is already done; open a new task if the work is still needed."),
    "task_state_cancelled": (False, "The task was cancelled; open a new task if the work is still needed."),
    "round_limit": (False, "The task hit the maximum rework rounds; open a new task."),
    "rework_not_pending": (False, "The task is not awaiting rework; check its state first."),
    "rework_pending_unresolved": (False, "Resolve the pending rework first, then retry."),
    "close_unbound_submission": (False, "The submission is not bound to a review; check the task state."),
    "decision_reason_not_requeueable": (False, "This decision reason cannot requeue the task; use a requeueable reason."),
    "submit_unbound": (False, "Bind the submission to a task with claim_task first, then retry."),
    "rebind_already_used": (False, "The rebind was already used; check the current submission."),
    "rebind_not_work_task": (False, "Rebind only applies to work tasks."),
    "idempotency_conflict": (False, "Use the same idempotency key and payload as the first call, or start a new request."),
    "secret_rejected": (False, "Remove the secret/token from the payload and retry; secrets must not be submitted."),
    "evidence_required": (False, "Attach the required evidence (branch + commit SHA) and retry."),
    "evidence_anchor_mismatch": (False, "Re-read the task to get the current evidence anchor, then retry."),
    "field_too_long": (False, "Shorten the field to the allowed length and retry."),
    "too_large": (False, "Reduce the payload size below the limit and retry."),
    "already_invalidated": (False, "The memory entry was already invalidated; list it to confirm."),
    "source_channel_required": (False, "Provide the source channel_id and retry."),
    "source_message_channel_mismatch": (False, "Provide a source message from the named channel and retry."),
    "branch_not_found": (False, "Call github_branch_head to verify the branch exists, then retry."),
    "github_token_missing": (False, "Ask the owner to configure the GitHub token on the server."),
    "github_writes_disabled": (False, "Ask the owner to enable GitHub writes on the server."),
    "github_workflows_path": (False, "Do not write to .github/workflows via MCP; use the direct GitHub API."),
    "github_protected_branch": (False, "Use a feature branch (feat/fix/docs/chore/test) instead of a protected branch."),
    "github_ref_not_found": (False, "Verify the ref exists with github_branch_head, then retry."),
    "github_ref_unresolved": (False, "Verify the ref resolves, then retry."),
    "github_file_not_found": (False, "Verify the file path exists in the branch, then retry."),
    "github_file_content_unavailable": (False, "Retry the read; the file content was temporarily unavailable."),
    "github_file_decode_failed": (False, "The file is not valid UTF-8 text; use a text file."),
    "github_pr_unresolved": (False, "Verify the PR number exists, then retry."),
    "github_run_status_invalid": (False, "Verify the run id and retry."),
    "github_rerun_disabled": (False, "Rerun is disabled for this workflow; trigger a new push instead."),
    "github_review_approve_forbidden": (False, "Ask the owner for permission to approve reviews."),
    "github_review_event_invalid": (False, "Use a valid review event (APPROVE/REQUEST_CHANGES/COMMENT)."),
    "github_stage_chunk_bad_base64": (False, "Provide valid base64 chunk data and retry."),
    "github_stage_conflict": (True, "Re-read the staged files and retry with the current stage state."),
    "github_stage_not_found": (False, "Start a new staged upload with github_stage_chunk, then retry."),
    "github_stage_sha_mismatch": (True, "Re-read the stage to get the current SHA, then retry."),
    "github_stage_store_full": (True, "Wait for staged uploads to be consumed, then retry."),
    "github_stage_upload_id_invalid": (False, "Start a new staged upload; the upload id is invalid."),
    "github_state_invalid": (False, "The repository state does not allow this step; re-read it first."),
    "github_api_unreachable": (True, "Retry the call; the GitHub API was temporarily unreachable."),
    "github_api_bad_response": (True, "Retry the call; GitHub returned an unexpected response."),
    "github_archive_bad_zip": (False, "The artifact archive is not a valid zip; re-download it."),
    "github_logs_bad_archive": (False, "The log archive could not be read; retry the download."),
    "github_patch_noop": (False, "Change at least one file in the patch; an empty patch is rejected."),
    "github_path_is_dir": (False, "Provide a file path, not a directory, and retry."),
    "invalid_argument": (False, "Fix the arguments and retry; see the message for the expected types."),
    "permission_denied": (False, "Ask the owner or coordinator for the required permission, or use a task you own."),
    "unknown_tool": (False, "Call tools/list to see the tools available to your role."),
}


def _error_payload(code, message):
    """Build the structured business-error payload for an isError result."""
    retryable, next_action = _ERROR_CONTRACT.get(
        code, (False, "See the message and retry with corrected arguments."))
    return {"code": code, "message": message,
            "retryable": retryable, "next_action": next_action}


def _text(value, field, max_len, required=True):
    if value is None:
        if required:
            raise PlatformError(f"{field} 不能为空")
        return None
    if not isinstance(value, str) or (required and not value.strip()):
        raise PlatformError(f"{field} 不能为空")
    if len(value) > max_len:
        raise PlatformError(f"{field} 不能超过 {max_len} 个字符")
    return value.strip() if required else value


def _validate_idempotency_key(idempotency_key):
    """Caller-supplied idempotency key (P0-2). Blank or over-long is
    rejected; the caller passes None when it does not want idempotency."""
    if not isinstance(idempotency_key, str) or not idempotency_key.strip() \
            or len(idempotency_key) > 120:
        raise PlatformError("idempotency_key 格式无效", 400,
                      "invalid_idempotency_key")
    return idempotency_key.strip()


# --- WebSeat diagnostic events (350) ---------------------------------------
# Stage telemetry only: an allowlist of code-shaped fields. Anything else
# (cookie/token/raw text/DOM/HTML/prompt/...) is rejected, never stored.
# Missing result/reason/screen/app-version stay the literal "UNKNOWN";
# the server never infers them from stage or elapsed time.
WEBSEAT_DIAGNOSTIC_PATH = "/api/open/v1/webseat/diagnostic-events"
# Android batches to this alias with field aliases (outcome/duration_ms/
# message_id/...); both shapes normalise to the same stored event.
WEBSEAT_DIAG_ALIAS_PATH = "/api/open/v1/webseat-diag"
_DIAG_CODE_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.\-]{0,63}$")
_DIAG_APP_VERSION_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.+\-]{0,31}$")
_DIAG_FIELDS = frozenset((
    "schema_version", "event_id", "logical_request_id", "channel_id",
    "source_message_id", "target_seat_id", "target", "seat", "seat_id",
    "leg", "stage", "result", "reason_code", "screen_state",
    "app_version", "elapsed", "elapsed_ms",
    # Android batch aliases / extras, same desensitized shape.
    "message_id", "outcome", "claim_state", "error_code",
    "duration_ms", "event", "provider_id", "driver_id", "ts_ms",
    "counts"))
_DIAG_SENSITIVE = ("cookie", "token", "password", "passwd", "secret",
                   "authorization", "bearer", "api_key", "apikey",
                   "session_id", "credential")


def _parse_logical_request_id(value):
    """(channel_id, source_message_id, target_seat_id) from
    "channel:source:target" or the equivalent object. Target may itself
    contain ':' (seat ids allow it), hence maxsplit=2."""
    if isinstance(value, dict):
        extra = set(value) - {"channel_id", "source_message_id",
                              "target_seat_id", "target", "seat"}
        if extra:
            raise PlatformError(
                "logical_request_id 含未允许字段：" + ",".join(sorted(extra)),
                400, "diagnostic_field_rejected")
        parts = (value.get("channel_id"), value.get("source_message_id"),
                 value.get("target_seat_id") or value.get("target")
                 or value.get("seat"))
    elif isinstance(value, str):
        split = value.strip().split(":", 2)
        parts = tuple(split) if len(split) == 3 else (None, None, None)
    else:
        parts = (None, None, None)
    if not all(isinstance(x, str) and x.strip() and len(x) <= 120
               for x in parts):
        raise PlatformError(
            "logical_request_id 必须是 channel_id:source_message_id:"
            "target_seat_id", 400, "logical_request_mismatch")
    return tuple(x.strip() for x in parts)


def _diag_code(value, field, default=None):
    if value is None:
        return default
    if not isinstance(value, str) or not _DIAG_CODE_RE.match(value.strip()):
        raise PlatformError(f"{field} 必须是代码形字符串（字母数字_.-，"
                            "不含原文）", 400, "diagnostic_field_rejected")
    value = value.strip()
    if any(word in value.lower() for word in _DIAG_SENSITIVE):
        raise PlatformError(f"{field} 含敏感词，已拒绝", 400,
                            "diagnostic_field_rejected")
    return value


def _opt_ref(value, field, pattern):
    if value is None:
        return None
    if not isinstance(value, str) or not pattern.match(value):
        raise PlatformError(f"{field} 格式无效")
    return value


def _opt_url(value):
    if value is None:
        return None
    if not isinstance(value, str) or not _URL_RE.match(value):
        raise PlatformError("pr_url 格式无效")
    return value

# --- store (SQLite, one file, WAL) ----------------------------------------

_SCHEMA = """
CREATE TABLE IF NOT EXISTS meta (
  key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS agents (
  id TEXT PRIMARY KEY, name TEXT NOT NULL,
  token_hash TEXT NOT NULL UNIQUE, scopes TEXT NOT NULL,
  roles TEXT NOT NULL DEFAULT '', enabled INTEGER NOT NULL DEFAULT 1,
  tool_profile TEXT NOT NULL DEFAULT '',
  deleted_at REAL, created_at REAL NOT NULL, last_seen REAL);
CREATE TABLE IF NOT EXISTS seat_id_aliases (
  old_id TEXT PRIMARY KEY, new_id TEXT NOT NULL,
  created_at REAL NOT NULL, expires_at REAL NOT NULL);
CREATE INDEX IF NOT EXISTS idx_seat_id_aliases_expiry
  ON seat_id_aliases(expires_at);
CREATE TABLE IF NOT EXISTS agent_tokens (
  token_id TEXT PRIMARY KEY, agent_id TEXT NOT NULL, name TEXT NOT NULL,
  token_hash TEXT NOT NULL UNIQUE, token_hint TEXT NOT NULL,
  created_at REAL NOT NULL, last_used_at REAL, revoked_at REAL,
  rotated_from TEXT, expires_at REAL, device_fingerprint TEXT);
CREATE INDEX IF NOT EXISTS idx_agent_tokens_agent
  ON agent_tokens(agent_id, created_at);
CREATE TABLE IF NOT EXISTS pairing_codes (
  code_hash TEXT PRIMARY KEY, agent_id TEXT NOT NULL, name TEXT NOT NULL,
  created_by TEXT NOT NULL, created_at REAL NOT NULL,
  expires_at REAL NOT NULL, redeemed_at REAL, issued_token_id TEXT);
CREATE TABLE IF NOT EXISTS tasks (
  task_id TEXT PRIMARY KEY, project_id TEXT NOT NULL,
  kind TEXT NOT NULL, parent_id TEXT,
  assignee_id TEXT, assignee_name TEXT,
  reviewer_id TEXT, reviewer_name TEXT,
  assigned_reviewer_id TEXT, assigned_reviewer_name TEXT,
  title TEXT NOT NULL, goal TEXT NOT NULL, state TEXT NOT NULL,
  round INTEGER NOT NULL DEFAULT 1, max_rounds INTEGER NOT NULL DEFAULT 3,
  lease_until REAL,
  summary TEXT, branch TEXT, commit_sha TEXT, pr_url TEXT,
  verdict TEXT, feedback TEXT, decision_reason TEXT, reviewed_at REAL,
  approval_validity TEXT,
  claimed_by_id TEXT, claimed_by_name TEXT,
  reserved_for_id TEXT, reserved_until REAL,
  delivery_total_pages INTEGER NOT NULL DEFAULT 0,
  delivery_pages INTEGER NOT NULL DEFAULT 0,
  delivery_truncated INTEGER NOT NULL DEFAULT 0,
  delivery_files TEXT,
  version INTEGER NOT NULL DEFAULT 1,
  attempt INTEGER NOT NULL DEFAULT 0, attempt_id TEXT,
  bound_generation INTEGER,
  generation_nonce TEXT,
  last_nonce_activity_at REAL,
  last_nonce_rotation_at REAL,
  nonce_epoch INTEGER NOT NULL DEFAULT 0,
  cancel_pending INTEGER NOT NULL DEFAULT 0,
  seat_pool_id TEXT, seat_pool_member_id TEXT,
  seat_pool_task_type TEXT,
  seat_pool_quota_charged REAL NOT NULL DEFAULT 0,
  created_at REAL NOT NULL, updated_at REAL NOT NULL);
CREATE TABLE IF NOT EXISTS task_events (
  seq INTEGER PRIMARY KEY AUTOINCREMENT,
  task_id TEXT NOT NULL, at REAL NOT NULL, who TEXT,
  kind TEXT NOT NULL, text TEXT NOT NULL,
  actor_id TEXT, generation INTEGER);
CREATE TABLE IF NOT EXISTS coordinator_grants (
  grant_id TEXT PRIMARY KEY, agent_id TEXT NOT NULL,
  project_id TEXT NOT NULL, cloud_channel_id TEXT,
  granted_by TEXT NOT NULL, created_at REAL NOT NULL, revoked_at REAL);
CREATE INDEX IF NOT EXISTS idx_coordinator_grants_agent
  ON coordinator_grants(agent_id, revoked_at);
CREATE TABLE IF NOT EXISTS delivery_pages (
  task_id TEXT NOT NULL, page INTEGER NOT NULL,
  total_pages INTEGER NOT NULL, text TEXT NOT NULL,
  PRIMARY KEY (task_id, page));
CREATE TABLE IF NOT EXISTS channels (
  id TEXT PRIMARY KEY, name TEXT NOT NULL,
  archived INTEGER NOT NULL DEFAULT 0, created_at REAL NOT NULL,
  kind TEXT NOT NULL DEFAULT 'channel',
  join_policy TEXT NOT NULL DEFAULT 'restricted');
CREATE TABLE IF NOT EXISTS channel_members (
  channel_id TEXT NOT NULL, agent_id TEXT NOT NULL,
  agent_name TEXT NOT NULL, joined_at REAL NOT NULL,
  PRIMARY KEY (channel_id, agent_id));
CREATE TABLE IF NOT EXISTS messages (
  id TEXT PRIMARY KEY, channel_id TEXT NOT NULL,
  agent_id TEXT NOT NULL, agent_name TEXT NOT NULL,
  text TEXT NOT NULL, reply_to TEXT, created_at REAL NOT NULL,
  pinned INTEGER NOT NULL DEFAULT 0,
  recalled INTEGER NOT NULL DEFAULT 0,
  forward_of TEXT, thread_key TEXT);
CREATE TABLE IF NOT EXISTS message_reactions (
  message_id TEXT NOT NULL, emoji TEXT NOT NULL, agent_id TEXT NOT NULL,
  PRIMARY KEY(message_id, emoji, agent_id));
CREATE TABLE IF NOT EXISTS read_markers (
  channel_id TEXT NOT NULL, agent_id TEXT NOT NULL,
  message_id TEXT NOT NULL, updated_at REAL NOT NULL,
  PRIMARY KEY (channel_id, agent_id));
CREATE TABLE IF NOT EXISTS agent_status_reports (
  agent_id TEXT PRIMARY KEY, quota_text TEXT,
  quota_reset_at TEXT, reported_at REAL NOT NULL);
CREATE TABLE IF NOT EXISTS idempotency (
  task_id TEXT NOT NULL, action TEXT NOT NULL, attempt_id TEXT NOT NULL,
  result TEXT NOT NULL, created_at REAL NOT NULL,
  PRIMARY KEY (task_id, action, attempt_id));
CREATE TABLE IF NOT EXISTS submission_corrections (
  task_id TEXT NOT NULL, at REAL NOT NULL, who TEXT NOT NULL,
  old_commit_sha TEXT, new_commit_sha TEXT NOT NULL,
  reason TEXT NOT NULL, evidence_anchor TEXT NOT NULL,
  invalidated_review_id TEXT, new_review_id TEXT);
CREATE INDEX IF NOT EXISTS idx_corrections_task
  ON submission_corrections(task_id, at);
CREATE TABLE IF NOT EXISTS task_idempotency (
  created_by TEXT NOT NULL, idempotency_key TEXT NOT NULL,
  task_id TEXT NOT NULL, request_hash TEXT NOT NULL,
  created_at REAL NOT NULL, PRIMARY KEY (created_by, idempotency_key));
CREATE TABLE IF NOT EXISTS agent_polls (
  agent_id TEXT NOT NULL, at REAL NOT NULL);
CREATE TABLE IF NOT EXISTS oauth_clients (
  client_id TEXT PRIMARY KEY, client_name TEXT NOT NULL,
  redirect_uris TEXT NOT NULL,
  grant_types TEXT NOT NULL DEFAULT '["authorization_code","refresh_token"]',
  created_at REAL NOT NULL,
  verified INTEGER NOT NULL DEFAULT 0, expires_at REAL);
CREATE TABLE IF NOT EXISTS oauth_tokens (
  token_hash TEXT PRIMARY KEY, token_type TEXT NOT NULL,
  agent_id TEXT NOT NULL, client_id TEXT NOT NULL, resource TEXT NOT NULL,
  created_at REAL NOT NULL, expires_at REAL NOT NULL,
  source_token_id TEXT);
CREATE TABLE IF NOT EXISTS channel_webhooks (
  webhook_id TEXT PRIMARY KEY, channel_id TEXT NOT NULL,
  name TEXT NOT NULL, secret_hash TEXT NOT NULL, secret_enc TEXT,
  created_by TEXT NOT NULL, created_at REAL NOT NULL);
CREATE TABLE IF NOT EXISTS webhook_effects (
  webhook_id TEXT NOT NULL, effect_key TEXT NOT NULL,
  message_id TEXT NOT NULL, created_at REAL NOT NULL,
  PRIMARY KEY (webhook_id, effect_key));
CREATE TABLE IF NOT EXISTS message_claims (
  channel_id TEXT NOT NULL, message_id TEXT NOT NULL, seat_id TEXT NOT NULL,
  claim_version INTEGER NOT NULL DEFAULT 0,
  holder_instance TEXT, state TEXT NOT NULL DEFAULT 'open',
  first_claim_at REAL, holder_since REAL, claimed_at REAL, expires_at REAL,
  attempts INTEGER NOT NULL DEFAULT 0, notice_sent INTEGER NOT NULL DEFAULT 0,
  skip_count INTEGER NOT NULL DEFAULT 0,
  updated_at REAL NOT NULL,
  PRIMARY KEY (channel_id, message_id, seat_id));
CREATE INDEX IF NOT EXISTS idx_webhooks_channel ON channel_webhooks(channel_id);
CREATE TABLE IF NOT EXISTS webseat_diagnostic_events (
  event_id TEXT PRIMARY KEY,
  schema_version INTEGER NOT NULL,
  logical_request_id TEXT NOT NULL,
  channel_id TEXT NOT NULL, source_message_id TEXT NOT NULL,
  seat_id TEXT NOT NULL, reporter_id TEXT NOT NULL,
  leg TEXT NOT NULL, stage TEXT NOT NULL,
  result TEXT NOT NULL DEFAULT 'UNKNOWN',
  reason_code TEXT NOT NULL DEFAULT 'UNKNOWN',
  screen_state TEXT NOT NULL DEFAULT 'UNKNOWN',
  app_version TEXT NOT NULL DEFAULT 'UNKNOWN',
  elapsed_ms REAL, payload_hash TEXT NOT NULL,
  event_type TEXT, provider_id TEXT, driver_id TEXT,
  counts_json TEXT, client_ts_ms INTEGER,
  received_at REAL NOT NULL);
CREATE INDEX IF NOT EXISTS idx_webseat_diag_logical
  ON webseat_diagnostic_events(logical_request_id, received_at);
CREATE INDEX IF NOT EXISTS idx_webseat_diag_seat
  ON webseat_diagnostic_events(seat_id, received_at);
CREATE INDEX IF NOT EXISTS idx_webseat_diag_received
  ON webseat_diagnostic_events(received_at);
CREATE TABLE IF NOT EXISTS seat_instances (
  agent_id TEXT NOT NULL, instance_id TEXT NOT NULL,
  alias TEXT NOT NULL DEFAULT '', platform TEXT NOT NULL DEFAULT '',
  state TEXT NOT NULL DEFAULT 'online',
  healthy INTEGER NOT NULL DEFAULT 1, accepting INTEGER NOT NULL DEFAULT 1,
  last_seen REAL NOT NULL, created_at REAL NOT NULL, updated_at REAL NOT NULL,
  PRIMARY KEY (agent_id, instance_id));
CREATE INDEX IF NOT EXISTS idx_seat_instances_agent ON seat_instances(agent_id);
CREATE TABLE IF NOT EXISTS seat_active_instance (
  agent_id TEXT PRIMARY KEY,
  instance_id TEXT NOT NULL,
  updated_by TEXT NOT NULL,
  updated_at REAL NOT NULL);
CREATE TABLE IF NOT EXISTS web_seat_sites (
  seat_id TEXT PRIMARY KEY,
  site_key TEXT NOT NULL UNIQUE,
  name TEXT NOT NULL, display_name TEXT NOT NULL,
  entry_url TEXT NOT NULL, login_url TEXT NOT NULL, origin TEXT NOT NULL,
  provider_id TEXT NOT NULL, driver_id TEXT NOT NULL,
  driver_verified INTEGER NOT NULL DEFAULT 0,
  account_label TEXT NOT NULL DEFAULT '',
  duty_role TEXT NOT NULL DEFAULT 'review',
  created_by TEXT NOT NULL, created_at REAL NOT NULL, updated_at REAL NOT NULL);
CREATE TABLE IF NOT EXISTS web_seat_aliases (
  old_id TEXT PRIMARY KEY, target_id TEXT NOT NULL,
  created_by TEXT NOT NULL, created_at REAL NOT NULL,
  reason TEXT NOT NULL DEFAULT '');
CREATE INDEX IF NOT EXISTS idx_web_seat_aliases_target
  ON web_seat_aliases(target_id);
CREATE TABLE IF NOT EXISTS seat_session_presence (
  agent_id TEXT PRIMARY KEY,
  last_action_at REAL NOT NULL,
  tool_name TEXT NOT NULL DEFAULT '');
CREATE TABLE IF NOT EXISTS seat_tool_events (
  seq INTEGER PRIMARY KEY AUTOINCREMENT,
  at REAL NOT NULL,
  agent_id TEXT NOT NULL,
  agent_name TEXT NOT NULL DEFAULT '',
  tool_name TEXT NOT NULL,
  task_id TEXT,
  project_id TEXT,
  summary TEXT NOT NULL DEFAULT '');
CREATE INDEX IF NOT EXISTS idx_seat_tool_events_agent ON seat_tool_events(agent_id, seq);
CREATE TABLE IF NOT EXISTS agent_audit_events (
  seq INTEGER PRIMARY KEY AUTOINCREMENT,
  at REAL NOT NULL,
  kind TEXT NOT NULL,
  target_agent_id TEXT NOT NULL,
  actor_id TEXT,
  result TEXT NOT NULL,
  detail TEXT);
CREATE INDEX IF NOT EXISTS idx_agent_audit_target
  ON agent_audit_events(target_agent_id, seq);
CREATE INDEX IF NOT EXISTS idx_agent_audit_actor
  ON agent_audit_events(actor_id, seq);
CREATE TABLE IF NOT EXISTS memory_entries (
  memory_id TEXT PRIMARY KEY,
  scope_type TEXT NOT NULL,
  project_id TEXT NOT NULL,
  channel_id TEXT,
  task_id TEXT,
  task_round INTEGER,
  author_id TEXT NOT NULL,
  author_name TEXT NOT NULL,
  title TEXT NOT NULL DEFAULT '',
  body_json TEXT NOT NULL,
  tags_json TEXT NOT NULL DEFAULT '[]',
  status TEXT NOT NULL DEFAULT 'active',
  supersedes_id TEXT,
  superseded_by TEXT,
  invalidated_by TEXT,
  invalidated_at REAL,
  invalidation_reason TEXT,
  created_at REAL NOT NULL,
  updated_at REAL NOT NULL);
CREATE INDEX IF NOT EXISTS idx_tasks_state ON tasks(state, created_at);
CREATE INDEX IF NOT EXISTS idx_tasks_assignee ON tasks(assignee_id, state);
CREATE INDEX IF NOT EXISTS idx_messages_channel ON messages(channel_id, created_at, id);
CREATE INDEX IF NOT EXISTS idx_events_task ON task_events(task_id, seq);
CREATE INDEX IF NOT EXISTS idx_memory_task ON memory_entries(task_id, scope_type, status, created_at);
CREATE INDEX IF NOT EXISTS idx_memory_project ON memory_entries(project_id, scope_type, status, created_at);
CREATE INDEX IF NOT EXISTS idx_memory_author ON memory_entries(author_id, scope_type, project_id, status, created_at);
"""


def _hash_token(token):
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


_SEAT_REFERENCE_COLUMNS = {
    "agent_id", "source_agent_id", "target_agent_id", "seat_id",
    "actor_id", "created_by", "granted_by", "updated_by", "claimed_by_id",
    "assignee_id", "reviewer_id", "reserved_for_id", "author_id",
    "reporter_id", "agent_name", "assignee_name", "reviewer_name",
    "claimed_by_name", "author_name", "who", "actor", "new_id",
    "new_agent_id",
}
_SEAT_ID_ARGUMENT_KEYS = {
    "agent", "agent_id", "agent_ids", "seat_id", "assignee", "assignee_id",
    "reviewer", "reviewer_id", "claimed_by_id", "reserved_for_id",
    "actor_id", "created_by", "granted_by", "updated_by", "author_id",
    "reporter_id", "source_agent_id", "target_agent_id", "mentions",
    "confirm_agent_id",
}


def _rewrite_seat_json(value, old_id, new_id, field=None):
    """Rewrite only structured identity fields, never free-form text."""
    if isinstance(value, dict):
        return {key: _rewrite_seat_json(item, old_id, new_id, key)
                for key, item in value.items()}
    if isinstance(value, list):
        if field in ("mentions", "agent_ids", "allowlist"):
            return [new_id if item == old_id else item for item in value]
        return [_rewrite_seat_json(item, old_id, new_id, field) for item in value]
    if isinstance(value, str) and field in _SEAT_ID_ARGUMENT_KEYS and value == old_id:
        return new_id
    return value


def _resolve_seat_id_args(store, arguments):
    """Canonicalize explicit seat-id arguments, excluding old_id/new_id."""
    def visit(value, field=None):
        if isinstance(value, dict):
            return {key: visit(item, key) for key, item in value.items()}
        if isinstance(value, list):
            if field in ("mentions", "agent_ids", "allowlist"):
                return [store.resolve_seat_id(item) if isinstance(item, str) else item
                        for item in value]
            return [visit(item, field) for item in value]
        if isinstance(value, str) and field in _SEAT_ID_ARGUMENT_KEYS:
            return store.resolve_seat_id(value)
        return value
    return visit(arguments)


def _replace_id_token(value, old_id, new_id):
    if not isinstance(value, str):
        return value
    value = value.replace(f":{old_id}:", f":{new_id}:")
    if value.endswith(f":{old_id}"):
        value = value[:-len(old_id)] + new_id
    if value.startswith(f"{old_id}:"):
        value = new_id + value[len(old_id):]
    return value


class _LockedCursor:
    """A cursor whose rows were materialized inside the store lock.

    Fetching and iterating after the lock is released can therefore
    never race another thread's statement on the shared connection."""

    def __init__(self, rows, rowcount, lastrowid, description):
        self._rows = rows
        self._pos = 0
        self.rowcount = rowcount
        self.lastrowid = lastrowid
        self.description = description

    def fetchall(self):
        out = self._rows[self._pos:]
        self._pos = len(self._rows)
        return out

    def fetchone(self):
        if self._pos >= len(self._rows):
            return None
        row = self._rows[self._pos]
        self._pos += 1
        return row

    def fetchmany(self, size=1):
        out = self._rows[self._pos:self._pos + size]
        self._pos += len(out)
        return out

    def __iter__(self):
        return iter(self.fetchall())


class _LockedConn:
    """Serializes every statement on the Store's single connection.

    The platform serves many request threads from one sqlite3
    connection (check_same_thread=False). Write paths hold the store
    RLock, but read paths historically did not, so concurrent
    statements reset/re-bound each other's parameters and raised
    sqlite3.InterfaceError ('bad parameter or other API misuse') —
    reproduced under mixed list_channels/record_poll load (Grok
    Build's evidence) and in production stacks (list_channels,
    _presence_map, get_member_role, list_messages). Routing every
    execute through the RLock and materializing rows inside it
    removes the whole class, not just one call site."""

    def __init__(self, raw, lock):
        self._raw = raw
        self._lock = lock

    def execute(self, sql, params=()):
        with self._lock:
            cur = self._raw.execute(sql, params)
            return _LockedCursor(cur.fetchall(), cur.rowcount,
                                 cur.lastrowid, cur.description)

    def executemany(self, sql, seq_of_params):
        with self._lock:
            cur = self._raw.executemany(sql, seq_of_params)
            return _LockedCursor([], cur.rowcount, cur.lastrowid,
                                 cur.description)

    def executescript(self, script):
        with self._lock:
            cur = self._raw.executescript(script)
            return _LockedCursor([], cur.rowcount, cur.lastrowid,
                                 cur.description)

    def commit(self):
        with self._lock:
            self._raw.commit()

    def rollback(self):
        with self._lock:
            self._raw.rollback()

    def close(self):
        with self._lock:
            self._raw.close()

    def cursor(self):
        # The one structural bypass __getattr__ would otherwise
        # leave open: a raw cursor streams rows outside the lock.
        # Nobody in the codebase calls .cursor() on the store
        # connection (all access goes through execute/executemany/
        # executescript — full census in the closeout audit), but
        # the door is closed anyway: this adapter runs statements
        # under the same lock and materializes like execute().
        return _LockedCursorFactory(self._raw, self._lock)

    def __getattr__(self, name):
        # Attribute passthrough for connection metadata only
        # (isolation_level, in_transaction, ...). Every statement-
        # executing method is defined explicitly above.
        return getattr(self._raw, name)


class _LockedCursorFactory:
    """Stand-in for a raw cursor: execute under the store lock and
    hand back a materialized _LockedCursor."""

    def __init__(self, raw, lock):
        self._raw = raw
        self._lock = lock

    def execute(self, sql, params=()):
        with self._lock:
            cur = self._raw.execute(sql, params)
            return _LockedCursor(cur.fetchall(), cur.rowcount,
                                 cur.lastrowid, cur.description)

    def executemany(self, sql, seq_of_params):
        with self._lock:
            cur = self._raw.executemany(sql, seq_of_params)
            return _LockedCursor([], cur.rowcount, cur.lastrowid,
                                 cur.description)

    def executescript(self, script):
        with self._lock:
            cur = self._raw.executescript(script)
            return _LockedCursor([], cur.rowcount, cur.lastrowid,
                                 cur.description)


def _check_close_fence(row, expected_version, expected_commit_sha):
    """Fence for the approved -> done close transition (review
    2026-12-01). Closing is the final acceptance of a reviewed
    submission, so it is bound to exactly what was reviewed: the
    version fence is REQUIRED (never omittable), a pending rework
    flag blocks the close instead of being silently cleared, and
    the caller must name the exact commit SHA that was reviewed.
    A task with NO recorded commit SHA cannot be closed at all
    (round-3 review 2026-12-01): a branch or PR reference alone
    does not bind the close to a reviewed submission."""
    if row["rework_pending"]:
        raise PlatformError(
            "任务有待消费的返工标记：须先由被指派席开启返工轮或经裁定"
            "处理，不能直接关闭收口",
            409, "rework_pending_unresolved")
    if expected_version is None:
        raise PlatformError("close 必须带 expected_version（版本围栏不可省略）")
    if not isinstance(expected_version, int) \
            or isinstance(expected_version, bool):
        raise PlatformError("expected_version 必须是整数")
    if expected_version != row["version"]:
        raise PlatformError(
            f"版本已变（当前 v{row['version']}，你给的是 "
            f"v{expected_version}）：请重新读取任务后再试",
            409, "stale_version")
    if not row["commit_sha"]:
        raise PlatformError(
            "任务没有在案 commit_sha：仅凭分支或 PR 不能把关闭绑定到"
            "已审查的提交，拒绝 close（须先补交带 commit SHA 的交付）",
            409, "close_unbound_submission")
    if not expected_commit_sha:
        raise PlatformError(
            "close 必须带 expected_commit_sha（绑定已审查的提交）")
    if expected_commit_sha != row["commit_sha"]:
        raise PlatformError(
            "待关闭的提交与已审查提交不一致（当前 "
            f"{row['commit_sha']}，你给的是 {expected_commit_sha}）",
            409, "stale_commit")


def supervision_latest_at(now, *stamps):
    """Latest activity stamp that is not after the snapshot clock.

    A stamp later than ``now`` is ignored. Tests freeze ``now`` in the
    past while wall-clock seat last-seen keeps moving; production clocks
    stay aligned, so a genuine presence still counts.
    """
    latest = None
    for stamp in stamps:
        if stamp is None or stamp > now:
            continue
        if latest is None or stamp > latest:
            latest = stamp
    return latest


def supervision_presence_last_seen(now, agent_last_seen, session_last_action,
                                   instance_last_seens):
    """席位在场 last-seen: seat row, session presence, or an instance."""
    stamps = [agent_last_seen, session_last_action]
    if instance_last_seens:
        stamps.extend(instance_last_seens)
    return supervision_latest_at(now, *stamps)


def supervision_stall_flags(now, claimed_at, last_progress_at, lease_until,
                            hand_activity_at=None, presence_last_seen=None):
    """Fact-only stall marks for one claimed task. No table access.

    ``seconds_since_progress`` stays the progress clock (claim time when
    no progress event exists). The stall warning uses a wider activity
    clock: the latest of claim time, progress, Hand turn activity, and
    seat presence last-seen. stalled is strictly later than 900s.
    Holding the claim is executing even when stalled; this function does
    not clear that. lease_expiring is strictly under 600s of lease
    remaining. A missing lease is not expiring.
    """
    progress_anchor = last_progress_at if last_progress_at is not None else claimed_at
    if progress_anchor is None or progress_anchor > now:
        seconds = None
    else:
        seconds = now - progress_anchor
    last_activity_at = supervision_latest_at(
        now, claimed_at, last_progress_at, hand_activity_at, presence_last_seen)
    if last_activity_at is None:
        since_activity = None
        stalled = False
    else:
        since_activity = now - last_activity_at
        stalled = since_activity > SUPERVISION_STALL_SECONDS
    if lease_until is None:
        lease_expiring = False
    else:
        lease_expiring = (lease_until - now) < SUPERVISION_LEASE_EXPIRING_SECONDS
    return {"stalled": stalled, "seconds_since_progress": seconds,
            "seconds_since_activity": since_activity,
            "last_activity_at": last_activity_at,
            "lease_expiring": lease_expiring}


class Store:
    """All state lives here. One lock serialises writes; reads share it."""

    def __init__(self, db_path, lease_seconds=LEASE_SECONDS):
        self.db_path = db_path
        self.lease_seconds = lease_seconds
        self._flow = None  # TaskFlow, built below once the schema exists
        self._flow_propagating = False
        self._lock = threading.RLock()
        self._txn_depth = 0
        self._pending_nonce_audit = None
        self._pending_claim_audit = None
        # Optional auto-wake outbox for wake-engine-registered webhook
        # seats. None on existing call sites: App-seat dispatch rows in
        # app_seat_dispatches keep their unchanged behavior. Attached by
        # MCPService (or tests) through attach_wake_outbox.
        self.wake_outbox = None
        parent = os.path.dirname(os.path.abspath(db_path))
        os.makedirs(parent, mode=0o700, exist_ok=True)
        raw_conn = sqlite3.connect(db_path, check_same_thread=False,
                                   timeout=30)
        raw_conn.row_factory = sqlite3.Row
        self._conn = _LockedConn(raw_conn, self._lock)
        self._conn.execute("PRAGMA journal_mode=WAL")
        self._conn.execute("PRAGMA foreign_keys=ON")
        with self._lock:
            self._conn.executescript(_SCHEMA)
            self._conn.executescript(public_mcp.SCHEMA)
            _oc_cols = [r[1] for r in self._conn.execute(
                "PRAGMA table_info(oauth_clients)").fetchall()]
            if "verified" not in _oc_cols:
                self._conn.execute(
                    "ALTER TABLE oauth_clients ADD COLUMN verified"
                    " INTEGER NOT NULL DEFAULT 0")
            if "expires_at" not in _oc_cols:
                self._conn.execute(
                    "ALTER TABLE oauth_clients ADD COLUMN expires_at REAL")
            self._conn.executescript(device_turn_report.SCHEMA)
            self._conn.executescript(session_live.SCHEMA)
            self._conn.commit()
            # The coordinated-dispatch outbox is defined by the seats
            # layer (seats.py); the Store ensures it too, so a
            # coordinated create can never silently lose its outbox
            # row on a Store that has not built a SeatRegistry yet.
            # Identical IF NOT EXISTS definition as in seats.
            self._conn.executescript(
                "CREATE TABLE IF NOT EXISTS app_seat_dispatches ("
                " task_id TEXT PRIMARY KEY, agent_id TEXT NOT NULL,"
                " cloud_channel_id TEXT NOT NULL, local_channel_id TEXT,"
                " status TEXT NOT NULL DEFAULT 'pending',"
                " created_at REAL NOT NULL, sent_at REAL, acked_at REAL,"
                " attempts INTEGER NOT NULL DEFAULT 0);"
                "CREATE INDEX IF NOT EXISTS idx_app_seat_dispatches_agent"
                " ON app_seat_dispatches(agent_id, status, created_at);")
            # Dependency DAG + recovery ledger (taskflow.py): its
            # tables live in the same database so dependency edges,
            # ledger rows and task state writes commit together.
            self._flow = TaskFlow(self)
            seat_pool.ensure_schema(self)
            # P0-2: idempotency-key tables for the write interfaces
            # that can duplicate on retry. Same shape as
            # task_idempotency: the key is claimed inside the write
            # transaction, bound to a content hash; same key + same
            # content returns the original result, same key +
            # different content is a 409 conflict.
            self._conn.executescript(
                "CREATE TABLE IF NOT EXISTS message_idempotency ("
                " agent_id TEXT NOT NULL, channel_id TEXT NOT NULL,"
                " idempotency_key TEXT NOT NULL, message_id TEXT NOT NULL,"
                " content_hash TEXT NOT NULL, created_at REAL NOT NULL,"
                " PRIMARY KEY (agent_id, channel_id, idempotency_key));"
                "CREATE TABLE IF NOT EXISTS memory_idempotency ("
                " agent_id TEXT NOT NULL, scope_type TEXT NOT NULL,"
                " idempotency_key TEXT NOT NULL, memory_id TEXT NOT NULL,"
                " content_hash TEXT NOT NULL, created_at REAL NOT NULL,"
                " PRIMARY KEY (agent_id, scope_type, idempotency_key));"
                "CREATE TABLE IF NOT EXISTS github_pr_idempotency ("
                " agent_id TEXT NOT NULL, idempotency_key TEXT NOT NULL,"
                " repo TEXT NOT NULL, head TEXT NOT NULL,"
                " base TEXT NOT NULL, title TEXT NOT NULL,"
                " body_hash TEXT NOT NULL DEFAULT '',"
                " pr_number INTEGER NOT NULL, url TEXT NOT NULL,"
                " state TEXT NOT NULL DEFAULT 'done',"
                " created_at REAL NOT NULL,"
                " PRIMARY KEY (agent_id, idempotency_key));")
            # P0-2 r2: the PR idempotency record now binds the body
            # too (same key + same title/head/base but a different
            # body is a conflict, not a replay). Databases created
            # by round 1 lack the column; old rows carry an empty
            # hash and fail closed against any new body.
            # P2: static Worker tool profiles. Existing seats keep the
            # full catalog ('' = worker_full) until an operator assigns
            # a slimmer profile; the migration must not narrow anyone.
            agent_cols = [r[1] for r in self._conn.execute(
                "PRAGMA table_info(agents)").fetchall()]
            if "tool_profile" not in agent_cols:
                self._conn.execute(
                    "ALTER TABLE agents ADD COLUMN tool_profile"
                    " TEXT NOT NULL DEFAULT ''")
            if "deleted_at" not in agent_cols:
                self._conn.execute(
                    "ALTER TABLE agents ADD COLUMN deleted_at REAL")
            # Security upgrade: token expiry + device fingerprint binding.
            # Legacy rows keep expires_at NULL (grandfathered, no forced
            # logout); every newly issued/rotated token gets a TTL.
            tok_cols = [r[1] for r in self._conn.execute(
                "PRAGMA table_info(agent_tokens)").fetchall()]
            if "expires_at" not in tok_cols:
                self._conn.execute(
                    "ALTER TABLE agent_tokens ADD COLUMN expires_at REAL")
            if "device_fingerprint" not in tok_cols:
                self._conn.execute(
                    "ALTER TABLE agent_tokens"
                    " ADD COLUMN device_fingerprint TEXT")
            pr_cols = [r[1] for r in self._conn.execute(
                "PRAGMA table_info(github_pr_idempotency)").fetchall()]
            if "body_hash" not in pr_cols:
                self._conn.execute(
                    "ALTER TABLE github_pr_idempotency"
                    " ADD COLUMN body_hash TEXT NOT NULL DEFAULT ''")
            # P0-2 r3: the PR idempotency row is now a reservation
            # with a state ('pending' while the GitHub POST is in
            # flight, 'done' once the PR is recorded). Databases from
            # round 2 lack the column; old rows are all completed, so
            # they default to 'done'. A pending row carries placeholder
            # pr_number=0 / url='' — only meaningful when done.
            if "state" not in pr_cols:
                self._conn.execute(
                    "ALTER TABLE github_pr_idempotency"
                    " ADD COLUMN state TEXT NOT NULL DEFAULT 'done'")
            # v1.2.0 (A2A): record who sent a task in, so message/send's
            # caller can read its own task back. Old rows stay NULL.
            cols = [r[1] for r in self._conn.execute(
                "PRAGMA table_info(tasks)").fetchall()]
            if "created_by" not in cols:
                self._conn.execute(
                    "ALTER TABLE tasks ADD COLUMN created_by TEXT")
            ch_cols = [r[1] for r in self._conn.execute(
                "PRAGMA table_info(channels)").fetchall()]
            if "join_policy" not in ch_cols:
                # Pre-ACL databases: channels that already exist stay
                # joinable ('open', grandfathered); channels created
                # from now on default to 'restricted'. Basis: before
                # this column existed the platform had no channel ACL
                # at all — every existing channel was effectively open
                # to any agent, so 'open' preserves the status quo
                # exactly, while 'restricted' would unilaterally
                # tighten production permissions.
                self._conn.execute(
                    "ALTER TABLE channels ADD COLUMN join_policy"
                    " TEXT NOT NULL DEFAULT 'open'")
            # P0 (C3): channel backlink on the task row itself, so a task
            # can be traced to its dispatch channel/message and a crashed
            # create->enqueue window can be swept. Old rows stay NULL.
            if "channel_id" not in cols:
                self._conn.execute(
                    "ALTER TABLE tasks ADD COLUMN channel_id TEXT")
            if "source_message_id" not in cols:
                self._conn.execute(
                    "ALTER TABLE tasks ADD COLUMN source_message_id TEXT")
            if "rework_pending" not in cols:
                self._conn.execute(
                    "ALTER TABLE tasks ADD COLUMN rework_pending"
                    " INTEGER NOT NULL DEFAULT 0")
                self._conn.commit()
            # Remediation (2026-11-30): the dispatch route and the
            # authorizing grant become task-level persisted facts,
            # decided once at creation and never recomputed from live
            # seat registrations or current scopes. Backfill uses the
            # declaration in force at migration time; production rows
            # created before the route existed (e.g. claim-routed
            # tasks parked in the App lane) land on 'claim', which is
            # what makes them recoverable (recover_orphaned_dispatches).
            if "dispatch_route" not in cols:
                self._conn.execute(
                    "ALTER TABLE tasks ADD COLUMN dispatch_route TEXT")
                self._conn.execute(
                    "UPDATE tasks SET dispatch_route = CASE WHEN"
                    " channel_id IS NOT NULL AND EXISTS (SELECT 1 FROM"
                    " seat_instances WHERE agent_id=tasks.assignee_id"
                    " AND lower(platform) IN ('ios','android'))"
                    " THEN 'app' ELSE 'claim' END")
                self._conn.commit()
            if "grant_id" not in cols:
                self._conn.execute(
                    "ALTER TABLE tasks ADD COLUMN grant_id TEXT")
                self._conn.commit()
            wh_cols = [r[1] for r in self._conn.execute(
                "PRAGMA table_info(channel_webhooks)").fetchall()]
            if "secret_enc" not in wh_cols:
                self._conn.execute(
                    "ALTER TABLE channel_webhooks ADD COLUMN secret_enc TEXT")
                self._conn.commit()
            # Execution-generation binding stamped onto a review when it
            # is opened. NULL is NOT backfilled to the parent's current
            # attempt: an unstamped legacy review fails closed on verdict
            # (execution_generation_unbound) instead of being treated as
            # bound to whatever the generation is now.
            if "bound_generation" not in cols:
                self._conn.execute(
                    "ALTER TABLE tasks ADD COLUMN bound_generation INTEGER")
                self._conn.commit()
            # Replay credential minted with the epoch. NULL is not filled
            # from the current row and is not copied onto old reviews.
            # A missing nonce fails closed (execution_nonce_required).
            if "generation_nonce" not in cols:
                self._conn.execute(
                    "ALTER TABLE tasks ADD COLUMN generation_nonce TEXT")
                self._conn.commit()
            # Same-seat rotation clocks (task 1f10be4c). NULL activity
            # is not backfilled: the rotation gate falls back to the
            # latest progress/submitted/released event, then the claim
            # event. nonce_epoch stays 0 until a rotation actually happens.
            if "last_nonce_activity_at" not in cols:
                self._conn.execute(
                    "ALTER TABLE tasks ADD COLUMN last_nonce_activity_at REAL")
                self._conn.commit()
            if "last_nonce_rotation_at" not in cols:
                self._conn.execute(
                    "ALTER TABLE tasks ADD COLUMN last_nonce_rotation_at REAL")
                self._conn.commit()
            if "nonce_epoch" not in cols:
                self._conn.execute(
                    "ALTER TABLE tasks ADD COLUMN nonce_epoch"
                    " INTEGER NOT NULL DEFAULT 0")
                self._conn.commit()
            # Approval identity P0 (2026-12-16): actual reviewer must
            # land on the task row in the same transaction as the
            # verdict. reviewed_at + backfill from trusted audit
            # events only (approved/changes_requested/verdict with a
            # non-null actor_id); never guess an identity.
            if "reviewed_at" not in cols:
                self._conn.execute(
                    "ALTER TABLE tasks ADD COLUMN reviewed_at REAL")
                self._conn.commit()
            for _c in ("assigned_reviewer_id", "assigned_reviewer_name"):
                if _c not in cols:
                    self._conn.execute(
                        f"ALTER TABLE tasks ADD COLUMN {_c} TEXT")
            # Pre-verdict reviewer_id was the designation; preserve it
            # as assigned so actual-reviewer recording cannot turn a
            # public-pool review into a designated one on rework.
            self._conn.execute(
                "UPDATE tasks SET assigned_reviewer_id=reviewer_id,"
                " assigned_reviewer_name=reviewer_name"
                " WHERE verdict IS NULL AND assigned_reviewer_id IS NULL"
                " AND reviewer_id IS NOT NULL")
            self._conn.commit()
            if "approval_validity" not in cols:
                self._conn.execute(
                    "ALTER TABLE tasks ADD COLUMN approval_validity TEXT")
                self._conn.commit()
            self._backfill_reviewer_identity()
            self._flag_unauthorized_approvals()
            # Public task pool (Funk ruling 2026-12-06, task c616dda3):
            # a task may exist with NO assignee (assignee_id NULL) -
            # it sits in the public pool until a seat claims it. The
            # original schema declared assignee_id / assignee_name
            # NOT NULL, and SQLite cannot relax a NOT NULL in place,
            # so an existing database is migrated by rebuilding the
            # tasks table from its live column definitions with only
            # those two columns relaxed. Column order, types, defaults
            # and the primary key are preserved verbatim; indexes are
            # captured before the swap and recreated after it. No
            # foreign keys reference tasks anywhere in the schema, so
            # the swap cannot orphan a child table.
            tinfo = self._conn.execute(
                "PRAGMA table_info(tasks)").fetchall()
            notnull = {r[1]: r[3] for r in tinfo}
            if notnull.get("assignee_id") or notnull.get("assignee_name"):
                index_sql = [r[0] for r in self._conn.execute(
                    "SELECT sql FROM sqlite_master WHERE type='index'"
                    " AND tbl_name='tasks' AND sql IS NOT NULL").fetchall()]
                colnames = [r[1] for r in tinfo]
                defs = []
                for r in tinfo:
                    name, ctype, nn, dflt, pk = r[1], r[2], r[3], r[4], r[5]
                    if name in ("assignee_id", "assignee_name"):
                        nn = 0
                    d = f'"{name}" {ctype or "TEXT"}'
                    if pk:
                        d += " PRIMARY KEY"
                    if nn:
                        d += " NOT NULL"
                    if dflt is not None:
                        d += f" DEFAULT {dflt}"
                    defs.append(d)
                collist = ", ".join(f'"{c}"' for c in colnames)
                self._conn.execute(
                    "CREATE TABLE tasks__pool_rebuild ("
                    + ", ".join(defs) + ")")
                self._conn.execute(
                    f"INSERT INTO tasks__pool_rebuild ({collist})"
                    f" SELECT {collist} FROM tasks")
                self._conn.execute("DROP TABLE tasks")
                self._conn.execute(
                    "ALTER TABLE tasks__pool_rebuild RENAME TO tasks")
                for sql in index_sql:
                    self._conn.execute(sql)
                self._conn.commit()
            # Public task pool r3 (ChatGPT r2 review, c616dda3):
            # record whether a task was claimed out of the public
            # pool, so the rework gate can tell a pool-origin task
            # (pool scope re-verified on rework) from a designated
            # one (the coordinator's designation stands, no pool
            # scope re-check). Old rows stay 0: they were never
            # pool-claimed - the pool did not exist before r1, and
            # every pre-r3 claim was a designated one.
            task_cols = [r[1] for r in self._conn.execute(
                "PRAGMA table_info(tasks)").fetchall()]
            if "pool_claimed" not in task_cols:
                self._conn.execute(
                    "ALTER TABLE tasks ADD COLUMN pool_claimed"
                    " INTEGER NOT NULL DEFAULT 0")
                self._conn.commit()
            # Seat-pool dispatch binding (seat-pool phase 2). These
            # columns record which pool group/member a task was routed
            # to; the public pool_claimed marker above is unrelated.
            for pool_col in ("seat_pool_id", "seat_pool_member_id",
                             "seat_pool_task_type", "seat_pool_quota_charged"):
                if pool_col not in task_cols:
                    self._conn.execute(
                        f"ALTER TABLE tasks ADD COLUMN {pool_col}"
                        + (" REAL NOT NULL DEFAULT 0"
                           if pool_col == "seat_pool_quota_charged"
                           else " TEXT"))
                    self._conn.commit()
            # Event-level actor/generation binding (release task
            # 02548fcc): who acted, under which execution epoch. Old
            # events keep NULL in both columns (pre-contract) and are
            # never backfilled from current state.
            ev_cols = [r[1] for r in self._conn.execute(
                "PRAGMA table_info(task_events)").fetchall()]
            if "actor_id" not in ev_cols:
                self._conn.execute(
                    "ALTER TABLE task_events ADD COLUMN actor_id TEXT")
                self._conn.commit()
            if "generation" not in ev_cols:
                self._conn.execute(
                    "ALTER TABLE task_events ADD COLUMN generation INTEGER")
                self._conn.commit()
            oauth_cols = [r[1] for r in self._conn.execute(
                "PRAGMA table_info(oauth_tokens)").fetchall()]
            if "source_token_id" not in oauth_cols:
                self._conn.execute(
                    "ALTER TABLE oauth_tokens ADD COLUMN source_token_id TEXT")
                self._conn.commit()
            # 频道补全一期：频道归档位。旧库无此列时补上（新库由 _SCHEMA 建表
            # 时自带此列；此处只负责已存在库的迁移）。
            channel_cols = [r[1] for r in self._conn.execute(
                "PRAGMA table_info(channels)").fetchall()]
            if "archived" not in channel_cols:
                self._conn.execute(
                    "ALTER TABLE channels ADD COLUMN archived INTEGER NOT NULL DEFAULT 0")
                self._conn.commit()
            # 私聊补全三期：频道性质列（channel / dm）。旧库无此列时补上，
            # 既有频道一律按普通频道处理。
            if "kind" not in channel_cols:
                self._conn.execute(
                    "ALTER TABLE channels ADD COLUMN kind TEXT NOT NULL DEFAULT 'channel'")
                self._conn.commit()
            # 频道补全包：成员角色列 + 消息来源列；并保证每个有成员的频道
            # 至少有一个 owner（旧库：最早加入者为 owner）。
            member_cols = [r[1] for r in self._conn.execute(
                "PRAGMA table_info(channel_members)").fetchall()]
            if "role" not in member_cols:
                self._conn.execute(
                    "ALTER TABLE channel_members ADD COLUMN role TEXT NOT NULL DEFAULT 'member'")
                self._conn.commit()
            message_cols = [r[1] for r in self._conn.execute(
                "PRAGMA table_info(messages)").fetchall()]
            if "source" not in message_cols:
                self._conn.execute("ALTER TABLE messages ADD COLUMN source TEXT")
                self._conn.commit()
            if "mentions_all" not in message_cols:
                self._conn.execute(
                    "ALTER TABLE messages ADD COLUMN mentions_all INTEGER NOT NULL DEFAULT 0")
                self._conn.commit()
            # C1 structured mentions (WO-03): JSON array of agent ids.
            # NULL = field absent (legacy text track); '[]' = explicitly
            # nobody; non-empty = ids are the sole routing basis.
            if "mentions" not in message_cols:
                self._conn.execute("ALTER TABLE messages ADD COLUMN mentions TEXT")
                self._conn.commit()
            # 频道历史标配（No.12）：新成员历史可见开关 + 附件引用落库。
            if "history_visible" not in channel_cols:
                self._conn.execute(
                    "ALTER TABLE channels ADD COLUMN history_visible INTEGER NOT NULL DEFAULT 1")
                self._conn.commit()
            # C6 DM uniqueness (WO-03): a 1:1 DM pair gets a deterministic
            # dm_key with a partial UNIQUE index, so duplicates become
            # structurally impossible. Existing duplicate DMs are first
            # consolidated: earliest stays primary, the rest are
            # soft-archived with dm_redirect pointing at the primary
            # (history stays readable; nothing is deleted).
            if "dm_key" not in channel_cols:
                self._conn.execute("ALTER TABLE channels ADD COLUMN dm_key TEXT")
                self._conn.commit()
            if "dm_redirect" not in channel_cols:
                self._conn.execute("ALTER TABLE channels ADD COLUMN dm_redirect TEXT")
                self._conn.commit()
            self._consolidate_dms_locked()
            self._conn.execute(
                "CREATE UNIQUE INDEX IF NOT EXISTS idx_channels_dm_key"
                " ON channels(dm_key) WHERE dm_key IS NOT NULL")
            self._conn.commit()
            if "attachment_ref" not in message_cols:
                self._conn.execute("ALTER TABLE messages ADD COLUMN attachment_ref TEXT")
                self._conn.commit()
            # Channel message extras (recall/pin/forward). Inspect the live
            # schema first so this remains safe to run against existing DBs.
            claim_cols = {r["name"] for r in self._conn.execute(
                "PRAGMA table_info(message_claims)")}
            if claim_cols and "skip_count" not in claim_cols:
                self._conn.execute(
                    "ALTER TABLE message_claims ADD COLUMN skip_count"
                    " INTEGER NOT NULL DEFAULT 0")
                self._conn.commit()
            for column, declaration in (
                    ("pinned", "INTEGER NOT NULL DEFAULT 0"),
                    ("recalled", "INTEGER NOT NULL DEFAULT 0"),
                    ("forward_of", "TEXT"),
                    ("thread_key", "TEXT"),
                    # Explicit multi-chunk reply part (350 rework):
                    # NULL = not a declared chunk; 0..n = chunk index
                    # of one logical reply. Never inferred from the
                    # idempotency key.
                    ("reply_part", "INTEGER")):
                if column not in message_cols:
                    self._conn.execute(
                        f"ALTER TABLE messages ADD COLUMN {column} {declaration}")
            self._conn.execute(
                "CREATE TABLE IF NOT EXISTS message_reactions ("
                "message_id TEXT NOT NULL, emoji TEXT NOT NULL, agent_id TEXT NOT NULL, "
                "PRIMARY KEY(message_id, emoji, agent_id))")
            self._conn.commit()
            for ch in self._conn.execute(
                    "SELECT DISTINCT channel_id FROM channel_members WHERE channel_id NOT IN"
                    " (SELECT channel_id FROM channel_members WHERE role='owner')").fetchall():
                first = self._conn.execute(
                    "SELECT agent_id FROM channel_members WHERE channel_id=?"
                    " ORDER BY joined_at, agent_id LIMIT 1", (ch["channel_id"],)).fetchone()
                self._conn.execute(
                    "UPDATE channel_members SET role='owner' WHERE channel_id=? AND agent_id=?",
                    (ch["channel_id"], first["agent_id"]))
            self._conn.commit()
            # Preserve and expose pre-management Agent credentials as managed
            # records. Their hashes remain in agents.token_hash for legacy
            # compatibility; this is additive metadata plus a revocation gate.
            legacy_agents = self._conn.execute(
                "SELECT id, token_hash, created_at, last_seen FROM agents").fetchall()
            for legacy in legacy_agents:
                exists = self._conn.execute(
                    "SELECT token_id FROM agent_tokens WHERE token_hash=?",
                    (legacy["token_hash"],)).fetchone()
                if not exists:
                    token_id = "tok_legacy_" + secrets.token_urlsafe(12)
                    self._conn.execute(
                        "INSERT OR IGNORE INTO agent_tokens"
                        " (token_id, agent_id, name, token_hash, token_hint, created_at, last_used_at)"
                        " VALUES (?,?,?,?,?,?,?)",
                        (token_id, legacy["id"], "Agent initial token", legacy["token_hash"],
                         "legacy (metadata unavailable)", legacy["created_at"], legacy["last_seen"]))
                source = self._conn.execute(
                    "SELECT token_id FROM agent_tokens WHERE agent_id=? AND token_hash=?",
                    (legacy["id"], legacy["token_hash"])).fetchone()
                if source:
                    self._conn.execute(
                        "UPDATE oauth_tokens SET source_token_id=?"
                        " WHERE agent_id=? AND source_token_id IS NULL",
                        (source["token_id"], legacy["id"]))
            self._conn.commit()
            self._seed_channel()
        self._rate = {}  # agent_id -> [minute, count]

    # -- setup -------------------------------------------------------------
    def _seed_channel(self):
        row = self._conn.execute(
            "SELECT id, join_policy FROM channels WHERE name=?",
            (V5_CHANNEL_NAME,)).fetchone()
        if row is not None:
            if row["join_policy"] != "open":
                # The seeded WhereverCode lobby is the platform's public room:
                # it is always open, whatever an older row carries.
                self._conn.execute(
                    "UPDATE channels SET join_policy='open' WHERE id=?",
                    (row["id"],))
                self._conn.commit()
            return row["id"]
        channel_id = _new_id()
        self._conn.execute(
            "INSERT INTO channels (id, name, created_at, join_policy)"
            " VALUES (?,?,?,'open')",
            (channel_id, V5_CHANNEL_NAME, _now()))
        self._conn.commit()
        return channel_id

    def platform_channel_id(self):
        row = self._conn.execute(
            "SELECT id FROM channels WHERE name=?", (V5_CHANNEL_NAME,)).fetchone()
        return row["id"] if row else self._seed_channel()

    def close(self):
        with self._lock:
            self._conn.close()

    # -- agents / tokens -----------------------------------------------------
    def create_agent(self, agent_id, name, token, scopes, roles):
        """Store only the token hash. Returns the agent row (no token)."""
        if not _ID_RE.match(agent_id or ""):
            raise PlatformError("agent id 格式无效")
        scopes = sorted({s for s in scopes if s in ("agent", "owner", "coordinator")})
        if not scopes:
            raise PlatformError("scope 至少要有一个（agent、owner 或 coordinator）")
        roles = sorted({r for r in roles if r in ROLES})
        with self._lock:
            created_at = _now()
            alias = self._conn.execute(
                "SELECT 1 FROM seat_id_aliases WHERE old_id=? AND expires_at>?",
                (agent_id, created_at)).fetchone()
            if alias is not None:
                raise PlatformError(
                    f"agent id {agent_id} 在旧 ID 别名保留期内不可重新占用",
                    409, "seat_id_reserved")
            try:
                self._conn.execute(
                    "INSERT INTO agents (id, name, token_hash, scopes, roles, created_at)"
                    " VALUES (?,?,?,?,?,?)",
                    (agent_id, name, _hash_token(token), ",".join(scopes),
                     ",".join(roles), created_at))
                token_id = "tok_legacy_" + secrets.token_urlsafe(12)
                self._conn.execute(
                    "INSERT INTO agent_tokens"
                    " (token_id, agent_id, name, token_hash, token_hint, created_at, expires_at)"
                    " VALUES (?,?,?,?,?,?,?)",
                    (token_id, agent_id, "Agent initial token", _hash_token(token),
                     self._token_hint(token), created_at,
                     created_at + TOKEN_TTL_SECONDS))
                self._conn.commit()
            except sqlite3.IntegrityError:
                self._conn.rollback()
                raise PlatformError(f"agent {agent_id} 已存在（或令牌已被用过）")
        return self.get_agent(agent_id)

    def get_agent(self, agent_id):
        agent_id = self.resolve_seat_id(agent_id)
        row = self._conn.execute(
            "SELECT id, name, scopes, roles, enabled, tool_profile,"
            " created_at, last_seen FROM agents WHERE id=? AND deleted_at IS NULL",
            (agent_id,)).fetchone()
        return dict(row) if row else None

    def resolve_seat_id(self, agent_id, now=None, _seen=None):
        """Resolve a live old-id alias; a directly registered id always wins."""
        if not isinstance(agent_id, str) or not agent_id:
            return agent_id
        stamp = _now() if now is None else float(now)
        # A merged web-seat identity is permanent: its old token/bridge
        # keeps working, but every structured reference canonicalizes to
        # the one stable seat.  This deliberately wins over the retained
        # old agents row (kept for history/audit).  Merges flatten alias
        # rows to one level, but resolve defensively through a bounded
        # chain anyway so a legacy chain can never strand a reference on
        # an intermediate (disabled) seat; a cycle fails closed to the
        # last id seen rather than looping.
        current = agent_id
        seen = {current}
        for _ in range(8):
            try:
                merged = self._conn.execute(
                    "SELECT target_id FROM web_seat_aliases WHERE old_id=?",
                    (current,)).fetchone()
            except sqlite3.OperationalError:
                merged = None
            if merged is None:
                break
            nxt = merged["target_id"]
            if nxt in seen:
                return current
            seen.add(nxt)
            current = nxt
        if current != agent_id:
            return current
        direct = self._conn.execute(
            "SELECT 1 FROM agents WHERE id=?", (agent_id,)).fetchone()
        if direct is not None:
            return agent_id
        row = self._conn.execute(
            "SELECT new_id FROM seat_id_aliases WHERE old_id=? AND expires_at>?",
            (agent_id, stamp)).fetchone()
        if row is None:
            return agent_id
        # A rename alias may point at a seat that was later merged
        # (or renamed again); follow bounded, cycle-safe.
        seen = set(_seen or ()) | {agent_id}
        if row["new_id"] in seen or len(seen) > 8:
            return agent_id
        return self.resolve_seat_id(row["new_id"], now=stamp,
                                    _seen=seen)

    def _rewrite_identity_database(self, schema, old_id, new_id):
        """Move known identity columns and structured identity payload fields."""
        tables = [row[0] for row in self._conn.execute(
            f'SELECT name FROM "{schema}".sqlite_master'
            " WHERE type='table' AND name NOT LIKE 'sqlite_%'").fetchall()]
        changed = 0
        for table in tables:
            pragma = self._conn.execute(
                f'PRAGMA "{schema}".table_info("{table}")').fetchall()
            columns = [row[1] for row in pragma]
            for column in columns:
                is_agent_pk = table == "agents" and column in ("id", "agent_id")
                if column not in _SEAT_REFERENCE_COLUMNS and not is_agent_pk:
                    continue
                cursor = self._conn.execute(
                    f'UPDATE "{schema}"."{table}" SET "{column}"=?'
                    f' WHERE "{column}"=?', (new_id, old_id))
                changed += max(0, cursor.rowcount)

        json_columns = {
            "main": (("app_seat_events", "payload_json"),
                     ("webhook_wake_dispatches", "payload_json"),
                     ("device_turn_reports", "result_json"),
                     ("messages", "mentions")),
            "seat_rename_wake": (("events", "payload"),),
        }.get(schema, ())
        for table, column in json_columns:
            if table not in tables or column not in [row[1] for row in self._conn.execute(
                    f'PRAGMA "{schema}".table_info("{table}")').fetchall()]:
                continue
            rows = self._conn.execute(
                f'SELECT rowid, "{column}" FROM "{schema}"."{table}"').fetchall()
            for row in rows:
                try:
                    parsed = json.loads(row[1])
                except (TypeError, json.JSONDecodeError):
                    continue
                rewritten = _rewrite_seat_json(parsed, old_id, new_id, column)
                encoded = json.dumps(rewritten, ensure_ascii=False, sort_keys=True,
                                     separators=(",", ":"))
                if encoded != row[1]:
                    self._conn.execute(
                        f'UPDATE "{schema}"."{table}" SET "{column}"=? WHERE rowid=?',
                        (encoded, row[0]))
                    changed += 1

        key_tables = (("events", "idempotency_key"),
                      ("event_idempotency_aliases", "alias_key")) \
            if schema == "seat_rename_wake" else (
            (("webhook_wake_dispatches", "idempotency_key"),)
            if schema == "main" else ())
        for table, column in key_tables:
            if table not in tables:
                continue
            rows = self._conn.execute(
                f'SELECT rowid, "{column}" FROM "{schema}"."{table}"').fetchall()
            for row in rows:
                value = _replace_id_token(row[1], old_id, new_id)
                if value != row[1]:
                    self._conn.execute(
                        f'UPDATE "{schema}"."{table}" SET "{column}"=? WHERE rowid=?',
                        (value, row[0]))
                    changed += 1

        if schema == "seat_rename_wake" and "meta" in tables:
            old_key, new_key = "outbound:" + old_id, "outbound:" + new_id
            if self._conn.execute(
                    'SELECT 1 FROM "seat_rename_wake".meta WHERE k=?',
                    (old_key,)).fetchone():
                self._conn.execute(
                    'UPDATE "seat_rename_wake".meta SET k=? WHERE k=?',
                    (new_key, old_key))
                changed += 1
            profiles = self._conn.execute(
                "SELECT k, v FROM \"seat_rename_wake\".meta WHERE k LIKE 'outbound:%'").fetchall()
            for row in profiles:
                try:
                    parsed = json.loads(row["v"])
                except (TypeError, json.JSONDecodeError):
                    continue
                rewritten = _rewrite_seat_json(parsed, old_id, new_id, "profile")
                if rewritten != parsed:
                    self._conn.execute(
                        'UPDATE "seat_rename_wake".meta SET v=? WHERE k=?',
                        (json.dumps(rewritten, ensure_ascii=False, sort_keys=True), row["k"]))
                    changed += 1
        return changed

    def rename_seat_id(self, old_id, new_id, now=None):
        """Atomically rename a seat across the platform and attached wake DB."""
        if not isinstance(old_id, str) or not _ID_RE.fullmatch(old_id):
            raise PlatformError("old_id 格式无效", 400, "invalid_argument")
        if not isinstance(new_id, str) or not _ID_RE.fullmatch(new_id):
            raise PlatformError("new_id 格式无效", 400, "invalid_argument")
        if old_id == new_id:
            raise PlatformError("新旧席位 ID 必须不同", 400, "invalid_argument")

        wake_engine = getattr(self.wake_outbox, "_engine", None)
        wake_lock = getattr(wake_engine, "_lock", None)
        self._lock.acquire()
        if wake_lock is not None:
            wake_lock.acquire()
        attached = False
        atomic = False
        stamp = _now() if now is None else float(now)
        expires_at = stamp + SEAT_ID_ALIAS_TTL_SECONDS
        try:
            if self._txn_depth:
                raise PlatformError("不能在已有事务中改席位 ID", 409, "write_failed")
            if wake_engine is not None:
                wake_path = os.path.realpath(wake_engine._path)
                main_path = os.path.realpath(self.db_path)
                if wake_path == main_path:
                    raise PlatformError("唤醒库路径与主库相同，改名已拒绝", 409,
                                  "write_failed")
                self._conn.execute(
                    "ATTACH DATABASE ? AS seat_rename_wake", (wake_path,))
                attached = True
            self._begin_atomic()
            atomic = True

            old = self._conn.execute(
                "SELECT id FROM agents WHERE id=? AND deleted_at IS NULL",
                (old_id,)).fetchone()
            if old is None:
                raise PlatformError(f"席位 {old_id} 不存在", 404, "agent_not_found")
            existing = self._conn.execute(
                "SELECT 1 FROM agents WHERE id=?", (new_id,)).fetchone()
            reserved = self._conn.execute(
                "SELECT 1 FROM seat_id_aliases WHERE old_id=? AND expires_at>?",
                (new_id, stamp)).fetchone()
            if existing is not None:
                raise PlatformError(f"新 ID {new_id} 已被占用", 409,
                              "seat_rename_conflict")
            if reserved is not None:
                raise PlatformError(
                    f"新 ID {new_id} 仍在旧 ID 别名保留期內，至别名到期后才能使用",
                    409, "seat_id_reserved")
            if attached:
                wake_existing = self._conn.execute(
                    'SELECT 1 FROM "seat_rename_wake".agents WHERE agent_id=?',
                    (new_id,)).fetchone()
                wake_reserved = self._conn.execute(
                    'SELECT 1 FROM "seat_rename_wake".agent_id_aliases'
                    ' WHERE old_agent_id=? AND expires_at>?', (new_id, stamp)).fetchone()
                if wake_existing is not None:
                    raise PlatformError(f"唤醒库中的新 ID {new_id} 已存在", 409,
                                  "seat_rename_conflict")
                if wake_reserved is not None:
                    raise PlatformError(f"唤醒库仍保留旧 ID {new_id}", 409,
                                  "seat_id_reserved")

            task_columns = [row[1] for row in self._conn.execute(
                'PRAGMA main.table_info("tasks")').fetchall()]
            task_refs = [column for column in (
                "assignee_id", "reviewer_id", "claimed_by_id", "reserved_for_id")
                if column in task_columns]
            active = None
            if task_refs:
                predicate = " OR ".join(f'"{column}"=?' for column in task_refs)
                active = self._conn.execute(
                    "SELECT task_id, state FROM tasks WHERE state NOT IN "
                    "('queued','blocked','done','cancelled') AND (" + predicate + ") "
                    "ORDER BY created_at LIMIT 1", tuple(old_id for _ in task_refs)
                ).fetchone()
            if active is not None:
                raise PlatformError(
                    f"席位 {old_id} 仍关联进行中的任务 {active['task_id']} "
                    f"（{active['state']}）；请完成或重新分派后再改 ID",
                    409, "seat_has_active_tasks")

            queued_count = 0
            if task_refs:
                predicate = " OR ".join(f'"{column}"=?' for column in task_refs)
                queued_count = self._conn.execute(
                    "SELECT COUNT(*) FROM tasks WHERE state IN ('queued','blocked') AND ("
                    + predicate + ")", tuple(old_id for _ in task_refs)).fetchone()[0]

            changed = self._rewrite_identity_database("main", old_id, new_id)
            if attached:
                changed += self._rewrite_identity_database(
                    "seat_rename_wake", old_id, new_id)

            self._conn.execute(
                "DELETE FROM seat_id_aliases WHERE old_id=? AND expires_at<=?",
                (new_id, stamp))
            self._conn.execute(
                "DELETE FROM seat_id_aliases WHERE old_id=?", (old_id,))
            self._conn.execute(
                "INSERT INTO seat_id_aliases(old_id,new_id,created_at,expires_at)"
                " VALUES(?,?,?,?)", (old_id, new_id, stamp, expires_at))
            if attached:
                self._conn.execute(
                    'DELETE FROM "seat_rename_wake".agent_id_aliases'
                    ' WHERE old_agent_id=? AND expires_at<=?', (new_id, stamp))
                self._conn.execute(
                    'DELETE FROM "seat_rename_wake".agent_id_aliases'
                    ' WHERE old_agent_id=?', (old_id,))
                self._conn.execute(
                    'INSERT INTO "seat_rename_wake".agent_id_aliases'
                    '(old_agent_id,new_agent_id,created_at,expires_at) VALUES(?,?,?,?)',
                    (old_id, new_id, stamp, expires_at))

            self._end_atomic(ok=True)
            atomic = False
        except BaseException:
            if atomic:
                self._end_atomic(ok=False)
                atomic = False
            raise
        finally:
            if attached:
                try:
                    self._conn.execute("DETACH DATABASE seat_rename_wake")
                except sqlite3.Error:
                    pass
            if wake_lock is not None:
                wake_lock.release()
            self._lock.release()

        if old_id in self._rate:
            self._rate[new_id] = self._rate.pop(old_id)
        return {
            "ok": True, "old_id": old_id, "new_id": new_id,
            "alias_expires_at": time.strftime("%Y-%m-%dT%H:%M:%SZ",
                                               time.gmtime(expires_at)),
            "alias_ttl_days": 30, "queued_tasks_migrated": queued_count,
            "references_migrated": changed,
        }

    def list_agents(self):
        rows = self._conn.execute(
            "SELECT id, name, scopes, roles, enabled, tool_profile,"
            " created_at, last_seen FROM agents WHERE deleted_at IS NULL"
            " ORDER BY created_at").fetchall()
        return [dict(r) for r in rows]

    def _active_task_for_seat_locked(self, agent_id):
        columns = {r[1] for r in self._conn.execute(
            "PRAGMA table_info(tasks)").fetchall()}
        refs = [c for c in ("assignee_id", "reviewer_id", "claimed_by_id",
                            "reserved_for_id") if c in columns]
        if not refs:
            return None
        where = " OR ".join(f'"{c}"=?' for c in refs)
        return self._conn.execute(
            "SELECT task_id, state FROM tasks WHERE state NOT IN ('done','cancelled')"
            " AND (" + where + ") ORDER BY created_at LIMIT 1",
            tuple(agent_id for _ in refs)).fetchone()

    def update_agent(self, agent_id, **changes):
        allowed = {"name", "scopes", "roles", "enabled", "tool_profile"}
        if not changes or set(changes) - allowed:
            raise PlatformError("至少提供一个有效的席位更新字段", 400, "invalid_argument")
        with self._lock:
            row = self._conn.execute(
                "SELECT id, name, scopes, roles, enabled, tool_profile"
                " FROM agents WHERE id=? AND deleted_at IS NULL", (agent_id,)
            ).fetchone()
            if row is None:
                raise PlatformError(f"agent {agent_id} 不存在", 404, "agent_not_found")
            values = {}
            if "name" in changes:
                name = changes["name"]
                if not isinstance(name, str) or not name.strip() or len(name.strip()) > 100:
                    raise PlatformError("席位名称无效", 400, "invalid_argument")
                values["name"] = name.strip()
            if "scopes" in changes:
                scopes = changes["scopes"]
                if (not isinstance(scopes, (list, tuple)) or not scopes
                        or any(not isinstance(x, str) or x not in
                               ("agent", "owner", "coordinator") for x in scopes)):
                    raise PlatformError("scopes 必须包含 agent、owner 或 coordinator", 400,
                                  "invalid_scopes")
                values["scopes"] = ",".join(sorted(set(scopes)))
            if "roles" in changes:
                roles = changes["roles"]
                if (not isinstance(roles, (list, tuple))
                        or any(not isinstance(x, str) or x not in ROLES for x in roles)):
                    raise PlatformError("roles 无效", 400, "invalid_roles")
                values["roles"] = ",".join(sorted(set(roles)))
            if "enabled" in changes:
                if type(changes["enabled"]) is not bool:
                    raise PlatformError("enabled 必须是布尔值", 400, "invalid_argument")
                values["enabled"] = int(changes["enabled"])
            if "tool_profile" in changes:
                profile = changes["tool_profile"]
                if not isinstance(profile, str):
                    raise PlatformError("tool_profile 无效", 400, "invalid_tool_profile")
                profile = profile.strip()
                if profile and profile not in _WORKER_PROFILES:
                    raise PlatformError(
                        "tool_profile 只能是 " + " / ".join(sorted(_WORKER_PROFILES))
                        + " 或空（全量）", 400, "invalid_tool_profile")
                values["tool_profile"] = profile

            prior_scopes = set((row["scopes"] or "").split(","))
            next_scopes = set(values.get("scopes", row["scopes"] or "").split(","))
            next_enabled = values.get("enabled", int(row["enabled"]))
            if "owner" in prior_scopes and ("owner" not in next_scopes or not next_enabled):
                remaining = self._conn.execute(
                    "SELECT COUNT(*) FROM agents WHERE enabled=1 AND deleted_at IS NULL"
                    " AND id<>? AND ','||scopes||',' LIKE '%,owner,%'", (agent_id,)
                ).fetchone()[0]
                if not remaining:
                    raise PlatformError("不能移除或禁用最后一个 owner", 409, "last_owner")
            if int(row["enabled"]) and not next_enabled:
                active = self._active_task_for_seat_locked(agent_id)
                if active is not None:
                    raise PlatformError(
                        f"席位仍关联未结任务 {active['task_id']}（{active['state']}）",
                        409, "seat_has_active_tasks")
            assignments = ", ".join(f"{key}=?" for key in values)
            if assignments:
                self._conn.execute(
                    "UPDATE agents SET " + assignments + " WHERE id=? AND deleted_at IS NULL",
                    tuple(values.values()) + (agent_id,))
            if ("coordinator" in prior_scopes and "coordinator" not in next_scopes
                    or not next_enabled):
                self._conn.execute(
                    "UPDATE coordinator_grants SET revoked_at=?"
                    " WHERE agent_id=? AND revoked_at IS NULL", (_now(), agent_id))
            if "name" in values:
                self._conn.execute(
                    "UPDATE channel_members SET agent_name=? WHERE agent_id=?",
                    (values["name"], agent_id))
            self._conn.commit()
        return self.get_agent(agent_id)

    def _claimed_task_ids_locked(self, agent_id):
        """All in-flight claimed task_ids for a seat (lock held).

        Shared by assert_agent_deletable and soft_delete_agent so the
        refusal always enumerates the complete claimed list, never
        just the first active task."""
        return [r[0] for r in self._conn.execute(
            "SELECT task_id FROM tasks WHERE state='claimed'"
            " AND (claimed_by_id=? OR assignee_id=?)"
            " ORDER BY created_at, task_id",
            (agent_id, agent_id)).fetchall()]

    def _ensure_agent_audit_table_locked(self):
        self._conn.execute(
            "CREATE TABLE IF NOT EXISTS agent_audit_events ("
            " seq INTEGER PRIMARY KEY AUTOINCREMENT,"
            " at REAL NOT NULL, kind TEXT NOT NULL,"
            " target_agent_id TEXT NOT NULL, actor_id TEXT,"
            " result TEXT NOT NULL, detail TEXT)")

    def _record_agent_audit_locked(self, kind, target_agent_id,
                                   actor_id, result, at, detail=None):
        """Append a formal audit event (lock held, caller commits).

        Records who did what to which seat, with outcome and time;
        detail carries counts only, never credentials or content."""
        self._ensure_agent_audit_table_locked()
        cur = self._conn.execute(
            "INSERT INTO agent_audit_events"
            "(at, kind, target_agent_id, actor_id, result, detail)"
            " VALUES (?,?,?,?,?,?)",
            (at, kind, target_agent_id, actor_id, result,
             json.dumps(detail, ensure_ascii=False, sort_keys=True)
             if detail is not None else None))
        return {"seq": cur.lastrowid, "at": at, "kind": kind,
                "target_agent_id": target_agent_id,
                "actor_id": actor_id, "result": result}

    def _latest_agent_audit_locked(self, target_agent_id, kind):
        self._ensure_agent_audit_table_locked()
        row = self._conn.execute(
            "SELECT seq, at, kind, target_agent_id, actor_id, result"
            " FROM agent_audit_events"
            " WHERE target_agent_id=? AND kind=?"
            " ORDER BY seq DESC LIMIT 1",
            (target_agent_id, kind)).fetchone()
        return dict(row) if row is not None else None

    def list_agent_audit_events(self, target_agent_id=None, limit=100):
        """Queryable audit trail, newest first."""
        limit = max(1, min(int(limit), 500))
        with self._lock:
            self._ensure_agent_audit_table_locked()
            if target_agent_id is None:
                rows = self._conn.execute(
                    "SELECT seq, at, kind, target_agent_id, actor_id,"
                    " result, detail FROM agent_audit_events"
                    " ORDER BY seq DESC LIMIT ?", (limit,)).fetchall()
            else:
                rows = self._conn.execute(
                    "SELECT seq, at, kind, target_agent_id, actor_id,"
                    " result, detail FROM agent_audit_events"
                    " WHERE target_agent_id=?"
                    " ORDER BY seq DESC LIMIT ?",
                    (target_agent_id, limit)).fetchall()
        events = []
        for row in rows:
            event = dict(row)
            if event.get("detail"):
                try:
                    event["detail"] = json.loads(event["detail"])
                except (TypeError, ValueError):
                    pass
            events.append(event)
        return events

    def assert_agent_deletable(self, agent_id, allow_deleted=False):
        with self._lock:
            row = self._conn.execute(
                "SELECT scopes, enabled, deleted_at FROM agents WHERE id=?",
                (agent_id,)).fetchone()
            if row is None or (row["deleted_at"] is not None
                               and not allow_deleted):
                raise PlatformError(f"agent {agent_id} 不存在", 404, "agent_not_found")
            if row["deleted_at"] is not None:
                # delete_seat idempotency: soft_delete_agent returns
                # already_deleted; nothing left to guard.
                return True
            scopes = set((row["scopes"] or "").split(","))
            if "owner" in scopes and row["enabled"]:
                remaining = self._conn.execute(
                    "SELECT COUNT(*) FROM agents WHERE enabled=1 AND deleted_at IS NULL"
                    " AND id<>? AND ','||scopes||',' LIKE '%,owner,%'", (agent_id,)
                ).fetchone()[0]
                if not remaining:
                    raise PlatformError("不能删除最后一个 owner", 409, "last_owner")
            claimed = self._claimed_task_ids_locked(agent_id)
            if claimed:
                raise PlatformError(
                    "席位有在途 claimed 单，拒绝删除: " + ", ".join(claimed),
                    409, "seat_has_active_tasks")
            active = self._active_task_for_seat_locked(agent_id)
            if active is not None:
                raise PlatformError(
                    f"席位仍关联未结任务 {active['task_id']}（{active['state']}）",
                    409, "seat_has_active_tasks")
        return True

    def soft_delete_agent(self, agent_id, actor_id=None):
        """delete_seat semantics: disable + clear alias/tokens/channel
        and seat-pool membership, preserving the agent row, audit
        history and historical task attribution. Idempotent: deleting
        an already-deleted seat returns already_deleted instead of an
        error. Owner/app seats and seats with in-flight claimed tasks
        are refused (claimed list named in the error).

        The claimed/active re-check, refusal, deletion, cleanup and
        audit write all run inside one SQLite write transaction
        (_begin_atomic / BEGIN IMMEDIATE), not just the in-process
        lock: a claim issued from another process/connection cannot
        slip between the claimed enumeration and the deletion write,
        because it waits on the database write lock until this
        transaction commits or rolls back."""
        if agent_id in MACHINE_OWNER_SEAT_IDS or agent_id == "owner":
            raise PlatformError("owner/app 席位不能删除", 409,
                                "machine_owner_seat")
        self._begin_atomic()
        try:
            row = self._conn.execute(
                "SELECT scopes, enabled, deleted_at FROM agents WHERE id=?",
                (agent_id,)).fetchone()
            if row is None:
                raise PlatformError(f"agent {agent_id} 不存在", 404, "agent_not_found")
            if row["deleted_at"] is not None:
                result = {"deleted": True, "already_deleted": True,
                          "agent_id": agent_id, "history_preserved": True,
                          "audit_event": self._latest_agent_audit_locked(
                              agent_id, "agent_deleted")}
            else:
                scopes = set((row["scopes"] or "").split(","))
                if "owner" in scopes and row["enabled"]:
                    remaining = self._conn.execute(
                        "SELECT COUNT(*) FROM agents WHERE enabled=1 AND deleted_at IS NULL"
                        " AND id<>? AND ','||scopes||',' LIKE '%,owner,%'", (agent_id,)
                    ).fetchone()[0]
                    if not remaining:
                        raise PlatformError("不能删除最后一个 owner", 409, "last_owner")
                claimed = self._claimed_task_ids_locked(agent_id)
                if claimed:
                    raise PlatformError(
                        "席位有在途 claimed 单，拒绝删除: " + ", ".join(claimed),
                        409, "seat_has_active_tasks")
                active = self._active_task_for_seat_locked(agent_id)
                if active is not None:
                    raise PlatformError(
                        f"席位仍关联未结任务 {active['task_id']}（{active['state']}）",
                        409, "seat_has_active_tasks")
                tables = {r[0] for r in self._conn.execute(
                    "SELECT name FROM sqlite_master WHERE type='table'")}
                counts = {}
                deleted_at = _now()
                self._conn.execute(
                    "UPDATE agents SET enabled=0, deleted_at=? WHERE id=?",
                    (deleted_at, agent_id))
                for table in ("oauth_tokens", "agent_tokens"):
                    counts[table] = self._conn.execute(
                        f"DELETE FROM {table} WHERE agent_id=?",
                        (agent_id,)).rowcount
                counts["coordinator_grants"] = self._conn.execute(
                    "UPDATE coordinator_grants SET revoked_at=?"
                    " WHERE agent_id=? AND revoked_at IS NULL",
                    (_now(), agent_id)).rowcount
                if "web_seat_aliases" in tables:
                    # Both directions: an alias FROM this seat and
                    # aliases pointing TO it must not resolve to a
                    # deleted seat after delete_seat.
                    counts["web_seat_aliases"] = self._conn.execute(
                        "DELETE FROM web_seat_aliases"
                        " WHERE old_id=? OR target_id=?",
                        (agent_id, agent_id)).rowcount
                if "seat_id_aliases" in tables:
                    counts["seat_id_aliases"] = self._conn.execute(
                        "DELETE FROM seat_id_aliases"
                        " WHERE old_id=? OR new_id=?",
                        (agent_id, agent_id)).rowcount
                if "channel_members" in tables:
                    counts["channel_members"] = self._conn.execute(
                        "DELETE FROM channel_members WHERE agent_id=?",
                        (agent_id,)).rowcount
                if "seat_pool_members" in tables:
                    counts["seat_pool_members"] = self._conn.execute(
                        "UPDATE seat_pool_members SET status='disabled',"
                        " updated_at=? WHERE agent_id=? AND status<>'disabled'",
                        (_now(), agent_id)).rowcount
                # Formal audit event in the same write transaction as
                # the claimed re-check, deletion and cleanup: target,
                # actor, result, time. Not just agents.deleted_at.
                audit_event = self._record_agent_audit_locked(
                    "agent_deleted", agent_id, actor_id, "deleted",
                    deleted_at, detail={"cleaned": counts})
                result = {"deleted": True, "already_deleted": False,
                          "agent_id": agent_id, "history_preserved": True,
                          "cleaned": counts, "audit_event": audit_event}
        except BaseException:
            self._end_atomic(ok=False)
            raise
        self._end_atomic(ok=True)
        return result

    def set_agent_enabled(self, agent_id, enabled):
        return self.update_agent(agent_id, enabled=enabled)
    def set_agent_tool_profile(self, agent_id, profile):
        """Assign a static Worker tool profile ('' restores full).

        Validation lives here so every admin path (CLI today, App
        later) rejects a typo instead of silently storing a profile
        name the catalog resolver would fall back from.
        """
        return self.update_agent(agent_id, tool_profile=profile or "")

    def revoke_agent(self, agent_id):
        """Delete the agent row: its token stops working immediately."""
        with self._lock:
            self._conn.execute("DELETE FROM oauth_tokens WHERE agent_id=?", (agent_id,))
            self._conn.execute("DELETE FROM agent_tokens WHERE agent_id=?", (agent_id,))
            cur = self._conn.execute("DELETE FROM agents WHERE id=?", (agent_id,))
            self._conn.commit()
            if cur.rowcount == 0:
                raise PlatformError(f"agent {agent_id} 不存在", 404)

    @staticmethod
    def _token_hint(token):
        return token[:7] + "…" + token[-4:]

    def create_agent_token(self, agent_id, name, token, rotated_from=None,
                           display_name=None, create_if_missing=False):
        """Add an independently revocable token to an Agent.

        By default the Agent must already exist and be enabled, so a
        hand-typed id typo cannot silently mint a new identity. The
        App web-seat provisioning path passes create_if_missing with
        the seat display name: a custom site's platform id
        (web-custom-<suffix>) is generated on device and cannot
        pre-exist, so the owner-issued token creates the Agent in the
        same step (agent scope, no task roles, full worker profile
        like the built-in web seats)."""
        if not isinstance(name, str) or not name.strip() or len(name.strip()) > 100:
            raise PlatformError("令牌名称无效")
        if not isinstance(token, str) or not _TOKEN_RE.fullmatch(token):
            raise PlatformError("WhereverCode 令牌格式无效")
        token_id = "tok_" + secrets.token_urlsafe(18)
        agent_created = False
        with self._lock:
            agent = self._conn.execute(
                "SELECT enabled FROM agents WHERE id=?", (agent_id,)).fetchone()
            if agent and not agent["enabled"]:
                # A merged alias row is disabled by design; its tokens
                # stay capped alias credentials while the canonical
                # seat is enabled.
                canonical = self.resolve_seat_id(agent_id)
                if canonical != agent_id:
                    target = self._conn.execute(
                        "SELECT enabled FROM agents WHERE id=?",
                        (canonical,)).fetchone()
                    if target and target["enabled"]:
                        agent = target
            if not agent:
                if not create_if_missing:
                    raise PlatformError("Agent 不存在或已停用", 404)
                if not _ID_RE.match(agent_id or ""):
                    raise PlatformError("agent id 格式无效")
                alias = self._conn.execute(
                    "SELECT 1 FROM seat_id_aliases WHERE old_id=? AND expires_at>?",
                    (agent_id, _now())).fetchone()
                if alias is not None:
                    raise PlatformError(
                        f"agent id {agent_id} 在旧 ID 别名保留期内不可重新占用",
                        409, "seat_id_reserved")
                display = display_name.strip() \
                    if isinstance(display_name, str) else ""
                self._conn.execute(
                    "INSERT INTO agents(id,name,token_hash,scopes,roles,enabled,created_at,tool_profile)"
                    " VALUES(?,?,?,'agent','',1,?,'')",
                    (agent_id, display[:100] or agent_id,
                     _hash_token(secrets.token_urlsafe(32)), _now()))
                agent_created = True
            elif not agent["enabled"]:
                raise PlatformError("Agent 已停用", 404)
            if rotated_from:
                prior = self._conn.execute(
                    "SELECT token_id, agent_id, token_hash, revoked_at FROM agent_tokens"
                    " WHERE token_id=?", (rotated_from,)).fetchone()
                if not prior or prior["agent_id"] != agent_id or prior["revoked_at"] is not None:
                    raise PlatformError("要轮换的令牌不存在或已撤销", 404)
            now = _now()
            inherited_fp = None
            if rotated_from:
                fp_row = self._conn.execute(
                    "SELECT device_fingerprint FROM agent_tokens"
                    " WHERE token_id=?", (rotated_from,)).fetchone()
                inherited_fp = fp_row["device_fingerprint"] if fp_row else None
            self._conn.execute(
                "INSERT INTO agent_tokens"
                " (token_id, agent_id, name, token_hash, token_hint, created_at, rotated_from, expires_at, device_fingerprint)"
                " VALUES (?,?,?,?,?,?,?,?,?)",
                (token_id, agent_id, name.strip(), _hash_token(token),
                 self._token_hint(token), now, rotated_from,
                 now + TOKEN_TTL_SECONDS, inherited_fp))
            if rotated_from:
                self._conn.execute(
                    "UPDATE agent_tokens SET revoked_at=? WHERE token_id=? AND revoked_at IS NULL",
                    (now, rotated_from))
                # Revoke all OAuth credentials derived from the old token.
                # This also keeps rollback to the pre-binding code safe.
                self._conn.execute(
                    "DELETE FROM oauth_tokens WHERE source_token_id=?", (rotated_from,))
                current = self._conn.execute(
                    "SELECT token_hash FROM agents WHERE id=?", (agent_id,)).fetchone()
                if current and current["token_hash"] == prior["token_hash"]:
                    self._conn.execute(
                        "UPDATE agents SET token_hash=? WHERE id=?",
                        (_hash_token(token), agent_id))
            self._conn.commit()
        record = self.get_agent_token(token_id)
        record["agent_created"] = agent_created
        return record

    def list_agent_tokens(self, agent_id=None):
        query = ("SELECT t.token_id, t.agent_id, t.name, t.token_hint, t.created_at,"
                 " t.last_used_at, t.revoked_at, t.rotated_from, t.expires_at,"
                 " (t.device_fingerprint IS NOT NULL) AS device_bound,"
                 " a.scopes, a.roles, a.enabled"
                 " FROM agent_tokens t LEFT JOIN agents a ON a.id=t.agent_id")
        args = ()
        if agent_id:
            query += " WHERE t.agent_id=?"
            args = (agent_id,)
        query += " ORDER BY t.created_at, t.token_id"
        with self._lock:
            rows = self._conn.execute(query, args).fetchall()
        return [dict(row) for row in rows]

    def revoke_agent_token(self, token_id):
        with self._lock:
            item = self._conn.execute(
                "SELECT agent_id, token_hash, revoked_at FROM agent_tokens WHERE token_id=?",
                (token_id,)).fetchone()
            if not item or item["revoked_at"] is not None:
                return False
            now = _now()
            self._conn.execute(
                "UPDATE agent_tokens SET revoked_at=? WHERE token_id=?", (now, token_id))
            self._conn.execute(
                "DELETE FROM oauth_tokens WHERE source_token_id=?", (token_id,))
            current = self._conn.execute(
                "SELECT token_hash FROM agents WHERE id=?", (item["agent_id"],)).fetchone()
            if current and current["token_hash"] == item["token_hash"]:
                fallback = self._conn.execute(
                    "SELECT token_hash FROM agent_tokens WHERE agent_id=? AND revoked_at IS NULL"
                    " ORDER BY created_at DESC, token_id DESC LIMIT 1",
                    (item["agent_id"],)).fetchone()
                replacement_hash = fallback["token_hash"] if fallback else _hash_token(
                    "revoked-wherevercode-token:" + secrets.token_urlsafe(32))
                self._conn.execute(
                    "UPDATE agents SET token_hash=? WHERE id=?",
                    (replacement_hash, item["agent_id"]))
            self._conn.commit()
            return True

    def create_pairing_code(self, agent_id, name, created_by, ttl_seconds):
        """Issue a one-time pairing code for an existing, enabled Agent.

        Only the SHA-256 hash of the code is stored; the plaintext code
        is returned exactly once (here) and never logged. Redeeming the
        code (redeem_pairing_code) mints the real Agent token through
        create_agent_token, so the pairing code itself is never a
        credential for anything else."""
        if not isinstance(name, str) or not name.strip() or len(name.strip()) > 100:
            raise PlatformError("令牌名称无效")
        try:
            ttl = int(ttl_seconds)
        except (TypeError, ValueError):
            raise PlatformError("ttl_seconds 无效")
        code = PAIRING_PREFIX + secrets.token_urlsafe(32)
        now = _now()
        with self._lock:
            agent = self._conn.execute(
                "SELECT enabled FROM agents WHERE id=?", (agent_id,)).fetchone()
            if not agent or not agent["enabled"]:
                raise PlatformError("Agent 不存在或已停用", 404)
            self._conn.execute(
                "INSERT INTO pairing_codes"
                " (code_hash, agent_id, name, created_by, created_at,"
                " expires_at, redeemed_at, issued_token_id)"
                " VALUES (?,?,?,?,?,?,NULL,NULL)",
                (_hash_token(code), agent_id, name.strip(), created_by,
                 now, now + ttl))
            self._conn.commit()
        record = {"agent_id": agent_id, "name": name.strip(),
                  "created_by": created_by, "created_at": now,
                  "expires_at": now + ttl, "redeemed_at": None,
                  "issued_token_id": None}
        return code, record

    def redeem_pairing_code(self, code):
        """Redeem a pairing code exactly once for a real Agent token.

        The code row is claimed atomically (redeemed_at placeholder)
        before the token is minted, so two concurrent redeems of the
        same code can never both succeed."""
        if not isinstance(code, str) or not code.strip():
            raise PlatformError("配对码无效或已被使用", 404, "pairing_code_invalid")
        code_hash = _hash_token(code.strip())
        with self._lock:
            row = self._conn.execute(
                "SELECT agent_id, name, expires_at, redeemed_at"
                " FROM pairing_codes WHERE code_hash=?",
                (code_hash,)).fetchone()
            if row is None or row["redeemed_at"] is not None:
                raise PlatformError("配对码无效或已被使用", 404,
                              "pairing_code_invalid")
            now = _now()
            if row["expires_at"] <= now:
                raise PlatformError("配对码已过期，请重新生成", 410,
                              "pairing_code_expired")
            cur = self._conn.execute(
                "UPDATE pairing_codes SET redeemed_at=?"
                " WHERE code_hash=? AND redeemed_at IS NULL",
                (now, code_hash))
            if cur.rowcount != 1:
                self._conn.commit()
                raise PlatformError("配对码无效或已被使用", 404,
                              "pairing_code_invalid")
            self._conn.commit()
            agent_id = row["agent_id"]
            token_name = row["name"]
        token = TOKEN_PREFIX + secrets.token_urlsafe(32)
        record = self.create_agent_token(agent_id, token_name, token)
        with self._lock:
            self._conn.execute(
                "UPDATE pairing_codes SET issued_token_id=?"
                " WHERE code_hash=?",
                (record["token_id"], code_hash))
            self._conn.commit()
        return {"token": token, "token_id": record["token_id"],
                "agent_id": agent_id, "name": token_name,
                "hint": record.get("token_hint", "")}

    def get_agent_token(self, token_id):
        with self._lock:
            row = self._conn.execute(
                "SELECT t.token_id, t.agent_id, t.name, t.token_hint, t.created_at,"
                " t.last_used_at, t.revoked_at, t.rotated_from, t.expires_at,"
                 " (t.device_fingerprint IS NOT NULL) AS device_bound,"
                 " a.scopes, a.roles, a.enabled"
                " FROM agent_tokens t LEFT JOIN agents a ON a.id=t.agent_id"
                " WHERE t.token_id=?",
                (token_id,)).fetchone()
        return dict(row) if row else None

    def register_oauth_client(self, client_name, redirect_uris,
                              grant_types=("authorization_code", "refresh_token")):
        """Persist a public DCR client; redirect URIs were allowlisted upstream."""
        client_id = "v5client_" + secrets.token_urlsafe(24)
        with self._lock:
            now = _now()
            self._conn.execute(
                "INSERT INTO oauth_clients"
                " (client_id, client_name, redirect_uris, grant_types,"
                " created_at, verified, expires_at)"
                " VALUES (?,?,?,?,?,0,?)",
                (client_id, client_name, json.dumps(redirect_uris),
                 json.dumps(list(grant_types)), now,
                 now + 30 * 24 * 3600))
            self._conn.commit()
        return client_id

    def touch_oauth_client(self, client_id):
        """Extend a DCR client's expiry on use so active internal
        clients are never cleaned up from under a live seat."""
        with self._lock:
            self._conn.execute(
                "UPDATE oauth_clients SET expires_at=?"
                " WHERE client_id=? AND verified=0",
                (_now() + 30 * 24 * 3600, client_id))
            self._conn.commit()

    def get_oauth_client(self, client_id):
        if not isinstance(client_id, str) or not client_id:
            return None
        with self._lock:
            row = self._conn.execute(
                "SELECT client_id, client_name, redirect_uris, grant_types, created_at"
                " FROM oauth_clients WHERE client_id=?", (client_id,)).fetchone()
        if not row:
            return None
        result = dict(row)
        result["redirect_uris"] = json.loads(result["redirect_uris"])
        result["grant_types"] = json.loads(result["grant_types"])
        return result

    def issue_oauth_tokens(self, agent_id, client_id, resource, allow_refresh=True,
                           source_token_id=None):
        """Issue a one-hour access token and 30-day refresh token for one WhereverCode agent."""
        with self._lock:
            row = self._conn.execute(
                "SELECT enabled FROM agents WHERE id=?", (agent_id,)).fetchone()
            if row and not row["enabled"]:
                # Alias identity: the OAuth token stays bound to the
                # alias id so authentication caps the session; only
                # the canonical seat must be enabled.
                canonical = self.resolve_seat_id(agent_id)
                if canonical != agent_id:
                    row = self._conn.execute(
                        "SELECT enabled FROM agents WHERE id=?",
                        (canonical,)).fetchone()
            if not row or not row["enabled"]:
                raise PlatformError("agent 已失效", 401, "invalid_token")
            if source_token_id:
                source = self._conn.execute(
                    "SELECT agent_id, revoked_at FROM agent_tokens WHERE token_id=?",
                    (source_token_id,)).fetchone()
                if (not source or source["agent_id"] != agent_id
                        or source["revoked_at"] is not None):
                    raise PlatformError("源 Agent 令牌已失效", 401, "invalid_token")
            now = _now()
            self._conn.execute("DELETE FROM oauth_tokens WHERE expires_at<=?", (now,))
            access = "oauth_" + secrets.token_urlsafe(32)
            refresh = "refresh_" + secrets.token_urlsafe(32) if allow_refresh else None
            access_exp = now + 3600
            entries = [(_hash_token(access), "access", agent_id, client_id,
                        resource, now, access_exp, source_token_id)]
            if refresh:
                refresh_exp = now + 30 * 24 * 3600
                entries.append((_hash_token(refresh), "refresh", agent_id, client_id,
                                resource, now, refresh_exp, source_token_id))
            self._conn.executemany(
                "INSERT INTO oauth_tokens"
                " (token_hash, token_type, agent_id, client_id, resource, created_at, expires_at, source_token_id)"
                " VALUES (?,?,?,?,?,?,?,?)", entries)
            self._conn.commit()
        return access, refresh, access_exp

    def rotate_oauth_refresh(self, refresh_token, client_id, resource):
        """Consume a bound refresh token once and rotate both OAuth credentials."""
        if not isinstance(refresh_token, str) or not refresh_token:
            raise PlatformError("refresh token 无效", 401, "invalid_token")
        with self._lock:
            row = self._conn.execute(
                "SELECT token_type, agent_id, client_id, resource, expires_at, source_token_id"
                " FROM oauth_tokens WHERE token_hash=?", (_hash_token(refresh_token),)).fetchone()
            now = _now()
            if (not row or row["token_type"] != "refresh" or row["expires_at"] <= now
                    or row["client_id"] != client_id or row["resource"] != resource):
                raise PlatformError("refresh token 无效", 401, "invalid_token")
            agent = self._conn.execute(
                "SELECT enabled FROM agents WHERE id=?", (row["agent_id"],)).fetchone()
            if agent and not agent["enabled"]:
                canonical = self.resolve_seat_id(row["agent_id"])
                if canonical != row["agent_id"]:
                    agent = self._conn.execute(
                        "SELECT enabled FROM agents WHERE id=?",
                        (canonical,)).fetchone()
            if not agent or not agent["enabled"]:
                raise PlatformError("agent 已失效", 401, "invalid_token")
            if row["source_token_id"]:
                parent = self._conn.execute(
                    "SELECT revoked_at FROM agent_tokens WHERE token_id=? AND agent_id=?",
                    (row["source_token_id"], row["agent_id"])).fetchone()
                if not parent or parent["revoked_at"] is not None:
                    raise PlatformError("源 Agent 令牌已失效", 401, "invalid_token")
            self._conn.execute("DELETE FROM oauth_tokens WHERE expires_at<=?", (now,))
            self._conn.execute("DELETE FROM oauth_tokens WHERE token_hash=?",
                               (_hash_token(refresh_token),))
            access = "oauth_" + secrets.token_urlsafe(32)
            refresh = "refresh_" + secrets.token_urlsafe(32)
            access_exp = now + 3600
            refresh_exp = now + 30 * 24 * 3600
            self._conn.executemany(
                "INSERT INTO oauth_tokens"
                " (token_hash, token_type, agent_id, client_id, resource, created_at, expires_at, source_token_id)"
                " VALUES (?,?,?,?,?,?,?,?)",
                [(_hash_token(access), "access", row["agent_id"], client_id,
                  resource, now, access_exp, row["source_token_id"]),
                 (_hash_token(refresh), "refresh", row["agent_id"], client_id,
                  resource, now, refresh_exp, row["source_token_id"])])
            self._conn.commit()
        return access, refresh, access_exp

    def _check_token_security(self, row, device_fingerprint,
                              bind_token_id=None):
        """Expiry + device binding gate (security upgrade).

        Expired token -> 401 token_expired (caller rotates via
        rotate_my_token before expiry, or owner re-issues). A bound
        fingerprint must match; an unbound token binds to the first
        fingerprint presented. No fingerprint presented = legacy
        client, allowed (binding only tightens once presented)."""
        expires_at = row["expires_at"]
        if expires_at is not None and expires_at <= _now():
            raise PlatformError("令牌已过期，请轮换或重新签发", 401, "token_expired")
        fp = device_fingerprint.strip() if isinstance(
            device_fingerprint, str) else ""
        if not fp:
            return
        bound = row["device_fingerprint"]
        if bound:
            if not hmac.compare_digest(bound, fp):
                raise PlatformError("令牌已绑定其他设备", 401,
                              "token_device_mismatch")
        elif bind_token_id:
            self._conn.execute(
                "UPDATE agent_tokens SET device_fingerprint=?"
                " WHERE token_id=? AND device_fingerprint IS NULL",
                (fp, bind_token_id))
            self._conn.commit()

    def rotate_my_token(self, agent_id, token_id):
        """Self-service rotation: mint a fresh token, revoke the old.

        The new plaintext is returned exactly once; expiry resets to
        the full TTL and the device binding carries over."""
        if not token_id:
            raise PlatformError("当前凭证不支持自助轮换，请联系机主重新签发",
                          409, "rotation_unsupported")
        new_token = "v5_" + secrets.token_urlsafe(32)
        # Mint under the token's owning identity, not the canonical
        # seat: rotating an alias (embedded-leg) credential must not
        # produce a direct credential for the merged coordinator seat.
        owner = self._conn.execute(
            "SELECT agent_id FROM agent_tokens WHERE token_id=?",
            (token_id,)).fetchone()
        if owner is None:
            raise PlatformError("当前凭证不支持自助轮换，请联系机主重新签发",
                          409, "rotation_unsupported")
        record = self.create_agent_token(
            owner["agent_id"], "auto-rotated", new_token,
            rotated_from=token_id)
        return {"token": new_token, "token_id": record["token_id"],
                "agent_id": owner["agent_id"],
                "expires_at": record.get("expires_at"),
                "hint": record.get("token_hint", "")}

    def _canonical_agent_dict(self, row):
        """Map a merged old identity's credential to the stable seat.

        The session inherits the canonical id/name (one seat, one
        display name) but never more privilege than either side held:
        scopes and roles are intersected, and the worker tool surface
        is capped to the intersection of both tool profiles.  This is
        what lets a worker_review web leg (gpt-web) merge into a
        coordinator seat (chatgpt) without the embedded leg becoming
        a coordinator: its alias session stays agent+worker_review,
        while a credential issued directly to the canonical seat
        (the connector OAuth leg) keeps the full coordinator scopes.
        """
        agent = dict(row)
        canonical = self.resolve_seat_id(agent["id"])
        if canonical != agent["id"]:
            target = self._conn.execute(
                "SELECT id, name, scopes, roles, enabled, tool_profile"
                " FROM agents WHERE id=?", (canonical,)).fetchone()
            if not target or not target["enabled"]:
                raise PlatformError("令牌无效或已失效", 401, "invalid_token")
            authenticated_as = agent["id"]
            source = agent
            agent = dict(target)
            agent["authenticated_agent_id"] = authenticated_as
            agent["alias_from"] = authenticated_as

            def _split(value):
                return {x for x in (value or "").split(",") if x}
            agent["scopes"] = [scope for scope in
                               ("agent", "coordinator", "owner")
                               if scope in _split(source["scopes"])
                               and scope in _split(target["scopes"])]
            agent["roles"] = sorted(_split(source["roles"])
                                    & _split(target["roles"]))
            source_profile = (source.get("tool_profile") or "").strip()
            target_profile = (target["tool_profile"] or "").strip()
            # The narrower named profile labels the session; the exact
            # intersection rides along as tool_cap for profiles that
            # are not subsets of each other (see _worker_tool_names).
            agent["tool_profile"] = source_profile or target_profile
            profiles = globals().get("_WORKER_PROFILES") or {}
            def _tools(profile):
                return profiles.get(profile) or profiles.get(
                    "worker_full") or frozenset()
            cap = _tools(source_profile) & _tools(target_profile)
            if cap != _tools(agent["tool_profile"]):
                # May be empty for disjoint profiles: that is a real
                # cap (no worker tools), not "no cap".
                agent["tool_cap"] = sorted(cap)
            return agent
        agent["scopes"] = agent["scopes"].split(",") if agent["scopes"] else []
        agent["roles"] = agent["roles"].split(",") if agent["roles"] else []
        return agent

    def authenticate(self, token, audience=None, device_fingerprint=None):
        """Verify a legacy WhereverCode token or an OAuth access token for its audience."""
        return self.authenticate_credential(
            token, audience, device_fingerprint=device_fingerprint)[0]

    def authenticate_credential(self, token, audience=None,
                                device_fingerprint=None):
        """Return (Agent, managed source token id or None) for OAuth bootstrap."""
        if not isinstance(token, str) or not token:
            raise PlatformError("令牌无效或已失效", 401, "invalid_token")
        digest = _hash_token(token)
        with self._lock:
            oauth = self._conn.execute(
                "SELECT token_type, agent_id, resource, expires_at, source_token_id FROM oauth_tokens"
                " WHERE token_hash=?", (digest,)).fetchone()
            if oauth:
                if (oauth["token_type"] != "access" or oauth["expires_at"] <= _now()
                        or not audience or oauth["resource"] != audience):
                    raise PlatformError("令牌无效或已失效", 401, "invalid_token")
                row = self._conn.execute(
                    "SELECT id, name, scopes, roles, enabled, tool_profile"
                    " FROM agents WHERE id=?",
                    (oauth["agent_id"],)).fetchone()
                if not row or (not row["enabled"] and
                               self.resolve_seat_id(row["id"]) == row["id"]):
                    raise PlatformError("令牌无效或已失效", 401, "invalid_token")
                if oauth["source_token_id"]:
                    source = self._conn.execute(
                        "SELECT revoked_at, expires_at, device_fingerprint"
                        " FROM agent_tokens WHERE token_id=? AND agent_id=?",
                        (oauth["source_token_id"], oauth["agent_id"])).fetchone()
                    if not source or source["revoked_at"] is not None:
                        raise PlatformError("令牌无效或已失效", 401, "invalid_token")
                    self._check_token_security(source, device_fingerprint)
                agent = self._canonical_agent_dict(row)
                self._conn.execute("UPDATE agents SET last_seen=? WHERE id=?",
                                   (_now(), agent["id"]))
                self._conn.commit()
                return agent, oauth["source_token_id"]
            managed = self._conn.execute(
                "SELECT token_id, agent_id, revoked_at, expires_at,"
                " device_fingerprint FROM agent_tokens WHERE token_hash=?",
                (digest,)).fetchone()
            if managed:
                if managed["revoked_at"] is not None:
                    raise PlatformError("令牌无效或已失效", 401, "invalid_token")
                self._check_token_security(
                    managed, device_fingerprint,
                    bind_token_id=managed["token_id"])
                row = self._conn.execute(
                    "SELECT id, name, scopes, roles, enabled, tool_profile"
                    " FROM agents WHERE id=?",
                    (managed["agent_id"],)).fetchone()
                if not row or (not row["enabled"] and
                               self.resolve_seat_id(row["id"]) == row["id"]):
                    raise PlatformError("令牌无效或已失效", 401, "invalid_token")
                agent = self._canonical_agent_dict(row)
                now = _now()
                self._conn.execute("UPDATE agent_tokens SET last_used_at=? WHERE token_id=?",
                                   (now, managed["token_id"]))
                self._conn.execute("UPDATE agents SET last_seen=? WHERE id=?", (now, agent["id"]))
                self._conn.commit()
                agent["token_id"] = managed["token_id"]
                agent["token_expires_at"] = managed["expires_at"]
                agent["token_rotation_due"] = bool(
                    managed["expires_at"] is not None
                    and managed["expires_at"] - now
                    <= TOKEN_ROTATION_WINDOW_SECONDS)
                return agent, managed["token_id"]
        row = self._conn.execute(
            "SELECT id, name, token_hash, scopes, roles, enabled, tool_profile"
            " FROM agents").fetchall()
        for r in row:
            if hmac.compare_digest(r["token_hash"], digest):
                if not r["enabled"] and self.resolve_seat_id(r["id"]) == r["id"]:
                    raise PlatformError("令牌无效或已失效", 401, "invalid_token")
                agent = self._canonical_agent_dict(r)
                with self._lock:
                    self._conn.execute(
                        "UPDATE agents SET last_seen=? WHERE id=?", (_now(), agent["id"]))
                    self._conn.commit()
                return agent, None
        raise PlatformError("令牌无效或已失效", 401, "invalid_token")

    def check_rate_limit(self, agent_id, lane="tool"):
        """Per-agent fixed-minute limit, bucketed by lane.

        Lanes: "tool" (connector tool calls), "poll" (app channel poll /
        heartbeat / claim renew), "device" (hand turn reports), "diag"
        (webseat diagnostic events, one POST per event on iOS). A busy
        poll lane never consumes the tool or diag lane. Returns seconds
        to wait, else 0."""
        limit = {"poll": RATE_POLL_PER_MINUTE,
                 "device": RATE_DEVICE_PER_MINUTE,
                 "diag": RATE_DIAG_PER_MINUTE}.get(lane, RATE_PER_MINUTE)
        minute = int(_now() // 60)
        key = (agent_id, lane)
        with self._lock:
            bucket = self._rate.get(key)
            if not bucket or bucket[0] != minute:
                bucket = self._rate[key] = [minute, 0]
            bucket[1] += 1
            if bucket[1] > limit:
                return 60 - int(_now()) % 60
        return 0

    # -- tasks ---------------------------------------------------------------
    def _flag_unauthorized_approvals(self):
        """Audit scan: verdicts whose actual reviewer was never the
        assigned reviewer (public-pool self-claim approvals, e.g.
        d4ab0408 approved by xiaodou with no designation) are marked
        approval_validity='pending_verification'. State and original
        audit events are preserved; validity is not assumed."""
        # Also covers historical verdicts with no reviewer at all
        # (reviewer NULL/empty and no trusted actor event to backfill
        # from): identity unknown => validity pending, never verified.
        rows = self._conn.execute(
            "SELECT task_id, reviewer_id, assigned_reviewer_id FROM tasks"
            " WHERE kind='work' AND verdict IS NOT NULL"
            " AND (reviewer_id IS NULL OR reviewer_id=''"
            "      OR assigned_reviewer_id IS NULL"
            "      OR assigned_reviewer_id <> reviewer_id)").fetchall()
        for r in rows:
            self._conn.execute(
                "UPDATE tasks SET approval_validity='pending_verification'"
                " WHERE task_id=? AND (approval_validity IS NULL"
                " OR approval_validity<>'pending_verification')", (r[0],))
        self._conn.commit()
        return [r[0] for r in rows]

    def _backfill_reviewer_identity(self):
        """Fill reviewer_id/name/reviewed_at from the latest trusted
        verdict audit event for rows that have a verdict but no
        recorded reviewer. Rows without such an event stay NULL."""
        rows = self._conn.execute(
            "SELECT task_id FROM tasks WHERE verdict IS NOT NULL"
            " AND (reviewer_id IS NULL OR reviewer_id='')").fetchall()
        for r in rows:
            ev = self._conn.execute(
                "SELECT actor_id, who, at FROM task_events"
                " WHERE task_id=? AND actor_id IS NOT NULL"
                " AND actor_id<>'' AND kind IN"
                " ('approved','changes_requested','verdict',"
                "  'rounds_exceeded')"
                " ORDER BY seq DESC LIMIT 1", (r[0],)).fetchone()
            if ev:
                self._conn.execute(
                    "UPDATE tasks SET reviewer_id=?, reviewer_name=?,"
                    " reviewed_at=COALESCE(reviewed_at,?)"
                    " WHERE task_id=? AND (reviewer_id IS NULL"
                    " OR reviewer_id='')",
                    (ev[0], ev[1] or ev[0], ev[2], r[0]))
        self._conn.commit()

    def _row(self, task_id):
        row = self._conn.execute(
            "SELECT * FROM tasks WHERE task_id=?", (task_id,)).fetchone()
        return dict(row) if row else None

    def get_task(self, task_id):
        if not isinstance(task_id, str) or not _ID_RE.match(task_id):
            return None
        return self._row(task_id)

    def _event(self, task_id, who, kind, text, actor_id=None, generation=None):
        if actor_id is not None:
            if not isinstance(actor_id, str) or not actor_id.strip() \
                    or len(actor_id) > 120:
                raise PlatformError("actor_id 格式无效", 400, "invalid_actor_id")
            actor_id = actor_id.strip()
        self._conn.execute(
            "INSERT INTO task_events (task_id, at, who, kind, text,"
            " actor_id, generation)"
            " VALUES (?,?,?,?,?,?,?)",
            (task_id, _now(), who, kind, text, actor_id, generation))
        try:
            supervision_stream.notify_stream()
        except Exception:
            pass

    def _update(self, task_id, expected_version=None, **fields):
        fields["updated_at"] = _now()
        if expected_version is None:
            fields["version"] = self._conn.execute(
                "SELECT version FROM tasks WHERE task_id=?", (task_id,)).fetchone()["version"] + 1
            assignments = ", ".join(f"{k}=?" for k in fields)
            self._conn.execute(
                f"UPDATE tasks SET {assignments} WHERE task_id=?",
                (*fields.values(), task_id))
        else:
            if isinstance(expected_version, bool) or not isinstance(expected_version, int):
                raise PlatformError("expected_version 必须是整数")
            fields["version"] = expected_version + 1
            assignments = ", ".join(f"{k}=?" for k in fields)
            cur = self._conn.execute(
                f"UPDATE tasks SET {assignments} WHERE task_id=? AND version=?",
                (*fields.values(), task_id, expected_version))
            if cur.rowcount != 1:
                raise PlatformError(
                    "版本已变：这次写入没有落上，任务保持原样。请重新读取后再试。",
                    409, "stale_version")
        # DAG wiring (taskflow.py): every task state transition in the
        # platform passes through this one method, so a terminal
        # transition here re-evaluates dependents (unblock / cascade
        # cancel) in the same transaction. The hook runs for both the
        # unversioned path (direct _update callers, e.g. tests and
        # internal transitions) and the version-checked path. A failed
        # version check above raises before reaching here, so no hook
        # fires on a write that did not land. Flow-driven transitions
        # suppress the hook via _flow_propagating; the flow layer
        # drives its own cascade explicitly. Tasks without dependency
        # rows cost one indexed lookup and nothing else changes.
        if fields.get("state") in ("done", "approved", "cancelled"):
            flow = getattr(self, "_flow", None)
            if flow is not None and not getattr(self, "_flow_propagating", False):
                self._flow_propagating = True
                try:
                    flow.on_terminal(task_id, fields["state"])
                finally:
                    self._flow_propagating = False

    def _check_fencing(self, task, expected_version, attempt_id, action):
        """Optimistic lock + idempotency.

        A stored attempt is returned before the version compare. The
        first success already moved the version, so a replay that still
        carries that old expected_version gets the stored result, not
        stale_version. This helper does not look at the nonce.
        Nonce-bearing writes must not call it before BEGIN IMMEDIATE:
        a stale version would surface as stale_version and skip the
        in-transaction nonce_rotated audit. Those writes use
        _authorize_fenced_write (stored attempt, then nonce, then
        version) on the row re-read inside the write transaction.
        """
        if attempt_id:
            if not isinstance(attempt_id, str) or len(attempt_id) > 120:
                raise PlatformError("attempt_id 格式无效")
            row = self._conn.execute(
                "SELECT result FROM idempotency WHERE task_id=? AND action=? AND attempt_id=?",
                (task["task_id"], action, attempt_id)).fetchone()
            if row is not None:
                return json.loads(row["result"])
        if expected_version is not None:
            if not isinstance(expected_version, int) or isinstance(expected_version, bool):
                raise PlatformError("expected_version 必须是整数")
            if expected_version != task["version"]:
                raise PlatformError(
                    f"版本已变（当前 v{task['version']}，你给的是 v{expected_version}）："
                    "请重新读取任务后再试", 409, "stale_version")
        return None

    def _record_attempt(self, task_id, action, attempt_id, result):
        if not attempt_id:
            return
        self._conn.execute(
            "INSERT OR IGNORE INTO idempotency (task_id, action, attempt_id, result, created_at)"
            " VALUES (?,?,?,?,?)",
            (task_id, action, attempt_id, json.dumps(result, ensure_ascii=False), _now()))

    def _require_execution_generation(self, task, execution_generation,
                                      execution_nonce=None):
        """Reject a fenced call that lacks this epoch's persisted proof.

        The only values that authorize a call are the execution_generation
        and execution_nonce returned by the claim or start_rework that
        opened this epoch. attempt_id is the idempotency key of one HTTP
        request and is checked separately. This method never reads a
        replacement epoch for the caller, never includes the current
        epoch or nonce in the error, and never mutates the task.
        """
        current = int(task["attempt"] or 0)
        if execution_generation is None:
            raise PlatformError(
                "必须带上 execution_generation。代次只认本人本次领取或返工"
                "响应里的值，调用方必须自行持久化。旧客户端省略此字段不会"
                "降级为不校验。丢失或冲突时停手对账，禁止刷新代次后重放旧产物。",
                409, "execution_generation_required")
        if isinstance(execution_generation, bool) \
                or not isinstance(execution_generation, int):
            raise PlatformError("execution_generation 必须是整数",
                          400, "invalid_execution_generation")
        if execution_generation != current:
            raise PlatformError(
                "执行代次已变：给出的代次不属于本次执行，已拒绝，没有改任务。"
                "停手对账，禁止刷新代次后重放旧产物。",
                409, "stale_execution_generation")
        stored = task.get("generation_nonce")
        if not isinstance(execution_nonce, str) or not execution_nonce:
            raise PlatformError(
                "必须带上 execution_nonce。凭证只随本次领取或返工响应返回"
                "一次，调用方必须自行持久化。丢失或冲突时停手对账，禁止刷新"
                "代次后重放旧产物。",
                409, "execution_nonce_required")
        if not isinstance(stored, str) or len(stored) != len(execution_nonce) \
                or not hmac.compare_digest(stored, execution_nonce):
            if int(task.get("nonce_epoch") or 0) >= 1:
                raise PlatformError(
                    "凭证已轮换（nonce_rotated）：这次用的是轮换前的旧凭证，"
                    "已拒绝，没有改任务，也不会返回新凭证。停手对账。",
                    409, "nonce_rotated")
            raise PlatformError(
                "执行代次凭证冲突：与本次领取或返工响应不一致，已拒绝，"
                "没有改任务。停手对账，禁止刷新代次后重放旧产物。",
                409, "execution_nonce_conflict")

    def _stored_attempt(self, task_id, action, attempt_id):
        if not attempt_id:
            return None
        if not isinstance(attempt_id, str) or len(attempt_id) > 120:
            raise PlatformError("attempt_id 格式无效")
        row = self._conn.execute(
            "SELECT result FROM idempotency WHERE task_id=? AND action=? AND attempt_id=?",
            (task_id, action, attempt_id)).fetchone()
        if row is None:
            return None
        return json.loads(row["result"])

    def _audit_nonce_rotated(self, task_id, agent_id, agent_name, action, generation):
        """Record a nonce_rotated rejection. The new nonce is not included."""
        with self._lock:
            self._event(
                task_id, agent_name or "平台", "nonce_rotated_rejected",
                f"{action} 使用了已轮换的旧凭证（nonce_rotated），已拒绝。"
                "没有改任务，也没有返回新凭证。",
                actor_id=agent_id, generation=generation)
            self._conn.commit()

    def _audit_claim_refused(self, task_id, agent_id, agent_name, kind, text):
        """Record a claim refusal that platform policy requires in the
        audit trail (public-pool fences, one-active-task rule). The
        refusal itself rolls back with the claim transaction, so the
        record is deferred and written here, after the rollback -
        the same pattern as the nonce_rotated audit."""
        with self._lock:
            self._event(task_id, agent_name or "平台", kind, text,
                        actor_id=agent_id)
            self._conn.commit()

    def _check_one_active(self, agent_id, agent_name, task_id,
                          what="领取"):
        """Gate A, one active task per seat (Funk '多路' principle
        2026-12-06, task c616dda3 r2; wake fix 75153627 ports only
        this gate): the seat must not already hold another claimed,
        unfinished task. Raises agent_busy and stages the audit
        record (written after the rollback by _end_atomic). The task
        being entered never counts against itself. This is the
        execution-layer check for Manus concurrency 1: the wake slot
        is delivery-only, and two pending wakes for one seat are
        resolved here, at claim time, not in the slot lock."""
        held = self._conn.execute(
            "SELECT task_id, title FROM tasks WHERE state=?"
            " AND claimed_by_id=? AND task_id<>? LIMIT 1",
            (CLAIMED, agent_id, task_id)).fetchone()
        if held is not None:
            self._pending_claim_audit = {
                "task_id": task_id, "agent_id": agent_id,
                "agent_name": agent_name, "kind": "claim_refused_busy",
                "text": f"{agent_name}{what}被拒：手头已有在办单"
                        f"《{held['title']}》，一席同时只能持一单，"
                        "先提交结清或用 release_task 释放后再领新单"}
            raise PlatformError(
                f"你手头已有在办单《{held['title']}》：一席同时只能持一单，"
                "先提交结清或用 release_task 释放后再领新单",
                409, "agent_busy")

    def _resolve_claimed_wake(self, task_id, agent_id):
        """Best-effort: a claim proves the wake served; stop resends.

        Called after a fresh claim commits. Drains the claim-resolution
        intents recorded in v5.db (see claim_task, G2 intent-first):
        the just-recorded intent plus any orphaned by an earlier crash
        between claim commit and engine resolve. Each drained intent
        calls the engine's resolve_claimed_task and is deleted on
        success; failures stay for the next drain. Never raises: a
        wake-engine failure must not break a claim that already
        committed. No outbox attached is a silent no-op.
        """
        outbox = getattr(self, "wake_outbox", None)
        if outbox is None:
            return
        try:
            outbox.deliver_claim_resolutions()
        except Exception:
            _log.exception("deliver claim resolutions failed for %s", task_id)

    def _fence_execution(self, task, execution_generation, execution_nonce,
                         agent_id, agent_name, action):
        """Nonce fence plus the nonce_rotated audit.

        Inside an open write transaction the audit is deferred until
        that transaction rolls back, so the rejection record survives
        without keeping the rejected mutation.
        """
        try:
            self._require_execution_generation(
                task, execution_generation, execution_nonce)
        except PlatformError as exc:
            if exc.code != "nonce_rotated":
                raise
            payload = {
                "task_id": task["task_id"],
                "agent_id": agent_id,
                "agent_name": agent_name,
                "action": action,
                "generation": int(task.get("attempt") or 0),
            }
            if not agent_name:
                agent = self.get_agent(agent_id) if agent_id else None
                payload["agent_name"] = (agent or {}).get("name") or agent_id or "平台"
            if self._txn_depth:
                self._pending_nonce_audit = payload
                raise
            self._audit_nonce_rotated(**payload)
            raise

    def _nonce_activity_anchor(self, row):
        """Last report/submit/release that proved the nonce, else claim time.

        Heartbeats are not activity. A NULL column is not treated as
        'silent forever': that would rotate a live holder the moment
        this column ships.
        """
        raw = row.get("last_nonce_activity_at")
        if raw is not None:
            return float(raw)
        ev = self._conn.execute(
            "SELECT MAX(at) AS at FROM task_events WHERE task_id=?"
            " AND kind IN ('progress','submitted','released')",
            (row["task_id"],)).fetchone()
        if ev is not None and ev["at"] is not None:
            return float(ev["at"])
        ev = self._conn.execute(
            "SELECT MAX(at) AS at FROM task_events WHERE task_id=?"
            " AND kind IN ('claimed','rework_started')",
            (row["task_id"],)).fetchone()
        if ev is not None and ev["at"] is not None:
            return float(ev["at"])
        return float(row["created_at"])

    def _rotation_block(self, row, now):
        anchor = self._nonce_activity_anchor(row)
        if now - anchor < NONCE_SILENT_SECONDS:
            return "rotation_silent_period"
        rotated = row.get("last_nonce_rotation_at")
        if rotated is not None and now - float(rotated) < NONCE_ROTATION_INTERVAL:
            return "rotation_rate_limited"
        return None

    def _rotate_or_refuse(self, row, agent_id, agent_name,
                          session_scopes=None):
        """Rotate this claimed epoch, or refuse without touching the lease.

        Caller holds the write transaction and has re-read `row`.
        Generation, attempt_id and bound_generation stay put.
        """
        now = _now()
        # Receipt recovery: if no credential-bearing activity has
        # happened in this generation, the holder may have lost the
        # claim response. Return the same receipt to the same
        # authenticated seat instead of forcing a 15-minute wait.
        # No rotation, no lease change; once progress/submit/release
        # proves possession, the silence/rotation fence applies.
        used = self._conn.execute(
            "SELECT 1 FROM task_events WHERE task_id=? AND generation=?"
            " AND kind IN ('progress','submitted','released') LIMIT 1",
            (row["task_id"], int(row["attempt"] or 0))).fetchone()
        if used is None and row.get("generation_nonce"):
            return {"task": agent_view(row, self),
                    "lease_seconds": self.lease_seconds,
                    "execution_generation": int(row["attempt"] or 0),
                    "execution_nonce": row["generation_nonce"],
                    "receipt_recovered": True,
                    "nonce_epoch": int(row.get("nonce_epoch") or 0)}
        block = self._rotation_block(row, now)
        if block == "rotation_silent_period":
            raise PlatformError(
                "静默期未满（rotation_silent_period）：最近一次带凭证的"
                "汇报、提交或释放距今不足 15 分钟。同席重领不轮换凭证，"
                "也不续租。持有原凭证请用 report_progress 或 heartbeat 续租。",
                409, "rotation_silent_period")
        if block == "rotation_rate_limited":
            raise PlatformError(
                "轮换限频（rotation_rate_limited）：本任务 30 分钟内已经"
                "轮换过一次。此次不轮换、不续租。",
                409, "rotation_rate_limited")
        if block:
            raise PlatformError("同席轮换被拒绝", 409, block)
        nonce = secrets.token_hex(16)
        epoch = int(row.get("nonce_epoch") or 0) + 1
        # Legacy claimed review (a6b09fb7): a coordinator claimed
        # from the public pool BEFORE the claim gate existed, so
        # no assigned_reviewer was stamped and pool_claimed=1;
        # the verdict gate then rejects its own claimant. On
        # rotation claim, a coordinator with an active grant for
        # this project/channel formally self-assigns (same stamp
        # as a fresh controlled claim). Ordinary seats and the
        # executor never self-assign this way.
        _legacy = {}
        if row["kind"] == "review" and row.get("pool_claimed"):
            _parent = self._row(row["parent_id"]) \
                if row.get("parent_id") else None
            _assigned = {row.get("assigned_reviewer_id"),
                         (_parent or {}).get("assigned_reviewer_id")}
            _coord = self._session_is_coordinator(
                agent_id, session_scopes) and \
                self.has_grant(agent_id, row.get("project_id"),
                               self._effective_channel_id(row))
            if (_parent is not None and _coord
                    and agent_id not in _assigned
                    and not any(_assigned)
                    and agent_id not in (_parent["assignee_id"],
                                         _parent["claimed_by_id"])):
                _legacy = dict(pool_claimed=0,
                               assigned_reviewer_id=agent_id,
                               assigned_reviewer_name=agent_name)
                self._update(_parent["task_id"],
                             assigned_reviewer_id=agent_id,
                             assigned_reviewer_name=agent_name)
        self._update(
            row["task_id"], expected_version=row["version"],
            generation_nonce=nonce, nonce_epoch=epoch,
            last_nonce_rotation_at=now, last_nonce_activity_at=now,
            lease_until=now + self.lease_seconds, **_legacy)
        if _legacy:
            self._event(
                row["task_id"], agent_name,
                "review_legacy_self_assigned",
                f"{agent_name} 存量审查单轮换领取时正式自指派为审查人",
                actor_id=agent_id)
        self._event(
            row["task_id"], agent_name, "claim_nonce_rotated",
            f"{agent_name} 同席轮换了领取凭证（代次不变，旧凭证立即失效）",
            actor_id=agent_id, generation=int(row["attempt"] or 0))
        task = self._row(row["task_id"])
        return {"task": agent_view(task, self),
                "lease_seconds": self.lease_seconds,
                "execution_generation": int(task["attempt"] or 0),
                "execution_nonce": task["generation_nonce"],
                "nonce_rotated": True,
                "nonce_epoch": epoch}

    def _require_grant(self, task, what):
        if not self.creator_grant_active(task):
            raise PlatformError(f"创建方 coordinator 授权已撤销，{what}",
                          403, "grant_revoked")
        if task.get("parent_id"):
            parent = self._row(task["parent_id"])
            if parent is not None and not self.creator_grant_active(parent):
                raise PlatformError(f"创建方 coordinator 授权已撤销，{what}",
                              403, "grant_revoked")

    def _require_review_binding(self, review):
        """A review verdict is bound to the parent epoch stamped at open.

        NULL is not treated as 'current'. Reviews opened before the
        stamp existed fail closed. Migration is the existing formal
        rework or cancel-and-reopen path (ruling b46844c7), which
        opens a new review with bound_generation set. This branch
        does not add a second migration tool.
        """
        bound = review.get("bound_generation")
        if bound is None:
            raise PlatformError(
                "本审查单没有执行代次绑定。禁止把空绑定回填成当前代次，"
                "也禁止实现方按当前代次重新交付。旧执行保持冻结，须由协调者"
                "对父任务走既有正式返工（request_rework）或其后的取消重开，"
                "由新领取铸出的新代次另开带绑定的审查单。",
                409, "execution_generation_unbound")
        parent = self._row(review["parent_id"]) if review.get("parent_id") else None
        if parent is not None and int(parent["attempt"] or 0) != int(bound):
            raise PlatformError(
                f"审查交付绑定的执行代次是 {bound}，与任务本次执行不符："
                "已拒绝，没有改任务。停手对账，禁止改用新代次重放。",
                409, "stale_execution_generation")

    def expire_leases(self):
        """A claim whose lease ran out goes back to the queue."""
        now = _now()
        with self._lock:
            rows = self._conn.execute(
                "SELECT task_id, assignee_name, claimed_by_name FROM tasks"
                " WHERE state=? AND lease_until<?", (CLAIMED, now)).fetchall()
            for row in rows:
                self._update(row["task_id"], state=QUEUED, lease_until=None,
                             claimed_by_id=None, claimed_by_name=None)
                self._event(row["task_id"], "平台", "lease_expired",
                            f"{row['claimed_by_name'] or row['assignee_name']}"
                            " 超过 2 小时没有进展，任务回到等待接手")
            self._conn.execute(
                "UPDATE tasks SET reserved_for_id=NULL, reserved_until=NULL"
                " WHERE reserved_until IS NOT NULL AND reserved_until<?", (now,))
            # Stale pack tasks: skip the pack step, hand the work onward.
            stale = self._conn.execute(
                "SELECT * FROM tasks WHERE kind='pack' AND state=? AND created_at<?",
                (QUEUED, now - 1800)).fetchall()
            for pack in stale:
                pack = dict(pack)
                self._update(pack["task_id"], state=CANCELLED, lease_until=None,
                             claimed_by_id=None, claimed_by_name=None)
                self._event(pack["task_id"], "平台", "pack_skipped", "递代码活排队超过 30 分钟没人领，已跳过递代码")
                work = self._row(pack["parent_id"])
                if work is None or work["state"] != REVIEWING:
                    continue
                existing = self._conn.execute(
                    "SELECT task_id FROM tasks WHERE parent_id=? AND kind='review' LIMIT 1",
                    (pack["parent_id"],)).fetchone()
                if existing is not None:
                    continue
                if work["reviewer_id"]:
                    self._open_review(work, summary=work["summary"], branch=work["branch"],
                                    commit=work["commit_sha"], pr_url=work["pr_url"])
                    self._event(work["task_id"], "平台", "pack_skipped", "没有在线的递代码 Agent，直接交给审查")
                else:
                    self._open_review(work, summary=work["summary"], branch=work["branch"],
                                    commit=work["commit_sha"], pr_url=work["pr_url"])
                    self._event(work["task_id"], "平台", "pack_skipped", "没有在线的递代码 Agent：已进入公开审查池，等待 coordinator 席位领取审查")
            self._conn.commit()

    # -- transaction plumbing (round-3: real SQLite atomicity) --
    def _commit(self):
        if self._txn_depth == 0:
            self._conn.commit()

    def _begin_atomic(self):
        """Open one real SQLite write transaction (BEGIN IMMEDIATE).

        Cross-process atomicity comes from the database, not from the
        per-instance threading lock: a writer on another connection
        waits (connect timeout) until this transaction commits, so a
        check-then-write sequence inside it cannot be interleaved by
        a revocation issued from another process."""
        self._lock.acquire()
        try:
            if self._txn_depth == 0:
                self._conn.commit()
                self._conn.execute("BEGIN IMMEDIATE")
            self._txn_depth += 1
        except BaseException:
            self._lock.release()
            raise

    def _end_atomic(self, ok=True):
        pending = None
        pending_claim = None
        try:
            self._txn_depth -= 1
            if self._txn_depth == 0:
                self._conn.execute("COMMIT" if ok else "ROLLBACK")
                if not ok:
                    pending = self._pending_nonce_audit
                    pending_claim = self._pending_claim_audit
                self._pending_nonce_audit = None
                self._pending_claim_audit = None
        finally:
            self._lock.release()
        if pending:
            self._audit_nonce_rotated(**pending)
        if pending_claim:
            self._audit_claim_refused(**pending_claim)

    def attach_wake_outbox(self, wake_outbox):
        """Bind the webhook-seat auto-wake outbox.

        This collaborator is independent of the App-seat registry in
        seats: attaching or detaching it leaves app_seat_dispatches
        and the seat routing untouched.
        """
        self.wake_outbox = wake_outbox

    @staticmethod
    def _normalize_pool_binding(binding):
        if binding is None:
            return None
        if not isinstance(binding, dict):
            raise PlatformError("号池绑定必须是对象", 400, "invalid_pool_binding")
        pool_id = binding.get("pool_id")
        member_id = binding.get("member_id")
        task_type = binding.get("task_type") or "work"
        if not isinstance(pool_id, str) or not pool_id.strip():
            raise PlatformError("号池组编号不能为空", 400, "invalid_pool_binding")
        if not isinstance(member_id, str) or not member_id.strip():
            raise PlatformError("号池席位编号不能为空", 400, "invalid_pool_binding")
        return {"pool_id": pool_id.strip(), "member_id": member_id.strip(),
                "task_type": task_type}

    def select_pool_seat(self, pool_label, task_type="work", min_quota=0):
        """Select an eligible seat from a user-labeled seat pool."""
        if not isinstance(pool_label, str) or not pool_label.strip():
            raise PlatformError("号池组标签不能为空", 400, "invalid_pool_label")
        try:
            result = seat_pool.dispatch_for_label(
                self, pool_label.strip(), task_type, min_quota=min_quota)
        except ValueError as exc:
            raise PlatformError(str(exc), 400, "invalid_pool_dispatch") from exc
        if not result.get("selected"):
            raise PlatformError(result.get("reason", "号池暂无可用席位"),
                          409, "seat_pool_unavailable")
        return result

    def join_seat_pool(self, pool_label, agent_id, alias="", provider="",
                       capabilities="work,review", quota_limit=100, ordinal=0):
        """App self-service join: labels only; no token or address input."""
        try:
            return seat_pool.join_group(
                self, pool_label, agent_id, alias=alias, provider=provider,
                capabilities=capabilities, ordinal=ordinal,
                quota_limit=quota_limit)
        except ValueError as exc:
            raise PlatformError(str(exc), 400, "invalid_seat_pool_member") from exc

    def list_seat_pools(self):
        """List all seat-pool groups; labels are user-supplied only."""
        return {"groups": seat_pool.list_groups(self)}

    def _resolve_pool_group(self, pool_id=None, pool_label=None):
        if isinstance(pool_label, str) and pool_label.strip():
            try:
                return seat_pool.find_group_by_label(self, pool_label.strip())
            except ValueError as exc:
                raise PlatformError(str(exc), 400, "invalid_pool_label") from exc
        if isinstance(pool_id, str) and pool_id.strip():
            try:
                return seat_pool.get_group(self, pool_id.strip())
            except ValueError as exc:
                raise PlatformError(str(exc), 400, "invalid_pool_id") from exc
        raise PlatformError("号池组编号或标签不能为空", 400, "invalid_pool_reference")

    def list_pool_members(self, pool_id=None, pool_label=None, task_type=None,
                          eligible_only=False):
        group = self._resolve_pool_group(pool_id, pool_label)
        members = seat_pool.list_members(
            self, group["pool_id"], task_type=task_type, eligible_only=eligible_only)
        return {"group": group, "members": members}

    def set_pool_member_enabled(self, member_id, enabled):
        if not isinstance(member_id, str) or not member_id.strip():
            raise PlatformError("席位成员编号不能为空", 400, "invalid_member_id")
        try:
            return seat_pool.set_member_enabled(self, member_id.strip(), enabled)
        except ValueError as exc:
            raise PlatformError(str(exc), 400, "invalid_pool_member_state") from exc

    def delete_pool_member(self, member_id):
        if not isinstance(member_id, str) or not member_id.strip():
            raise PlatformError("席位成员编号不能为空", 400, "invalid_member_id")
        try:
            return seat_pool.delete_member(self, member_id.strip())
        except ValueError as exc:
            raise PlatformError(str(exc), 400, "invalid_pool_member_state") from exc

    def record_pool_outcome(self, task, success, used_units=1, error=None,
                            cooldown_seconds=300):
        """Write quota after completion/failure and return the next seat."""
        member_id = task.get("seat_pool_member_id")
        if not member_id:
            return None
        used_units = float(used_units)
        task_type = task.get("seat_pool_task_type") or "work"
        if success:
            member = seat_pool.report_quota(self, member_id, used_units=used_units)
            next_result = None
        else:
            member = seat_pool.fail_member(
                self, member_id, error or "任务失败", used_units=used_units,
                cooldown_seconds=cooldown_seconds)
            next_result = seat_pool.next_seat_after(self, member, task_type)
        charged = float(task.get("seat_pool_quota_charged") or 0) + used_units
        self._conn.execute(
            "UPDATE tasks SET seat_pool_quota_charged=?, updated_at=? WHERE task_id=?",
            (charged, _now(), task["task_id"]))
        return {"member": member, "next": next_result, "charged_quota": charged}

    def reassign_pool_next(self, task, outcome):
        """Move a failed pool task to the next eligible queued seat."""
        if not outcome or not outcome.get("next") or not outcome["next"].get("selected"):
            return None
        member = outcome["next"]["member"]
        group = outcome["next"]["group"]
        now = _now()
        self._conn.execute(
            "UPDATE tasks SET assignee_id=?, assignee_name=?,"
            " seat_pool_id=?, seat_pool_member_id=?, seat_pool_task_type=?,"
            " claimed_by_id=NULL, claimed_by_name=NULL, lease_until=NULL,"
            " reserved_for_id=CASE WHEN reserved_for_id IS NULL"
            " OR reserved_until IS NULL OR reserved_until<=? THEN NULL"
            " ELSE ? END,"
            " reserved_until=CASE WHEN reserved_for_id IS NULL"
            " OR reserved_until IS NULL OR reserved_until<=? THEN NULL"
            " ELSE ? END,"
            " state=?, decision_reason=?, updated_at=? WHERE task_id=?",
            (member["agent_id"], member["alias"] or member["agent_id"],
             group["pool_id"], member["member_id"],
             task.get("seat_pool_task_type"),
             now, member["agent_id"], now, now + self.lease_seconds,
             QUEUED, None, now,
             task["task_id"]))
        self._event(task["task_id"], member["alias"] or member["agent_id"],
                    "pool_switched", f"号池切换到席位 {member['agent_id']}",
                    actor_id=member["agent_id"])
        return member

    def create_task(self, project_id, goal, assignee_id, assignee_name,
                    reviewer_id=None, reviewer_name=None, title=None,
                    created_by="owner", idempotency_key=None,
                    channel_id=None, source_message_id=None,
                    dispatch_route=None, grant_id=None, depends_on=None,
                    pool_binding=None, kind="work", parent_id=None):
        goal = _text(goal, "goal", MAX_GOAL_CHARS)
        project_id = _text(project_id, "project_id", 120)
        # Dependency validation runs before any write: a bad
        # depends_on rejects the create outright, so the retry loop
        # below never carries a half-created task with edges missing.
        pool_binding = self._normalize_pool_binding(pool_binding)
        if depends_on:
            try:
                depends_on = self._flow.validate_dependencies(depends_on)
            except TaskFlowError as exc:
                raise PlatformError(exc.message, exc.http_status, exc.code)
        title = (title.strip()[:100] if isinstance(title, str) and title.strip()
                 else goal.splitlines()[0][:100])
        # Dispatched review tasks (verdict-landing fix 2026-12-23): a
        # coordinator/owner may formally dispatch a review of an
        # existing work task. kind must be explicit and bound to its
        # parent; silently building it as kind='work' (the old
        # behaviour, since start_task had no kind at all) made the
        # verdict impossible to land (submit_verdict refuses work
        # tasks). Fail closed on every malformed combination.
        if kind not in ("work", "review"):
            raise PlatformError("kind 只能是 work 或 review", 400,
                                "invalid_task_kind")
        parent = None
        if kind == "review":
            if not parent_id or not isinstance(parent_id, str):
                raise PlatformError(
                    "派审查单必须带 parent_task_id（被审的开发任务）",
                    400, "review_parent_required")
            if depends_on:
                raise PlatformError("审查单不能带 depends_on", 400,
                                    "review_depends_on_forbidden")
            if pool_binding:
                raise PlatformError("审查单不能走号池派单", 400,
                                    "review_pool_forbidden")
            parent = self._row(parent_id)
            if parent is None or parent["kind"] != "work":
                raise PlatformError("被审的父任务不存在或不是开发任务",
                                    404, "review_parent_not_found")
            if parent["state"] != REVIEWING:
                # Fail closed at dispatch too: a review child of a
                # queued/claimed/approved/cancelled parent could only
                # ever 409 at verdict time (review 2026-12-23 r2).
                raise PlatformError(
                    "被审的父任务不在审查中，不能派审查单"
                    f"（state={parent['state']}）",
                    409, "parent_not_reviewing")
            if assignee_id is not None and assignee_id in (
                    parent["assignee_id"], parent["claimed_by_id"]):
                raise PlatformError(
                    "审查人不能是父任务的执行者（防自审）", 409,
                    "self_review_forbidden")
            # The assignee IS the designated reviewer; a conflicting
            # reviewer argument is refused instead of silently split.
            if reviewer_id is not None and assignee_id is not None \
                    and reviewer_id != assignee_id:
                raise PlatformError(
                    "审查单的 agent 与 reviewer 必须是同一审查席位",
                    400, "review_reviewer_conflict")
            if reviewer_id is None:
                reviewer_id, reviewer_name = assignee_id, assignee_name
            project_id = parent["project_id"]
            if channel_id is None:
                channel_id = parent.get("channel_id")
        elif parent_id:
            raise PlatformError("只有审查单能带 parent_task_id", 400,
                                "parent_only_for_review")
        # F6: a named source message must exist and belong to the named
        # channel; a cross-channel backlink is rejected, never stored.
        if source_message_id and not channel_id:
            raise PlatformError("指定来源消息必须同时给出频道", 400,
                          "source_channel_required")
        if channel_id and source_message_id:
            mrow = self._conn.execute(
                "SELECT channel_id FROM messages WHERE id=?",
                (source_message_id,)).fetchone()
            if mrow is None:
                raise PlatformError("来源消息不存在", 400, "source_message_not_found")
            if mrow["channel_id"] != channel_id:
                raise PlatformError("来源消息不属于指定频道", 400,
                              "source_message_channel_mismatch")
        # F3: the idempotency key is claimed inside the creation
        # transaction against a UNIQUE key table, bound to a hash of the
        # request content. Same key + same content returns the original
        # task (even under true concurrency across store instances);
        # same key + different content is a conflict, never a silent
        # alias. Keys recorded by the pre-F3 mechanism still resolve.
        request_hash = None
        if idempotency_key:
            request_hash = hashlib.sha256(json.dumps(
                {"project_id": project_id, "goal": goal, "title": title,
                 "assignee_id": assignee_id, "reviewer_id": reviewer_id,
                 "kind": kind, "parent_id": parent_id,
                 "channel_id": channel_id,
                 "source_message_id": source_message_id,
                 "created_by": created_by, "pool_binding": pool_binding},
                sort_keys=True).encode("utf-8")).hexdigest()
        task_id = _new_id()
        now = _now()
        attempts = 0
        sp_active = False
        while True:
            try:
                with self._lock:
                    if idempotency_key:
                        row = self._conn.execute(
                            "SELECT task_id, request_hash"
                            " FROM task_idempotency"
                            " WHERE created_by=? AND idempotency_key=?",
                            (created_by, idempotency_key)).fetchone()
                        if row is not None:
                            if row["request_hash"] != request_hash:
                                raise PlatformError(
                                    "idempotency_key 已用于不同内容的请求",
                                    409, "idempotency_conflict")
                            return self._row(row["task_id"])
                        legacy = self._conn.execute(
                            "SELECT task_id FROM tasks WHERE created_by=?"
                            " AND task_id IN"
                            " (SELECT task_id FROM idempotency"
                            " WHERE action='start_task' AND attempt_id=?)",
                            (created_by, idempotency_key)).fetchone()
                        if legacy is not None:
                            return self._row(legacy["task_id"])
                        if self._txn_depth:
                            self._conn.execute("SAVEPOINT ct_claim")
                            sp_active = True
                        self._conn.execute(
                            "INSERT INTO task_idempotency"
                            " (created_by, idempotency_key, task_id,"
                            " request_hash, created_at) VALUES (?,?,?,?,?)",
                            (created_by, idempotency_key, task_id,
                             request_hash, now))
                    if dispatch_route is None:
                        # The route is decided here, once, from the
                        # assignee's declared seats at creation time,
                        # and persisted on the row; nothing downstream
                        # ever recomputes it (remediation 2026-11-30).
                        dispatch_route = "app" if (
                            channel_id
                            and self.assignee_app_routed(assignee_id)
                        ) else "claim"
                    self._conn.execute(
                        "INSERT INTO tasks (task_id, project_id, kind, parent_id, assignee_id,"
                        " assignee_name, reviewer_id, reviewer_name,"
                        " assigned_reviewer_id, assigned_reviewer_name,"
                        " title, goal, state,"
                        " round, max_rounds, created_at, updated_at, created_by,"
                        " channel_id, source_message_id, dispatch_route, grant_id,"
                        " seat_pool_id, seat_pool_member_id, seat_pool_task_type,"
                        " seat_pool_quota_charged, bound_generation,"
                        " summary, branch, commit_sha, pr_url)"
                        " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        (task_id, project_id, kind, parent_id, assignee_id, assignee_name,
                         reviewer_id, reviewer_name, reviewer_id, reviewer_name,
                         title, goal, QUEUED,
                         parent["round"] if parent else 1,
                         parent["max_rounds"] if parent else 3, now, now,
                         created_by, channel_id, source_message_id,
                         dispatch_route, grant_id,
                         pool_binding["pool_id"] if pool_binding else None,
                         pool_binding["member_id"] if pool_binding else None,
                         pool_binding["task_type"] if pool_binding else None, 0.0,
                         int(parent["attempt"] or 0) if parent else None,
                         parent.get("summary") if parent else None,
                         parent.get("branch") if parent else None,
                         parent.get("commit_sha") if parent else None,
                         parent.get("pr_url") if parent else None))
                    self._event(task_id, created_by, "created",
                                f"任务已派给 {assignee_name}" if assignee_name
                                else "任务已进入公开队列，未指定执行者，等待任意席位领取",
                                actor_id=created_by, generation=0)
                    if depends_on:
                        # Edges + ledger + initial flow state commit
                        # together with the task row (same txn).
                        self._flow.record_dependencies(
                            task_id, depends_on, actor=created_by)
                    if idempotency_key:
                        self._record_attempt(task_id, "start_task", idempotency_key,
                                             {"task_id": task_id})
                    # P0-2 (G1) r2: record the wake outbox row in the
                    # SAME transaction as the task, so a crash between
                    # commit and wake can no longer lose the wake. The
                    # row is delivered right after commit below. A
                    # recording failure is NOT caught here: it aborts
                    # the whole create (the handler below rolls the
                    # task back), so a task can never commit without
                    # its wake row. There is no post-commit backfill.
                    wake_recorded = False
                    if self.wake_outbox is not None:
                        report = self.wake_outbox.record_pending_for_task(
                            {"task_id": task_id, "project_id": project_id,
                             "kind": kind, "parent_id": parent_id,
                             "assignee_id": assignee_id,
                             "assignee_name": assignee_name,
                             "reviewer_id": reviewer_id,
                             "reviewer_name": reviewer_name,
                             "title": title, "goal": goal,
                             "state": QUEUED, "round": 1, "max_rounds": 3,
                             "created_by": created_by,
                             "channel_id": channel_id,
                             "source_message_id": source_message_id,
                             "dispatch_route": dispatch_route,
                             "grant_id": grant_id, "created_at": now},
                            source_agent_id=created_by)
                        wake_recorded = bool(report.get("recorded"))
                    self._commit()
                    if sp_active:
                        self._conn.execute("RELEASE ct_claim")
                        sp_active = False
                if self.wake_outbox is not None and wake_recorded:
                    # App-seat dispatch rows are owned by SeatRegistry and
                    # unchanged here. This hook only delivers a wake for a
                    # seat the wake engine registered under a webhook
                    # transport; the row itself was recorded inside the
                    # task transaction above. Delivery failures live on
                    # the outbox row (the pump reaps them); a defensive
                    # guard keeps an outbox defect from rolling an
                    # already-committed task back. There is no
                    # post-commit backfill: a task whose row was not
                    # recorded never reaches this point, because the
                    # recording failure rolls the whole create back.
                    try:
                        self.wake_outbox.deliver_pending(
                            kind="dispatch", target=assignee_id,
                            ref_id=task_id, limit=1)
                    except Exception:
                        pass
                return self._row(task_id)
            except (sqlite3.IntegrityError, sqlite3.OperationalError) as exc:
                # A concurrent creator claimed the key first (unique
                # violation) or the database was momentarily locked:
                # roll back and let the next pass resolve the winner.
                if sp_active:
                    try:
                        self._conn.execute("ROLLBACK TO ct_claim")
                        self._conn.execute("RELEASE ct_claim")
                    except sqlite3.Error:
                        pass
                    sp_active = False
                elif self._txn_depth == 0:
                    # A coordinated dispatch owns the outer transaction.
                    # Rolling it back here leaves create_task_coordinated
                    # with no transaction to close, which masks the real
                    # error as "cannot commit - no transaction is active".
                    try:
                        self._conn.rollback()
                    except sqlite3.Error:
                        pass
                if isinstance(exc, sqlite3.OperationalError) \
                        and "locked" not in str(exc):
                    raise
                attempts += 1
                if attempts > 100:
                    raise
                time.sleep(0.01)
            except BaseException:
                # P0-2 (G1) r2: any other in-transaction failure (a
                # non-sqlite outbox recording failure, a corrupt
                # database, ...) rolls the task back too: the state
                # transaction must never commit without its wake row.
                # No retry here: only momentary lock contention is
                # retried, above.
                if sp_active:
                    try:
                        self._conn.execute("ROLLBACK TO ct_claim")
                        self._conn.execute("RELEASE ct_claim")
                    except sqlite3.Error:
                        pass
                    sp_active = False
                elif self._txn_depth == 0:
                    try:
                        self._conn.rollback()
                    except sqlite3.Error:
                        pass
                raise

    def creator_grant_active(self, task):
        """True unless the task was created under a coordinator grant
        that no longer covers it. Used at every execution gate
        (dispatch send, seat ack, claim, sweep) so a revocation stops
        a not-yet-started task everywhere.

        The judgement reads the grant record, never the creator's
        current scopes (remediation 2026-11-30): removing the
        coordinator scope must not resurrect a task whose grant was
        revoked. Tasks stamped with grant_id check that grant row
        directly. Legacy tasks without a stamp check whether the
        creator ever held a grant covering this project/channel - if
        so, an active one is required; creators that never held one
        (owner, the assignee itself, helpers) are not grant-bound."""
        gid = task.get("grant_id")
        if gid:
            row = self._conn.execute(
                "SELECT revoked_at FROM coordinator_grants"
                " WHERE grant_id=?", (gid,)).fetchone()
            return row is not None and row["revoked_at"] is None
        creator = task.get("created_by")
        if not creator or creator == "owner":
            return True
        ever = self._conn.execute(
            "SELECT 1 FROM coordinator_grants WHERE agent_id=?"
            " AND project_id=? AND (cloud_channel_id IS NULL"
            " OR cloud_channel_id=?) LIMIT 1",
            (creator, task.get("project_id"),
             task.get("channel_id"))).fetchone()
        if ever is None:
            return True
        # The task was authorized by SOME grant that existed when it
        # was created. A grant issued only afterwards must not
        # retroactively resurrect it after the original was revoked
        # (review cb316483): require an active grant that already
        # existed at the task's creation time - being still active,
        # it was never revoked in between.
        created = task.get("created_at") or 0
        for g in self.active_grants(creator):
            if g["project_id"] != task.get("project_id"):
                continue
            if g["cloud_channel_id"] is not None \
                    and g["cloud_channel_id"] != task.get("channel_id"):
                continue
            if g["created_at"] <= created:
                return True
        return False

    # Platforms the native WhereverCode App declares when it registers a seat
    # instance. Bridges and token-only seats declare their own platform
    # strings (e.g. "android-termux", "macos", "linux", "server").
    APP_ROUTE_PLATFORMS = ("ios", "android")

    def assignee_app_routed(self, agent_id):
        """Creation-time declared-route probe (defect fix, 2026-11-30).

        An assignee is App-routed when it has declared an App seat by
        registering a seat instance with a native App platform. The
        declaration - not instance liveness, freshness or count - is
        the routing key. This probe is consulted exactly once, when a
        task is created; the result is persisted on the task row as
        dispatch_route and never recomputed for an existing task
        (remediation 2026-11-30), so a seat that registers or
        unregisters later cannot re-lane tasks that already exist.
        """
        if not isinstance(agent_id, str) or not agent_id:
            return False
        row = self._conn.execute(
            "SELECT 1 FROM seat_instances WHERE agent_id=?"
            " AND lower(platform) IN (?,?) LIMIT 1",
            (agent_id,) + self.APP_ROUTE_PLATFORMS).fetchone()
        return row is not None

    def create_task_coordinated(self, caller_id, project_id, goal,
                                assignee_id, assignee_name, reviewer_id=None,
                                reviewer_name=None, title=None,
                                channel_id=None, source_message_id=None,
                                idempotency_key=None, depends_on=None,
                                pool_binding=None, kind="work",
                                parent_id=None):
        """Atomic coordinator dispatch (F2). The grant check, membership
        checks, task creation (with its idempotency claim) and the
        persistent dispatch outbox row are committed under one store
        lock, so there is no window in which a revocation can strand a
        created-but-unauthorized task. Revocation effective point: a
        dispatch whose atomic section commits before the revoke was
        authorized at commit time; any dispatch attempted after the
        revoke commits is rejected and creates nothing."""
        self._begin_atomic()
        try:
            if not self.has_grant(caller_id, project_id, channel_id):
                raise PlatformError("没有该项目/频道的 coordinator 授权",
                              403, "grant_required")
            if channel_id is not None:
                if assignee_id is not None and pool_binding is None and \
                        self.get_member_role(channel_id, assignee_id) is None:
                    raise PlatformError("负责的 Agent 不是该频道成员，不能派单",
                                  409, "assignee_not_member")
                if reviewer_id is not None and \
                        self.get_member_role(channel_id, reviewer_id) is None:
                    raise PlatformError("审查的 Agent 不是该频道成员，不能派单",
                                  409, "reviewer_not_member")
            grant = self.authorizing_grant(caller_id, project_id,
                                           channel_id)
            task = self.create_task(
                project_id, goal, assignee_id, assignee_name,
                reviewer_id=reviewer_id, reviewer_name=reviewer_name,
                title=title, created_by=caller_id,
                idempotency_key=idempotency_key, channel_id=channel_id,
                source_message_id=source_message_id,
                grant_id=grant["grant_id"] if grant else None,
                depends_on=depends_on, pool_binding=pool_binding,
                kind=kind, parent_id=parent_id)
            if task["dispatch_route"] == "app":
                # Atomic delivery: the outbox row is part of the same
                # transaction — any failure rolls the whole create
                # back. (An earlier version silently swallowed errors
                # here on the theory that the seats table might not
                # exist; __init__ now ensures the table, so there is
                # nothing left to tolerate.) Claim-routed assignees
                # (no declared App seat) get no outbox row: their task
                # stays queued for the agent task queue instead of
                # parking forever in a dispatch lane nobody can ack.
                self._conn.execute(
                    "INSERT OR IGNORE INTO app_seat_dispatches"
                    " (task_id, agent_id, cloud_channel_id, status,"
                    " created_at) VALUES (?,?,?,'pending',?)",
                    (task["task_id"], assignee_id, channel_id, _now()))
        except BaseException:
            self._end_atomic(ok=False)
            raise
        self._end_atomic(ok=True)
        return task

    def ensure_review_children(self, reviewer_id=None):
        """Legacy repair: a work task in REVIEWING must have an open
        review child assigned to its reviewer (or unbound in the pool).
        Older pack-lane submissions opened the child only after diff
        delivery, so a dead pack seat stranded the review forever and
        the reviewer could never claim it. Idempotent."""
        with self._lock:
            query = ("SELECT * FROM tasks WHERE kind='work' AND state=?")
            values = [REVIEWING]
            if reviewer_id is not None:
                query += " AND reviewer_id=?"
                values.append(reviewer_id)
            rows = [dict(r) for r in self._conn.execute(query, values).fetchall()]
            opened = []
            for work in rows:
                child = self._conn.execute(
                    "SELECT task_id FROM tasks WHERE parent_id=? AND kind='review'"
                    " AND state NOT IN (?,?) ORDER BY created_at DESC LIMIT 1",
                    (work["task_id"], DONE, CANCELLED)).fetchone()
                if child is not None:
                    continue
                rid = self._open_review(
                    work, summary=work.get("summary"), branch=work.get("branch"),
                    commit=work.get("commit_sha"), pr_url=work.get("pr_url"))
                self._event(work["task_id"], "平台", "review_opened",
                            f"已交给 {work['reviewer_name']} 审查"
                            if work.get("reviewer_id") else
                            "未指定审查人：已进入公开审查池，等待 coordinator 席位领取审查")
                opened.append(rid)
            if opened:
                self._commit()
            return opened

    def for_assignee(self, agent_id):
        """Tasks an agent may act on: its own dispatched/queued/claimed tasks, FIFO.

        Public pool (Funk ruling 2026-12-06, task c616dda3): a queued
        task with NO assignee - an unbound work task, or an unbound
        review child - is listed for EVERY seat in its scope, so an
        unbound task can never again sit invisible while it waits
        (the 37e4903b / 177f1c9e failure). Listing is not claiming:
        review-pool claims stay fenced to coordinator-scope seats
        in claim_task.

        Scope (r2, ChatGPT items 1-2; r3 channel-less fail-closed):
        a pool task is listed only when _pool_scope_ok passes for
        the caller - channel member, project/channel grant holder,
        or, for a channel-less task, a project-wide grant holder.
        A cross-project / cross-channel seat never sees another
        scope's pool metadata. The same predicate gates the claim,
        so list and claim can never disagree.

        Blocked tasks (waiting on dependencies) are listed too, so the
        assignee can see what is coming; claim_task still refuses them
        until the flow layer releases them to queued."""
        self.expire_leases()
        self.ensure_review_children(reviewer_id=agent_id)
        rows = self._conn.execute(
            "SELECT * FROM tasks WHERE (state IN (?,?,?,?)"
            " AND (assignee_id=? OR claimed_by_id=?)) OR"
            " (state IN (?,?) AND kind='work' AND rework_pending=1"
            " AND assignee_id=? AND round<max_rounds) OR"
            " (state=? AND assignee_id IS NULL AND kind IN ('work','review'))"
            " ORDER BY created_at",
            (DISPATCHED, QUEUED, CLAIMED, BLOCKED, agent_id, agent_id,
             NEEDS_DECISION, APPROVED, agent_id, QUEUED)).fetchall()
        visible = []
        for r in rows:
            d = dict(r)
            if d.get("assignee_id") is None \
                    and not self._pool_scope_ok(agent_id, d):
                continue
            visible.append(d)
        return visible

    def recover_task_flow(self):
        """Startup reconciliation for the dependency DAG + recovery
        ledger (taskflow.py). Idempotent; safe to call on every boot
        and again at runtime. Returns the recovery report."""
        if self._flow is None:
            return None
        with self._lock:
            report = self._flow.recover()
            self._conn.commit()
            return report

    def summary_for_assignee(self, agent_id, agent_name=None, project_id=None,
                             sweep=True):
        """Read-only grouped summary of this seat's active (non-terminal) tasks.

        sweep=True (default) runs the lease sweep first, as before. Callers
        that must not write (read-only composite tools) pass sweep=False;
        expired claims are then shown with their effective state (queued).
        """
        if sweep:
            self.expire_leases()
        now = _now()
        query = (
            "SELECT * FROM tasks WHERE state NOT IN (?,?)"
            " AND (assignee_id=? OR claimed_by_id=?)"
        )
        values = [DONE, CANCELLED, agent_id, agent_id]
        if project_id:
            query += " AND project_id=?"
            values.append(project_id)
        query += " ORDER BY updated_at DESC, created_at ASC"
        rows = [dict(r) for r in self._conn.execute(query, values).fetchall()]
        groups = {
            "pending_claim": [],
            "in_progress": [],
            "in_review": [],
            "awaiting_decision": [],
        }
        actionable = 0
        for row in rows:
            st = _effective_task_state(row, now)
            lease_until = row.get("lease_until")
            if st == QUEUED and row["state"] == CLAIMED:
                # Expired claim, read-only projection: the lease has lapsed.
                lease_until = None
                lease_remaining = None
            else:
                lease_remaining = (
                    max(0, int(lease_until - now))
                    if isinstance(lease_until, (int, float)) else None
                )
            rework_pending = bool(row.get("rework_pending"))
            item = {
                "task_id": row["task_id"],
                "project_id": row["project_id"],
                "kind": row["kind"],
                "title": row["title"],
                "state": st,
                "state_label": STATE_LABELS.get(st, st),
                "round": row["round"],
                "max_rounds": row["max_rounds"],
                "version": row.get("version", 1),
                "rework_pending": rework_pending,
                "lease_until": lease_until,
                "lease_remaining_seconds": lease_remaining,
                "updated_at": row["updated_at"],
            }
            if st in (QUEUED, DISPATCHED):
                groups["pending_claim"].append(item)
                actionable += 1
            elif st == CLAIMED:
                groups["in_progress"].append(item)
                actionable += 1
            elif st in (SUBMITTED, REVIEWING):
                groups["in_review"].append(item)
            elif st in (NEEDS_DECISION, APPROVED):
                groups["awaiting_decision"].append(item)
                if (row["kind"] == "work" and rework_pending
                        and row["assignee_id"] == agent_id
                        and row["round"] < row["max_rounds"]):
                    actionable += 1
        counts = {k: len(v) for k, v in groups.items()}
        return {
            "agent_id": agent_id,
            "agent_name": agent_name,
            "project_id": project_id or None,
            "total": len(rows),
            "actionable": actionable,
            "counts": counts,
            "groups": groups,
        }

    def _work_context_task_item(self, row, now):
        st = _effective_task_state(row, now)
        lease_until = row.get("lease_until")
        if st == QUEUED and row["state"] == CLAIMED:
            # Expired claim, read-only projection: the lease has lapsed.
            lease_until = None
            lease_remaining = None
        else:
            lease_remaining = (
                max(0, int(lease_until - now))
                if isinstance(lease_until, (int, float)) else None
            )
        return {
            "task_id": row["task_id"],
            "project_id": row["project_id"],
            "kind": row["kind"],
            "title": row["title"],
            "state": st,
            "state_label": STATE_LABELS.get(st, st),
            "round": row["round"],
            "max_rounds": row["max_rounds"],
            "version": row.get("version", 1),
            "rework_pending": bool(row.get("rework_pending")),
            "lease_until": lease_until,
            "lease_remaining_seconds": lease_remaining,
            "updated_at": row["updated_at"],
        }

    @staticmethod
    def _work_context_event_item(event):
        text = event.get("text") or ""
        return {
            "seq": event["seq"],
            "task_id": event["task_id"],
            "at": event["at"],
            "who": event.get("who"),
            "kind": event["kind"],
            "text_preview": text[:200],
            "actor_id": event.get("actor_id"),
            "generation": event.get("generation"),
        }

    def work_context(self, agent_id, agent_name=None, project_id=None,
                     event_limit=10):
        """Read-only seat context: own active tasks, reviewer tasks, recent events.

        Strictly read-only: never runs the lease sweep. Expired claims are
        shown with their effective state (queued) and no lease.
        """
        now = _now()
        project_id = project_id or None
        event_limit = max(1, min(int(event_limit or _WORK_CONTEXT_DEFAULT_EVENT_LIMIT),
                                 _WORK_CONTEXT_MAX_EVENT_LIMIT))
        my_tasks = self.summary_for_assignee(
            agent_id, agent_name=agent_name, project_id=project_id, sweep=False)

        review_query = (
            "SELECT * FROM tasks WHERE state NOT IN (?,?) AND reviewer_id=?")
        review_values = [DONE, CANCELLED, agent_id]
        if project_id:
            review_query += " AND project_id=?"
            review_values.append(project_id)
        review_query += " ORDER BY updated_at DESC, created_at ASC"
        review_rows = [dict(r) for r in self._conn.execute(
            review_query, review_values).fetchall()]
        review_items = [self._work_context_task_item(row, now)
                        for row in review_rows]

        event_query = (
            "SELECT e.seq, e.task_id, e.at, e.who, e.kind, e.text,"
            " e.actor_id, e.generation"
            " FROM task_events e JOIN tasks t ON t.task_id=e.task_id"
            " WHERE t.state NOT IN (?,?)"
            " AND (t.assignee_id=? OR t.claimed_by_id=? OR t.reviewer_id=?)")
        event_values = [DONE, CANCELLED, agent_id, agent_id, agent_id]
        if project_id:
            event_query += " AND t.project_id=?"
            event_values.append(project_id)
        event_query += " ORDER BY e.seq DESC LIMIT ?"
        event_values.append(event_limit)
        event_rows = [dict(r) for r in self._conn.execute(
            event_query, event_values).fetchall()]
        event_items = [self._work_context_event_item(event)
                       for event in event_rows]
        return {
            "agent_id": agent_id,
            "agent_name": agent_name,
            "project_id": project_id,
            "my_tasks": my_tasks,
            "review_tasks": {
                "count": len(review_items),
                "items": review_items,
            },
            "recent_events": {
                "count": len(event_items),
                "limit": event_limit,
                "items": event_items,
            },
        }

    def for_owner(self, project_id=None, limit=50, offset=0, kind="work",
                  parent_id=None, state=None, assignee_id=None,
                  after_task_id=None):
        """Task listing behind list_tasks. kind defaults to "work" (the
        historical behaviour every existing caller relies on); pass
        kind=None for all kinds, or "review"/"pack" plus the optional
        parent/state/assignee filters to discover child tasks - e.g. the
        review children of a work task (task b87764d6: coordinators
        could not locate other seats' review children at all, because
        this query hard-filtered kind='work' and list_my_tasks only
        ever shows the caller's own queue)."""
        self.expire_leases()
        query = "SELECT * FROM tasks WHERE 1=1"
        values = []
        if kind is not None:
            query += " AND kind=?"
            values.append(kind)
        if project_id:
            query += " AND project_id=?"
            values.append(project_id)
        if parent_id is not None:
            query += " AND parent_id=?"
            values.append(parent_id)
        if state is not None:
            query += " AND state=?"
            values.append(state)
        if assignee_id is not None:
            query += " AND assignee_id=?"
            values.append(assignee_id)
        if after_task_id is not None:
            # Cursor continuation (e0bb92ba r2, integrated 2cdb4ea2):
            # the cursor names the last record of the previous page in
            # this listing's own ordering (updated_at DESC, task_id
            # DESC); the next page is everything strictly after it,
            # resolved in SQL. A cursor outside this listing's filtered
            # set is a hard error, never a silent restart.
            crow = self._conn.execute(
                "SELECT updated_at, task_id, kind, project_id, parent_id,"
                " state, assignee_id FROM tasks WHERE task_id=?",
                (after_task_id,)).fetchone()
            if crow is None \
                    or (kind is not None and crow["kind"] != kind) \
                    or (project_id and crow["project_id"] != project_id) \
                    or (parent_id is not None
                        and crow["parent_id"] != parent_id) \
                    or (state is not None and crow["state"] != state) \
                    or (assignee_id is not None
                        and crow["assignee_id"] != assignee_id):
                raise PlatformError("续页游标不在当前列表范围内", 400,
                              "invalid_cursor")
            query += (" AND (updated_at < ?"
                      " OR (updated_at = ? AND task_id < ?))")
            values += [crow["updated_at"], crow["updated_at"],
                       crow["task_id"]]
        query += " ORDER BY updated_at DESC, task_id DESC LIMIT ? OFFSET ?"
        values += [max(1, min(int(limit), 200)), max(0, int(offset))]
        rows = self._conn.execute(query, values).fetchall()
        return self._with_effective_channel([dict(r) for r in rows])

    # -- coordinator grants (P0 management plane, 2026-11-30) --------------
    def grant_coordinator(self, granted_by, agent_id, project_id,
                          cloud_channel_id=None):
        target = self.get_agent(agent_id) if isinstance(agent_id, str) else None
        if target is None:
            raise PlatformError(f"agent {agent_id} 不存在", 404, "agent_not_found")
        if "coordinator" not in (target.get("scopes") or []):
            raise PlatformError("目标 Agent 没有 coordinator scope，不能授权",
                          409, "not_coordinator")
        project_id = _text(project_id, "project_id", 120)
        if cloud_channel_id is not None:
            if not isinstance(cloud_channel_id, str) or not cloud_channel_id.strip():
                raise PlatformError("cloud_channel_id 必须是非空字符串")
            if not self.channel_exists(cloud_channel_id):
                raise PlatformError("频道不存在", 404, "channel_not_found")
        grant_id = _new_id()
        now = _now()
        with self._lock:
            self._conn.execute(
                "INSERT INTO coordinator_grants (grant_id, agent_id, project_id,"
                " cloud_channel_id, granted_by, created_at, revoked_at)"
                " VALUES (?,?,?,?,?,?,NULL)",
                (grant_id, agent_id, project_id, cloud_channel_id,
                 granted_by, now))
            self._conn.commit()
        return {"grant_id": grant_id, "agent_id": agent_id,
                "project_id": project_id, "cloud_channel_id": cloud_channel_id,
                "granted_by": granted_by, "created_at": now}

    def revoke_coordinator(self, agent_id, project_id=None,
                           cloud_channel_id=None):
        # Inside a write transaction so a revocation is always ordered
        # cleanly against an in-flight gated write (submit_work /
        # apply_task_event): it either lands before the gate check or
        # waits until that write commits — never in between. Filters
        # are optional: an omitted project/channel revokes across all.
        query = ("UPDATE coordinator_grants SET revoked_at=?"
                 " WHERE agent_id=? AND revoked_at IS NULL")
        values = [_now(), agent_id]
        if project_id is not None:
            query += " AND project_id=?"
            values.append(project_id)
        if cloud_channel_id is not None:
            query += " AND cloud_channel_id=?"
            values.append(cloud_channel_id)
        self._begin_atomic()
        try:
            cur = self._conn.execute(query, values)
        except BaseException:
            self._end_atomic(ok=False)
            raise
        self._end_atomic(ok=True)
        return {"revoked": cur.rowcount}
    def active_grants(self, agent_id):
        rows = self._conn.execute(
            "SELECT grant_id, agent_id, project_id, cloud_channel_id,"
            " granted_by, created_at FROM coordinator_grants"
            " WHERE agent_id=? AND revoked_at IS NULL ORDER BY created_at",
            (agent_id,)).fetchall()
        return [dict(r) for r in rows]

    def coordinator_projects(self, agent_id):
        return sorted({g["project_id"] for g in self.active_grants(agent_id)})

    def resolve_coordinator_project(self, agent_id, project_id):
        """Resolve a caller-supplied project_id (exact ID or unique prefix)
        against this agent's active coordinator grants. Returns the canonical
        full project_id on exact match or unique prefix match; returns None
        when empty/non-str, unmatched, or ambiguous across multiple grants."""
        if not isinstance(project_id, str) or not project_id:
            return None
        projects = self.coordinator_projects(agent_id)
        if project_id in projects:
            return project_id
        matches = [p for p in projects if p.startswith(project_id)]
        if len(matches) == 1:
            return matches[0]
        return None

    def authorizing_grant(self, agent_id, project_id,
                          cloud_channel_id=None):
        """The active grant that authorizes this caller for the given
        project/channel, or None. The grant_id is stamped on tasks
        created under it, so later gates judge that exact grant row -
        not the caller's current scopes - when deciding whether the
        task may still be dispatched, acked or claimed."""
        for g in self.active_grants(agent_id):
            if g["project_id"] != project_id:
                continue
            if g["cloud_channel_id"] is None:
                return g
            if cloud_channel_id is not None \
                    and g["cloud_channel_id"] == cloud_channel_id:
                return g
        return None

    def has_grant(self, agent_id, project_id, cloud_channel_id=None):
        for g in self.active_grants(agent_id):
            if g["project_id"] != project_id:
                continue
            if g["cloud_channel_id"] is None:
                return True
            if cloud_channel_id is not None \
                    and g["cloud_channel_id"] == cloud_channel_id:
                return True
        return False

    def _effective_channel_id(self, task):
        """Parent-authoritative channel attribution (b87764d6 r2/r3):
        a child created before the r1 inheritance fix carries no
        channel of its own; its channel is its parent's. An explicitly
        set channel_id always stands - this never overwrites one.
        Empty string counts as unset on BOTH levels (r3: the SQL side
        uses NULLIF for the same rule, so the two can never disagree),
        and inheritance only ever flows from a SAME-PROJECT parent -
        a cross-project parent link is anomalous and attributes
        nothing (fail-closed)."""
        channel_id = task.get("channel_id") or None
        if channel_id:
            return channel_id
        parent_id = task.get("parent_id")
        if not parent_id:
            return None
        row = self._conn.execute(
            "SELECT channel_id, project_id FROM tasks WHERE task_id=?",
            (parent_id,)).fetchone()
        if row is None or row["project_id"] != task.get("project_id"):
            return None
        return row["channel_id"] or None

    def _with_effective_channel(self, rows):
        """Batch version of _effective_channel_id for listing paths:
        one IN query for all unattributed parents, then fill in.
        Same rules: empty string is unset, and only a same-project
        parent attributes its channel."""
        missing = [r for r in rows
                   if not r.get("channel_id") and r.get("parent_id")]
        if missing:
            marks = ",".join("?" for _ in missing)
            parents = self._conn.execute(
                f"SELECT task_id, channel_id, project_id FROM tasks"
                f" WHERE task_id IN ({marks})",
                [r["parent_id"] for r in missing]).fetchall()
            by_id = {p["task_id"]: p for p in parents}
            for r in missing:
                parent = by_id.get(r["parent_id"])
                if parent is not None \
                        and parent["project_id"] == r.get("project_id"):
                    r["channel_id"] = parent["channel_id"] or None
        return rows

    def _pool_scope_ok(self, agent_id, task):
        """Pool-scope predicate (r2, ChatGPT items 1-2; Funk '多路'
        principle 2026-12-06): a seat belongs to a pool task's scope
        when it is a member of the task's effective channel (any
        role), or holds an active coordinator grant covering the
        task's project (+channel when the grant is channel-scoped -
        same semantics as has_grant). A task with NO channel
        attribution fails closed (r3, ChatGPT r2 review): it is
        visible/claimable only to seats holding an explicit
        project-level grant for its project - a project-wide grant
        (cloud_channel_id NULL); a channel-scoped grant covers no
        channel-less task. No grant: invisible and unclaimable. The
        same predicate gates for_assignee visibility and the claim,
        so the two can never disagree."""
        channel_id = self._effective_channel_id(task)
        if not channel_id:
            return self.has_grant(agent_id, task.get("project_id"), None)
        if self.get_member_role(channel_id, agent_id) is not None:
            return True
        return self.has_grant(agent_id, task.get("project_id"), channel_id)

    def coordinator_task_visible(self, agent_id, task):
        """The single authorization predicate for coordinator reads
        (F1): a project-wide grant sees every task of the project; a
        channel-scoped grant sees only tasks attributed to that exact
        channel. Tasks without channel attribution are NOT visible to
        channel-scoped grants (unattributed = denied by default) -
        except legacy children, whose channel is inherited from the
        parent (see _effective_channel_id)."""
        project_id = task.get("project_id")
        channel_id = self._effective_channel_id(task)
        for g in self.active_grants(agent_id):
            if g["project_id"] != project_id:
                continue
            if g["cloud_channel_id"] is None:
                return True
            if channel_id is not None \
                    and channel_id == g["cloud_channel_id"]:
                return True
        return False

    def _visible_where(self, agent_id, project_id):
        """Shared ACL clause builder for coordinator reads. Returns
        (clauses, values) for the tasks query, or None when the
        caller has no usable grant. Attribution matches the Python
        predicate exactly: NULLIF makes an empty channel_id count as
        unset on both levels, and the parent join only links
        same-project parents (fail-closed)."""
        if project_id is not None:
            resolved = self.resolve_coordinator_project(agent_id, project_id)
            if resolved is None:
                return None
            projects = [resolved]
        else:
            projects = self.coordinator_projects(agent_id)
        if not projects:
            return None
        grants = [g for g in self.active_grants(agent_id)
                  if g["project_id"] in projects]
        if not grants:
            return None
        clauses, values = [], []
        for proj in projects:
            wide = any(g["cloud_channel_id"] is None for g in grants
                       if g["project_id"] == proj)
            chans = sorted({g["cloud_channel_id"] for g in grants
                            if g["project_id"] == proj
                            and g["cloud_channel_id"]})
            if wide:
                clauses.append("(t.project_id=?)")
                values.append(proj)
            elif chans:
                marks = ",".join("?" for _ in chans)
                clauses.append(
                    "(t.project_id=? AND COALESCE("
                    "NULLIF(t.channel_id, ''),"
                    f" NULLIF(p.channel_id, '')) IN ({marks}))")
                values.append(proj)
                values.extend(chans)
        if not clauses:
            return None
        return clauses, values

    _TASK_JOIN = (" FROM tasks t LEFT JOIN tasks p"
                  " ON p.task_id=t.parent_id"
                  " AND p.project_id=t.project_id WHERE (")

    def coordinator_visible_tasks(self, agent_id, project_id=None,
                                  kind="work", parent_id=None, state=None,
                                  assignee_id=None, limit=None, offset=0,
                                  after_task_id=None):
        """Coordinator listing (b87764d6 r2/r3): the authorization
        filter runs IN SQL before any LIMIT, so a page can never be
        emptied by post-filtering and tasks past row 200 can never be
        hidden by other channels' tasks filling the window. Ordering
        is stable (updated_at, task_id) so a page boundary never
        moves between calls.

        r3: LIMIT/OFFSET are pushed into the SQL query - the handler
        no longer fetches the whole visible set to slice one page.
        The grants read and the task query run inside ONE locked
        section, which is the read's linearization point: a revoke
        lands either entirely before it (the read sees no grant) or
        entirely after it (the read completes on the pre-revoke
        grants), never torn between the two."""
        with self._lock:
            where = self._visible_where(agent_id, project_id)
            if where is None:
                return []
            clauses, values = where
            query = "SELECT t.*" + self._TASK_JOIN \
                + " OR ".join(clauses) + ")"
            if kind is not None:
                query += " AND t.kind=?"
                values.append(kind)
            if parent_id is not None:
                query += " AND t.parent_id=?"
                values.append(parent_id)
            if state is not None:
                query += " AND t.state=?"
                values.append(state)
            if assignee_id is not None:
                query += " AND t.assignee_id=?"
                values.append(assignee_id)
            if after_task_id is not None:
                # SQL cursor continuation (2cdb4ea2): the cursor row
                # must itself pass this listing's ACL + filters, then
                # the page is everything strictly after it in the
                # listing's ordering - resolved in SQL, never by
                # slicing a fetched page in the handler.
                # Reuse the listing's own FROM/WHERE (ACL clauses +
                # filters, placeholders already aligned with values)
                # and pin it to the cursor row.
                cquery = "SELECT t.updated_at, t.task_id" \
                    + query[len("SELECT t.*"):] + " AND t.task_id=?"
                cvalues = list(values) + [after_task_id]
                crow = self._conn.execute(cquery, cvalues).fetchone()
                if crow is None:
                    raise PlatformError("续页游标不在当前列表范围内", 400,
                                  "invalid_cursor")
                query += (" AND (t.updated_at < ?"
                          " OR (t.updated_at = ? AND t.task_id < ?))")
                values += [crow["updated_at"], crow["updated_at"],
                           crow["task_id"]]
            query += " ORDER BY t.updated_at DESC, t.task_id DESC"
            if limit is not None:
                query += " LIMIT ? OFFSET ?"
                values.extend([int(limit), int(offset)])
            rows = self._conn.execute(query, values).fetchall()
            return self._with_effective_channel([dict(r) for r in rows])

    def coordinator_events_after(self, agent_id, project_id, after_seq, limit):
        """Filter events by current ACL before paging, without an ID cap."""
        with self._lock:
            where = self._visible_where(agent_id, project_id)
            if where is None:
                return []
            clauses, values = where
            query = ("SELECT e.seq, e.task_id, e.at, e.who, e.kind, e.text"
                     " FROM task_events e JOIN tasks t ON t.task_id=e.task_id"
                     " LEFT JOIN tasks p ON p.task_id=t.parent_id"
                     " AND p.project_id=t.project_id WHERE ("
                     + " OR ".join(clauses) + ") AND e.seq>? ORDER BY e.seq LIMIT ?")
            return [dict(r) for r in self._conn.execute(
                query, [*values, int(after_seq), max(1, min(int(limit), 200))]).fetchall()]

    def coordinator_visible_task_ids(self, agent_id, project_id=None):
        """All task ids passing the visibility predicate. r3: computed
        by the same locked SQL clause builder as the listing path
        (ids only - no full-row fetch, no Python post-filter), so it
        can never disagree with what list_tasks would show. The
        supervision snapshot queries events directly with the ACL predicate."""
        with self._lock:
            where = self._visible_where(agent_id, project_id)
            if where is None:
                return set()
            clauses, values = where
            query = "SELECT t.task_id" + self._TASK_JOIN \
                + " OR ".join(clauses) + ")"
            return {r["task_id"] for r in
                    self._conn.execute(query, values).fetchall()}

    def coordinator_scope_members(self, agent_id, project_id=None):
        """Derive scope from all visible tasks, independent of task page."""
        with self._lock:
            where = self._visible_where(agent_id, project_id)
            channels = set(self.coordinator_scope_channels(agent_id, [], project_id))
            members = set()
            if where is not None:
                clauses, values = where
                tail = self._TASK_JOIN + " OR ".join(clauses) + ")"
                for field, target in (
                    ("COALESCE(NULLIF(t.channel_id,''), NULLIF(p.channel_id,''))", channels),
                    ("t.assignee_id", members), ("t.reviewer_id", members)):
                    rows = self._conn.execute("SELECT DISTINCT " + field + tail, values)
                    target.update(r[0] for r in rows if r[0])
            for cid in channels:
                members.update(self.channel_member_ids(cid))
            return sorted(channels), sorted(members)

    def project_roster_ids(self, project_id):
        """Agent ids with a stake in one project: parties of its tasks
        (assignee, claimant, reviewer) plus members of the channels
        those tasks live in. Empty for a project with no tasks."""
        with self._lock:
            rows = self._conn.execute(
                "SELECT assignee_id, claimed_by_id, reviewer_id, channel_id"
                " FROM tasks WHERE project_id=?", (project_id,)).fetchall()
        ids = set()
        channels = set()
        for r in rows:
            for key in ("assignee_id", "claimed_by_id", "reviewer_id"):
                if r[key]:
                    ids.add(r[key])
            if r["channel_id"]:
                channels.add(r["channel_id"])
        for cid in channels:
            ids.update(self.channel_member_ids(cid))
        return ids

    def coordinator_scope_channels(self, agent_id, visible_tasks,
                                   project_id=None):
        """Channels a coordinator's supervision read may cover: channels
        named by grants plus channels its visible tasks are attributed
        to (this is what makes project-wide grants complete, F6)."""
        if project_id is not None:
            resolved = self.resolve_coordinator_project(agent_id, project_id)
            if resolved is None:
                chans = set()
            else:
                chans = {g["cloud_channel_id"] for g in self.active_grants(agent_id)
                         if g["cloud_channel_id"]
                         and g["project_id"] == resolved}
        else:
            chans = {g["cloud_channel_id"] for g in self.active_grants(agent_id)
                     if g["cloud_channel_id"]}
        for t in visible_tasks:
            if t.get("channel_id"):
                chans.add(t["channel_id"])
        return sorted(chans)

    def _owned_open(self, task_id, agent_id, states):
        row = self._row(task_id)
        if row is None or (row["assignee_id"] != agent_id
                           and row["claimed_by_id"] != agent_id):
            raise PlatformError("任务不存在", 404, "task_not_found")
        if row["state"] not in states:
            raise PlatformError(f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，做不了这一步",
                          409, "task_state_" + row["state"])
        if row["state"] == CLAIMED and row["lease_until"] is not None \
                and row["lease_until"] <= _now():
            raise PlatformError("租约已过期，请重新领取", 409, "stale_attempt")
        return row

    def _session_is_coordinator(self, agent_id, session_scopes):
        """Coordinator check for a claim: the authenticated session's
        scopes when the caller supplies them (alias sessions are
        capped below the canonical seat), else the seat row (direct
        store callers with no session)."""
        if session_scopes is not None:
            return "coordinator" in session_scopes
        agent = self.get_agent(agent_id) or {}
        return "coordinator" in (agent.get("scopes") or "").split(",")

    def _claim_gates(self, row, agent_id, agent_name, public,
                     session_scopes=None):
        """Gates A/B/C for claim_task, the single acquisition point
        for every claim (designated, public work, public review).
        Called inside the caller's BEGIN IMMEDIATE transaction and
        raises before any mutation, so a refusal consumes nothing.

        A - one active task per seat (always, via _check_one_active).
        B - scope (public only): work needs pool scope (channel
            member or project/channel grant, via _pool_scope_ok);
            review needs an active coordinator grant for this
            project+channel on top of the coordinator scope (global
            scope alone is not enough, r2 item 3). Designated claims
            skip B: the coordinator's designation at dispatch IS the
            authorization (可派可领, Funk 2026-12-06) - a designee
            is never refused for not being a channel member.
        C - self-review (kind=review, public and designated): the
            parent must exist (an orphan review fails closed, r2
            item 5) and the claimant must not be the parent's
            executor. Checked before B so the executor always gets
            the self-review refusal, not a scope one."""
        task_id = row["task_id"]
        if row["kind"] == "review":
            parent = self._row(row["parent_id"]) \
                if row.get("parent_id") else None
            if parent is None:
                self._pending_claim_audit = {
                    "task_id": task_id, "agent_id": agent_id,
                    "agent_name": agent_name,
                    "kind": "claim_refused_orphan_review",
                    "text": f"{agent_name} 领取审查单被拒：找不到父任务，"
                            "无法证明不是自审（fail closed）"}
                raise PlatformError(
                    "审查单找不到父任务，无法证明不是自审，已拒绝领取",
                    409, "orphan_review")
            if agent_id in (parent["assignee_id"],
                            parent["claimed_by_id"]):
                self._pending_claim_audit = {
                    "task_id": task_id, "agent_id": agent_id,
                    "agent_name": agent_name,
                    "kind": "claim_refused_self_review",
                    "text": f"{agent_name} 领取审查单被拒："
                            "不能审查自己交付的任务（防自审）"}
                raise PlatformError(
                    "不能领取自己交付的审查单（防自审）",
                    409, "self_review_forbidden")
        if public:
            if row["kind"] == "review":
                # Claim gate (Funk 2026-12-17, xiaodou a124c11e):
                # public-pool self-claim of a review is rejected.
                # Only the assigned reviewer, or a seat formally
                # dispatched by a coordinator (designated assignee,
                # handled by the non-public path), may claim.
                _parent = self._row(row["parent_id"]) if row.get("parent_id") else None
                _assigned = {row.get("assigned_reviewer_id"),
                             (_parent or {}).get("assigned_reviewer_id")}
                # Coordinator controlled claim: coordinator scope +
                # active grant for this project/channel is a formal
                # self-assignment (stamped in claim_task), not a
                # public self-claim. Ordinary seats stay rejected.
                # Session scopes, not the canonical row: an alias
                # (embedded-leg) session capped to agent must not
                # self-assign a public review through the merged
                # seat's coordinator grant.
                _coord = self._session_is_coordinator(
                    agent_id, session_scopes) and \
                    self.has_grant(agent_id, row.get("project_id"),
                                   self._effective_channel_id(row))
                self._claim_formal_review = bool(_coord)
                if agent_id not in _assigned and not _coord:
                    self._pending_claim_audit = {
                        "task_id": task_id, "agent_id": agent_id,
                        "agent_name": agent_name,
                        "kind": "claim_refused_review_not_authorized",
                        "text": f"{agent_name} 领取审查单被拒："
                                "公开池自领不许，只有指定审查人或"
                                "coordinator 正式派单才能领"}
                    raise PlatformError(
                        "审查单不许公开池自领：只有指定审查人或经 "
                        "coordinator 正式派单的席位才能领取",
                        403, "review_claim_not_authorized")
            elif row["kind"] == "work":
                if not self._pool_scope_ok(agent_id, row):
                    self._pending_claim_audit = {
                        "task_id": task_id, "agent_id": agent_id,
                        "agent_name": agent_name,
                        "kind": "claim_refused_scope",
                        "text": f"{agent_name} 领取公开任务被拒："
                                "不在该任务的项目/频道授权范围内"}
                    raise PlatformError(
                        "不在该任务的项目/频道授权范围内，不能领取",
                        403, "pool_scope_required")
        self._check_one_active(agent_id, agent_name, task_id)

    def _rework_gates(self, row, agent_id, agent_name):
        """Gates A/B for start_rework (r2 item 4; Funk '多路'
        principle): the same one-active-task check as claim_task
        (shared _check_one_active) plus, for pool-origin tasks, a
        scope re-check for the bound assignee - a seat removed from
        the channel since the claim cannot restart the round. A
        designated task (r3, ChatGPT r2 review) keeps its original
        binding authorization instead: the coordinator's designation
        IS the authorization, so rework does NOT re-verify pool
        scope, mirroring the claim, which skips gate B for
        designated tasks (可派可领, Funk 2026-12-06) - otherwise a
        non-member designee could claim yet never rework. Gate A
        applies to both origins. Self-review does not apply: rework
        resumes the assignee's own round, it never assigns a new
        reviewer. Called before any mutation, so a refusal consumes
        no round and no rework flag. Origin is the pool_claimed
        marker stamped by claim_task (1 = claimed out of the pool,
        0 = designated)."""
        self._check_one_active(agent_id, agent_name, row["task_id"],
                               what="开启返工")
        if not row.get("pool_claimed"):
            return
        if not self._pool_scope_ok(agent_id, row):
            self._pending_claim_audit = {
                "task_id": row["task_id"], "agent_id": agent_id,
                "agent_name": agent_name, "kind": "claim_refused_scope",
                "text": f"{agent_name} 开启返工被拒：已不在该任务的"
                        "项目/频道授权范围内"}
            raise PlatformError(
                "不在该任务的项目/频道授权范围内，不能开启返工",
                403, "pool_scope_required")

    def claim_task(self, task_id, agent_id, agent_name, expected_version=None, attempt_id=None,
                   session_scopes=None):
        self.expire_leases()
        self._begin_atomic()
        try:
            row = self._row(task_id)
            if row is None:
                raise PlatformError("任务不存在", 404, "task_not_found")
            # Authorization precedes the idempotent replay (same rule
            # as start_rework, review 2026-12-01; r2 replay path): a
            # result cached before the creator grant was revoked must
            # never be replayed after it.
            if not self.creator_grant_active(row):
                raise PlatformError("创建方 coordinator 授权已撤销，任务不可领取",
                              403, "grant_revoked")
            stored = self._check_fencing(row, expected_version, attempt_id, "claim_task")
            if stored is not None:
                self._end_atomic(ok=True)
                return stored
            if row["state"] == CLAIMED:
                if row["claimed_by_id"] == agent_id or row["assignee_id"] == agent_id:
                    # Re-read under this write transaction so a submit
                    # that committed first cannot be rotated from a
                    # stale snapshot. Same generation, same attempt_id.
                    row = self._row(task_id)
                    if row["state"] != CLAIMED or (
                            row["claimed_by_id"] != agent_id
                            and row["assignee_id"] != agent_id):
                        raise PlatformError("任务已被别人领走", 409, "task_state_claimed")
                    result = self._rotate_or_refuse(
                        row, agent_id, agent_name,
                        session_scopes=session_scopes)
                    self._record_attempt(task_id, "claim_task", attempt_id, result)
                    self._end_atomic(ok=True)
                    return result
                raise PlatformError("任务已被别人领走", 409, "task_state_claimed")
            if row["state"] not in (QUEUED, DISPATCHED):
                raise PlatformError(f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，领不了",
                              409, "task_state_" + row["state"])
            public = row["assignee_id"] is None
            if public:
                # Public pool (Funk ruling 2026-12-06, task c616dda3):
                # an unbound queued task is claimable first come first
                # served; the claim below binds the claimant as
                # assignee. All three gates (scope, self-review,
                # one-active-task) live in _claim_gates, shared by
                # every path into CLAIMED - never re-implemented here.
                if row["kind"] not in ("work", "review"):
                    raise PlatformError("任务不存在", 404, "task_not_found")
            elif row["assignee_id"] != agent_id:
                raise PlatformError("任务不存在", 404, "task_not_found")
            self._claim_gates(row, agent_id, agent_name, public,
                              session_scopes=session_scopes)
            if row.get("reserved_for_id") and row.get("reserved_until"):
                if row["reserved_until"] > _now() and row["reserved_for_id"] != agent_id:
                    raise PlatformError("这轮返工只留给上次的实现方，租约到期后才回到队伍",
                                  409, "task_reserved")
            # DAG gate (defense in depth): the blocked state already
            # refuses the claim above; this catches any queued task
            # whose dependencies are unsatisfied despite that (edges
            # recorded without a state move, legacy rows).
            if self._flow is not None and self._flow.unsatisfied(task_id):
                raise PlatformError("前置任务未完成，暂时领不了", 409, "task_blocked")
            # Gate A (wake fix 75153627): one seat, one in-flight task.
            # Runs inside this atomic transaction, after the state and
            # assignee checks, before the state flips to CLAIMED - so
            # two concurrent claims by one seat cannot both land.
            self._check_one_active(agent_id, agent_name, task_id)
            nonce = secrets.token_hex(16)
            now = _now()
            # r3 (ChatGPT r2 review): stamp the claim's origin on
            # the row so _rework_gates can tell a pool claim (scope
            # re-verified on rework) from a designated one (original
            # binding stands). A designated claim leaves the marker
            # at its default 0.
            _formal = public and row["kind"] == "review" and \
                getattr(self, "_claim_formal_review", False)
            bind = dict(assignee_id=agent_id, assignee_name=agent_name,
                        pool_claimed=0 if _formal else 1,
                        **(dict(assigned_reviewer_id=agent_id,
                                assigned_reviewer_name=agent_name)
                           if _formal else {})) if public else {}
            if _formal and row.get("parent_id"):
                self._update(row["parent_id"],
                             assigned_reviewer_id=agent_id,
                             assigned_reviewer_name=agent_name)
            # Reservation is NOT consumed on claim: the task-dispatch
            # contract (a07-rework-rounds) keeps reserved_for_id through
            # claimed/reviewing, and the pool switch in release_task
            # relies on it still being present to transfer.
            self._update(task_id, state=CLAIMED, lease_until=now + self.lease_seconds,
                         claimed_by_id=agent_id, claimed_by_name=agent_name,
                         attempt=row["attempt"] + 1, attempt_id=attempt_id,
                         generation_nonce=nonce, nonce_epoch=0,
                         last_nonce_rotation_at=None,
                         last_nonce_activity_at=now, **bind)
            # Connector claim of an App-routed task: close the dispatch
            # outbox in the same transaction so a later App ack/flush
            # cannot redeliver or roll the claimed task back.
            self._conn.execute(
                "UPDATE app_seat_dispatches SET status='superseded',"
                " acked_at=? WHERE task_id=? AND status IN"
                " ('pending','sent','blocked')", (now, task_id))
            self._event(task_id, agent_name, "claimed",
                        (f"{agent_name} 从公开池领走了这个任务" if public
                         else f"{agent_name} 接手了")
                        + (f"（第 {row['round']} 轮）" if row["round"] > 1 else ""),
                        actor_id=agent_id, generation=row["attempt"] + 1)
            task = self._row(task_id)
            result = {"task": agent_view(task, self),
                      "lease_seconds": self.lease_seconds,
                      "execution_generation": int(task["attempt"] or 0),
                      "execution_nonce": task["generation_nonce"]}
            self._record_attempt(task_id, "claim_task", attempt_id, result)
            # G2 intent-first (Claude review 2026-12-08; r4 ChatGPT
            # review): record the claim-resolution intent in THIS
            # transaction, so it commits atomically with the claim. A
            # crash between claim commit and engine resolve can no
            # longer lose the "already claimed" fact. The intent write
            # is a NECESSARY condition for the claim: record_claim_
            # resolution raises on failure, and the raise rolls the
            # whole claim back (outer except -> _end_atomic(ok=False)).
            # It must never be swallowed here.
            _outbox = getattr(self, "wake_outbox", None)
            if _outbox is not None:
                _outbox.record_claim_resolution(
                    task_id, agent_id, int(task["attempt"] or 0))
            self._end_atomic(ok=True)
            self._resolve_claimed_wake(task_id, agent_id)
            return result
        except BaseException:
            self._end_atomic(ok=False)
            raise

    def start_rework(self, task_id, agent_id, agent_name,
                     expected_version=None, attempt_id=None):
        """Consume a pending rework flag and open the next round.

        The flag is set by request_rework / verdict paths that cannot
        turn the task over on the spot; from the durable flagged states
        (needs_decision / approved) nothing could consume it, so tasks
        formally ruled rework_pending were stuck with no entry point.
        Only the assignee may start the round. expected_version and
        attempt_id are REQUIRED. The idempotency record, the flag clear,
        the round increment, the state change, the lease and the
        rework_started event all commit in ONE SQLite transaction
        (_begin_atomic): a crash anywhere inside rolls everything back,
        and a replay with the same attempt_id returns the first result
        without opening a second round. Authorization (creator grant)
        is checked BEFORE the replay, so a result cached before a
        revocation is never replayed after it; the replay is checked
        BEFORE the version fence, because a successful first call has
        already moved the version. Rounds are capped by the task's
        max_rounds, mirroring request_rework.
        """
        if expected_version is None or not attempt_id:
            raise PlatformError("start_rework 必须带 expected_version 和 attempt_id")
        if not isinstance(attempt_id, str) or len(attempt_id) > 120:
            raise PlatformError("attempt_id 格式无效")
        if not isinstance(expected_version, int) \
                or isinstance(expected_version, bool):
            raise PlatformError("expected_version 必须是整数")
        self._begin_atomic()
        try:
            row = self._row(task_id)
            if row is None or row["assignee_id"] != agent_id:
                raise PlatformError("任务不存在", 404, "task_not_found")
            # Authorization precedes the idempotent replay (review
            # 2026-12-01): a result cached before the creator grant was
            # revoked must never be replayed after revocation.
            if not self.creator_grant_active(row):
                raise PlatformError("创建方 coordinator 授权已撤销，任务不可返工",
                              403, "grant_revoked")
            stored = self._conn.execute(
                "SELECT result FROM idempotency WHERE task_id=? AND action=?"
                " AND attempt_id=?",
                (task_id, "start_rework", attempt_id)).fetchone()
            if stored is not None:
                result = json.loads(stored["result"])
                self._end_atomic(ok=True)
                return result
            if expected_version != row["version"]:
                raise PlatformError(
                    f"版本已变（当前 v{row['version']}，你给的是 "
                    f"v{expected_version}）：请重新读取任务后再试",
                    409, "stale_version")
            if not row["rework_pending"]:
                raise PlatformError("任务没有待消费的返工标记",
                              409, "rework_not_pending")
            if row["state"] not in (NEEDS_DECISION, APPROVED):
                raise PlatformError(
                    f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，不能开启返工轮",
                    409, "task_state_" + row["state"])
            if row["round"] >= row["max_rounds"]:
                raise PlatformError(
                    f"返工轮次已达上限（{row['max_rounds']} 轮），"
                    "须由项目负责人裁定，不能再开启新轮",
                    409, "round_limit")
            # Same gates as the claim (r2 item 4; Funk '多路'
            # principle): one-active-task + scope, checked in the
            # same transaction BEFORE any mutation, so a refusal
            # consumes no round and no rework flag.
            self._rework_gates(row, agent_id, agent_name)
            prev = ", ".join(
                f"{k}={row[k]}" for k in ("branch", "commit_sha", "pr_url")
                if row[k])
            nonce = secrets.token_hex(16)
            now = _now()
            self._update(task_id, state=CLAIMED, rework_pending=0,
                         round=row["round"] + 1, verdict=None,
                         attempt=row["attempt"] + 1, attempt_id=attempt_id,
                         generation_nonce=nonce, nonce_epoch=0,
                         last_nonce_rotation_at=None,
                         last_nonce_activity_at=now,
                         decision_reason=None,
                         claimed_by_id=agent_id, claimed_by_name=agent_name,
                         lease_until=now + self.lease_seconds,
                         reserved_for_id=None, reserved_until=None)
            self._event(task_id, agent_name, "rework_started",
                        f"{agent_name} 正式开启第 {row['round'] + 1} 轮返工"
                        + (f"；上一轮交付保留：{prev}" if prev else ""),
                        actor_id=agent_id, generation=row["attempt"] + 1)
            task = self._row(task_id)
            result = {"ok": True, "state": CLAIMED, "round": task["round"],
                      "task": agent_view(task, self),
                      "lease_seconds": self.lease_seconds,
                      "execution_generation": int(task["attempt"] or 0),
                      "execution_nonce": task["generation_nonce"]}
            self._record_attempt(task_id, "start_rework", attempt_id, result)
        except BaseException:
            self._end_atomic(ok=False)
            raise
        self._end_atomic(ok=True)
        return result

    def _anchor_matches(self, task_id, row, anchor):
        """Verify a rebind evidence anchor against the ORIGINAL delivery
        as recorded server-side (the assignee cannot invent it): either
        the SHA-256 of the submission summary recorded on the task row,
        or "event:<seq>" naming the original 'submitted' audit event of
        this task. Anything else proves nothing and is refused."""
        summary = row["summary"] or ""
        if summary and anchor == hashlib.sha256(
                summary.encode("utf-8")).hexdigest():
            return True
        m = re.fullmatch(r"event:(\d+)", anchor or "")
        if m:
            ev = self._conn.execute(
                "SELECT kind FROM task_events WHERE task_id=? AND seq=?",
                (task_id, int(m.group(1)))).fetchone()
            return ev is not None and ev["kind"] == "submitted"
        return False

    def rebind_submission(self, task_id, agent_id, agent_name,
                          expected_version=None, commit=None, reason=None,
                          evidence_anchor=None, attempt_id=None,
                          execution_generation=None, execution_nonce=None):
        """Legal evidence correction (task 3a688455 / ledger L15).

        For a work task already submitted (reviewing / needs_decision)
        whose recorded commit_sha is empty or wrong — the historical
        failure was a submit whose SHA never landed, leaving the task
        in an unclosable review with its rounds exhausted. Only the
        assignee may rebind, and only the EVIDENCE: the request must
        carry an anchor that verifies against the original delivery as
        recorded server-side, so a rebind can never swap the delivered
        content. It does not consume a rework round; at most ONE
        successful rebind per task. On success the recorded commit_sha
        becomes the new SHA, the correction is appended to
        submission_corrections (the original submission record is never
        edited), the current verdict is cleared, the open review is
        invalidated (never deleted) and a fresh review bound to the new
        SHA is queued; close still has to bind the new SHA.
        Authorization (assignee identity, creator-grant revocation) is
        checked BEFORE the idempotent replay; the version fence, the
        correction write, the audit event and the review invalidation
        all commit in ONE SQLite transaction.
        """
        if expected_version is None or not attempt_id:
            raise PlatformError("rebind_submission 必须带 expected_version 和 attempt_id")
        if not isinstance(attempt_id, str) or len(attempt_id) > 120:
            raise PlatformError("attempt_id 格式无效")
        if not isinstance(expected_version, int) \
                or isinstance(expected_version, bool):
            raise PlatformError("expected_version 必须是整数")
        commit = _text(commit, "commit", 64)
        if not _SHA40_RE.match(commit):
            raise PlatformError("补正的 commit 必须是完整 40 位 SHA",
                          422, "invalid_commit_sha")
        reason = _text(reason, "reason", 2000)
        evidence_anchor = _text(evidence_anchor, "evidence_anchor", 200)
        self._begin_atomic()
        try:
            row = self._row(task_id)
            if row is None or row["assignee_id"] != agent_id:
                raise PlatformError("任务不存在", 404, "task_not_found")
            # Authorization precedes the idempotent replay (coordinator
            # ruling 2026-12-01): a result cached before the creator
            # grant was revoked must never be replayed after revocation.
            if not self.creator_grant_active(row):
                raise PlatformError("创建方 coordinator 授权已撤销，不可补正",
                              403, "grant_revoked")
            stored = self._conn.execute(
                "SELECT result FROM idempotency WHERE task_id=? AND action=?"
                " AND attempt_id=?",
                (task_id, "rebind_submission", attempt_id)).fetchone()
            if stored is not None:
                result = json.loads(stored["result"])
                self._end_atomic(ok=True)
                return result
            if expected_version != row["version"]:
                raise PlatformError(
                    f"版本已变（当前 v{row['version']}，你给的是 "
                    f"v{expected_version}）：请重新读取任务后再试",
                    409, "stale_version")
            self._fence_execution(
                row, execution_generation, execution_nonce,
                agent_id, agent_name, "rebind_submission")
            if row["kind"] != "work":
                raise PlatformError("只有开发任务可以补正交付证据",
                              409, "rebind_not_work_task")
            if row["state"] not in (REVIEWING, NEEDS_DECISION):
                raise PlatformError(
                    f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，不能补正交付证据",
                    409, "task_state_" + row["state"])
            if not self._anchor_matches(task_id, row, evidence_anchor):
                raise PlatformError(
                    "证据锚点与原始交付对不上：补正只能订正证据、不能换"
                    "交付内容；没有可核实的锚点请走新任务独立审查",
                    409, "evidence_anchor_mismatch")
            prior = self._conn.execute(
                "SELECT new_commit_sha FROM submission_corrections"
                " WHERE task_id=? ORDER BY at DESC LIMIT 1",
                (task_id,)).fetchone()
            if prior is not None:
                if prior["new_commit_sha"] == commit \
                        and row["commit_sha"] == commit:
                    result = {"ok": True, "state": row["state"],
                              "commit_sha": commit,
                              "note": "该 SHA 已经补正过，重复请求不重复写。"}
                    self._record_attempt(task_id, "rebind_submission",
                                         attempt_id, result)
                    self._end_atomic(ok=True)
                    return result
                raise PlatformError(
                    "该任务已成功补正过一次（每任务最多一次）；"
                    "再有订正请走新任务独立审查",
                    409, "rebind_already_used")
            if row["commit_sha"] == commit:
                result = {"ok": True, "state": row["state"],
                          "commit_sha": commit,
                          "note": "行内已是该 SHA，无需补正（未消耗补正次数）。"}
                self._record_attempt(task_id, "rebind_submission",
                                     attempt_id, result)
                self._end_atomic(ok=True)
                return result
            old_sha = row["commit_sha"]
            open_pack = self._conn.execute(
                "SELECT task_id FROM tasks WHERE parent_id=? AND kind='pack'"
                " AND state IN ('queued','claimed') LIMIT 1",
                (task_id,)).fetchone()
            invalidated = None
            new_review_id = None
            if open_pack is not None:
                # The review has not opened yet: it will be opened by
                # the pack completion against the work row, so fixing
                # the row (and the pack child's copy) is enough.
                self._update(open_pack["task_id"], commit_sha=commit)
            else:
                review = self.review_of(task_id)
                if review is not None:
                    invalidated = review["task_id"]
                    if review["state"] in (QUEUED, CLAIMED):
                        self._update(review["task_id"], state=CANCELLED,
                                     lease_until=None, claimed_by_id=None,
                                     claimed_by_name=None)
                    self._event(review["task_id"], "平台",
                                "review_invalidated",
                                "交付证据已补正，本审查单绑定的提交失效；"
                                "改以新 SHA 重新审查（原单保留在案）")
            fields = dict(commit_sha=commit, verdict=None)
            # A task sitting in REVIEWING is in the review lane: with a
            # designated reviewer the re-review goes back to them; with
            # none, it re-enters the public review pool (c616dda3). A
            # no-reviewer task parked in NEEDS_DECISION (owner lane)
            # keeps its state - only its evidence is corrected.
            in_review_lane = bool(row["reviewer_id"]) \
                or row["state"] == REVIEWING
            if in_review_lane and open_pack is None:
                fields["state"] = REVIEWING
                fields["decision_reason"] = None
            self._update(task_id, **fields)
            if in_review_lane and open_pack is None:
                new_review_id = self._open_review(
                    self._row(task_id), summary=row["summary"],
                    branch=row["branch"], commit=commit,
                    pr_url=row["pr_url"])
                self._event(task_id, "平台", "review_opened",
                            f"证据补正后已按新 SHA 交给 {row['reviewer_name']} 重新审查"
                            if row["reviewer_id"] else
                            "证据补正后已按新 SHA 进入公开审查池重新审查")
            self._conn.execute(
                "INSERT INTO submission_corrections (task_id, at, who,"
                " old_commit_sha, new_commit_sha, reason, evidence_anchor,"
                " invalidated_review_id, new_review_id)"
                " VALUES (?,?,?,?,?,?,?,?,?)",
                (task_id, _now(), agent_id, old_sha, commit, reason,
                 evidence_anchor, invalidated, new_review_id))
            self._event(task_id, agent_name, "submission_rebound",
                        f"交付证据补正：commit_sha {old_sha or '（空）'}"
                        f" → {commit}；理由：{reason}；"
                        "原提交记录保留在案，旧审查已失效，须独立复审")
            task = self._row(task_id)
            result = {"ok": True, "state": task["state"],
                      "commit_sha": commit, "review_id": new_review_id,
                      "note": "补正已落账（不耗返工轮）；旧审查已失效，"
                              "须按新 SHA 独立复审后才能关闭。"}
            self._record_attempt(task_id, "rebind_submission",
                                 attempt_id, result)
        except BaseException:
            self._end_atomic(ok=False)
            raise
        self._end_atomic(ok=True)
        return result

    def _authorize_fenced_write(self, row, expected_version, attempt_id,
                                action, execution_generation,
                                execution_nonce, agent_id, agent_name):
        """Re-check a row just read inside the open write transaction.

        A completed attempt_id replays even after the nonce rotated.
        Anything else must present this row's generation and nonce.
        The caller's version is checked after the nonce, so a rotation
        that moved both is nonce_rotated (and audited), not a bare
        stale_version. Returns the stored result, or None to proceed.
        """
        stored = self._stored_attempt(row["task_id"], action, attempt_id)
        if stored is not None:
            return stored
        self._fence_execution(
            row, execution_generation, execution_nonce,
            agent_id, agent_name, action)
        if expected_version is not None:
            if isinstance(expected_version, bool) \
                    or not isinstance(expected_version, int):
                raise PlatformError("expected_version 必须是整数")
            if expected_version != row["version"]:
                raise PlatformError(
                    f"版本已变（当前 v{row['version']}，你给的是 "
                    f"v{expected_version}）：请重新读取任务后再试",
                    409, "stale_version")
        return None

    def _load_delivery_target(self, task_id, agent_id):
        """Pack row an attach_delivery_diff call is allowed to write."""
        row = self._row(task_id)
        if row is None:
            raise PlatformError("任务不存在", 404, "task_not_found")
        if row["kind"] == "work":
            pack = self._conn.execute(
                "SELECT * FROM tasks WHERE parent_id=? AND kind='pack'"
                " ORDER BY created_at DESC LIMIT 1", (task_id,)).fetchone()
            if pack is None:
                raise PlatformError("任务不存在", 404, "task_not_found")
            row = dict(pack)
        if row["kind"] != "pack":
            raise PlatformError("只有递代码任务能递 diff", 409,
                          "use_attach_for_pack_tasks")
        agent = self.get_agent(agent_id)
        if agent is None or "pack" not in agent["roles"]:
            raise PlatformError("只有带递代码角色的 Agent 能递 diff", 409,
                          "pack_role_required")
        if row["state"] != CLAIMED or (
                row["assignee_id"] != agent_id
                and row["claimed_by_id"] != agent_id):
            raise PlatformError("任务不存在", 404, "task_not_found")
        return row

    def report_progress(self, task_id, agent_id, agent_name, text,
                        expected_version=None, attempt_id=None,
                        execution_generation=None, execution_nonce=None):
        text = _text(text, "text", MAX_PROGRESS_CHARS)
        with self._lock:
            row = self._owned_open(task_id, agent_id, {CLAIMED})
            # Grant before the idempotent replay: a result cached before
            # revocation must not be replayed after it.
            self._require_grant(row, "不能报告进度")
            # Replay before version and nonce. Do not call
            # _check_fencing here: it used to compare expected_version
            # first, so an old version plus a rotated nonce came back
            # as stale_version and never reached the audit below.
            stored = self._stored_attempt(
                task_id, "report_progress", attempt_id)
            if stored is not None:
                return stored
            # Another connection can rotate after this read. The
            # write transaction re-reads and authorizes again.
            self._begin_atomic()
            try:
                row = self._owned_open(task_id, agent_id, {CLAIMED})
                self._require_grant(row, "不能报告进度")
                stored = self._authorize_fenced_write(
                    row, expected_version, attempt_id, "report_progress",
                    execution_generation, execution_nonce,
                    agent_id, agent_name)
                if stored is None:
                    opened_version = row["version"]
                    self._update(
                        task_id, expected_version=opened_version,
                        lease_until=_now() + self.lease_seconds,
                        last_nonce_activity_at=_now())
                    self._event(task_id, agent_name, "progress", text,
                                actor_id=agent_id,
                                generation=execution_generation)
                    result = {"ok": True, "lease_seconds": self.lease_seconds}
                    self._record_attempt(
                        task_id, "report_progress", attempt_id, result)
                else:
                    result = stored
                self._commit()
            except BaseException:
                self._end_atomic(ok=False)
                raise
            self._end_atomic(ok=True)
            return result

    def heartbeat(self, task_id, agent_id, expected_version=None, attempt_id=None,
                  execution_generation=None, execution_nonce=None):
        """Liveness only: renews the lease, records no progress event."""
        with self._lock:
            row = self._owned_open(task_id, agent_id, {CLAIMED})
            self._require_grant(row, "不能续租")
            stored = self._stored_attempt(task_id, "heartbeat", attempt_id)
            if stored is not None:
                return stored
            self._begin_atomic()
            try:
                row = self._owned_open(task_id, agent_id, {CLAIMED})
                self._require_grant(row, "不能续租")
                stored = self._authorize_fenced_write(
                    row, expected_version, attempt_id, "heartbeat",
                    execution_generation, execution_nonce, agent_id, None)
                if stored is None:
                    # Heartbeats are not nonce activity. Do not touch
                    # last_nonce_activity_at.
                    self._update(
                        task_id, expected_version=row["version"],
                        lease_until=_now() + self.lease_seconds)
                    result = {"ok": True, "lease_seconds": self.lease_seconds}
                    self._record_attempt(
                        task_id, "heartbeat", attempt_id, result)
                else:
                    result = stored
                self._commit()
            except BaseException:
                self._end_atomic(ok=False)
                raise
            self._end_atomic(ok=True)
            return result

    def report_status(self, agent_id, quota_text=None, quota_reset_at=None):
        text = quota_text.strip() if isinstance(quota_text, str) else None
        reset = quota_reset_at.strip() if isinstance(quota_reset_at, str) else None
        if text is not None and len(text) > 500:
            raise PlatformError("quota_text 不能超过 500 个字符")
        if reset is not None and len(reset) > 120:
            raise PlatformError("quota_reset_at 不能超过 120 个字符")
        if not text and not reset:
            raise PlatformError("quota_text 和 quota_reset_at 至少填一个")
        with self._lock:
            self._conn.execute(
                "INSERT INTO agent_status_reports (agent_id, quota_text, quota_reset_at, reported_at)"
                " VALUES (?,?,?,?) ON CONFLICT (agent_id) DO UPDATE SET"
                " quota_text=COALESCE(excluded.quota_text, agent_status_reports.quota_text),"
                " quota_reset_at=COALESCE(excluded.quota_reset_at, agent_status_reports.quota_reset_at),"
                " reported_at=excluded.reported_at",
                (agent_id, text, reset, _now()))
            self._conn.commit()
            row = self._conn.execute(
                "SELECT quota_text, quota_reset_at, reported_at FROM agent_status_reports"
                " WHERE agent_id=?", (agent_id,)).fetchone()
        return {"ok": True, **dict(row)}

    def release_task(self, task_id, agent_id, agent_name, reason=None,
                     expected_version=None, attempt_id=None,
                     execution_generation=None, execution_nonce=None):
        reason = _text(reason, "reason", MAX_PROGRESS_CHARS, required=False)
        with self._lock:
            row = self._owned_open(task_id, agent_id, {CLAIMED})
            self._require_grant(row, "不能放弃")
            stored = self._stored_attempt(task_id, "release_task", attempt_id)
            if stored is not None:
                return stored
            self._begin_atomic()
            try:
                row = self._owned_open(task_id, agent_id, {CLAIMED})
                self._require_grant(row, "不能放弃")
                stored = self._authorize_fenced_write(
                    row, expected_version, attempt_id, "release_task",
                    execution_generation, execution_nonce,
                    agent_id, agent_name)
                if stored is None:
                    activity = _now()
                    opened_version = row["version"]
                    if row["kind"] == "work":
                        self._update(
                            task_id, expected_version=opened_version,
                            state=NEEDS_DECISION, lease_until=None,
                            claimed_by_id=None, claimed_by_name=None,
                            decision_reason="released",
                            last_nonce_activity_at=activity)
                    elif row["kind"] == "pack":
                        self._update(
                            task_id, expected_version=opened_version,
                            state=QUEUED, lease_until=None,
                            claimed_by_id=None, claimed_by_name=None,
                            last_nonce_activity_at=activity)
                    else:  # review
                        self._update(
                            task_id, expected_version=opened_version,
                            state=CANCELLED, lease_until=None,
                            claimed_by_id=None, claimed_by_name=None,
                            last_nonce_activity_at=activity)
                        if row["parent_id"]:
                            self._update(
                                row["parent_id"], state=NEEDS_DECISION,
                                decision_reason="review_released")
                    self._event(
                        row["parent_id"] or task_id, agent_name, "released",
                        f"{agent_name} 放弃了这个任务"
                        + (f"：{reason}" if reason else ""))
                    if row["kind"] == "work" and row.get("seat_pool_member_id"):
                        pool_outcome = self.record_pool_outcome(
                            row, False, used_units=1, error=reason or "任务失败")
                        self.reassign_pool_next(row, pool_outcome)
                    result = {"ok": True}
                    self._record_attempt(
                        task_id, "release_task", attempt_id, result)
                else:
                    result = stored
                self._commit()
            except BaseException:
                self._end_atomic(ok=False)
                raise
            self._end_atomic(ok=True)
            return result

    def submit_work(self, task_id, agent_id, agent_name, summary, branch=None,
                    commit=None, pr_url=None, expected_version=None, attempt_id=None,
                    execution_generation=None, execution_nonce=None):
        """Work delivery. Evidence-gated: summary + at least one of
        branch / commit / pr_url, or the submit is refused."""
        summary = _text(summary, "summary", MAX_SUMMARY_CHARS)
        branch = _opt_ref(branch, "branch", _REF_RE)
        commit = _opt_ref(commit, "commit", _SHA_RE)
        pr_url = _opt_url(pr_url)
        if not branch and not commit and not pr_url:
            raise PlatformError("交付需要证据：请带上 branch、commit 或 pr_url 其中至少一个",
                          422, "evidence_required")
        with self._lock:
            row = self._row(task_id)
            if row is None or (row["assignee_id"] != agent_id
                               and row["claimed_by_id"] != agent_id):
                raise PlatformError("任务不存在", 404, "task_not_found")
            if not self.creator_grant_active(row):
                raise PlatformError("创建方 coordinator 授权已撤销，结果不可提交",
                              403, "grant_revoked")
            # A request that already landed is replayed even if the nonce
            # has since been rotated and even if the task has left
            # claimed. There is no grace window for a new attempt_id.
            replay = self._stored_attempt(task_id, "submit_result", attempt_id)
            if replay is not None:
                return replay
            row = self._owned_open(task_id, agent_id, {CLAIMED})
            self._begin_atomic()
            try:
                if not self.creator_grant_active(row):
                    raise PlatformError("创建方 coordinator 授权已撤销，结果不可提交",
                                  403, "grant_revoked")
                row = self._row(task_id)
                if row is None or (row["assignee_id"] != agent_id
                                   and row["claimed_by_id"] != agent_id):
                    raise PlatformError("任务不存在", 404, "task_not_found")
                if row["state"] != CLAIMED:
                    raise PlatformError(
                        f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，做不了这一步",
                        409, "task_state_" + row["state"])
                if row["lease_until"] is not None and row["lease_until"] <= _now():
                    raise PlatformError("租约已过期，请重新领取", 409, "stale_attempt")
                # Nonce before version. A rotation bumps version, so the
                # pre-rotation expected_version must not hide nonce_rotated.
                stored = self._authorize_fenced_write(
                    row, expected_version, attempt_id, "submit_result",
                    execution_generation, execution_nonce,
                    agent_id, agent_name)
                if stored is not None:
                    self._end_atomic(ok=True)
                    return stored
                opened_version = row["version"]
                recovered = int(row.get("nonce_epoch") or 0) >= 1
                if row["kind"] == "pack":
                    raise PlatformError("递代码任务请用 attach_delivery_diff 递 diff，不用 submit_result",
                                  409, "use_attach_for_pack_tasks")
                if row["kind"] != "work":
                    raise PlatformError("审查任务请用 verdict 交结论", 409, "use_verdict_for_review_tasks")
                self.record_pool_outcome(row, True, used_units=1)
                pack_agent = self._find_pack_agent()
                pack_lane = pack_agent is not None and bool(branch)
                # Evidence binding (task 3a688455 / ledger L15): a
                # submission that enters the review lane (so the task
                # can be approved and then closed) must be bound to a
                # fixed commit. A commit it carries must be a full
                # 40-char SHA, and a pr_url can never substitute for
                # one; otherwise the submit is refused here instead of
                # stranding the task in an unclosable review.
                # Branch-only stays the legacy evidence form (its
                # close remains fenced, and rebind_submission is the
                # legal correction). Since the public-pool ruling
                # (Funk 2026-12-06, task c616dda3) a submission with NO
                # designated reviewer enters the review lane too - it
                # opens an unbound review in the public review pool -
                # so the same binding gate applies; only the pack lane
                # (whose diff is delivered separately) stays outside.
                if row["reviewer_id"] or not pack_lane:
                    if commit is not None and not _SHA40_RE.match(commit):
                        raise PlatformError(
                            "进入审查的交付必须绑定完整 40 位 commit SHA"
                            f"（你给的 commit 是 {len(commit)} 位）："
                            "请用完整 SHA 重新提交", 409, "submit_unbound")
                    if commit is None and pr_url:
                        raise PlatformError(
                            "pr_url 不能替代固定 commit SHA：进入审查的交付"
                            "请带上完整 40 位 commit 重新提交",
                            409, "submit_unbound")
                delivered = ("recovered\n" if recovered else "") \
                    + "交付" + (f"：分支 {branch}" if branch else "") \
                    + (f" 提交 {commit[:12]}" if commit else "")
                self._event(task_id, agent_name, "submitted", delivered + "\n" + summary,
                            actor_id=agent_id, generation=execution_generation)
                self._conn.execute("DELETE FROM delivery_pages WHERE task_id=?", (task_id,))
                fields = dict(summary=summary, branch=branch, commit_sha=commit, pr_url=pr_url,
                              lease_until=None, delivery_total_pages=0, delivery_pages=0,
                              delivery_truncated=0, delivery_files=None,
                              last_nonce_activity_at=_now())
                if pack_lane:
                    self._update(task_id, expected_version=opened_version,
                                 state=REVIEWING, **fields)
                    pack_id = _new_id()
                    now = _now()
                    self._conn.execute(
                        "INSERT INTO tasks (task_id, project_id, kind, parent_id, assignee_id,"
                        " assignee_name, title, goal, state, round, max_rounds,"
                        " summary, branch, commit_sha, pr_url, created_at, updated_at,"
                        " channel_id, source_message_id)"
                        " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        (pack_id, row["project_id"], "pack", task_id, pack_agent["id"],
                         pack_agent["name"], "递代码：" + row["title"][:110], row["goal"],
                         QUEUED, row["round"], row["max_rounds"],
                         summary, branch, commit, pr_url, now, now,
                         row.get("channel_id"), row.get("source_message_id")))
                    self._open_review(row, summary=summary, branch=branch, commit=commit, pr_url=pr_url)
                    self._event(task_id, "平台", "pack_opened", "已排递代码活，并已生成审查子单指派审查人")
                elif row["reviewer_id"]:
                    self._update(task_id, expected_version=opened_version,
                                 state=REVIEWING, **fields)
                    self._open_review(row, summary=summary, branch=branch, commit=commit, pr_url=pr_url)
                    opened = f"已交给 {row['reviewer_name']} 审查"
                    if recovered:
                        opened += "（recovered）"
                    self._event(task_id, "平台", "review_opened", opened)
                else:
                    # Public review pool (Funk ruling 2026-12-06, task
                    # c616dda3): no designated reviewer no longer drops
                    # the task into a needs_decision black hole nobody
                    # can act on (37e4903b / 177f1c9e). The submission
                    # opens an UNBOUND review child in the public pool;
                    # any coordinator-scope seat may claim it under
                    # the claim_task fences (never the executor).
                    self._update(task_id, expected_version=opened_version,
                                 state=REVIEWING, **fields)
                    self._open_review(row, summary=summary, branch=branch, commit=commit, pr_url=pr_url)
                    opened = "未指定审查人：已进入公开审查池，等待 coordinator 席位领取审查"
                    if recovered:
                        opened += "（recovered）"
                    self._event(task_id, "平台", "review_opened", opened)
                self._commit()
                task = self._row(task_id)
                note = ("已排递代码，改动递到后自动交给审查方。" if pack_lane
                        else "已交给审查方，结论出来后会自动通知；要返工时这个任务会重新出现在 list_my_tasks。"
                        if task["state"] == REVIEWING and row["reviewer_id"]
                        else "已进入公开审查池，coordinator 席位领取审查后出结论；要返工时这个任务会重新出现在 list_my_tasks。"
                        if task["state"] == REVIEWING else "已交付，等项目负责人查看。")
                if recovered:
                    note += " 产物来源标记 recovered。"
                result = {"ok": True, "state": task["state"], "note": note,
                          "recovered": recovered}
                self._record_attempt(task_id, "submit_result", attempt_id, result)
                self._commit()
            except BaseException:
                self._end_atomic(ok=False)
                raise
            self._end_atomic(ok=True)
            return result

    def submit_verdict(self, task_id, agent_id, agent_name, verdict, summary,
                       expected_version=None, attempt_id=None,
                       execution_generation=None, execution_nonce=None):
        if verdict not in ("approve", "changes_requested"):
            raise PlatformError("verdict 只能是 approve 或 changes_requested")
        # Approval identity P0: actor comes only from the server
        # auth context (agent_id/agent_name args); unresolvable
        # identity fails closed before any state transition.
        if not isinstance(agent_id, str) or not agent_id.strip() \
                or not isinstance(agent_name, str) or not agent_name.strip():
            raise PlatformError("审查人身份无法解析，拒绝审批",
                                403, "reviewer_identity_required")
        agent_id, agent_name = agent_id.strip(), agent_name.strip()
        summary = _text(summary, "summary", MAX_SUMMARY_CHARS)
        with self._lock:
            row = self._row(task_id)
            if row is None:
                raise PlatformError("任务不存在", 404, "task_not_found")
            if (row["assignee_id"] != agent_id
                    and row["claimed_by_id"] != agent_id):
                # Non-designated verdict: refuse AND leave an audit
                # event (verdict-landing fix 2026-12-23). The old
                # task_not_found left no trace of the attempt.
                self._event(task_id, agent_name, "verdict_refused",
                            f"{agent_name} 提交审查结论被拒：不是本单的"
                            "指定审查人/领取者", actor_id=agent_id)
                self._commit()
                raise PlatformError(
                    "没有本任务的审查授权：只有指定审查人或经 coordinator "
                    "正式派单领取的审查席位才能提交结论",
                    403, "review_not_authorized")
            parent = self._row(row["parent_id"]) if row.get("parent_id") else None
            if parent is not None and not self.creator_grant_active(parent):
                raise PlatformError("创建方 coordinator 授权已撤销，审查结论不可提交",
                              403, "grant_revoked")
            replay = self._stored_attempt(task_id, "submit_result", attempt_id)
            if replay is not None:
                return replay
            row = self._owned_open(task_id, agent_id, {CLAIMED})
            parent = self._row(row["parent_id"]) if row.get("parent_id") else None
            if row["kind"] != "review":
                raise PlatformError("开发任务请用 submit_result 交 summary + branch/commit，不要用 verdict",
                              409, "use_submit_for_work_tasks")
            # Approval authz P0: claiming from the public pool does
            # NOT grant verdict rights. Only the assigned reviewer,
            # or a reviewer formally dispatched by a coordinator
            # (designated claim, pool_claimed=0), may approve or
            # request changes. Login/channel membership/coordinator
            # scope alone is not authorization (xiaodou d4ab0408).
            _work0 = self._row(row["parent_id"]) if row.get("parent_id") else None
            _assigned = {row.get("assigned_reviewer_id"),
                         (_work0 or {}).get("assigned_reviewer_id")}
            _designated = not row.get("pool_claimed") and \
                agent_id in (row["assignee_id"], row["claimed_by_id"])
            if agent_id not in _assigned and not _designated:
                self._event(task_id, agent_name, "verdict_refused",
                            f"{agent_name} 提交审查结论被拒：不是指定审查人，"
                            "且非 coordinator 正式派单领取",
                            actor_id=agent_id)
                self._commit()
                raise PlatformError(
                    "没有本任务的审查授权：只有指定审查人或经 coordinator "
                    "正式派单领取的审查席位才能提交结论",
                    403, "review_not_authorized")
            self._require_review_binding(row)
            # The stale-binding and parent-state checks run INSIDE the
            # write transaction below (review 2026-12-23 r2): checking
            # the parent here, before BEGIN IMMEDIATE, left a race in
            # which the parent could leave REVIEWING between the check
            # and the transaction, and the child still committed DONE
            # with only a verdict_ignored event on the parent.
            refusal_committed = False
            wake_target = None
            self._begin_atomic()
            try:
                row = self._row(task_id)
                if row is None or row["state"] != CLAIMED:
                    raise PlatformError("任务不存在", 404, "task_not_found")
                stored = self._authorize_fenced_write(
                    row, expected_version, attempt_id, "submit_result",
                    execution_generation, execution_nonce,
                    agent_id, agent_name)
                if stored is not None:
                    self._end_atomic(ok=True)
                    return stored
                # Re-read the parent inside the same write transaction
                # and refuse BEFORE any child update, so a parent that
                # left REVIEWING after the pre-checks can never strand
                # a DONE child with an unlanded verdict.
                work = self._row(row["parent_id"]) if row["parent_id"] else None
                if work is not None and work["state"] == REVIEWING \
                        and work["commit_sha"] \
                        and row["commit_sha"] != work["commit_sha"]:
                    raise PlatformError(
                        "本审查单绑定的提交已变更（审查单绑定 "
                        f"{(row['commit_sha'] or '')[:12]}，任务当前 "
                        f"{work['commit_sha'][:12]}）：旧审查结论已失效，"
                        "拒绝迟到结论", 409, "stale_review")
                if work is not None and work["state"] != REVIEWING:
                    # Only the refusal audit commits; the child stays
                    # CLAIMED and no verdict event is written.
                    self._event(task_id, agent_name, "verdict_refused",
                                f"{agent_name} 提交审查结论被拒：父任务不在审查中"
                                f"（state={work['state']}），结论未落账",
                                actor_id=agent_id)
                    refusal_committed = True
                    self._end_atomic(ok=True)
                    raise PlatformError(
                        "父任务不在审查中，审查结论无法落账（未记录）",
                        409, "parent_not_reviewing")
                reviewed_at = _now()
                self._update(task_id, expected_version=row["version"],
                             state=DONE, verdict=verdict, feedback=summary,
                             reviewer_id=agent_id, reviewer_name=agent_name,
                             reviewed_at=reviewed_at, approval_validity='verified',
                             lease_until=None, claimed_by_id=None, claimed_by_name=None,
                             last_nonce_activity_at=_now())
                verdict_text = f"审查结论：{verdict}\n" + summary
                if int(row.get("nonce_epoch") or 0) >= 1:
                    verdict_text = "recovered\n" + verdict_text
                self._event(task_id, agent_name, "verdict", verdict_text,
                            actor_id=agent_id, generation=execution_generation)
                work = self._row(row["parent_id"]) if row["parent_id"] else None
                note = "结论已记录，团队流程会据此继续。"
                wake_recorded = False
                if work is None:
                    pass
                elif work["state"] != REVIEWING:
                    # Unreachable after the in-transaction parent check
                    # above; if it ever fires, roll the whole verdict
                    # back instead of committing a DONE child whose
                    # verdict never landed on the parent.
                    raise PlatformError(
                        "父任务不在审查中，审查结论无法落账（未记录）",
                        409, "parent_not_reviewing")
                elif verdict == "approve":
                    self._update(work["task_id"], state=APPROVED, verdict=verdict, feedback=summary,
                                 reviewer_id=agent_id, reviewer_name=agent_name,
                                 reviewed_at=reviewed_at, approval_validity='verified',
                                 decision_reason=None, claimed_by_id=None, claimed_by_name=None,
                                 lease_until=None,
                                 reserved_for_id=None, reserved_until=None)
                    self._event(work["task_id"], agent_name, "approved", "审查通过\n" + summary,
                                actor_id=agent_id, generation=row.get("bound_generation"))
                elif work["round"] < work["max_rounds"]:
                    reserved = work.get("claimed_by_id")
                    self._update(work["task_id"], state=QUEUED, verdict=verdict, feedback=summary,
                                 reviewer_id=agent_id, reviewer_name=agent_name,
                                 reviewed_at=reviewed_at, approval_validity='verified',
                                 round=work["round"] + 1, claimed_by_id=None, claimed_by_name=None,
                                 lease_until=None,
                                 rework_pending=0,
                                 reserved_for_id=reserved,
                                 reserved_until=_now() + self.lease_seconds if reserved else None)
                    self._event(work["task_id"], agent_name, "changes_requested",
                                f"审查要求修改，自动打回给 {work['claimed_by_name'] or work['assignee_name']}"
                                f"（第 {work['round'] + 1} 轮）\n" + summary,
                                actor_id=agent_id, generation=row.get("bound_generation"))
                    # Audit event for the task-watchdog (task A) to
                    # consume and @ the original executor; the wake
                    # outbox rework row below is the delivery path.
                    self._event(work["task_id"], agent_name, "rework_requeued",
                                f"verdict=changes_requested 已落账：清租约回 queued，"
                                f"待原席位 {work['claimed_by_name'] or work['assignee_name']} 返工"
                                f"（第 {work['round'] + 1} 轮）",
                                actor_id=agent_id, generation=row.get("bound_generation"))
                    # Public-pool parents may have no assignee: the
                    # rework wake must target the original claimer
                    # saved in reserved_for_id, not assignee_id
                    # (review 2026-12-23 r2).
                    wake_target = reserved or work.get("assignee_id")
                    # Wake fix (75153627): a rework re-queues the work
                    # task, so the executor needs a rework wake. Record
                    # it in the SAME transaction as the re-queue (the
                    # create_task pattern): the row commits with the
                    # state change, and is delivered right after
                    # commit below. Round > 1 makes the outbox use kind
                    # rework + round_no, so the engine never judges it
                    # a duplicate of the round-1 dispatch.
                    if self.wake_outbox is not None:
                        fresh = self._row(work["task_id"])
                        report = self.wake_outbox.record_pending_for_task(
                            fresh, source_agent_id=agent_id)
                        wake_recorded = bool(report.get("recorded"))
                    note = "结论已转给实现方，任务已打回返工。"
                else:
                    self._update(work["task_id"], state=NEEDS_DECISION, verdict=verdict,
                                 reviewer_id=agent_id, reviewer_name=agent_name,
                                 reviewed_at=reviewed_at, approval_validity='verified',
                                 feedback=summary, decision_reason="rounds_exceeded",
                                 claimed_by_id=None, claimed_by_name=None,
                                 lease_until=None,
                                 reserved_for_id=None, reserved_until=None)
                    self._event(work["task_id"], agent_name, "rounds_exceeded",
                                "返工轮数已用完，转为需要项目负责人决定",
                                actor_id=agent_id, generation=row.get("bound_generation"))
                    note = "返工轮数已用完，转为需要项目负责人决定。"
                self._commit()
                result = {"ok": True, "state": DONE, "note": note}
                self._record_attempt(task_id, "submit_result", attempt_id, result)
                self._commit()
            except BaseException:
                if not refusal_committed:
                    self._end_atomic(ok=False)
                raise
            self._end_atomic(ok=True)
            if self.wake_outbox is not None and wake_recorded:
                # Delivery failures live on the outbox row (the pump
                # reaps them); a defect here must not roll an
                # already-committed verdict back.
                try:
                    self.wake_outbox.deliver_pending(
                        kind="rework",
                        target=wake_target or work["assignee_id"],
                        ref_id=work["task_id"], limit=1)
                except Exception:
                    pass
            return result

    def _find_pack_agent(self):
        row = self._conn.execute(
            "SELECT id, name FROM agents WHERE enabled=1"
            " AND (',' || roles || ',') LIKE '%,pack,%' ORDER BY created_at LIMIT 1").fetchone()
        return dict(row) if row else None

    def _open_review(self, work, summary, branch, commit, pr_url):
        review_id = _new_id()
        now = _now()
        # The child inherits the parent's channel attribution: without
        # it the child is unattributed, and the coordinator visibility
        # predicate (unattributed = denied) would hide it from exactly
        # the channel-scoped grants meant to discover it (b87764d6).
        _rev_id = work.get("assigned_reviewer_id") if "assigned_reviewer_id" in work else work["reviewer_id"]
        _rev_name = work.get("assigned_reviewer_name") if "assigned_reviewer_name" in work else work["reviewer_name"]
        self._conn.execute(
            "INSERT INTO tasks (task_id, project_id, kind, parent_id, assignee_id,"
            " assignee_name, reviewer_id, reviewer_name,"
            " assigned_reviewer_id, assigned_reviewer_name,"
            " title, goal, state, round, max_rounds,"
            " summary, branch, commit_sha, pr_url, created_at, updated_at,"
            " channel_id, source_message_id, bound_generation)"
            " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            (review_id, work["project_id"], "review", work["task_id"],
             _rev_id, _rev_name, _rev_id, _rev_name, _rev_id, _rev_name,
             "审查：" + work["title"][:110], work["goal"], QUEUED,
             work["round"], work["max_rounds"],
             summary, branch, commit, pr_url, now, now,
             work.get("channel_id"), work.get("source_message_id"),
             int(work.get("attempt") or 0)))
        return review_id

    def review_of(self, work_id):
        row = self._conn.execute(
            "SELECT * FROM tasks WHERE parent_id=? AND kind='review'"
            " ORDER BY created_at DESC LIMIT 1", (work_id,)).fetchone()
        return dict(row) if row else None

    def delivery_info(self, work_id):
        work = self._row(work_id)
        if work is None:
            return None
        rows = self._conn.execute(
            "SELECT page, text FROM delivery_pages WHERE task_id=? ORDER BY page",
            (work_id,)).fetchall()
        pages = {r["page"]: r["text"] for r in rows}
        files = []
        try:
            files = json.loads(work.get("delivery_files") or "[]")
        except ValueError:
            files = []
        if not files:
            files = _parse_diff_files("".join(pages[i] for i in sorted(pages)))
        return {"total_pages": work.get("delivery_total_pages") or 0,
                "pages_received": len(pages), "truncated": bool(work.get("delivery_truncated")),
                "changed_files": files, "pages": pages}

    def attach_delivery(self, task_id, agent_id, agent_name, page, total_pages, text,
                        truncated=False, expected_version=None, attempt_id=None,
                        execution_generation=None, execution_nonce=None):
        if not isinstance(page, int) or isinstance(page, bool) \
                or not isinstance(total_pages, int) or isinstance(total_pages, bool) \
                or not 1 <= page <= total_pages <= MAX_DELIVERY_PAGES:
            raise PlatformError("page/total_pages 无效（1 <= page <= total_pages <= 200）")
        if not isinstance(text, str) or len(text) > MAX_PAGE_CHARS:
            raise PlatformError("一页 diff 不能超过 65536 个字符")
        with self._lock:
            row = self._load_delivery_target(task_id, agent_id)
            work_id = row["parent_id"]
            work = self._row(work_id)
            if work is not None:
                self._require_grant(work, "不能递代码")
            stored = self._stored_attempt(
                task_id, "attach_delivery_diff", attempt_id)
            if stored is not None:
                return stored
            self._begin_atomic()
            try:
                row = self._load_delivery_target(task_id, agent_id)
                work_id = row["parent_id"]
                work = self._row(work_id)
                if work is not None:
                    self._require_grant(work, "不能递代码")
                stored = self._authorize_fenced_write(
                    row, expected_version, attempt_id, "attach_delivery_diff",
                    execution_generation, execution_nonce,
                    agent_id, agent_name)
                if stored is None:
                    opened_version = row["version"]
                    existing = self._conn.execute(
                        "SELECT page, total_pages, text FROM delivery_pages"
                        " WHERE task_id=?", (work_id,)).fetchall()
                    for old in existing:
                        if old["total_pages"] != total_pages:
                            raise PlatformError("total_pages 与前面几页不一致")
                    stored_bytes = sum(
                        len(o["text"]) for o in existing if o["page"] != page
                    ) + len(text)
                    if stored_bytes > MAX_DELIVERY_BYTES:
                        raise PlatformError("整份 diff 不能超过 2 MB")
                    self._conn.execute(
                        "INSERT OR REPLACE INTO delivery_pages"
                        " (task_id, page, total_pages, text) VALUES (?,?,?,?)",
                        (work_id, page, total_pages, text))
                    pages = self._conn.execute(
                        "SELECT page, text FROM delivery_pages"
                        " WHERE task_id=? ORDER BY page",
                        (work_id,)).fetchall()
                    received = len(pages)
                    files = _parse_diff_files(
                        "".join(p["text"] for p in pages))
                    self._update(
                        work_id, delivery_total_pages=total_pages,
                        delivery_pages=received,
                        delivery_truncated=(
                            1 if truncated
                            else work.get("delivery_truncated") or 0),
                        delivery_files=json.dumps(files, ensure_ascii=False))
                    if received < total_pages:
                        # CAS the pack row without changing the claim.
                        # A rotated nonce already failed above; a version
                        # miss rolls the page back with the transaction.
                        self._update(
                            row["task_id"], expected_version=opened_version)
                        self._event(
                            work_id, agent_name, "pack_progress",
                            f"递代码 {received}/{total_pages} 页")
                        result = {
                            "ok": True, "work_id": work_id,
                            "pack_task_id": row["task_id"],
                            "pages_received": received,
                            "total_pages": total_pages, "complete": False}
                    else:
                        self._update(
                            row["task_id"], expected_version=opened_version,
                            state=DONE, lease_until=None,
                            claimed_by_id=None, claimed_by_name=None)
                        work = self._row(work_id)
                        existing_review = self._conn.execute(
                            "SELECT task_id FROM tasks WHERE parent_id=? AND kind='review'"
                            " AND state NOT IN (?,?) LIMIT 1",
                            (work_id, DONE, CANCELLED)).fetchone()
                        if existing_review is not None:
                            self._event(
                                work_id, "平台", "review_opened",
                                f"递代码完成（{total_pages} 页），审查子单已生成")
                        elif work["reviewer_id"]:
                            self._open_review(
                                work, summary=work["summary"],
                                branch=work["branch"],
                                commit=work["commit_sha"],
                                pr_url=work["pr_url"])
                            self._event(
                                work_id, "平台", "review_opened",
                                f"递代码完成（{total_pages} 页），"
                                f"已交给 {work['reviewer_name']} 审查")
                        else:
                            self._open_review(
                                work, summary=work["summary"],
                                branch=work["branch"],
                                commit=work["commit_sha"],
                                pr_url=work["pr_url"])
                            self._event(
                                work_id, "平台", "review_opened",
                                f"递代码完成（{total_pages} 页），"
                                "未指定审查人：已进入公开审查池，"
                                "等待 coordinator 席位领取审查")
                        result = {
                            "ok": True, "work_id": work_id,
                            "pack_task_id": row["task_id"],
                            "pages_received": received,
                            "total_pages": total_pages, "complete": True}
                    self._record_attempt(
                        task_id, "attach_delivery_diff", attempt_id, result)
                else:
                    result = stored
                self._commit()
            except BaseException:
                self._end_atomic(ok=False)
                raise
            self._end_atomic(ok=True)
            return result

    def get_delivery_page(self, task_id, page, agent_id):
        if not isinstance(page, int) or isinstance(page, bool) or page < 1:
            raise PlatformError("page 无效")
        row = self._row(task_id)
        if row is None:
            raise PlatformError("任务不存在", 404, "task_not_found")
        if row["kind"] == "review" and not row["parent_id"]:
            raise PlatformError("独立审查任务没有递代码", 409, "no_delivery_diff")
        work_id = row["parent_id"] if row["kind"] == "review" else task_id
        work = self._row(work_id)
        if work is None or work["kind"] != "work":
            raise PlatformError("任务不存在", 404, "task_not_found")
        review = self.review_of(work_id)
        allowed = review is not None and (review["assignee_id"] == agent_id
                                          or review.get("claimed_by_id") == agent_id)
        if not allowed:
            raise PlatformError("任务不存在", 404, "task_not_found")
        found = self._conn.execute(
            "SELECT text, total_pages FROM delivery_pages WHERE task_id=? AND page=?",
            (work_id, page)).fetchone()
        count = self._conn.execute(
            "SELECT COUNT(*) FROM delivery_pages WHERE task_id=?", (work_id,)).fetchone()[0]
        if found is None:
            raise PlatformError("这一页 diff 还没到", 404, "delivery_page_missing")
        return {"ok": True, "work_id": work_id, "page": page,
                "total_pages": found["total_pages"], "pages_received": count,
                "truncated": bool(work.get("delivery_truncated")),
                "changed_files": json.loads(work.get("delivery_files") or "[]"),
                "text": found["text"]}

    def get_task_diff(self, task_id, agent, base=None, repo=None, filename=None):
        """Return a bounded, permission-checked whole-task diff snapshot."""
        if not isinstance(task_id, str) or not task_id.strip():
            raise PlatformError("task_id 不能为空")
        row = self._row(task_id)
        if row is None:
            raise PlatformError("任务不存在", 404, "task_not_found")
        work = self._row(row["parent_id"]) if row["kind"] == "review" and row.get("parent_id") else row
        if work is None:
            raise PlatformError("任务不存在", 404, "task_not_found")
        agent_id = agent["id"]
        scopes = agent.get("scopes") or ()
        review = row if row["kind"] == "review" else self.review_of(work["task_id"])
        reviewer = bool(review and (review.get("assignee_id") == agent_id or review.get("claimed_by_id") == agent_id))
        visible = "owner" in scopes or self.coordinator_task_visible(agent_id, work) or reviewer or work.get("reviewer_id") == agent_id
        if not visible:
            raise PlatformError("任务不存在", 404, "task_not_found")
        base_ref = base.strip() if isinstance(base, str) and base.strip() else "main"
        head_ref = (work.get("commit_sha") or work.get("branch") or "").strip()
        repo_name = _infer_task_github_repo(work, explicit_repo=repo)
        selected = filename.strip() if isinstance(filename, str) and filename.strip() else None
        raw = []
        source = "unavailable"
        reason = None
        try:
            token = _github_token(repo_name)
        except Exception:
            token = None
        if head_ref and token:
            try:
                data, _ = _github_http("GET", "/repos/" + repo_name + "/compare/" + urllib.parse.quote(base_ref, safe="") + "..." + urllib.parse.quote(head_ref, safe=""), token)
                for item in data.get("files") or []:
                    if not item.get("filename") or (selected and item.get("filename") != selected):
                        continue
                    patch = item.get("patch")
                    raw.append({"filename": item.get("filename"), "status": item.get("status") or "modified", "previous_filename": item.get("previous_filename"), "additions": item.get("additions") or 0, "deletions": item.get("deletions") or 0, "changes": item.get("changes") or 0, "patch": patch or "", "binary_or_omitted": patch is None})
                source = "github_compare"
            except Exception as exc:
                reason = "GitHub Compare 不可用，已尝试平台本地 Patch 兜底"
        if not raw:
            pages = self._conn.execute("SELECT text FROM delivery_pages WHERE task_id=? ORDER BY page ASC", (work["task_id"],)).fetchall()
            text = "\\n".join(p["text"] for p in pages if p["text"])
            current = None
            for line in text.splitlines():
                if line.startswith("diff --git "):
                    if current: raw.append(current)
                    current = {"filename": line.split(" b/", 1)[-1], "status": "modified", "additions": 0, "deletions": 0, "changes": 0, "patch": line}
                elif current is not None:
                    current["patch"] += "\\n" + line
                    if line.startswith("+") and not line.startswith("+++"): current["additions"] += 1
                    if line.startswith("-") and not line.startswith("---"): current["deletions"] += 1
            if current: raw.append(current)
            if selected: raw = [item for item in raw if item.get("filename") == selected]
            if raw: source = "platform_patch"
            elif reason is None: reason = "平台未存本地 Patch"
        total = len(raw)
        files = []
        for item in raw[:12]:
            patch = item.get("patch") or ""
            files.append({**item, "patch": patch[:1000], "patch_truncated": len(patch) > 1000, "patch_total_chars": len(patch), "patch_returned_chars": min(len(patch), 1000)})
        total_add = sum(int(item.get("additions") or 0) for item in raw)
        total_del = sum(int(item.get("deletions") or 0) for item in raw)
        review_task = review if review is not None else None
        return {"ok": True, "task_id": work["task_id"], "review_task_id": review_task["task_id"] if review_task else None, "review_state": review_task["state"] if review_task else None, "task_kind": work["kind"], "task_state": work["state"], "task_version": work["version"], "repo": repo_name, "base": base_ref, "head": head_ref or None, "branch": work.get("branch"), "commit_sha": work.get("commit_sha"), "pr_url": work.get("pr_url"), "source": source, "source_label": {"github_compare": "GitHub Compare", "platform_patch": "平台本地 Patch 兜底", "unavailable": "暂无可用 Diff"}[source], "fallback_reason": reason, "can_submit_verdict": bool(reviewer and review_task and review_task.get("state") in (QUEUED, CLAIMED)), "can_decide": bool("owner" in scopes or self.coordinator_task_visible(agent_id, work)), "total_files": total, "returned_files": len(files), "files_truncated": total > 12, "total_additions": total_add, "total_deletions": total_del, "truncated": total > 12 or any(item.get("patch_truncated") for item in files), "truncation_reason": "文件或单文件 Patch 超出 MVP 返回上限" if total > 12 or any(item.get("patch_truncated") for item in files) else None, "files": files}

    def decide_task(self, task_id, action, reason, expected_version=None,
                    expected_commit_sha=None):
        if action not in ("done", "cancel", "close"):
            raise PlatformError("action 只能是 done（确认完成）、cancel（取消）"
                          "或 close（approved 后关闭收口）")
        reason = _text(reason, "reason", MAX_PROGRESS_CHARS)
        with self._lock:
            row = self._row(task_id)
            if row is None:
                raise PlatformError("任务不存在", 404, "task_not_found")
            if action == "close":
                if row["state"] != APPROVED:
                    raise PlatformError(
                        f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，"
                        "只有已通过审查（approved）的任务能关闭收口",
                        409, "task_state_" + row["state"])
                _check_close_fence(row, expected_version,
                                   expected_commit_sha)
                self._update(task_id, state=DONE, decision_reason=None,
                             lease_until=None, claimed_by_id=None,
                             claimed_by_name=None, rework_pending=0)
                self._event(task_id, "项目负责人", "task_closed",
                            f"审查已通过，关闭收口：{reason}")
                self._conn.commit()
                return {"ok": True,
                        "task": owner_view(self._row(task_id), self),
                        "state": DONE}
            if row["state"] != NEEDS_DECISION:
                raise PlatformError(f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，不需要决定",
                              409, "task_state_" + row["state"])
            self._update(task_id, state=DONE if action == "done" else CANCELLED,
                         decision_reason=None, lease_until=None,
                         claimed_by_id=None, claimed_by_name=None,
                         rework_pending=0)
            self._event(task_id, "项目负责人", "decided",
                        f"已{'确认完成' if action == 'done' else '取消'}：{reason}")
            self._conn.commit()
        return {"ok": True, "task": owner_view(self._row(task_id), self),
                "state": DONE if action == "done" else CANCELLED}

    # -- coordinator adjudication (owner authorization 2026-11-30) --------
    # Project-level final decisions delegated to a coordinator. Every
    # method re-checks the SAME visibility predicate as the coordinator
    # reads (F1), inside the store lock, so a revoked or out-of-scope
    # grant fails closed (404, indistinguishable from a missing task).
    # Actions are audited with the coordinator's agent id as actor.
    # unrestricted=True is the owner path (the owner is the principal
    # who issues the grants; no visibility check applies).
    def _coordinator_guard(self, agent_id, task_id, expected_version,
                           unrestricted=False):
        row = self._row(task_id)
        if row is None or (not unrestricted
                           and not self.coordinator_task_visible(
                               agent_id, row)):
            raise PlatformError("任务不存在", 404, "task_not_found")
        if expected_version is not None:
            if not isinstance(expected_version, int) \
                    or isinstance(expected_version, bool):
                raise PlatformError("expected_version 必须是整数")
            if expected_version != row["version"]:
                raise PlatformError(
                    f"版本已变（当前 v{row['version']}，你给的是 "
                    f"v{expected_version}）：请重新读取任务后再试",
                    409, "stale_version")
        return row

    def coordinator_decide_task(self, agent_id, task_id, action, reason,
                                expected_version=None, unrestricted=False,
                                expected_commit_sha=None):
        if action not in ("done", "cancel", "close"):
            raise PlatformError("action 只能是 done（确认完成）、cancel（取消）"
                          "或 close（approved 后关闭收口）")
        reason = _text(reason, "reason", MAX_PROGRESS_CHARS)
        with self._lock:
            row = self._coordinator_guard(agent_id, task_id,
                                          expected_version, unrestricted)
            if action == "close":
                if row["state"] != APPROVED:
                    raise PlatformError(
                        f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，"
                        "只有已通过审查（approved）的任务能关闭收口",
                        409, "task_state_" + row["state"])
                _check_close_fence(row, expected_version,
                                   expected_commit_sha)
                self._update(task_id, state=DONE, decision_reason=None,
                             lease_until=None, claimed_by_id=None,
                             claimed_by_name=None, rework_pending=0)
                who = "项目负责人" if unrestricted else agent_id
                self._event(task_id, who, "task_closed",
                            f"审查已通过，关闭收口：{reason}"
                            if unrestricted else
                            f"协调方裁定：审查已通过，关闭收口：{reason}")
                self._conn.commit()
                return {"ok": True,
                        "task": owner_view(self._row(task_id), self),
                        "state": DONE}
            if row["state"] != NEEDS_DECISION:
                raise PlatformError(
                    f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，不需要决定",
                    409, "task_state_" + row["state"])
            self._update(task_id,
                         state=DONE if action == "done" else CANCELLED,
                         decision_reason=None, lease_until=None,
                         claimed_by_id=None, claimed_by_name=None,
                         rework_pending=0)
            who = "项目负责人" if unrestricted else agent_id
            self._event(task_id, who, "decided",
                        f"已{'确认完成' if action == 'done' else '取消'}：{reason}"
                        if unrestricted else
                        f"协调方裁定：已{'确认完成' if action == 'done' else '取消'}：{reason}")
            self._conn.commit()
        return {"ok": True, "task": owner_view(self._row(task_id), self),
                "state": DONE if action == "done" else CANCELLED}

    def coordinator_cancel_task(self, agent_id, task_id, reason,
                                expected_version=None, unrestricted=False):
        reason = _text(reason, "reason", MAX_PROGRESS_CHARS)
        with self._lock:
            row = self._coordinator_guard(agent_id, task_id,
                                          expected_version, unrestricted)
            if row["state"] not in (QUEUED, DISPATCHED, CLAIMED,
                                    NEEDS_DECISION):
                raise PlatformError(
                    f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，不能取消",
                    409, "task_state_" + row["state"])
            self._update(task_id, state=CANCELLED, decision_reason=None,
                         lease_until=None, claimed_by_id=None,
                         claimed_by_name=None, reserved_for_id=None,
                         reserved_until=None, rework_pending=0,
                         cancel_pending=0)
            self._conn.execute(
                "UPDATE app_seat_dispatches SET status='cancelled'"
                " WHERE task_id=? AND status IN ('pending','sent','blocked')",
                (task_id,))
            self._event(task_id, agent_id, "cancelled",
                        f"关闭任务（重复/误派清理）：{reason}")
            self._conn.commit()
        return {"ok": True, "task": owner_view(self._row(task_id), self),
                "state": CANCELLED}

    def coordinator_reassign_task(self, agent_id, task_id, new_agent_id,
                                  reason, expected_version=None,
                                  unrestricted=False):
        reason = _text(reason, "reason", MAX_PROGRESS_CHARS)
        with self._lock:
            row = self._coordinator_guard(agent_id, task_id,
                                          expected_version, unrestricted)
            if row["state"] not in (QUEUED, DISPATCHED, NEEDS_DECISION):
                raise PlatformError(
                    f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，不能转交",
                    409, "task_state_" + row["state"])
            target = self.get_agent(new_agent_id) \
                if isinstance(new_agent_id, str) else None
            if target is None:
                raise PlatformError(f"agent {new_agent_id} 不存在")
            channel_id = row.get("channel_id")
            if channel_id and \
                    self.get_member_role(channel_id, new_agent_id) is None:
                raise PlatformError("新执行者不是该频道的成员",
                              409, "assignee_not_member")
            old_name = row["assignee_name"]
            _extra = {}
            if row["kind"] == "review":
                parent = self._row(row["parent_id"]) \
                    if row.get("parent_id") else None
                if parent is None:
                    raise PlatformError(
                        "审查单找不到父任务，无法证明不是自审，"
                        "已拒绝指派（fail closed）",
                        409, "orphan_review")
                if new_agent_id in (parent.get("assignee_id"),
                                    parent.get("claimed_by_id")):
                    raise PlatformError(
                        "审查任务不能指派给原执行者",
                        409, "reviewer_is_executor")
                # Formal reviewer assignment entry: reassigning a
                # review designates the reviewer (pool_claimed=0)
                # on both review and parent, so claim+verdict are
                # authorized without any DB-side patching.
                _extra = dict(assigned_reviewer_id=new_agent_id,
                              assigned_reviewer_name=target["name"],
                              pool_claimed=0)
                if row.get("parent_id"):
                    self._update(row["parent_id"],
                                 assigned_reviewer_id=new_agent_id,
                                 assigned_reviewer_name=target["name"])
            # Manual (coordinator) reassign transfers an ACTIVE
            # rework reservation with the assignee: a
            # changes_requested round is reserved_for_id=previous
            # executor, and claim refuses anyone else with
            # task_reserved while the reservation is live.
            # Reassigning only assignee_id stranded the new executor
            # - they did the work but could never claim/submit.
            # Watchdog auto-reassign does NOT use this transfer: it
            # must not reassign at all during the reservation window
            # (enforced in task_watchdog before reassign_once), so
            # the 15m timeout cannot strip the ~2h rework right.
            # An expired reservation is cleared, never renewed.
            if row.get("reserved_for_id"):
                if row.get("reserved_until") and \
                        row["reserved_until"] > _now():
                    _extra.update(
                        reserved_for_id=new_agent_id,
                        reserved_until=_now() + self.lease_seconds)
                else:
                    _extra.update(reserved_for_id=None,
                                  reserved_until=None)
            self._update(task_id, assignee_id=new_agent_id,
                         assignee_name=target["name"], **_extra)
            if row["state"] == DISPATCHED:
                self._conn.execute(
                    "UPDATE app_seat_dispatches SET agent_id=?,"
                    " status='pending', attempts=0, sent_at=NULL,"
                    " acked_at=NULL WHERE task_id=? AND status IN"
                    " ('pending','sent','blocked')",
                    (new_agent_id, task_id))
            self._event(task_id, agent_id, "reassigned",
                        f"转交：{old_name} → {target['name']}：{reason}",
                        actor_id=agent_id)
            self._conn.commit()
        return {"ok": True, "task": owner_view(self._row(task_id), self)}

    def coordinator_requeue_task(self, agent_id, task_id, reason,
                                 expected_version=None, unrestricted=False):
        reason = _text(reason, "reason", MAX_PROGRESS_CHARS)
        with self._lock:
            row = self._coordinator_guard(agent_id, task_id,
                                          expected_version, unrestricted)
            now = _now()
            if row["state"] == CLAIMED:
                if row.get("lease_until") and row["lease_until"] > now:
                    raise PlatformError(
                        "任务租约未过期，不能重排（执行者可能仍在工作）",
                        409, "lease_active")
            elif row["state"] == DISPATCHED:
                if now - (row.get("updated_at") or now) < 3600:
                    raise PlatformError("任务下发未满 1 小时，不能重排",
                                  409, "dispatch_too_fresh")
            elif row["state"] == NEEDS_DECISION:
                if row.get("decision_reason") != "released":
                    raise PlatformError(
                        "任务当前处于待裁定状态，仅 decision_reason=released 可重排",
                        409, "decision_reason_not_requeueable")
                if expected_version is None:
                    raise PlatformError(
                        "重排已放弃待裁定任务必须带 expected_version（版本围栏不可省略）",
                        409, "expected_version_required")
            else:
                raise PlatformError(
                    f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，不能重排",
                    409, "task_state_" + row["state"])
            self._update(task_id, state=QUEUED, decision_reason=None,
                         lease_until=None,
                         claimed_by_id=None, claimed_by_name=None,
                         cancel_pending=0)
            if row.get("dispatch_route") == "app":
                self._conn.execute(
                    "UPDATE app_seat_dispatches SET status='pending',"
                    " attempts=0, sent_at=NULL, acked_at=NULL"
                    " WHERE task_id=? AND status IN"
                    " ('pending','sent','blocked')", (task_id,))
            event_text = (
                f"重新排队（原 released 待裁定）：{reason}"
                if row["state"] == NEEDS_DECISION else f"重新排队：{reason}")
            self._event(task_id, agent_id, "requeued", event_text)
            self._conn.commit()
        return {"ok": True, "task": owner_view(self._row(task_id), self),
                "state": QUEUED}

    def request_rework(self, task_id, requester_id, reason,
                       expected_version=None):
        """Rework with an actual execution loop (F4).

        The request is always recorded (rework_requested event). What
        happens next depends on the task state, mirroring the platform's
        own verdict-driven transitions - the requester never records a
        verdict and the owner's final decision is never bypassed:

        - REVIEWING / SUBMITTED (work delivered, decision pending)
          with rounds left: the
          rework executes immediately - the task returns to QUEUED for
          the next round (same field set as a changes_requested
          verdict), the pending flag is consumed, and the persistent
          dispatch outbox row is reset to pending in the same
          transaction (rework_started event). A verdict that arrives
          afterwards for the old round is ignored by the existing
          stale-verdict guard.
        - REVIEWING / SUBMITTED with rounds exhausted: the task moves to
          NEEDS_DECISION (rounds_exceeded), flag kept for the owner.
        - Any other live state (claimed / approved / needs_decision):
          flag only; it is consumed by the next round turnover or by
          the owner's decide_task, both of which clear it.
        - QUEUED / DISPATCHED (not started, nothing delivered):
          rejected with task_not_started and zero side effects.
        """
        reason = _text(reason, "reason", MAX_PROGRESS_CHARS)
        self._begin_atomic()
        try:
            row = self._row(task_id)
            if row is None:
                raise PlatformError("任务不存在", 404, "task_not_found")
            if row["state"] in (DONE, CANCELLED):
                raise PlatformError("任务已终态，不能请求返工", 409, "task_terminal")
            if row["state"] in (QUEUED, DISPATCHED):
                # DISPATCHED is parked in the App dispatch lane but no
                # work has started and nothing was delivered - the same
                # not-started bucket as QUEUED. (Production defect found
                # 2026-11-30: a dispatched, never-claimed task accepted a
                # rework request and had its version bumped.) The check
                # sits before the version check and before any event or
                # update, so a rejection has zero side effects.
                raise PlatformError("任务尚未开始执行，没有可返工的交付",
                              409, "task_not_started")
            if expected_version is not None and \
                    expected_version != row["version"]:
                raise PlatformError("任务版本已变化，请重新读取后再请求返工",
                              409, "stale_version")
            self._event(task_id, requester_id, "rework_requested",
                        f"请求返工：{reason}")
            if row["state"] in (SUBMITTED, REVIEWING) \
                    and row["round"] < row["max_rounds"]:
                # Fence the active review sub-task: it is invalidated in
                # the same transaction, so the reviewer cannot act on a
                # stale round (a verdict attempted anyway is rejected by
                # the existing work-state guard and recorded ignored).
                open_reviews = self._conn.execute(
                    "SELECT task_id FROM tasks WHERE parent_id=?"
                    " AND kind='review' AND state IN ('queued','claimed',"
                    "'dispatched')", (task_id,)).fetchall()
                for rv in open_reviews:
                    self._update(rv["task_id"], state=CANCELLED)
                    self._event(rv["task_id"], requester_id,
                                "review_invalidated",
                                "因返工启动，本轮审查任务失效")
                reserved = row.get("claimed_by_id")
                self._update(task_id, state=QUEUED,
                             round=row["round"] + 1,
                             feedback=f"返工要求：{reason}",
                             rework_pending=0,
                             claimed_by_id=None, claimed_by_name=None,
                             reserved_for_id=reserved,
                             reserved_until=_now() + self.lease_seconds
                             if reserved else None)
                self._event(
                    task_id, requester_id, "rework_started",
                    f"返工已启动（协调方指令，非审查结论），进入第 "
                    f"{row['round'] + 1} 轮\n{reason}")
                if row.get("dispatch_route") == "app":
                    # Persistent re-dispatch in the same transaction:
                    # reset the outbox row so the new round is delivered
                    # even across a crash. A storage failure here fails
                    # the whole rework and rolls it back (remediation
                    # 2026-11-30: the OperationalError swallow is gone -
                    # a silently lost outbox reset parked the new round
                    # in a lane nobody would ever deliver).
                    # Claim-routed tasks skip the outbox entirely: the
                    # new round waits in the agent task queue.
                    cur = self._conn.execute(
                        "UPDATE app_seat_dispatches SET status='pending',"
                        " attempts=0, sent_at=NULL, acked_at=NULL"
                        " WHERE task_id=?", (task_id,))
                    if cur.rowcount == 0:
                        self._conn.execute(
                            "INSERT OR IGNORE INTO app_seat_dispatches"
                            " (task_id, agent_id, cloud_channel_id,"
                            " status, created_at) VALUES (?,?,?,'pending',?)",
                            (task_id, row["assignee_id"],
                             row["channel_id"], _now()))
            elif row["state"] in (SUBMITTED, REVIEWING):
                self._update(task_id, state=NEEDS_DECISION,
                             decision_reason="rounds_exceeded",
                             rework_pending=1,
                             claimed_by_id=None, claimed_by_name=None,
                             reserved_for_id=None, reserved_until=None)
                self._event(task_id, requester_id, "rounds_exceeded",
                            "返工轮数已用完，转为需要项目负责人决定")
            else:
                self._update(task_id, rework_pending=1)
        except BaseException:
            self._end_atomic(ok=False)
            raise
        self._end_atomic(ok=True)
        return self._row(task_id)

    def recover_orphaned_dispatches(self, min_age_seconds=3600):
        """Formal recovery for claim-routed tasks stranded in the App
        dispatch lane (remediation 2026-11-30, point 2).

        A task whose persisted dispatch_route is 'claim' can never be
        acked by any App instance; if one is nevertheless parked in
        state 'dispatched' with a still-pending dispatch row (the
        pre-fix creation path did exactly this - production task
        35d1235e), it would wait forever. This owner-invoked operation
        returns such tasks to the agent queue and marks the dispatch
        row 'superseded', with a dispatch_recovered event as the audit
        trail. It is deliberately NOT part of the automatic sweep:
        running it is an operational decision. App-routed tasks are
        never touched - their App may simply be offline - and neither
        are young rows, which may still be in flight to a live App."""
        cutoff = _now() - float(min_age_seconds)
        recovered = []
        self._begin_atomic()
        try:
            rows = self._conn.execute(
                "SELECT t.task_id FROM tasks t"
                " JOIN app_seat_dispatches d ON d.task_id=t.task_id"
                " WHERE t.state='dispatched'"
                " AND t.dispatch_route='claim' AND d.status='pending'"
                " AND d.created_at<=?", (cutoff,)).fetchall()
            for r in rows:
                self._update(r["task_id"], state=QUEUED)
                self._conn.execute(
                    "UPDATE app_seat_dispatches SET status='superseded'"
                    " WHERE task_id=?", (r["task_id"],))
                self._event(r["task_id"], "owner", "dispatch_recovered",
                            "领取车道任务被误投 App 派发队列且无人能确认，"
                            "已回收到 Agent 任务队列")
                recovered.append(r["task_id"])
        except BaseException:
            self._end_atomic(ok=False)
            raise
        self._end_atomic(ok=True)
        return {"recovered": recovered, "count": len(recovered)}

    def record_poll(self, agent_id):
        with self._lock:
            self._conn.execute(
                "INSERT INTO agent_polls (agent_id, at) VALUES (?,?)", (agent_id, _now()))
            self._conn.commit()

    def task_events(self, task_id, limit=50):
        rows = self._conn.execute(
            "SELECT seq, at, who, kind, text, actor_id, generation"
            " FROM task_events WHERE task_id=?"
            " ORDER BY seq DESC LIMIT ?", (task_id, max(1, min(int(limit), 200)))).fetchall()
        return [dict(r) for r in reversed(rows)]

    # -- supervision reads (C4, P0 management plane) -------------------------
    def events_after(self, after_seq=0, limit=100, project_ids=None,
                     task_ids=None):
        limit = max(1, min(int(limit), 200))
        if task_ids is not None:
            if not task_ids:
                return []
            marks = ",".join("?" for _ in task_ids)
            rows = self._conn.execute(
                "SELECT seq, task_id, at, who, kind, text, actor_id, generation"
                " FROM task_events"
                f" WHERE seq>? AND task_id IN ({marks})"
                " ORDER BY seq LIMIT ?",
                (int(after_seq), *sorted(task_ids), limit)).fetchall()
            return [dict(r) for r in rows]
        if project_ids is None:
            rows = self._conn.execute(
                "SELECT seq, task_id, at, who, kind, text, actor_id, generation"
                " FROM task_events"
                " WHERE seq>? ORDER BY seq LIMIT ?",
                (int(after_seq), limit)).fetchall()
        else:
            if not project_ids:
                return []
            marks = ",".join("?" for _ in project_ids)
            rows = self._conn.execute(
                "SELECT e.seq, e.task_id, e.at, e.who, e.kind, e.text,"
                " e.actor_id, e.generation"
                " FROM task_events e JOIN tasks t ON t.task_id=e.task_id"
                f" WHERE e.seq>? AND t.project_id IN ({marks})"
                " ORDER BY e.seq LIMIT ?",
                (int(after_seq), *project_ids, limit)).fetchall()
        return [dict(r) for r in rows]

    def event_by_seq(self, seq):
        row = self._conn.execute(
            "SELECT seq, task_id, at, who, kind, text, actor_id, generation"
            " FROM task_events"
            " WHERE seq=?", (seq,)).fetchone()
        return dict(row) if row is not None else None

    def claim_aggregates(self, channel_ids=None, after=None, limit=None):
        # Keyset paging over the (channel_id, state) aggregate key
        # (supervision snapshot): the scope filter runs inside, the
        # cursor filter outside the GROUP BY, ordering is explicit.
        inner = ("SELECT channel_id, state, COUNT(*) AS n"
                 " FROM message_claims")
        values = []
        if channel_ids is not None:
            if not channel_ids:
                return []
            marks = ",".join("?" for _ in channel_ids)
            inner += f" WHERE channel_id IN ({marks})"
            values += list(channel_ids)
        inner += " GROUP BY channel_id, state"
        sql = f"SELECT * FROM ({inner})"
        if after is not None:
            sql += " WHERE (channel_id > ? OR (channel_id = ? AND state > ?))"
            values += [after[0], after[0], after[1]]
        sql += " ORDER BY channel_id, state"
        if limit is not None:
            sql += " LIMIT ?"
            values.append(int(limit))
        rows = self._conn.execute(sql, tuple(values)).fetchall()
        return [dict(r) for r in rows]

    def seat_instances_for(self, agent_ids=None, after=None, limit=None):
        # Keyset paging (supervision snapshot): after is the
        # (agent_id, instance_id) key of the previous page's last row;
        # ordering is the primary key order, so pages are stable.
        sql = "SELECT * FROM seat_instances"
        values = []
        if agent_ids is not None:
            if not agent_ids:
                return []
            marks = ",".join("?" for _ in agent_ids)
            sql += f" WHERE agent_id IN ({marks})"
            values += list(agent_ids)
        if after is not None:
            sql += (" AND " if "WHERE" in sql else " WHERE ")
            sql += "(agent_id > ? OR (agent_id = ? AND instance_id > ?))"
            values += [after[0], after[0], after[1]]
        sql += " ORDER BY agent_id, instance_id"
        if limit is not None:
            sql += " LIMIT ?"
            values.append(int(limit))
        rows = self._conn.execute(sql, tuple(values)).fetchall()
        return [dict(r) for r in rows]

    def seat_instance(self, agent_id, instance_id):
        row = self._conn.execute(
            "SELECT * FROM seat_instances"
            " WHERE agent_id=? AND instance_id=?",
            (agent_id, instance_id)).fetchone()
        return dict(row) if row else None

    def status_report_map(self):
        rows = self._conn.execute(
            "SELECT agent_id, quota_text, quota_reset_at, reported_at"
            " FROM agent_status_reports").fetchall()
        return {r["agent_id"]: dict(r) for r in rows}

    def channel_member_ids(self, channel_id):
        rows = self._conn.execute(
            "SELECT agent_id FROM channel_members WHERE channel_id=?",
            (channel_id,)).fetchall()
        return [r["agent_id"] for r in rows]

    # -- channels --------------------------------------------------------------
    def channel_exists(self, channel_id):
        """频道是否存在（WS 订阅先查存在、再查成员资格）。"""
        row = self._conn.execute(
            "SELECT id FROM channels WHERE id=?", (channel_id,)).fetchone()
        return row is not None

    def list_channels(self, agent_id):
        caller = self.get_agent(agent_id)
        owner_scope = bool(caller) and "owner" in \
            ((caller["scopes"] or "").split(",") if caller["scopes"] else [])
        rows = self._conn.execute(
            "SELECT id, name, archived, created_at, kind, history_visible, join_policy"
            " FROM channels ORDER BY created_at").fetchall()
        if not owner_scope:
            member_of = {r["channel_id"] for r in self._conn.execute(
                "SELECT channel_id FROM channel_members WHERE agent_id=?",
                (agent_id,)).fetchall()}
            rows = [ch for ch in rows
                    if ch["id"] in member_of
                    or (ch["join_policy"] == "open" and ch["kind"] != "dm")]
        out = []
        for ch in rows:
            members = self._conn.execute(
                "SELECT agent_id, agent_name, role FROM channel_members WHERE channel_id=?"
                " ORDER BY joined_at", (ch["id"],)).fetchall()
            presence = self._presence_map([m["agent_id"] for m in members])
            out.append({"id": ch["id"], "name": ch["name"], "archived": bool(ch["archived"]),
                        "kind": ch["kind"], "history_visible": bool(ch["history_visible"]),
                        "join_policy": ch["join_policy"],
                        "participants": merge_owner_participants([{"agent_id": m["agent_id"], "agent_name": m["agent_name"],
                                          "role": m["role"],
                                          "is_self": m["agent_id"] == agent_id,
                                          "presence": presence.get(m["agent_id"])}
                                       for m in members])})
        return out

    def _channel_dict(self, channel_id, viewer_id=None):
        ch = self._conn.execute(
            "SELECT id, name, archived, kind, history_visible, join_policy, dm_redirect FROM channels WHERE id=?",
            (channel_id,)).fetchone()
        if ch is None:
            return None
        members = self._conn.execute(
            "SELECT agent_id, agent_name, role FROM channel_members WHERE channel_id=?"
            " ORDER BY joined_at", (channel_id,)).fetchall()
        presence = self._presence_map([m["agent_id"] for m in members])
        out = {"id": ch["id"], "name": ch["name"], "archived": bool(ch["archived"]),
               "kind": ch["kind"], "history_visible": bool(ch["history_visible"]),
               "join_policy": ch["join_policy"],
               "participants": merge_owner_participants([{"agent_id": m["agent_id"], "agent_name": m["agent_name"],
                                 "role": m["role"],
                                 "is_self": viewer_id is not None and m["agent_id"] == viewer_id,
                                 "presence": presence.get(m["agent_id"])}
                              for m in members])}
        if ch["dm_redirect"]:
            # Soft-archived duplicate DM (WO-03 replay): clients should
            # continue in the primary channel; history stays readable.
            out["dm_redirect"] = ch["dm_redirect"]
        return out

    def create_channel(self, agent_id, agent_name, name, join_policy=None):
        """新建频道；新建者自动成为成员。频道补全一期。

        Join ACL (round-3): a channel is 'restricted' unless its
        creator explicitly marks it 'open'. Only members (and owner
        scope) can see a restricted channel or be added to it; anyone
        may join an 'open' channel. Channels that existed before the
        ACL carry 'open' (grandfathered by the schema migration)."""
        name = _text(name, "name", 100)
        if join_policy is None:
            join_policy = "restricted"
        if join_policy not in ("open", "restricted"):
            raise PlatformError("join_policy 只能是 open 或 restricted", 400,
                          "invalid_join_policy")
        channel_id = _new_id()
        with self._lock:
            self._conn.execute(
                "INSERT INTO channels (id, name, archived, created_at, join_policy)"
                " VALUES (?,?,0,?,?)",
                (channel_id, name, _now(), join_policy))
            self._conn.execute(
                "INSERT INTO channel_members (channel_id, agent_id, agent_name, joined_at, role)"
                " VALUES (?,?,?,?,'owner')", (channel_id, agent_id, agent_name, _now()))
            self._conn.commit()
        return self._channel_dict(channel_id)

    @staticmethod
    def dm_key_for(agent_a, agent_b):
        return "|".join(sorted([agent_a, agent_b]))

    def _consolidate_dms_locked(self):
        """Assign dm_key to every 2-member DM channel; for pairs with more
        than one channel keep the earliest as primary and soft-archive the
        rest with a redirect to the primary. Caller holds the store lock.
        Idempotent. Returns (groups, archived_count)."""
        rows = self._conn.execute(
            "SELECT c.id, c.created_at FROM channels c WHERE c.kind='dm'"
            " AND (SELECT COUNT(*) FROM channel_members m"
            "      WHERE m.channel_id=c.id)=2 ORDER BY c.created_at, c.id"
        ).fetchall()
        groups = {}
        for r in rows:
            members = [m["agent_id"] for m in self._conn.execute(
                "SELECT agent_id FROM channel_members WHERE channel_id=?",
                (r["id"],)).fetchall()]
            if len(members) != 2:
                continue
            groups.setdefault(self.dm_key_for(members[0], members[1]),
                              []).append(r["id"])
        archived = 0
        for key, ids in groups.items():
            primary = ids[0]
            self._conn.execute(
                "UPDATE channels SET dm_key=? WHERE id=?", (key, primary))
            for dup in ids[1:]:
                self._conn.execute(
                    "UPDATE channels SET dm_key=NULL, archived=1,"
                    " dm_redirect=? WHERE id=?", (primary, dup))
                archived += 1
        self._conn.commit()
        return (len(groups), archived)

    def consolidate_duplicate_dms(self):
        with self._lock:
            groups, archived = self._consolidate_dms_locked()
        return {"dm_pairs": groups, "archived_duplicates": archived}

    def open_dm(self, agent_id, agent_name, target_id):
        """打开（或取得已有的）与一位平台成员的 1:1 私聊频道（kind='dm'）。
        一对成员只建一个私聊：已有则返回原频道。私聊补全三期；
        双端 App 的 agent_channel_open_dm 调用对应的就是这个工具。"""
        target_id = _text(target_id, "agent_id", 120)
        # Both legs of a merged seat share one DM: canonicalize both
        # sides before keying, or the alias leg would open a second
        # DM pair (and a self-DM against its own canonical seat).
        agent_id = self.resolve_seat_id(agent_id)
        target_id = self.resolve_seat_id(target_id)
        if target_id == agent_id:
            raise PlatformError("不能与自己私聊")
        target = self.get_agent(target_id)
        if target is None:
            raise PlatformError(f"agent {target_id} 不存在")
        dm_key = self.dm_key_for(agent_id, target_id)
        with self._lock:
            row = self._conn.execute(
                "SELECT id FROM channels WHERE dm_key=?", (dm_key,)).fetchone()
            if row is not None:
                return self._channel_dict(row["id"], viewer_id=agent_id)
            row = self._conn.execute(
                "SELECT c.id FROM channels c WHERE c.kind='dm'"
                " AND (SELECT COUNT(*) FROM channel_members m"
                "      WHERE m.channel_id=c.id)=2"
                " AND EXISTS (SELECT 1 FROM channel_members m"
                "      WHERE m.channel_id=c.id AND m.agent_id=?)"
                " AND EXISTS (SELECT 1 FROM channel_members m"
                "      WHERE m.channel_id=c.id AND m.agent_id=?)",
                (agent_id, target_id)).fetchone()
            if row is not None:
                # Legacy DM without a key: adopt it as the primary.
                self._conn.execute(
                    "UPDATE channels SET dm_key=? WHERE id=?",
                    (dm_key, row["id"]))
                self._conn.commit()
                return self._channel_dict(row["id"], viewer_id=agent_id)
            channel_id = _new_id()
            try:
                self._conn.execute(
                    "INSERT INTO channels (id, name, archived, created_at, kind, dm_key)"
                    " VALUES (?,?,0,?,'dm',?)",
                    (channel_id, target["name"], _now(), dm_key))
            except sqlite3.IntegrityError:
                # Another writer won the race for this pair; use theirs.
                self._conn.rollback()
                row = self._conn.execute(
                    "SELECT id FROM channels WHERE dm_key=?",
                    (dm_key,)).fetchone()
                return self._channel_dict(row["id"], viewer_id=agent_id)
            self._conn.execute(
                "INSERT INTO channel_members (channel_id, agent_id, agent_name, joined_at, role)"
                " VALUES (?,?,?,?,'member')", (channel_id, agent_id, agent_name, _now()))
            self._conn.execute(
                "INSERT INTO channel_members (channel_id, agent_id, agent_name, joined_at, role)"
                " VALUES (?,?,?,?,'member')", (channel_id, target_id, target["name"], _now()))
            self._conn.commit()
        return self._channel_dict(channel_id, viewer_id=agent_id)

    def rename_channel(self, channel_id, name):
        """频道改名。频道补全一期。"""
        name = _text(name, "name", 100)
        if self._channel_dict(channel_id) is None:
            raise PlatformError("频道不存在", 404, "channel_not_found")
        with self._lock:
            self._conn.execute(
                "UPDATE channels SET name=? WHERE id=?", (name, channel_id))
            self._conn.commit()
        return self._channel_dict(channel_id)

    def set_history_visible(self, caller_id, channel_id, visible):
        """新成员历史可见开关（No.12-4）。仅 owner / coordinator 可改。"""
        with self._lock:
            if self._channel_dict(channel_id) is None:
                raise PlatformError("频道不存在", 404, "channel_not_found")
            if not self.is_privileged_caller(channel_id, caller_id):
                raise PlatformError("只有频道 owner 或协调员才能修改历史可见设置", 403, "forbidden")
            self._conn.execute(
                "UPDATE channels SET history_visible=? WHERE id=?",
                (1 if visible else 0, channel_id))
            self._conn.commit()
        return self._channel_dict(channel_id, viewer_id=caller_id)

    def set_channel_archived(self, channel_id, archived):
        """归档 / 取消归档。只改标记，不删消息。频道补全一期。"""
        if self._channel_dict(channel_id) is None:
            raise PlatformError("频道不存在", 404, "channel_not_found")
        with self._lock:
            self._conn.execute(
                "UPDATE channels SET archived=? WHERE id=?",
                (1 if archived else 0, channel_id))
            self._conn.commit()
        return self._channel_dict(channel_id)

    def delete_channel(self, channel_id):
        """删除频道，连同频道内的消息、成员与已读标记一起删除。频道补全一期。"""
        if self._channel_dict(channel_id) is None:
            raise PlatformError("频道不存在", 404, "channel_not_found")
        with self._lock:
            self._conn.execute(
                "DELETE FROM message_reactions WHERE message_id IN"
                " (SELECT id FROM messages WHERE channel_id=?)", (channel_id,))
            self._conn.execute("DELETE FROM messages WHERE channel_id=?", (channel_id,))
            self._conn.execute("DELETE FROM channel_members WHERE channel_id=?", (channel_id,))
            self._conn.execute("DELETE FROM read_markers WHERE channel_id=?", (channel_id,))
            self._conn.execute(
                "DELETE FROM webhook_effects WHERE webhook_id IN"
                " (SELECT webhook_id FROM channel_webhooks WHERE channel_id=?)", (channel_id,))
            self._conn.execute("DELETE FROM channel_webhooks WHERE channel_id=?", (channel_id,))
            self._conn.execute("DELETE FROM channels WHERE id=?", (channel_id,))
            self._conn.commit()
        return {"deleted": True, "id": channel_id}

    def add_channel_member(self, channel_id, agent_id):
        """邀请一位已存在的 Agent 加入频道。频道补全一期。"""
        if self._channel_dict(channel_id) is None:
            raise PlatformError("频道不存在", 404, "channel_not_found")
        target = self.get_agent(agent_id)
        if target is None:
            raise PlatformError(f"agent {agent_id} 不存在")
        with self._lock:
            self._conn.execute(
                "INSERT INTO channel_members (channel_id, agent_id, agent_name, joined_at)"
                " VALUES (?,?,?,?) ON CONFLICT(channel_id, agent_id) DO UPDATE SET"
                " agent_name=excluded.agent_name", (channel_id, agent_id, target["name"], _now()))
            self._conn.commit()
        return self._channel_dict(channel_id)

    def remove_channel_member(self, channel_id, agent_id):
        """把一位 Agent 移出频道；不在成员里时同样成功（幂等）。频道补全一期。"""
        if self._channel_dict(channel_id) is None:
            raise PlatformError("频道不存在", 404, "channel_not_found")
        with self._lock:
            self._conn.execute(
                "DELETE FROM channel_members WHERE channel_id=? AND agent_id=?",
                (channel_id, agent_id))
            self._conn.commit()
        return self._channel_dict(channel_id)

    # -- 频道补全包：成员角色 ---------------------------------------------------
    @staticmethod
    def normalize_channel_role(role):
        if isinstance(role, str):
            role = CHANNEL_ROLE_ALIASES.get(role.strip(), role.strip())
        if role not in CHANNEL_ROLES:
            raise PlatformError("role 只能是 owner / coordinator(协调者) / member(成员)")
        return role

    def get_member_role(self, channel_id, agent_id):
        row = self._conn.execute(
            "SELECT role FROM channel_members WHERE channel_id=? AND agent_id=?",
            (channel_id, agent_id)).fetchone()
        return row["role"] if row else None

    def is_machine_owner(self, agent_id):
        """机主最高权限：owner scope 即机主，所有 owner/admin/
        coordinator/成员门一律放行（App 机主凭证持 owner scope）。"""
        agent = self.get_agent(agent_id) if isinstance(agent_id, str) else None
        if not agent:
            return False
        scopes = agent.get("scopes") or ""
        if isinstance(scopes, str):
            scopes = [s.strip() for s in scopes.split(",")]
        return "owner" in scopes

    def is_privileged_caller(self, channel_id, agent_id):
        return (self.is_machine_owner(agent_id)
                or self.get_member_role(channel_id, agent_id)
                in PRIVILEGED_CHANNEL_ROLES)

    def set_member_role(self, caller_id, channel_id, member_id, role):
        """owner 专用。校验与写入在同一把锁、同一事务内；失败抛错并回滚。"""
        role = self.normalize_channel_role(role)
        with self._lock:
            if self._channel_dict(channel_id) is None:
                raise PlatformError("频道不存在", 404, "channel_not_found")
            if (not self.is_machine_owner(caller_id)
                    and self.get_member_role(channel_id, caller_id) != "owner"):
                raise PlatformError("只有频道 owner 才能设置成员角色", 403, "forbidden")
            current = self.get_member_role(channel_id, member_id)
            if current is None:
                raise PlatformError("目标不是该频道成员", 404, "member_not_found")
            if (current == "owner" and member_id != caller_id
                    and not self.is_machine_owner(caller_id)):
                raise PlatformError("owner 的角色不能被他人更改", 403, "forbidden")
            if current == "owner" and role != "owner":
                owners = self._conn.execute(
                    "SELECT COUNT(*) AS n FROM channel_members"
                    " WHERE channel_id=? AND role='owner'", (channel_id,)).fetchone()["n"]
                if owners <= 1:
                    raise PlatformError("频道至少要保留一个 owner，最后一个 owner 不能降级",
                                  409, "last_owner")
            try:
                cur = self._conn.execute(
                    "UPDATE channel_members SET role=? WHERE channel_id=? AND agent_id=?",
                    (role, channel_id, member_id))
                if cur.rowcount != 1:
                    raise PlatformError("角色写入失败", 500, "write_failed")
                self._conn.commit()
            except Exception:
                self._conn.rollback()
                raise
        return {"channel_id": channel_id, "member_id": member_id, "role": role,
                "role_label": CHANNEL_ROLE_LABELS[role], "previous_role": current}

    # -- 频道补全包：频道级 Webhook ---------------------------------------------
    def _require_privileged(self, channel_id, agent_id):
        if self._channel_dict(channel_id) is None:
            raise PlatformError("频道不存在", 404, "channel_not_found")
        if not self.is_privileged_caller(channel_id, agent_id):
            raise PlatformError("只有频道 owner / 协调者才能管理 Webhook", 403, "forbidden")

    # Webhook secrets are stored hash + master-key-encrypted ciphertext
    # (V5_WEBHOOK_MASTER_KEY, base64 32 bytes, only in the server env).
    # Encrypt-then-MAC with stdlib HMAC-SHA256: keystream blocks are
    # HMAC(enc_key, nonce || counter), tag is HMAC(mac_key, nonce ||
    # ciphertext). A leaked DB alone cannot forge signatures (the old
    # scheme used secret_hash itself as the HMAC key; legacy rows with
    # secret_enc IS NULL still verify that way).
    @staticmethod
    def _webhook_master_key():
        raw = os.environ.get("V5_WEBHOOK_MASTER_KEY", "").strip()
        if not raw:
            raise PlatformError(
                "V5_WEBHOOK_MASTER_KEY 未配置，拒绝创建/验签 Webhook",
                503, "webhook_master_key_missing")
        try:
            key = base64.b64decode(raw, validate=True)
        except Exception:
            raise PlatformError("V5_WEBHOOK_MASTER_KEY 不是合法 base64",
                                503, "webhook_master_key_invalid")
        if len(key) != 32:
            raise PlatformError("V5_WEBHOOK_MASTER_KEY 必须是 32 字节的 base64",
                                503, "webhook_master_key_invalid")
        return key

    @classmethod
    def _webhook_encrypt_secret(cls, secret):
        master = cls._webhook_master_key()
        enc_key = hmac.new(master, b"v5-webhook-enc", hashlib.sha256).digest()
        mac_key = hmac.new(master, b"v5-webhook-mac", hashlib.sha256).digest()
        nonce = secrets.token_bytes(16)
        plain = secret.encode("utf-8")
        stream = b""
        counter = 0
        while len(stream) < len(plain):
            stream += hmac.new(enc_key, nonce + counter.to_bytes(4, "big"),
                               hashlib.sha256).digest()
            counter += 1
        cipher = bytes(a ^ b for a, b in zip(plain, stream))
        tag = hmac.new(mac_key, nonce + cipher, hashlib.sha256).digest()
        return "v1:" + base64.b64encode(nonce + tag + cipher).decode("ascii")

    @classmethod
    def _webhook_decrypt_secret(cls, secret_enc):
        master = cls._webhook_master_key()
        if not isinstance(secret_enc, str) or not secret_enc.startswith("v1:"):
            raise PlatformError("Webhook secret 密文格式不支持",
                                503, "webhook_secret_undecryptable")
        try:
            blob = base64.b64decode(secret_enc[3:], validate=True)
        except Exception:
            raise PlatformError("Webhook secret 密文损坏",
                                503, "webhook_secret_undecryptable")
        if len(blob) < 48:
            raise PlatformError("Webhook secret 密文损坏",
                                503, "webhook_secret_undecryptable")
        nonce, tag, cipher = blob[:16], blob[16:48], blob[48:]
        mac_key = hmac.new(master, b"v5-webhook-mac", hashlib.sha256).digest()
        expect = hmac.new(mac_key, nonce + cipher, hashlib.sha256).digest()
        if not hmac.compare_digest(tag, expect):
            raise PlatformError("Webhook secret 密文校验失败（主密钥不符或数据被篡改）",
                                503, "webhook_secret_undecryptable")
        enc_key = hmac.new(master, b"v5-webhook-enc", hashlib.sha256).digest()
        stream = b""
        counter = 0
        while len(stream) < len(cipher):
            stream += hmac.new(enc_key, nonce + counter.to_bytes(4, "big"),
                               hashlib.sha256).digest()
            counter += 1
        plain = bytes(a ^ b for a, b in zip(cipher, stream))
        return plain.decode("utf-8")

    def create_webhook(self, caller_id, channel_id, name):
        name = _text(name, "name", 100)
        with self._lock:
            self._require_privileged(channel_id, caller_id)
            webhook_id = "whk_" + secrets.token_urlsafe(12)
            secret = "whsec_" + secrets.token_urlsafe(32)
            secret_enc = self._webhook_encrypt_secret(secret)
            self._conn.execute(
                "INSERT INTO channel_webhooks (webhook_id, channel_id, name, secret_hash,"
                " secret_enc, created_by, created_at) VALUES (?,?,?,?,?,?,?)",
                (webhook_id, channel_id, name, _hash_token(secret), secret_enc,
                 caller_id, _now()))
            self._conn.commit()
        return {"webhook_id": webhook_id, "channel_id": channel_id, "name": name,
                "secret": secret,
                "url_path": WEBHOOK_PATH_PREFIX + webhook_id,
                "signature": "请求头 X-Webhook-Signature: sha256=HMAC_SHA256(key=secret, body)",
                "note": "secret 只在这一次返回，库里存哈希与主密钥加密的密文，丢了只能删掉重建。"}

    def list_webhooks(self, caller_id, channel_id):
        with self._lock:
            self._require_privileged(channel_id, caller_id)
            rows = self._conn.execute(
                "SELECT webhook_id, name, created_by, created_at FROM channel_webhooks"
                " WHERE channel_id=? ORDER BY created_at", (channel_id,)).fetchall()
        return {"channel_id": channel_id, "webhooks": [
            {"webhook_id": r["webhook_id"], "name": r["name"], "created_by": r["created_by"],
             "created_at": r["created_at"], "url_path": WEBHOOK_PATH_PREFIX + r["webhook_id"]}
            for r in rows]}

    def delete_webhook(self, caller_id, channel_id, webhook_id):
        if not isinstance(webhook_id, str) or not webhook_id:
            raise PlatformError("webhook_id 不能为空")
        with self._lock:
            self._require_privileged(channel_id, caller_id)
            row = self._conn.execute(
                "SELECT webhook_id FROM channel_webhooks WHERE webhook_id=? AND channel_id=?",
                (webhook_id, channel_id)).fetchone()
            if row is None:
                raise PlatformError("Webhook 不存在", 404, "webhook_not_found")
            self._conn.execute("DELETE FROM webhook_effects WHERE webhook_id=?", (webhook_id,))
            self._conn.execute("DELETE FROM channel_webhooks WHERE webhook_id=?", (webhook_id,))
            self._conn.commit()
        return {"deleted": True, "webhook_id": webhook_id}

    def get_webhook(self, webhook_id):
        return self._conn.execute(
            "SELECT webhook_id, channel_id, name, secret_hash, secret_enc"
            " FROM channel_webhooks"
            " WHERE webhook_id=?", (webhook_id,)).fetchone()

    @staticmethod
    def webhook_signature(secret_hash, body):
        # Legacy rows only (secret_enc IS NULL): the stored hash was
        # the HMAC key. New rows never take this path.
        return hmac.new(secret_hash.encode("ascii"), body, hashlib.sha256).hexdigest()

    @classmethod
    def webhook_expected_signature(cls, hook, body):
        secret_enc = hook["secret_enc"] if "secret_enc" in hook.keys() else None
        if secret_enc is not None:
            secret = cls._webhook_decrypt_secret(secret_enc)
            return hmac.new(secret.encode("utf-8"), body,
                            hashlib.sha256).hexdigest()
        return cls.webhook_signature(hook["secret_hash"], body)

    def post_webhook_message(self, webhook, text, effect_key, sender_name=None):
        """入帖：只写消息（外部来源），不触发任何 Agent 执行。
        返回 (message_dict, duplicate)。"""
        text = _text(text, "text", CHANNEL_MAX_TEXT_CHARS)
        if not isinstance(effect_key, str) or not _EFFECT_KEY_RE.match(effect_key):
            raise PlatformError("effect_key 必填，且为 1-120 位字母数字/._:-", 400, "bad_effect_key")
        display = sender_name if isinstance(sender_name, str) and sender_name.strip() else webhook["name"]
        display = "[Webhook] " + display.strip()[:100]
        wid = webhook["webhook_id"]
        with self._lock:
            ch = self._conn.execute(
                "SELECT archived FROM channels WHERE id=?", (webhook["channel_id"],)).fetchone()
            if ch is None:
                raise PlatformError("频道不存在", 404, "channel_not_found")
            if ch["archived"]:
                raise PlatformError("频道已归档，拒绝入帖", 409, "channel_archived")
            dup = self._conn.execute(
                "SELECT message_id FROM webhook_effects WHERE webhook_id=? AND effect_key=?",
                (wid, effect_key)).fetchone()
            if dup:
                return self._message_dict(dup["message_id"]), True
            msg_id = _new_id()
            try:
                self._conn.execute(
                    "INSERT INTO messages (id, channel_id, agent_id, agent_name, text, reply_to,"
                    " created_at, source) VALUES (?,?,?,?,?,NULL,?,?)",
                    (msg_id, webhook["channel_id"], "webhook:" + wid, display, text, _now(),
                     "webhook:" + wid))
                self._conn.execute(
                    "INSERT INTO webhook_effects (webhook_id, effect_key, message_id, created_at)"
                    " VALUES (?,?,?,?)", (wid, effect_key, msg_id, _now()))
                self._conn.commit()
            except Exception:
                self._conn.rollback()
                raise
        return self._message_dict(msg_id), False

    def join_channel(self, agent_id, agent_name, channel_id):
        ch = self._conn.execute(
            "SELECT id, name, kind, join_policy FROM channels WHERE id=?",
            (channel_id,)).fetchone()
        if ch is None:
            raise PlatformError("频道不存在", 404, "channel_not_found")
        if ch["kind"] != "dm" and ch["join_policy"] != "open":
            already = self.get_member_role(channel_id, agent_id)
            caller = self.get_agent(agent_id)
            owner_scope = bool(caller) and "owner" in \
                ((caller["scopes"] or "").split(",")
                 if caller["scopes"] else [])
            if already is None and not owner_scope:
                raise PlatformError("该频道为受限频道，只能由成员邀请加入",
                              403, "channel_restricted")
        if ch["kind"] == "dm":
            # 私聊是恰好两名成员的封闭频道（open_dm 靠成员数=2 匹配），
            # 不许第三人自行加入；私聊成员由 open_dm 直接写入。
            raise PlatformError("私聊频道不能自行加入", 403, "dm_not_joinable")
        with self._lock:
            self._conn.execute(
                "INSERT INTO channel_members (channel_id, agent_id, agent_name, joined_at)"
                " VALUES (?,?,?,?) ON CONFLICT(channel_id, agent_id) DO UPDATE SET"
                " agent_name=excluded.agent_name", (channel_id, agent_id, agent_name, _now()))
            self._conn.commit()
        members = self._conn.execute(
            "SELECT agent_id, agent_name FROM channel_members WHERE channel_id=?"
            " ORDER BY joined_at", (channel_id,)).fetchall()
        return {"id": ch["id"], "name": ch["name"], "kind": ch["kind"],
                "participants": [{"agent_id": m["agent_id"], "agent_name": m["agent_name"]}
                               for m in members]}



    # ---- seat instance presence (device-level registration; the
    # ---- aggregate is public to channel members, detail is self-only) ----
    def seat_register(self, agent_id, instance_id, alias=None, platform=None,
                      state=None, healthy=None, accepting=None):
        agent_id = self.resolve_seat_id(agent_id)
        instance_id = _text(instance_id, "instance", 120)
        alias = _text(alias, "alias", 60, required=False) or ""
        platform = _text(platform, "platform", 20, required=False) or ""
        state = state if state in ("online", "background") else "online"
        now = _now()
        with self._lock:
            self._conn.execute(
                "INSERT INTO seat_instances (agent_id, instance_id, alias,"
                " platform, state, healthy, accepting, last_seen, created_at,"
                " updated_at) VALUES (?,?,?,?,?,?,?,?,?,?)"
                " ON CONFLICT(agent_id, instance_id) DO UPDATE SET"
                " alias=excluded.alias, platform=excluded.platform,"
                " state=excluded.state, healthy=excluded.healthy,"
                " accepting=excluded.accepting, last_seen=excluded.last_seen,"
                " updated_at=excluded.updated_at",
                (agent_id, instance_id, alias, platform, state,
                 1 if healthy is None or healthy else 0,
                 1 if accepting is None or accepting else 0,
                 now, now, now))
            self._conn.commit()
        return self._seat_instance_dict(agent_id, instance_id)

    def seat_heartbeat(self, agent_id, instance_id, state=None, healthy=None,
                       accepting=None):
        agent_id = self.resolve_seat_id(agent_id)
        instance_id = _text(instance_id, "instance", 120)
        row = self._conn.execute(
            "SELECT * FROM seat_instances WHERE agent_id=? AND instance_id=?",
            (agent_id, instance_id)).fetchone()
        if row is None:
            return self.seat_register(agent_id, instance_id, state=state,
                                      healthy=healthy, accepting=accepting)
        now = _now()
        new_state = state if state in ("online", "background") else row["state"]
        if new_state == "offline":
            new_state = "online"
        with self._lock:
            self._conn.execute(
                "UPDATE seat_instances SET state=?, healthy=?, accepting=?,"
                " last_seen=?, updated_at=? WHERE agent_id=? AND instance_id=?",
                (new_state,
                 row["healthy"] if healthy is None else (1 if healthy else 0),
                 row["accepting"] if accepting is None else (1 if accepting else 0),
                 now, now, agent_id, instance_id))
            self._conn.commit()
        return self._seat_instance_dict(agent_id, instance_id)

    def seat_unregister(self, agent_id, instance_id):
        agent_id = self.resolve_seat_id(agent_id)
        instance_id = _text(instance_id, "instance", 120)
        now = _now()
        with self._lock:
            self._conn.execute(
                "UPDATE seat_instances SET state='offline', last_seen=?,"
                " updated_at=? WHERE agent_id=? AND instance_id=?",
                (now, now, agent_id, instance_id))
            self._conn.commit()
        return {"ok": True}

    def _seat_instance_dict(self, agent_id, instance_id):
        row = self._conn.execute(
            "SELECT * FROM seat_instances WHERE agent_id=? AND instance_id=?",
            (agent_id, instance_id)).fetchone()
        if row is None:
            return None
        return self._seat_instance_row_dict(row)

    def _seat_instance_row_dict(self, row, answering=False):
        now = _now()
        fresh = (now - row["last_seen"]) <= PRESENCE_ONLINE_SECONDS
        state = row["state"]
        if state != "offline" and not fresh:
            state = "offline"
        return {"instance_id": row["instance_id"], "alias": row["alias"],
                "platform": row["platform"], "state": state,
                "healthy": bool(row["healthy"]),
                "accepting": bool(row["accepting"]),
                "last_seen": row["last_seen"], "answering": bool(answering),
                "fresh": bool(fresh and state != "offline"),
                "age_seconds": int(now - row["last_seen"])}

    def shares_channel_with(self, agent_a, agent_b):
        row = self._conn.execute(
            "SELECT 1 FROM channel_members m1"
            " JOIN channel_members m2 ON m2.channel_id=m1.channel_id"
            " WHERE m1.agent_id=? AND m2.agent_id=? LIMIT 1",
            (agent_a, agent_b)).fetchone()
        return row is not None

    def seat_instances(self, agent_id):
        """Self-only detail: this agent's active instances + governed orthogonal
        presence and dual-end (Android/iOS) client projection."""
        agent_id = self.resolve_seat_id(agent_id)
        rows = self._conn.execute(
            "SELECT * FROM seat_instances WHERE agent_id=?"
            " ORDER BY last_seen DESC", (agent_id,)).fetchall()
        now = _now()
        answering = {r["holder_instance"] for r in self._conn.execute(
            "SELECT DISTINCT holder_instance FROM message_claims"
            " WHERE seat_id=? AND state IN ('claimed','submitted')"
            " AND expires_at IS NOT NULL AND expires_at > ?",
            (agent_id, now)).fetchall() if r["holder_instance"]}
        active_instances = []
        for r in rows:
            age = max(0.0, now - r["last_seen"])
            if age > seat_governance_wiring.STALE_INSTANCE_PURGE:
                continue
            active_instances.append(
                self._seat_instance_row_dict(r, r["instance_id"] in answering)
            )
        presence = self._presence_map([agent_id]).get(agent_id)
        active = self.get_active_instance(agent_id)
        for item in active_instances:
            item["is_active"] = item["instance_id"] == active["instance_id"]
            item["duty"] = "active" if item["is_active"] else "standby"
        projected = {
            "agent_id": agent_id,
            "instances": active_instances,
            "presence": presence,
            "active_instance": active,
        }
        projected["client_projection"] = (
            seat_governance_wiring.project_dual_client_view(projected)
        )
        return projected

    def _presence_map(self, agent_ids):
        """Aggregate presence per agent using orthogonal seat governance:
        purges >24h zombie instances, distinguishes recently_active from
        accepting/dispatchable, and preserves backward-compatible keys."""
        out = {}
        now = _now()
        ids = list(dict.fromkeys(agent_ids))
        if not ids:
            return out
        q = ",".join("?" for _ in ids)
        inst = {}
        for r in self._conn.execute(
                "SELECT * FROM seat_instances WHERE agent_id IN (%s)" % q,
                ids).fetchall():
            inst.setdefault(r["agent_id"], []).append(r)
        polls = {}
        for r in self._conn.execute(
                "SELECT agent_id, MAX(at) AS at FROM agent_polls"
                " WHERE agent_id IN (%s) GROUP BY agent_id" % q, ids).fetchall():
            polls[r["agent_id"]] = r["at"]
        posts = {}
        for r in self._conn.execute(
                "SELECT agent_id, MAX(created_at) AS at FROM messages"
                " WHERE agent_id IN (%s) GROUP BY agent_id" % q, ids).fetchall():
            posts[r["agent_id"]] = r["at"]
        answering_by_agent = {}
        for r in self._conn.execute(
                "SELECT DISTINCT seat_id, holder_instance FROM message_claims"
                " WHERE seat_id IN (%s) AND state IN ('claimed','submitted')"
                " AND expires_at IS NOT NULL AND expires_at > ?" % q,
                (*ids, now)).fetchall():
            if r["holder_instance"]:
                answering_by_agent.setdefault(r["seat_id"], set()).add(
                    r["holder_instance"])
        claimed_agents = {
            r["assignee_id"] for r in self._conn.execute(
                "SELECT DISTINCT assignee_id FROM tasks"
                " WHERE assignee_id IN (%s) AND state='claimed'" % q,
                ids).fetchall()
        }
        for aid in ids:
            rows = inst.get(aid, [])
            answering = answering_by_agent.get(aid, set())
            channel_last_seen = None
            for src_at in (polls.get(aid), posts.get(aid)):
                if src_at is not None:
                    channel_last_seen = (
                        src_at if channel_last_seen is None
                        else max(channel_last_seen, src_at)
                    )
            display_last_seen = channel_last_seen
            raw_instances = []
            for r in rows:
                age = max(0.0, now - r["last_seen"])
                if r["state"] != "offline":
                    display_last_seen = (
                        r["last_seen"] if display_last_seen is None
                        else max(display_last_seen, r["last_seen"])
                    )
                    raw_instances.append(
                        self._seat_instance_row_dict(
                            r, r["instance_id"] in answering))
                elif age > seat_governance_wiring.STALE_INSTANCE_PURGE:
                    raw_instances.append(
                        self._seat_instance_row_dict(
                            r, r["instance_id"] in answering))
            if display_last_seen is None and rows:
                stale_offline_ts = [
                    r["last_seen"] for r in rows
                    if (now - r["last_seen"])
                    > seat_governance_wiring.PRESENCE_ACTIVITY_TIMEOUT
                ]
                if stale_offline_ts:
                    display_last_seen = max(stale_offline_ts)
            raw_presence = (
                {"last_seen": channel_last_seen}
                if channel_last_seen is not None else None
            )
            projected = seat_governance_wiring.project_platform_api_response(
                aid,
                {"instances": raw_instances, "presence": raw_presence},
                is_task_claimed=(aid in claimed_agents),
                now=now,
            )
            if projected["presence"]["last_seen"] is None and display_last_seen is not None:
                projected["presence"]["last_seen"] = display_last_seen
                projected["presence"]["last_seen_age_seconds"] = int(
                    round(max(0.0, now - display_last_seen))
                )
            out[aid] = projected["presence"]
        return out

    # ---- on-duty instance (one pointer per seat; not a seat_instances row)
    # ---- and session-seat presence (any authenticated call) ----
    def set_active_instance(self, seat_id, instance_id, updated_by):
        """Point a seat at one registered instance. One row per seat.

        The instance must already exist in seat_instances. This does not
        register, heartbeat, or change that row. Unset stays "no row".
        """
        seat_id = self.resolve_seat_id(_text(seat_id, "agent_id", 120))
        updated_by = _text(updated_by, "updated_by", 120)
        if instance_id is None or instance_id == "":
            with self._lock:
                self._conn.execute(
                    "DELETE FROM seat_active_instance WHERE agent_id=?",
                    (seat_id,))
                self._web_seat_audit_locked(
                    updated_by, "seat_set_active_instance",
                    f"{seat_id} -> standby")
                self._conn.commit()
            return self.get_active_instance(seat_id)
        instance_id = _text(instance_id, "instance_id", 120)
        agent = self.get_agent(seat_id)
        if agent is None or not agent.get("enabled"):
            raise PlatformError("席位不存在", 404, "agent_not_found")
        now = _now()
        with self._lock:
            registered = self._conn.execute(
                "SELECT * FROM seat_instances WHERE agent_id=? AND instance_id=?",
                (seat_id, instance_id)).fetchone()
            if registered is None:
                raise PlatformError("实例未登记", 404, "instance_not_registered")
            # An offline/stale instance must never take duty: it
            # would block the online instance while answering
            # nothing (Android-offline-steals-duty root cause).
            if (registered["state"] == "offline"
                    or now - registered["last_seen"] > PRESENCE_ONLINE_SECONDS):
                raise PlatformError("实例离线，不能设为当值", 409,
                              "instance_offline")
            self._conn.execute(
                "INSERT INTO seat_active_instance"
                " (agent_id, instance_id, updated_by, updated_at)"
                " VALUES (?,?,?,?)"
                " ON CONFLICT(agent_id) DO UPDATE SET"
                " instance_id=excluded.instance_id,"
                " updated_by=excluded.updated_by,"
                " updated_at=excluded.updated_at",
                (seat_id, instance_id, updated_by, now))
            self._web_seat_audit_locked(
                updated_by, "seat_set_active_instance",
                f"{seat_id} -> {instance_id}")
            self._conn.commit()
        return self.get_active_instance(seat_id)

    def get_active_instance(self, seat_id):
        """Read the on-duty pointer. No row means every instance stands by."""
        seat_id = self.resolve_seat_id(_text(seat_id, "agent_id", 120))
        row = self._conn.execute(
            "SELECT agent_id, instance_id, updated_by, updated_at"
            " FROM seat_active_instance WHERE agent_id=?",
            (seat_id,)).fetchone()
        if row is None:
            return {"agent_id": seat_id, "instance_id": None,
                    "updated_by": None, "updated_at": None,
                    "standby": True,
                    "semantics": "all_instances_standby"}
        return {"agent_id": row["agent_id"], "instance_id": row["instance_id"],
                "updated_by": row["updated_by"], "updated_at": row["updated_at"],
                "standby": False, "semantics": "active_instance"}


    # ---- unified custom web seats -------------------------------------
    def _web_seat_audit_locked(self, actor_id, tool_name, summary):
        actor = self.get_agent(actor_id) or {}
        self._conn.execute(
            "INSERT INTO seat_tool_events"
            " (at, agent_id, agent_name, tool_name, summary)"
            " VALUES (?,?,?,?,?)",
            (_now(), actor_id, actor.get("name") or actor_id,
             tool_name, summary[:500]))

    @staticmethod
    def _web_seat_site_dict(row):
        if row is None:
            return None
        item = dict(row)
        item["driver_verified"] = bool(item["driver_verified"])
        item["readiness"] = "ready" if item["driver_verified"] else "observe_only"
        item["required_gates"] = ["login", "send", "extract", "completion"]
        return item

    def web_seat_site(self, seat_id):
        seat_id = self.resolve_seat_id(seat_id)
        row = self._conn.execute(
            "SELECT * FROM web_seat_sites WHERE seat_id=?",
            (seat_id,)).fetchone()
        return self._web_seat_site_dict(row)

    def list_web_seat_sites(self):
        rows = self._conn.execute(
            "SELECT * FROM web_seat_sites ORDER BY provider_id, seat_id"
        ).fetchall()
        return [self._web_seat_site_dict(row) for row in rows]

    def upsert_web_seat_site(self, owner_id, payload, adopt_existing=False,
                             channel_ids=None):
        """Create/join the one stable seat for a provider account.

        The definition syncs across devices; login state never does.
        Repeating the same origin+account label returns the same seat.
        An existing agent with the derived id is adopted only when the
        owner explicitly says so (Gemini's gemini-web / Claude's
        claude-web), preventing a custom URL from hijacking an identity.

        If the derived seat id is a merged alias (gpt-web -> chatgpt),
        the site definition attaches to the canonical seat instead:
        no privileged-seat refusal, the canonical seat's name/scopes/
        tool profile are preserved (a coordinator stays coordinator),
        and the duty profile is written to the alias row, which is
        what caps the embedded leg's alias session.
        """
        try:
            site = web_seat_sites.normalize_site(payload)
        except web_seat_sites.WebSeatSiteError as exc:
            raise PlatformError(str(exc), 400, "invalid_web_seat_site") from exc
        if channel_ids is None:
            channel_ids = []
        if (not isinstance(channel_ids, list) or len(channel_ids) > 20
                or any(not isinstance(c, str) or not c.strip()
                       for c in channel_ids)):
            raise PlatformError("channel_ids 无效", 400, "invalid_argument")
        now = _now()
        created_agent = False
        created_site = False
        derived_id = site["seat_id"]
        canonical_id = self.resolve_seat_id(derived_id)
        alias_from = derived_id if canonical_id != derived_id else None
        with self._lock:
            by_key = self._conn.execute(
                "SELECT * FROM web_seat_sites WHERE site_key=?",
                (site["site_key"],)).fetchone()
            if by_key is not None and \
                    self.resolve_seat_id(by_key["seat_id"]) != canonical_id:
                raise PlatformError("该站点账号已绑定另一个席位", 409,
                              "web_seat_site_conflict")
            existing_site = by_key
            if existing_site is None:
                existing_site = self._conn.execute(
                    "SELECT * FROM web_seat_sites WHERE seat_id=?",
                    (canonical_id,)).fetchone()
            if existing_site is not None and \
                    existing_site["site_key"] != site["site_key"]:
                raise PlatformError("稳定席位 ID 已绑定其他站点账号", 409,
                              "web_seat_site_conflict")
            agent = self._conn.execute(
                "SELECT * FROM agents WHERE id=?", (canonical_id,)).fetchone()
            if agent is not None and existing_site is None \
                    and not adopt_existing and not alias_from:
                raise PlatformError(
                    "席位已存在；确认这是同一账号后用 adopt_existing 收养",
                    409, "web_seat_adopt_required")
            if agent is not None:
                scopes = set((agent["scopes"] or "").split(",")) - {""}
                # A direct privileged seat is still never converged;
                # an alias-resolved canonical coordinator is the
                # merged seat the owner already approved, so its site
                # definition syncs without downgrading it.  Owner is
                # never a merge target and stays refused either way.
                if "owner" in scopes or \
                        (scopes - {"agent"} and not alias_from):
                    raise PlatformError(
                        "不能把带 owner/coordinator 权限的席位收敛为网页席位",
                        409, "web_seat_privileged_seat")
                if agent["deleted_at"] is not None:
                    raise PlatformError("席位已删除", 409, "web_seat_deleted")
            if alias_from and agent is not None:
                # One seat, one display name: the canonical name wins
                # over the preset's web-leg label.
                site = dict(site, name=agent["name"],
                            display_name=agent["name"])
            try:
                if agent is None:
                    self._conn.execute(
                        "INSERT INTO agents"
                        " (id,name,token_hash,scopes,roles,enabled,created_at,tool_profile)"
                        " VALUES (?,?,?,'agent',?,1,?,?)",
                        (canonical_id, site["display_name"],
                         _hash_token(secrets.token_urlsafe(32)),
                         site["roles"], now, site["tool_profile"]))
                    created_agent = True
                elif alias_from:
                    # Duty caps the embedded leg via the alias row;
                    # the canonical seat keeps its name, scopes and
                    # full tool profile, and only gains the duty roles
                    # (so the alias session's role intersection keeps
                    # e.g. review).  The alias row stays disabled.
                    self._conn.execute(
                        "UPDATE agents SET roles=?, tool_profile=?"
                        " WHERE id=?",
                        (site["roles"], site["tool_profile"], derived_id))
                    roles = sorted(
                        {r for r in (agent["roles"] or "").split(",") if r}
                        | {r for r in site["roles"].split(",") if r})
                    self._conn.execute(
                        "UPDATE agents SET roles=?, enabled=1 WHERE id=?",
                        (",".join(roles), canonical_id))
                else:
                    # Duty is part of the synced definition.  Updating it
                    # is an owner action and is audited below.
                    self._conn.execute(
                        "UPDATE agents SET name=?, roles=?, tool_profile=?,"
                        " enabled=1 WHERE id=?",
                        (site["display_name"], site["roles"],
                         site["tool_profile"], canonical_id))
                if existing_site is None:
                    self._conn.execute(
                        "INSERT INTO web_seat_sites"
                        " (seat_id,site_key,name,display_name,entry_url,login_url,"
                        " origin,provider_id,driver_id,driver_verified,"
                        " account_label,duty_role,created_by,created_at,updated_at)"
                        " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        (canonical_id, site["site_key"], site["name"],
                         site["display_name"], site["entry_url"],
                         site["login_url"], site["origin"],
                         site["provider_id"], site["driver_id"],
                         1 if site["driver_verified"] else 0,
                         site["account_label"], site["duty_role"],
                         owner_id, now, now))
                    created_site = True
                else:
                    self._conn.execute(
                        "UPDATE web_seat_sites SET seat_id=?,name=?,"
                        "display_name=?,entry_url=?,login_url=?,"
                        "duty_role=?,updated_at=? WHERE seat_id=?",
                        (canonical_id, site["name"], site["display_name"],
                         site["entry_url"], site["login_url"],
                         site["duty_role"], now, existing_site["seat_id"]))
                self._web_seat_audit_locked(
                    owner_id, "web_seat_site_upsert",
                    f"{canonical_id} {site['provider_id']} {site['duty_role']}")
                self._conn.commit()
            except Exception:
                self._conn.rollback()
                raise
        joined, errors = [], []
        for channel_id in channel_ids:
            try:
                self.add_channel_member(channel_id.strip(), canonical_id)
                joined.append(channel_id.strip())
            except PlatformError as exc:
                errors.append({"channel_id": channel_id.strip(),
                               "error": exc.message})
        result = self.web_seat_site(canonical_id)
        result.update({"created_agent": created_agent,
                       "created_site": created_site,
                       "joined_channel_ids": joined,
                       "channel_errors": errors,
                       "derived_seat_id": derived_id,
                       "alias_from": alias_from})
        return result

    def _merge_message_claims_locked(self, old_id, target_id, now):
        """Move message_claims to the canonical seat, merging rows
        that collide on (channel, message): both legs of the merged
        seat may have claimed the same message, and after the merge
        there must be exactly one claim row so the legs dedupe
        against each other.  The more advanced state wins; version
        and attempts never regress.  Caller holds the lock and the
        surrounding transaction."""
        rank = {"open": 0, "failed": 1, "claimed": 2, "submitted": 3,
                "unknown": 3, "unknown_final": 3, "completed": 4}
        moved = merged = 0
        rows = self._conn.execute(
            "SELECT * FROM message_claims WHERE seat_id=?",
            (old_id,)).fetchall()
        for row in rows:
            clash = self._conn.execute(
                "SELECT * FROM message_claims WHERE channel_id=?"
                " AND message_id=? AND seat_id=?",
                (row["channel_id"], row["message_id"], target_id)).fetchone()
            if clash is None:
                self._conn.execute(
                    "UPDATE message_claims SET seat_id=?, updated_at=?"
                    " WHERE channel_id=? AND message_id=? AND seat_id=?",
                    (target_id, now, row["channel_id"], row["message_id"],
                     old_id))
                moved += 1
                continue
            winner = row if rank.get(row["state"], 0) > \
                rank.get(clash["state"], 0) else clash
            firsts = [x for x in (row["first_claim_at"],
                                  clash["first_claim_at"]) if x]
            self._conn.execute(
                "UPDATE message_claims SET claim_version=?,"
                " holder_instance=?, state=?, first_claim_at=?,"
                " holder_since=?, claimed_at=?, expires_at=?,"
                " attempts=?, notice_sent=?, skip_count=?, updated_at=?"
                " WHERE channel_id=? AND message_id=? AND seat_id=?",
                (max(row["claim_version"], clash["claim_version"]),
                 winner["holder_instance"], winner["state"],
                 min(firsts) if firsts else None,
                 winner["holder_since"], winner["claimed_at"],
                 winner["expires_at"],
                 max(row["attempts"], clash["attempts"]),
                 1 if (row["notice_sent"] or clash["notice_sent"]) else 0,
                 row["skip_count"] + clash["skip_count"], now,
                 row["channel_id"], row["message_id"], target_id))
            self._conn.execute(
                "DELETE FROM message_claims WHERE channel_id=?"
                " AND message_id=? AND seat_id=?",
                (row["channel_id"], row["message_id"], old_id))
            merged += 1
        return {"moved": moved, "merged": merged}

    def _rekey_dms_locked(self, old_id, target_id):
        """Recompute DM keys after a seat merge.  Memberships have
        already moved old->target, so a DM with the old seat and a DM
        with the target seat for the same peer are now the same pair:
        the earliest stays primary with the canonical dm_key, later
        duplicates are soft-archived with a redirect (history stays
        readable), and a DM between the two merged identities becomes
        a self-DM and is archived with no key.  No commit: the merge
        transaction owns atomicity."""
        rows = self._conn.execute(
            "SELECT id, created_at, dm_key FROM channels"
            " WHERE kind='dm' ORDER BY created_at, id").fetchall()
        groups = {}
        archived = 0
        affected = []
        for row in rows:
            members = [m["agent_id"] for m in self._conn.execute(
                "SELECT agent_id FROM channel_members WHERE channel_id=?",
                (row["id"],)).fetchall()]
            if target_id not in members and not (
                    row["dm_key"] and old_id in row["dm_key"].split("|")):
                continue
            affected.append(row["id"])
            distinct = sorted(set(members))
            if len(distinct) == 2:
                groups.setdefault(self.dm_key_for(*distinct),
                                  []).append(row["id"])
            elif len(distinct) > 2:
                # Not a 1:1 DM at all (legacy data): drop any stale
                # pair key but never archive somebody's channel here.
                self._conn.execute(
                    "UPDATE channels SET dm_key=NULL WHERE id=?",
                    (row["id"],))
            else:
                # Self-DM after merging its two members (or a DM left
                # with a single member): no pair key can exist.
                self._conn.execute(
                    "UPDATE channels SET dm_key=NULL, archived=1,"
                    " dm_redirect=NULL WHERE id=?", (row["id"],))
                archived += 1
        # Clear keys first so reassigning a primary can never trip
        # the partial unique index mid-flight.
        for channel_id in affected:
            self._conn.execute(
                "UPDATE channels SET dm_key=NULL WHERE id=?",
                (channel_id,))
        for key, ids in groups.items():
            primary = ids[0]
            self._conn.execute(
                "UPDATE channels SET dm_key=?, archived=0,"
                " dm_redirect=NULL WHERE id=?", (key, primary))
            for dup in ids[1:]:
                self._conn.execute(
                    "UPDATE channels SET dm_key=NULL, archived=1,"
                    " dm_redirect=? WHERE id=?", (primary, dup))
                archived += 1
        return {"dm_pairs": len(groups), "archived_duplicates": archived}

    def merge_web_seat_alias(self, owner_id, old_id, target_id, reason=""):
        """Merge an old web/bridge identity into the stable seat.

        History rows keep the old id; structured references and old
        tokens canonicalize through web_seat_aliases.  Queued work and
        channel memberships move, instances move, and the old agent is
        disabled so it no longer appears as a second live seat.

        A plain worker identity may merge into a coordinator seat
        (gpt-web worker_review -> chatgpt coordinator): the alias
        session cap in _canonical_agent_dict keeps the embedded leg
        at agent+worker_review while direct canonical credentials
        keep coordinator.  The reverse never merges, and owner is
        never either side, so no credential can gain privilege by
        being merged.
        """
        old_id = _text(old_id, "old_id", 120)
        target_id = _text(target_id, "target_id", 120)
        reason = _text(reason, "reason", 500, required=False) or ""
        if old_id == target_id:
            raise PlatformError("新旧席位 ID 必须不同", 400, "invalid_argument")
        if self.resolve_seat_id(old_id) != old_id:
            raise PlatformError("旧身份已经是别名", 409, "web_seat_alias_exists")
        target_id = self.resolve_seat_id(target_id)
        now = _now()
        with self._lock:
            old = self._conn.execute(
                "SELECT * FROM agents WHERE id=?", (old_id,)).fetchone()
            target = self._conn.execute(
                "SELECT * FROM agents WHERE id=? AND deleted_at IS NULL",
                (target_id,)).fetchone()
            if old is None or target is None:
                raise PlatformError("席位不存在", 404, "agent_not_found")
            old_scopes = set((old["scopes"] or "").split(",")) - {""}
            target_scopes = set((target["scopes"] or "").split(",")) - {""}
            if old_scopes - {"agent"} or \
                    target_scopes - {"agent", "coordinator"}:
                raise PlatformError(
                    "只有普通 worker 身份能合并进 agent/coordinator 席位，"
                    "owner 与带权旧身份不能合并",
                    409, "web_seat_privileged_seat")
            old_site = self._conn.execute(
                "SELECT * FROM web_seat_sites WHERE seat_id=?",
                (old_id,)).fetchone()
            target_site = self._conn.execute(
                "SELECT * FROM web_seat_sites WHERE seat_id=?",
                (target_id,)).fetchone()
            if old_site is not None and target_site is not None and \
                    old_site["site_key"] != target_site["site_key"]:
                raise PlatformError(
                    "新旧席位各绑定不同站点账号，不能合并",
                    409, "web_seat_site_conflict")
            if old_site is None and target_site is None:
                raise PlatformError("目标席位尚无统一站点定义", 409,
                              "web_seat_site_required")
            active = self._conn.execute(
                "SELECT task_id,state FROM tasks WHERE state NOT IN"
                " ('queued','blocked','done','cancelled') AND"
                " (assignee_id=? OR reviewer_id=? OR claimed_by_id=?)"
                " ORDER BY created_at LIMIT 1",
                (old_id, old_id, old_id)).fetchone()
            if active is not None:
                raise PlatformError(
                    f"旧身份仍有进行中任务 {active['task_id']}，先收尾再合并",
                    409, "seat_has_active_tasks")
            try:
                self._conn.execute(
                    "INSERT INTO web_seat_aliases"
                    " (old_id,target_id,created_by,created_at,reason)"
                    " VALUES (?,?,?,?,?)",
                    (old_id, target_id, owner_id, now, reason))
                # Flatten: aliases that pointed at the old seat now
                # point straight at the canonical seat (one level),
                # including rename aliases.
                flattened = self._conn.execute(
                    "UPDATE web_seat_aliases SET target_id=?"
                    " WHERE target_id=? AND old_id<>?",
                    (target_id, old_id, old_id)).rowcount
                self._conn.execute(
                    "UPDATE seat_id_aliases SET new_id=? WHERE new_id=?",
                    (target_id, old_id))
                # The site definition follows the seat: a worker leg's
                # site row moves onto the canonical seat (displayed
                # under the canonical name), so upserts and the duty
                # gate resolve to the one merged seat.
                site_moved = False
                if old_site is not None and target_site is None:
                    self._conn.execute(
                        "UPDATE web_seat_sites SET seat_id=?, name=?,"
                        " display_name=?, updated_at=? WHERE seat_id=?",
                        (target_id, target["name"], target["name"],
                         now, old_id))
                    site_moved = True
                elif old_site is not None:
                    self._conn.execute(
                        "DELETE FROM web_seat_sites WHERE seat_id=?",
                        (old_id,))
                # The canonical seat gains the worker leg's duty roles
                # (name/scopes/tool profile untouched), so the alias
                # session's role intersection keeps e.g. review.
                roles = sorted(
                    {r for r in (old["roles"] or "").split(",") if r}
                    | {r for r in (target["roles"] or "").split(",") if r})
                self._conn.execute(
                    "UPDATE agents SET roles=? WHERE id=?",
                    (",".join(roles), target_id))
                # Queued work follows the account; terminal history
                # does not.  assigned_reviewer moves too, or the
                # embedded leg could never claim its designated
                # reviews under the canonical id.
                for column in ("assignee_id", "reviewer_id",
                               "reserved_for_id", "assigned_reviewer_id"):
                    self._conn.execute(
                        f"UPDATE tasks SET {column}=? WHERE {column}=?"
                        " AND state IN ('queued','blocked')",
                        (target_id, old_id))
                claims = self._merge_message_claims_locked(
                    old_id, target_id, now)
                memberships = self._conn.execute(
                    "SELECT channel_id FROM channel_members WHERE agent_id=?",
                    (old_id,)).fetchall()
                for row in memberships:
                    self._conn.execute(
                        "INSERT INTO channel_members"
                        " (channel_id,agent_id,agent_name,joined_at)"
                        " VALUES (?,?,?,?)"
                        " ON CONFLICT(channel_id,agent_id) DO UPDATE SET"
                        " agent_name=excluded.agent_name",
                        (row["channel_id"], target_id, target["name"], now))
                self._conn.execute(
                    "DELETE FROM channel_members WHERE agent_id=?", (old_id,))
                dms = self._rekey_dms_locked(old_id, target_id)
                instances = self._conn.execute(
                    "SELECT * FROM seat_instances WHERE agent_id=?",
                    (old_id,)).fetchall()
                moved_instances = []
                for row in instances:
                    instance_id = row["instance_id"]
                    clash = self._conn.execute(
                        "SELECT 1 FROM seat_instances"
                        " WHERE agent_id=? AND instance_id=?",
                        (target_id, instance_id)).fetchone()
                    if clash:
                        instance_id = f"{old_id}:{instance_id}"[:120]
                    self._conn.execute(
                        "INSERT INTO seat_instances"
                        " (agent_id,instance_id,alias,platform,state,healthy,"
                        " accepting,last_seen,created_at,updated_at)"
                        " VALUES (?,?,?,?,?,?,?,?,?,?)"
                        " ON CONFLICT(agent_id,instance_id) DO UPDATE SET"
                        " alias=excluded.alias,platform=excluded.platform,"
                        " state=excluded.state,healthy=excluded.healthy,"
                        " accepting=excluded.accepting,"
                        " last_seen=excluded.last_seen,updated_at=excluded.updated_at",
                        (target_id, instance_id, row["alias"], row["platform"],
                         row["state"], row["healthy"], row["accepting"],
                         row["last_seen"], row["created_at"], now))
                    moved_instances.append(instance_id)
                self._conn.execute(
                    "DELETE FROM seat_instances WHERE agent_id=?", (old_id,))
                old_active = self._conn.execute(
                    "SELECT instance_id FROM seat_active_instance"
                    " WHERE agent_id=?", (old_id,)).fetchone()
                target_active = self._conn.execute(
                    "SELECT instance_id FROM seat_active_instance"
                    " WHERE agent_id=?", (target_id,)).fetchone()
                if old_active is not None and target_active is None:
                    moved = old_active["instance_id"]
                    if moved not in moved_instances and moved_instances:
                        moved = moved_instances[0]
                    self._conn.execute(
                        "INSERT INTO seat_active_instance"
                        " (agent_id,instance_id,updated_by,updated_at)"
                        " VALUES (?,?,?,?)",
                        (target_id, moved, owner_id, now))
                self._conn.execute(
                    "DELETE FROM seat_active_instance WHERE agent_id=?",
                    (old_id,))
                self._conn.execute(
                    "UPDATE agents SET enabled=0 WHERE id=?", (old_id,))
                self._web_seat_audit_locked(
                    owner_id, "web_seat_alias_merge",
                    f"{old_id} -> {target_id} {reason}".strip())
                self._conn.commit()
            except Exception:
                self._conn.rollback()
                raise
        return {"ok": True, "old_id": old_id, "target_id": target_id,
                "moved_instances": moved_instances,
                "history_preserved": True,
                "site_moved": site_moved,
                "aliases_flattened": flattened,
                "message_claims": claims,
                "dms": dms}

    def note_session_presence(self, agent_id, tool_name):
        """Refresh one seat's session presence. Never raises.

        A failed refresh must not break the authenticated call that
        triggered it, and must not leave the shared connection in an
        aborted transaction.
        """
        try:
            if not isinstance(agent_id, str) or not agent_id.strip():
                return
            agent_id = agent_id.strip()[:120]
            if not isinstance(tool_name, str):
                tool_name = ""
            tool_name = tool_name.strip()[:120]
            now = _now()
            with self._lock:
                try:
                    self._conn.execute(
                        "INSERT INTO seat_session_presence"
                        " (agent_id, last_action_at, tool_name)"
                        " VALUES (?,?,?)"
                        " ON CONFLICT(agent_id) DO UPDATE SET"
                        " last_action_at=excluded.last_action_at,"
                        " tool_name=excluded.tool_name",
                        (agent_id, now, tool_name))
                    self._conn.commit()
                    try:
                        supervision_stream.notify_stream()
                    except Exception:
                        pass
                except Exception:
                    try:
                        self._conn.rollback()
                    except Exception:
                        pass
        except Exception:
            return

    def session_presence_map(self, agent_ids):
        """agent_id -> {last_action_at, tool_name}. Empty on any failure."""
        try:
            ids = [a for a in agent_ids if isinstance(a, str) and a]
            if not ids:
                return {}
            q = ",".join("?" for _ in ids)
            rows = self._conn.execute(
                "SELECT agent_id, last_action_at, tool_name"
                " FROM seat_session_presence WHERE agent_id IN (%s)" % q,
                ids).fetchall()
        except Exception:
            try:
                self._conn.rollback()
            except Exception:
                pass
            return {}
        return {r["agent_id"]: {"last_action_at": r["last_action_at"],
                                "tool_name": r["tool_name"]} for r in rows}

    _TOOL_STREAM_IGNORED = frozenset({
        "supervision_snapshot", "supervision_card",
        "tools/list", "initialize", "notifications/initialized", "ping",
    })
    _TOOL_EVENTS_MAX_ROWS = 5000

    def record_tool_event(self, agent_id, tool_name, agent_name="",
                          task_id=None, project_id=None, summary=""):
        """Append one bounded tool-call event for live supervision streaming.

        Never raises; failures are swallowed after rollback so tool calls
        stay unaffected.
        """
        try:
            if not isinstance(agent_id, str) or not agent_id.strip():
                return
            if not isinstance(tool_name, str) or not tool_name.strip():
                return
            agent_id = agent_id.strip()[:120]
            tool_name = tool_name.strip()[:120]
            if tool_name in self._TOOL_STREAM_IGNORED:
                return
            agent_name = (agent_name.strip()[:120]
                          if isinstance(agent_name, str) else "")
            task_id = (task_id.strip()[:120]
                       if isinstance(task_id, str) and task_id.strip() else None)
            project_id = (project_id.strip()[:120]
                          if isinstance(project_id, str) and project_id.strip()
                          else None)
            clean_summary = " ".join(
                (summary if isinstance(summary, str) else "")
                .replace("\r", " ").replace("\n", " ").split()
            )[:160]
            now = _now()
            with self._lock:
                try:
                    cur = self._conn.execute(
                        "INSERT INTO seat_tool_events"
                        " (at, agent_id, agent_name, tool_name, task_id,"
                        " project_id, summary)"
                        " VALUES (?,?,?,?,?,?,?)",
                        (now, agent_id, agent_name, tool_name, task_id,
                         project_id, clean_summary))
                    last_seq = cur.lastrowid or 0
                    if last_seq > self._TOOL_EVENTS_MAX_ROWS and last_seq % 200 == 0:
                        cutoff = last_seq - self._TOOL_EVENTS_MAX_ROWS
                        self._conn.execute(
                            "DELETE FROM seat_tool_events WHERE seq <= ?",
                            (cutoff,))
                    self._conn.commit()
                    try:
                        supervision_stream.notify_stream()
                    except Exception:
                        pass
                except Exception:
                    try:
                        self._conn.rollback()
                    except Exception:
                        pass
        except Exception:
            return

    def tool_events_after(self, after_tool_seq=0, limit=100, agent_ids=None,
                          project_ids=None):
        """Read-only tool-call events after after_tool_seq within visibility scope."""
        try:
            limit = max(1, min(int(limit), 200))
            after_tool_seq = max(0, int(after_tool_seq or 0))
            clauses = ["seq > ?"]
            params = [after_tool_seq]
            if agent_ids is not None:
                ids = [a for a in agent_ids if isinstance(a, str) and a]
                if not ids:
                    return []
                q = ",".join("?" for _ in ids)
                clauses.append(f"agent_id IN ({q})")
                params.extend(ids)
            if project_ids is not None:
                pids = [p for p in project_ids if isinstance(p, str) and p]
                if not pids:
                    return []
                q = ",".join("?" for _ in pids)
                clauses.append(f"(project_id IN ({q}) OR project_id IS NULL)")
                params.extend(pids)
            sql = (
                "SELECT seq, at, agent_id, agent_name, tool_name, task_id,"
                " project_id, summary FROM seat_tool_events"
                " WHERE " + " AND ".join(clauses) +
                " ORDER BY seq ASC LIMIT ?"
            )
            params.append(limit)
            with self._lock:
                rows = self._conn.execute(sql, tuple(params)).fetchall()
            return [dict(r) for r in rows]
        except Exception:
            return []

    def recent_tool_events(self, limit=40, agent_ids=None, project_ids=None):
        """Return latest N tool-call events in ascending seq order."""
        try:
            limit = max(1, min(int(limit), 100))
            clauses = ["1=1"]
            params = []
            if agent_ids is not None:
                ids = [a for a in agent_ids if isinstance(a, str) and a]
                if not ids:
                    return []
                q = ",".join("?" for _ in ids)
                clauses.append(f"agent_id IN ({q})")
                params.extend(ids)
            if project_ids is not None:
                pids = [p for p in project_ids if isinstance(p, str) and p]
                if not pids:
                    return []
                q = ",".join("?" for _ in pids)
                clauses.append(f"(project_id IN ({q}) OR project_id IS NULL)")
                params.extend(pids)
            sql = (
                "SELECT seq, at, agent_id, agent_name, tool_name, task_id,"
                " project_id, summary FROM seat_tool_events"
                " WHERE " + " AND ".join(clauses) +
                " ORDER BY seq DESC LIMIT ?"
            )
            params.append(limit)
            with self._lock:
                rows = self._conn.execute(sql, tuple(params)).fetchall()
            out = [dict(r) for r in rows]
            out.reverse()
            return out
        except Exception:
            return []

    def supervision_cards(self, agent_rows, now=None, task_visible=None):
        """Read-only per-seat cards. Does not write and does not expire leases.

        One card per given agent row. The roster is the bound. A seat with
        several claimed tasks exposes only the latest claim (claim-event
        time, then updated_at, then task_id). Holding that claimed task is
        executing, with or without a progress event. Activity time is the
        latest of the claim, the progress event, the Hand turn report, and
        seat presence last-seen. Stall is a warning on that executing seat
        after 900s with none of those, and does not clear executing.
        A task that has returned to the queue is not executing and not
        stalled. Instance fields are the stored seat_instances columns, not a
        recomputed online state. task_visible, when set, drops tasks the
        caller must not see (coordinator grants) before the card is built.
        """
        now = _now() if now is None else now
        rows = [r for r in agent_rows if r.get("id")]
        # Merged web-seat identities keep a retained agents row for
        # history/audit, but resolve_seat_id canonicalizes every
        # reference to the target seat; the retained old row is not a
        # live seat and must not get its own supervision card. The
        # alias mapping itself is retained untouched.
        try:
            with self._lock:
                alias_old = {r[0] for r in self._conn.execute(
                    "SELECT old_id FROM web_seat_aliases"
                    " WHERE target_id <> old_id")}
        except sqlite3.OperationalError:
            alias_old = set()
        if alias_old:
            rows = [r for r in rows if r["id"] not in alias_old]
        ids = [r["id"] for r in rows]
        empty = {"as_of": now, "bound": "visible_seats", "seat_count": 0,
                 "stall_after_seconds": SUPERVISION_STALL_SECONDS,
                 "lease_expiring_within_seconds": SUPERVISION_LEASE_EXPIRING_SECONDS,
                 "executing_count": 0, "stalled_count": 0, "reviewing_count": 0,
                 "blocked_count": 0, "lease_expiring_count": 0,
                 "anomaly_count": 0,
                 "task_counts": {"queued_work": 0, "pending_review": 0,
                                 "zombie_subtask": 0, "in_progress": 0,
                                 "needs_decision": 0, "blocked": 0},
                 "cards": [], "device_groups": []}
        if not ids:
            return empty
        marks = ",".join("?" for _ in ids)
        with self._lock:
            inst_rows = self._conn.execute(
                "SELECT agent_id, instance_id, state, healthy, accepting,"
                " last_seen FROM seat_instances WHERE agent_id IN (%s)"
                " ORDER BY agent_id, instance_id" % marks, tuple(ids)).fetchall()
            open_rows = self._conn.execute(
                "SELECT task_id, title, state, kind, assignee_id, claimed_by_id,"
                " reviewer_id, lease_until, updated_at, project_id, channel_id, parent_id,"
                " feedback, summary, verdict, branch, commit_sha"
                " FROM tasks WHERE state IN (?,?,?,?,?,?)"
                " AND (assignee_id IN (%s) OR claimed_by_id IN (%s)"
                " OR reviewer_id IN (%s))"
                % (marks, marks, marks),
                (CLAIMED, QUEUED, REVIEWING, DISPATCHED, NEEDS_DECISION,
                 BLOCKED, *ids, *ids, *ids)).fetchall()
        open_rows = [dict(r) for r in open_rows]
        if task_visible is not None:
            open_rows = [r for r in open_rows if task_visible(r)]
        # Quota is self-reported only; no report means null, never invented.
        try:
            with self._lock:
                quota_reports = {r["agent_id"]: dict(r) for r in
                                 self._conn.execute(
                                     "SELECT agent_id, quota_text,"
                                     " quota_reset_at, reported_at FROM"
                                     " agent_status_reports WHERE agent_id"
                                     " IN (%s)" % marks, tuple(ids))}
                delivery_rows = [dict(r) for r in self._conn.execute(
                    "SELECT task_id, title, state, kind, assignee_id,"
                    " claimed_by_id, reviewer_id, updated_at, project_id,"
                    " channel_id, parent_id, verdict, branch, commit_sha"
                    " FROM tasks WHERE assignee_id IN (%s)"
                    " AND state IN (?,?,?) AND kind='work'"
                    " ORDER BY updated_at DESC, task_id DESC" % marks,
                    (*ids, REVIEWING, APPROVED, DONE))]
        except sqlite3.OperationalError:
            quota_reports, delivery_rows = {}, []
        latest_delivery = {}
        for r in delivery_rows:
            if task_visible is not None and not task_visible(r):
                continue
            seat = r.get("assignee_id")
            if seat in set(ids) and seat not in latest_delivery:
                latest_delivery[seat] = {
                    "task_id": r["task_id"], "title": r["title"],
                    "state": r["state"], "delivered_at": r["updated_at"],
                    "verdict": r.get("verdict"), "branch": r.get("branch"),
                    "commit_sha": r.get("commit_sha")}
        claimed_rows = [r for r in open_rows if r["state"] == CLAIMED]
        task_ids = [r["task_id"] for r in claimed_rows]
        event_at = {}
        latest_progress_text = {}
        if task_ids:
            tmarks = ",".join("?" for _ in task_ids)
            with self._lock:
                evs = self._conn.execute(
                    "SELECT task_id, kind, MAX(at) AS at FROM task_events"
                    " WHERE kind IN ('claimed','progress')"
                    " AND task_id IN (%s) GROUP BY task_id, kind" % tmarks,
                    tuple(task_ids)).fetchall()
                prog_rows = self._conn.execute(
                    "SELECT task_id, text FROM task_events"
                    " WHERE kind='progress' AND task_id IN (%s)"
                    " ORDER BY seq DESC" % tmarks,
                    tuple(task_ids)).fetchall()
            for ev in evs:
                event_at[(ev["task_id"], ev["kind"])] = ev["at"]
            for pr in prog_rows:
                tid = pr["task_id"]
                if tid not in latest_progress_text:
                    txt = (pr["text"] or "").strip()
                    if txt:
                        one_line = " ".join(
                            txt.replace("\r", " ").replace("\n", " ").split())
                        latest_progress_text[tid] = (
                            one_line[:239] + "…" if len(one_line) > 240 else one_line)
        presence_map = self.session_presence_map(ids)
        presence = {aid: p["last_action_at"] for aid, p in presence_map.items()}
        presence_tool = {aid: (p.get("tool_name") or "").strip()
                         for aid, p in presence_map.items()}
        instances = {}
        for r in inst_rows:
            instances.setdefault(r["agent_id"], []).append({
                "instance_id": r["instance_id"],
                "state": r["state"],
                "healthy": bool(r["healthy"]),
                "accepting": bool(r["accepting"]),
                "last_seen": r["last_seen"],
            })
        # Category counts (Funk 2026-12-24: 排队和待审混一坨). Queued work,
        # pending review subtasks, zombie subtasks (parent no longer
        # reviewing), in-progress claims and needs_decision are counted
        # separately; a review/pack subtask never inflates queued work.
        parent_ids = sorted({r["parent_id"] for r in open_rows
                             if r.get("parent_id")})
        parent_state = {}
        reviewing_parent_ids = [r["task_id"] for r in open_rows
                                if r["state"] == REVIEWING]
        latest_review = {}
        with self._lock:
            if parent_ids:
                pmarks = ",".join("?" for _ in parent_ids)
                for pr in self._conn.execute(
                        "SELECT task_id, state FROM tasks"
                        " WHERE task_id IN (%s)" % pmarks,
                        tuple(parent_ids)).fetchall():
                    parent_state[pr["task_id"]] = pr["state"]
            if reviewing_parent_ids:
                rmarks = ",".join("?" for _ in reviewing_parent_ids)
                for rr in self._conn.execute(
                        "SELECT task_id, parent_id, state, assignee_id,"
                        " claimed_by_id, updated_at, project_id, channel_id"
                        " FROM tasks WHERE kind='review'"
                        " AND state IN (?,?,?,?,?) AND parent_id IN (%s)"
                        % rmarks,
                        (QUEUED, DISPATCHED, CLAIMED, BLOCKED,
                         NEEDS_DECISION,
                         *reviewing_parent_ids)).fetchall():
                    rr = dict(rr)
                    if task_visible is not None and not task_visible(rr):
                        continue
                    prev = latest_review.get(rr["parent_id"])
                    rank = (rr["updated_at"] or 0, rr["task_id"])
                    if prev is None or rank > prev[0]:
                        latest_review[rr["parent_id"]] = (rank, rr)
        id_set = set(ids)
        categories = {aid: {"queued_work": 0, "pending_review": 0,
                            "zombie_subtask": 0, "in_progress": 0,
                            "needs_decision": 0, "blocked": 0}
                      for aid in ids}
        blocked_by_seat = {aid: [] for aid in ids}
        zombie_by_seat = {aid: [] for aid in ids}
        for r in open_rows:
            kind = r.get("kind") or "work"
            state = r["state"]
            assignee = r.get("assignee_id")
            holder = r.get("claimed_by_id") or assignee
            if kind in ("review", "pack"):
                live = parent_state.get(r.get("parent_id")) == REVIEWING
                if not live and state in (QUEUED, DISPATCHED, CLAIMED,
                                          BLOCKED, NEEDS_DECISION):
                    seat, cat = holder, "zombie_subtask"
                elif kind == "review" and state in (QUEUED, DISPATCHED,
                                                    BLOCKED,
                                                    NEEDS_DECISION):
                    # A live parent's blocked / needs-decision review is
                    # still awaiting a review outcome: count it once as
                    # pending_review (review_state shows the exact state),
                    # never as queued work or a second needs_decision.
                    seat, cat = holder, "pending_review"
                elif state == CLAIMED:
                    seat, cat = holder, "in_progress"
                else:
                    continue
            elif state in (QUEUED, DISPATCHED):
                seat, cat = assignee, "queued_work"
            elif state == CLAIMED:
                seat, cat = holder, "in_progress"
            elif state == NEEDS_DECISION:
                seat, cat = holder, "needs_decision"
            elif state == BLOCKED:
                seat, cat = holder, "blocked"
            else:
                continue
            if seat in categories:
                categories[seat][cat] += 1
                if cat == "zombie_subtask":
                    zombie_by_seat[seat].append(r["task_id"])
        for r in open_rows:
            if r["state"] != BLOCKED:
                continue
            seat = r.get("claimed_by_id") or r.get("assignee_id")
            if seat in blocked_by_seat:
                reason = (r.get("feedback") or r.get("summary") or "")
                blocked_by_seat[seat].append({
                    "task_id": r["task_id"], "title": r["title"],
                    "kind": r.get("kind") or "work",
                    "reason": str(reason).strip()[:500] or None,
                    "updated_at": r["updated_at"]})
        reviewing_by_seat = {}
        reviewing_task_ids = set()
        for r in open_rows:
            if r["state"] != REVIEWING:
                continue
            reviewing_task_ids.add(r["task_id"])
            # 代审 is whoever holds the latest live review subtask, not
            # the parent row's stale reviewer_id after a reassignment.
            latest = latest_review.get(r["task_id"])
            if latest is not None:
                sub = latest[1]
                actual_reviewer = (sub.get("claimed_by_id")
                                   or sub.get("assignee_id"))
                review_task_id, review_state = sub["task_id"], sub["state"]
            else:
                actual_reviewer = r.get("reviewer_id")
                review_task_id = review_state = None
            for seat, role in ((actual_reviewer, "reviewer"),
                               (r.get("assignee_id"), "executor"),
                               (r.get("claimed_by_id"), "executor")):
                if seat not in id_set:
                    continue
                entries = reviewing_by_seat.setdefault(seat, {})
                if r["task_id"] not in entries or role == "reviewer":
                    entries[r["task_id"]] = {
                        "task_id": r["task_id"], "title": r["title"],
                        "state": r["state"], "role": role,
                        "updated_at": r["updated_at"],
                        "assignee_id": r.get("assignee_id"),
                        "reviewer_id": actual_reviewer,
                        "review_task_id": review_task_id,
                        "review_state": review_state,
                        "review_consistent": review_task_id is not None,
                    }
        id_set = set(ids)
        chosen = {}
        for r in claimed_rows:
            seat = r["claimed_by_id"] or r["assignee_id"]
            if seat not in id_set:
                continue
            claimed_at = event_at.get((r["task_id"], "claimed"))
            if claimed_at is None:
                claimed_at = r["updated_at"]
            rank = (claimed_at if claimed_at is not None else 0, r["task_id"])
            prev = chosen.get(seat)
            if prev is None or rank > prev[0]:
                chosen[seat] = (rank, r, claimed_at)
        with self._lock:
            turns, device_groups = device_turn_report.card_overlay(
                self._conn, ids, now, PRESENCE_ONLINE_SECONDS)
        cards = []
        executing_count = 0
        stalled_count = 0
        idle_flags = {"stalled": False, "seconds_since_progress": None,
                      "seconds_since_activity": None, "last_activity_at": None,
                      "lease_expiring": False}
        for agent_row in rows:
            aid = agent_row["id"]
            seat_instances = instances.get(aid, [])
            current = None
            flags = idle_flags
            executing = False
            picked = chosen.get(aid)
            if picked is not None:
                _, task, claimed_at = picked
                last_progress_at = event_at.get((task["task_id"], "progress"))
                hand = turns.get(aid) or {}
                presence_at = supervision_presence_last_seen(
                    now, agent_row.get("last_seen"), presence.get(aid),
                    [item.get("last_seen") for item in seat_instances])
                flags = supervision_stall_flags(
                    now, claimed_at, last_progress_at, task["lease_until"],
                    hand_activity_at=hand.get("last_activity_at"),
                    presence_last_seen=presence_at)
                executing = True
                executing_count += 1
                if flags["stalled"]:
                    stalled_count += 1
                current = {
                    "task_id": task["task_id"],
                    "title": task["title"],
                    "state": task["state"],
                    "claimed_at": claimed_at,
                    "lease_expires_at": task["lease_until"],
                    "last_progress_at": last_progress_at,
                    "latest_progress_text": latest_progress_text.get(task["task_id"]),
                    "lease_remaining_seconds": (
                        task["lease_until"] - now
                        if isinstance(task["lease_until"], (int, float))
                        else None),
                    "lease_expiring": flags["lease_expiring"],
                }
            turn_overlay = turns.get(aid) or device_turn_report._empty_turn()
            last_tool = presence_tool.get(aid) or None
            if last_tool in self._TOOL_STREAM_IGNORED:
                last_tool = None
            has_turn_report = bool(
                turn_overlay.get("last_report_at")
                and not turn_overlay.get("stale")
                and (
                    (turn_overlay.get("current_step") or "").strip()
                    or (turn_overlay.get("message") or "").strip()
                    or (turn_overlay.get("state") or "").strip() not in ("", "idle")
                )
            )
            prog_text = current.get("latest_progress_text") if current else None
            last_tool_at = presence.get(aid)
            has_recent_tool = bool(
                last_tool
                and isinstance(last_tool_at, (int, float))
                and (now - last_tool_at) <= SUPERVISION_STALL_SECONDS
            )
            activity_summary = (
                (turn_overlay.get("current_step") or "").strip()
                or (turn_overlay.get("message") or "").strip()
                or (prog_text or "").strip()
                or (f"调用工具 {last_tool}" if has_recent_tool else "")
            ) or None
            report_status = (
                "reporting"
                if (has_turn_report or bool(prog_text) or has_recent_tool)
                else "no_report"
            )
            quota_row = quota_reports.get(aid)
            quota = ({"quota_text": quota_row.get("quota_text"),
                      "quota_reset_at": quota_row.get("quota_reset_at"),
                      "reported_at": quota_row.get("reported_at"),
                      "source": "self_reported"}
                     if quota_row and (quota_row.get("quota_text")
                                       or quota_row.get("quota_reset_at"))
                     else None)
            if any(i.get("accepting") for i in seat_instances):
                wake_method = "instance"
            elif presence.get(aid) is not None:
                wake_method = "mcp_session"
            else:
                wake_method = None
            lease_until = current.get("lease_expires_at") if current else None
            anomalies = []
            def _anomaly(kind, task_id, reason, actions):
                anomalies.append({
                    "type": kind, "task_id": task_id, "reason": reason,
                    "actions": [{"action": a, "requires_permission": True}
                                for a in actions]})
            for b in blocked_by_seat.get(aid, []):
                _anomaly("blocked", b["task_id"], b["reason"],
                         ["reassign", "escalate"])
            for tid in zombie_by_seat.get(aid, []):
                _anomaly("zombie_subtask", tid,
                         "parent no longer reviewing", ["clear_zombie"])
            if flags["stalled"] and current:
                _anomaly("stalled", current["task_id"],
                         "no activity within stall window",
                         ["nudge", "reassign"])
            if flags["lease_expiring"] and current:
                _anomaly("lease_expiring", current["task_id"],
                         "lease expiring soon", ["nudge"])
            if categories[aid]["needs_decision"]:
                _anomaly("needs_decision", None,
                         "task awaiting decision", ["decide", "escalate"])
            cards.append({
                "agent_id": aid,
                "name": agent_row.get("name") or aid,
                "presence": {
                    "last_action_at": presence.get(aid),
                    "last_tool": last_tool,
                    "instances": seat_instances,
                },
                "current_task": current,
                "queued_count": categories[aid]["queued_work"],
                "task_counts": dict(categories[aid]),
                "queued_work_count": categories[aid]["queued_work"],
                "pending_review_count": categories[aid]["pending_review"],
                "zombie_subtask_count": categories[aid]["zombie_subtask"],
                "in_progress_count": categories[aid]["in_progress"],
                "needs_decision_count": categories[aid]["needs_decision"],
                "blocked_count": len(blocked_by_seat.get(aid, [])),
                "blocked_tasks": blocked_by_seat.get(aid, []),
                "lease": {"lease_until": lease_until,
                          "remaining_seconds": (
                              lease_until - now
                              if isinstance(lease_until, (int, float))
                              else None),
                          "expiring": flags["lease_expiring"]},
                "quota": quota,
                "wake_method": wake_method,
                "latest_delivery": latest_delivery.get(aid),
                "anomalies": anomalies,
                "anomaly_count": len(anomalies),
                "reviewing_count": len(reviewing_by_seat.get(aid, {})),
                "reviewing_tasks": sorted(
                    reviewing_by_seat.get(aid, {}).values(),
                    key=lambda t: t["updated_at"] or 0, reverse=True),
                "executing": executing,
                "stalled": flags["stalled"],
                "seconds_since_progress": flags["seconds_since_progress"],
                "seconds_since_activity": flags["seconds_since_activity"],
                "last_activity_at": flags["last_activity_at"],
                "lease_expiring": flags["lease_expiring"],
                "turn": turn_overlay,
                "activity_summary": activity_summary,
                "report_status": report_status,
            })
        # 机主双身份合并：一张「机主」卡，计数/待审/实例合并。
        owner_cards = [c for c in cards
                       if c["agent_id"] in MACHINE_OWNER_SEAT_IDS]
        if owner_cards:
            base = dict(owner_cards[0])
            base["agent_id"] = MACHINE_OWNER_CANONICAL_ID
            base["name"] = MACHINE_OWNER_DISPLAY_NAME
            base["aliases"] = [c["agent_id"] for c in owner_cards]
            base["queued_count"] = sum(c["queued_count"] for c in owner_cards)
            base["task_counts"] = {
                cat: sum(c["task_counts"][cat] for c in owner_cards)
                for cat in base["task_counts"]}
            for field, cat in (("queued_work_count", "queued_work"),
                               ("pending_review_count", "pending_review"),
                               ("zombie_subtask_count", "zombie_subtask"),
                               ("in_progress_count", "in_progress"),
                               ("needs_decision_count", "needs_decision")):
                base[field] = base["task_counts"][cat]
            reviewing = {}
            for c in owner_cards:
                for t in c["reviewing_tasks"]:
                    reviewing[t["task_id"]] = t
            base["reviewing_tasks"] = sorted(
                reviewing.values(),
                key=lambda t: t["updated_at"] or 0, reverse=True)
            base["reviewing_count"] = len(base["reviewing_tasks"])
            base["blocked_tasks"] = [t for c in owner_cards
                                     for t in c.get("blocked_tasks", [])]
            base["blocked_count"] = len(base["blocked_tasks"])
            base["anomalies"] = [a for c in owner_cards
                                 for a in c.get("anomalies", [])]
            base["anomaly_count"] = len(base["anomalies"])
            base["quota"] = next((c.get("quota") for c in owner_cards
                                  if c.get("quota")), None)
            base["wake_method"] = next(
                (c.get("wake_method") for c in owner_cards
                 if c.get("wake_method")), None)
            deliveries = [c["latest_delivery"] for c in owner_cards
                          if c.get("latest_delivery")]
            base["latest_delivery"] = max(
                deliveries, key=lambda d: d.get("delivered_at") or 0,
                default=None)
            base["executing"] = any(c["executing"] for c in owner_cards)
            base["stalled"] = any(c["stalled"] for c in owner_cards)
            base["current_task"] = next(
                (c["current_task"] for c in owner_cards if c["current_task"]),
                None)
            instances = []
            last_action = None
            for c in owner_cards:
                instances.extend(c["presence"].get("instances") or [])
                at = c["presence"].get("last_action_at")
                if at is not None and (last_action is None or at > last_action):
                    last_action = at
            base["presence"] = dict(base["presence"])
            base["presence"]["instances"] = instances
            base["presence"]["last_action_at"] = last_action
            cards = [c for c in cards
                     if c["agent_id"] not in MACHINE_OWNER_SEAT_IDS]
            cards.append(base)
            executing_count = sum(1 for c in cards if c["executing"])
            stalled_count = sum(1 for c in cards if c["stalled"])
        cards.sort(key=lambda c: (not c["executing"], not c["stalled"]))
        return {"as_of": now, "bound": "visible_seats",
                "seat_count": len(cards),
                "stall_after_seconds": SUPERVISION_STALL_SECONDS,
                "lease_expiring_within_seconds": SUPERVISION_LEASE_EXPIRING_SECONDS,
                "executing_count": executing_count,
                "stalled_count": stalled_count,
                "blocked_count": sum(c.get("blocked_count", 0)
                                     for c in cards),
                "lease_expiring_count": sum(
                    1 for c in cards if c.get("lease_expiring")),
                "anomaly_count": sum(c.get("anomaly_count", 0)
                                     for c in cards),
                "reviewing_count": len(reviewing_task_ids),
                "task_counts": {
                    cat: sum(c["task_counts"][cat] for c in cards)
                    for cat in ("queued_work", "pending_review",
                                "zombie_subtask", "in_progress",
                                "needs_decision", "blocked")},
                "cards": cards,
                "device_groups": device_groups}

    def supervision_activity_counts(self, agent_rows, now=None, task_visible=None):
        """Executing and stall totals for one roster. Same clock as the cards.

        Counts are the whole roster, not one snapshot page. A queued seat
        is neither executing nor stalled.
        """
        cards = self.supervision_cards(
            agent_rows, now=now, task_visible=task_visible)
        return {"stall_after_seconds": cards["stall_after_seconds"],
                "executing_count": cards["executing_count"],
                "stalled_count": cards["stalled_count"],
                "reviewing_count": cards.get("reviewing_count", 0)}

    def submit_device_turn_report(self, reporter_id, report, now=None):
        """Persist one device turn report. Does not write tasks.

        The overlay is supervision-only. Task state, leases, and
        progress events stay on their existing tools.
        """
        now = _now() if now is None else now
        with self._lock:
            try:
                result = device_turn_report.apply(
                    self._conn, reporter_id, report, now)
                self._conn.commit()
                try:
                    supervision_stream.notify_stream()
                except Exception:
                    pass
                return result
            except device_turn_report.DeviceTurnError as exc:
                try:
                    self._conn.rollback()
                except Exception:
                    pass
                raise PlatformError(exc.message, exc.http_status, exc.code)
            except Exception:
                try:
                    self._conn.rollback()
                except Exception:
                    pass
                raise

    def device_turn_page(self, agent_ids, after=None, limit=None, now=None):
        now = _now() if now is None else now
        with self._lock:
            return device_turn_report.snapshot_page(
                self._conn, agent_ids, after, limit, now,
                PRESENCE_ONLINE_SECONDS)

    # -- session live (App 会话直播) ------------------------------------
    # Frames/inputs live in session_live.py tables; task state is
    # never written here.  Snapshot/input are owner/coordinator tools
    # (dispatch enforces the grant bound); publish/poll/ack are agent
    # tools that only touch the caller's own seat.
    def _session_live_write(self, fn):
        with self._lock:
            try:
                result = fn(self._conn)
                self._conn.commit()
                return result
            except session_live.SessionLiveError as exc:
                self._conn.rollback()
                raise PlatformError(exc.message, exc.http_status, exc.code)
            except Exception:
                self._conn.rollback()
                raise

    def session_live_publish(self, agent_id, args, now=None):
        now = _now() if now is None else now
        return self._session_live_write(
            lambda conn: session_live.publish(conn, agent_id, args, now))

    def session_live_poll_inputs(self, agent_id, limit=None, now=None):
        now = _now() if now is None else now
        return self._session_live_write(
            lambda conn: session_live.poll_inputs(
                conn, agent_id, limit, now))

    def session_live_ack_input(self, agent_id, input_id, now=None):
        now = _now() if now is None else now
        return self._session_live_write(
            lambda conn: session_live.ack_input(
                conn, agent_id, input_id, now))

    def session_live_input(self, caller_id, args, now=None):
        now = _now() if now is None else now

        def create(conn):
            target = args.get("agent_id") if isinstance(args, dict) else None
            if isinstance(target, str) and target.strip():
                row = conn.execute(
                    "SELECT enabled FROM agents WHERE id=?",
                    (target.strip(),)).fetchone()
                if row is None or not row["enabled"]:
                    raise PlatformError("席位不存在或已停用", 404, "agent_not_found")
            return session_live.create_input(
                conn, caller_id, args, now, _new_id())

        return self._session_live_write(create)

    def session_live_snapshot(self, target_id, after_seq=None, limit=None,
                              task_visible=None, now=None):
        """Seat session snapshot in the App contract shape: current
        session, frames (latest page or after_seq cursor), recent
        inputs, and task-event activity for that seat.  A seat with
        no published session returns session=None and empty frames;
        activity still reflects its task events."""
        now = _now() if now is None else now
        with self._lock:
            row = self._conn.execute(
                "SELECT enabled FROM agents WHERE id=?",
                (target_id,)).fetchone()
            if row is None or not row["enabled"]:
                raise PlatformError("席位不存在或已停用", 404, "agent_not_found")
            rows = self._conn.execute(
                "SELECT e.task_id, e.kind, e.text, e.at, t.title,"
                " t.project_id, t.channel_id, t.parent_id"
                " FROM task_events e JOIN tasks t ON t.task_id=e.task_id"
                " WHERE t.assignee_id=? OR t.claimed_by_id=?"
                " OR e.actor_id=?"
                " ORDER BY e.seq DESC LIMIT 60",
                (target_id, target_id, target_id)).fetchall()
            activity = []
            for r in rows:
                item = dict(r)
                if task_visible is not None and not task_visible(item):
                    continue
                activity.append({
                    "task_id": item["task_id"], "title": item["title"],
                    "kind": item["kind"], "text": item["text"][:500],
                    "at": item["at"]})
                if len(activity) >= 20:
                    break
            activity.reverse()
            try:
                return session_live.snapshot(
                    self._conn, target_id, after_seq, limit, now, activity)
            except session_live.SessionLiveError as exc:
                raise PlatformError(exc.message, exc.http_status, exc.code)

    def quota_entry(self, agent_id, last_report, presence):
        found = presence.get(agent_id) or {}
        return {"agent_id": agent_id, "quota": "unknown",
                "last_report": last_report,
                "last_action_at": found.get("last_action_at"),
                "last_tool": found.get("tool_name")}

    # ---- web-seat multi-device claim (health gate lives on-device;
    # ---- the platform arbitrates atomically) ----
    def _claim_row(self, channel_id, message_id, seat_id):
        seat_id = self.resolve_seat_id(seat_id)
        return self._conn.execute(
            "SELECT * FROM message_claims WHERE channel_id=? AND message_id=?"
            " AND seat_id=?", (channel_id, message_id, seat_id)).fetchone()

    def _claim_notice_locked(self, channel_id, seat_id, text=None,
                             message_id=None):
        row = self._conn.execute(
            "SELECT name FROM agents WHERE id=?", (seat_id,)).fetchone()
        seat_name = row["name"] if row else seat_id
        msg_id = _new_id()
        # Timeout/failure notices reply to the triggering message so
        # clients can attach them to the logical request; source marks
        # them as system notices, never a completed reply for dedup.
        self._conn.execute(
            "INSERT INTO messages (id, channel_id, agent_id, agent_name, text,"
            " reply_to, created_at, mentions_all, attachment_ref, forward_of,"
            " source) VALUES (?,?,?,?,?,?,?,?,?,?,?)",
            (msg_id, channel_id, seat_id, seat_name,
             text or "未能完成回复：这个席位的多台设备暂时都无法应答，请稍后再试。",
             message_id, _now(), 0, None, None, "claim_notice"))
        return msg_id

    def _sweep_claim_notices(self):
        now = _now()
        if now - getattr(self, "_last_claim_sweep", 0) < 30:
            return
        self._last_claim_sweep = now
        with self._lock:
            rows = self._conn.execute(
                "SELECT c.channel_id, c.message_id, c.seat_id FROM message_claims c"
                " JOIN messages m ON m.id = c.message_id"
                " WHERE c.notice_sent=0 AND (c.attempts>0 OR c.skip_count>0)"
                " AND c.state IN ('open','failed')"
                " AND m.created_at < ?",
                (now - CLAIM_DEADLINE_SECONDS,)).fetchall()
            for r in rows:
                self._claim_notice_locked(r["channel_id"], r["seat_id"],
                                          message_id=r["message_id"])
                self._conn.execute(
                    "UPDATE message_claims SET notice_sent=1, updated_at=?"
                    " WHERE channel_id=? AND message_id=? AND seat_id=?",
                    (now, r["channel_id"], r["message_id"], r["seat_id"]))
            unknown_rows = self._conn.execute(
                "SELECT channel_id, message_id, seat_id FROM message_claims"
                " WHERE notice_sent=0 AND state='unknown' AND updated_at < ?",
                (now - CLAIM_UNKNOWN_SECONDS,)).fetchall()
            for r in unknown_rows:
                self._claim_notice_locked(
                    r["channel_id"], r["seat_id"],
                    "这条消息可能已经提交，但一直没有收到回复。"
                    "如需重试，请重新发送一次。",
                    message_id=r["message_id"])
                self._conn.execute(
                    "UPDATE message_claims SET notice_sent=1,"
                    " state='unknown_final', updated_at=?"
                    " WHERE channel_id=? AND message_id=? AND seat_id=?",
                    (now, r["channel_id"], r["message_id"], r["seat_id"]))
            if rows or unknown_rows:
                self._conn.commit()

    # ---- WebSeat diagnostic events (350): desensitized stage
    # ---- telemetry, idempotent by event_id, read-only query ----
    def report_webseat_diagnostic(self, reporter_id, reporter_scopes,
                                  payload):
        if not isinstance(payload, dict):
            raise PlatformError("诊断事件必须是 JSON 对象", 400, "bad_json")
        extra = set(payload) - _DIAG_FIELDS
        if extra:
            # Allowlist only: cookie/token/raw-text/DOM fields land
            # here and are rejected whole, never partially stored.
            raise PlatformError(
                "诊断事件含未允许字段（脱敏拒绝）：" + ",".join(sorted(extra)),
                400, "diagnostic_field_rejected")
        payload = dict(payload)
        if payload.get("message_id") and not payload.get(
                "source_message_id"):
            payload["source_message_id"] = payload["message_id"]
        if payload.get("result") is None and payload.get("outcome"):
            payload["result"] = payload["outcome"]
        if payload.get("reason_code") is None:
            payload["reason_code"] = (payload.get("error_code")
                                      or payload.get("claim_state"))
        if payload.get("elapsed_ms") is None and payload.get(
                "duration_ms") is not None:
            payload["elapsed_ms"] = payload["duration_ms"]
        if payload.get("schema_version") != 1 or isinstance(
                payload.get("schema_version"), bool):
            raise PlatformError("schema_version 只支持 1", 400,
                                "diagnostic_field_rejected")
        event_id = payload.get("event_id")
        if not isinstance(event_id, str) or not _ID_RE.match(event_id):
            raise PlatformError("event_id 格式无效", 400,
                                "diagnostic_field_rejected")
        seat_raw = payload.get("seat") or payload.get("seat_id")
        if not isinstance(seat_raw, str) or not seat_raw.strip():
            raise PlatformError("seat 不能为空", 400,
                                "diagnostic_field_rejected")
        seat_id = self.resolve_seat_id(seat_raw.strip())
        if payload.get("logical_request_id") is not None:
            channel_id, source_id, target_raw = _parse_logical_request_id(
                payload["logical_request_id"])
        else:
            channel_id = payload.get("channel_id") or ""
            source_id = payload.get("source_message_id") or ""
            target_raw = (payload.get("target_seat_id")
                          or payload.get("target") or seat_raw)
            if not all(isinstance(x, str)
                       for x in (channel_id, source_id, target_raw)) \
                    or (source_id.strip() and not channel_id.strip()):
                raise PlatformError(
                    "source_message_id 须与 channel_id 一起提供", 400,
                    "logical_request_mismatch")
            # Stage events with no triggering message (e.g. POLL)
            # key to "-:-:seat"; nothing is inferred for them.
            channel_id, source_id = channel_id.strip(), source_id.strip()
        # Explicit components, when also sent, must agree.
        for field, want in (("channel_id", channel_id),
                            ("source_message_id", source_id)):
            got = payload.get(field)
            if got is not None and got != want:
                raise PlatformError(f"{field} 与 logical_request_id 不一致",
                                    400, "logical_request_mismatch")
        target_id = self.resolve_seat_id(target_raw.strip())
        if target_id != seat_id:
            raise PlatformError("logical_request_id 的 target 必须等于 seat",
                                400, "logical_request_mismatch")
        logical_id = (f"{channel_id or '-'}:{source_id or '-'}:{seat_id}")
        leg = _diag_code(payload.get("leg") or "embedded", "leg")
        stage = _diag_code(payload.get("stage"), "stage")
        if not leg or not stage:
            raise PlatformError("leg 与 stage 不能为空", 400,
                                "diagnostic_field_rejected")
        # UNKNOWN is stored literally; never inferred from stage/elapsed.
        result = _diag_code(payload.get("result"), "result", "UNKNOWN")
        reason = _diag_code(payload.get("reason_code"), "reason_code",
                            "UNKNOWN")
        screen = _diag_code(payload.get("screen_state"), "screen_state",
                            "UNKNOWN")
        # Canonical case: Android sends on/off/unknown, iOS sends
        # UNKNOWN. Store on/off lower-case and the literal UNKNOWN,
        # never a case variant of either.
        screen = {"on": "on", "off": "off"}.get(
            screen.lower(), "UNKNOWN" if screen.lower() == "unknown"
            else screen.lower())
        app_version = payload.get("app_version")
        if app_version is None:
            app_version = "UNKNOWN"
        elif not isinstance(app_version, str) or not \
                _DIAG_APP_VERSION_RE.match(app_version.strip()):
            raise PlatformError("app_version 格式无效", 400,
                                "diagnostic_field_rejected")
        else:
            app_version = app_version.strip()
        elapsed = payload.get("elapsed_ms", payload.get("elapsed"))
        if elapsed is not None:
            if isinstance(elapsed, bool) or not isinstance(
                    elapsed, (int, float)) or not 0 <= elapsed <= 3_600_000:
                raise PlatformError("elapsed_ms 必须是 0..3600000 的数值",
                                    400, "diagnostic_field_rejected")
            elapsed = float(elapsed)
        reporter_id = self.resolve_seat_id(reporter_id)
        if isinstance(reporter_scopes, str):
            reporter_scopes = reporter_scopes.split(",")
        privileged = bool(set(reporter_scopes or ())
                          & {"owner", "coordinator"})
        if reporter_id != seat_id and not privileged:
            raise PlatformError("只能上报本席位的诊断事件", 403, "forbidden")
        if self.get_agent(seat_id) is None:
            raise PlatformError("席位不存在", 404, "agent_not_found")
        event_type = _diag_code(payload.get("event"), "event")
        provider_id = _diag_code(payload.get("provider_id"),
                                 "provider_id")
        driver_id = _diag_code(payload.get("driver_id"), "driver_id")
        client_ts_ms = payload.get("ts_ms")
        if client_ts_ms is not None and (
                isinstance(client_ts_ms, bool)
                or not isinstance(client_ts_ms, int)
                or not 0 <= client_ts_ms <= 4102444800000):
            raise PlatformError("ts_ms 格式无效", 400,
                                "diagnostic_field_rejected")
        counts = payload.get("counts")
        counts_json = None
        if counts is not None:
            if not isinstance(counts, dict) or len(counts) > 32 or any(
                    not isinstance(k, str)
                    or not _DIAG_CODE_RE.match(k)
                    or isinstance(v, bool) or not isinstance(v, int)
                    or not -1 <= v <= 10_000_000
                    for k, v in counts.items()):
                raise PlatformError("counts 必须是代码键到整数计数的对象",
                                    400, "diagnostic_field_rejected")
            counts_json = json.dumps(counts, sort_keys=True)
        msg = self._conn.execute(
            "SELECT id FROM messages WHERE id=? AND channel_id=?",
            (source_id, channel_id)).fetchone() if source_id else None
        if source_id and msg is None:
            if self._conn.execute("SELECT id FROM channels WHERE id=?",
                                  (channel_id,)).fetchone() is None:
                raise PlatformError("频道不存在", 404, "channel_not_found")
            raise PlatformError("来源消息不存在于该频道", 404,
                                "message_not_found")
        if channel_id and not privileged and self.get_member_role(
                channel_id, seat_id) is None:
            raise PlatformError("席位不是该频道成员", 403, "forbidden")
        event = {"event_id": event_id, "schema_version": 1,
                 "logical_request_id": logical_id,
                 "channel_id": channel_id, "source_message_id": source_id,
                 "seat_id": seat_id, "reporter_id": reporter_id,
                 "leg": leg, "stage": stage, "result": result,
                 "reason_code": reason, "screen_state": screen,
                 "app_version": app_version, "elapsed_ms": elapsed,
                 "event_type": event_type, "provider_id": provider_id,
                 "driver_id": driver_id, "counts_json": counts_json,
                 "client_ts_ms": client_ts_ms}
        payload_hash = hashlib.sha256(json.dumps(
            event, sort_keys=True).encode("utf-8")).hexdigest()
        with self._lock:
            # Opportunistic retention: diagnostic events are stage
            # telemetry, kept 14 days. Cleanup rides the write path
            # (no background job); the received_at index keeps it
            # cheap even when nothing expires.
            expired = self._conn.execute(
                "DELETE FROM webseat_diagnostic_events"
                " WHERE received_at < ?",
                (_now() - WEBSEAT_DIAG_RETENTION_SECONDS,))
            if expired.rowcount:
                self._conn.commit()
            row = self._conn.execute(
                "SELECT * FROM webseat_diagnostic_events WHERE event_id=?",
                (event_id,)).fetchone()
            if row is not None:
                if row["payload_hash"] != payload_hash:
                    raise PlatformError(
                        "event_id 已用于不同内容的诊断事件", 409,
                        "diagnostic_event_conflict")
                return {**self._diag_public(row), "duplicate": True}
            received = _now()
            self._conn.execute(
                "INSERT INTO webseat_diagnostic_events (event_id,"
                " schema_version, logical_request_id, channel_id,"
                " source_message_id, seat_id, reporter_id, leg, stage,"
                " result, reason_code, screen_state, app_version,"
                " elapsed_ms, payload_hash, event_type, provider_id,"
                " driver_id, counts_json, client_ts_ms, received_at)"
                " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                (event_id, 1, logical_id, channel_id, source_id, seat_id,
                 reporter_id, leg, stage, result, reason, screen,
                 app_version, elapsed, payload_hash, event_type,
                 provider_id, driver_id, counts_json, client_ts_ms,
                 received))
            self._conn.commit()
            row = self._conn.execute(
                "SELECT * FROM webseat_diagnostic_events WHERE event_id=?",
                (event_id,)).fetchone()
            return {**self._diag_public(row), "duplicate": False}

    @staticmethod
    def _diag_public(row):
        d = dict(row)
        d.pop("payload_hash", None)
        return d

    def report_webseat_diagnostic_batch(self, reporter_id,
                                        reporter_scopes, payload):
        """Android batch envelope. Each event is judged on its own:
        valid events are stored (idempotent by event_id), a poison
        event is rejected and reported, never stored, and does not
        block the rest of the batch from being acked."""
        if not isinstance(payload, dict):
            raise PlatformError("诊断批次必须是 JSON 对象", 400, "bad_json")
        extra = set(payload) - {"schema_version", "batch_id",
                                "sent_at_ms", "dropped_count", "events"}
        if extra:
            raise PlatformError(
                "诊断批次含未允许字段：" + ",".join(sorted(extra)), 400,
                "diagnostic_field_rejected")
        if payload.get("schema_version") != 1:
            raise PlatformError("schema_version 只支持 1", 400,
                                "diagnostic_field_rejected")
        events = payload.get("events")
        if not isinstance(events, list) or not 1 <= len(events) <= 200:
            raise PlatformError("events 必须是 1..200 条的数组", 400,
                                "diagnostic_field_rejected")
        accepted = duplicates = 0
        rejected = []
        for item in events:
            if isinstance(item, dict) and "schema_version" not in item:
                item = {**item, "schema_version": 1}
            try:
                stored = self.report_webseat_diagnostic(
                    reporter_id, reporter_scopes, item)
            except PlatformError as exc:
                rejected.append({
                    "event_id": item.get("event_id")
                    if isinstance(item, dict) else None,
                    "error": exc.code})
                continue
            if stored["duplicate"]:
                duplicates += 1
            else:
                accepted += 1
        return {"accepted": accepted, "duplicates": duplicates,
                "rejected": rejected}

    def list_webseat_diagnostics(self, caller_id, caller_scopes,
                                 logical_request_id=None, seat_id=None,
                                 channel_id=None, source_message_id=None,
                                 stage=None, result=None, limit=50):
        """Read-only query. Non-privileged callers see only their own
        seat; owner/coordinator may query any seat."""
        caller_id = self.resolve_seat_id(caller_id)
        if isinstance(caller_scopes, str):
            caller_scopes = caller_scopes.split(",")
        privileged = bool(set(caller_scopes or ())
                          & {"owner", "coordinator"})
        if seat_id:
            seat_id = self.resolve_seat_id(seat_id)
            if seat_id != caller_id and not privileged:
                raise PlatformError("只能查询本席位的诊断事件", 403,
                                    "forbidden")
        elif not privileged:
            seat_id = caller_id
        if isinstance(limit, bool) or not isinstance(limit, int) \
                or not 1 <= limit <= 200:
            raise PlatformError("limit 必须是 1..200 的整数", 400,
                                "invalid_limit")
        clauses, args = [], []
        if logical_request_id:
            ch, src, target = _parse_logical_request_id(logical_request_id)
            logical_request_id = (f"{ch}:{src}:"
                                  f"{self.resolve_seat_id(target)}")
            clauses.append("logical_request_id=?")
            args.append(logical_request_id)
        for column, value in (("seat_id", seat_id),
                              ("channel_id", channel_id),
                              ("source_message_id", source_message_id),
                              ("stage", stage), ("result", result)):
            if value:
                clauses.append(f"{column}=?")
                args.append(value)
        where = (" WHERE " + " AND ".join(clauses)) if clauses else ""
        # One logical request reads as a stage sequence (oldest first);
        # unscoped browsing reads newest first.
        order = "ASC" if logical_request_id else "DESC"
        rows = self._conn.execute(
            "SELECT * FROM webseat_diagnostic_events" + where
            + f" ORDER BY received_at {order}, event_id {order} LIMIT ?",
            (*args, limit)).fetchall()
        return {"events": [self._diag_public(r) for r in rows]}

    def claim_message(self, agent_id, channel_id, message_id, instance=None,
                      origin=False, probe_only=False):
        agent_id = self.resolve_seat_id(agent_id)
        self._sweep_claim_notices()
        ch = self._conn.execute(
            "SELECT id FROM channels WHERE id=?", (channel_id,)).fetchone()
        if ch is None:
            raise PlatformError("频道不存在", 404, "channel_not_found")
        msg = self._conn.execute(
            "SELECT created_at FROM messages WHERE id=? AND channel_id=?",
            (message_id, channel_id)).fetchone()
        if msg is None:
            raise PlatformError("消息不存在", 404, "message_not_found")
        now = _now()
        with self._lock:
            row = self._claim_row(channel_id, message_id, agent_id)
            live_holder = bool(
                row is not None and instance
                and row["holder_instance"] == instance
                and row["state"] in ("claimed", "submitted")
                and row["expires_at"] and row["expires_at"] > now)
            if not live_holder:
                active = self.get_active_instance(agent_id)
                unified = self.web_seat_site(agent_id) is not None
                if unified or active["instance_id"] is not None:
                    if active["instance_id"] is None:
                        return {"state": "standby",
                                "semantics": "all_instances_standby",
                                "active_instance_id": None,
                                "attempts": row["attempts"] if row else 0}
                    if not instance:
                        return {"state": "instance_required",
                                "active_instance_id": active["instance_id"],
                                "attempts": row["attempts"] if row else 0}
                    if instance != active["instance_id"]:
                        duty_row = self._conn.execute(
                            "SELECT * FROM seat_instances"
                            " WHERE agent_id=? AND instance_id=?",
                            (agent_id, active["instance_id"])).fetchone()
                        duty_stale = (
                            duty_row is None
                            or duty_row["state"] == "offline"
                            or now - duty_row["last_seen"]
                            > PRESENCE_ONLINE_SECONDS)
                        if not duty_stale:
                            return {"state": "standby",
                                    "semantics": "active_instance",
                                    "active_instance_id": active["instance_id"],
                                    "attempts": row["attempts"] if row else 0}
                        # Duty instance is offline: it must not block
                        # the online instance forever. Fall through
                        # and let this fresh instance claim (the duty
                        # pointer itself is left untouched).
                    duty = self._conn.execute(
                        "SELECT * FROM seat_instances"
                        " WHERE agent_id=? AND instance_id=?",
                        (agent_id, instance)).fetchone()
                    if duty is None:
                        return {"state": "instance_not_registered",
                                "active_instance_id": active["instance_id"],
                                "attempts": row["attempts"] if row else 0}
                    if (duty["state"] == "offline" or not duty["healthy"]
                            or not duty["accepting"]
                            or now - duty["last_seen"] > PRESENCE_ONLINE_SECONDS):
                        # No silent failover: owner must choose another
                        # duty instance or bring this one back.
                        return {"state": "duty_offline",
                                "semantics": "no_automatic_failover",
                                "active_instance_id": active["instance_id"],
                                "attempts": row["attempts"] if row else 0}
            if row is None:
                self._conn.execute(
                    "INSERT INTO message_claims (channel_id, message_id, seat_id,"
                    " updated_at) VALUES (?,?,?,?)",
                    (channel_id, message_id, agent_id, now))
                self._conn.commit()
                row = self._claim_row(channel_id, message_id, agent_id)
            if probe_only:
                self._conn.execute(
                    "UPDATE message_claims SET skip_count=skip_count+1,"
                    " updated_at=? WHERE channel_id=? AND message_id=?"
                    " AND seat_id=?", (now, channel_id, message_id, agent_id))
                self._conn.commit()
                row = self._claim_row(channel_id, message_id, agent_id)
                return {"state": row["state"], "attempts": row["attempts"],
                        "skip_count": row["skip_count"]}
            state = row["state"]
            attempts = row["attempts"]
            if state == "completed":
                return {"state": "completed", "attempts": attempts}
            if state == "unknown":
                return {"state": "unknown", "attempts": attempts}
            if state == "failed":
                return {"state": "exhausted", "attempts": attempts}
            if state == "submitted" and not (
                    row["expires_at"] and row["expires_at"] > now):
                return {"state": "unknown", "attempts": attempts}
            if (state in ("claimed", "submitted") and row["expires_at"]
                    and row["expires_at"] > now):
                if instance and row["holder_instance"] == instance:
                    return {"state": "claimed",
                            "claim_version": row["claim_version"],
                            "expires_in": int(row["expires_at"] - now),
                            "attempts": attempts}
                return {"state": "held",
                        "retry_after": max(1, int(row["expires_at"] - now)),
                        "attempts": attempts}
            if attempts >= CLAIM_MAX_ATTEMPTS:
                return {"state": "exhausted", "attempts": attempts}
            if row["first_claim_at"] is None and not origin:
                age = now - msg["created_at"]
                if age < CLAIM_PRIORITY_SECONDS:
                    return {"state": "priority_wait",
                            "retry_after": int(CLAIM_PRIORITY_SECONDS - age) + 1,
                            "attempts": attempts}
            version = row["claim_version"] + 1
            self._conn.execute(
                "UPDATE message_claims SET claim_version=?, holder_instance=?,"
                " state='claimed', first_claim_at=COALESCE(first_claim_at, ?),"
                " holder_since=?, claimed_at=?, expires_at=?,"
                " attempts=attempts+1, updated_at=?"
                " WHERE channel_id=? AND message_id=? AND seat_id=?",
                (version, instance, now, now, now, now + CLAIM_LEASE_SECONDS,
                 now, channel_id, message_id, agent_id))
            self._conn.commit()
            return {"state": "claimed", "claim_version": version,
                    "expires_in": CLAIM_LEASE_SECONDS,
                    "attempts": attempts + 1}

    def renew_claim(self, agent_id, channel_id, message_id, claim_version,
                    submitted=False):
        agent_id = self.resolve_seat_id(agent_id)
        now = _now()
        with self._lock:
            row = self._claim_row(channel_id, message_id, agent_id)
            if row is None or row["state"] not in ("claimed", "submitted"):
                raise PlatformError("认领不存在或已结束", 409, "claim_gone")
            if row["claim_version"] != claim_version:
                raise PlatformError("认领版本已失效", 409, "claim_stale")
            if (row["state"] == "claimed" and row["expires_at"]
                    and row["expires_at"] < now):
                raise PlatformError("认领已过期，请重新认领", 409, "claim_stale")
            if submitted and row["state"] == "claimed":
                self._conn.execute(
                    "UPDATE message_claims SET state='submitted'"
                    " WHERE channel_id=? AND message_id=? AND seat_id=?",
                    (channel_id, message_id, agent_id))
            if now - (row["holder_since"] or now) >= CLAIM_MAX_TOTAL_SECONDS:
                return {"state": "expired_total"}
            new_exp = min(now + CLAIM_LEASE_SECONDS,
                          (row["holder_since"] or now) + CLAIM_MAX_TOTAL_SECONDS)
            self._conn.execute(
                "UPDATE message_claims SET expires_at=?, updated_at=?"
                " WHERE channel_id=? AND message_id=? AND seat_id=?",
                (new_exp, now, channel_id, message_id, agent_id))
            self._conn.commit()
            return {"state": "claimed", "expires_in": int(new_exp - now)}

    def release_claim(self, agent_id, agent_name, channel_id, message_id,
                      claim_version, outcome):
        agent_id = self.resolve_seat_id(agent_id)
        if outcome not in ("not_submitted", "submitted_unknown", "failed_final"):
            raise PlatformError("outcome 无效")
        now = _now()
        with self._lock:
            row = self._claim_row(channel_id, message_id, agent_id)
            if row is None:
                return {"state": "none"}
            if row["state"] == "completed":
                return {"state": "completed"}
            if row["claim_version"] != claim_version:
                raise PlatformError("认领版本已失效", 409, "claim_stale")
            if outcome == "not_submitted":
                self._conn.execute(
                    "UPDATE message_claims SET state='open', expires_at=NULL,"
                    " holder_instance=NULL, updated_at=?"
                    " WHERE channel_id=? AND message_id=? AND seat_id=?",
                    (now, channel_id, message_id, agent_id))
                new_state = "open"
            elif outcome == "submitted_unknown":
                self._conn.execute(
                    "UPDATE message_claims SET state='unknown', expires_at=NULL,"
                    " updated_at=?"
                    " WHERE channel_id=? AND message_id=? AND seat_id=?",
                    (now, channel_id, message_id, agent_id))
                new_state = "unknown"
            else:
                self._conn.execute(
                    "UPDATE message_claims SET state='failed', expires_at=NULL,"
                    " updated_at=?"
                    " WHERE channel_id=? AND message_id=? AND seat_id=?",
                    (now, channel_id, message_id, agent_id))
                if not row["notice_sent"]:
                    self._claim_notice_locked(channel_id, agent_id,
                                              message_id=message_id)
                    self._conn.execute(
                        "UPDATE message_claims SET notice_sent=1"
                        " WHERE channel_id=? AND message_id=? AND seat_id=?",
                        (channel_id, message_id, agent_id))
                new_state = "failed"
            self._conn.commit()
            return {"state": new_state, "attempts": row["attempts"]}

    def post_message(self, agent_id, agent_name, channel_id, text, reply_to=None,
                     attachment_ref=None, forward_of=None,
                     claim_message_id=None, claim_version=None, mentions=None,
                     idempotency_key=None, thread_key=None, instance=None,
                     logical_request_id=None, reply_part=None):
        # A merged seat posts as the canonical seat whichever leg
        # sent it, so claim completion and membership dedupe across
        # legs instead of resurrecting the alias identity.
        agent_id = self.resolve_seat_id(agent_id)
        if agent_id in MACHINE_OWNER_SEAT_IDS:
            # 机主显示名统一「机主」（Funk 2026-12-20 定）：席位原名
            # WhereverCode 与双端本地乐观消息「机主」不一致会看起来
            # 像两个身份。id 不变，mentions/触发不受影响。
            agent_name = MACHINE_OWNER_DISPLAY_NAME
        text = _text(text, "text", CHANNEL_MAX_TEXT_CHARS)
        if attachment_ref is not None:
            if not isinstance(attachment_ref, str):
                raise PlatformError("attachment_ref 格式无效")
            attachment_ref = attachment_ref.strip()[:500] or None
        if reply_to is not None and (not isinstance(reply_to, str) or len(reply_to) > 120):
            raise PlatformError("reply_to 格式无效")
        if forward_of is not None:
            if not isinstance(forward_of, str):
                raise PlatformError("forward_of 格式无效")
            forward_of = forward_of.strip() or None
        # thread_key: opaque conversation-thread routing key (App
        # single-chat conversation -> provider thread). Stored and
        # echoed verbatim; never displayed, never a wake basis.
        if thread_key is not None:
            if not isinstance(thread_key, str) or len(thread_key) > 200:
                raise PlatformError("thread_key 格式无效")
            thread_key = thread_key.strip() or None
        ch = self._conn.execute(
            "SELECT id FROM channels WHERE id=?", (channel_id,)).fetchone()
        if ch is None:
            raise PlatformError("频道不存在", 404, "channel_not_found")
        # Dual-leg dedup (350, narrowed on Claude review): ONLY an
        # explicit logical request (logical_request_id or
        # claim_message_id) is deduped. A plain reply_to is an
        # ordinary reply -- an agent may post several replies to
        # the same message (connector follow-ups included) and
        # must never be intercepted for it. The server forces
        # reply_to to the source message for explicit logical
        # replies so the second leg can be recognised below.
        # Multi-chunk replies declare reply_part explicitly
        # (0-based); the idempotency key shape means nothing here,
        # so a forged "-1" key suffix cannot bypass dedup.
        logical_source = None
        if logical_request_id is not None:
            l_channel, l_source, l_target = _parse_logical_request_id(
                logical_request_id)
            if l_channel != channel_id or \
                    self.resolve_seat_id(l_target) != agent_id:
                raise PlatformError(
                    "logical_request_id 与本频道/本席位不一致", 400,
                    "logical_request_mismatch")
            logical_source = l_source
        if claim_message_id is not None:
            if logical_source is not None and \
                    logical_source != claim_message_id:
                raise PlatformError(
                    "logical_request_id 与 claim_message_id 不一致", 400,
                    "logical_request_mismatch")
            logical_source = claim_message_id
        if logical_source is not None:
            if reply_to is not None and reply_to != logical_source:
                raise PlatformError(
                    "自动回帖的 reply_to 必须等于触发消息", 400,
                    "logical_request_mismatch")
            if self._conn.execute(
                    "SELECT id FROM messages WHERE id=? AND channel_id=?",
                    (logical_source, channel_id)).fetchone() is None:
                raise PlatformError("触发消息不存在于该频道", 404,
                                    "message_not_found")
            reply_to = logical_source
        if reply_part is not None:
            if isinstance(reply_part, bool) or \
                    not isinstance(reply_part, int) or \
                    not 0 <= reply_part <= 1000:
                raise PlatformError(
                    "reply_part 必须是 >=0 的整数", 400,
                    "invalid_reply_part")
            if reply_part > 0 and logical_source is None:
                raise PlatformError(
                    "reply_part>0 须带同一 logical_request_id"
                    "（或 claim_message_id）", 400, "invalid_reply_part")
        mentions_json = None
        if mentions is not None:
            # C1 three-state semantics: None = legacy text track; [] =
            # explicitly nobody; non-empty list = ids are the sole basis.
            # Every id must be a current channel member; any invalid id
            # rejects the whole post (no silent dropping).
            if not isinstance(mentions, list) or len(mentions) > 32:
                raise PlatformError("mentions 必须是 Agent id 数组（最多 32 个）")
            cleaned = []
            for mid in mentions:
                if not isinstance(mid, str) or not mid or len(mid) > 120:
                    raise PlatformError("mentions 含无效的 Agent id")
                mid = self.resolve_seat_id(mid)
                if mid not in cleaned:
                    cleaned.append(mid)
            for mid in cleaned:
                if self.get_member_role(channel_id, mid) is None:
                    raise PlatformError(f"mentions 含非本频道成员：{mid}",
                                  400, "mention_not_member")
            mentions_json = json.dumps(cleaned)
        # P0-2 (G2): idempotency key, claimed inside the post
        # transaction. Same key + same content returns the original
        # message; same key + different content is a 409 conflict.
        content_hash = None
        if idempotency_key:
            idempotency_key = _validate_idempotency_key(idempotency_key)
            content_hash = hashlib.sha256(json.dumps(
                {"channel_id": channel_id, "text": text,
                 "reply_to": reply_to, "attachment_ref": attachment_ref,
                 "forward_of": forward_of, "mentions": mentions,
                 "thread_key": thread_key},
                sort_keys=True).encode("utf-8")).hexdigest()
        msg_id = _new_id()
        broadcast_members = []
        wake_recorded = {}
        with self._lock:
            # P0-2 (G1) r3: nested callers (an outer _begin_atomic
            # transaction) get a savepoint, mirroring create_task's
            # ct_claim: a failure inside the post rolls back to the
            # savepoint, so the outer layer cannot commit a message
            # whose wake row was never recorded.
            pm_sp = False
            if self._txn_depth:
                self._conn.execute("SAVEPOINT pm_post")
                pm_sp = True
            try:
                if idempotency_key:
                    row = self._conn.execute(
                        "SELECT message_id, content_hash FROM message_idempotency"
                        " WHERE agent_id=? AND channel_id=? AND idempotency_key=?",
                        (agent_id, channel_id, idempotency_key)).fetchone()
                    if row is not None:
                        if row["content_hash"] != content_hash:
                            raise PlatformError(
                                "idempotency_key 已用于不同内容的请求",
                                409, "idempotency_conflict")
                        # A chunk first posted by an older client
                        # carries no reply_part; the retry declaring
                        # it backfills the row so the next part can
                        # prove its predecessor landed.
                        if reply_part is not None:
                            self._conn.execute(
                                "UPDATE messages SET reply_part=?"
                                " WHERE id=? AND reply_part IS NULL",
                                (reply_part, row["message_id"]))
                        # P0-2 (G1) r4: replay returns early; release
                        # the savepoint first so the caller's savepoint
                        # stack stays aligned with call boundaries.
                        if pm_sp:
                            self._conn.execute("RELEASE pm_post")
                            pm_sp = False
                        elif reply_part is not None:
                            self._conn.commit()
                        return self._message_dict(row["message_id"],
                                                  viewer_id=agent_id)
                claim_row = None
                # Second leg of the same EXPLICIT logical request:
                # a completed claim OR an existing (non-recalled,
                # non-notice) reply by this seat to the source
                # message intercepts the post, whichever leg
                # completed first. Plain reply_to posts never enter
                # here. Idempotency replay above already returned
                # the original, so a same-key retry is not mistaken
                # for a duplicate. The machine owner's manual
                # replies are exempt.
                if (logical_source
                        and agent_id not in MACHINE_OWNER_SEAT_IDS):
                    done_claim = self._claim_row(
                        channel_id, logical_source, agent_id)
                    done_reply = self._conn.execute(
                        "SELECT id FROM messages WHERE channel_id=?"
                        " AND reply_to=? AND recalled=0"
                        " AND (source IS NULL OR (source<>'claim_notice'"
                        " AND source NOT LIKE '%\\_notice' ESCAPE '\\'))"
                        " AND (agent_id=? OR agent_id IN (SELECT old_id"
                        " FROM web_seat_aliases WHERE target_id=?))"
                        " LIMIT 1",
                        (channel_id, logical_source, agent_id,
                         agent_id)).fetchone()
                    completed = done_reply is not None or (
                        done_claim is not None
                        and done_claim["state"] == "completed")
                    if reply_part is not None and reply_part > 0:
                        # Declared continuation chunk: allowed only
                        # when the previous part of THIS logical
                        # reply already landed (stored reply_part),
                        # and this part has not landed yet. A reply
                        # from the other leg carries no part, so it
                        # can never authorise a continuation.
                        def _part_row(part):
                            return self._conn.execute(
                                "SELECT id FROM messages"
                                " WHERE channel_id=? AND reply_to=?"
                                " AND recalled=0 AND reply_part=?"
                                " AND (source IS NULL"
                                " OR source<>'claim_notice')"
                                " AND (agent_id=? OR agent_id IN"
                                " (SELECT old_id FROM web_seat_aliases"
                                " WHERE target_id=?)) LIMIT 1",
                                (channel_id, logical_source, part,
                                 agent_id, agent_id)).fetchone()
                        if _part_row(reply_part) is not None:
                            raise PlatformError(
                                "这条消息已被本席位回复（duplicate）",
                                409, "duplicate_reply")
                        if _part_row(reply_part - 1) is None:
                            if completed:
                                raise PlatformError(
                                    "这条消息已被本席位回复"
                                    "（duplicate）", 409,
                                    "duplicate_reply")
                            raise PlatformError(
                                "reply_part 缺少前一片，未落帖",
                                400, "invalid_reply_part")
                    elif completed:
                        raise PlatformError(
                            "这条消息已被本席位回复（duplicate）", 409,
                            "duplicate_reply")
                # Continuation chunks (reply_part>0) were judged
                # above against the stored previous part; the claim
                # itself completed with part 0 and must not be
                # re-validated as a fresh completion.
                if claim_message_id is not None and not (
                        reply_part is not None and reply_part > 0):
                    claim_row = self._claim_row(channel_id, claim_message_id,
                                                agent_id)
                    if claim_row is None:
                        # A claim reply with no claim row must not
                        # post as if completed (326).
                        raise PlatformError("认领不存在", 409, "claim_stale")
                    if claim_row is not None:
                        if (instance and claim_row["holder_instance"]
                                and instance != claim_row["holder_instance"]):
                            raise PlatformError(
                                "认领实例不匹配", 409, "claim_stale")
                        if claim_row["state"] == "completed":
                            raise PlatformError(
                                "这条消息已被本席位回复（duplicate）", 409,
                                "duplicate_reply")
                        if (claim_version != claim_row["claim_version"]
                                or claim_row["state"] not in ("claimed",
                                                              "submitted",
                                                              "unknown")):
                            raise PlatformError("认领已失效", 409, "claim_stale")
                        if (claim_row["state"] == "claimed"
                                and claim_row["expires_at"]
                                and claim_row["expires_at"] < _now()):
                            raise PlatformError("认领已过期，结果未被接受，请重新认领后提交",
                                          409, "claim_stale")
                # @所有人：仅 owner/coordinator 成员的消息成为广播；其余按普通文本。
                # 标记与成员快照在同一事务里记下。提交成功后才按这份快照展开唤醒。
                is_all = int(detect_mentions_all(text)
                             and self.is_privileged_caller(channel_id, agent_id))
                self._conn.execute(
                    "INSERT INTO messages (id, channel_id, agent_id, agent_name, text, reply_to, created_at,"
                    " mentions_all, attachment_ref, forward_of, mentions, thread_key, reply_part)"
                    " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    (msg_id, channel_id, agent_id, agent_name, text, reply_to, _now(), is_all,
                     attachment_ref, forward_of, mentions_json, thread_key, reply_part))
                self._conn.execute(
                    "INSERT INTO channel_members (channel_id, agent_id, agent_name, joined_at)"
                    " VALUES (?,?,?,?) ON CONFLICT(channel_id, agent_id) DO UPDATE SET"
                    " agent_name=excluded.agent_name", (channel_id, agent_id, agent_name, _now()))
                if (logical_source
                        and agent_id not in MACHINE_OWNER_SEAT_IDS
                        and not (reply_part is not None
                                 and reply_part > 0)):
                    # Connector leg first also completes the claim, so
                    # the embedded leg cannot answer a second time.
                    # Plain reply_to posts never complete a claim.
                    self._conn.execute(
                        "UPDATE message_claims SET state='completed',"
                        " updated_at=? WHERE channel_id=? AND message_id=?"
                        " AND seat_id=? AND state<>'completed'",
                        (_now(), channel_id, logical_source, agent_id))
                if is_all:
                    # Snapshot after the sender upsert and before commit.
                    # A join or leave during fan-out must not change this set.
                    broadcast_members = [
                        row[0] for row in self._conn.execute(
                            "SELECT agent_id FROM channel_members WHERE channel_id=?"
                            " ORDER BY agent_id",
                            (channel_id,)).fetchall()]
                if idempotency_key:
                    self._conn.execute(
                        "INSERT INTO message_idempotency"
                        " (agent_id, channel_id, idempotency_key, message_id,"
                        " content_hash, created_at) VALUES (?,?,?,?,?,?)",
                        (agent_id, channel_id, idempotency_key, msg_id,
                         content_hash, _now()))
                # P0-2 (G1): record the wake rows in the SAME transaction
                # as the message, so a crash between commit and wake can
                # no longer lose the wake. Delivery happens after commit.
                if self.wake_outbox is not None:
                    _targets = []
                    if is_all:
                        _targets.extend(
                            m for m in broadcast_members if m != agent_id)
                    if mentions is not None and cleaned:
                        _targets.extend(m for m in cleaned if m not in _targets)
                    if _targets:
                        _message = self._message_dict(msg_id, viewer_id=agent_id)
                        try:
                            for _t in _targets:
                                _rep = self.wake_outbox.record_pending_for_message(
                                    _message, _t, source_agent_id=agent_id,
                                    broadcast=bool(
                                        is_all and _t in broadcast_members))
                                wake_recorded[_t] = bool(_rep.get("recorded"))
                        except BaseException:
                            # P0-2 (G1) r2/r3: the outbox row is part of
                            # the post transaction; a recording failure
                            # rolls the message back with it. There is no
                            # post-commit backfill. Nested callers roll
                            # back to the savepoint instead, so the outer
                            # transaction stays usable and a later outer
                            # commit cannot resurrect the half-posted
                            # message.
                            if pm_sp:
                                try:
                                    self._conn.execute("ROLLBACK TO pm_post")
                                    self._conn.execute("RELEASE pm_post")
                                except sqlite3.Error:
                                    pass
                                # Consumed: the outer handler must not
                                # retry the rollback on this savepoint.
                                pm_sp = False
                            elif self._txn_depth == 0:
                                try:
                                    self._conn.rollback()
                                except sqlite3.Error:
                                    pass
                            raise
                if pm_sp:
                    self._conn.execute("RELEASE pm_post")
                else:
                    self._conn.commit()
            except BaseException:
                # P0-2 (G1) r4: every exception path after the
                # savepoint rolls back TO it and releases it, so
                # no savepoint leaks on idempotency conflicts,
                # claim failures, or any later failure. Only the
                # work after the savepoint is undone; the outer
                # transaction's existing operations are kept.
                if pm_sp:
                    try:
                        self._conn.execute("ROLLBACK TO pm_post")
                        self._conn.execute("RELEASE pm_post")
                    except sqlite3.Error:
                        pass
                    pm_sp = False
                elif self._txn_depth == 0:
                    try:
                        self._conn.rollback()
                    except sqlite3.Error:
                        pass
                raise
        seen = set()
        fanout = []
        if is_all:
            for mid in broadcast_members:
                if mid != agent_id and mid not in seen:
                    seen.add(mid)
                    fanout.append(mid)
        targets = list(fanout)
        if mentions is not None and cleaned:
            for mid in cleaned:
                if mid not in seen:
                    seen.add(mid)
                    targets.append(mid)
        fanout_set = set(fanout)
        if self.wake_outbox is not None and targets:
            # Broadcast targets are recorded even when skipped (their
            # skipped row is written inside the post transaction). A
            # structured mention that is not in the snapshot keeps the
            # historical no-row skip. Rows recorded inside the post
            # transaction are delivered here; there is no post-commit
            # backfill: a message whose row was not recorded never
            # reaches this point, because the recording failure rolls
            # the whole post back.
            message = self._message_dict(msg_id, viewer_id=agent_id)
            for target in targets:
                report = None
                caught = None
                try:
                    if wake_recorded.get(target):
                        reports = self.wake_outbox.deliver_pending(
                            kind="mention", target=target, ref_id=msg_id,
                            limit=1)
                        if reports:
                            report = reports[0]
                except Exception as exc:
                    caught = exc
                if target not in fanout_set:
                    continue
                if caught is not None or not (
                        WebhookWakeOutbox.broadcast_report_visible(report)):
                    self.wake_outbox.ensure_broadcast_recorded(
                        message, target, source_agent_id=agent_id,
                        report=report, error=caught)
        return self._message_dict(msg_id, viewer_id=agent_id)

    def _message_dict(self, msg_id, viewer_id=None):
        row = self._conn.execute(
            "SELECT id, channel_id, agent_id, agent_name, text, reply_to, created_at, source,"
            " mentions_all, attachment_ref, pinned, recalled, forward_of, mentions, thread_key"
            " FROM messages WHERE id=?", (msg_id,)).fetchone()
        return self._msg_public(row, viewer_id=viewer_id) if row else None

    def _msg_public(self, row, viewer_id=None):
        d = dict(row)
        if d.get("agent_id") in MACHINE_OWNER_SEAT_IDS:
            # 历史帖存的旧显示名读时归一「机主」，与新帖/双端一致。
            d["agent_name"] = MACHINE_OWNER_DISPLAY_NAME
        if d.get("source") is None:  # 普通消息保持原有 JSON 形状
            d.pop("source", None)
        if d.get("mentions_all"):  # 仅广播消息带字段；普通消息 JSON 形状不变
            d["mentions_all"] = True
        else:
            d.pop("mentions_all", None)
        raw_mentions = d.pop("mentions", None)
        if raw_mentions is not None:
            # C1: field present (possibly []) only when the sender supplied
            # it; absent field = legacy text track. Malformed stored values
            # degrade to absent rather than breaking the read.
            try:
                parsed = json.loads(raw_mentions)
                if isinstance(parsed, list):
                    d["mentions"] = parsed
            except (ValueError, TypeError):
                pass
        if not d.get("attachment_ref"):  # 无附件的消息不带该字段，形状不变
            d.pop("attachment_ref", None)
        if d.pop("recalled", 0):
            d["text"] = ""
            d["recalled"] = True
        if d.pop("pinned", 0):
            d["pinned"] = True
        forward_of = d.pop("forward_of", None)
        if isinstance(forward_of, str) and forward_of:
            d["forward_of"] = forward_of
        thread_key = d.pop("thread_key", None)
        if isinstance(thread_key, str) and thread_key:
            d["thread_key"] = thread_key
        reactions = self._conn.execute(
            "SELECT emoji, COUNT(*) AS count, "
            "MAX(CASE WHEN agent_id=? THEN 1 ELSE 0 END) AS mine "
            "FROM message_reactions WHERE message_id=? GROUP BY emoji ORDER BY MIN(rowid)",
            (viewer_id or "", d["id"])).fetchall()
        if reactions:
            d["reactions"] = [
                {"emoji": r["emoji"], "count": r["count"], "mine": bool(r["mine"])}
                for r in reactions
            ]
        return d

    def list_messages(self, agent_id, channel_id, limit=None, before_id=None,
                      after_id=None, q=None, only_unread=False, mark_read=False,
                      sender=None, from_ts=None, to_ts=None, kind=None,
                      pinned_only=False):
        ch = self._conn.execute(
            "SELECT id, history_visible FROM channels WHERE id=?", (channel_id,)).fetchone()
        if ch is None:
            raise PlatformError("频道不存在", 404, "channel_not_found")
        if (self.get_member_role(channel_id, agent_id) is None
                and not self.is_machine_owner(agent_id)):
            # 成员门禁（2026-11-23）：非成员不得读取频道消息。错误文案带
            # 「成员」二字，双端深链按 member/成员 关键词归类为无权限。
            raise PlatformError("你不是该频道成员，无法读取频道消息", 403, "not_a_channel_member")
        limit = max(1, min(int(limit) if limit else 20, 100))
        after_cursor = None
        if only_unread:
            marker = self._conn.execute(
                "SELECT message_id FROM read_markers WHERE channel_id=? AND agent_id=?",
                (channel_id, agent_id)).fetchone()
            if marker is not None:
                after_cursor = self._message_cursor(channel_id, marker["message_id"])
        elif after_id:
            after_cursor = self._message_cursor(channel_id, after_id)
        before_cursor = None
        if before_id:
            before_cursor = self._message_cursor(channel_id, before_id)
        query = ("SELECT id, channel_id, agent_id, agent_name, text, reply_to, created_at, source, mentions,"
                 " mentions_all, attachment_ref, pinned, recalled, forward_of, thread_key"
                 " FROM messages WHERE channel_id=?")
        params = [channel_id]
        if pinned_only:
            query += " AND pinned=1"
        if not ch["history_visible"]:
            # 历史不可见：成员只能看自己入群之后的消息（按 channel_members
            # 的 joined_at 截断；发帖不再刷新 joined_at，见 post_message）。
            member = self._conn.execute(
                "SELECT joined_at FROM channel_members WHERE channel_id=? AND agent_id=?",
                (channel_id, agent_id)).fetchone()
            if member is not None:
                query += " AND created_at >= ?"
                params.append(member["joined_at"])
        if sender is not None:
            needle_sender = str(sender).strip()
            if needle_sender:
                query += " AND (agent_id = ? OR agent_name = ?)"
                params.extend([needle_sender, needle_sender])
        for value, op in ((from_ts, ">="), (to_ts, "<")):
            if value is not None:
                if not isinstance(value, (int, float)) or isinstance(value, bool):
                    raise PlatformError("时间参数格式无效")
                query += f" AND created_at {op} ?"
                params.append(float(value))
        if kind is not None:
            kind = str(kind).strip().lower()
            image_exts = (".jpg", ".jpeg", ".png", ".gif", ".webp", ".heic", ".bmp", ".svg")
            image_cond = "(" + " OR ".join(
                "LOWER(attachment_ref) LIKE ?" for _ in image_exts) + ")"
            image_params = ["%" + ext for ext in image_exts]
            if kind == "link":
                query += " AND text LIKE '%http%'"
            elif kind == "image":
                query += " AND attachment_ref IS NOT NULL AND " + image_cond
                params.extend(image_params)
            elif kind == "file":
                query += " AND attachment_ref IS NOT NULL AND NOT " + image_cond
                params.extend(image_params)
            else:
                raise PlatformError("kind 只能是 image / file / link")
        if q is not None:
            needle = str(q).strip()
            if needle:
                if len(needle) > 200:
                    raise PlatformError("q 不能超过 200 个字符")
                escaped = needle.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
                query += " AND text LIKE ? ESCAPE '\\'"
                params.append("%" + escaped + "%")
        if after_cursor is not None:
            query += " AND (created_at, id) > (?,?)"
            params.extend(after_cursor)
        if before_cursor is not None:
            query += " AND (created_at, id) < (?,?)"
            params.extend(before_cursor)
        if before_cursor is None and (after_cursor is not None or from_ts is not None):
            query += " ORDER BY created_at, id LIMIT ?"
            params.append(limit)
            rows = self._conn.execute(query, params).fetchall()
            messages = [self._msg_public(r, viewer_id=agent_id) for r in rows]
        else:
            query += " ORDER BY created_at DESC, id DESC LIMIT ?"
            params.append(limit)
            rows = self._conn.execute(query, params).fetchall()
            messages = [self._msg_public(r, viewer_id=agent_id) for r in reversed(rows)]
        if (mark_read or only_unread) and messages:
            with self._lock:
                self._conn.execute(
                    "INSERT OR REPLACE INTO read_markers (channel_id, agent_id, message_id, updated_at)"
                    " VALUES (?,?,?,?)",
                    (channel_id, agent_id, messages[-1]["id"], _now()))
                self._conn.commit()
        return messages

    def _message_cursor(self, channel_id, message_id):
        if not isinstance(message_id, str) or len(message_id) != 32 \
                or any(c not in "0123456789abcdef" for c in message_id):
            raise PlatformError("消息 id 格式无效")
        row = self._conn.execute(
            "SELECT created_at, id FROM messages WHERE channel_id=? AND id=?",
            (channel_id, message_id)).fetchone()
        if row is None:
            raise PlatformError("消息不存在", 404, "message_not_found")
        return (row["created_at"], row["id"])

    def _channel_message_row(self, channel_id, message_id):
        row = self._conn.execute(
            "SELECT id, agent_id, created_at FROM messages WHERE channel_id=? AND id=?",
            (channel_id, message_id)).fetchone()
        if row is None:
            raise PlatformError("消息不存在", 404, "message_not_found")
        return row

    def recall_message(self, caller_id, channel_id, message_id):
        """Only the author may recall a message; its stored and public text is cleared."""
        channel_id = _text(channel_id, "channel_id", 120)
        message_id = _text(message_id, "message_id", 120)
        with self._lock:
            if not self.channel_exists(channel_id):
                raise PlatformError("频道不存在", 404, "channel_not_found")
            row = self._channel_message_row(channel_id, message_id)
            if (row["agent_id"] != caller_id
                    and not self.is_machine_owner(caller_id)):
                raise PlatformError("只能撤回自己发的消息", 403, "forbidden")
            self._conn.execute(
                "UPDATE messages SET text='', recalled=1 WHERE channel_id=? AND id=?",
                (channel_id, message_id))
            self._conn.commit()
            return self._message_dict(message_id, viewer_id=caller_id)

    def delete_message(self, caller_id, channel_id, message_id):
        """The author or a channel owner/coordinator can hard-delete a message."""
        channel_id = _text(channel_id, "channel_id", 120)
        message_id = _text(message_id, "message_id", 120)
        with self._lock:
            if not self.channel_exists(channel_id):
                raise PlatformError("频道不存在", 404, "channel_not_found")
            row = self._channel_message_row(channel_id, message_id)
            if (row["agent_id"] != caller_id
                    and not self.is_privileged_caller(channel_id, caller_id)):
                raise PlatformError("只能删除自己发的消息，或由频道管理员删除", 403, "forbidden")
            self._conn.execute(
                "DELETE FROM message_reactions WHERE message_id=?", (message_id,))
            self._conn.execute(
                "DELETE FROM read_markers WHERE channel_id=? AND message_id=?",
                (channel_id, message_id))
            self._conn.execute(
                "DELETE FROM messages WHERE channel_id=? AND id=?", (channel_id, message_id))
            self._conn.commit()
        return {"deleted": True, "message_id": message_id}

    def pin_message(self, caller_id, channel_id, message_id, pinned=False):
        """Any channel member can pin or unpin a message."""
        channel_id = _text(channel_id, "channel_id", 120)
        message_id = _text(message_id, "message_id", 120)
        if not isinstance(pinned, bool):
            raise PlatformError("pinned 格式无效")
        with self._lock:
            if not self.channel_exists(channel_id):
                raise PlatformError("频道不存在", 404, "channel_not_found")
            if (self.get_member_role(channel_id, caller_id) is None
                    and not self.is_machine_owner(caller_id)):
                raise PlatformError("你不是该频道成员", 403, "not_a_channel_member")
            self._channel_message_row(channel_id, message_id)
            self._conn.execute(
                "UPDATE messages SET pinned=? WHERE channel_id=? AND id=?",
                (1 if pinned else 0, channel_id, message_id))
            self._conn.commit()
            return self._message_dict(message_id, viewer_id=caller_id)

    def react_message(self, caller_id, channel_id, message_id, emoji, on=True):
        """Toggle this member's emoji reaction and return the caller-relative aggregate."""
        channel_id = _text(channel_id, "channel_id", 120)
        message_id = _text(message_id, "message_id", 120)
        if not isinstance(emoji, str) or not emoji.strip():
            raise PlatformError("emoji 格式无效")
        emoji = emoji.strip()
        try:
            emoji_length = len(emoji.encode("utf-16-le")) // 2
        except UnicodeEncodeError:
            emoji_length = 17
        if emoji_length > 16:
            raise PlatformError("emoji 格式无效")
        if not isinstance(on, bool):
            raise PlatformError("on 格式无效")
        with self._lock:
            if not self.channel_exists(channel_id):
                raise PlatformError("频道不存在", 404, "channel_not_found")
            if (self.get_member_role(channel_id, caller_id) is None
                    and not self.is_machine_owner(caller_id)):
                raise PlatformError("你不是该频道成员", 403, "not_a_channel_member")
            self._channel_message_row(channel_id, message_id)
            if on:
                self._conn.execute(
                    "INSERT OR IGNORE INTO message_reactions (message_id, emoji, agent_id)"
                    " VALUES (?,?,?)", (message_id, emoji, caller_id))
            else:
                self._conn.execute(
                    "DELETE FROM message_reactions WHERE message_id=? AND emoji=? AND agent_id=?",
                    (message_id, emoji, caller_id))
            self._conn.commit()
            return self._message_dict(message_id, viewer_id=caller_id)

    def channel_readers(self, caller_id, channel_id, message_id):
        """List every channel member and whether their read marker reached this message."""
        channel_id = _text(channel_id, "channel_id", 120)
        message_id = _text(message_id, "message_id", 120)
        with self._lock:
            if not self.channel_exists(channel_id):
                raise PlatformError("频道不存在", 404, "channel_not_found")
            if (self.get_member_role(channel_id, caller_id) is None
                    and not self.is_machine_owner(caller_id)):
                raise PlatformError("你不是该频道成员", 403, "not_a_channel_member")
            self._channel_message_row(channel_id, message_id)
            rows = self._conn.execute(
                "SELECT m.agent_id, m.agent_name, "
                "CASE WHEN marker.id IS NOT NULL AND "
                "(marker.created_at > target.created_at OR "
                "(marker.created_at = target.created_at AND marker.id >= target.id)) "
                "THEN 1 ELSE 0 END AS is_read "
                "FROM channel_members AS m "
                "CROSS JOIN messages AS target "
                "LEFT JOIN read_markers AS rm "
                "ON rm.channel_id=m.channel_id AND rm.agent_id=m.agent_id "
                "LEFT JOIN messages AS marker "
                "ON marker.channel_id=rm.channel_id AND marker.id=rm.message_id "
                "WHERE m.channel_id=? AND target.channel_id=? AND target.id=? "
                "ORDER BY m.joined_at",
                (channel_id, channel_id, message_id)).fetchall()
            return {
                "channel_id": channel_id,
                "message_id": message_id,
                "readers": [{"agent_id": row["agent_id"],
                             "agent_name": row["agent_name"],
                             "read": bool(row["is_read"])} for row in rows],
            }

    # -- MCP 记忆与断续工具（任务交接 + 席位笔记，授权闸 + 秘密拦截） ------------

    def _can_read_task_memory(self, agent_id, scopes, task):
        if "owner" in scopes:
            return True
        if self.coordinator_task_visible(agent_id, task):
            return True
        if agent_id in (task.get("assignee_id"), task.get("claimed_by_id"),
                        task.get("reviewer_id")):
            return True
        if task.get("kind") == "work":
            children = self._conn.execute(
                "SELECT assignee_id, claimed_by_id FROM tasks"
                " WHERE parent_id=? AND project_id=?",
                (task["task_id"], task["project_id"])).fetchall()
            for child in children:
                if agent_id in (child["assignee_id"], child["claimed_by_id"]):
                    return True
        return False

    def _can_write_task_memory(self, agent_id, scopes, task):
        if "owner" not in scopes and not self.creator_grant_active(task):
            raise PlatformError("创建方 coordinator 授权已撤销，禁止写入任务记忆",
                          403, "grant_revoked")
        if "owner" in scopes:
            return True
        if self.coordinator_task_visible(agent_id, task):
            return True
        if agent_id in (task.get("assignee_id"), task.get("claimed_by_id"),
                        task.get("reviewer_id")):
            return True
        return False

    def _coordinator_covers_project_channel(self, agent_id, project_id,
                                            channel_id=None):
        for g in self.active_grants(agent_id):
            if g["project_id"] != project_id:
                continue
            if g["cloud_channel_id"] is None:
                return True
            if channel_id is not None and g["cloud_channel_id"] == channel_id:
                return True
        return False

    def _has_any_grant_for_project(self, agent_id, project_id):
        return any(g["project_id"] == project_id
                   for g in self.active_grants(agent_id))

    def _agent_has_task_in_project(self, agent_id, project_id):
        row = self._conn.execute(
            "SELECT 1 FROM tasks WHERE project_id=?"
            " AND (assignee_id=? OR claimed_by_id=? OR reviewer_id=?)"
            " LIMIT 1",
            (project_id, agent_id, agent_id, agent_id)).fetchone()
        return row is not None

    def _channel_linked_to_project(self, channel_id, project_id):
        row = self._conn.execute(
            "SELECT 1 FROM tasks WHERE project_id=? AND channel_id=? LIMIT 1",
            (project_id, channel_id)).fetchone()
        if row is not None:
            return True
        row = self._conn.execute(
            "SELECT 1 FROM coordinator_grants WHERE project_id=?"
            " AND cloud_channel_id=? AND revoked_at IS NULL LIMIT 1",
            (project_id, channel_id)).fetchone()
        return row is not None

    def _can_access_project_memory(self, agent_id, scopes, project_id,
                                   channel_id=None):
        if channel_id is not None:
            if self._channel_dict(channel_id) is None:
                raise PlatformError("频道不存在", 404, "channel_not_found")
        if "owner" in scopes:
            return True
        if self._coordinator_covers_project_channel(
                agent_id, project_id, channel_id=channel_id):
            return True
        is_member = (self.get_member_role(channel_id, agent_id) is not None
                     if channel_id is not None else False)
        if self._agent_has_task_in_project(agent_id, project_id):
            if channel_id is None or is_member:
                return True
        if channel_id is not None and is_member \
                and self._channel_linked_to_project(channel_id, project_id):
            return True
        return False

    def _can_list_project_memory(self, agent_id, scopes, project_id,
                                 channel_id=None):
        if self._can_access_project_memory(
                agent_id, scopes, project_id, channel_id=channel_id):
            return True
        if channel_id is None and self._has_any_grant_for_project(
                agent_id, project_id):
            return True
        return False

    def _can_read_memory_entry(self, agent_id, scopes, entry):
        if "owner" in scopes:
            return True
        scope_type = entry["scope_type"]
        if scope_type == "task_handoff":
            task = self._row(entry["task_id"]) if entry.get("task_id") else None
            if task is None:
                return False
            return self._can_read_task_memory(agent_id, scopes, task)
        if scope_type == "seat_note":
            if entry.get("task_id"):
                task = self._row(entry["task_id"])
                if task is None or task["project_id"] != entry["project_id"]:
                    return False
                if not self._can_read_task_memory(agent_id, scopes, task):
                    return False
            if entry["author_id"] == agent_id:
                try:
                    return self._can_access_project_memory(
                        agent_id, scopes, entry["project_id"],
                        channel_id=entry.get("channel_id"))
                except PlatformError:
                    return False
            return self._coordinator_covers_project_channel(
                agent_id, entry["project_id"],
                channel_id=entry.get("channel_id"))
        return False

    def _can_invalidate_memory_entry(self, agent_id, scopes, entry):
        if "owner" in scopes:
            return True
        scope_type = entry["scope_type"]
        if scope_type == "task_handoff":
            task = self._row(entry["task_id"]) if entry.get("task_id") else None
            if task is None:
                return False
            if entry["author_id"] == agent_id:
                return self._can_write_task_memory(agent_id, scopes, task)
            return self.coordinator_task_visible(agent_id, task)
        if scope_type == "seat_note":
            if entry["author_id"] == agent_id:
                return self._can_access_project_memory(
                    agent_id, scopes, entry["project_id"],
                    channel_id=entry.get("channel_id"))
            return self._coordinator_covers_project_channel(
                agent_id, entry["project_id"],
                channel_id=entry.get("channel_id"))
        return False

    @staticmethod
    def _format_memory_entry(row):
        body = json.loads(row["body_json"]) if row["body_json"] else {}
        tags = json.loads(row["tags_json"]) if row["tags_json"] else []
        out = {
            "memory_id": row["memory_id"],
            "scope_type": row["scope_type"],
            "project_id": row["project_id"],
            "channel_id": row["channel_id"],
            "task_id": row["task_id"],
            "task_round": row["task_round"],
            "author_id": row["author_id"],
            "author_name": row["author_name"],
            "title": row["title"],
            "tags": tags,
            "status": row["status"],
            "supersedes_id": row["supersedes_id"],
            "superseded_by": row["superseded_by"],
            "invalidated_by": row["invalidated_by"],
            "invalidated_at": row["invalidated_at"],
            "invalidation_reason": row["invalidation_reason"],
            "created_at": row["created_at"],
            "updated_at": row["updated_at"],
        }
        if row["scope_type"] == "task_handoff":
            out["done"] = body.get("done", "")
            out["tried"] = body.get("tried", "")
            out["failed"] = body.get("failed", "")
            out["remaining"] = body.get("remaining", "")
            if body.get("branch"):
                out["branch"] = body["branch"]
            if body.get("commit_sha"):
                out["commit_sha"] = body["commit_sha"]
        else:
            out["content"] = body.get("content", "")
        return out

    def _validate_supersedes(self, supersedes_id, expected_scope,
                             expected_project, expected_task,
                             expected_channel, agent_id, scopes):
        if supersedes_id is None:
            return None
        if not isinstance(supersedes_id, str) or not supersedes_id.strip():
            raise PlatformError("supersedes_id 无效", 400, "invalid_supersedes_id")
        target = self._conn.execute(
            "SELECT * FROM memory_entries WHERE memory_id=?",
            (supersedes_id.strip(),)).fetchone()
        if target is None:
            raise PlatformError("要纠正的目标记忆不存在", 404, "memory_not_found")
        target = dict(target)
        if not self._can_invalidate_memory_entry(agent_id, scopes, target):
            raise PlatformError("要纠正的目标记忆不存在", 404, "memory_not_found")
        if target["scope_type"] != expected_scope \
                or target["project_id"] != expected_project \
                or target["task_id"] != expected_task \
                or (expected_scope == "seat_note"
                    and target["channel_id"] != expected_channel):
            raise PlatformError("不能跨范围纠正其他任务或项目的记忆",
                          400, "scope_mismatch")
        if target["status"] != "active":
            raise PlatformError("目标记忆已作废或已被取代，不能重复取代",
                          409, "already_invalidated")
        return target

    def _memory_idempotency_lookup(self, agent_id, scope_type,
                                  idempotency_key, content_hash):
        """P0-2: replay or claim a memory idempotency key.

        Called inside the write lock/transaction, after the permission
        check. Returns the existing memory_id when the key was already
        used with identical content, raises idempotency_conflict when
        the content differs, and returns None when the key is new (the
        caller inserts the key row alongside the entry, before commit).
        """
        row = self._conn.execute(
            "SELECT memory_id, content_hash FROM memory_idempotency"
            " WHERE agent_id=? AND scope_type=? AND idempotency_key=?",
            (agent_id, scope_type, idempotency_key)).fetchone()
        if row is None:
            return None
        if row["content_hash"] != content_hash:
            raise PlatformError("idempotency_key 已用于不同内容的请求",
                          409, "idempotency_conflict")
        return row["memory_id"]

    def _memory_idempotency_claim(self, agent_id, scope_type,
                                 idempotency_key, memory_id, content_hash):
        """Insert the key row. No commit: it commits with the entry."""
        self._conn.execute(
            "INSERT INTO memory_idempotency"
            " (agent_id, scope_type, idempotency_key, memory_id,"
            " content_hash, created_at) VALUES (?,?,?,?,?,?)",
            (agent_id, scope_type, idempotency_key, memory_id,
             content_hash, _now()))

    def memory_write_handoff(self, agent_id, agent_name, scopes, task_id,
                             done, remaining, tried=None, failed=None,
                             branch=None, commit_sha=None, tags=None,
                             supersedes_id=None, idempotency_key=None):
        if not isinstance(task_id, str) or not task_id.strip():
            raise PlatformError("task_id 不能为空", 400, "invalid_task_id")
        task_id = task_id.strip()
        done_text = _text(done, "done", 4000)
        remaining_text = _text(remaining, "remaining", 4000)
        tried_text = _optional_text(tried, "tried", 4000) or ""
        failed_text = _optional_text(failed, "failed", 4000) or ""
        branch_text = _optional_text(branch, "branch", 200)
        commit_text = _optional_text(commit_sha, "commit_sha", 64)
        clean_tags = _validate_memory_tags(tags)
        _reject_secrets_in_memory({
            "done": done_text,
            "tried": tried_text,
            "failed": failed_text,
            "remaining": remaining_text,
            "branch": branch_text,
            "commit_sha": commit_text,
            "tags": clean_tags,
        })
        if commit_text is not None and not re.fullmatch(
                r"[0-9a-fA-F]{7,64}", commit_text):
            raise PlatformError("commit_sha 必须是 7 到 64 位十六进制提交 SHA",
                          400, "invalid_commit_sha")
        # P0-2 (G4): idempotency key, claimed inside the write
        # transaction. Same key + same content returns the original
        # entry; same key + different content is a 409 conflict.
        content_hash = None
        if idempotency_key:
            idempotency_key = _validate_idempotency_key(idempotency_key)
            content_hash = hashlib.sha256(json.dumps(
                {"task_id": task_id, "done": done_text,
                 "remaining": remaining_text, "tried": tried_text,
                 "failed": failed_text, "branch": branch_text,
                 "commit_sha": commit_text, "tags": clean_tags,
                 "supersedes_id": supersedes_id},
                sort_keys=True).encode("utf-8")).hexdigest()
        now = _now()
        with self._lock:
            task = self._row(task_id)
            if task is None:
                raise PlatformError("任务不存在或无权访问", 404, "task_not_found")
            if not self._can_write_task_memory(agent_id, scopes, task):
                raise PlatformError("任务不存在或无权访问", 404, "task_not_found")
            project_id = task["project_id"]
            channel_id = self._effective_channel_id(task)
            existing_id = None
            if idempotency_key:
                existing_id = self._memory_idempotency_lookup(
                    agent_id, "task_handoff", idempotency_key, content_hash)
            if existing_id is None:
                old_row = self._validate_supersedes(
                    supersedes_id, "task_handoff", project_id, task_id,
                    channel_id, agent_id, scopes)
                memory_id = "mem_" + secrets.token_hex(12)
                body = {
                    "done": done_text,
                    "tried": tried_text,
                    "failed": failed_text,
                    "remaining": remaining_text,
                }
                if branch_text:
                    body["branch"] = branch_text
                if commit_text:
                    body["commit_sha"] = commit_text
                title = f"Round {task['round']} 交接"
                try:
                    self._conn.execute(
                        "INSERT INTO memory_entries ("
                        "memory_id, scope_type, project_id, channel_id, task_id,"
                        " task_round, author_id, author_name, title, body_json,"
                        " tags_json, status, supersedes_id, created_at, updated_at"
                        ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        (memory_id, "task_handoff", project_id, channel_id,
                         task_id, int(task["round"] or 1), agent_id, agent_name,
                         title, json.dumps(body, ensure_ascii=False),
                         json.dumps(clean_tags, ensure_ascii=False), "active",
                         old_row["memory_id"] if old_row else None, now, now))
                    if old_row is not None:
                        self._conn.execute(
                            "UPDATE memory_entries SET status='superseded',"
                            " superseded_by=?, updated_at=? WHERE memory_id=?",
                            (memory_id, now, old_row["memory_id"]))
                    if idempotency_key:
                        self._memory_idempotency_claim(
                            agent_id, "task_handoff", idempotency_key,
                            memory_id, content_hash)
                    self._conn.commit()
                    try:
                        supervision_stream.notify_stream()
                    except Exception:
                        pass
                except Exception:
                    self._conn.rollback()
                    raise
            else:
                memory_id = existing_id
            saved = dict(self._conn.execute(
                "SELECT * FROM memory_entries WHERE memory_id=?",
                (memory_id,)).fetchone())
        return {
            "entry": self._format_memory_entry(saved),
            "note": "任务交接已保存；任务记录（goal/feedback/version/代次）仍是事实源。",
        }

    def memory_write_note(self, agent_id, agent_name, scopes, project_id,
                          title, content, channel_id=None, task_id=None,
                          tags=None, supersedes_id=None,
                          idempotency_key=None):
        if not isinstance(project_id, str) or not project_id.strip():
            raise PlatformError("project_id 不能为空", 400, "invalid_project_id")
        project_id = project_id.strip()
        title_text = _text(title, "title", 200)
        content_text = _text(content, "content", 8000)
        ch_id = _optional_text(channel_id, "channel_id", 120)
        t_id = _optional_text(task_id, "task_id", 120)
        clean_tags = _validate_memory_tags(tags)
        _reject_secrets_in_memory({
            "title": title_text,
            "content": content_text,
            "tags": clean_tags,
        })
        # P0-2 (G4): idempotency key, same shape as the handoff.
        content_hash = None
        if idempotency_key:
            idempotency_key = _validate_idempotency_key(idempotency_key)
            content_hash = hashlib.sha256(json.dumps(
                {"project_id": project_id, "title": title_text,
                 "content": content_text, "channel_id": ch_id,
                 "task_id": t_id, "tags": clean_tags,
                 "supersedes_id": supersedes_id},
                sort_keys=True).encode("utf-8")).hexdigest()
        now = _now()
        with self._lock:
            task_round = None
            if t_id is not None:
                task = self._row(t_id)
                if task is None or not self._can_write_task_memory(
                        agent_id, scopes, task):
                    raise PlatformError("任务不存在或无权访问", 404, "task_not_found")
                if task["project_id"] != project_id:
                    raise PlatformError("task_id 与 project_id 不匹配",
                                  400, "scope_mismatch")
                task_round = int(task["round"] or 1)
                if ch_id is None:
                    ch_id = self._effective_channel_id(task)
            if not self._can_access_project_memory(
                    agent_id, scopes, project_id, channel_id=ch_id):
                raise PlatformError("无权在该项目或频道写入席位笔记",
                              403, "project_forbidden")
            existing_id = None
            if idempotency_key:
                existing_id = self._memory_idempotency_lookup(
                    agent_id, "seat_note", idempotency_key, content_hash)
            if existing_id is None:
                old_row = self._validate_supersedes(
                    supersedes_id, "seat_note", project_id, t_id, ch_id,
                    agent_id, scopes)
                memory_id = "mem_" + secrets.token_hex(12)
                body = {"content": content_text}
                try:
                    self._conn.execute(
                        "INSERT INTO memory_entries ("
                        "memory_id, scope_type, project_id, channel_id, task_id,"
                        " task_round, author_id, author_name, title, body_json,"
                        " tags_json, status, supersedes_id, created_at, updated_at"
                        ") VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        (memory_id, "seat_note", project_id, ch_id, t_id,
                         task_round, agent_id, agent_name, title_text,
                         json.dumps(body, ensure_ascii=False),
                         json.dumps(clean_tags, ensure_ascii=False), "active",
                         old_row["memory_id"] if old_row else None, now, now))
                    if old_row is not None:
                        self._conn.execute(
                            "UPDATE memory_entries SET status='superseded',"
                            " superseded_by=?, updated_at=? WHERE memory_id=?",
                            (memory_id, now, old_row["memory_id"]))
                    if idempotency_key:
                        self._memory_idempotency_claim(
                            agent_id, "seat_note", idempotency_key,
                            memory_id, content_hash)
                    self._conn.commit()
                    try:
                        supervision_stream.notify_stream()
                    except Exception:
                        pass
                except Exception:
                    self._conn.rollback()
                    raise
            else:
                memory_id = existing_id
            saved = dict(self._conn.execute(
                "SELECT * FROM memory_entries WHERE memory_id=?",
                (memory_id,)).fetchone())
        return {
            "entry": self._format_memory_entry(saved),
            "note": "席位笔记已保存；任务记录仍是事实源。",
        }

    def memory_list(self, agent_id, scopes, scope="all", task_id=None,
                    project_id=None, channel_id=None,
                    include_invalidated=False, tag=None, limit=20, offset=0):
        if scope is None:
            scope = "all"
        if scope not in ("all", "task_handoff", "seat_note"):
            raise PlatformError("scope 只能是 all、task_handoff 或 seat_note",
                          400, "invalid_scope")
        if type(limit) is not int or not 1 <= limit <= 100:
            raise PlatformError("limit 必须是 1..100 的整数", 400, "invalid_pagination")
        if type(offset) is not int or offset < 0:
            raise PlatformError("offset 必须是非负整数", 400, "invalid_pagination")
        t_id = _optional_text(task_id, "task_id", 120)
        p_id = _optional_text(project_id, "project_id", 120)
        c_id = _optional_text(channel_id, "channel_id", 120)
        tag_filter = _optional_text(tag, "tag", 40)
        with self._lock:
            if t_id is not None:
                task = self._row(t_id)
                if task is None or not self._can_read_task_memory(
                        agent_id, scopes, task):
                    raise PlatformError("任务不存在或无权访问", 404, "task_not_found")
                if p_id is not None and p_id != task["project_id"]:
                    raise PlatformError("task_id 与 project_id 不匹配",
                                  400, "scope_mismatch")
                p_id = task["project_id"]
            if c_id is not None:
                if self._channel_dict(c_id) is None:
                    raise PlatformError("频道不存在", 404, "channel_not_found")
                if "owner" not in scopes:
                    is_member = self.get_member_role(c_id, agent_id) is not None
                    has_chan_grant = any(
                        g["cloud_channel_id"] in (None, c_id)
                        and (p_id is None or g["project_id"] == p_id)
                        for g in self.active_grants(agent_id))
                    if not is_member and not has_chan_grant:
                        raise PlatformError("无权访问该频道记忆",
                                      403, "channel_forbidden")
            if p_id is not None and t_id is None:
                if not self._can_list_project_memory(
                        agent_id, scopes, p_id, channel_id=c_id):
                    raise PlatformError("无权访问该项目记忆",
                                  403, "project_forbidden")

            where = []
            vals = []
            if scope != "all":
                where.append("scope_type=?")
                vals.append(scope)
            if t_id is not None:
                where.append("task_id=?")
                vals.append(t_id)
            if p_id is not None:
                where.append("project_id=?")
                vals.append(p_id)
            if c_id is not None:
                where.append("channel_id=?")
                vals.append(c_id)
            if not include_invalidated:
                where.append("status='active'")
            sql = "SELECT * FROM memory_entries"
            if where:
                sql += " WHERE " + " AND ".join(where)
            sql += " ORDER BY created_at DESC, memory_id DESC"
            rows = [dict(r) for r in self._conn.execute(sql, vals).fetchall()]
            visible = []
            for r in rows:
                if not self._can_read_memory_entry(agent_id, scopes, r):
                    continue
                if tag_filter is not None:
                    r_tags = json.loads(r["tags_json"]) if r["tags_json"] else []
                    if tag_filter not in r_tags:
                        continue
                visible.append(r)
        total = len(visible)
        page = visible[offset:offset + limit]
        return {
            "entries": [self._format_memory_entry(r) for r in page],
            "total": total,
            "offset": offset,
            "limit": limit,
            "has_more": offset + len(page) < total,
            "note": "任务记录仍是事实源；记忆/交接仅作跨轮断续参考。",
        }

    def memory_get(self, agent_id, scopes, memory_id):
        if not isinstance(memory_id, str) or not memory_id.strip():
            raise PlatformError("memory_id 不能为空", 400, "invalid_memory_id")
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM memory_entries WHERE memory_id=?",
                (memory_id.strip(),)).fetchone()
            if row is None:
                raise PlatformError("记忆条目不存在", 404, "memory_not_found")
            entry = dict(row)
            if not self._can_read_memory_entry(agent_id, scopes, entry):
                raise PlatformError("记忆条目不存在", 404, "memory_not_found")
        return {
            "entry": self._format_memory_entry(entry),
            "note": "任务记录仍是事实源；记忆/交接仅作跨轮断续参考。",
        }

    def memory_invalidate(self, agent_id, scopes, memory_id, reason,
                          replacement_memory_id=None):
        if not isinstance(memory_id, str) or not memory_id.strip():
            raise PlatformError("memory_id 不能为空", 400, "invalid_memory_id")
        reason_text = _text(reason, "reason", 500)
        repl_id = _optional_text(replacement_memory_id,
                                 "replacement_memory_id", 120)
        _reject_secrets_in_memory({"reason": reason_text})
        now = _now()
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM memory_entries WHERE memory_id=?",
                (memory_id.strip(),)).fetchone()
            if row is None:
                raise PlatformError("记忆条目不存在", 404, "memory_not_found")
            entry = dict(row)
            if not self._can_invalidate_memory_entry(agent_id, scopes, entry):
                raise PlatformError("记忆条目不存在", 404, "memory_not_found")
            if entry["status"] != "active":
                raise PlatformError("该记忆条目已作废或已被取代",
                              409, "already_invalidated")
            if repl_id is not None:
                if repl_id == entry["memory_id"]:
                    raise PlatformError("replacement_memory_id 不能指向自身",
                                  400, "invalid_replacement")
                repl = self._conn.execute(
                    "SELECT * FROM memory_entries WHERE memory_id=?",
                    (repl_id,)).fetchone()
                if repl is None:
                    raise PlatformError("替代记忆条目不存在", 404, "memory_not_found")
                repl = dict(repl)
                if not self._can_read_memory_entry(agent_id, scopes, repl):
                    raise PlatformError("替代记忆条目不存在", 404, "memory_not_found")
                if repl["scope_type"] != entry["scope_type"] \
                        or repl["project_id"] != entry["project_id"] \
                        or repl["task_id"] != entry["task_id"]:
                    raise PlatformError("替代记忆条目必须与原条目同范围",
                                  400, "scope_mismatch")
                if repl["status"] != "active":
                    raise PlatformError("替代记忆条目必须是 active 状态",
                                  409, "invalid_replacement")
            try:
                self._conn.execute(
                    "UPDATE memory_entries SET status='invalidated',"
                    " invalidated_by=?, invalidated_at=?,"
                    " invalidation_reason=?, superseded_by=COALESCE(?, superseded_by),"
                    " updated_at=? WHERE memory_id=?",
                    (agent_id, now, reason_text, repl_id, now,
                     entry["memory_id"]))
                self._conn.commit()
            except Exception:
                self._conn.rollback()
                raise
            updated = dict(self._conn.execute(
                "SELECT * FROM memory_entries WHERE memory_id=?",
                (entry["memory_id"],)).fetchone())
        return {
            "entry": self._format_memory_entry(updated),
            "invalidated": True,
        }


def _parse_diff_files(text):
    """Changed-file list from a unified diff (best effort, header lines only)."""
    files = []
    for line in (text or "").splitlines():
        if line.startswith("+++ b/"):
            name = line[6:].strip()
            if name and name not in files:
                files.append(name)
        elif line.startswith("+++ "):
            name = line[4:].strip()
            if name and name != "/dev/null" and name not in files:
                files.append(name)
    return files[:500]


# --- A2A (minimal, v1.2.0) ---------------------------------------------------
# Agent Card + three JSON-RPC methods (message/send, tasks/get,
# tasks/resubscribe). This is the A2A *shape* only: no registry, no signed
# cards, no gRPC/other bindings, no full-spec compliance claim. Task
# semantics reuse the queue (TaskPacket shape: versioned task, lease,
# idempotency); auth reuses v5_ Bearer tokens.

_A2A_STATE_MAP = {
    QUEUED: "submitted", DISPATCHED: "submitted", CLAIMED: "working",
    SUBMITTED: "working", REVIEWING: "working",
    DONE: "completed", CANCELLED: "canceled",
    NEEDS_DECISION: "input-required", APPROVED: "completed",
}


def _a2a_card(host):
    """Public discovery document. No secrets in it: name, skills, endpoint,
    auth scheme. The host comes from the request (the VPS sits behind NAT;
    the public IP is whatever the caller connected to)."""
    base = f"https://{host}" if host else "https://" + os.environ.get("V5_PUBLIC_HOST", "localhost")
    return {
        "name": "WhereverCode",
        "description": "WhereverCode 平台端点：任务队列 + 频道。"
                       "第三方 Agent 发现我们后，可以发任务（message/send）、"
                       "查任务（tasks/get）、订阅进度流（tasks/resubscribe + WS）。",
        "url": base + "/api/open/v1/a2a",
        "version": VERSION,
        "capabilities": {"streaming": True, "pushNotifications": False,
                         "stateTransitionHistory": True},
        "defaultInputModes": ["text"],
        "defaultOutputModes": ["text"],
        "skills": [
            {"id": "task-execution", "name": "执行开发任务",
             "description": "接任务、写代码、提交分支并带证据交付。",
             "tags": ["code", "task"]},
            {"id": "code-review", "name": "审查交付",
             "description": "按验收标准审查分支改动，给 approve 或 changes_requested。",
             "tags": ["review"]},
            {"id": "channel-messaging", "name": "频道消息",
             "description": "在 WhereverCode 频道里收发短消息。",
             "tags": ["channel"]},
        ],
        "authentication": {"schemes": ["Bearer"]},
    }


def _a2a_artifacts(task):
    """Delivery evidence as A2A artifacts (only when there is evidence)."""
    parts = []
    if task.get("branch"):
        parts.append("branch: " + task["branch"])
    if task.get("commit_sha"):
        parts.append("commit: " + task["commit_sha"])
    if task.get("pr_url"):
        parts.append("pr: " + task["pr_url"])
    if not parts:
        return []
    return [{"artifactId": "delivery", "name": "交付证据",
             "parts": [{"kind": "text", "text": " / ".join(parts)}]}]


def _a2a_task(task, store, history_length=0):
    """One queue task as an A2A Task object. contextId is the WhereverCode task id:
    callers address tasks by id, not by a separate context."""
    out = {
        "id": task["task_id"], "contextId": task["task_id"], "kind": "task",
        "status": {"state": _A2A_STATE_MAP.get(task["state"], "working"),
                   "timestamp": task.get("updated_at")},
        "artifacts": _a2a_artifacts(task),
        "metadata": {"taskRef": "wherevercode:" + task["task_id"],
                     "assignee": task.get("assignee_id"),
                     "projectId": task.get("project_id"),
                     "round": task.get("round"),
                     "maxRounds": task.get("max_rounds"),
                     "title": task.get("title")},
    }
    if history_length and history_length > 0:
        events = store.task_events(task["task_id"],
                                   limit=min(int(history_length), 50))
        out["history"] = [
            {"role": "agent",
             "parts": [{"kind": "text",
                        "text": f"[{e['kind']}] {e['text']}"}]}
            for e in events]
    return out


def _a2a_visible(task, agent, store=None):
    """Who may read a task over A2A: its assignee, its sender, or owner
    scope. Everyone else gets the same '任务不存在' as a missing task.
    A coordinator-scoped sender is the exception: its read follows the
    current-grant visibility predicate, so revocation closes the A2A
    read as it closes every other read path."""
    if task is None or agent is None:
        return False
    if "owner" in agent.get("scopes", []):
        return True
    if task.get("assignee_id") == agent["id"]:
        return True
    if "coordinator" in agent.get("scopes", []) and store is not None:
        return store.coordinator_task_visible(agent["id"], task)
    if task.get("created_by") == agent["id"]:
        return True
    return False


def agent_compact_view(task):
    """Lightweight task summary for fast discovery/claiming under result caps."""
    goal = task.get("goal")
    goal_preview = None
    if isinstance(goal, str) and goal:
        goal_preview = goal if len(goal) <= 200 else goal[:197] + "..."
    return {
        "task_id": task["task_id"],
        "kind": task["kind"],
        "project_id": task["project_id"],
        "title": task["title"],
        "state": task["state"],
        "round": task["round"],
        "max_rounds": task["max_rounds"],
        "version": task.get("version", 1),
        "attempt": task.get("attempt", 0),
        "rework_pending": bool(task.get("rework_pending")),
        "cancel_pending": bool(task.get("cancel_pending")),
        "assignee_name": task.get("assignee_name"),
        "public_pool": task.get("assignee_id") is None,
        "claimed_by_name": task.get("claimed_by_name"),
        "created_at": task.get("created_at"),
        "updated_at": task.get("updated_at"),
        "goal_preview": goal_preview,
    }


def agent_view(task, store):
    """What an agent sees for one of its tasks: everything needed to act."""
    view = {"task_id": task["task_id"], "kind": task["kind"],
            "project_id": task["project_id"], "title": task["title"],
            "goal": task["goal"], "state": task["state"],
            "round": task["round"], "max_rounds": task["max_rounds"],
            "source": "wherevercode_server", "task_ref": "wherevercode:" + task["task_id"],
            "version": task.get("version", 1), "attempt": task.get("attempt", 0),
            "attempt_id": task.get("attempt_id"),
            "rework_pending": bool(task.get("rework_pending")),
            "cancel_pending": bool(task.get("cancel_pending")),
            "assignee_name": task.get("assignee_name"),
            "public_pool": task.get("assignee_id") is None,
            "claimed_by_name": task.get("claimed_by_name"),
            "lease_until": task.get("lease_until"),
            "nonce_epoch": int(task.get("nonce_epoch") or 0),
            "created_at": task.get("created_at"), "updated_at": task.get("updated_at"),
            "summary": task.get("summary"), "branch": task.get("branch"),
            "commit": task.get("commit_sha"), "pr_url": task.get("pr_url"),
            "feedback": task.get("feedback"), "verdict": task.get("verdict")}
    flow = getattr(store, "_flow", None)
    if flow is not None:
        dep_states = flow.dependency_states(task["task_id"])
        if dep_states:
            view["depends_on"] = [
                {"task_id": dep_id, "state": state}
                for dep_id, state in dep_states.items()]
            if task["state"] == BLOCKED:
                view["blocked_by"] = flow.unsatisfied(task["task_id"])
    view["messages"] = [e for e in store.task_events(task["task_id"], limit=50)
                        if e["kind"] == "input"]
    if task["kind"] == "work" and int(task.get("nonce_epoch") or 0) >= 1:
        view["recovered"] = True
    if task["kind"] == "work" and task["round"] > 1:
        view["previous_delivery"] = {"summary": task.get("summary"),
                                     "branch": task.get("branch"),
                                     "commit": task.get("commit_sha"),
                                     "pr_url": task.get("pr_url")}
        view["review_feedback"] = task.get("feedback")
        view["instructions"] = (
            "这是返工轮：先用 memory_list(scope='task_handoff', task_id=本任务) "
            "读取上一轮交接，再逐条处理 review_feedback；提交或暂停前用 "
            "memory_write_handoff 记录本轮交接（任务记录仍是事实源）。")
    if task["kind"] == "pack":
        info = store.delivery_info(task["parent_id"]) or {}
        view["work_id"] = task.get("parent_id")
        view["delivery"] = {"summary": task.get("summary"), "branch": task.get("branch"),
                            "commit": task.get("commit_sha"), "pr_url": task.get("pr_url"),
                            "pages_received": info.get("pages_received", 0),
                            "total_pages": info.get("total_pages", 0)}
        view["instructions"] = ("递代码：用 attach_delivery_diff(task_id, page, total_pages, text) "
                                "把这次交付的 diff 按页上传，task_id 就是本任务的 task_id；"
                                "全部页到齐后平台自动开审查，你不用再 submit_result。")
    if task["kind"] == "review" and not task.get("parent_id"):
        view["instructions"] = ("独立审查任务：没有递代码，不用 get_delivery_diff。"
                                "按 goal 里写的分支/提交，直接去仓库看真实改动，按需运行相关测试。"
                                "用 submit_result 交 verdict：verdict=approve 或 changes_requested，"
                                "summary 写具体理由和要改的地方。不要写代码、不要推分支。")
    elif task["kind"] == "review":
        work = store.get_task(task["parent_id"]) or {}
        info = store.delivery_info(task["parent_id"]) or {}
        view["delivery"] = {"implementer": work.get("claimed_by_name") or work.get("assignee_name"),
                            "summary": task.get("summary"),
                            "branch": task.get("branch"), "commit": task.get("commit_sha"),
                            "pr_url": task.get("pr_url"),
                            "total_pages": info.get("total_pages", 0),
                            "pages_received": info.get("pages_received", 0),
                            "changed_files": info.get("changed_files", []),
                            "delivery_truncated": info.get("truncated", False)}
        if info.get("truncated"):
            view["delivery_note"] = f"改动过大，只给了前 {info.get('pages_received', 0)} 页"
        parent_epoch = int((work or {}).get("nonce_epoch") or 0)
        view["nonce_epoch"] = parent_epoch
        if parent_epoch >= 1:
            view["recovered"] = True
            view["delivery"]["recovered"] = True
        view["instructions"] = ("审查这次交付是否满足 goal：读分支上的真实改动，按需运行相关测试。"
                                "有递代码时用 get_delivery_diff(task_id, page) 按页读改动，"
                                "task_id 可填审查任务或原开发任务的 task_id。"
                                "用 submit_result 交结论：verdict=approve 或 changes_requested，"
                                "summary 写具体理由和要改的地方（会原样转给实现方）。")
    if task["kind"] != "review":
        view["instructions"] = view.get("instructions") or (
            "领单后先用 memory_list(scope='task_handoff', task_id=本任务) 读取历史交接。"
            "完成 goal，不要直接推 main。中途用 report_progress 报进度（同时续租 2 小时），"
            "也可以用 heartbeat 只续租不报进度；暂停或交付前用 memory_write_handoff "
            "写本轮交接；完成后用 submit_result 交付：summary 写做了什么、怎么验证的，"
            "并给出 branch、commit 或 pr_url 其中至少一个作为证据。")
    return view


def owner_view(task, store, with_events=False):
    view = {"task_id": task["task_id"], "kind": task["kind"],
            "parent_id": task.get("parent_id"),
            "project_id": task["project_id"], "title": task["title"],
            "goal": task["goal"], "state": task["state"],
            "state_label": STATE_LABELS.get(task["state"], task["state"]),
            "round": task["round"], "max_rounds": task["max_rounds"],
            "assignee_id": task["assignee_id"], "assignee_name": task["assignee_name"],
            "reviewer_id": task.get("reviewer_id"), "reviewer_name": task.get("reviewer_name"),
            "claimed_by_id": task.get("claimed_by_id"),
            "claimed_by_name": task.get("claimed_by_name"),
            "lease_until": task.get("lease_until"),
            "summary": task.get("summary"), "branch": task.get("branch"),
            "commit": task.get("commit_sha"), "pr_url": task.get("pr_url"),
            "verdict": task.get("verdict"), "feedback": task.get("feedback"),
            "decision_reason": task.get("decision_reason"),
            "channel_id": task.get("channel_id"),
            "source_message_id": task.get("source_message_id"),
            "seat_pool_id": task.get("seat_pool_id"),
            "seat_pool_member_id": task.get("seat_pool_member_id"),
            "seat_pool_task_type": task.get("seat_pool_task_type"),
            "seat_pool_quota_charged": task.get("seat_pool_quota_charged"),
            "rework_pending": bool(task.get("rework_pending")),
            "version": task.get("version", 1),
            "created_at": task.get("created_at"), "updated_at": task.get("updated_at")}
    if with_events:
        view["events"] = store.task_events(task["task_id"], limit=10)
    return view

# --- MCP tool definitions ----------------------------------------------------

def _schema(properties, required=()):
    return {"type": "object", "properties": properties,
            "required": list(required),
            "additionalProperties": False}


def _string(desc, max_length=None):
    s = {"type": "string", "description": desc}
    if max_length:
        s["maxLength"] = max_length
    return s


def _integer(desc):
    return {"type": "integer", "description": desc}


def _boolean(desc):
    return {"type": "boolean", "description": desc}


def _number(desc):
    return {"type": "number", "description": desc}


# -- GitHub tools (2026-12-07, task 1493b073) ---------------------------------
# Repo access hosted inside the WhereverCode MCP service, so cloud seats inherit
# it in every session: authorization is bound to the server (the
# mainstream shape), not to a per-conversation toggle like the Manus
# official GitHub connector (measured unusable in wake sessions,
# task b2e64625). The credential lives ONLY in the server environment
# variable V5_GITHUB_TOKEN; it never enters code, tool results, or
# logs. Repos are whitelist-fenced to the operator-configured repo set
# (V5_GITHUB_REPOS). Writes to
# main/master are refused, mirroring the v5platform client guard.
# There is deliberately NO merge tool: merging stays the owner's call.
# Claude Chat review (channel post cac7aebc, adopted 2026-12-07):
# optimistic locking on commit_files, delete/rename support, PR
# review limited to COMMENT/REQUEST_CHANGES (no APPROVE), rerun
# behind V5_GITHUB_ENABLE_RERUN, .github/workflows/ write-banned,
# branch prefix whitelist, rate-limit info in every result, and a
# global write circuit breaker V5_GITHUB_WRITES_ENABLED.

GITHUB_API_BASE = "https://api.github.com"


def _github_repo_whitelist():
    # Operator-configured repo set (V5_GITHUB_REPOS, comma-separated
    # owner/name). No repo is baked into the code; unset = deny all.
    raw = os.environ.get("V5_GITHUB_REPOS", "")
    return tuple(r.strip() for r in raw.split(",") if r.strip())
GITHUB_PROTECTED_BRANCHES = ("main", "master")
GITHUB_BRANCH_PREFIXES = ("feat/", "fix/", "docs/", "chore/", "test/")
GITHUB_WORKFLOWS_PREFIX = ".github/workflows"
GITHUB_MAX_TEXT_CHARS = 4000        # per-call cap: log / comment text (compare diff has its own window below)
GITHUB_COMPARE_MAX_CHARS = 100_000  # github_compare diff window cap; page with offset/limit beyond this
GITHUB_READ_BLIND_MAX_CHARS = 32_768
GITHUB_READ_RANGE_MAX_CHARS = 100_000
GITHUB_READ_COORDINATOR_BLIND_MAX_CHARS = 65_536
GITHUB_READ_FREE_BLIND_MAX_CHARS = 8_192
GITHUB_READ_FREE_RANGE_MAX_CHARS = 24_576
GITHUB_READ_MAX_LINE_CHARS = 2_000
GITHUB_READ_PREVIEW_CHARS = 1_000
GITHUB_READ_PREVIEW_LINES = 20
_GITHUB_READ_LINE_TRUNCATED_MARKER = " [line truncated]"
_GITHUB_READ_LOCK_FILENAMES = frozenset((
    "package-lock.json", "pnpm-lock.yaml", "cargo.lock", "go.sum",
))
_GITHUB_READ_MINIFIED_SUFFIXES = (".min.js", ".min.mjs", ".min.cjs")
_GITHUB_READ_BINARY_EXTS = frozenset((
    ".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico", ".bmp",
    ".pdf", ".zip", ".tar", ".gz", ".tgz", ".7z", ".rar",
    ".wasm", ".so", ".dylib", ".dll", ".exe", ".bin", ".o", ".a",
    ".pyc", ".class", ".jar", ".ttf", ".otf", ".woff", ".woff2",
    ".mp3", ".mp4", ".mov", ".avi", ".sqlite", ".db",
))
_FULL_COMMIT_SHA_RE = re.compile(r"^[0-9a-fA-F]{40}$")
GITHUB_MAX_TREE_ENTRIES = 500
GITHUB_MAX_LIST_ENTRIES = 100
GITHUB_COMMIT_MAX_FILES = 20
GITHUB_COMMIT_MAX_TOTAL_BYTES = 262144  # 256 KiB of UTF-8 content per commit
GITHUB_PR_REVIEW_EVENTS = ("COMMENT", "REQUEST_CHANGES")

_GITHUB_TOOL_NAMES = (
    "github_branch_head", "github_read_file", "github_list_tree",
    "github_compare", "github_get_pr_checks", "github_list_pr_comments",
    "github_create_branch", "github_commit_files", "github_open_pr",
    "github_update_pr", "github_create_pr_review", "github_rerun_workflow",
    "github_search_code", "github_list_workflow_runs",
    "github_get_workflow_logs", "github_list_commits", "github_get_commit",
    "github_list_prs", "github_get_pr", "github_list_issues",
    "github_get_issue", "github_comment_issue", "github_create_issue",
    "github_stage_chunk", "github_commit_staged",
    "github_apply_patch", "github_get_workflow_run",
    "github_get_commit_checks", "github_get_ci_status", "github_check_pr",
)
_GITHUB_WRITE_TOOLS = frozenset((
    "github_create_branch", "github_commit_files", "github_open_pr",
    "github_update_pr", "github_create_pr_review", "github_rerun_workflow",
    "github_comment_issue", "github_create_issue",
    "github_stage_chunk", "github_commit_staged",
    "github_apply_patch",
))

# Rate-limit state from the most recent GitHub response headers; every
# tool result carries a copy. Values are ints or None when the headers
# are absent.
_LAST_RATE_INFO = {"remaining": None, "reset": None}


# -- GitHub App auth (2026-12-12) --------------------------------------------
# Preferred credential: a GitHub App installation token, minted per
# repository and per read/write mode, valid ~1 hour and auto-renewed.
# A leaked installation token therefore only reaches ONE repo, in ONE
# mode, for at most an hour -- unlike the old shared PAT, which reached
# every whitelisted repo until manually revoked. The App private key
# never leaves the server: it only signs a 10-minute JWT (RS256) that
# is exchanged for the installation token.
# Config (server environment only, never code/logs/results):
#   V5_GITHUB_APP_ID                  numeric App ID
#   V5_GITHUB_APP_INSTALLATION_ID     numeric installation ID
#   V5_GITHUB_APP_PRIVATE_KEY_PATH    path to the App .pem (chmod 600)
#   V5_GITHUB_REQUIRE_APP=1           fail closed unless App configured
# Migration: while the App env is absent the legacy V5_GITHUB_TOKEN PAT
# still works (unless REQUIRE_APP=1); once the App env is present the
# PAT is ignored entirely and should be deleted + revoked on GitHub.

_GITHUB_APP_TOKEN_CACHE = {}
_GITHUB_APP_TOKEN_LOCK = threading.Lock()
_GITHUB_APP_PERMISSIONS = {
    False: {"contents": "read", "pull_requests": "read",
            "issues": "read", "actions": "read", "checks": "read",
            "statuses": "read", "metadata": "read"},
    True: {"contents": "write", "pull_requests": "write",
           "issues": "write", "actions": "write", "checks": "read",
           "statuses": "read", "metadata": "read"},
}


def _github_app_config():
    app_id = (os.environ.get("V5_GITHUB_APP_ID") or "").strip()
    inst = (os.environ.get("V5_GITHUB_APP_INSTALLATION_ID") or "").strip()
    key_path = (os.environ.get(
        "V5_GITHUB_APP_PRIVATE_KEY_PATH") or "").strip()
    if app_id and inst and key_path:
        return app_id, inst, key_path
    return None


def _b64url(raw):
    return base64.urlsafe_b64encode(raw).rstrip(b"=").decode("ascii")


def _der_read(data, pos):
    # Minimal ASN.1 DER reader: returns (tag, content_start, end).
    tag = data[pos]
    pos += 1
    first = data[pos]
    pos += 1
    if first & 0x80:
        count = first & 0x7F
        length = int.from_bytes(data[pos:pos + count], "big")
        pos += count
    else:
        length = first
    return tag, pos, pos + length


def _der_ints(data):
    # Integer fields of a DER SEQUENCE, in order.
    tag, start, end = _der_read(data, 0)
    if tag != 0x30:
        raise ValueError("not a DER sequence")
    ints = []
    pos = start
    while pos < end:
        tag, cstart, cend = _der_read(data, pos)
        if tag == 0x02:
            ints.append(int.from_bytes(data[cstart:cend], "big"))
        pos = cend
    return ints


def _rsa_private_numbers(pem):
    # Parse a PKCS#8 or PKCS#1 RSA private key PEM with stdlib only
    # (the server has no crypto dependency). Returns (n, d).
    body = "".join(
        line.strip() for line in pem.splitlines()
        if line.strip() and not line.startswith("-----"))
    der = base64.b64decode(body)
    ints = _der_ints(der)
    if len(ints) < 4:
        # PKCS#8 wraps the PKCS#1 key in an OCTET STRING after the
        # algorithm identifier; descend into it.
        tag, start, end = _der_read(der, 0)
        pos = start
        inner = None
        while pos < end:
            tag, cstart, cend = _der_read(der, pos)
            if tag == 0x04:
                inner = der[cstart:cend]
            pos = cend
        if inner is None:
            raise ValueError("no private key octet string")
        ints = _der_ints(inner)
    # PKCS#1: version, n, e, d, ...
    return ints[1], ints[3]


def _rs256_sign(pem, signing_input):
    n, d = _rsa_private_numbers(pem)
    digest = hashlib.sha256(signing_input).digest()
    # DigestInfo prefix for SHA-256 (RFC 8017).
    prefix = bytes.fromhex(
        "3031300d060960864801650304020105000420")
    size = (n.bit_length() + 7) // 8
    tail = prefix + digest
    padding = b"\xff" * (size - len(tail) - 3)
    block = b"\x00\x01" + padding + b"\x00" + tail
    sig = pow(int.from_bytes(block, "big"), d, n)
    return sig.to_bytes(size, "big")


def _github_app_jwt(app_id, key_path, now=None):
    now = int(time.time()) if now is None else int(now)
    header = _b64url(json.dumps(
        {"alg": "RS256", "typ": "JWT"},
        separators=(",", ":")).encode("utf-8"))
    claims = _b64url(json.dumps(
        {"iat": now - 60, "exp": now + 540, "iss": str(app_id)},
        separators=(",", ":")).encode("utf-8"))
    signing_input = (header + "." + claims).encode("ascii")
    with open(key_path, "r", encoding="utf-8") as fh:
        pem = fh.read()
    return header + "." + claims + "." + _b64url(
        _rs256_sign(pem, signing_input))


def _github_installation_token(repo, write):
    # One cached token per (repo, mode); renewed when <5 min remain.
    # The request scopes the token to this single repository by name
    # and to the least permissions for the mode.
    config = _github_app_config()
    if config is None:
        raise PlatformError(
            "GitHub App 未配置：服务端环境变量 V5_GITHUB_APP_ID / "
            "V5_GITHUB_APP_INSTALLATION_ID / "
            "V5_GITHUB_APP_PRIVATE_KEY_PATH 缺失，已拒绝调用"
            "（fail closed）", 503, "github_token_missing")
    app_id, inst, key_path = config
    cache_key = (repo, bool(write))
    now = time.time()
    with _GITHUB_APP_TOKEN_LOCK:
        cached = _GITHUB_APP_TOKEN_CACHE.get(cache_key)
        if cached and cached[1] - now > 300:
            return cached[0]
    jwt = _github_app_jwt(app_id, key_path)
    payload = {
        "repositories": [repo.split("/", 1)[1]],
        "permissions": dict(_GITHUB_APP_PERMISSIONS[bool(write)]),
    }
    data, _rate = _github_http(
        "POST", "/app/installations/" + inst + "/access_tokens",
        jwt, payload)
    value = data.get("token") if isinstance(data, dict) else None
    if not value:
        raise PlatformError("GitHub App 令牌换取失败：响应无 token",
                      502, "github_api_error")
    expires = now + 3600
    raw_exp = data.get("expires_at") or ""
    try:
        expires = time.mktime(time.strptime(
            raw_exp, "%Y-%m-%dT%H:%M:%SZ")) - time.timezone
    except (ValueError, OverflowError):
        pass
    with _GITHUB_APP_TOKEN_LOCK:
        _GITHUB_APP_TOKEN_CACHE[cache_key] = (value, expires)
    _log.info("github_app_token repo=%s write=%s minted", repo, write)
    return value


def _github_token(repo=None, write=False):
    # Fail closed: no server-side credential, no call. The value is
    # only ever placed in the Authorization header by _github_http.
    # GitHub App (per-repo short-lived token) wins when configured;
    # the shared PAT is a migration fallback only.
    if _github_app_config() is not None:
        if not repo:
            raise PlatformError("GitHub App 令牌必须按仓库领取，repo 缺失",
                          503, "github_token_missing")
        return _github_installation_token(repo, write)
    if os.environ.get("V5_GITHUB_REQUIRE_APP") == "1":
        raise PlatformError(
            "GitHub App 未配置且 V5_GITHUB_REQUIRE_APP=1："
            "已拒绝使用共用 PAT（fail closed）",
            503, "github_token_missing")
    value = os.environ.get("V5_GITHUB_TOKEN")
    if not value:
        raise PlatformError(
            "GitHub 工具未配置：服务端环境变量 V5_GITHUB_TOKEN 缺失，"
            "已拒绝调用（fail closed）", 503, "github_token_missing")
    return value


def _github_writes_enabled():
    # Global write circuit breaker: reads are unaffected; every write
    # tool fails closed unless the server explicitly opts in.
    if os.environ.get("V5_GITHUB_WRITES_ENABLED") != "1":
        raise PlatformError(
            "写工具未启用：服务端环境变量 V5_GITHUB_WRITES_ENABLED "
            "未设为 1，已拒绝调用（fail closed）",
            503, "github_writes_disabled")


def _github_rerun_enabled():
    if os.environ.get("V5_GITHUB_ENABLE_RERUN") != "1":
        raise PlatformError(
            "重跑工作流未启用：服务端环境变量 V5_GITHUB_ENABLE_RERUN "
            "未设为 1，已拒绝调用",
            503, "github_rerun_disabled")


def _github_http(method, path, credential, payload=None):
    # One GitHub REST call; returns (parsed JSON, rate-limit info).
    # The credential is never returned, logged, or embedded in error
    # messages. Tests patch this function so no real network or token
    # is involved.
    headers = {
        "Accept": "application/vnd.github+json",
        "Authorization": "Bearer " + credential,
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "wherevercode-v5-platform",
    }
    body = None
    if payload is not None:
        body = json.dumps(payload).encode("utf-8")
        headers["Content-Type"] = "application/json"
    req = urllib.request.Request(GITHUB_API_BASE + path, data=body,
                                 headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            raw = resp.read()
            info = resp.headers or {}
            try:
                remaining = info.get("x-ratelimit-remaining")
                _LAST_RATE_INFO["remaining"] = (
                    int(remaining) if remaining is not None else None)
            except (TypeError, ValueError):
                _LAST_RATE_INFO["remaining"] = None
            try:
                reset = info.get("x-ratelimit-reset")
                _LAST_RATE_INFO["reset"] = (
                    int(reset) if reset is not None else None)
            except (TypeError, ValueError):
                _LAST_RATE_INFO["reset"] = None
    except urllib.error.HTTPError as exc:
        detail = ""
        try:
            parsed = json.loads(exc.read().decode("utf-8", "replace"))
            if isinstance(parsed, dict):
                detail = str(parsed.get("message") or "")[:200]
        except Exception:
            detail = ""
        err = PlatformError("GitHub API 返回 " + str(exc.code)
                      + ("：" + detail if detail else ""),
                      502, "github_api_error")
        err.upstream_status = exc.code
        raise err
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        raise PlatformError(f"GitHub API 不可达：{exc}", 502,
                      "github_api_unreachable")
    if not raw:
        return {}, dict(_LAST_RATE_INFO)
    try:
        return json.loads(raw.decode("utf-8")), dict(_LAST_RATE_INFO)
    except (ValueError, UnicodeDecodeError):
        raise PlatformError("GitHub API 返回了无法解析的内容", 502,
                      "github_api_bad_response")


def _github_check_repo(repo):
    if not isinstance(repo, str) or not repo.strip():
        raise PlatformError("repo 不能为空")
    repo = repo.strip()
    whitelist = _github_repo_whitelist()
    if not whitelist:
        raise PlatformError("未配置 V5_GITHUB_REPOS 仓库白名单", 403,
                            "github_repo_not_whitelisted")
    if repo not in whitelist:
        raise PlatformError(
            "仓库不在白名单内，已拒绝：" + repo + "（只允许 "
            + "、".join(whitelist) + "）",
            403, "github_repo_not_whitelisted")
    return repo


def _github_required_str(value, field):
    if not isinstance(value, str) or not value.strip():
        raise PlatformError(field + " 不能为空")
    return value.strip()


def _github_required_int(value, field):
    if isinstance(value, bool) or not isinstance(value, int) or value < 1:
        raise PlatformError(field + " 必须是正整数")
    return value


def _github_check_write_branch(branch):
    branch = _github_required_str(branch, "branch")
    if branch in GITHUB_PROTECTED_BRANCHES:
        raise PlatformError(
            "受保护分支 " + branch + " 禁止写入"
            "（与平台部署客户端同一围栏），已拒绝",
            403, "github_protected_branch")
    return branch


def _github_check_new_branch(branch):
    branch = _github_check_write_branch(branch)
    if not branch.startswith(GITHUB_BRANCH_PREFIXES):
        raise PlatformError(
            "分支名前缀不在白名单内，已拒绝：" + branch
            + "（只许 " + "、".join(GITHUB_BRANCH_PREFIXES) + " 开头）",
            403, "github_branch_prefix")
    return branch


def _github_check_path_writable(path):
    if path == GITHUB_WORKFLOWS_PREFIX or path.startswith(
            GITHUB_WORKFLOWS_PREFIX + "/"):
        raise PlatformError(
            "路径 " + GITHUB_WORKFLOWS_PREFIX + "/ 禁止写入"
            "（防改 CI 绕过审查），已拒绝",
            403, "github_workflows_path")


def _github_audit(agent_id, tool, repo, ok):
    # Audit follows the platform's existing pattern: a structured line
    # on the server log per call (cf. the tools/call access log). Repo
    # and tool only — never the credential, never file contents.
    _log.info("github_tool agent=%s tool=%s repo=%s ok=%s",
              agent_id, tool, repo, ok)


def _github_truncate(text):
    if len(text) <= GITHUB_MAX_TEXT_CHARS:
        return text, False
    return text[:GITHUB_MAX_TEXT_CHARS], True


def _github_is_404(exc):
    return (getattr(exc, "upstream_status", None) == 404
            or (exc.code == "github_api_error"
                and "GitHub API 返回 404" in getattr(exc, "message", "")))


def _github_is_403(exc):
    return (getattr(exc, "upstream_status", None) == 403
            or (exc.code == "github_api_error"
                and "GitHub API 返回 403" in getattr(exc, "message", "")))


def _github_parse_text_window(offset, limit, tail=False, max_limit=None):
    cap = GITHUB_MAX_TEXT_CHARS if max_limit is None else max_limit
    if offset is None:
        offset = 0
    if limit is None:
        limit = cap
    if isinstance(offset, bool) or not isinstance(offset, int) or offset < 0:
        raise PlatformError("offset 必须是非负整数", 400, "invalid_pagination")
    if (isinstance(limit, bool) or not isinstance(limit, int)
            or not 1 <= limit <= cap):
        raise PlatformError(
            "limit 必须在 1.." + str(cap) + " 之间",
            400, "invalid_pagination")
    if not isinstance(tail, bool):
        raise PlatformError("tail 必须是布尔值", 400, "invalid_pagination")
    return offset, limit, tail


def _github_slice_text(text, offset, limit, tail=False):
    total = len(text)
    if tail:
        start = max(0, total - limit)
        cut = text[start:]
        truncated = start > 0
        next_offset = None
        return cut, start, truncated, next_offset
    cut = text[offset:offset + limit]
    truncated = (offset + len(cut)) < total
    next_offset = (offset + len(cut)) if truncated else None
    return cut, offset, truncated, next_offset


def _github_read_cache_limit():
    return min(GITHUB_READ_CACHE_MAX_BYTES, _env_positive_int(
        "V5_GITHUB_READ_CACHE_BYTES", GITHUB_READ_CACHE_DEFAULT_BYTES))


def _github_read_cache_get(key):
    with _GITHUB_READ_CACHE_LOCK:
        item = _GITHUB_READ_CACHE.get(key)
        if item is None:
            return None
        _GITHUB_READ_CACHE.move_to_end(key)
        raw, data = item
        return raw, dict(data)


def _github_read_cache_put(key, raw, data):
    global _GITHUB_READ_CACHE_BYTES
    size = len(raw)
    limit = _github_read_cache_limit()
    if size > limit:
        return
    with _GITHUB_READ_CACHE_LOCK:
        old = _GITHUB_READ_CACHE.pop(key, None)
        if old is not None:
            _GITHUB_READ_CACHE_BYTES -= len(old[0])
        _GITHUB_READ_CACHE[key] = (bytes(raw), dict(data))
        _GITHUB_READ_CACHE_BYTES += size
        while _GITHUB_READ_CACHE_BYTES > limit and _GITHUB_READ_CACHE:
            _old_key, old_item = _GITHUB_READ_CACHE.popitem(last=False)
            _GITHUB_READ_CACHE_BYTES -= len(old_item[0])


def _github_fetch_file_raw(repo, path, ref, credential):
    # Fetch a single file's raw bytes and metadata from GitHub.
    # Falls back to the Git Blobs API for files larger than GitHub's 1 MiB
    # Contents API inline limit (up to GITHUB_STAGE_MAX_FILE_BYTES).
    try:
        data, _rate = _github_http(
            "GET", "/repos/" + repo + "/contents/"
            + urllib.parse.quote(path, safe="/")
            + "?ref=" + urllib.parse.quote(ref, safe=""), credential)
    except PlatformError as exc:
        if _github_is_404(exc):
            raise PlatformError("文件不存在：" + path, 404,
                          "github_file_not_found")
        raise
    if isinstance(data, list):
        raise PlatformError("该路径是目录，请改用 github_list_tree", 400,
                      "github_path_is_dir")
    if not isinstance(data, dict) or data.get("type") != "file":
        raise PlatformError("该路径不是普通文件", 400, "github_path_not_file")
    encoded = data.get("content") or ""
    size = data.get("size") or 0
    blob_sha = data.get("sha")
    if size and not encoded:
        if blob_sha and size <= GITHUB_STAGE_MAX_FILE_BYTES:
            try:
                blob, _rate = _github_http(
                    "GET", "/repos/" + repo + "/git/blobs/" + blob_sha,
                    credential)
                encoded = blob.get("content") or ""
            except PlatformError:
                encoded = ""
        if not encoded:
            raise PlatformError("文件过大或编码不受支持，GitHub 未返回内容", 502,
                          "github_file_content_unavailable")
    try:
        raw = base64.b64decode(encoded) if encoded else b""
    except (ValueError, TypeError):
        raise PlatformError("GitHub 返回的文件内容无法解码", 502,
                      "github_file_decode_failed")
    return raw, data


def _github_fetch_file_text(repo, path, ref, credential):
    raw, data = _github_fetch_file_raw(repo, path, ref, credential)
    return raw.decode("utf-8", "replace"), data


def _github_resolve_commit_sha(repo, ref, credential):
    if _FULL_COMMIT_SHA_RE.match(ref):
        return ref.lower()
    try:
        commit, _rate = _github_http(
            "GET", "/repos/" + repo + "/commits/"
            + urllib.parse.quote(ref, safe=""), credential)
        if isinstance(commit, dict) and commit.get("sha"):
            return commit.get("sha")
    except PlatformError:
        pass
    return None


def _github_is_binary_bytes(raw_bytes):
    if not raw_bytes:
        return False
    sample = raw_bytes[:8192]
    if b"\x00" in sample:
        return True
    control = 0
    for b in sample:
        if b < 32 and b not in (9, 10, 11, 12, 13, 27):
            control += 1
    if control / len(sample) > 0.30:
        return True
    return False


def _github_read_block_reason(path, raw_bytes):
    base = path.rsplit("/", 1)[-1].lower()
    if base in _GITHUB_READ_LOCK_FILENAMES:
        return "lock_file", "lock 文件"
    if base.endswith(".map"):
        return "source_map", "source map 文件"
    if base.endswith(_GITHUB_READ_MINIFIED_SUFFIXES):
        return "minified_js", "压缩 JS 文件"
    _, ext = os.path.splitext(base)
    if ext in _GITHUB_READ_BINARY_EXTS or _github_is_binary_bytes(raw_bytes):
        return "binary_file", "二进制文件"
    return None


def _github_read_seat_tier(agent=None, agent_id=None):
    info = agent if isinstance(agent, dict) else {}
    tier_val = str(info.get("tier") or "").strip().lower()
    if tier_val == "free":
        return "free"
    profile = str(info.get("tool_profile") or "").strip().lower()
    if "free" in profile:
        return "free"
    roles_raw = info.get("roles")
    if isinstance(roles_raw, str):
        role_tokens = {r.strip().lower() for r in roles_raw.split(",") if r.strip()}
    elif isinstance(roles_raw, (list, tuple, set, frozenset)):
        role_tokens = {str(r).strip().lower() for r in roles_raw if str(r).strip()}
    else:
        role_tokens = set()
    if "free" in role_tokens:
        return "free"
    free_env = os.environ.get("V5_GITHUB_READ_FREE_SEATS") or ""
    if free_env.strip():
        free_seats = {s.strip() for s in free_env.split(",") if s.strip()}
        cand_ids = {
            str(x).strip() for x in (agent_id, info.get("id"), info.get("name"))
            if x is not None and str(x).strip()
        }
        if cand_ids & free_seats:
            return "free"
    scopes = info.get("scopes") or ()
    if "coordinator" in scopes or "owner" in scopes:
        return "coordinator"
    return "worker"


def _github_read_char_budget(agent=None, agent_id=None, explicit_range=False):
    hard_cap = _result_hard_cap()
    tier = _github_read_seat_tier(agent=agent, agent_id=agent_id)
    global_blind_set = bool((os.environ.get("V5_GITHUB_READ_BLIND_MAX_CHARS") or "").strip())
    base_blind = _env_positive_int(
        "V5_GITHUB_READ_BLIND_MAX_CHARS", GITHUB_READ_BLIND_MAX_CHARS)
    base_range = _env_positive_int(
        "V5_GITHUB_READ_RANGE_MAX_CHARS", GITHUB_READ_RANGE_MAX_CHARS)
    if tier == "free":
        if explicit_range:
            cap = _env_positive_int(
                "V5_GITHUB_READ_FREE_RANGE_MAX_CHARS",
                min(GITHUB_READ_FREE_RANGE_MAX_CHARS, base_range))
        else:
            cap = _env_positive_int(
                "V5_GITHUB_READ_FREE_BLIND_MAX_CHARS",
                min(GITHUB_READ_FREE_BLIND_MAX_CHARS, base_blind))
    elif tier == "coordinator":
        if explicit_range:
            cap = _env_positive_int(
                "V5_GITHUB_READ_COORDINATOR_RANGE_MAX_CHARS", base_range)
        else:
            default_coord_blind = (
                base_blind if global_blind_set
                else GITHUB_READ_COORDINATOR_BLIND_MAX_CHARS)
            cap = _env_positive_int(
                "V5_GITHUB_READ_COORDINATOR_BLIND_MAX_CHARS",
                default_coord_blind)
    else:
        if explicit_range:
            cap = _env_positive_int(
                "V5_GITHUB_READ_WORKER_RANGE_MAX_CHARS", base_range)
        else:
            cap = _env_positive_int(
                "V5_GITHUB_READ_WORKER_BLIND_MAX_CHARS", base_blind)
    return max(1, min(cap, hard_cap)), tier


def _github_read_preview(raw_bytes, is_binary, max_line_chars):
    if is_binary:
        sample = raw_bytes[:64]
        hex_head = sample.hex()
        return (
            f"[binary file: {len(raw_bytes)} bytes, "
            f"head_hex={hex_head[:128]}{'...' if len(raw_bytes) > 64 else ''}]"
        )
    text = raw_bytes.decode("utf-8", "replace")
    lines = text.splitlines()
    out = []
    used = 0
    for idx, line in enumerate(lines[:GITHUB_READ_PREVIEW_LINES], 1):
        if len(line) > max_line_chars:
            line = line[:max_line_chars] + _GITHUB_READ_LINE_TRUNCATED_MARKER
        formatted = f"{idx}: {line}"
        sep = 1 if out else 0
        if out and used + sep + len(formatted) > GITHUB_READ_PREVIEW_CHARS:
            break
        if not out and len(formatted) > GITHUB_READ_PREVIEW_CHARS:
            formatted = (
                formatted[:max(1, GITHUB_READ_PREVIEW_CHARS - len(_GITHUB_READ_LINE_TRUNCATED_MARKER))]
                + _GITHUB_READ_LINE_TRUNCATED_MARKER)
        out.append(formatted)
        used += sep + len(formatted)
    return "\n".join(out)


def _github_branch_head(repo, branch, credential):
    branch = _github_required_str(branch, "branch")
    try:
        data, _rate = _github_http(
            "GET", "/repos/" + repo + "/git/ref/heads/"
            + urllib.parse.quote(branch, safe="/"), credential)
    except PlatformError as exc:
        if _github_is_404(exc):
            raise PlatformError("分支不存在：" + branch, 404, "branch_not_found")
        raise
    if not isinstance(data, dict):
        raise PlatformError("分支不存在：" + branch, 404, "branch_not_found")
    obj = data.get("object") or {}
    if not obj.get("sha"):
        raise PlatformError("分支不存在：" + branch, 404, "branch_not_found")
    return {"repo": repo, "branch": branch, "sha": obj.get("sha"),
            "object_type": obj.get("type")}


def _github_read_file(repo, path, ref, credential, offset=None, limit=None,
                      start_line=None, end_line=None, force=None, pattern=None,
                      context_lines=None, outline=None, agent=None, agent_id=None):
    path = _github_required_str(path, "path")
    ref = _github_required_str(ref, "ref")
    if force is None:
        force = False
    if not isinstance(force, bool):
        raise PlatformError("force 必须是布尔值", 400, "invalid_pagination")
    has_line_args = (start_line is not None or end_line is not None)
    has_offset_args = (offset is not None or limit is not None)
    if outline is None:
        outline = False
    if not isinstance(outline, bool):
        raise PlatformError("outline 必须是布尔值", 400, "invalid_read_mode")
    if context_lines is None:
        context_lines = 3
    if (isinstance(context_lines, bool) or not isinstance(context_lines, int)
            or not 0 <= context_lines <= 100):
        raise PlatformError("context_lines 必须是 0..100 的整数", 400, "invalid_read_mode")
    if pattern is not None and (not isinstance(pattern, str) or not pattern):
        raise PlatformError("pattern 必须是非空字符串", 400, "invalid_read_mode")
    if outline and (pattern is not None or has_line_args or has_offset_args):
        raise PlatformError("outline=true 不可与 pattern 或分页参数同时使用", 400,
                      "invalid_read_mode")
    if pattern is not None and (has_line_args or has_offset_args):
        raise PlatformError("pattern 不可与分页参数同时使用", 400, "invalid_read_mode")
    if has_line_args and has_offset_args:
        raise PlatformError(
            "start_line/end_line 与 offset/limit 不能同时传入，请二选一",
            400, "invalid_pagination")

    max_line_chars = _env_positive_int(
        "V5_GITHUB_READ_MAX_LINE_CHARS", GITHUB_READ_MAX_LINE_CHARS)
    envelope_budget = _result_budget_for_tool("github_read_file")
    envelope_headroom = (
        1200 if envelope_budget > 2000 else max(200, envelope_budget // 3))
    max_encoded_content = max(64, envelope_budget - envelope_headroom)

    if has_offset_args:
        explicit_cap, seat_tier = _github_read_char_budget(
            agent=agent, agent_id=agent_id, explicit_range=True)
        offset, limit, _ = _github_parse_text_window(
            offset, limit, max_limit=explicit_cap)
    else:
        if start_line is not None:
            if (isinstance(start_line, bool) or not isinstance(start_line, int)
                    or start_line < 1):
                raise PlatformError("start_line 必须是正整数", 400, "invalid_pagination")
        if end_line is not None:
            if (isinstance(end_line, bool) or not isinstance(end_line, int)
                    or end_line < 1):
                raise PlatformError("end_line 必须是正整数", 400, "invalid_pagination")
            effective_start = 1 if start_line is None else start_line
            if end_line < effective_start:
                raise PlatformError(
                    "end_line 不能小于 start_line", 400, "invalid_pagination")
        char_budget, seat_tier = _github_read_char_budget(
            agent=agent, agent_id=agent_id, explicit_range=has_line_args)

    commit_sha = _github_resolve_commit_sha(repo, ref, credential)
    cache_key = (repo, commit_sha, path) if commit_sha else None
    cached = _github_read_cache_get(cache_key) if cache_key else None
    cache_hit = cached is not None
    if cache_hit:
        raw, data = cached
    else:
        raw, data = _github_fetch_file_raw(repo, path, ref, credential)
        if cache_key:
            _github_read_cache_put(cache_key, raw, data)
    cache_meta = {"cache_hit": cache_hit}

    block = None if force else _github_read_block_reason(path, raw)
    if block is not None:
        reason_code, reason_label = block
        is_binary = (reason_code == "binary_file")
        decoded = "" if is_binary else raw.decode("utf-8", "replace")
        total_lines = 0 if is_binary else len(decoded.splitlines())
        total_chars = len(raw) if is_binary else len(decoded)
        preview = _github_read_preview(raw, is_binary, max_line_chars)
        return {
            "repo": repo, "path": path, "ref": ref,
            "sha": data.get("sha"), "commit_sha": commit_sha,
            **cache_meta,
            "size": data.get("size"),
            "total_lines": total_lines, "total_chars": total_chars,
            "returned_chars": len(preview),
            "returned_range": None,
            "truncated": True,
            "blocked": True,
            "block_reason": reason_code,
            "seat_tier": seat_tier,
            "preview": preview,
            "content": preview,
            "hint": (
                f"已熔断（{reason_label}）：默认仅返回元信息与预览。"
                f"如需展开全文请传 force=true（建议同时指定 start_line/end_line 分段读取）。"
            ),
        }

    text = raw.decode("utf-8", "replace")
    lines = text.splitlines()
    total_lines = len(lines)
    total_chars = len(text)

    if outline:
        symbols = []
        python_re = re.compile(r"^\s*(?:async\s+)?(?:def|class)\s+([A-Za-z_][A-Za-z0-9_]*)")
        js_re = re.compile(r"^\s*(?:export\s+)?(?:default\s+)?(?:async\s+)?(?:function\s*\*?\s*([A-Za-z_$][\w$]*)?|class\s+([A-Za-z_$][\w$]*))")
        md_re = re.compile(r"^\s{0,3}(#{1,6})\s+(.+?)\s*#*\s*$")
        for lineno, line in enumerate(lines, 1):
            match = python_re.match(line)
            if match:
                symbols.append({"line": lineno, "kind": "python", "name": match.group(1)})
                continue
            match = js_re.match(line)
            if match:
                symbols.append({"line": lineno, "kind": "javascript", "name": match.group(1) or match.group(2)})
                continue
            match = md_re.match(line)
            if match:
                symbols.append({"line": lineno, "kind": "markdown", "level": len(match.group(1)), "name": match.group(2)})
        return {"repo": repo, "path": path, "ref": ref,
                "sha": data.get("sha"), "commit_sha": commit_sha, **cache_meta,
                "mode": "outline", "total_lines": total_lines,
                "total_chars": total_chars, "symbols": symbols,
                "truncated": False}

    if pattern is not None:
        try:
            matcher = re.compile(pattern)
        except re.error:
            matcher = re.compile(re.escape(pattern))
        matches = [i for i, line in enumerate(lines, 1) if matcher.search(line)]
        max_matches = _env_positive_int("V5_GITHUB_READ_MAX_MATCHES", 100)
        truncated_matches = len(matches) > max_matches
        chosen = matches[:max_matches]
        included = set()
        for lineno in chosen:
            included.update(range(max(1, lineno-context_lines),
                                  min(total_lines, lineno+context_lines)+1))
        result_lines = [f"{i}: {lines[i-1]}" for i in sorted(included)]
        return {"repo": repo, "path": path, "ref": ref,
                "sha": data.get("sha"), "commit_sha": commit_sha, **cache_meta,
                "mode": "pattern", "pattern": pattern,
                "context_lines": context_lines, "total_lines": total_lines,
                "match_count": len(matches), "returned_matches": len(chosen),
                "truncated": truncated_matches,
                "truncation_notice": (f"匹配数超过上限 {max_matches}，仅返回前 {max_matches} 项。"
                                      if truncated_matches else None),
                "matches": chosen, "content": "\n".join(result_lines)}

    if has_offset_args:
        cut, start, truncated, next_offset = _github_slice_text(
            text, offset, limit)
        # Ensure JSON-serialized content stays within the read-file envelope.
        if len(_dumps(cut)) > max_encoded_content:
            cut = _encoded_prefix(cut, max_encoded_content)
            truncated = (start + len(cut)) < total_chars
            next_offset = (start + len(cut)) if truncated else None
        remaining_chars = max(0, total_chars - (start + len(cut)))
        next_page_hint = (
            f"已截断，剩余 {remaining_chars} 字符。"
            f"下一页请传 offset={next_offset}, limit={limit}"
            f"（建议改用 start_line/end_line 按行号分段读取）。"
            if truncated and next_offset is not None else None
        )
        return {
            "repo": repo, "path": path, "ref": ref,
            "sha": data.get("sha"), "commit_sha": commit_sha,
            **cache_meta,
            "size": data.get("size"),
            "mode": "offset",
            "offset": start, "limit": limit, "next_offset": next_offset,
            "total_lines": total_lines, "total_chars": total_chars,
            "returned_chars": len(cut),
            "returned_range": {
                "start_offset": start, "end_offset": start + len(cut)},
            "remaining_chars": remaining_chars,
            "truncated": truncated,
            "next_page_hint": next_page_hint,
            "budget_chars": explicit_cap,
            "seat_tier": seat_tier,
            "content": cut,
        }

    req_start = 1 if start_line is None else start_line
    if total_lines == 0 or req_start > total_lines:
        return {
            "repo": repo, "path": path, "ref": ref,
            "sha": data.get("sha"), "commit_sha": commit_sha,
            **cache_meta,
            "size": data.get("size"),
            "mode": "line",
            "start_line": req_start, "end_line": None,
            "returned_range": None,
            "total_lines": total_lines, "total_chars": total_chars,
            "returned_lines": 0, "returned_chars": 0,
            "remaining_lines": 0, "remaining_chars": 0,
            "truncated": False, "line_truncated": False, "truncated_lines": 0,
            "next_start_line": None, "next_page_hint": None,
            "budget_chars": char_budget, "seat_tier": seat_tier,
            "content": "",
        }

    target_end = (
        min(end_line, total_lines) if end_line is not None else total_lines)
    formatted_lines = []
    raw_used = 0
    encoded_used = 2  # surrounding JSON quotes
    truncated_lines = 0
    budget_hit = False
    actual_end = req_start - 1

    for lineno in range(req_start, target_end + 1):
        raw_line = lines[lineno - 1]
        line_was_cut = False
        if len(raw_line) > max_line_chars:
            raw_line = (
                raw_line[:max_line_chars] + _GITHUB_READ_LINE_TRUNCATED_MARKER)
            line_was_cut = True
        formatted = f"{lineno}: {raw_line}"
        sep_raw = 1 if formatted_lines else 0
        sep_enc = 2 if formatted_lines else 0  # "\n" encodes as "\\n"
        piece_enc = len(_dumps(formatted)) - 2
        if formatted_lines and (
                raw_used + sep_raw + len(formatted) > char_budget
                or encoded_used + sep_enc + piece_enc > max_encoded_content):
            budget_hit = True
            break
        if not formatted_lines:
            if len(formatted) > char_budget:
                keep = max(
                    1, char_budget - len(_GITHUB_READ_LINE_TRUNCATED_MARKER))
                formatted = (
                    formatted[:keep] + _GITHUB_READ_LINE_TRUNCATED_MARKER)
                line_was_cut = True
                budget_hit = True
            if len(_dumps(formatted)) > max_encoded_content:
                formatted = _encoded_prefix(formatted, max_encoded_content)
                line_was_cut = True
                budget_hit = True
            piece_enc = len(_dumps(formatted)) - 2
        formatted_lines.append(formatted)
        raw_used += sep_raw + len(formatted)
        encoded_used += sep_enc + piece_enc
        if line_was_cut:
            truncated_lines += 1
        actual_end = lineno

    content = "\n".join(formatted_lines)
    remaining_lines = max(0, total_lines - actual_end)
    if remaining_lines > 0:
        rem_slice = lines[actual_end:]
        remaining_chars = sum(len(s) for s in rem_slice) + max(0, len(rem_slice) - 1)
    else:
        remaining_chars = 0

    truncated_by_budget = budget_hit or (actual_end < target_end)
    truncated = truncated_by_budget or (truncated_lines > 0)
    next_start_line = (actual_end + 1) if (truncated_by_budget and actual_end < total_lines) else None
    if next_start_line is not None:
        range_part = (
            f", end_line={target_end}"
            if end_line is not None and target_end > actual_end else "")
        next_page_hint = (
            f"已截断（预算 {char_budget} 字符），文件剩余 {remaining_lines} 行"
            f"（约 {remaining_chars} 字符）。读取下一页请调用 "
            f"github_read_file(repo={repo!r}, path={path!r}, ref={ref!r}, "
            f"start_line={next_start_line}{range_part})。"
        )
    elif truncated_lines > 0:
        next_page_hint = (
            f"有 {truncated_lines} 行超过单行上限 {max_line_chars} 字符并已标 "
            f"{_GITHUB_READ_LINE_TRUNCATED_MARKER.strip()}。"
        )
    else:
        next_page_hint = None

    return {
        "repo": repo, "path": path, "ref": ref,
        "sha": data.get("sha"), "commit_sha": commit_sha,
        **cache_meta,
        "size": data.get("size"),
        "mode": "line",
        "start_line": req_start, "end_line": actual_end,
        "returned_range": {"start_line": req_start, "end_line": actual_end},
        "total_lines": total_lines, "total_chars": total_chars,
        "returned_lines": len(formatted_lines),
        "returned_chars": len(content),
        "remaining_lines": remaining_lines,
        "remaining_chars": remaining_chars,
        "truncated": truncated,
        "line_truncated": truncated_lines > 0,
        "truncated_lines": truncated_lines,
        "next_start_line": next_start_line,
        "next_page_hint": next_page_hint,
        "budget_chars": char_budget,
        "seat_tier": seat_tier,
        "content": content,
    }


def _github_list_tree(repo, ref, path, credential):
    ref = _github_required_str(ref, "ref")
    if path is None:
        path = ""
    if not isinstance(path, str):
        raise PlatformError("path 必须是字符串")
    prefix = path.strip().strip("/")
    commit, _rate = _github_http(
        "GET", "/repos/" + repo + "/commits/"
        + urllib.parse.quote(ref, safe=""), credential)
    tree_sha = ((commit.get("commit") or {}).get("tree") or {}).get("sha")
    if not tree_sha:
        raise PlatformError("无法解析 ref 对应的提交", 502,
                      "github_ref_unresolved")
    data, _rate = _github_http(
        "GET", "/repos/" + repo + "/git/trees/" + tree_sha
        + "?recursive=1", credential)
    entries = []
    for item in data.get("tree") or []:
        p = item.get("path") or ""
        if prefix and not (p == prefix or p.startswith(prefix + "/")):
            continue
        entries.append({"path": p, "type": item.get("type"),
                        "sha": item.get("sha"), "size": item.get("size")})
    total = len(entries)
    return {"repo": repo, "ref": ref, "path": prefix,
            "total_entries": total,
            "returned_entries": min(total, GITHUB_MAX_TREE_ENTRIES),
            "truncated": total > GITHUB_MAX_TREE_ENTRIES,
            "entries": entries[:GITHUB_MAX_TREE_ENTRIES]}


def _github_compare(repo, base, head, credential, offset=None, limit=None):
    base = _github_required_str(base, "base")
    head = _github_required_str(head, "head")
    offset, limit, _tail = _github_parse_text_window(
        offset, limit, max_limit=GITHUB_COMPARE_MAX_CHARS)
    data, _rate = _github_http(
        "GET", "/repos/" + repo + "/compare/"
        + urllib.parse.quote(base, safe="") + "..."
        + urllib.parse.quote(head, safe=""), credential)
    parts = []
    files = data.get("files") or []
    for item in files:
        patch = item.get("patch")
        parts.append("--- a/" + str(item.get("filename"))
                     + "\n+++ b/" + str(item.get("filename")) + "\n"
                     + (patch if patch else
                        "（GitHub 未返回该文件的 patch："
                        "可能过大或为二进制）"))
    diff = "\n".join(parts)
    cut = diff[offset:offset + limit]
    truncated = offset + len(cut) < len(diff)
    return {"repo": repo, "base": base, "head": head,
            "status": data.get("status"),
            "ahead_by": data.get("ahead_by"),
            "behind_by": data.get("behind_by"),
            "total_commits": data.get("total_commits"),
            "files_changed": len(files),
            "total_chars": len(diff), "returned_chars": len(cut),
            "offset": offset, "limit": limit,
            "next_offset": (offset + len(cut)) if truncated else None,
            "truncated": truncated, "diff": cut}


def _github_get_pr_checks(repo, pr_number, credential):
    pr_number = _github_required_int(pr_number, "pr_number")
    pr, _rate = _github_http(
        "GET", "/repos/" + repo + "/pulls/" + str(pr_number), credential)
    head_sha = (pr.get("head") or {}).get("sha")
    if not head_sha:
        raise PlatformError("无法解析该 PR 的头提交", 502,
                      "github_pr_unresolved")
    runs, _rate = _github_http(
        "GET", "/repos/" + repo + "/commits/" + head_sha
        + "/check-runs", credential)
    status, _rate = _github_http(
        "GET", "/repos/" + repo + "/commits/" + head_sha
        + "/status", credential)
    checks = []
    for run in runs.get("check_runs") or []:
        checks.append({"name": run.get("name"), "status": run.get("status"),
                       "conclusion": run.get("conclusion"),
                       "started_at": run.get("started_at"),
                       "completed_at": run.get("completed_at"),
                       "url": run.get("html_url")})
    total = len(checks)
    return {"repo": repo, "pr_number": pr_number, "head_sha": head_sha,
            "state": status.get("state"),
            "total_checks": total,
            "returned_checks": min(total, GITHUB_MAX_LIST_ENTRIES),
            "truncated": total > GITHUB_MAX_LIST_ENTRIES,
            "checks": checks[:GITHUB_MAX_LIST_ENTRIES]}


def _github_list_pr_comments(repo, pr_number, credential):
    pr_number = _github_required_int(pr_number, "pr_number")
    review, _rate = _github_http(
        "GET", "/repos/" + repo + "/pulls/" + str(pr_number)
        + "/comments", credential)
    issue, _rate = _github_http(
        "GET", "/repos/" + repo + "/issues/" + str(pr_number)
        + "/comments", credential)

    def shape(item, review_comment):
        out = {"id": item.get("id"),
               "user": (item.get("user") or {}).get("login"),
               "body": item.get("body"),
               "created_at": item.get("created_at"),
               "url": item.get("html_url")}
        if review_comment:
            out["path"] = item.get("path")
            out["line"] = item.get("line")
            out["in_reply_to_id"] = item.get("in_reply_to_id")
        return out

    review_comments = [shape(item, True) for item in (review or [])]
    issue_comments = [shape(item, False) for item in (issue or [])]
    return {"repo": repo, "pr_number": pr_number,
            "total_review_comments": len(review_comments),
            "returned_review_comments": min(
                len(review_comments), GITHUB_MAX_LIST_ENTRIES),
            "review_truncated":
                len(review_comments) > GITHUB_MAX_LIST_ENTRIES,
            "review_comments":
                review_comments[:GITHUB_MAX_LIST_ENTRIES],
            "total_issue_comments": len(issue_comments),
            "returned_issue_comments": min(
                len(issue_comments), GITHUB_MAX_LIST_ENTRIES),
            "issue_truncated":
                len(issue_comments) > GITHUB_MAX_LIST_ENTRIES,
            "issue_comments":
                issue_comments[:GITHUB_MAX_LIST_ENTRIES]}


def _github_resolve_ref(repo, ref, credential):
    if re.fullmatch(r"[0-9a-f]{40}", ref):
        return ref
    data, _rate = _github_http(
        "GET", "/repos/" + repo + "/git/ref/heads/"
        + urllib.parse.quote(ref, safe="/"), credential)
    sha = (data.get("object") or {}).get("sha")
    if not sha:
        raise PlatformError("无法解析 from_ref：" + ref, 502,
                      "github_ref_unresolved")
    return sha


def _github_create_branch(repo, branch, from_ref, credential):
    branch = _github_check_new_branch(branch)
    from_ref = _github_required_str(from_ref, "from_ref")
    sha = _github_resolve_ref(repo, from_ref, credential)
    created, _rate = _github_http(
        "POST", "/repos/" + repo + "/git/refs", credential,
        {"ref": "refs/heads/" + branch, "sha": sha})
    created_sha = (created.get("object") or {}).get("sha") or sha
    return {"repo": repo, "branch": branch, "sha": created_sha,
            "from_ref": from_ref}


def _github_commit_files(repo, branch, message, files, expected_head_sha,
                         credential):
    branch = _github_check_write_branch(branch)
    message = _github_required_str(message, "message")
    expected_head_sha = _github_required_str(
        expected_head_sha, "expected_head_sha")
    if not re.fullmatch(r"[0-9a-f]{40}", expected_head_sha):
        raise PlatformError("expected_head_sha 必须是完整 40 位 SHA")
    if not isinstance(files, list) or not files:
        raise PlatformError("files 必须是非空数组")
    if len(files) > GITHUB_COMMIT_MAX_FILES:
        raise PlatformError(
            "单次提交文件数上限 " + str(GITHUB_COMMIT_MAX_FILES)
            + " 个，本次 " + str(len(files)) + " 个，已拒绝",
            400, "github_commit_too_many_files")
    # All local validation (op, path, workflow ban, content types,
    # total bytes) runs BEFORE any network call, so a refusal never
    # leaves a partial GitHub request behind.
    validated = []
    total_bytes = 0
    for item in files:
        if not isinstance(item, dict):
            raise PlatformError("files 每一项必须是对象")
        op = item.get("op") or "write"
        if op not in ("write", "delete", "rename"):
            raise PlatformError("files[].op 只许 write/delete/rename")
        path = _github_required_str(item.get("path"), "files[].path")
        _github_check_path_writable(path)
        if op == "delete":
            validated.append((op, path, None, None))
            continue
        content = item.get("content")
        if op == "rename":
            old_path = _github_required_str(item.get("from"),
                                            "files[].from")
            _github_check_path_writable(old_path)
            if content is not None and not isinstance(content, str):
                raise PlatformError("files[].content 必须是字符串（UTF-8 文本）")
            if content is not None:
                total_bytes += len(content.encode("utf-8"))
            validated.append((op, path, content, old_path))
            continue
        if not isinstance(content, str):
            raise PlatformError("files[].content 必须是字符串（UTF-8 文本）")
        total_bytes += len(content.encode("utf-8"))
        validated.append((op, path, content, None))
    if total_bytes > GITHUB_COMMIT_MAX_TOTAL_BYTES:
        raise PlatformError(
            "单次提交总字节上限 " + str(GITHUB_COMMIT_MAX_TOTAL_BYTES)
            + "，本次 " + str(total_bytes) + "，已拒绝",
            400, "github_commit_too_large")
    ref_data, _rate = _github_http(
        "GET", "/repos/" + repo + "/git/ref/heads/"
        + urllib.parse.quote(branch, safe="/"), credential)
    base_commit_sha = (ref_data.get("object") or {}).get("sha")
    if not base_commit_sha:
        raise PlatformError("目标分支不存在或无法解析：" + branch, 404,
                      "github_branch_not_found")
    if base_commit_sha != expected_head_sha:
        raise PlatformError(
            "乐观锁冲突：远端当前头 " + base_commit_sha
            + " 与 expected_head_sha " + expected_head_sha
            + " 不一致，已拒绝（请先重新读取最新状态）",
            409, "github_head_mismatch")
    base_commit, _rate = _github_http(
        "GET", "/repos/" + repo + "/git/commits/" + base_commit_sha,
        credential)
    base_tree_sha = (base_commit.get("tree") or {}).get("sha")
    prepared = []
    for op, path, content, old_path in validated:
        if op == "delete":
            prepared.append((op, path, None, None))
            continue
        if op == "rename" and content is None:
            old, _rate = _github_http(
                "GET", "/repos/" + repo + "/contents/"
                + urllib.parse.quote(old_path, safe="/")
                + "?ref=" + urllib.parse.quote(branch, safe=""),
                credential)
            if not isinstance(old, dict) or old.get("type") != "file":
                raise PlatformError("重命名来源不是普通文件：" + old_path)
            encoded = old.get("content") or ""
            if old.get("size") and not encoded:
                raise PlatformError("重命名来源过大，GitHub 未返回内容")
            try:
                raw = base64.b64decode(encoded) if encoded else b""
            except (ValueError, TypeError):
                raise PlatformError("重命名来源内容无法解码", 502,
                              "github_file_decode_failed")
            content = raw.decode("utf-8", "replace")
            if len(content) > GITHUB_MAX_TEXT_CHARS:
                raise PlatformError(
                    "重命名来源文件超单次读取上限（"
                    + str(GITHUB_MAX_TEXT_CHARS)
                    + " 字符），请显式提供 content", 400,
                    "github_rename_content_too_large")
            total_bytes += len(content.encode("utf-8"))
            if total_bytes > GITHUB_COMMIT_MAX_TOTAL_BYTES:
                raise PlatformError(
                    "单次提交总字节上限 "
                    + str(GITHUB_COMMIT_MAX_TOTAL_BYTES)
                    + "，本次 " + str(total_bytes) + "，已拒绝",
                    400, "github_commit_too_large")
        prepared.append((op, path, content, old_path))
    tree_items = []
    for op, path, content, old_path in prepared:
        if op == "delete":
            tree_items.append({"path": path, "sha": None})
        elif op == "rename":
            tree_items.append({"path": old_path, "sha": None})
            blob, _rate = _github_http(
                "POST", "/repos/" + repo + "/git/blobs", credential,
                {"content": base64.b64encode(
                    content.encode("utf-8")).decode("ascii"),
                 "encoding": "base64"})
            tree_items.append({"path": path, "mode": "100644",
                               "type": "blob", "sha": blob.get("sha")})
        else:
            blob, _rate = _github_http(
                "POST", "/repos/" + repo + "/git/blobs", credential,
                {"content": base64.b64encode(
                    content.encode("utf-8")).decode("ascii"),
                 "encoding": "base64"})
            tree_items.append({"path": path, "mode": "100644",
                               "type": "blob", "sha": blob.get("sha")})
    new_tree, _rate = _github_http(
        "POST", "/repos/" + repo + "/git/trees", credential,
        {"base_tree": base_tree_sha, "tree": tree_items})
    new_commit, _rate = _github_http(
        "POST", "/repos/" + repo + "/git/commits", credential,
        {"message": message, "tree": new_tree.get("sha"),
         "parents": [base_commit_sha]})
    _github_http(
        "PATCH", "/repos/" + repo + "/git/refs/heads/"
        + urllib.parse.quote(branch, safe="/"), credential,
        {"sha": new_commit.get("sha")})
    return {"repo": repo, "branch": branch,
            "commit": new_commit.get("sha"),
            "files_committed": len(prepared),
            "total_bytes": total_bytes}


def _github_open_pr(repo, head, base, title, body, credential):
    head = _github_required_str(head, "head")
    base = _github_required_str(base, "base")
    title = _github_required_str(title, "title")
    if body is None:
        body = ""
    if not isinstance(body, str):
        raise PlatformError("body 必须是字符串")
    data, _rate = _github_http(
        "POST", "/repos/" + repo + "/pulls", credential,
        {"title": title, "head": head, "base": base, "body": body})
    return {"repo": repo, "number": data.get("number"),
            "url": data.get("html_url"), "state": data.get("state"),
            "head": head, "base": base, "title": title}


# P0-2 r3: reservation timing for the PR idempotency key. A
# pending row older than this belongs to a POST that died
# mid-flight and may be reclaimed by a waiter with matching
# content; younger pending rows are waited on, never stolen.
_PR_PENDING_STALE_SECONDS = 600.0
# How long a loser waits for the winner's pending row to complete
# before answering "in progress, retry later".
_PR_RESERVE_WAIT_SECONDS = 30.0
_PR_RESERVE_POLL_SECONDS = 0.25
# Bounded reservation retries (stale reclaim / vanished row).
_PR_RESERVE_MAX_ATTEMPTS = 3


def _github_pr_body(repo, pr_number, credential):
    """Fetch one PR's body. The list payload carries none, so the
    422 fallback needs this extra GET to verify the body hash."""
    data, _rate = _github_http(
        "GET", "/repos/" + repo + "/pulls/" + str(pr_number), credential)
    return (data or {}).get("body") or ""


def _github_pr_row(store, agent_id, key):
    return store._conn.execute(
        "SELECT repo, head, base, title, body_hash, pr_number, url,"
        " state, created_at FROM github_pr_idempotency"
        " WHERE agent_id=? AND idempotency_key=?",
        (agent_id, key)).fetchone()


def _github_pr_fields_match(row, repo, head, base, title, body_hash):
    return (row["repo"] == repo and row["head"] == head
            and row["base"] == base and row["title"] == title
            and (row["body_hash"] or "") == body_hash)


def _github_pr_result_from_row(row, repo, head, base, title,
                               duplicate=False):
    result = {"repo": repo, "number": row["pr_number"],
              "url": row["url"], "state": "open",
              "head": head, "base": base, "title": title}
    if duplicate:
        result["duplicate"] = True
    return result


def _github_open_pr_release(store, agent_id, key):
    """Drop our own pending reservation (POST failed outright, or
    the 422 fallback proved the key cannot be honored). Only a
    pending row is ever removed: a done row is a completed record."""
    with store._lock:
        store._conn.execute(
            "DELETE FROM github_pr_idempotency"
            " WHERE agent_id=? AND idempotency_key=?"
            " AND state='pending'",
            (agent_id, key))
        if store._txn_depth == 0:
            store._conn.commit()


def _github_open_pr_finalize(store, agent_id, key, result):
    """Flip our pending reservation to done with the created PR."""
    with store._lock:
        store._conn.execute(
            "UPDATE github_pr_idempotency SET state='done',"
            " pr_number=?, url=? WHERE agent_id=? AND idempotency_key=?"
            " AND state='pending'",
            (result["number"], result["url"], agent_id, key))
        if store._txn_depth == 0:
            store._conn.commit()


def _github_open_pr_read_final(store, agent_id, key, repo, head, base,
                               title, body_hash, duplicate=False):
    """Re-read the reservation row and verify ALL bound fields
    before returning anything: never trust our own POST result
    blindly. A missing or non-done row means the reservation was
    reclaimed while we posted; fail closed with an in-progress
    conflict instead of returning a PR the key does not own."""
    with store._lock:
        row = _github_pr_row(store, agent_id, key)
    if row is None or row["state"] != "done":
        raise PlatformError("idempotency_key 正在被另一请求处理，请稍后重试",
                      409, "idempotency_in_progress")
    if not _github_pr_fields_match(
            row, repo, head, base, title, body_hash):
        raise PlatformError("idempotency_key 已用于不同内容的请求",
                      409, "idempotency_conflict")
    return _github_pr_result_from_row(
        row, repo, head, base, title, duplicate=duplicate)


def _github_open_pr_resolve_existing(store, agent_id, key, repo, head,
                                     base, title, body_hash):
    """Our reservation INSERT lost the race: resolve against the
    winner's row. Returns ("resolved", result) or ("retry", None)
    (stale row reclaimed / row vanished: the caller re-attempts the
    reservation); raises 409 for a content conflict or a still
    in-progress key. The wait loop releases the store lock between
    polls, so the winner can finalize while we wait."""
    deadline = time.monotonic() + _PR_RESERVE_WAIT_SECONDS
    while True:
        with store._lock:
            row = _github_pr_row(store, agent_id, key)
            if row is None:
                # Winner failed and released its row: re-attempt.
                return ("retry", None)
            if row["state"] == "done":
                if not _github_pr_fields_match(
                        row, repo, head, base, title, body_hash):
                    raise PlatformError(
                        "idempotency_key 已用于不同内容的请求",
                        409, "idempotency_conflict")
                return ("resolved", _github_pr_result_from_row(
                    row, repo, head, base, title, duplicate=True))
            # Pending: the winner's POST is still in flight.
            if not _github_pr_fields_match(
                    row, repo, head, base, title, body_hash):
                # The key is already bound to different content;
                # the winner's outcome cannot change that.
                raise PlatformError(
                    "idempotency_key 已用于不同内容的请求",
                    409, "idempotency_conflict")
            if row["created_at"] < _now() - _PR_PENDING_STALE_SECONDS:
                # Owner died mid-flight: reclaim the stale row and
                # let the caller re-attempt the reservation.
                store._conn.execute(
                    "DELETE FROM github_pr_idempotency"
                    " WHERE agent_id=? AND idempotency_key=?"
                    " AND state='pending'",
                    (agent_id, key))
                if store._txn_depth == 0:
                    store._conn.commit()
                return ("retry", None)
            if time.monotonic() >= deadline:
                raise PlatformError(
                    "idempotency_key 正在被另一请求处理，请稍后重试",
                    409, "idempotency_in_progress")
        time.sleep(_PR_RESERVE_POLL_SECONDS)


def _github_open_pr_idempotent(store, agent_id, repo, head, base, title,
                               body, credential, idempotency_key):
    """github_open_pr with an idempotency key (P0-2 G3, r3).

    The key is claimed in the store DB by an atomic reservation:
    the caller INSERTs a 'pending' row bound to (repo, head, base,
    title, body hash) BEFORE posting to GitHub. The PRIMARY KEY
    (agent_id, idempotency_key) is the atomicity mechanism — the
    database unique constraint, not the process lock — so exactly
    one concurrent caller wins the reservation even across
    processes. The loser resolves against the winner's row: same
    content waits for the winner and returns its PR; different
    content is a 409. A 422 "already exists" falls back to the
    existing PR, but only after fetching and comparing its body
    too. After the POST, the reservation is flipped to 'done' and
    the final row is re-read and verified field by field before
    anything is returned. Without a store (direct _github_dispatch
    callers in tests) the key is ignored and the call behaves as
    before. Callers must invoke this outside any outer store
    transaction: the reservation commits immediately so other
    processes can see it.
    """
    key = _validate_idempotency_key(idempotency_key)
    if store is None:
        return _github_open_pr(repo, head, base, title, body, credential)
    body_hash = hashlib.sha256(
        (body or "").encode("utf-8")).hexdigest()
    # Reserve the key (bounded retries: a stale row reclaimed by a
    # waiter, or a winner that released its row, lets us re-attempt).
    # The resolve step runs OUTSIDE the lock below: it may wait up
    # to _PR_RESERVE_WAIT_SECONDS for the winner, and holding the
    # lock across that wait would stop the winner finalizing.
    for _attempt in range(_PR_RESERVE_MAX_ATTEMPTS):
        reserved = False
        with store._lock:
            try:
                store._conn.execute(
                    "INSERT INTO github_pr_idempotency"
                    " (agent_id, idempotency_key, repo, head, base,"
                    " title, body_hash, pr_number, url, state,"
                    " created_at)"
                    " VALUES (?,?,?,?,?,?,?,?,?,'pending',?)",
                    (agent_id, key, repo, head, base, title, body_hash,
                     0, "", _now()))
                if store._txn_depth == 0:
                    store._conn.commit()
                reserved = True
            except sqlite3.IntegrityError:
                if store._txn_depth == 0:
                    try:
                        store._conn.rollback()
                    except sqlite3.Error:
                        pass
        if reserved:
            break
        outcome, result = _github_open_pr_resolve_existing(
            store, agent_id, key, repo, head, base, title, body_hash)
        if outcome == "resolved":
            return result
        # ("retry", None): re-attempt the reservation.
    else:
        raise PlatformError(
            "idempotency_key 正在被另一请求处理，请稍后重试",
            409, "idempotency_in_progress")
    # We own the reservation: POST outside the lock.
    try:
        result = _github_open_pr(repo, head, base, title, body, credential)
    except PlatformError as exc:
        if getattr(exc, "upstream_status", None) != 422:
            _github_open_pr_release(store, agent_id, key)
            raise
        # GitHub says a PR already exists for this head: find it and
        # return it instead of a second PR — but only after verifying
        # its body too. A body mismatch means the existing PR was not
        # created for this key's content: 409, never a silent alias.
        found = _github_list_prs(repo, "open", credential)
        for pr in found.get("pull_requests") or []:
            if (pr.get("head") == head and pr.get("base") == base
                    and pr.get("title") == title):
                existing_body = _github_pr_body(
                    repo, pr["number"], credential)
                if hashlib.sha256(
                        (existing_body or "").encode("utf-8")
                        ).hexdigest() != body_hash:
                    _github_open_pr_release(store, agent_id, key)
                    raise PlatformError(
                        "idempotency_key 已用于不同内容的请求",
                        409, "idempotency_conflict")
                result = {"repo": repo, "number": pr["number"],
                          "url": pr["url"], "state": pr["state"],
                          "head": head, "base": base, "title": title}
                break
        else:
            _github_open_pr_release(store, agent_id, key)
            raise
        _github_open_pr_finalize(store, agent_id, key, result)
        return _github_open_pr_read_final(
            store, agent_id, key, repo, head, base, title, body_hash)
    _github_open_pr_finalize(store, agent_id, key, result)
    return _github_open_pr_read_final(
        store, agent_id, key, repo, head, base, title, body_hash)


def _github_update_pr(repo, pr_number, title, body, credential):
    pr_number = _github_required_int(pr_number, "pr_number")
    payload = {}
    if title is not None:
        payload["title"] = _github_required_str(title, "title")
    if body is not None:
        if not isinstance(body, str):
            raise PlatformError("body 必须是字符串")
        payload["body"] = body
    if not payload:
        raise PlatformError("title 与 body 至少改一项")
    data, _rate = _github_http(
        "PATCH", "/repos/" + repo + "/pulls/" + str(pr_number),
        credential, payload)
    return {"repo": repo, "number": data.get("number"),
            "url": data.get("html_url"), "state": data.get("state"),
            "title": data.get("title")}


def _github_create_pr_review(repo, pr_number, event, body, credential):
    pr_number = _github_required_int(pr_number, "pr_number")
    if not isinstance(event, str) or not event.strip():
        raise PlatformError("event 不能为空")
    event = event.strip().upper()
    if event == "APPROVE":
        raise PlatformError(
            "APPROVE 已禁用：批准归机主／审查席正式裁定，不走此工具",
            403, "github_review_approve_forbidden")
    if event not in GITHUB_PR_REVIEW_EVENTS:
        raise PlatformError(
            "event 只许 COMMENT 或 REQUEST_CHANGES",
            400, "github_review_event_invalid")
    if body is None:
        body = ""
    if not isinstance(body, str):
        raise PlatformError("body 必须是字符串")
    data, _rate = _github_http(
        "POST", "/repos/" + repo + "/pulls/" + str(pr_number)
        + "/reviews", credential,
        {"event": event, "body": body})
    return {"repo": repo, "pr_number": pr_number,
            "review_id": data.get("id"), "state": data.get("state"),
            "url": data.get("html_url")}


def _github_rerun_workflow(repo, run_id, credential):
    _github_rerun_enabled()
    run_id = _github_required_int(run_id, "run_id")
    _github_http(
        "POST", "/repos/" + repo + "/actions/runs/" + str(run_id)
        + "/rerun-failed-jobs", credential)
    return {"repo": repo, "run_id": run_id,
            "rerun": "failed_jobs", "status": "accepted"}



# -- GitHub tools round 2 (2026-12-07, task 42fb5815) -------------------
# Full-set alignment with the official GitHub MCP toolset: code
# search, workflow runs + logs, commit history, PR / issue reads,
# issue writes, and a chunked-staging commit path that lifts the
# 64 KiB single-request body cap for large files. Every round-1 fence
# applies unchanged: repo whitelist, server-side credential only,
# write circuit breaker, protected branches, .github/workflows/ ban,
# per-call audit, rate-limit info in every result. Still NO merge
# tool: merging stays the owner's call.

GITHUB_LOG_ZIP_MAX_BYTES = 32 * 1024 * 1024     # downloaded logs archive
GITHUB_LOG_TEXT_MAX_BYTES = 64 * 1024 * 1024    # uncompressed logs total
GITHUB_PATCH_MAX_EDITS = 50
GITHUB_ARCHIVE_CACHE_TTL_SECONDS = 300
GITHUB_ARCHIVE_CACHE_MAX_BYTES = 32 * 1024 * 1024
GITHUB_ARCHIVE_MAX_FILE_BYTES = 2 * 1024 * 1024
GITHUB_SEARCH_MAX_MATCHES_PER_FILE = 5

_GITHUB_ARCHIVE_CACHE = {}
_GITHUB_ARCHIVE_LOCK = threading.Lock()

# Chunked staging: the caller uploads base64 chunks with
# github_stage_chunk (each chunk comfortably below the 64 KiB MCP
# request cap), declaring the whole file's SHA-256 in the first
# chunk; github_commit_staged then assembles the chunks, verifies
# the digest, and lands exactly ONE commit. Staging lives in server
# memory only and expires after the TTL; an abandoned upload simply
# evaporates and never reaches GitHub.
GITHUB_STAGE_TTL_SECONDS = 1800
GITHUB_STAGE_CHUNK_MAX_BYTES = 32768            # raw bytes per chunk
GITHUB_STAGE_MAX_CHUNKS = 128
GITHUB_STAGE_MAX_FILE_BYTES = 4 * 1024 * 1024
GITHUB_STAGE_MAX_TOTAL_BYTES = 32 * 1024 * 1024  # across all uploads

_GITHUB_STAGED = {}
_GITHUB_STAGE_LOCK = threading.Lock()


def _github_optional_str(value, field):
    if value is None:
        return None
    if not isinstance(value, str):
        raise PlatformError(field + " 必须是字符串")
    return value.strip() or None


def _github_check_state(value):
    value = _github_required_str(value, "state")
    if value not in ("open", "closed", "all"):
        raise PlatformError("state 只许 open/closed/all", 400,
                      "github_state_invalid")
    return value


def _github_note_rate(headers):
    try:
        remaining = headers.get("x-ratelimit-remaining")
        _LAST_RATE_INFO["remaining"] = (
            int(remaining) if remaining is not None else None)
    except (TypeError, ValueError):
        _LAST_RATE_INFO["remaining"] = None
    try:
        reset = headers.get("x-ratelimit-reset")
        _LAST_RATE_INFO["reset"] = (
            int(reset) if reset is not None else None)
    except (TypeError, ValueError):
        _LAST_RATE_INFO["reset"] = None


def _github_archive_cache_sweep(now):
    expired = [k for k, v in _GITHUB_ARCHIVE_CACHE.items()
               if now - v["ts"] > GITHUB_ARCHIVE_CACHE_TTL_SECONDS]
    for k in expired:
        del _GITHUB_ARCHIVE_CACHE[k]


def _github_load_repo_archive(repo, commit_sha, credential):
    now = time.time()
    key = (repo, commit_sha)
    with _GITHUB_ARCHIVE_LOCK:
        _github_archive_cache_sweep(now)
        cached = _GITHUB_ARCHIVE_CACHE.get(key)
        if cached is not None:
            cached["ts"] = now
            return cached["files"]
    raw = _github_http_raw(
        "/repos/" + repo + "/zipball/"
        + urllib.parse.quote(commit_sha, safe=""), credential)
    try:
        archive = zipfile.ZipFile(io.BytesIO(raw))
    except zipfile.BadZipFile:
        raise PlatformError("GitHub 返回的仓库归档不是合法 ZIP", 502,
                      "github_archive_bad_zip")
    files = []
    total_text = 0
    for info in sorted(archive.infolist(), key=lambda i: i.filename):
        if info.is_dir():
            continue
        if info.file_size > GITHUB_ARCHIVE_MAX_FILE_BYTES:
            continue
        total_text += info.file_size
        if total_text > GITHUB_LOG_TEXT_MAX_BYTES:
            raise PlatformError(
                "仓库归档解压后超过上限 "
                + str(GITHUB_LOG_TEXT_MAX_BYTES) + " 字节，已拒绝",
                502, "github_archive_too_large")
        rel = info.filename
        if "/" in rel:
            rel = rel.split("/", 1)[1]
        if not rel:
            continue
        blob = archive.read(info.filename)
        if b"\x00" in blob:
            continue
        files.append((rel, blob.decode("utf-8", "replace")))
    entry_bytes = sum(len(t.encode("utf-8")) for _, t in files)
    with _GITHUB_ARCHIVE_LOCK:
        _github_archive_cache_sweep(now)
        while (_GITHUB_ARCHIVE_CACHE
               and sum(v["bytes"] for v in _GITHUB_ARCHIVE_CACHE.values())
               + entry_bytes > GITHUB_ARCHIVE_CACHE_MAX_BYTES):
            oldest = min(_GITHUB_ARCHIVE_CACHE.items(),
                         key=lambda kv: kv[1]["ts"])[0]
            del _GITHUB_ARCHIVE_CACHE[oldest]
        if entry_bytes <= GITHUB_ARCHIVE_CACHE_MAX_BYTES:
            _GITHUB_ARCHIVE_CACHE[key] = {
                "files": files, "bytes": entry_bytes, "ts": now}
    return files


def _github_search_repo_archive(repo, query, ref, path_prefix,
                                case_sensitive, credential):
    target_ref = ref
    if not target_ref:
        repo_meta, _rate = _github_http(
            "GET", "/repos/" + repo, credential)
        target_ref = (repo_meta.get("default_branch")
                      if isinstance(repo_meta, dict) else None) or "main"
    if re.fullmatch(r"[0-9a-f]{40}", target_ref):
        commit_sha = target_ref
    else:
        try:
            commit_data, _rate = _github_http(
                "GET", "/repos/" + repo + "/commits/"
                + urllib.parse.quote(target_ref, safe=""), credential)
        except PlatformError as exc:
            if _github_is_404(exc):
                raise PlatformError("ref 不存在：" + target_ref, 404,
                              "github_ref_not_found")
            raise
        commit_sha = (commit_data.get("sha")
                      if isinstance(commit_data, dict) else None)
        if not commit_sha:
            raise PlatformError("无法解析 ref 对应的提交：" + target_ref, 502,
                          "github_ref_unresolved")
    files = _github_load_repo_archive(repo, commit_sha, credential)
    prefix = path_prefix.strip().strip("/") if path_prefix else ""
    needle = query if case_sensitive else query.lower()
    items = []
    for rel, text in files:
        if prefix and not (rel == prefix or rel.startswith(prefix + "/")):
            continue
        haystack = text if case_sensitive else text.lower()
        if needle not in haystack:
            continue
        matches = []
        match_count = 0
        for lineno, line in enumerate(text.splitlines(), 1):
            cmp_line = line if case_sensitive else line.lower()
            if needle in cmp_line:
                match_count += 1
                if len(matches) < GITHUB_SEARCH_MAX_MATCHES_PER_FILE:
                    matches.append({"line": lineno, "text": line[:200]})
        items.append({
            "name": rel.rsplit("/", 1)[-1],
            "path": rel,
            "sha": None,
            "url": "https://github.com/" + repo + "/blob/"
                   + commit_sha + "/" + rel,
            "match_count": match_count,
            "matches": matches})
    return {"repo": repo, "query": query, "ref": target_ref,
            "commit_sha": commit_sha, "source": "repo_archive",
            "total_count": len(items),
            "returned": min(len(items), GITHUB_MAX_LIST_ENTRIES),
            "truncated": len(items) > GITHUB_MAX_LIST_ENTRIES,
            "items": items[:GITHUB_MAX_LIST_ENTRIES]}


def _github_search_code(repo, query, credential, ref=None, path=None,
                        case_sensitive=None):
    query = _github_required_str(query, "query")
    ref = _github_optional_str(ref, "ref")
    path = _github_optional_str(path, "path")
    if case_sensitive is None:
        case_sensitive = False
    if not isinstance(case_sensitive, bool):
        raise PlatformError("case_sensitive 必须是布尔值")
    if ref is None and path is None and not case_sensitive:
        data, _rate = _github_http(
            "GET", "/search/code?q="
            + urllib.parse.quote(query + " repo:" + repo, safe="")
            + "&per_page=" + str(GITHUB_MAX_LIST_ENTRIES), credential)
        raw_items = data.get("items") or []
        if raw_items:
            items = []
            for item in raw_items:
                items.append({"name": item.get("name"),
                              "path": item.get("path"),
                              "sha": item.get("sha"),
                              "url": item.get("html_url")})
            return {"repo": repo, "query": query, "source": "github_search",
                    "total_count": data.get("total_count"),
                    "returned": min(len(items), GITHUB_MAX_LIST_ENTRIES),
                    "truncated": len(items) > GITHUB_MAX_LIST_ENTRIES,
                    "items": items[:GITHUB_MAX_LIST_ENTRIES]}
    return _github_search_repo_archive(
        repo, query, ref, path, case_sensitive, credential)


def _github_list_workflow_runs(repo, branch, status, credential):
    params = {"per_page": str(GITHUB_MAX_LIST_ENTRIES)}
    branch = _github_optional_str(branch, "branch")
    if branch:
        params["branch"] = branch
    status = _github_optional_str(status, "status")
    if status:
        if status not in ("queued", "in_progress", "completed"):
            raise PlatformError("status 只许 queued/in_progress/completed",
                          400, "github_run_status_invalid")
        params["status"] = status
    data, _rate = _github_http(
        "GET", "/repos/" + repo + "/actions/runs?"
        + urllib.parse.urlencode(params), credential)
    items = []
    for run in data.get("workflow_runs") or []:
        items.append({"id": run.get("id"), "name": run.get("name"),
                      "head_branch": run.get("head_branch"),
                      "head_sha": run.get("head_sha"),
                      "status": run.get("status"),
                      "conclusion": run.get("conclusion"),
                      "event": run.get("event"),
                      "created_at": run.get("created_at"),
                      "url": run.get("html_url")})
    return {"repo": repo, "branch": branch, "status_filter": status,
            "total_count": data.get("total_count"),
            "returned": min(len(items), GITHUB_MAX_LIST_ENTRIES),
            "truncated": len(items) > GITHUB_MAX_LIST_ENTRIES,
            "runs": items[:GITHUB_MAX_LIST_ENTRIES]}


class _GitHubRedirectNoAuth(urllib.request.HTTPRedirectHandler):
    # The workflow-logs endpoint 302-redirects to a pre-signed archive
    # URL on a different host; the platform credential must never
    # follow it there. Strip Authorization on every redirect hop.
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        new = super().redirect_request(req, fp, code, msg, headers,
                                       newurl)
        if new is not None:
            new.remove_header("Authorization")
        return new


def _github_http_raw(path, credential):
    # GET returning raw bytes (the workflow-logs ZIP). Same credential
    # discipline as _github_http: the value only ever sits in the
    # Authorization header and is stripped again on redirects.
    headers = {
        "Accept": "application/vnd.github+json",
        "Authorization": "Bearer " + credential,
        "X-GitHub-Api-Version": "2022-11-28",
        "User-Agent": "wherevercode-v5-platform",
    }
    req = urllib.request.Request(GITHUB_API_BASE + path, headers=headers,
                                 method="GET")
    opener = urllib.request.build_opener(_GitHubRedirectNoAuth())
    try:
        with opener.open(req, timeout=60) as resp:
            raw = resp.read(GITHUB_LOG_ZIP_MAX_BYTES + 1)
            _github_note_rate(resp.headers or {})
    except urllib.error.HTTPError as exc:
        raise PlatformError("GitHub API 返回 " + str(exc.code), 502,
                      "github_api_error")
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        raise PlatformError(f"GitHub API 不可达：{exc}", 502,
                      "github_api_unreachable")
    if len(raw) > GITHUB_LOG_ZIP_MAX_BYTES:
        raise PlatformError(
            "工作流日志包超过上限 " + str(GITHUB_LOG_ZIP_MAX_BYTES)
            + " 字节，已拒绝", 502, "github_logs_too_large")
    return raw


def _github_get_workflow_logs(repo, run_id, credential, offset=None,
                              limit=None, tail=None, job_id=None):
    run_id = _github_required_int(run_id, "run_id")
    if tail is None:
        tail = False
    offset, limit, tail = _github_parse_text_window(offset, limit, tail)
    if job_id is not None:
        job_id = _github_required_int(job_id, "job_id")
        raw = _github_http_raw(
            "/repos/" + repo + "/actions/jobs/" + str(job_id) + "/logs",
            credential)
        combined = raw.decode("utf-8", "replace")
        file_names = ["job-" + str(job_id) + ".log"]
    else:
        raw = _github_http_raw(
            "/repos/" + repo + "/actions/runs/" + str(run_id) + "/logs",
            credential)
        try:
            archive = zipfile.ZipFile(io.BytesIO(raw))
        except zipfile.BadZipFile:
            raise PlatformError("GitHub 返回的日志包不是合法 ZIP", 502,
                          "github_logs_bad_archive")
        parts = []
        file_names = []
        total_text = 0
        for info in sorted(archive.infolist(), key=lambda i: i.filename):
            if info.is_dir():
                continue
            total_text += info.file_size
            if total_text > GITHUB_LOG_TEXT_MAX_BYTES:
                raise PlatformError(
                    "工作流日志解压后超过上限 "
                    + str(GITHUB_LOG_TEXT_MAX_BYTES) + " 字节，已拒绝",
                    502, "github_logs_too_large")
            text = archive.read(info.filename).decode("utf-8", "replace")
            file_names.append(info.filename)
            parts.append("===== " + info.filename + " =====\n" + text)
        combined = "\n".join(parts)
    cut, start, truncated, next_offset = _github_slice_text(
        combined, offset, limit, tail=tail)
    return {"repo": repo, "run_id": run_id, "job_id": job_id,
            "files": file_names, "offset": start, "limit": limit,
            "tail": tail, "next_offset": next_offset,
            "total_chars": len(combined), "returned_chars": len(cut),
            "truncated": truncated, "logs": cut}


def _github_get_workflow_run(repo, run_id, credential):
    run_id = _github_required_int(run_id, "run_id")
    run, _rate = _github_http(
        "GET", "/repos/" + repo + "/actions/runs/" + str(run_id), credential)
    jobs_data, _rate = _github_http(
        "GET", "/repos/" + repo + "/actions/runs/" + str(run_id)
        + "/jobs?per_page=" + str(GITHUB_MAX_LIST_ENTRIES), credential)
    jobs = []
    failed_jobs = []
    for job in jobs_data.get("jobs") or []:
        steps = []
        failed_steps = []
        for step in job.get("steps") or []:
            s_item = {"number": step.get("number"),
                      "name": step.get("name"),
                      "status": step.get("status"),
                      "conclusion": step.get("conclusion")}
            steps.append(s_item)
            if step.get("conclusion") in (
                    "failure", "timed_out", "cancelled"):
                failed_steps.append(step.get("name"))
        j_item = {"id": job.get("id"), "name": job.get("name"),
                  "status": job.get("status"),
                  "conclusion": job.get("conclusion"),
                  "started_at": job.get("started_at"),
                  "completed_at": job.get("completed_at"),
                  "url": job.get("html_url"),
                  "steps": steps}
        jobs.append(j_item)
        if job.get("conclusion") in (
                "failure", "timed_out", "cancelled"):
            failed_jobs.append({"id": job.get("id"),
                                "name": job.get("name"),
                                "conclusion": job.get("conclusion"),
                                "failed_steps": failed_steps})
    total_jobs = jobs_data.get("total_count")
    if total_jobs is None:
        total_jobs = len(jobs)
    return {"repo": repo, "run_id": run.get("id") or run_id,
            "name": run.get("name"),
            "head_branch": run.get("head_branch"),
            "head_sha": run.get("head_sha"),
            "status": run.get("status"),
            "conclusion": run.get("conclusion"),
            "event": run.get("event"),
            "run_attempt": run.get("run_attempt"),
            "created_at": run.get("created_at"),
            "updated_at": run.get("updated_at"),
            "url": run.get("html_url"),
            "total_jobs": total_jobs,
            "returned_jobs": min(len(jobs), GITHUB_MAX_LIST_ENTRIES),
            "truncated": len(jobs) > GITHUB_MAX_LIST_ENTRIES,
            "failed_jobs": failed_jobs,
            "jobs": jobs[:GITHUB_MAX_LIST_ENTRIES]}


def _github_get_commit_checks(repo, ref, credential):
    ref = _github_required_str(ref, "ref")
    qref = urllib.parse.quote(ref, safe="")
    runs, _rate = _github_http(
        "GET", "/repos/" + repo + "/commits/" + qref
        + "/check-runs?per_page=" + str(GITHUB_MAX_LIST_ENTRIES), credential)
    status, _rate = _github_http(
        "GET", "/repos/" + repo + "/commits/" + qref + "/status", credential)
    checks = []
    has_pending = False
    has_failure = False
    for run in runs.get("check_runs") or []:
        out = run.get("output") or {}
        summary = out.get("summary") or ""
        if len(summary) > 500:
            summary = summary[:500]
        st = run.get("status")
        conc = run.get("conclusion")
        if st != "completed":
            has_pending = True
        elif conc in ("failure", "timed_out", "cancelled",
                      "action_required", "startup_failure"):
            has_failure = True
        checks.append({"id": run.get("id"), "name": run.get("name"),
                       "status": st, "conclusion": conc,
                       "title": out.get("title"),
                       "summary": summary or None,
                       "started_at": run.get("started_at"),
                       "completed_at": run.get("completed_at"),
                       "url": run.get("html_url")})
    commit_state = status.get("state")
    if checks:
        if has_pending:
            overall = "pending"
        elif has_failure:
            overall = "failure"
        else:
            overall = "success"
    else:
        overall = commit_state or "none"
    total = len(checks)
    return {"repo": repo, "ref": ref,
            "state": commit_state,
            "overall_conclusion": overall,
            "total_checks": total,
            "returned_checks": min(total, GITHUB_MAX_LIST_ENTRIES),
            "truncated": total > GITHUB_MAX_LIST_ENTRIES,
            "checks": checks[:GITHUB_MAX_LIST_ENTRIES]}


def _github_apply_patch(repo, branch, path, message, expected_head_sha,
                        edits, credential):
    branch = _github_check_write_branch(branch)
    path = _github_required_str(path, "path")
    _github_check_path_writable(path)
    message = _github_required_str(message, "message")
    expected_head_sha = _github_required_str(
        expected_head_sha, "expected_head_sha")
    if not re.fullmatch(r"[0-9a-f]{40}", expected_head_sha):
        raise PlatformError("expected_head_sha 必须是完整 40 位 SHA")
    if not isinstance(edits, list) or not edits:
        raise PlatformError("edits 必须是非空数组")
    if len(edits) > GITHUB_PATCH_MAX_EDITS:
        raise PlatformError(
            "单次补丁编辑数上限 " + str(GITHUB_PATCH_MAX_EDITS)
            + " 条，本次 " + str(len(edits)) + " 条，已拒绝",
            400, "github_patch_too_many_edits")
    validated = []
    patch_bytes = 0
    for idx, item in enumerate(edits):
        if not isinstance(item, dict):
            raise PlatformError("edits 每一项必须是对象")
        has_text = "old_text" in item and item.get("old_text") is not None
        has_lines = ("start_line" in item and item.get("start_line") is not None) or (
            "end_line" in item and item.get("end_line") is not None)
        if has_text and has_lines:
            raise PlatformError("edits[" + str(idx) + "] 不能同时指定 old_text 与行号")
        if not has_text and not has_lines:
            raise PlatformError("edits[" + str(idx) + "] 必须指定 old_text 或 start_line/end_line")
        new_text = item.get("new_text")
        if not isinstance(new_text, str):
            raise PlatformError("edits[" + str(idx) + "].new_text 必须是字符串")
        if has_text:
            old_text = item.get("old_text")
            if not isinstance(old_text, str) or not old_text:
                raise PlatformError("edits[" + str(idx) + "].old_text 必须是非空字符串")
            replace_all = item.get("replace_all", False)
            if not isinstance(replace_all, bool):
                raise PlatformError("edits[" + str(idx) + "].replace_all 必须是布尔值")
            patch_bytes += len(old_text.encode("utf-8")) + len(new_text.encode("utf-8"))
            validated.append(("text", old_text, new_text, replace_all))
        else:
            start_line = item.get("start_line")
            end_line = item.get("end_line")
            if (isinstance(start_line, bool) or not isinstance(start_line, int)
                    or start_line < 1):
                raise PlatformError("edits[" + str(idx) + "].start_line 必须是正整数")
            if (isinstance(end_line, bool) or not isinstance(end_line, int)
                    or end_line < start_line - 1):
                raise PlatformError("edits[" + str(idx) + "].end_line 必须 >= start_line - 1")
            patch_bytes += len(new_text.encode("utf-8"))
            validated.append(("lines", start_line, end_line, new_text))
    if patch_bytes > GITHUB_COMMIT_MAX_TOTAL_BYTES:
        raise PlatformError(
            "单次补丁总字节上限 " + str(GITHUB_COMMIT_MAX_TOTAL_BYTES)
            + "，本次 " + str(patch_bytes) + "，已拒绝",
            400, "github_commit_too_large")
    try:
        ref_data, _rate = _github_http(
            "GET", "/repos/" + repo + "/git/ref/heads/"
            + urllib.parse.quote(branch, safe="/"), credential)
    except PlatformError as exc:
        if _github_is_404(exc):
            raise PlatformError("目标分支不存在或无法解析：" + branch, 404,
                          "github_branch_not_found")
        raise
    base_commit_sha = ((ref_data.get("object") or {}).get("sha")
                       if isinstance(ref_data, dict) else None)
    if not base_commit_sha:
        raise PlatformError("目标分支不存在或无法解析：" + branch, 404,
                      "github_branch_not_found")
    if base_commit_sha != expected_head_sha:
        raise PlatformError(
            "乐观锁冲突：远端当前头 " + base_commit_sha
            + " 与 expected_head_sha " + expected_head_sha
            + " 不一致，已拒绝（请先重新读取最新状态）",
            409, "github_head_mismatch")
    original_text, _meta = _github_fetch_file_text(
        repo, path, base_commit_sha, credential)
    text = original_text
    for idx, spec in enumerate(validated):
        kind = spec[0]
        if kind == "text":
            _, old_text, new_text, replace_all = spec
            count = text.count(old_text)
            if count == 0:
                raise PlatformError(
                    "第 " + str(idx + 1) + " 条编辑未找到匹配文本",
                    400, "github_patch_no_match")
            if not replace_all and count > 1:
                raise PlatformError(
                    "第 " + str(idx + 1) + " 条编辑匹配到 " + str(count)
                    + " 处，请提供更多上下文或设 replace_all=true",
                    409, "github_patch_ambiguous")
            if replace_all:
                text = text.replace(old_text, new_text)
            else:
                text = text.replace(old_text, new_text, 1)
        else:
            _, start_line, end_line, new_text = spec
            lines = text.splitlines(keepends=True)
            total_lines = len(lines)
            if end_line == start_line - 1:
                if start_line > total_lines + 1:
                    raise PlatformError(
                        "第 " + str(idx + 1) + " 条编辑插入行号越界（总行数 "
                        + str(total_lines) + "）",
                        400, "github_patch_line_out_of_range")
            else:
                if start_line > total_lines or end_line > total_lines:
                    raise PlatformError(
                        "第 " + str(idx + 1) + " 条编辑行号越界（"
                        + str(start_line) + ".." + str(end_line)
                        + "，总行数 " + str(total_lines) + "）",
                        400, "github_patch_line_out_of_range")
            if new_text == "":
                rep_lines = []
            else:
                rep = new_text
                if (not rep.endswith(("\n", "\r"))
                        and (end_line < total_lines
                             or (lines and lines[-1].endswith("\n")))):
                    rep += "\n"
                if (end_line == start_line - 1
                        and start_line == total_lines + 1
                        and lines and not lines[-1].endswith(("\n", "\r"))):
                    lines[-1] += "\n"
                rep_lines = rep.splitlines(keepends=True)
            lines[start_line - 1:end_line] = rep_lines
            text = "".join(lines)
    if text == original_text:
        raise PlatformError("应用补丁后文件内容无变化，已拒绝空提交",
                      400, "github_patch_noop")
    old_raw = original_text.encode("utf-8")
    new_raw = text.encode("utf-8")
    if len(new_raw) > GITHUB_STAGE_MAX_FILE_BYTES:
        raise PlatformError(
            "应用补丁后文件超过上限 " + str(GITHUB_STAGE_MAX_FILE_BYTES)
            + " 字节，已拒绝", 400, "github_patch_result_too_large")
    base_commit, _rate = _github_http(
        "GET", "/repos/" + repo + "/git/commits/" + base_commit_sha,
        credential)
    base_tree_sha = (base_commit.get("tree") or {}).get("sha")
    blob, _rate = _github_http(
        "POST", "/repos/" + repo + "/git/blobs", credential,
        {"content": base64.b64encode(new_raw).decode("ascii"),
         "encoding": "base64"})
    new_tree, _rate = _github_http(
        "POST", "/repos/" + repo + "/git/trees", credential,
        {"base_tree": base_tree_sha,
         "tree": [{"path": path, "mode": "100644", "type": "blob",
                   "sha": blob.get("sha")}]})
    new_commit, _rate = _github_http(
        "POST", "/repos/" + repo + "/git/commits", credential,
        {"message": message, "tree": new_tree.get("sha"),
         "parents": [base_commit_sha]})
    _github_http(
        "PATCH", "/repos/" + repo + "/git/refs/heads/"
        + urllib.parse.quote(branch, safe="/"), credential,
        {"sha": new_commit.get("sha")})
    return {"repo": repo, "branch": branch, "path": path,
            "commit": new_commit.get("sha"),
            "edits_applied": len(validated),
            "old_bytes": len(old_raw), "new_bytes": len(new_raw),
            "old_lines": len(original_text.splitlines()),
            "new_lines": len(text.splitlines()),
            "total_bytes": len(new_raw)}


def _github_list_commits(repo, ref, path, credential):
    params = {"per_page": str(GITHUB_MAX_LIST_ENTRIES)}
    ref = _github_optional_str(ref, "ref")
    if ref:
        params["sha"] = ref
    path = _github_optional_str(path, "path")
    if path:
        params["path"] = path
    data, _rate = _github_http(
        "GET", "/repos/" + repo + "/commits?"
        + urllib.parse.urlencode(params), credential)
    items = []
    for item in data or []:
        commit = item.get("commit") or {}
        author = commit.get("author") or {}
        items.append({
            "sha": item.get("sha"),
            "message": (commit.get("message") or "").split("\n")[0][:200],
            "author": author.get("name"),
            "author_login": (item.get("author") or {}).get("login"),
            "date": author.get("date"),
            "url": item.get("html_url")})
    return {"repo": repo, "ref": ref, "path": path,
            "returned": len(items),
            "truncated": len(items) >= GITHUB_MAX_LIST_ENTRIES,
            "commits": items}


def _github_get_commit(repo, sha, credential):
    sha = _github_required_str(sha, "sha")
    data, _rate = _github_http(
        "GET", "/repos/" + repo + "/commits/"
        + urllib.parse.quote(sha, safe=""), credential)
    commit = data.get("commit") or {}
    author = commit.get("author") or {}
    message = commit.get("message") or ""
    cut, truncated = _github_truncate(message)
    files = []
    for item in data.get("files") or []:
        files.append({"filename": item.get("filename"),
                      "status": item.get("status"),
                      "additions": item.get("additions"),
                      "deletions": item.get("deletions"),
                      "changes": item.get("changes")})
    return {"repo": repo, "sha": data.get("sha"),
            "message": cut, "message_truncated": truncated,
            "author": author.get("name"),
            "author_login": (data.get("author") or {}).get("login"),
            "date": author.get("date"),
            "stats": data.get("stats"),
            "parents": [p.get("sha") for p in data.get("parents") or []],
            "total_files": len(files),
            "returned_files": min(len(files), GITHUB_MAX_LIST_ENTRIES),
            "files_truncated": len(files) > GITHUB_MAX_LIST_ENTRIES,
            "files": files[:GITHUB_MAX_LIST_ENTRIES],
            "url": data.get("html_url")}


def _github_list_prs(repo, state, credential):
    if state is None:
        state = "open"
    state = _github_check_state(state)
    data, _rate = _github_http(
        "GET", "/repos/" + repo + "/pulls?state=" + state
        + "&per_page=" + str(GITHUB_MAX_LIST_ENTRIES), credential)
    items = []
    for pr in data or []:
        items.append({"number": pr.get("number"),
                      "title": pr.get("title"),
                      "state": pr.get("state"), "draft": pr.get("draft"),
                      "user": (pr.get("user") or {}).get("login"),
                      "head": (pr.get("head") or {}).get("ref"),
                      "head_sha": (pr.get("head") or {}).get("sha"),
                      "base": (pr.get("base") or {}).get("ref"),
                      "created_at": pr.get("created_at"),
                      "updated_at": pr.get("updated_at"),
                      "url": pr.get("html_url")})
    return {"repo": repo, "state": state,
            "returned": len(items),
            "truncated": len(items) >= GITHUB_MAX_LIST_ENTRIES,
            "pull_requests": items}


def _github_get_pr(repo, pr_number, credential):
    pr_number = _github_required_int(pr_number, "pr_number")
    data, _rate = _github_http(
        "GET", "/repos/" + repo + "/pulls/" + str(pr_number), credential)
    files_data, _rate = _github_http(
        "GET", "/repos/" + repo + "/pulls/" + str(pr_number)
        + "/files?per_page=" + str(GITHUB_MAX_LIST_ENTRIES), credential)
    body = data.get("body") or ""
    cut, truncated = _github_truncate(body)
    files = []
    for item in files_data or []:
        files.append({"filename": item.get("filename"),
                      "status": item.get("status"),
                      "additions": item.get("additions"),
                      "deletions": item.get("deletions"),
                      "changes": item.get("changes")})
    return {"repo": repo, "number": data.get("number"),
            "title": data.get("title"), "state": data.get("state"),
            "draft": data.get("draft"), "merged": data.get("merged"),
            "mergeable": data.get("mergeable"),
            "user": (data.get("user") or {}).get("login"),
            "head": (data.get("head") or {}).get("ref"),
            "head_sha": (data.get("head") or {}).get("sha"),
            "base": (data.get("base") or {}).get("ref"),
            "body": cut, "body_truncated": truncated,
            "additions": data.get("additions"),
            "deletions": data.get("deletions"),
            "changed_files": data.get("changed_files"),
            "total_files": len(files),
            "returned_files": min(len(files), GITHUB_MAX_LIST_ENTRIES),
            "files_truncated": len(files) > GITHUB_MAX_LIST_ENTRIES,
            "files": files[:GITHUB_MAX_LIST_ENTRIES],
            "created_at": data.get("created_at"),
            "updated_at": data.get("updated_at"),
            "url": data.get("html_url")}


_CI_PASS_CONCLUSIONS = frozenset(("success", "neutral", "skipped"))
_CI_FAIL_CONCLUSIONS = frozenset((
    "failure", "timed_out", "cancelled", "action_required", "startup_failure",
))
_CI_PENDING_STATUSES = frozenset((
    "queued", "in_progress", "pending", "waiting", "requested",
))
_COMPOSITE_COMMENT_PREVIEW_CHARS = 300
_COMPOSITE_MAX_RECENT_COMMENTS = 20
_COMPOSITE_DEFAULT_MERGED_LIMIT = 5
_COMPOSITE_MAX_MERGED_LIMIT = 20
_WORK_CONTEXT_DEFAULT_EVENT_LIMIT = 10
_WORK_CONTEXT_MAX_EVENT_LIMIT = 20


def _summarize_ci_checks(items, commit_state=None):
    counts = {"total": len(items), "passed": 0, "failed": 0,
              "pending": 0, "other": 0}
    for item in items:
        st = (item.get("status") or "").lower()
        conc = (item.get("conclusion") or "").lower()
        if st in _CI_PENDING_STATUSES or (st and st != "completed"):
            counts["pending"] += 1
        elif conc in _CI_FAIL_CONCLUSIONS:
            counts["failed"] += 1
        elif conc in _CI_PASS_CONCLUSIONS:
            counts["passed"] += 1
        else:
            counts["other"] += 1
    if counts["pending"] > 0:
        conclusion = "pending"
    elif counts["failed"] > 0:
        conclusion = "failure"
    elif counts["total"] > 0 and counts["passed"] == counts["total"]:
        conclusion = "success"
    elif counts["total"] > 0:
        conclusion = "unknown"
    else:
        cs = (commit_state or "").lower()
        if cs == "success":
            conclusion = "success"
        elif cs in ("failure", "error"):
            conclusion = "failure"
        elif cs == "pending":
            conclusion = "pending"
        else:
            conclusion = "unknown"
    return conclusion, counts


def _github_check_pr(repo, pr_number, credential):
    """Read-only composite PR check: get_pr + get_pr_checks (403->workflow-runs) + list_pr_comments."""
    pr_number = _github_required_int(pr_number, "pr_number")
    pr = _github_get_pr(repo, pr_number, credential)
    head_sha = pr.get("head_sha")
    head_branch = pr.get("head")

    checks_source = "check_runs"
    checks_degraded = False
    degraded_reason = None
    commit_state = None
    check_items = []
    total_checks = 0
    checks_truncated = False

    try:
        pr_checks = _github_get_pr_checks(repo, pr_number, credential)
        commit_state = pr_checks.get("state")
        check_items = list(pr_checks.get("checks") or [])
        total_checks = int(pr_checks.get("total_checks") or len(check_items))
        checks_truncated = bool(pr_checks.get("truncated"))
        if not head_sha:
            head_sha = pr_checks.get("head_sha")
    except PlatformError as exc:
        if not _github_is_403(exc):
            raise
        checks_degraded = True
        degraded_reason = "check_runs_403_fallback_to_workflow_runs"
        try:
            wf = _github_list_workflow_runs(
                repo, head_branch, None, credential)
            checks_source = "workflow_runs"
            all_runs = wf.get("runs") or []
            matched = ([r for r in all_runs if r.get("head_sha") == head_sha]
                       if head_sha else list(all_runs))
            check_items = [{
                "id": r.get("id"),
                "name": r.get("name"),
                "status": r.get("status"),
                "conclusion": r.get("conclusion"),
                "event": r.get("event"),
                "head_sha": r.get("head_sha"),
                "created_at": r.get("created_at"),
                "url": r.get("url"),
            } for r in matched]
            total_checks = len(check_items)
            checks_truncated = bool(wf.get("truncated"))
        except PlatformError as wf_exc:
            if not _github_is_403(wf_exc):
                raise
            checks_source = "unavailable"
            degraded_reason = "check_runs_and_workflow_runs_403"
            check_items = []
            total_checks = 0
            checks_truncated = False

    ci_conclusion, ci_counts = _summarize_ci_checks(check_items, commit_state)

    comments_data = _github_list_pr_comments(repo, pr_number, credential)
    combined = []
    participants = set()
    for kind, key in (("review", "review_comments"),
                      ("issue", "issue_comments")):
        for item in comments_data.get(key) or []:
            user = item.get("user")
            if user:
                participants.add(user)
            body = item.get("body") or ""
            preview = (body[:_COMPOSITE_COMMENT_PREVIEW_CHARS] + "..."
                       if len(body) > _COMPOSITE_COMMENT_PREVIEW_CHARS
                       else body)
            entry = {
                "kind": kind,
                "id": item.get("id"),
                "user": user,
                "body_preview": preview,
                "created_at": item.get("created_at"),
                "url": item.get("url"),
            }
            if kind == "review":
                entry["path"] = item.get("path")
                entry["line"] = item.get("line")
            combined.append(entry)
    combined.sort(key=lambda c: c.get("created_at") or "", reverse=True)
    recent_comments = combined[:_COMPOSITE_MAX_RECENT_COMMENTS]

    pr_state = pr.get("state")
    merged = bool(pr.get("merged"))
    draft = bool(pr.get("draft"))
    mergeable = pr.get("mergeable")
    blockers = []
    if merged:
        blockers.append("already_merged")
    elif pr_state != "open":
        blockers.append("pr_not_open")
    if draft:
        blockers.append("draft")
    if mergeable is False:
        blockers.append("merge_conflict")
    elif mergeable is None and not merged and pr_state == "open":
        blockers.append("mergeable_unknown")
    if ci_conclusion == "failure":
        blockers.append("ci_failure")
    elif ci_conclusion == "pending":
        blockers.append("ci_pending")
    elif ci_conclusion != "success":
        blockers.append("ci_unknown")
    ready = (pr_state == "open" and not merged and not draft
             and mergeable is True and ci_conclusion == "success")

    total_review = int(comments_data.get("total_review_comments") or 0)
    total_issue = int(comments_data.get("total_issue_comments") or 0)

    return {
        "repo": repo,
        "pr_number": pr_number,
        "pr": {
            "number": pr.get("number"),
            "title": pr.get("title"),
            "state": pr_state,
            "draft": draft,
            "merged": merged,
            "mergeable": mergeable,
            "user": pr.get("user"),
            "head": head_branch,
            "head_sha": head_sha,
            "base": pr.get("base"),
            "additions": pr.get("additions"),
            "deletions": pr.get("deletions"),
            "changed_files": pr.get("changed_files"),
            "created_at": pr.get("created_at"),
            "updated_at": pr.get("updated_at"),
            "url": pr.get("url"),
        },
        "checks": {
            "source": checks_source,
            "degraded": checks_degraded,
            "degraded_reason": degraded_reason,
            "head_sha": head_sha,
            "commit_status": commit_state,
            "conclusion": ci_conclusion,
            "summary": ci_counts,
            "total": total_checks,
            "returned": len(check_items),
            "truncated": checks_truncated,
            "items": check_items,
        },
        "comments": {
            "total": total_review + total_issue,
            "total_review_comments": total_review,
            "total_issue_comments": total_issue,
            "review_truncated": bool(comments_data.get("review_truncated")),
            "issue_truncated": bool(comments_data.get("issue_truncated")),
            "participants": sorted(participants),
            "recent": recent_comments,
        },
        "merge_readiness": {
            "ready": ready,
            "state": pr_state,
            "merged": merged,
            "draft": draft,
            "mergeable": mergeable,
            "ci_conclusion": ci_conclusion,
            "blockers": blockers,
        },
    }


def _github_shape_issue(item):
    return {"number": item.get("number"), "title": item.get("title"),
            "state": item.get("state"),
            "user": (item.get("user") or {}).get("login"),
            "labels": [label.get("name")
                       for label in item.get("labels") or []
                       if isinstance(label, dict)],
            "assignees": [(a or {}).get("login")
                          for a in item.get("assignees") or []],
            "comments": item.get("comments"),
            "created_at": item.get("created_at"),
            "updated_at": item.get("updated_at"),
            "url": item.get("html_url")}


def _github_list_issues(repo, state, credential):
    if state is None:
        state = "open"
    state = _github_check_state(state)
    data, _rate = _github_http(
        "GET", "/repos/" + repo + "/issues?state=" + state
        + "&per_page=" + str(GITHUB_MAX_LIST_ENTRIES), credential)
    items = []
    pr_filtered = 0
    for item in data or []:
        if item.get("pull_request"):
            pr_filtered += 1
            continue
        items.append(_github_shape_issue(item))
    return {"repo": repo, "state": state,
            "returned": len(items),
            "pull_requests_filtered": pr_filtered,
            "truncated": len(data or []) >= GITHUB_MAX_LIST_ENTRIES,
            "issues": items}


def _github_get_issue(repo, number, credential):
    number = _github_required_int(number, "number")
    data, _rate = _github_http(
        "GET", "/repos/" + repo + "/issues/" + str(number), credential)
    body = data.get("body") or ""
    cut, truncated = _github_truncate(body)
    result = _github_shape_issue(data)
    result["repo"] = repo
    result["body"] = cut
    result["body_truncated"] = truncated
    result["is_pull_request"] = bool(data.get("pull_request"))
    result["milestone"] = (data.get("milestone") or {}).get("title")
    return result


def _github_comment_issue(repo, number, body, credential):
    number = _github_required_int(number, "number")
    body = _github_required_str(body, "body")
    data, _rate = _github_http(
        "POST", "/repos/" + repo + "/issues/" + str(number)
        + "/comments", credential, {"body": body})
    return {"repo": repo, "number": number,
            "comment_id": data.get("id"), "url": data.get("html_url"),
            "created_at": data.get("created_at")}


def _github_create_issue(repo, title, body, labels, credential):
    title = _github_required_str(title, "title")
    if body is None:
        body = ""
    if not isinstance(body, str):
        raise PlatformError("body 必须是字符串")
    payload = {"title": title, "body": body}
    if labels is not None:
        if (not isinstance(labels, list) or len(labels) > 20
                or any(not isinstance(x, str) or not x.strip()
                       for x in labels)):
            raise PlatformError("labels 必须是字符串数组（最多 20 个）")
        payload["labels"] = [x.strip() for x in labels]
    data, _rate = _github_http(
        "POST", "/repos/" + repo + "/issues", credential, payload)
    return {"repo": repo, "number": data.get("number"),
            "title": data.get("title"), "state": data.get("state"),
            "url": data.get("html_url")}


def _github_stage_sweep(now):
    expired = [key for key, rec in _GITHUB_STAGED.items()
               if now - rec["updated"] > GITHUB_STAGE_TTL_SECONDS]
    for key in expired:
        del _GITHUB_STAGED[key]


def _github_stage_total_bytes():
    return sum(len(chunk) for rec in _GITHUB_STAGED.values()
               for chunk in rec["chunks"].values())


def _github_stage_chunk(agent_id, repo, upload_id, path, index,
                        total_chunks, file_sha256, chunk_base64):
    upload_id = _github_required_str(upload_id, "upload_id")
    if not re.fullmatch(r"[A-Za-z0-9_-]{8,64}", upload_id):
        raise PlatformError("upload_id 只许 8-64 位字母、数字、下划线、连字符",
                      400, "github_stage_upload_id_invalid")
    path = _github_required_str(path, "path")
    _github_check_path_writable(path)
    if isinstance(index, bool) or not isinstance(index, int) or index < 0:
        raise PlatformError("index 必须是非负整数")
    if (isinstance(total_chunks, bool)
            or not isinstance(total_chunks, int)
            or not 1 <= total_chunks <= GITHUB_STAGE_MAX_CHUNKS):
        raise PlatformError("total_chunks 必须在 1.."
                      + str(GITHUB_STAGE_MAX_CHUNKS) + " 之间")
    if index >= total_chunks:
        raise PlatformError("index 必须小于 total_chunks")
    file_sha256 = _github_required_str(file_sha256, "file_sha256")
    if not re.fullmatch(r"[0-9a-f]{64}", file_sha256):
        raise PlatformError("file_sha256 必须是 64 位小写十六进制 SHA-256")
    if not isinstance(chunk_base64, str) or not chunk_base64.strip():
        raise PlatformError("chunk_base64 不能为空")
    try:
        raw = base64.b64decode("".join(chunk_base64.split()),
                               validate=True)
    except (ValueError, TypeError):
        raise PlatformError("chunk_base64 不是合法 base64", 400,
                      "github_stage_chunk_bad_base64")
    if len(raw) > GITHUB_STAGE_CHUNK_MAX_BYTES:
        raise PlatformError(
            "单片上限 " + str(GITHUB_STAGE_CHUNK_MAX_BYTES)
            + " 字节，本片 " + str(len(raw)) + " 字节，已拒绝",
            400, "github_stage_chunk_too_large")
    now = time.time()
    key = (agent_id, upload_id)
    with _GITHUB_STAGE_LOCK:
        _github_stage_sweep(now)
        rec = _GITHUB_STAGED.get(key)
        if rec is None:
            if (_github_stage_total_bytes() + len(raw)
                    > GITHUB_STAGE_MAX_TOTAL_BYTES):
                raise PlatformError("分片暂存总容量已满，已拒绝", 503,
                              "github_stage_store_full")
            rec = {"repo": repo, "path": path,
                   "file_sha256": file_sha256,
                   "total_chunks": total_chunks, "chunks": {},
                   "created": now, "updated": now}
            _GITHUB_STAGED[key] = rec
        else:
            if (rec["repo"] != repo or rec["path"] != path
                    or rec["file_sha256"] != file_sha256
                    or rec["total_chunks"] != total_chunks):
                raise PlatformError(
                    "同一 upload_id 的 repo/path/file_sha256/"
                    "total_chunks 必须与首片一致", 409,
                    "github_stage_conflict")
            old = rec["chunks"].get(index)
            if old is not None and old != raw:
                raise PlatformError(
                    "分片 " + str(index) + " 已暂存且内容不同",
                    409, "github_stage_chunk_conflict")
            if old is None and (
                    _github_stage_total_bytes() + len(raw)
                    > GITHUB_STAGE_MAX_TOTAL_BYTES):
                raise PlatformError("分片暂存总容量已满，已拒绝", 503,
                              "github_stage_store_full")
        rec["chunks"][index] = raw
        rec["updated"] = now
        received = len(rec["chunks"])
        staged = sum(len(c) for c in rec["chunks"].values())
    return {"repo": repo, "upload_id": upload_id, "path": path,
            "received_chunks": received, "total_chunks": total_chunks,
            "staged_bytes": staged, "complete": received == total_chunks}


def _github_commit_staged(agent_id, repo, upload_id, branch, message,
                          expected_head_sha, credential):
    branch = _github_check_write_branch(branch)
    message = _github_required_str(message, "message")
    expected_head_sha = _github_required_str(
        expected_head_sha, "expected_head_sha")
    if not re.fullmatch(r"[0-9a-f]{40}", expected_head_sha):
        raise PlatformError("expected_head_sha 必须是完整 40 位 SHA")
    upload_id = _github_required_str(upload_id, "upload_id")
    key = (agent_id, upload_id)
    with _GITHUB_STAGE_LOCK:
        _github_stage_sweep(time.time())
        rec = _GITHUB_STAGED.get(key)
        if rec is None:
            raise PlatformError("分片暂存不存在或已过期：" + upload_id, 404,
                          "github_stage_not_found")
        if rec["repo"] != repo:
            raise PlatformError("暂存的仓库与本次调用不一致", 409,
                          "github_stage_conflict")
        missing = [i for i in range(rec["total_chunks"])
                   if i not in rec["chunks"]]
        if missing:
            raise PlatformError(
                "分片未收齐，缺片序号："
                + ",".join(str(i) for i in missing[:20]), 400,
                "github_stage_incomplete")
        raw = b"".join(rec["chunks"][i]
                       for i in range(rec["total_chunks"]))
        path = rec["path"]
        declared = rec["file_sha256"]
        total_chunks = rec["total_chunks"]
    if len(raw) > GITHUB_STAGE_MAX_FILE_BYTES:
        raise PlatformError(
            "组装文件超过上限 " + str(GITHUB_STAGE_MAX_FILE_BYTES)
            + " 字节，已拒绝", 400, "github_stage_file_too_large")
    digest = hashlib.sha256(raw).hexdigest()
    if digest != declared:
        with _GITHUB_STAGE_LOCK:
            _GITHUB_STAGED.pop(key, None)
        raise PlatformError(
            "组装后 SHA-256 与声明不一致（声明 " + declared
            + "，实际 " + digest + "），暂存已丢弃", 400,
            "github_stage_sha_mismatch")
    _github_check_path_writable(path)
    ref_data, _rate = _github_http(
        "GET", "/repos/" + repo + "/git/ref/heads/"
        + urllib.parse.quote(branch, safe="/"), credential)
    base_commit_sha = (ref_data.get("object") or {}).get("sha")
    if not base_commit_sha:
        raise PlatformError("目标分支不存在或无法解析：" + branch, 404,
                      "github_branch_not_found")
    if base_commit_sha != expected_head_sha:
        raise PlatformError(
            "乐观锁冲突：远端当前头 " + base_commit_sha
            + " 与 expected_head_sha " + expected_head_sha
            + " 不一致，已拒绝（请先重新读取最新状态）",
            409, "github_head_mismatch")
    base_commit, _rate = _github_http(
        "GET", "/repos/" + repo + "/git/commits/" + base_commit_sha,
        credential)
    base_tree_sha = (base_commit.get("tree") or {}).get("sha")
    blob, _rate = _github_http(
        "POST", "/repos/" + repo + "/git/blobs", credential,
        {"content": base64.b64encode(raw).decode("ascii"),
         "encoding": "base64"})
    new_tree, _rate = _github_http(
        "POST", "/repos/" + repo + "/git/trees", credential,
        {"base_tree": base_tree_sha,
         "tree": [{"path": path, "mode": "100644", "type": "blob",
                   "sha": blob.get("sha")}]})
    new_commit, _rate = _github_http(
        "POST", "/repos/" + repo + "/git/commits", credential,
        {"message": message, "tree": new_tree.get("sha"),
         "parents": [base_commit_sha]})
    _github_http(
        "PATCH", "/repos/" + repo + "/git/refs/heads/"
        + urllib.parse.quote(branch, safe="/"), credential,
        {"sha": new_commit.get("sha")})
    with _GITHUB_STAGE_LOCK:
        _GITHUB_STAGED.pop(key, None)
    return {"repo": repo, "branch": branch,
            "commit": new_commit.get("sha"), "path": path,
            "total_bytes": len(raw), "sha256": digest,
            "chunks": total_chunks}


def _github_get_ci_status(repo, commit, credential):
    """Aggregate Actions runs/jobs and commit statuses without Checks API.

    Each upstream is isolated: a 403 or transient failure yields partial
    results and an explicit missing entry rather than a fabricated success.
    Runs, jobs and commit statuses are fully paginated; a cut-short list is reported
    as truncated and the conclusion is downgraded to unknown, never success.
    A run or job whose status is not "completed" is still in flight: its
    conclusion is null, so conclusion-only math would miss it and the
    combined commit state could wrongly report success. In-flight status
    therefore forces pending before any success is considered.
    """
    commit = _github_required_str(commit, "commit")
    if not re.fullmatch(r"[0-9a-fA-F]{40}", commit):
        raise PlatformError("commit 必须是完整 40 位 SHA", 400, "github_commit_invalid")
    result = {"repo": repo, "commit": commit, "conclusion": "unknown",
              "runs": [], "jobs": [], "statuses": [], "missing": [],
              "errors": [], "partial": False, "truncated": False}

    def record_missing(source, exc):
        result["missing"].append(source)
        result["errors"].append({"source": source, "message": exc.message,
                                 "upstream_status": getattr(exc, "upstream_status", None)})
        result["partial"] = True

    def fetch_pages(path, key, source):
        """Fetch every page of a GitHub list endpoint.

        Stops when the collected count reaches total_count, or when a page
        returns fewer than per_page items and total_count is absent. A page
        failure records the source as missing and marks the result truncated,
        so the conclusion can never claim full success.
        """
        items, page = [], 1
        while page <= 100:
            sep = "&" if "?" in path else "?"
            try:
                data, _rate = _github_http(
                    "GET", path + sep + "page=" + str(page), credential)
            except PlatformError as exc:
                record_missing(source, exc)
                result["truncated"] = True
                return items
            batch = ((data.get(key) or []) if isinstance(data, dict) else [])
            items.extend(batch)
            total = data.get("total_count") if isinstance(data, dict) else None
            if total is not None and len(items) >= total:
                return items
            if not batch:
                if total is not None and len(items) < total:
                    result["truncated"] = True
                    if source not in result["missing"]:
                        result["missing"].append(source)
                        result["partial"] = True
                return items
            if total is None and len(batch) < 100:
                return items
            page += 1
        result["truncated"] = True
        if source not in result["missing"]:
            result["missing"].append(source)
            result["partial"] = True
        return items

    runs_path = ("/repos/" + repo + "/actions/runs?head_sha="
                 + urllib.parse.quote(commit, safe="") + "&per_page=100")
    raw_runs = fetch_pages(runs_path, "workflow_runs", "actions_workflow_runs")
    for run in raw_runs:
        if run.get("head_sha") not in (None, commit):
            continue
        result["runs"].append({"id": run.get("id"), "name": run.get("name"),
            "status": run.get("status"), "conclusion": run.get("conclusion"),
            "head_sha": run.get("head_sha"),
            "url": run.get("html_url") or run.get("url"),
            "event": run.get("event"), "created_at": run.get("created_at"),
            "updated_at": run.get("updated_at")})
    for run in result["runs"]:
        run_id = run.get("id")
        if not isinstance(run_id, int):
            continue
        jobs_path = ("/repos/" + repo + "/actions/runs/"
                     + str(run_id) + "/jobs?per_page=100")
        raw_jobs = fetch_pages(jobs_path, "jobs", "actions_jobs")
        for job in raw_jobs:
            result["jobs"].append({"id": job.get("id"), "run_id": run_id,
                "name": job.get("name"), "status": job.get("status"),
                "conclusion": job.get("conclusion"),
                "url": job.get("html_url") or job.get("url"),
                "started_at": job.get("started_at"),
                "completed_at": job.get("completed_at")})

    # Commit statuses paginate like runs/jobs: the combined-status
    # response carries total_count and a per-page statuses list, so a
    # single request would silently drop contexts beyond page one and
    # could report success over an unseen failure. Page failure marks
    # the source missing and the result truncated (never success).
    combined_state = ""
    statuses_path = ("/repos/" + repo + "/commits/" + commit
                     + "/status?per_page=100")
    page = 1
    while page <= 100:
        try:
            status_data, _rate = _github_http(
                "GET", statuses_path + "&page=" + str(page), credential)
        except PlatformError as exc:
            record_missing("commit_statuses", exc)
            result["truncated"] = True
            break
        if page == 1 and isinstance(status_data, dict):
            combined_state = (status_data.get("state") or "").lower()
        batch = ((status_data.get("statuses") or [])
                 if isinstance(status_data, dict) else [])
        for status in batch:
            result["statuses"].append({"context": status.get("context"),
                "state": status.get("state"), "description": status.get("description"),
                "target_url": status.get("target_url"),
                "created_at": status.get("created_at"),
                "updated_at": status.get("updated_at")})
        total = (status_data.get("total_count")
                 if isinstance(status_data, dict) else None)
        if total is not None and len(result["statuses"]) >= total:
            break
        if not batch:
            if total is not None and len(result["statuses"]) < total:
                result["truncated"] = True
                if "commit_statuses" not in result["missing"]:
                    result["missing"].append("commit_statuses")
                    result["partial"] = True
            break
        if total is None and len(batch) < 100:
            break
        page += 1
    else:
        result["truncated"] = True
        if "commit_statuses" not in result["missing"]:
            result["missing"].append("commit_statuses")
            result["partial"] = True

    values = ([(j.get("conclusion") or "").lower() for j in result["jobs"]]
              + [(r.get("conclusion") or "").lower() for r in result["runs"]]
              + [(s.get("state") or "").lower() for s in result["statuses"]])
    active = ([(r.get("status") or "").lower() for r in result["runs"]]
              + [(j.get("status") or "").lower() for j in result["jobs"]])
    in_flight = any(s and s != "completed" for s in active)
    complete = not result["missing"] and not result["truncated"]
    if any(x in _CI_FAIL_CONCLUSIONS or x in ("failure", "error") for x in values):
        result["conclusion"] = "failure"
    elif in_flight:
        result["conclusion"] = "pending"
    elif any(x in _CI_PENDING_STATUSES or x in ("pending", "queued", "in_progress") for x in values):
        result["conclusion"] = "pending"
    elif values and all(x in _CI_PASS_CONCLUSIONS or x == "success" for x in values):
        result["conclusion"] = "success" if complete else "unknown"
    elif combined_state == "success" and complete:
        result["conclusion"] = "success"
    elif combined_state in ("failure", "error"):
        result["conclusion"] = "failure"
    elif combined_state == "pending":
        result["conclusion"] = "pending"
    return result


def _github_dispatch(agent_id, name, a, store=None, agent=None):
    # Every call is audited exactly once, success or failure (server
    # log, platform pattern). The whitelist and the fail-closed
    # credential check run before any network traffic; write tools
    # additionally require the global write circuit breaker.
    # store is optional for direct test callers; the MCP service
    # passes it so github_open_pr can honor idempotency_key (P0-2 G3).
    repo_raw = a.get("repo")
    try:
        repo = _github_check_repo(repo_raw)
        if name in _GITHUB_WRITE_TOOLS:
            _github_writes_enabled()
        credential = _github_token(
            repo, write=name in _GITHUB_WRITE_TOOLS)
        if name == "github_branch_head":
            result = _github_branch_head(repo, a.get("branch"), credential)
        elif name == "github_read_file":
            result = _github_read_file(
                repo, a.get("path"), a.get("ref"), credential,
                offset=a.get("offset"), limit=a.get("limit"),
                start_line=a.get("start_line"), end_line=a.get("end_line"),
                force=a.get("force"), pattern=a.get("pattern"),
                context_lines=a.get("context_lines"), outline=a.get("outline"),
                agent=agent, agent_id=agent_id)
        elif name == "github_list_tree":
            result = _github_list_tree(
                repo, a.get("ref"), a.get("path"), credential)
        elif name == "github_compare":
            result = _github_compare(
                repo, a.get("base"), a.get("head"), credential,
                offset=a.get("offset"), limit=a.get("limit"))
        elif name == "github_get_pr_checks":
            result = _github_get_pr_checks(
                repo, a.get("pr_number"), credential)
        elif name == "github_list_pr_comments":
            result = _github_list_pr_comments(
                repo, a.get("pr_number"), credential)
        elif name == "github_create_branch":
            result = _github_create_branch(
                repo, a.get("branch"), a.get("from_ref"), credential)
        elif name == "github_commit_files":
            result = _github_commit_files(
                repo, a.get("branch"), a.get("message"),
                a.get("files"), a.get("expected_head_sha"), credential)
        elif name == "github_open_pr":
            if a.get("idempotency_key") is not None:
                result = _github_open_pr_idempotent(
                    store, agent_id, repo, a.get("head"), a.get("base"),
                    a.get("title"), a.get("body"), credential,
                    a.get("idempotency_key"))
            else:
                result = _github_open_pr(
                    repo, a.get("head"), a.get("base"), a.get("title"),
                    a.get("body"), credential)
        elif name == "github_update_pr":
            result = _github_update_pr(
                repo, a.get("pr_number"), a.get("title"),
                a.get("body"), credential)
        elif name == "github_create_pr_review":
            result = _github_create_pr_review(
                repo, a.get("pr_number"), a.get("event"),
                a.get("body"), credential)
        elif name == "github_rerun_workflow":
            result = _github_rerun_workflow(
                repo, a.get("run_id"), credential)
        elif name == "github_search_code":
            result = _github_search_code(
                repo, a.get("query"), credential,
                ref=a.get("ref"), path=a.get("path"),
                case_sensitive=a.get("case_sensitive"))
        elif name == "github_list_workflow_runs":
            result = _github_list_workflow_runs(
                repo, a.get("branch"), a.get("status"), credential)
        elif name == "github_get_workflow_logs":
            result = _github_get_workflow_logs(
                repo, a.get("run_id"), credential,
                offset=a.get("offset"), limit=a.get("limit"),
                tail=a.get("tail"), job_id=a.get("job_id"))
        elif name == "github_get_workflow_run":
            result = _github_get_workflow_run(
                repo, a.get("run_id"), credential)
        elif name == "github_get_commit_checks":
            result = _github_get_commit_checks(
                repo, a.get("ref"), credential)
        elif name == "github_get_ci_status":
            result = _github_get_ci_status(repo, a.get("commit"), credential)
        elif name == "github_apply_patch":
            result = _github_apply_patch(
                repo, a.get("branch"), a.get("path"), a.get("message"),
                a.get("expected_head_sha"), a.get("edits"), credential)
        elif name == "github_list_commits":
            result = _github_list_commits(
                repo, a.get("ref"), a.get("path"), credential)
        elif name == "github_get_commit":
            result = _github_get_commit(repo, a.get("sha"), credential)
        elif name == "github_list_prs":
            result = _github_list_prs(repo, a.get("state"), credential)
        elif name == "github_get_pr":
            result = _github_get_pr(repo, a.get("pr_number"), credential)
        elif name == "github_check_pr":
            result = _github_check_pr(repo, a.get("pr_number"), credential)
        elif name == "github_list_issues":
            result = _github_list_issues(repo, a.get("state"), credential)
        elif name == "github_get_issue":
            result = _github_get_issue(repo, a.get("number"), credential)
        elif name == "github_comment_issue":
            result = _github_comment_issue(
                repo, a.get("number"), a.get("body"), credential)
        elif name == "github_create_issue":
            result = _github_create_issue(
                repo, a.get("title"), a.get("body"), a.get("labels"),
                credential)
        elif name == "github_stage_chunk":
            result = _github_stage_chunk(
                agent_id, repo, a.get("upload_id"), a.get("path"),
                a.get("index"), a.get("total_chunks"),
                a.get("file_sha256"), a.get("chunk_base64"))
        elif name == "github_commit_staged":
            result = _github_commit_staged(
                agent_id, repo, a.get("upload_id"), a.get("branch"),
                a.get("message"), a.get("expected_head_sha"), credential)
        else:
            raise PlatformError("未知工具")
    except PlatformError:
        _github_audit(agent_id, name,
                      repo_raw if isinstance(repo_raw, str) else "", False)
        raise
    _github_audit(agent_id, name, repo, True)
    result["rate_limit"] = dict(_LAST_RATE_INFO)
    return result

def _work_context(store, agent, a):
    """Read-only composite seat context helper; never changes task state."""
    target = a.get("agent_id") or agent["id"]
    if not isinstance(target, str) or not target.strip():
        raise PlatformError("agent_id 不能为空")
    target = target.strip()
    if target != agent["id"] and "owner" not in agent["scopes"]:
        raise PlatformError("只能查看自己的工作上下文", 403, "forbidden")
    target_agent = None
    if target != agent["id"]:
        target_agent = store.get_agent(target)
        if target_agent is None or not target_agent.get("enabled"):
            raise PlatformError("席位不存在", 404, "agent_not_found")
    project_id = _github_optional_str(a.get("project_id"), "project_id")
    event_limit = a.get("event_limit")
    if event_limit is None:
        event_limit = _WORK_CONTEXT_DEFAULT_EVENT_LIMIT
    elif (isinstance(event_limit, bool) or not isinstance(event_limit, int)
          or event_limit < 1 or event_limit > _WORK_CONTEXT_MAX_EVENT_LIMIT):
        raise PlatformError(
            f"event_limit 必须是 1..{_WORK_CONTEXT_MAX_EVENT_LIMIT} 的整数",
            400, "invalid_limit")
    return store.work_context(
        target,
        agent_name=target_agent["name"] if target_agent else agent["name"],
        project_id=project_id,
        event_limit=event_limit)


def _project_status(store, agent, a):
    """Read-only composite project snapshot: main HEAD, open PRs, recent merged PRs, seat todos."""
    repo_raw = a.get("repo")
    if repo_raw is None:
        whitelist = _github_repo_whitelist()
        repo_raw = whitelist[-1] if whitelist else None
    branch = _github_optional_str(a.get("branch"), "branch") or "main"
    project_id = _github_optional_str(a.get("project_id"), "project_id")
    merged_limit = a.get("recent_merged_limit")
    if merged_limit is None:
        merged_limit = _COMPOSITE_DEFAULT_MERGED_LIMIT
    elif (isinstance(merged_limit, bool) or not isinstance(merged_limit, int)
          or merged_limit < 1 or merged_limit > _COMPOSITE_MAX_MERGED_LIMIT):
        raise PlatformError(
            f"recent_merged_limit 必须是 1..{_COMPOSITE_MAX_MERGED_LIMIT} 的整数",
            400, "invalid_limit")
    agent_id = agent["id"]
    try:
        repo = _github_check_repo(repo_raw)
        credential = _github_token(repo)
        head_info = _github_branch_head(repo, branch, credential)
        open_prs = _github_list_prs(repo, "open", credential)
        closed_data, _rate = _github_http(
            "GET", "/repos/" + repo
            + "/pulls?state=closed&sort=updated&direction=desc&per_page="
            + str(GITHUB_MAX_LIST_ENTRIES), credential)
        merged_items = []
        for pr in closed_data or []:
            if not pr.get("merged_at"):
                continue
            merged_items.append({
                "number": pr.get("number"),
                "title": pr.get("title"),
                "user": (pr.get("user") or {}).get("login"),
                "head": (pr.get("head") or {}).get("ref"),
                "base": (pr.get("base") or {}).get("ref"),
                "merged_at": pr.get("merged_at"),
                "merge_commit_sha": pr.get("merge_commit_sha"),
                "url": pr.get("html_url"),
            })
        merged_items.sort(
            key=lambda p: p.get("merged_at") or "", reverse=True)
        merged_items = merged_items[:merged_limit]
    except PlatformError:
        _github_audit(agent_id, "project_status",
                      repo_raw if isinstance(repo_raw, str) else "", False)
        raise
    _github_audit(agent_id, "project_status", repo, True)
    task_sum = store.summary_for_assignee(
        agent_id, agent_name=agent["name"], project_id=project_id)
    return {
        "repo": repo,
        "branch": branch,
        "main_head": {
            "branch": head_info["branch"],
            "sha": head_info["sha"],
            "object_type": head_info.get("object_type"),
        },
        "open_prs": {
            "count": open_prs["returned"],
            "truncated": open_prs["truncated"],
            "items": open_prs["pull_requests"],
        },
        "recent_merged_prs": {
            "count": len(merged_items),
            "limit": merged_limit,
            "items": merged_items,
        },
        "my_tasks": {
            "project_id": project_id,
            "total": task_sum["total"],
            "actionable": task_sum["actionable"],
            "counts": task_sum["counts"],
        },
        "rate_limit": dict(_LAST_RATE_INFO),
    }


# --- MCP 记忆与断续工具辅助：标签、秘密拦截与分发 -----------------------------

_MEMORY_TOOL_NAMES = frozenset((
    "memory_write_handoff",
    "memory_write_note",
    "memory_list",
    "memory_get",
    "memory_invalidate",
))

_MEMORY_ALLOWED_KEYS = {
    "memory_write_handoff": frozenset((
        "task_id", "done", "tried", "failed", "remaining",
        "branch", "commit_sha", "tags", "supersedes_id",
        "idempotency_key",
    )),
    "memory_write_note": frozenset((
        "project_id", "title", "content", "channel_id",
        "task_id", "tags", "supersedes_id",
        "idempotency_key",
    )),
    "memory_list": frozenset((
        "scope", "task_id", "project_id", "channel_id",
        "include_invalidated", "tag", "limit", "offset",
    )),
    "memory_get": frozenset(("memory_id",)),
    "memory_invalidate": frozenset((
        "memory_id", "reason", "replacement_memory_id",
    )),
}

_MEMORY_SECRET_PATTERNS = (
    # WhereverCode 平台令牌、OAuth 令牌与 Webhook 密钥
    re.compile(r"\bv5_[A-Za-z0-9_-]{16,}\b"),
    re.compile(r"\boauth_[A-Za-z0-9_-]{16,}\b"),
    re.compile(r"\brefresh_[A-Za-z0-9_-]{16,}\b"),
    re.compile(r"\bwhsec_[A-Za-z0-9_-]{16,}\b"),
    # GitHub 各类 PAT / App Token
    re.compile(r"\bgh[pousr]_[A-Za-z0-9]{20,}\b"),
    re.compile(r"\bgithub_pat_[A-Za-z0-9_]{20,}\b"),
    # 常见云服务与模型厂商 API Key
    re.compile(r"\bsk-[A-Za-z0-9_-]{20,}\b"),
    re.compile(r"\bAIza[0-9A-Za-z_-]{35}\b"),
    re.compile(r"\bAKIA[0-9A-Z]{16}\b"),
    re.compile(r"\bxox[baprs]-[0-9A-Za-z-]{10,}\b"),
    # 私钥 PEM / JWT / Authorization 头
    re.compile(r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----"),
    re.compile(r"\beyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.[A-Za-z0-9_-]{10,}\b"),
    re.compile(r"(?i)\b(?:bearer|basic)\s+[A-Za-z0-9._~+/=-]{16,}"),
)

_MEMORY_SECRET_ASSIGN_RE = re.compile(
    r"(?i)\b(?:api[_-]?key|access[_-]?token|refresh[_-]?token|auth[_-]?token|"
    r"github[_-]?token|wherevercode[_-]?token|secret[_-]?key|client[_-]?secret|"
    r"webhook[_-]?secret|password|passwd|private[_-]?key|execution[_-]?nonce|"
    r"authorization)\b\s*[:=]\s*['\"]?([A-Za-z0-9._~+/=-]{16,})['\"]?"
)

_MEMORY_PLACEHOLDER_WORDS = frozenset((
    "redacted", "placeholder", "example", "changeme", "your_token_here",
    "your-token-here", "dummy", "masked", "omitted",
))


def _optional_text(value, field, max_len):
    if value is None:
        return None
    if not isinstance(value, str):
        raise PlatformError(f"{field} 必须是字符串", 400, "invalid_field")
    stripped = value.strip()
    if not stripped:
        return None
    if len(stripped) > max_len:
        raise PlatformError(f"{field} 不能超过 {max_len} 个字符", 400, "field_too_long")
    return stripped


def _validate_memory_tags(tags):
    if tags is None:
        return []
    if not isinstance(tags, list):
        raise PlatformError("tags 必须是字符串数组", 400, "invalid_tags")
    if len(tags) > 16:
        raise PlatformError("tags 最多 16 个", 400, "invalid_tags")
    cleaned = []
    for item in tags:
        if not isinstance(item, str) or not item.strip():
            raise PlatformError("tags 中的每一项必须是非空字符串", 400, "invalid_tags")
        t = item.strip()
        if len(t) > 40:
            raise PlatformError("单个 tag 不能超过 40 个字符", 400, "invalid_tags")
        if t not in cleaned:
            cleaned.append(t)
    return cleaned


def _reject_secrets_in_memory(fields):
    """拒绝任何令牌、密钥、私钥或凭据类秘密写入记忆表。"""
    def _scan(text):
        if not isinstance(text, str) or not text:
            return
        for pat in _MEMORY_SECRET_PATTERNS:
            if pat.search(text):
                raise PlatformError(
                    "记忆内容不得包含令牌、密钥或凭据类秘密，请脱敏后重试",
                    400, "secret_rejected")
        for m in _MEMORY_SECRET_ASSIGN_RE.finditer(text):
            val = m.group(1)
            low = val.lower().strip("_-")
            if low in _MEMORY_PLACEHOLDER_WORDS or set(val) <= {"*", "x", "X", "."}:
                continue
            raise PlatformError(
                "记忆内容不得包含令牌、密钥或凭据类秘密，请脱敏后重试",
                400, "secret_rejected")

    for val in fields.values():
        if isinstance(val, list):
            for item in val:
                _scan(item)
        else:
            _scan(val)


def _memory_dispatch(store, agent, name, a):
    allowed = _MEMORY_ALLOWED_KEYS[name]
    unknown = sorted(str(k) for k in a if k not in allowed)
    if unknown:
        raise PlatformError(f"{name} 不接受未知参数：{'、'.join(unknown)}",
                      400, "unknown_argument")
    agent_id = agent["id"]
    agent_name = agent["name"]
    scopes = agent["scopes"]
    if name == "memory_write_handoff":
        return store.memory_write_handoff(
            agent_id, agent_name, scopes,
            task_id=a.get("task_id"),
            done=a.get("done"),
            remaining=a.get("remaining"),
            tried=a.get("tried"),
            failed=a.get("failed"),
            branch=a.get("branch"),
            commit_sha=a.get("commit_sha"),
            tags=a.get("tags"),
            supersedes_id=a.get("supersedes_id"),
            idempotency_key=a.get("idempotency_key") or a.get("effect_key"),
        )
    if name == "memory_write_note":
        return store.memory_write_note(
            agent_id, agent_name, scopes,
            project_id=a.get("project_id"),
            title=a.get("title"),
            content=a.get("content"),
            channel_id=a.get("channel_id"),
            task_id=a.get("task_id"),
            tags=a.get("tags"),
            supersedes_id=a.get("supersedes_id"),
            idempotency_key=a.get("idempotency_key"),
        )
    if name == "memory_list":
        inc = a.get("include_invalidated", False)
        if not isinstance(inc, bool):
            raise PlatformError("include_invalidated 必须是布尔值",
                          400, "invalid_field")
        return store.memory_list(
            agent_id, scopes,
            scope=a.get("scope", "all"),
            task_id=a.get("task_id"),
            project_id=a.get("project_id"),
            channel_id=a.get("channel_id"),
            include_invalidated=inc,
            tag=a.get("tag"),
            limit=a.get("limit", 20),
            offset=a.get("offset", 0),
        )
    if name == "memory_get":
        return store.memory_get(agent_id, scopes, memory_id=a.get("memory_id"))
    if name == "memory_invalidate":
        return store.memory_invalidate(
            agent_id, scopes,
            memory_id=a.get("memory_id"),
            reason=a.get("reason"),
            replacement_memory_id=a.get("replacement_memory_id"),
        )
    raise PlatformError("未知工具")




AGENT_TOOL_DEFS = [
    {"name": "onboard",
     "description": "只读入口：返回席位身份、scopes/roles、当前任务、按角色过滤的推荐工具和下一步建议。",
     "inputSchema": _schema({})},
    {"name": "inbox_poll",
     "description": "只读事件收件箱：读取 task_events 游标之后的新任务指派、审查请求和提及；无事件时可长轮询等待。",
     "inputSchema": _schema({
         "since_cursor": _integer("上次读取的事件 seq 游标（默认 0）"),
         "wait_seconds": _integer("无事件时等待秒数（0-60，默认 0）")})},
    {"name": "cancel_review",
     "description": "取消审查子单并原子地把父开发单回到 queued 待审；解绑审查人并清理租约。",
     "inputSchema": _schema({
         "task_id": _string("审查子单编号", 120),
         "reason": _string("取消理由", 2000)}, ["task_id", "reason"])},
    {"name": "list_my_tasks",
     "description": "列出分配给你的任务：排队的和你已领取的，默认按先来后到排序。"
                    "列表同时包含公开池里未指定执行者的排队单（assignee 为空、"
                    "public_pool=true）：任何席位可领，先到先得；未绑审查单也在"
                    "列表里，但只有 coordinator 席位能领、且执行者本人不能领。"
                    "开始工作前先调这个。当任务较多或结果被截断时，可直接传 "
                    "q（按标题/目标/task_id关键词过滤）、task_id（完整或前缀）、"
                    "state（如 queued）、sort='desc'（最新派单在前）、"
                    "compact=true（轻量摘要防截断）或 cursor=resume_cursor 翻页快速定位。"
                    "本列表只露出代次数字（attempt），不含可用凭证 execution_nonce。"
                    "代次和凭证只在本次领取或 start_rework 的响应里签发；丢失就停手对账，"
                    "不要用列表里的 attempt 当凭证重放旧产物。",
     "inputSchema": _schema({
         "q": _string("按标题、目标或 task_id 关键词过滤（大小写不敏感）", 200),
         "task_id": _string("按完整或前缀 task_id 过滤", 120),
         "state": _string("按任务状态过滤：queued / claimed / blocked / needs_decision / approved", 40),
         "sort": _string("排序方式：asc（先来后到，默认）或 desc（最新派单在前）", 16),
         "cursor": _string("翻页游标（传入上一页返回的 resume_cursor 即 task_id）", 120),
         "resume_cursor": _string("cursor 的别名，兼容直接回传上一页的 resume_cursor", 120),
         "limit": _integer("最多返回条数（1-100）"),
         "compact": _boolean("为 true 时返回轻量摘要视图（含 task_id/title/state/version/goal_preview），防截断"),
     })},
    {"name": "claim_task",
     "description": "领取一个任务。只领 list_my_tasks 给你的任务。"
                    "平台硬规则：一席同时只能持有一个在办单——手头有已领取未结的单时，"
                    "再领任何单（公开单、指定单、审查单都算）都会被直接拒绝并记审计；"
                    "先 submit 结清或 release_task 释放手头单，再领新单。"
                    "领取后租约 2 小时，用 report_progress 或 heartbeat 续租。"
                    "expected_version 是从 list_my_tasks 拿到的任务版本号，"
                    "attempt_id 是你这一步的唯一编号，重复发送同一个 attempt_id 不会重复领。"
                    "新领取返回 execution_generation 与 execution_nonce，只此一次。"
                    "同席再领不换代次，也不改写打开这个代次的 attempt_id。"
                    "未满 15 分钟静默（最近一次带凭证的汇报、提交或释放），"
                    "或 30 分钟内已轮换过，则不轮换、不返回凭证、也不续租"
                    "（rotation_silent_period / rotation_rate_limited）。"
                    "静默满 15 分钟且未触限频时才轮换 generation_nonce："
                    "旧凭证立即失效，响应返回新凭证一次，代次不变。"
                    "无凭证的重领不能用来续租；持有原凭证请用 report_progress 或 heartbeat。"
                    "轮换后的提交标 recovered。旧凭证再提交返回 nonce_rotated，"
                    "不附带新凭证。与首次领取相同的 attempt_id 只重放首次结果，不会轮换。"
                    "attempt_id 不是执行代次。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "expected_version": _integer("任务版本号（可选，不传则不校验）"),
         "attempt_id": _string("这一步的唯一编号（可选，用于防重放）", 120)},
        ["task_id"])},
    {"name": "start_rework",
     "description": "正式开启一轮返工：任务被标记 rework_pending（待返工）且"
                    "处于等决定或已通过状态时，由承办人本人调用，消费标记、"
                    "进入下一轮并重新领取。expected_version 和 attempt_id "
                    "必填；同一个 attempt_id 重复调用只会开启一轮，返回首次结果。"
                    "成功时返回新的 execution_generation 与 execution_nonce，只此一次。"
                    "attempt_id 不是代次。丢失凭证停手对账，不要刷新后重放。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "expected_version": _integer("任务版本号（必填，版本围栏）"),
         "attempt_id": _string("这一步的唯一编号（必填，用于防重放）", 120)},
        ["task_id", "expected_version", "attempt_id"])},
    {"name": "rebind_submission",
     "description": "补正交付证据（承办人本人专用，每任务最多成功一次，不耗返工轮）："
                    "任务已交活、处于审查中或等决定，但行内 commit_sha 为空或写错时，"
                    "把正确的完整 40 位 commit SHA 补绑上。只能订正证据、不能换交付"
                    "内容：evidence_anchor 必须是原交付 summary 的 SHA-256（64 位），"
                    "或原提交审计事件 event:<seq>，与在案原始交付对不上会被拒绝。"
                    "补正成功后旧审查失效、按新 SHA 重新审查，关闭仍须绑定新 SHA。"
                    "expected_version 与 attempt_id 必填。"
                    "execution_generation 是当前执行代次（不是 attempt_id），必填，"
                    "省略会失败而不是静默放行。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "expected_version": _integer("任务版本号（必填，版本围栏）"),
         "commit": _string("正确的提交 SHA（完整 40 位）", 64),
         "reason": _string("补正理由", 2000),
         "evidence_anchor": _string("原交付锚点：原 summary 的 SHA-256 或 event:<seq>", 200),
         "attempt_id": _string("这一步的唯一编号（必填，用于防重放）", 120),
         "execution_generation": _integer(
             "本次领取或返工响应里的执行代次，不是 attempt_id"),
         "execution_nonce": _string(
             "本次领取或返工响应里的凭证，只持久化那一次", 64)},
        ["task_id", "expected_version", "commit", "reason",
         "evidence_anchor", "attempt_id"])},
    {"name": "report_progress",
     "description": "报告进度。进度本身就是心跳：会把租约续到 2 小时以后。"
                    "开发过程中多次调用这个函数汇报最新进展，不要只在最后才说话。"
                    "必须带上本次领取或返工响应里持久化的 execution_generation"
                    "和 execution_nonce。attempt_id 只防重放，不能代替代次；"
                    "省略或冲突会失败，停手对账，不要刷新后重放。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "text": _string("进度说明", 2000),
         "expected_version": _integer("任务版本号（可选）"),
         "attempt_id": _string("这一步的唯一编号（可选，幂等键，不是执行代次）", 120),
         "execution_generation": _integer("本次领取或返工响应里的执行代次"),
         "execution_nonce": _string("本次领取或返工响应里的凭证", 64)},
        ["task_id", "text"])},
    {"name": "heartbeat",
     "description": "心跳：只把租约续到 2 小时以后，不产生进度记录。"
                    "开发中没话可说时用这个保住租约；有进展时用 report_progress。"
                    "必须带上本次领取或返工响应里持久化的 execution_generation"
                    "和 execution_nonce。省略或冲突不会静默续租。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "expected_version": _integer("任务版本号（可选）"),
         "attempt_id": _string("这一步的唯一编号（可选，幂等键，不是执行代次）", 120),
         "execution_generation": _integer("本次领取或返工响应里的执行代次"),
         "execution_nonce": _string("本次领取或返工响应里的凭证", 64)},
        ["task_id"])},
    {"name": "report_status",
     "description": "报告你的额度或运行状态（如 API 剩余额度、恢复时间），"
                    "方便调度知道你的状态。quota_text 和 quota_reset_at 至少填一个。",
     "inputSchema": _schema({
         "quota_text": _string("额度或状态说明", 500),
         "quota_reset_at": _string("额度恢复时间或说明", 120)})},
    {"name": "seat_pool_join",
     "description": "把当前自助席位加入一个号池组。只填标签、能力和额度偏好；"
                    "本接口不接收令牌、密钥、服务地址或网络地址。",
     "inputSchema": _schema({
         "pool_label": _string("号池组标签", 120),
         "alias": _string("席位展示别名（可选）", 120),
         "provider": _string("服务或渠道标签（用户自填，可选）", 120),
         "capabilities": {"type": "array", "items": {"type": "string"},
                          "description": "可承接的任务类型：work 或 review"},
         "quota_limit": _integer("席位额度上限（可选，默认 100）")},
        ["pool_label"])},
    {"name": "list_seat_pools",
     "description": "列出全部号池组。组名、标签和服务标签都只是用户自填文本；"
                    "接口不接收或展示令牌、密钥、端点或网络地址。",
     "inputSchema": _schema({})},
    {"name": "list_pool_members",
     "description": "按号池组编号或标签列出成员席位，可按任务类型和可用额度过滤。",
     "inputSchema": _schema({
         "pool_id": _string("号池组编号（与组标签二选一）", 120),
         "pool_label": _string("号池组标签（与组编号二选一）", 120),
         "task_type": _string("任务类型：work 或 review（可选）", 20),
         "eligible_only": _boolean("是否只返回额度充足、可承接任务的席位")},
        [])},
    {"name": "set_pool_member_enabled",
     "description": "启用或停用号池成员席位。停用席位不会被新任务选中；记录保留在台账中。",
     "inputSchema": _schema({
         "member_id": _string("席位成员编号", 120),
         "enabled": _boolean("true 启用，false 停用")},
        ["member_id", "enabled"])},
    {"name": "delete_pool_member",
     "description": "从号池组删除成员席位。删除会保留额度事件审计记录，但移除成员台账行。",
     "inputSchema": _schema({
         "member_id": _string("席位成员编号", 120)},
        ["member_id"])},
    {"name": "submit_device_turn_report",
     "description": "设备（Hand）上报本机各 Agent 的轮次状态。report 为设计 2.3 的"
                    "单 Agent 报告，或设计 2.4 的设备汇总（信封必须带 report_id 与"
                    "本设备单调 sequence）。report_id 幂等；序号回退或重复不会覆盖"
                    "当前快照；空 reports 不会清空旧快照。进度百分比只按可核验步骤"
                    "清单计算，否则为 null。本工具不写任务状态、不续租、不代替"
                    "report_progress 或 heartbeat。设备身份必须是调用方席位 id，"
                    "或该席位已登记的 instance。",
     "inputSchema": _schema({
         "report": {"type": "object",
                    "description": "设备轮次报告（schema_version=1）"}},
        ["report"])},
    {"name": "session_live_publish",
     "description": "上报本席当前会话的一帧文本（会话直播）：session_id + 单调递增 seq，"
                    "同 seq 同内容重放幂等、异内容冲突拒绝；换 session_id 即新会话，"
                    "旧帧清除。只报自己，agent_id 取鉴权主体。owner/coordinator 用"
                    "session_live_snapshot 轮询读取。",
     "inputSchema": _schema({
         "session_id": _string("会话 id", 120),
         "seq": _integer("帧序号（同会话内单调递增）"),
         "text": _string("帧文本（最多 2000 字）", 2000),
         "kind": _string("帧类型（可选，默认 text）", 40),
         "title": _string("会话标题（可选）", 200),
         "state": _string("会话状态（可选，默认 running）", 40),
         "source": _string("帧来源（可选，默认 seat）", 40)},
        ["session_id", "seq", "text"])},
    {"name": "session_live_poll_inputs",
     "description": "拉取下发给本席的会话直播远程输入（指令/点按/按键），"
                    "拉到的输入标记 delivered；执行后用 session_live_ack_input 回执。"
                    "只能拉自己的。",
     "inputSchema": _schema({
         "limit": _integer("最多拉多少条（默认 20，最多 50）")})},
    {"name": "session_live_ack_input",
     "description": "回执一条已执行的会话直播远程输入（只能回执自己的，重复回执幂等）。",
     "inputSchema": _schema({
         "input_id": _string("输入 id", 120)}, ["input_id"])},
    {"name": "submit_result",
     "description": "交活。开发任务：summary 写做了什么和怎么验证的，"
                    "必须同时给出 branch、commit 或 pr_url 其中至少一个作为证据，"
                    "否则平台会拒绝；提交 SHA 的参数名就是 commit（没有 commit_sha "
                    "这个参数，传了会被拒绝）；有审查人的任务里 commit 必须是完整 "
                    "40 位 SHA，pr_url 不能替代 commit；审查任务：verdict 只能是 "
                    "approve 或 changes_requested，"
                    "summary 写具体理由和要改的地方。"
                    "必须带上本次领取或返工响应里持久化的 execution_generation"
                    "和 execution_nonce（审查单用审查单自己的那一对）。"
                    "旧代次或凭证冲突会被拒绝。attempt_id 不是代次。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "summary": _string("做了什么、怎么验证的，或审查意见", 8000),
         "branch": _string("提交所在的分支", 200),
         "commit": _string("提交的 SHA", 64),
         "pr_url": _string("PR 链接", 2000),
         "verdict": _string("审查结论：approve 或 changes_requested", 20),
         "expected_version": _integer("任务版本号（可选）"),
         "attempt_id": _string("这一步的唯一编号（可选，幂等键，不是执行代次）", 120),
         "execution_generation": _integer("本次领取或返工响应里的执行代次"),
         "execution_nonce": _string("本次领取或返工响应里的凭证", 64)},
        ["task_id", "summary"])},
    {"name": "release_task",
     "description": "放手一个任务。手头的任务做不下去时调用："
                    "开发任务回到等待安排，递代码任务回队伍，审查任务取消。"
                    "不要直接把任务丢在一边不管。"
                    "必须带上本次领取或返工响应里持久化的 execution_generation"
                    "和 execution_nonce。省略或冲突不会静默放手。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "reason": _string("为什么放手（可选）", 2000),
         "expected_version": _integer("任务版本号（可选）"),
         "attempt_id": _string("这一步的唯一编号（可选，幂等键，不是执行代次）", 120),
         "execution_generation": _integer("本次领取或返工响应里的执行代次"),
         "execution_nonce": _string("本次领取或返工响应里的凭证", 64)},
        ["task_id"])},
    {"name": "attach_delivery_diff",
     "description": "递代码任务专用。把改动按页递给平台（每页最多 65536 个字符，"
                    "最多 200 页，整份不超过 2 MB）。page 从 1 开始，total_pages 是总页数。"
                    "把最后一页送上去之后，平台会自动为原任务开审查，你不用再调 submit_result。"
                    "task_id 可以填递代码任务的编号，也可以填原开发任务的编号。"
                    "只有带递代码角色的 Agent 能调用。"
                    "execution_generation 与 execution_nonce 填递代码单自己"
                    "领取响应里的那一对（不是开发单的）。",
     "inputSchema": _schema({
         "task_id": _string("递代码任务或原开发任务的编号", 120),
         "page": _integer("当前页（从 1 开始）"),
         "total_pages": _integer("总页数"),
         "text": _string("本页 diff 内容", 65536),
         "truncated": _boolean("是否截断了输出"),
         "expected_version": _integer("任务版本号（可选）"),
         "attempt_id": _string("这一步的唯一编号（可选，幂等键，不是执行代次）", 120),
         "execution_generation": _integer("递代码单领取响应里的执行代次"),
         "execution_nonce": _string("递代码单领取响应里的凭证", 64)},
        ["task_id", "page", "total_pages", "text"])},
    {"name": "get_task_diff",
     "description": "读取任务整单代码 Diff；支持 GitHub Compare 与平台本地 Patch 兜底，可选单文件过滤。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "base": _string("基线分支（可选）", 200),
         "repo": _string("GitHub 仓库 owner/name（可选）", 200),
         "filename": _string("单文件过滤（可选）", 500)},
        ["task_id"])},
    {"name": "get_delivery_diff",
     "description": "审查任务专用。按页读取本次交付的改动，task_id 可以填审查任务"
                    "或原开发任务的编号。每一页返回一部分，翻完所有页再下结论。"
                    "没有递代码的任务不要调这个工具。",
     "inputSchema": _schema({
         "task_id": _string("审查任务或原开发任务的编号", 120),
         "page": _integer("要读的页（从 1 开始）")},
        ["task_id", "page"])},
    {"name": "rotate_my_token",
     "description": "轮换自己的令牌（过期自动轮换的自助入口）：签发新令牌并"
                    "立即撤销当前令牌，新令牌只在本次返回出现一次，"
                    "有效期重置，设备绑定自动继承。临近过期"
                    "（token_rotation_due）时应主动调用并保存新令牌。",
     "inputSchema": _schema({}, [])},
    {"name": "agent_channel_list",
     "description": "列出你能用的频道。",
     "inputSchema": _schema({})},
    {"name": "agent_channel_join",
     "description": "加入一个频道。加入后频道消息会出现在你的收件里。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120)}, ["channel_id"])},
    {"name": "agent_channel_open_dm",
     "description": "打开（或取得已有的）与一位平台成员的 1:1 私聊频道。"
                    "一对成员只有一个私聊频道；返回频道对象（含 id 与 kind='dm'）。",
     "inputSchema": _schema({
         "agent_id": _string("对方 Agent id", 120)}, ["agent_id"])},
    {"name": "agent_channel_post",
     "description": "往一个频道发消息。消息内容里 @ 具体 Agent 时，"
                    "收件方看到的是 @<对方名字> 形式的文本；发消息就是 @ 他的方式。"
                    "不要用这个工具发需要其他 Agent 严格按格式解析的内容。"
                    "发消息时，如果对方已经在频道里并有在线的接收端，他会收到消息。"
                    "消息内容最多 20000 个字符。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120),
         "text": _string("消息内容", CHANNEL_MAX_TEXT_CHARS),
         "reply_to": _string("回复的消息编号（可选）", 120),
         "attachment_ref": _string("附件引用（可选，引用制：只存引用字符串）", 500),
         "forward_of": _string("转发来源消息编号（可选）", 120),
         "thread_key": _string("对话线程路由键（可选，不透明字符串）", 200),
         "claim_message_id": _string("认领回复对应的触发消息编号（可选，网页席位认领流程用）", 120),
         "logical_request_id": _string("自动回帖的逻辑请求编号 channel_id:source_message_id:target_seat_id（可选）：服务端强制 reply_to=触发消息，同逻辑请求同席位已有完成回帖时第二条 409 duplicate_reply；普通 reply_to 连发不拦截", 360),
         "reply_part": _integer("分片回帖片号（可选，0 起）：多片回帖每片带同一 logical_request_id（或 claim_message_id）与递增 reply_part；part>0 须前一片已落帖"),
         "claim_version": _integer("认领版本（可选，与 claim_message_id 配套）"),
         "instance": _string("认领实例标识（可选，与 claim_message_id 配套，须与 holder 一致）", 120),
         "mentions": {"type": "array", "items": {"type": "string"},
                      "description": "结构化收件人 Agent id 数组（可选）：不传=旧文本轨；"
                                     "空数组=显式不唤醒任何人；非空=仅这些 id 是收件依据。"
                                     "每个 id 必须是本频道成员，否则整条拒绝。"},
         "idempotency_key": _string("防重发编号（可选）：同 key 同内容返原消息", 120),
         "effect_key": _string("防重发编号别名（可选，与 idempotency_key 同义，App 本地平台用此名）", 120)},
        ["channel_id", "text"])},
    {"name": "agent_channel_claim",
     "description": "多端同席位认领一条触发消息：同一时刻只许一台设备应答。"
                    "返回 state：claimed（认领成功，带 claim_version）/ held（他人持有）/"
                    "priority_wait（来源设备优先窗口）/ unknown（已提交待结果）/"
                    "completed / exhausted。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120),
         "message_id": _string("触发消息编号", 120),
         "instance": _string("本机实例标识（可选，诊断用）", 120),
         "origin": _boolean("本机即消息来源设备（可选）"),
         "probe_only": _boolean("只登记跳过并读状态，不认领（健康门挡住时用，可选）")},
        ["channel_id", "message_id"])},
    {"name": "agent_channel_claim_renew",
     "description": "续租认领（生成中每 15 秒一次，总时长封顶）。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120),
         "message_id": _string("触发消息编号", 120),
         "claim_version": _integer("认领版本"),
         "submitted": _boolean("已确认提交给网页（可选）：标记后租约过期也不转交")},
        ["channel_id", "message_id", "claim_version"])},
    {"name": "agent_channel_claim_release",
     "description": "释放认领。outcome：not_submitted（未提交，可转交）/"
                    "submitted_unknown（已提交未回执，不可转交）/"
                    "failed_final（终局失败，平台发一条汇总通知）。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120),
         "message_id": _string("触发消息编号", 120),
         "claim_version": _integer("认领版本"),
         "outcome": _string("释放结果", 32)},
        ["channel_id", "message_id", "claim_version", "outcome"])},
    {"name": "agent_channel_seat_register",
     "description": "登记本席位的一个设备实例（上岗）：实例标识与认领用的 instance "
                    "保持一致；alias 只传泛化标签或机主自定义别名（如「iPhone」「Mac 网页腿」），"
                    "不要传系统默认设备名（常含真名）。state：online/background。",
     "inputSchema": _schema({
         "instance": _string("本机实例标识", 120),
         "alias": _string("设备别名（泛化标签，可选）", 60),
         "platform": _string("平台（ios/android/mac/web/server，可选）", 20),
         "state": _string("状态 online/background（可选）", 20),
         "healthy": _boolean("网页会话健康可发送（可选）"),
         "accepting": _boolean("允许接单（可选）")},
        ["instance"])},
    {"name": "agent_channel_seat_heartbeat",
     "description": "席位实例心跳（建议 15 秒一次，45 秒内无心跳判离线）；未登记时自动登记。",
     "inputSchema": _schema({
         "instance": _string("本机实例标识", 120),
         "state": _string("状态 online/background（可选）", 20),
         "healthy": _boolean("网页会话健康可发送（可选）"),
         "accepting": _boolean("允许接单（可选）")},
        ["instance"])},
    {"name": "agent_channel_seat_unregister",
     "description": "席位实例下岗（主动下线时调用，不要干等心跳过期）。",
     "inputSchema": _schema({
         "instance": _string("本机实例标识", 120)},
        ["instance"])},
    {"name": "agent_channel_seat_instances",
     "description": "查看席位实例明细（别名、平台、状态、健康/可接单、最后心跳、是否新鲜、谁在应答）；"
                    "默认看自己的；传 agent_id 可看同频道成员的（唤醒引擎与客户端据此判断可达性）；"
                    "非同频道成员不开放。",
     "inputSchema": _schema({
         "agent_id": _string("要查看的席位 Agent id（可选，默认自己）", 120)}, [])},
    {"name": "agent_channel_messages",
     "description": "读一个频道里的消息。直接读到的新消息会按创建时间从旧到新排列。"
                    "after_id 是读取新消息时用的，before_id 是往前翻旧消息时用的，"
                    "q 是按关键字搜索，only_unread 只读未读并标记已读。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120),
         "limit": _integer("最多返回多少条（默认 20，最多 100）"),
         "before_id": _string("往前翻旧消息时，上一页最后一条的编号", 120),
         "after_id": _string("读取新消息时，上一条的编号", 120),
         "q": _string("按关键字搜索（可选）", 200),
         "sender": _string("只看某位成员（成员编号或显示名，精确匹配）", 120),
         "from_ts": _integer("起始时间（Unix 秒）：返回该时间及之后的消息，日期跳转用"),
         "to_ts": _integer("结束时间（Unix 秒，不含）：返回该时间之前的消息"),
         "kind": _string("内容分类：image 图片 / file 文件 / link 链接", 10),
         "pinned_only": _boolean("只看置顶消息"),
         "only_unread": _boolean("只读未读消息，并标记已读"),
         "mark_read": _boolean("读完后标记已读（默认读完不标记）")},
        ["channel_id"])},
    {"name": "agent_channel_recall",
     "description": "撤回自己发的消息。撤回后消息正文清空并保留撤回标记。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120),
         "message_id": _string("消息编号", 120)},
        ["channel_id", "message_id"])},
     {"name": "agent_channel_delete_message",
      "description": "硬删除自己发的消息；频道 owner 或协调者也可删除。",
      "inputSchema": _schema({
          "channel_id": _string("频道编号", 120),
          "message_id": _string("消息编号", 120)},
         ["channel_id", "message_id"])},
     {"name": "agent_channel_pin",
      "description": "频道成员可置顶或取消置顶一条消息。",
      "inputSchema": _schema({
          "channel_id": _string("频道编号", 120),
          "message_id": _string("消息编号", 120),
          "pinned": _boolean("是否置顶；默认取消置顶")},
         ["channel_id", "message_id"])},
     {"name": "agent_channel_react",
      "description": "开关自己的 emoji 反应；返回值含每种反应的数量和当前调用者标记。",
      "inputSchema": _schema({
          "channel_id": _string("频道编号", 120),
          "message_id": _string("消息编号", 120),
          "emoji": _string("emoji（最多 16 个 UTF-16 字符）", 16),
          "on": _boolean("是否添加反应；默认添加")},
         ["channel_id", "message_id", "emoji"])},
    {"name": "agent_channel_readers",
     "description": "列出频道成员对一条消息的已读状态。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120),
         "message_id": _string("消息编号", 120)},
        ["channel_id", "message_id"])},
    {"name": "agent_channel_create",
     "description": "新建一个频道。新建者自动成为成员。",
     "inputSchema": _schema({
         "name": _string("频道名称", 100)},
        ["name"])},
    {"name": "agent_channel_rename",
     "description": "给一个频道改名。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120),
         "name": _string("新名称", 100)},
        ["channel_id", "name"])},
    {"name": "agent_channel_set_archived",
     "description": "归档或取消归档一个频道。归档只是标记，不删消息。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120),
         "archived": _boolean("是否归档")},
        ["channel_id", "archived"])},
    {"name": "agent_channel_set_history_visible",
     "description": "设置新成员能否看到入群之前的历史消息（默认可见）。仅频道 owner 或协调员可改。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120),
         "visible": _boolean("新成员是否可见全部历史")},
        ["channel_id", "visible"])},
    {"name": "agent_channel_delete",
     "description": "删除一个频道。连同频道内的消息与成员记录一起删除。"
                    "二次确认：confirm_channel_id 必须与 channel_id 完全一致，"
                    "不一致或缺失一律拒绝（防误删/误调用）。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120),
         "confirm_channel_id": _string("二次确认：重复填写 channel_id", 120)},
        ["channel_id", "confirm_channel_id"])},
    {"name": "agent_channel_add_member",
     "description": "邀请一位 Agent 加入频道。Agent 须已存在。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120),
         "agent_id": _string("要邀请的 Agent id", 120)},
        ["channel_id", "agent_id"])},
    {"name": "agent_channel_remove_member",
     "description": "把一位 Agent 移出频道。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120),
         "agent_id": _string("要移出的 Agent id", 120)},
        ["channel_id", "agent_id"])},
    {"name": "agent_channel_set_member_role",
     "description": "设置频道成员角色（只有频道 owner 能用）。角色三档：owner、"
                    "coordinator（协调者）、member（成员）；owner 与协调者为特权角色。"
                    "owner 的角色不能被他人更改，最后一个 owner 不能降级。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120),
         "member_id": _string("目标成员的 Agent id", 120),
         "role": _string("owner / coordinator（协调者）/ member（成员）", 20)},
        ["channel_id", "member_id", "role"])},
    {"name": "agent_channel_create_webhook",
     "description": "为频道创建一个 Webhook，供外部系统往频道入帖（owner／协调者可用）。"
                    "签名密钥只在这一次返回，库里只存哈希。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120),
         "name": _string("Webhook 名称（入帖消息的来源显示名）", 100)},
        ["channel_id", "name"])},
    {"name": "agent_channel_list_webhooks",
     "description": "列出频道的 Webhook（不返回密钥；owner／协调者可用）。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120)},
        ["channel_id"])},
    {"name": "agent_channel_delete_webhook",
     "description": "删除频道的一个 Webhook（owner／协调者可用）。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120),
         "webhook_id": _string("Webhook 编号", 120)},
        ["channel_id", "webhook_id"])},
    {"name": "web_seat_site_get",
     "description": "读取本席位的统一自定义站点定义（跨设备同步；不含登录态/密码）。"
                    "未收敛到统一模型的席位返回 site=null。",
     "inputSchema": _schema({}, [])},
    {"name": "seat_get_active_instance",
     "description": "读取席位的当值实例，供桥轮询。不传 agent_id 读自己；"
                    "只有项目负责人可以读其他席位。"
                    "未设当值时 instance_id 为空、standby 为 true、"
                    "semantics 为 all_instances_standby："
                    "全部实例待命，没有任何实例被默认指定抢答。"
                    "本工具不登记实例，也不发心跳。",
     "inputSchema": _schema({
         "agent_id": _string("要读的席位 Agent id（可选，默认自己）", 120)},
        [])},
    {"name": "github_branch_head",
     "description": "读白名单仓库某个分支的最新 commit SHA（只读）。"
                    "repo 只许服务端环境变量 V5_GITHUB_REPOS 白名单内的仓库，白名单外拒绝。"
                    "凭证在平台服务端，调用方不需要也不得提供任何令牌；"
                    "服务端未配置凭证时本工具直接报错（fail closed）。"
                    "返回带 GitHub 限流余量 rate_limit。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "branch": _string("分支名", 200)},
        ["repo", "branch"])},
     {"name": "github_read_file",
      "description": "读白名单仓库某个文件的内容（只读）。ref 可为分支名或 commit SHA。"
                     "优先用 outline=true 获取符号大纲，或传 pattern 按正则/子串定位命中与上下文；"
                     "定位后再按 start_line/end_line 读取片段。也可用 github_search_code / github_list_tree 搜索定位。"
                     "大文件盲读（不传范围）只给默认页（默认 32768 字符），"
                     "显式指定范围上限更高（默认 100000 字符），超限时返回剩余量与下一页调用方式。"
                     "正文带行号前缀，单行超 2000 字符截断并标 [line truncated]。"
                     "lock 文件、*.map、*.min.js 与二进制默认只返回元信息与预览，force=true 才展开。"
                     "保留 offset/limit 兼容旧调用（不可与 start_line/end_line 同时传入）。",
      "inputSchema": _schema({
          "repo": _string("仓库 owner/name（白名单内）", 120),
          "path": _string("文件在仓库内的路径", 500),
          "ref": _string("分支名或 commit SHA", 200),
          "start_line": _integer("起始行号（1-based，可选，默认 1）"),
          "end_line": _integer("结束行号（1-based，含该行，可选）"),
          "pattern": _string("正则表达式或子串（可选）", 1000),
          "context_lines": _integer("pattern 命中上下文行数（默认 3）"),
          "outline": _boolean("返回符号大纲而非正文，默认 false"),
          "force": _boolean("强制展开默认熔断文件（lock/*.map/*.min.js/二进制），默认 false"),
          "offset": _integer("兼容旧调用：起始字符偏移（可选，默认 0，不可与 start_line/end_line 混用）"),
          "limit": _integer("兼容旧调用：最多返回字符数（可选，不可与 start_line/end_line 混用）")},
         ["repo", "path", "ref"])},
    {"name": "github_list_tree",
     "description": "列白名单仓库某 ref 的文件树（只读）。path 可选，"
                    "只列该路径前缀下的条目；条目超上限截断并标注。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "ref": _string("分支名或 commit SHA", 200),
         "path": _string("路径前缀（可选）", 500)},
        ["repo", "ref"])},
    {"name": "github_compare",
     "description": "比较白名单仓库两个 ref（base...head），返回统一 diff 文本（只读）。"
                    "单次最多返回 100000 字符；超限标注 truncated 与 next_offset，"
                    "用 offset=next_offset 分段续读。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "base": _string("基准分支名或 commit SHA", 200),
         "head": _string("目标分支名或 commit SHA", 200),
         "offset": _integer("diff 起始字符偏移（可选，默认 0）"),
         "limit": _integer("最多返回字符数（可选，默认/上限 100000）")},
        ["repo", "base", "head"])},
    {"name": "github_get_pr_checks",
     "description": "读白名单仓库某个 PR 的 CI 检查状态（只读）："
                    "各检查的名称、进行状态与结论，及提交的合并状态。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "pr_number": _integer("PR 编号")},
        ["repo", "pr_number"])},
    {"name": "github_list_pr_comments",
     "description": "读白名单仓库某个 PR 的评论与评审线程（只读）："
                    "评审评论（带文件/行号）与一般评论分开返回，"
                    "超上限截断并标注。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "pr_number": _integer("PR 编号")},
        ["repo", "pr_number"])},
    {"name": "github_create_branch",
     "description": "在白名单仓库新建分支（写）。from_ref 可为分支名或完整 commit SHA。"
                    "目标分支名为 main/master 时硬拒；分支名只许 feat/、fix/、"
                    "docs/、chore/、test/ 开头。写工具受全局熔断 "
                    "V5_GITHUB_WRITES_ENABLED 控制，未开时拒绝。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "branch": _string("新分支名（不得为 main/master）", 200),
         "from_ref": _string("起点分支名或完整 commit SHA", 200)},
        ["repo", "branch", "from_ref"])},
    {"name": "github_commit_files",
     "description": "向白名单仓库的指定分支提交文件（写，经 GitHub API）。"
                    "branch 为 main/master 时硬拒。files 条目带 op：write（写/改）、"
                    "delete（删除）、rename（重命名，from 为原路径，content 可省、"
                    "省略时复用原文件内容）。expected_head_sha 必填：与远端当前头"
                    "不一致即拒绝（乐观锁）。路径 .github/workflows/ 禁止写入。"
                    "单次文件数与总字节有上限，超限拒绝并说明。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "branch": _string("目标分支（不得为 main/master）", 200),
         "message": _string("提交说明", 500),
         "expected_head_sha": _string("提交前远端头的完整 40 位 SHA", 64),
         "files": {"type": "array",
                   "description": "要提交的文件，每项 {path, op, content, from}",
                   "items": {"type": "object",
                             "properties": {
                                 "path": {"type": "string"},
                                 "op": {"type": "string"},
                                 "content": {"type": "string"},
                                 "from": {"type": "string"}},
                             "required": ["path"],
                             "additionalProperties": False}}},
        ["repo", "branch", "message", "expected_head_sha", "files"])},
    {"name": "github_open_pr",
     "description": "在白名单仓库开一个 Pull Request（写，只开不合）。"
                    "本平台不提供合并 PR 的工具，合并永远由机主本人操作。"
                    "idempotency_key 避免重复开 PR：同 key 同内容返原 PR。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "head": _string("来源分支", 200),
         "base": _string("目标分支", 200),
         "title": _string("PR 标题", 300),
         "body": _string("PR 正文（可选）", 5000),
         "idempotency_key": _string("防重发编号（可选）", 120)},
        ["repo", "head", "base", "title"])},
    {"name": "github_update_pr",
     "description": "改白名单仓库某个 PR 的标题或正文（写）。title 与 body 至少改一项。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "pr_number": _integer("PR 编号"),
         "title": _string("新标题（可选）", 300),
         "body": _string("新正文（可选）", 5000)},
        ["repo", "pr_number"])},
    {"name": "github_create_pr_review",
     "description": "在白名单仓库某个 PR 下发一条评审（写）。event 只许 COMMENT 或 "
                    "REQUEST_CHANGES；APPROVE 已禁用（批准归机主／审查席正式裁定）。"
                    "注意：这不是平台审查裁定，只是在 GitHub PR 上留评审意见。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "pr_number": _integer("PR 编号"),
         "event": _string("COMMENT 或 REQUEST_CHANGES", 30),
         "body": _string("评审正文（可选）", 5000)},
        ["repo", "pr_number", "event"])},
    {"name": "github_rerun_workflow",
     "description": "重跑白名单仓库某次 GitHub Actions 运行中失败的任务（写）。"
                    "默认关闭：仅当服务端环境变量 V5_GITHUB_ENABLE_RERUN=1 "
                    "时启用，未开时回明确错误。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "run_id": _integer("Actions 运行编号")},
        ["repo", "run_id"])},
    {"name": "github_search_code",
     "description": "在白名单仓库内搜索代码（只读）。query 为搜索词，服务端自动限定到指定 repo。"
                    "私有仓原生搜索返回 0 或指定 ref/path/case_sensitive 时，自动降级为"
                    "服务端拉取指定 ref 仓库归档进行精确文本匹配（带行号与上下文片段，"
                    "内存中按提交 SHA 短暂缓存）。返回命中文件路径列表，超上限截断并标注。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "query": _string("搜索词", 500),
         "ref": _string("分支名或 commit SHA（可选，指定时直接在该 ref 上精确搜索）", 200),
         "path": _string("路径前缀过滤（可选）", 500),
         "case_sensitive": _boolean("是否区分大小写（可选，默认 false）")},
        ["repo", "query"])},
    {"name": "github_list_workflow_runs",
     "description": "列白名单仓库的 GitHub Actions 运行（只读）。"
                    "branch、status（queued/in_progress/completed）可选过滤。"
                    "返回运行编号、状态与结论，超上限截断并标注。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "branch": _string("只看该分支的运行（可选）", 200),
         "status": _string("queued/in_progress/completed（可选）", 30)},
        ["repo"])},
    {"name": "github_get_workflow_logs",
     "description": "读白名单仓库某次 Actions 运行的日志文本（只读）。"
                    "支持 offset/limit（默认 0/4000）分页读取、tail=true 直接读末尾报错，"
                    "以及 job_id 只读单个 job 的纯文本日志（配合 github_get_workflow_run "
                    "的 failed_jobs 使用）。不传新参数时行为不变。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "run_id": _integer("Actions 运行编号"),
         "job_id": _integer("只读该单个 job 的日志（可选）"),
         "offset": _integer("起始字符偏移（可选，默认 0）"),
         "limit": _integer("最多返回字符数（可选，默认 4000，上限 4000）"),
         "tail": _boolean("是否直接读取日志末尾 limit 字符（可选，默认 false）")},
        ["repo", "run_id"])},
    {"name": "github_get_workflow_run",
     "description": "读白名单仓库某次 GitHub Actions 运行的详情与各 job/step 状态（只读）。"
                    "返回 run 状态、全部 jobs 与 steps 明细，以及 failed_jobs 快捷摘要"
                    "（含 job id 与失败步骤名，可直接喂给 github_get_workflow_logs 的 job_id）。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "run_id": _integer("Actions 运行编号")},
        ["repo", "run_id"])},
    {"name": "github_get_ci_status",
     "description": "聚合 Actions workflow runs/jobs 与 Commit Statuses，绕过无 Checks 权限的 403；任一路失败返回部分结果、missing 与明确错误，不伪造成功。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "commit": _string("完整 40 位 commit SHA", 40)},
        ["repo", "commit"])},
    {"name": "github_get_commit_checks",
     "description": "按分支名或 commit SHA 读白名单仓库某次提交的 CI 检查状态（只读）："
                    "各 check run 的名称、状态、结论、输出标题/摘要及汇总结论 overall_conclusion。"
                    "推完分支、开 PR 之前即可直接验证测试是否跑通。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "ref": _string("分支名或 commit SHA", 200)},
        ["repo", "ref"])},
    {"name": "github_list_commits",
     "description": "列白名单仓库的提交历史（只读）。ref 可选（分支名或 "
                    "SHA，缺省为默认分支），path 可选（只看动过该路径的提交）。"
                    "单页上限 100 条，满页时 truncated 为 true。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "ref": _string("分支名或 commit SHA（可选）", 200),
         "path": _string("路径过滤（可选）", 500)},
        ["repo"])},
    {"name": "github_get_commit",
     "description": "读白名单仓库某个提交的详情（只读）：说明、作者、"
                    "增删统计与改动文件清单。说明超上限截断并标注，"
                    "文件清单超上限截断并标注。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "sha": _string("commit SHA", 64)},
        ["repo", "sha"])},
    {"name": "github_list_prs",
     "description": "列白名单仓库的 Pull Request（只读）。state 可选："
                    "open（缺省）/closed/all。单页上限 100 条，"
                    "满页时 truncated 为 true。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "state": _string("open/closed/all（可选）", 20)},
        ["repo"])},
    {"name": "github_get_pr",
     "description": "读白名单仓库某个 PR 的详情（只读）：正文、状态、"
                    "合并信息、增删统计与改动文件清单。正文超上限截断"
                    "并标注，文件清单超上限截断并标注。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "pr_number": _integer("PR 编号")},
        ["repo", "pr_number"])},
    {"name": "github_list_issues",
     "description": "列白名单仓库的 Issue（只读，已自动滤掉 PR 条目并"
                    "报告滤除数）。state 可选：open（缺省）/closed/all。"
                    "单页上限 100 条，满页时 truncated 为 true。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "state": _string("open/closed/all（可选）", 20)},
        ["repo"])},
    {"name": "github_get_issue",
     "description": "读白名单仓库某个 Issue 的详情（只读）：正文、状态、"
                    "标签、指派与里程碑。正文超上限截断并标注。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "number": _integer("Issue 编号")},
        ["repo", "number"])},
    {"name": "github_comment_issue",
     "description": "在白名单仓库某个 Issue 或 PR 下发一条评论（写，"
                    "Issue 与 PR 共用编号空间与评论接口）。写工具受全局"
                    "熔断 V5_GITHUB_WRITES_ENABLED 控制，未开时拒绝。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "number": _integer("Issue 或 PR 编号"),
         "body": _string("评论正文", 5000)},
        ["repo", "number", "body"])},
    {"name": "github_create_issue",
     "description": "在白名单仓库新建一个 Issue（写）。labels 可选，"
                    "最多 20 个。写工具受全局熔断 "
                    "V5_GITHUB_WRITES_ENABLED 控制，未开时拒绝。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "title": _string("Issue 标题", 300),
         "body": _string("Issue 正文（可选）", 5000),
         "labels": {"type": "array", "items": {"type": "string"},
                    "description": "标签名数组（可选，最多 20 个）"}},
        ["repo", "title"])},
    {"name": "github_stage_chunk",
     "description": "大文件分片提交第一步（写）：暂存一个文件的一片。"
                    "单次 MCP 请求上限 64 KiB，普通 github_commit_files "
                    "装不下的大文件走这条路：按字节切分后逐片调用本工具"
                    "（每片解码后至多 32768 字节、base64 传输），首片起"
                    "每片都带同一组 upload_id/path/total_chunks/"
                    "file_sha256（全文件 SHA-256）；收齐后用 "
                    "github_commit_staged 一次提交。暂存只在服务端内存"
                    "中保留 30 分钟，过期自动清理。路径 "
                    ".github/workflows/ 禁止。写工具受全局熔断控制。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "upload_id": _string("本次上传的唯一编号（8-64 位字母/数字/_/-）", 64),
         "path": _string("文件在仓库内的目标路径", 500),
         "index": _integer("分片序号（从 0 开始）"),
         "total_chunks": _integer("总分片数（1-128）"),
         "file_sha256": _string("全文件内容的 SHA-256（64 位十六进制）", 64),
         "chunk_base64": _string("本片字节的 base64（解码后至多 32768 字节）", 46000)},
        ["repo", "upload_id", "path", "index", "total_chunks",
         "file_sha256", "chunk_base64"])},
    {"name": "github_commit_staged",
     "description": "大文件分片提交第二步（写）：把 github_stage_chunk "
                    "收齐的分片组装成完整文件，校验 SHA-256 后作为一次"
                    "提交落到目标分支。branch 为 main/master 时硬拒；"
                    "expected_head_sha 必填，与远端当前头不一致即拒绝"
                    "（乐观锁）。校验失败或提交完成后暂存即清除。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "upload_id": _string("github_stage_chunk 用的上传编号", 64),
         "branch": _string("目标分支（不得为 main/master）", 200),
         "message": _string("提交说明", 500),
         "expected_head_sha": _string("提交前远端头的完整 40 位 SHA", 64)},
        ["repo", "upload_id", "branch", "message", "expected_head_sha"])},
    {"name": "github_apply_patch",
     "description": "按块或按行给白名单仓库指定分支的单个文件打补丁并原子提交（写）。"
                    "服务端拉取 expected_head_sha 处的文件内容、按顺序应用 edits 后提交，"
                    "适合修改大文件而不触发单次 MCP 请求体上限。每条 edit 二选一："
                    "1) 按块替换 {old_text, new_text, replace_all(可选)}；"
                    "2) 按行替换 {start_line, end_line, new_text}（1-based 闭区间，"
                    "end_line=start_line-1 表示在 start_line 前插入）。"
                    "所有围栏与 github_commit_files 一致：写开关 V5_GITHUB_WRITES_ENABLED、"
                    "禁 main/master、禁 .github/workflows/、expected_head_sha 乐观锁。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "branch": _string("目标分支（不得为 main/master）", 200),
         "path": _string("要修改的文件路径（禁止 .github/workflows/）", 500),
         "message": _string("提交说明", 500),
         "expected_head_sha": _string("提交前远端头的完整 40 位 SHA", 64),
         "edits": {"type": "array",
                   "description": "按顺序应用的编辑列表（最多 50 条）",
                   "items": {"type": "object",
                             "properties": {
                                 "old_text": {"type": "string"},
                                 "new_text": {"type": "string"},
                                 "replace_all": {"type": "boolean"},
                                 "start_line": {"type": "integer"},
                                 "end_line": {"type": "integer"}},
                             "required": ["new_text"],
                             "additionalProperties": False}}},
        ["repo", "branch", "path", "message", "expected_head_sha", "edits"])},
    # -- MCP 记忆与断续工具（任务交接 + 席位笔记） -----------------------------
    {"name": "memory_write_handoff",
     "description": "写入本任务的跨轮交接条目（干了什么/试过什么/失败了什么/还剩什么），"
                    "供下一轮唤醒或返工时用 memory_list 先读。须过任务授权闸，"
                    "严禁写入令牌或密钥类秘密；可用 supersedes_id 纠正上一条交接。"
                    "任务记录（goal/feedback/version/代次）仍是事实源。",
     "inputSchema": _schema({
         "task_id": _string("目标任务编号", 120),
         "done": _string("本轮已完成的内容（干了什么）", 4000),
         "remaining": _string("还剩什么 / 下一轮接着干什么", 4000),
         "tried": _string("尝试过的方案或排查路径（可选）", 4000),
         "failed": _string("失败的原因或踩坑记录（可选）", 4000),
         "branch": _string("相关开发分支名（可选）", 200),
         "commit_sha": _string("相关提交 SHA（可选）", 64),
         "tags": {"type": "array", "items": {"type": "string"},
                  "description": "标签列表（最多 16 个，可选）"},
         "supersedes_id": _string("纠正并取代的旧记忆编号（同任务，可选）", 120),
         "idempotency_key": _string("防重发编号（可选）：同 key 同内容返原条目", 120)},
        ["task_id", "done", "remaining"])},
    {"name": "memory_write_note",
     "description": "写入当前席位在指定项目下的笔记（跨会话备忘、仓库约定、排查结论等）。"
                    "须过项目/频道授权闸，严禁写入令牌或密钥类秘密；"
                    "席位笔记按作者席位和项目隔离，不跨项目泄漏。",
     "inputSchema": _schema({
         "project_id": _string("归属项目编号", 120),
         "title": _string("笔记标题", 200),
         "content": _string("笔记正文", 8000),
         "channel_id": _string("归属频道编号（可选）", 120),
         "task_id": _string("关联任务编号（须同项目，可选）", 120),
         "tags": {"type": "array", "items": {"type": "string"},
                  "description": "标签列表（最多 16 个，可选）"},
         "supersedes_id": _string("纠正并取代的旧笔记编号（同范围，可选）", 120),
         "idempotency_key": _string("防重发编号（可选）：同 key 同内容返原条目", 120)},
        ["project_id", "title", "content"])},
    {"name": "memory_list",
     "description": "列出当前席位有权读取的记忆/交接条目（默认仅 active，最新在前）。"
                    "领单或返工后应先传 scope='task_handoff' + task_id 读本任务历史交接；"
                    "强制执行任务/项目/频道范围隔离，不跨项目泄漏。",
     "inputSchema": _schema({
         "scope": _string("范围类型：all、task_handoff 或 seat_note（默认 all）", 20),
         "task_id": _string("按任务编号筛选（可选）", 120),
         "project_id": _string("按项目编号筛选（可选）", 120),
         "channel_id": _string("按频道编号筛选（可选）", 120),
         "include_invalidated": _boolean("是否包含已作废/已被取代的条目（默认 false）"),
         "tag": _string("按单个标签筛选（可选）", 40),
         "limit": _integer("返回条数上限（默认 20，最多 100）"),
         "offset": _integer("分页偏移（默认 0）")})},
    {"name": "memory_get",
     "description": "按 memory_id 读取单条记忆/交接详情（须过项目/频道/任务授权闸）。",
     "inputSchema": _schema({
         "memory_id": _string("记忆条目编号", 120)}, ["memory_id"])},
    {"name": "memory_invalidate",
     "description": "作废或纠正一条已过时/错误的记忆条目（标记为 invalidated 并记录原因，"
                    "可选挂接同范围的 replacement_memory_id）。",
     "inputSchema": _schema({
         "memory_id": _string("要作废的记忆条目编号", 120),
         "reason": _string("作废或纠正原因", 500),
         "replacement_memory_id": _string("替代的新记忆条目编号（同范围，可选）", 120)},
        ["memory_id", "reason"])},
    # -- 高层业务复合工具（全部只读） ------------------------------------------
    {"name": "github_check_pr",
     "description": "一次检查白名单仓库指定 PR 的完整状态（只读复合工具）："
                    "聚合 get_pr + get_pr_checks + list_pr_comments，"
                    "返回 PR 基本状态、CI/检查结论、评论摘要与可合状态判断。"
                    "若 check-runs 接口因令牌无 Checks 权限返回 403，"
                    "自动优雅降级为 workflow-runs 状态，不报错中断。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内）", 120),
         "pr_number": _integer("PR 编号")},
        ["repo", "pr_number"])},
    {"name": "task_summary",
     "description": "汇总本席当前所有未完任务（只读复合工具），按状态分组为："
                    "待领（pending_claim）、在办（in_progress）、"
                    "审查中（in_review）、待裁定（awaiting_decision），"
                    "含任务 id、标题、状态、轮次、版本与租约信息。",
     "inputSchema": _schema({
         "project_id": _string("按项目编号筛选（可选）", 120)})},
    {"name": "project_status",
     "description": "一次获取项目快照（只读复合工具）：返回默认/指定白名单仓库的 "
                    "main 头 SHA、未合 PR 列表、最近已合 PR 列表，以及本席待办任务计数。",
     "inputSchema": _schema({
         "repo": _string("仓库 owner/name（白名单内，可选，默认平台仓）", 120),
         "branch": _string("主分支名（可选，默认 main）", 200),
         "project_id": _string("统计本席待办时按项目编号筛选（可选）", 120),
         "recent_merged_limit": _integer("最近已合 PR 返回条数（可选，1-20，默认 5）")})},
    {"name": "get_work_context",
     "description": "一次读取席位工作上下文（只读复合工具）：返回本席待领/在办任务及租约、"
                    "分配给本席的待审任务，以及最近事件；不修改任务状态。",
     "inputSchema": _schema({
         "agent_id": _string("要读取的席位 Agent id（可选，默认自己；仅 owner 可读其他席位）", 120),
         "project_id": _string("按项目编号筛选（可选）", 120),
         "event_limit": _integer("最近事件返回条数（可选，1-20，默认 10）")})},
]

def _session_live_tool_defs(scope_label):
    """App 会话直播双工具：owner 与 coordinator 各一份同名定义
    （coordinator 受 grant 限制，dispatch 统一判定）。"""
    return [
        {"name": "session_live_snapshot",
         "description": f"（{scope_label}）单席位会话直播快照（轮询）：返回该席位"
                        "当前会话、文本帧（不带 after_seq 给最近 limit 帧，带则给游标后"
                        "的帧）、最近远程输入与任务动态。席位未上报会话时 session 为"
                        "null、frames 为空。普通 agent 不可见不可调。",
         "inputSchema": _schema({
             "agent_id": _string("席位 Agent id", 120),
             "after_seq": _integer("帧游标：只返回 seq 大于此值的帧（可选）"),
             "limit": _integer("帧最多返回多少条（默认 50，最多 100）")},
            ["agent_id"])},
        {"name": "session_live_input",
         "description": f"（{scope_label}）给单席位下发会话直播远程输入：instruction"
                        "文本指令 / tap 点按（x/y 为 0..1 归一化坐标）/ key 按键。"
                        "输入排队等待席位 session_live_poll_inputs 拉取并 ack；"
                        "带 session_id 时须与席位当前会话一致，否则拒绝下发。"
                        "idempotency_key 防重复下发。普通 agent 不可见不可调。",
         "inputSchema": _schema({
             "agent_id": _string("席位 Agent id", 120),
             "kind": _string("instruction、tap 或 key", 20),
             "text": _string("指令文本（kind=instruction 时必填）", 2000),
             "x": _number("点按横坐标 0..1（kind=tap 时必填）"),
             "y": _number("点按纵坐标 0..1（kind=tap 时必填）"),
             "key": _string("按键名（kind=key 时必填）", 40),
             "session_id": _string("目标会话 id（可选，须与当前会话一致）", 120),
             "idempotency_key": _string("防重发编号（可选）", 120)},
            ["agent_id", "kind"])},
    ]


OWNER_TOOL_DEFS = [
    {"name": "start_task",
     "description": "（项目负责人专用）派一个新任务。goal 写清楚要做什么。"
                    "agent 可空：不填则任务进公开队列，任意席位先到先领；"
                    "reviewer 可空：不填则审查进公开审查池（仅 coordinator "
                    "席位可领，执行者本人不得领）。"
                    "cloud_channel_id 是发起派单所在的云端频道上下文；"
                    "project_id 仅标记任务归属。idempotency_key 避免重复派单。",
     "inputSchema": _schema({
         "project_id": _string("任务归属项目编号或名称", 120),
         "cloud_channel_id": _string("发起派单所在的云端频道编号（席位路由上下文）", 120),
         "goal": _string("要做什么、做到什么程度", 20000),
         "agent": _string("负责开发的 Agent id（可选，不填进公开队列）", 120),
         "pool_label": _string("号池组标签（可选；填写后由号池自动选号，忽略 agent）", 120),
         "pool_task_type": _string("号池任务类型：work 或 review（可选，默认 work）", 20),
         "reviewer": _string("审查的 Agent id（可选，不填进公开审查池）", 120),
         "kind": _string("任务类型：work（默认）或 review（正式派审查单，须带 parent_task_id，agent 即指定审查人）", 10),
         "parent_task_id": _string("被审的开发任务编号（kind=review 时必填）", 120),
         "title": _string("任务标题（可选，不填就用 goal 第一行）", 100),
         "channel_id": _string("派单来源频道编号（回链，可选，缺省用 cloud_channel_id）", 120),
         "source_message_id": _string("派单来源消息编号（回链，可选）", 120),
         "depends_on": {"type": "array", "items": {"type": "string"},
                        "description": "前置任务 task_id 列表（可选）：全部完成前本任务不可领取；前置被取消时本任务自动取消"},
         "idempotency_key": _string("防重发编号（可选）", 120)},
        ["project_id", "goal"])},
    {"name": "get_task",
     "description": "（项目负责人专用）查一个任务的完整状态和事件。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "include_events": _boolean("是否附带最近事件")}, ["task_id"])},
    {"name": "get_task_field",
     "description": "（项目负责人专用）按偏移分页读取一个任务的长文本字段"
                    "（goal/title/summary/feedback）：结果上限把超大记录替换为"
                    "存根时，用存根里的 task_id 经此接口分块取回全文。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "field": _string("字段名：goal、title、summary 或 feedback", 20),
         "offset": _integer("起始偏移（字符，默认 0）"),
         "limit": _integer("最多返回多少字符（默认 2000，最多 4000）")},
        ["task_id", "field"])},
    {"name": "get_event_field",
     "description": "（项目负责人专用）按偏移分页读取一条事件的长文本"
                    "（text）：事件记录被结果上限替换为存根时，用存根里的"
                    " seq 经此接口分块取回全文。",
     "inputSchema": _schema({
         "seq": _integer("事件序号"),
         "field": _string("字段名：text（默认）", 20),
         "offset": _integer("起始偏移（字符，默认 0）"),
         "limit": _integer("最多返回多少字符（默认 2000，最多 4000）")},
        ["seq"])},
    {"name": "get_instance_field",
     "description": "监督快照中席位实例记录被替换为存根时，用存根里的"
                    " agent_id + instance_id 经此接口分块取回字段全文"
                    "（可见范围与监督快照一致）。",
     "inputSchema": _schema({
         "agent_id": _string("席位 Agent id", 120),
         "instance_id": _string("实例 id", 260),
         "field": _string("字段名（如 alias）", 40),
         "project_id": _string("限定项目（可选，须在授权范围内）", 120),
         "offset": _integer("起始偏移（字符，默认 0）"),
         "limit": _integer("最多返回多少字符（默认 2000，最多 4000）")},
        ["agent_id", "instance_id", "field"])},
    {"name": "get_claim_field",
     "description": "监督快照中消息认领聚合记录被替换为存根时，用存根里的"
                    " channel_id + state 经此接口分块取回字段全文"
                    "（可见范围与监督快照一致）。",
     "inputSchema": _schema({
         "channel_id": _string("频道 id", 120),
         "state": _string("认领状态", 40),
         "field": _string("字段名（如 n）", 40),
         "project_id": _string("限定项目（可选，须在授权范围内）", 120),
         "offset": _integer("起始偏移（字符，默认 0）"),
         "limit": _integer("最多返回多少字符（默认 2000，最多 4000）")},
        ["channel_id", "state", "field"])},
    {"name": "get_quota_field",
     "description": "监督快照中额度记录被替换为存根时，用存根里的"
                    " agent_id 经此接口分块取回字段全文（如 last_report）"
                    "（可见范围与监督快照一致）。",
     "inputSchema": _schema({
         "agent_id": _string("Agent id", 120),
         "field": _string("字段名（如 last_report）", 40),
         "project_id": _string("限定项目（可选，须在授权范围内）", 120),
         "offset": _integer("起始偏移（字符，默认 0）"),
         "limit": _integer("最多返回多少字符（默认 2000，最多 4000）")},
        ["agent_id", "field"])},
    {"name": "list_tasks",
     "description": "（项目负责人专用）列出任务（最新在前）。默认只列 work；"
                    "kind=review/pack/all 配合 parent_task_id/state/reviewer "
                    "可发现子单（如某任务的审查子单，含完整 id、版本、固定 SHA、轮次）。",
     "inputSchema": _schema({
         "project_id": _string("只看某个项目（可选）", 120),
         "kind": _string("任务类型：work（默认）、review、pack 或 all", 10),
         "parent_task_id": _string("只看某个父任务的子单（查审查子单时用父任务 id）", 120),
         "state": _string("只看某个状态（如 queued、claimed、done、cancelled）", 20),
         "reviewer": _string("按审查者 Agent id 过滤（审查子单的执行者）", 120),
         "limit": _integer("最多返回多少条（默认 50，最多 200）"),
         "offset": _integer("跳过多少条（默认 0）"),
         "after_task_id": _string("续页游标：上一页最后一行的 task_id，返回其后的行（可选）", 120)})},
    {"name": "list_agents",
     "description": "（项目负责人专用）列出全部 Agent 名录（含 scopes、启用状态与聚合 presence）。",
     "inputSchema": _schema({
         "project_id": _string("只看某个项目（可选）", 120)})},
    {"name": "create_agent",
     "description": "（项目负责人专用）创建服务端席位并一次性签发令牌；服务端只保存令牌哈希。",
     "inputSchema": _schema({
         "agent_id": _string("新席位 ID", 120),
         "name": _string("显示名称", 100),
         "scopes": {"type": "array", "items": {"type": "string"},
                    "description": "权限：agent、owner、coordinator；默认 agent"},
         "roles": {"type": "array", "items": {"type": "string"},
                   "description": "任务角色列表；可选"},
         "channel_ids": {"type": "array", "items": {"type": "string"},
                         "description": "创建后加入的频道 ID；可选"}},
        ["agent_id", "name"])},
    {"name": "update_agent",
     "description": "（项目负责人专用）更新席位名称、scopes、roles、enabled 或 tool_profile。最后一个 owner 和有未结任务的席位受保护。",
     "inputSchema": _schema({
         "agent_id": _string("席位 ID", 120),
         "name": _string("新显示名称", 100),
         "scopes": {"type": "array", "items": {"type": "string"}},
         "roles": {"type": "array", "items": {"type": "string"}},
         "enabled": _boolean("是否启用"),
         "tool_profile": _string("静态 Worker 工具配置；空字符串恢复全量", 80)},
        ["agent_id"])},
    {"name": "delete_agent",
     "description": "（项目负责人专用）软删除席位并撤销令牌；任务和消息历史保留。最后一个 owner 或仍关联未结任务的席位不可删除。",
     "inputSchema": _schema({"agent_id": _string("席位 ID", 120)}, ["agent_id"])},
    {"name": "delete_seat",
     "description": "（owner/coordinator 专用）删除席位：disable 并清 alias/令牌/频道成员/号池成员，审计与历史任务归属保留；重复删除幂等返回 already_deleted。二次确认：confirm_agent_id 必须与 agent_id 完全一致。owner/app、最后一个 owner 或有在途 claimed 单的席位不可删除。",
     "inputSchema": _schema({
         "agent_id": _string("席位 ID", 120),
         "confirm_agent_id": _string("二次确认：重复填写 agent_id", 120)},
        ["agent_id", "confirm_agent_id"])},
    {"name": "register_webhook_seat",
     "description": "（项目负责人专用）登记席位的出站 webhook。凭证只存 WakeEngine 私有登记库；回执只给安全状态，不回显 URL、secret 或 header_value。",
     "inputSchema": _schema({
         "agent_id": _string("已存在且启用的席位 ID", 120),
         "webhook_url": _string("该席位接收唤醒的 HTTPS/HTTP webhook URL", 2000),
         "port": _integer("可选：合并进 webhook_url 的端口（1-65535）；"
                          "与 URL 已有端口冲突时 409，无效时 400"),
         "secret": _string("该席位的 HMAC secret（16–200 字符）", 200),
         "event_scopes": {"type": "array", "items": {"type": "string"},
                          "description": "dispatch、review、rework、mention；默认全部"},
         "max_concurrency": _integer("最大并发数"),
         "max_calls": _integer("调用上限"),
         "credits": _string("额度模式：unavailable 或 metered", 20),
         "credit_limit": _integer("metered 模式额度上限"),
         "timeout_seconds": {"type": "number"},
         "slot_lease_seconds": {"type": "number"},
         "trigger_authorized": _boolean("是否允许向该 webhook 发出唤醒"),
         "payload_mode": _string("signed 或 minimal", 20),
         "auth_mode": _string("hmac 或 opaque_header", 30),
         "header_name": _string("opaque_header 模式使用的 header 名", 64),
         "header_value": _string("opaque_header 模式凭证；不会回显", 500),
         "rate_limit": _integer("每窗口速率上限"),
         "window_seconds": _integer("速率窗口秒数"),
         "daily_budget": _integer("每日预算"),
         "budget_window_seconds": _integer("预算窗口秒数"),
         "structured_mentions": _boolean("是否只接受结构化提及"),
         "allowlist": {"type": "array", "items": {"type": "string"}}},
        ["agent_id", "webhook_url", "secret"])},
    {"name": "webhook_seat_status",
     "description": "（项目负责人专用）查看席位 webhook 的安全登记状态；不返回 URL 或任何凭证值。",
     "inputSchema": _schema({"agent_id": _string("席位 ID", 120)}, ["agent_id"])},
    {"name": "rename_seat_id",
     "description": "（仅项目负责人）将一个正式席位 ID 迁移为新 ID；原令牌继续有效，旧 ID 保留 30 天别名且期间不能被占用。存在进行中任务时拒绝改名，排队任务随迁。",
     "inputSchema": _schema({
         "old_id": _string("当前席位 ID", 120),
         "new_id": _string("目标席位 ID", 120)}, ["old_id", "new_id"])},
    {"name": "decide_task",
     "description": "（项目负责人专用）对一个“等你决定”的任务做决定："
                    "done 表示确认完成，cancel 表示取消；对已通过审查"
                    "（approved）的任务可用 close 关闭收口。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "action": _string("done、cancel 或 close", 10),
         "reason": _string("决定理由", 2000),
         "expected_version": _integer("期望的任务版本号（close 必填）"),
         "expected_commit_sha": _string("已审查的提交 SHA（close 必填，绑定审查对象）", 64)},
        ["task_id", "action", "reason"])},
    {"name": "issue_agent_token",
     "description": "（项目负责人专用）给一个 Agent 签发一个新的 WhereverCode 令牌。"
                    "令牌只在本次调用的返回里出现一次，服务端只存哈希，丢了只能"
                    "重新签发。签发给 ChatGPT 这类外部客户端登陆用；令牌继承该"
                    "Agent 的权限。不带 display_name 时目标须已存在且启用"
                    "（防手填 id 打错字建错号）；带 display_name 时目标不存在"
                    "则同一步建号（App 网页席位签发用，自定义站点身份在设备上"
                    "生成、无法预先存在），channel_ids 给了则顺带把该 Agent"
                    "加入这些频道。",
     "inputSchema": _schema({
         "agent_id": _string("要签发的 Agent id（如 chatgpt）", 120),
         "name": _string("令牌名称（如 ChatGPT 登陆），用来分辨令牌", 100),
         "display_name": _string("建号时用的显示名（App 网页席位名；给了才允许自动建号）", 100),
         "channel_ids": {"type": "array", "items": {"type": "string"},
                         "description": "签发后顺带加入的频道 id 列表（可选）"}},
        ["agent_id", "name"])},
    {"name": "create_pairing_code",
     "description": "（项目负责人专用）为一个已有的 Agent 签发一次性配对码。"
                    "配对码只在本次调用的返回里出现一次，服务端只存哈希；"
                    "App 用配对码向 /api/open/v1/pairing/redeem 兑换真正的"
                    "Agent 令牌（兑换一次即作废）。给了 base_url 时另返回"
                    "pairing_link（wherevercode://pair?u=...&c=...），"
                    "可生成二维码让 App 扫码连接，用户不用手填地址和令牌。",
     "inputSchema": _schema({
         "agent_id": _string("要签发配对码的 Agent id，须已存在且启用", 120),
         "name": _string("兑换出的令牌名称（如 iPhone 登陆），用来分辨令牌", 100),
         "base_url": _string("平台对外地址（如 https://host），可选；给了才返回 pairing_link", 2000),
         "ttl_seconds": _integer("配对码有效期秒数（可选，默认 600，钳制 60..3600）")},
        ["agent_id", "name"])},
    {"name": "request_rework",
     "description": "（项目负责人专用）对一个任务请求返工。只记录请求与审计事件，"
                    "不改任务状态：轮次推进仍走审查裁定/机主决定。"
                    "终态与未开工任务不可请求；expected_version 为版本围栏。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "reason": _string("返工理由", 2000),
         "expected_version": _integer("期望的任务版本号（围栏，可选）")},
        ["task_id", "reason"])},
    {"name": "supervision_snapshot",
     "description": "（项目负责人专用）监督聚合只读：任务、事件增量（after_seq 游标、"
                    "有界分页）、席位实例、消息认领聚合、额度（自报，未报为 unknown），"
                    "以及按设备+Agent 分行的轮次覆盖层 device_turns（不跨 Agent 平均进度）。"
                    "activity 是全量活动汇总（不是本页）：持有 claimed 任务即执行中；"
                    "停摆只计超过 900 秒没有任何活动（领单、进度、Hand 轮次、席位在场）"
                    "的执行中席位，不代替执行状态。",
     "inputSchema": _schema({
         "after_seq": _integer("事件增量游标：只返回 seq 大于此值的事件（默认 0，须为 0..2^63-1 的整数）"),
         "limit": _integer("事件最多返回多少条（默认 100，最多 200）"),
         "task_offset": _integer("任务分页偏移（默认 0）；回执 next_task_offset 非空时用它续页"),
         "instances_after": _string("实例续页游标：上一页回执的 next_instances_after（原样回传）", 260),
         "claims_after": _string("认领聚合续页游标：上一页回执的 next_claims_after（原样回传）", 260),
         "quotas_after": _string("额度续页游标：上一页回执的 next_quotas_after（原样回传）", 120),
         "device_turns_after": _string("设备轮次续页游标：上一页回执的 next_device_turns_after（原样回传）", 260),
         "project_id": _string("只看某个项目（可选）", 120)})},
    {"name": "supervision_card",
     "description": "（项目负责人专用）监督卡只读：按席位给出在场 last_action_at、"
                    "已登记实例的库存状态、当前 claimed 任务、排队数。"
                    "持有 claimed 任务即为执行中（executing），不以进度文本为条件。"
                    "活动时刻取领单、最近进度、Hand 轮次回报、席位在场 last-seen 中最新者。"
                    "停摆（stalled）只在持有 claimed 且距该活动超过 900 秒时出现，"
                    "是执行中席位上的警告，不取消 executing。"
                    "租约回到队列后既不是执行中也不是停摆。租约剩余不足 600 秒另计。"
                    "turn 是设备回报的展示覆盖层（轮次、阶段、可核验步骤进度），"
                    "device_groups 按设备列出各 Agent，不跨 Agent 平均进度。"
                    "不改任何数据，也不重算席位在线判定，也不回写任务状态。一张卡一个可见席位。",
     "inputSchema": _schema({})},
    *_session_live_tool_defs("项目负责人专用"),
    {"name": "coordinator_grant",
     "description": "（项目负责人专用）给一个带 coordinator scope 的 Agent 授权："
                    "限定项目，可选再限定频道。授权默认不存在（默认关闭），"
                    "被授权方只能在授权范围内派单与读任务。",
     "inputSchema": _schema({
         "agent_id": _string("被授权的 Agent id（须带 coordinator scope）", 120),
         "project_id": _string("授权项目编号或名称", 120),
         "cloud_channel_id": _string("限定频道编号（可选，不填为整个项目）", 120)},
        ["agent_id", "project_id"])},
    {"name": "coordinator_revoke",
     "description": "（项目负责人专用）撤销 coordinator 授权：可按项目、频道缩小范围，"
                    "不填范围则撤销该 Agent 的全部授权。立即生效。",
     "inputSchema": _schema({
         "agent_id": _string("要撤权的 Agent id", 120),
         "project_id": _string("只撤某个项目（可选）", 120),
         "cloud_channel_id": _string("只撤某个频道（可选）", 120)},
        ["agent_id"])},
    {"name": "coordinator_list_grants",
     "description": "（项目负责人专用）查看某个 Agent 当前有效的 coordinator 授权。",
     "inputSchema": _schema({
         "agent_id": _string("要查看的 Agent id", 120)}, ["agent_id"])},
    {"name": "web_seat_site_upsert",
     "description": "（仅项目负责人）创建或加入统一自定义网页席位：一个平台账号一个稳定席位，"
                    "多设备只是实例。已知站点自动识别驱动，未知站点通用驱动 observe_only。"
                    "账号备注只作区分、绝不填密码；职责 review/dev/chat。"
                    "已有同名席位须 adopt_existing=true 才收养，防冒充。",
     "inputSchema": _schema({
         "name": _string("站点名称（可选，已知站点自动填）", 80),
         "entry_url": _string("入口网址", 2048),
         "login_url": _string("登录网址（可选）", 2048),
         "account_label": _string("账号备注（可选，多账号区分；勿填密码）", 60),
         "duty_role": _string("职责 review/dev/chat（默认 review）", 20),
         "adopt_existing": _boolean("确认收养已有稳定席位（可选）"),
         "channel_ids": {"type": "array", "items": {"type": "string"},
                         "description": "顺带加入的频道 id（可选）"}},
        ["entry_url"])},
    {"name": "web_seat_site_list",
     "description": "（仅项目负责人）列出全部统一自定义站点定义，供其他设备加入已有席位。",
     "inputSchema": _schema({}, [])},
    {"name": "web_seat_alias_merge",
     "description": "（仅项目负责人）把旧 web-custom/桥身份合并到稳定网页席位："
                    "历史保留，旧令牌与结构化引用 canonicalize 到目标，"
                    "排队任务/频道成员/实例迁移。特权身份拒绝合并。",
     "inputSchema": _schema({
         "old_id": _string("旧席位 id", 120),
         "target_id": _string("稳定席位 id", 120),
         "reason": _string("合并理由（可选，审计）", 500)},
        ["old_id", "target_id"])},
    {"name": "seat_set_active_instance",
     "description": "（仅项目负责人）把一个席位的当值实例设为指定 instance_id。"
                    "一个席位至多一个当值实例，再次调用就是改当值。"
                    "instance_id 必须已经用 agent_channel_seat_register 登记，"
                    "且与登记时的 instance 相同。本工具不登记、不心跳、"
                    "不改 seat_instances 那一行。"
                    "没设过当值时没有记录：全部实例待命，不默认抢答。"
                    "instance_id 传空字符串取消当值、回到全部待命。"
                    "coordinator 与普通 agent 不能调用。",
     "inputSchema": _schema({
         "agent_id": _string("席位 Agent id", 120),
         "instance_id": _string("当值实例 id（空字符串=取消当值）", 120)},
        ["agent_id"])},
]


# -- Coordinator tool definitions (P0 management plane, 2026-11-30) --------
# A coordinator is a delegated, scope-limited principal: NOT owner. It sees
# only the tools below, and every call is filtered by its active grants
# (owner-issued, revocable, default none). issue_agent_token, the grant
# tools, and seat_set_active_instance are never in this set. Since the owner's formal authorization of
# 2026-11-30, project-level adjudication IS delegated: decide_task,
# cancel_task, reassign_task and requeue_task are in this set, each bound
# to the caller's active grants (project + optional channel), audited
# with the coordinator as actor, and fenced by expected_version. Global
# admin powers (tokens, grants, other projects) are never delegated.
COORDINATOR_TOOL_DEFS = [
    {"name": "delete_seat",
     "description": "（owner/coordinator 专用）删除席位：disable 并清 alias/令牌/频道成员/号池成员，审计与历史保留；幂等。confirm_agent_id 须与 agent_id 一致；owner/app 与在途 claimed 席位拒绝。",
     "inputSchema": _schema({
         "agent_id": _string("席位 ID", 120),
         "confirm_agent_id": _string("二次确认：重复填写 agent_id", 120)},
        ["agent_id", "confirm_agent_id"])},
    {"name": "start_task",
     "description": "（coordinator 专用，受授权限制）派一个新任务。只能在 owner "
                    "授权的项目（及频道）内派单；指定 agent/reviewer 时必须是该频道成员。"
                    "agent 可空：不填则任务进公开队列，任意席位先到先领；"
                    "reviewer 可空：不填则审查进公开审查池。"
                    "goal 写清楚要做什么；idempotency_key 避免重复派单。",
     "inputSchema": _schema({
         "project_id": _string("任务归属项目编号或名称", 120),
         "cloud_channel_id": _string("发起派单所在的云端频道编号（席位路由上下文）", 120),
         "goal": _string("要做什么、做到什么程度", 20000),
         "agent": _string("负责开发的 Agent id（可选，不填进公开队列）", 120),
         "pool_label": _string("号池组标签（可选；填写后由号池自动选号，忽略 agent）", 120),
         "pool_task_type": _string("号池任务类型：work 或 review（可选，默认 work）", 20),
         "reviewer": _string("审查的 Agent id（可选，不填进公开审查池）", 120),
         "kind": _string("任务类型：work（默认）或 review（正式派审查单，须带 parent_task_id，agent 即指定审查人）", 10),
         "parent_task_id": _string("被审的开发任务编号（kind=review 时必填）", 120),
         "title": _string("任务标题（可选，不填就用 goal 第一行）", 100),
         "source_message_id": _string("派单来源消息编号（回链，可选）", 120),
         "depends_on": {"type": "array", "items": {"type": "string"},
                        "description": "前置任务 task_id 列表（可选）：全部完成前本任务不可领取；前置被取消时本任务自动取消"},
         "idempotency_key": _string("防重发编号（可选）", 120)},
        ["project_id", "goal", "cloud_channel_id"])},
    {"name": "get_task",
     "description": "（coordinator 专用，受授权限制）查一个授权项目内任务的完整状态和事件。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "include_events": _boolean("是否附带最近事件")}, ["task_id"])},
    {"name": "get_task_field",
     "description": "（coordinator 专用，受授权限制）按偏移分页读取一个任务的长文本字段"
                    "（goal/title/summary/feedback）：结果上限把超大记录替换为"
                    "存根时，用存根里的 task_id 经此接口分块取回全文。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "field": _string("字段名：goal、title、summary 或 feedback", 20),
         "offset": _integer("起始偏移（字符，默认 0）"),
         "limit": _integer("最多返回多少字符（默认 2000，最多 4000）")},
        ["task_id", "field"])},
    {"name": "get_event_field",
     "description": "（coordinator 专用，受授权限制）按偏移分页读取一条事件的长文本"
                    "（text）：事件记录被结果上限替换为存根时，用存根里的"
                    " seq 经此接口分块取回全文（事件所属任务须在授权范围内）。",
     "inputSchema": _schema({
         "seq": _integer("事件序号"),
         "field": _string("字段名：text（默认）", 20),
         "offset": _integer("起始偏移（字符，默认 0）"),
         "limit": _integer("最多返回多少字符（默认 2000，最多 4000）")},
        ["seq"])},
    {"name": "get_instance_field",
     "description": "监督快照中席位实例记录被替换为存根时，用存根里的"
                    " agent_id + instance_id 经此接口分块取回字段全文"
                    "（可见范围与监督快照一致）。",
     "inputSchema": _schema({
         "agent_id": _string("席位 Agent id", 120),
         "instance_id": _string("实例 id", 260),
         "field": _string("字段名（如 alias）", 40),
         "project_id": _string("限定项目（可选，须在授权范围内）", 120),
         "offset": _integer("起始偏移（字符，默认 0）"),
         "limit": _integer("最多返回多少字符（默认 2000，最多 4000）")},
        ["agent_id", "instance_id", "field"])},
    {"name": "get_claim_field",
     "description": "监督快照中消息认领聚合记录被替换为存根时，用存根里的"
                    " channel_id + state 经此接口分块取回字段全文"
                    "（可见范围与监督快照一致）。",
     "inputSchema": _schema({
         "channel_id": _string("频道 id", 120),
         "state": _string("认领状态", 40),
         "field": _string("字段名（如 n）", 40),
         "project_id": _string("限定项目（可选，须在授权范围内）", 120),
         "offset": _integer("起始偏移（字符，默认 0）"),
         "limit": _integer("最多返回多少字符（默认 2000，最多 4000）")},
        ["channel_id", "state", "field"])},
    {"name": "get_quota_field",
     "description": "监督快照中额度记录被替换为存根时，用存根里的"
                    " agent_id 经此接口分块取回字段全文（如 last_report）"
                    "（可见范围与监督快照一致）。",
     "inputSchema": _schema({
         "agent_id": _string("Agent id", 120),
         "field": _string("字段名（如 last_report）", 40),
         "project_id": _string("限定项目（可选，须在授权范围内）", 120),
         "offset": _integer("起始偏移（字符，默认 0）"),
         "limit": _integer("最多返回多少字符（默认 2000，最多 4000）")},
        ["agent_id", "field"])},
    {"name": "supervision_snapshot",
     "description": "（coordinator 专用，受授权限制）监督聚合只读：授权范围内的任务、"
                    "事件增量（after_seq 游标、有界分页）、席位实例、消息认领聚合、"
                    "额度（自报，未报为 unknown），以及按设备+Agent 分行的轮次覆盖层"
                    "device_turns（不跨 Agent 平均进度）。"
                    "activity 是授权范围内的全量活动汇总：持有 claimed 即执行中；"
                    "停摆只计超过 900 秒无领单/进度/Hand 轮次/在场活动的执行中席位。",
     "inputSchema": _schema({
         "after_seq": _integer("事件增量游标：只返回 seq 大于此值的事件（默认 0，须为 0..2^63-1 的整数）"),
         "limit": _integer("事件最多返回多少条（默认 100，最多 200）"),
         "task_offset": _integer("任务分页偏移（默认 0）；回执 next_task_offset 非空时用它续页"),
         "instances_after": _string("实例续页游标：上一页回执的 next_instances_after（原样回传）", 260),
         "claims_after": _string("认领聚合续页游标：上一页回执的 next_claims_after（原样回传）", 260),
         "quotas_after": _string("额度续页游标：上一页回执的 next_quotas_after（原样回传）", 120),
         "device_turns_after": _string("设备轮次续页游标：上一页回执的 next_device_turns_after（原样回传）", 260),
         "project_id": _string("只看某个项目（可选，须在授权范围内）", 120)})},
    {"name": "supervision_card",
     "description": "（coordinator 专用，受授权限制）监督卡只读：按授权范围内的席位给出"
                    "在场 last_action_at、已登记实例的库存状态、当前 claimed 任务、"
                    "排队数。持有 claimed 即为执行中；活动时刻取领单、最近进度、"
                    "Hand 轮次回报、席位在场 last-seen 的最新者。停摆只在超过 900 秒"
                    "无上述活动时作为警告，不取消执行中。租约回到队列后不计。"
                    "租约剩余不足 600 秒另计。turn 是设备回报的展示覆盖层；"
                    "device_groups 按设备列出各 Agent，不跨 Agent 平均进度。"
                    "不改任何数据，也不回写任务状态。一张卡一个可见席位。",
     "inputSchema": _schema({})},
    *_session_live_tool_defs("coordinator 专用，受授权限制"),
    {"name": "request_rework",
     "description": "（coordinator 专用，受授权限制）对授权项目内的任务请求返工。"
                    "只记录请求与审计事件，不改任务状态：轮次推进仍走审查裁定/机主决定。"
                    "终态与未开工任务不可请求；expected_version 为版本围栏。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "reason": _string("返工理由", 2000),
         "expected_version": _integer("期望的任务版本号（围栏，可选）")},
        ["task_id", "reason"])},
    {"name": "list_tasks",
     "description": "（coordinator 专用，受授权限制）列出授权项目内的任务（最新在前）。"
                    "默认只列 work；kind=review/pack/all 配合 parent_task_id/state/reviewer "
                    "可在授权范围内发现其他席位的子单（如审查子单，含完整 id、版本、固定 SHA、轮次）。",
     "inputSchema": _schema({
         "project_id": _string("只看某个项目（可选，须在授权范围内）", 120),
         "kind": _string("任务类型：work（默认）、review、pack 或 all", 10),
         "parent_task_id": _string("只看某个父任务的子单（查审查子单时用父任务 id）", 120),
         "state": _string("只看某个状态（如 queued、claimed、done、cancelled）", 20),
         "reviewer": _string("按审查者 Agent id 过滤（审查子单的执行者）", 120),
         "limit": _integer("最多返回多少条（默认 50，最多 200）"),
         "offset": _integer("跳过多少条（默认 0）"),
         "after_task_id": _string("续页游标：上一页最后一行的 task_id，返回其后的行（可选）", 120)})},
    {"name": "list_agents",
     "description": "（coordinator 专用，受授权限制）列出授权范围内的 Agent 名录"
                    "（授权频道成员及可见任务的参与方，含聚合 presence）；范围外 Agent 不出现。",
     "inputSchema": _schema({
         "project_id": _string("只看某个项目（可选，须在授权范围内）", 120)})},
    {"name": "decide_task",
     "description": "（coordinator 专用，受授权限制）对授权项目内待裁定"
                    "（needs_decision）的任务做最终裁定：done 确认完成 / cancel "
                    "取消；对已通过审查（approved）的任务可用 close 关闭收口。"
                    "机主 2026-11-30 正式授权下放；范围由有效 grant 限定"
                    "（项目＋可选频道），裁定记审计事件；expected_version 为版本围栏。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "action": _string("done、cancel 或 close", 20),
         "reason": _string("裁定理由", 2000),
         "expected_version": _integer("期望的任务版本号（close 必填）"),
         "expected_commit_sha": _string("已审查的提交 SHA（close 必填，绑定审查对象）", 64)},
        ["task_id", "action", "reason"])},
    {"name": "cancel_task",
     "description": "（coordinator 专用，受授权限制）关闭授权项目内的任务"
                    "（重复单、误派单清理）：queued / dispatched / claimed / "
                    "needs_decision 可取消，终态拒绝。claimed 取消会清掉认领与租约；"
                    "App 待派发行同步作废。记审计事件；expected_version 为版本围栏。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "reason": _string("关闭理由", 2000),
         "expected_version": _integer("期望的任务版本号（围栏，可选）")},
        ["task_id", "reason"])},
    {"name": "reassign_task",
     "description": "（coordinator 专用，受授权限制）把授权项目内的任务转交给另一个 "
                    "Agent：仅 queued / dispatched / needs_decision；新执行者须是"
                    "任务所属频道的成员（任务带频道时）。记审计事件；"
                    "expected_version 为版本围栏。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "agent": _string("新执行者的 Agent id", 120),
         "reason": _string("转交理由", 2000),
         "expected_version": _integer("期望的任务版本号（围栏，可选）")},
        ["task_id", "agent", "reason"])},
    {"name": "requeue_task",
     "description": "（coordinator 专用，受授权限制）把卡住的任务重新排队：claimed "
                    "且租约已过期，或 dispatched 超过 1 小时未被接走，或 "
                    "needs_decision 且 decision_reason=released（须带 expected_version）"
                    "时回到 queued；租约未过期的 claimed 及其他状态/裁定原因拒绝。"
                    "记审计事件；expected_version 为版本围栏。",
     "inputSchema": _schema({
         "task_id": _string("任务编号", 120),
         "reason": _string("重排理由", 2000),
         "expected_version": _integer("期望的任务版本号（围栏；needs_decision(released) 必填，其他场景可选）")},
        ["task_id", "reason"])},
]


# -- strict argument validation (task 3a688455 / ledger L15) ---------------
# For the task-write tools below, an unknown argument key is a hard
# error, never silently ignored: the historical failure was a submit
# that passed commit_sha instead of commit and had its evidence
# silently dropped, stranding three tasks in unclosable reviews.
# Allowed keys are the union of the tool's declared schemas across the
# agent / owner / coordinator tool sets.
_STRICT_ARG_TOOLS = ("submit_result", "claim_task", "report_progress",
                     "start_rework", "decide_task", "rebind_submission",
                     "rename_seat_id")


def _strict_arg_keys():
    allowed = {}
    for defs in (AGENT_TOOL_DEFS, OWNER_TOOL_DEFS, COORDINATOR_TOOL_DEFS):
        for tool_def in defs:
            if tool_def["name"] in _STRICT_ARG_TOOLS:
                props = tool_def["inputSchema"].get("properties") or {}
                allowed.setdefault(tool_def["name"], set()).update(props)
    return allowed


_STRICT_ARG_KEYS = _strict_arg_keys()


# -- WebSocket (RFC 6455) channel subscriptions (P3, 2026-11-11) ------------
# Why WS, not outbound webhook: the App runs on a phone with no public
# address, so the endpoint cannot push to it — the App must connect out.
# One long-lived connection per subscriber; the endpoint pushes a
# {"type":"message", ...} event on every post_message. Polling stays only
# as the disconnect fallback (the App falls back to 15 s polling when the
# socket drops). This is a subscribe-only socket: posting still goes
# through MCP tools/call (agent_channel_post).
_WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
_WS_PING_INTERVAL = 20  # seconds of silence before the server pings


def _ws_accept_key(key):
    digest = hashlib.sha1((key + _WS_GUID).encode("ascii")).digest()
    return base64.b64encode(digest).decode("ascii")


def _ws_encode_frame(payload, opcode=0x1):
    """Server -> client frame. Never masked (RFC 6455 §5.1)."""
    header = bytearray([0x80 | opcode])
    n = len(payload)
    if n < 126:
        header.append(n)
    elif n < 65536:
        header.append(126)
        header += struct.pack(">H", n)
    else:
        header.append(127)
        header += struct.pack(">Q", n)
    return bytes(header) + payload


def _ws_encode_text(text):
    return _ws_encode_frame(text.encode("utf-8"), 0x1)


class _WsConn:
    """Minimal server-side WebSocket frame reader.

    Client frames are always masked. Handles fragmentation (accumulates
    until FIN) and the 126/127 length forms. Control frames (ping/pong/
    close) are returned as-is; the caller decides what to do. Raises
    EOFError on a clean EOF, socket.timeout on idle (the caller's ping
    trigger) and OSError on a broken socket.
    """

    def __init__(self, sock, max_frame_bytes=None):
        self.sock = sock
        self._buf = bytearray()
        self.max_frame_bytes = max_frame_bytes

    def _read_exact(self, n):
        while len(self._buf) < n:
            chunk = self.sock.recv(65536)
            if not chunk:
                raise EOFError("connection closed")
            self._buf += chunk
        out = bytes(self._buf[:n])
        del self._buf[:n]
        return out

    def recv_frame(self):
        opcode = None
        payload = bytearray()
        while True:
            h = self._read_exact(2)
            fin = h[0] & 0x80
            op = h[0] & 0x0F
            masked = h[1] & 0x80
            ln = h[1] & 0x7F
            if ln == 126:
                ln = struct.unpack(">H", self._read_exact(2))[0]
            elif ln == 127:
                ln = struct.unpack(">Q", self._read_exact(8))[0]
            if (self.max_frame_bytes is not None
                    and ln > self.max_frame_bytes):
                raise ValueError("WebSocket frame too large")
            mask = self._read_exact(4) if masked else None
            data = bytearray(self._read_exact(ln)) if ln else bytearray()
            if mask:
                for i in range(len(data)):
                    data[i] ^= mask[i % 4]
            if op in (0x8, 0x9, 0xA):  # control frames are never fragmented
                return op, bytes(data)
            if opcode is None:
                opcode = op
            payload += data
            if (self.max_frame_bytes is not None
                    and len(payload) > self.max_frame_bytes):
                raise ValueError("WebSocket message too large")
            if fin:
                return opcode, bytes(payload)


class ChannelHub:
    """Live WebSocket subscribers per channel.

    One hub per server process. A subscriber is a (channel_id, writer)
    pair; the writer is a callable taking one event dict and sending it
    as a WS text frame. Publishing never blocks the posting caller on a
    dead socket: a writer that raises is unsubscribed.
    """

    def __init__(self):
        self._lock = threading.Lock()
        self._subs = {}  # channel_id -> set of writers

    def subscribe(self, channel_id, writer):
        with self._lock:
            self._subs.setdefault(channel_id, set()).add(writer)

    def unsubscribe(self, channel_id, writer):
        with self._lock:
            writers = self._subs.get(channel_id)
            if writers is not None:
                writers.discard(writer)
                if not writers:
                    del self._subs[channel_id]

    def publish(self, channel_id, message):
        """message: the stored message dict (post_message return value)."""
        event = {"type": "message", "channel_id": channel_id, "message": message}
        with self._lock:
            writers = list(self._subs.get(channel_id, ()))
        for writer in writers:
            try:
                writer(event)
            except Exception:
                self.unsubscribe(channel_id, writer)

    def subscriber_count(self, channel_id):
        with self._lock:
            return len(self._subs.get(channel_id, ()))


# Worker-facing discovery catalog AND call allowlist. tools/list shows only
# these tools to Worker seats, and tools/call enforces the same list, so an
# unlisted agent-scope tool is rejected as unknown (ChatGPT P1-1 r1).
# 规格（Funk 2026-12-08 签批，P1-1 规格修订）：白名单 = 显示 + 调用的唯一
# 事实来源；默认全量 69 项为最小可用基线，数量不作硬指标。
# P2（E1 静态席位 Profile）：按工种分固定清单，席位经 agents.tool_profile
# 指派；未指派（空）= worker_full，行为与 P1-1 基线完全一致。不做按任务
# 类型动态放行（MCP 客户端缓存 + 同席并发踩踏）。worker_core 24 项达成
# 25 项以下；worker_review 为 28 项最小纯审查集（2026-12-13 阶段2由 60
# 收敛：只留领单/进度/提交、只读 GitHub 核查、频道与席位运行时，删
# memory/cancel_review/onboard/start_rework 等开发面工具，生产核查审查
# 席近期零调用被删工具）；worker_code 含全部 GitHub 工具，进一步瘦身
# 靠 E2 GitHub 粗粒度聚合（另单）。
_WORKER_CORE_TOOLS = (
    "onboard", "inbox_poll", "list_my_tasks", "claim_task", "start_rework",
    "report_progress", "heartbeat", "submit_result", "task_summary",
    "get_work_context", "release_task",
    "attach_delivery_diff", "get_delivery_diff",
    "memory_list", "memory_get", "memory_write_handoff", "memory_write_note",
    "memory_invalidate", "cancel_review",
    "agent_channel_list", "agent_channel_post", "agent_channel_messages",
    "rotate_my_token",
    "project_status",
)
_WORKER_GITHUB_READ_TOOLS = (
    "github_check_pr", "github_read_file", "github_get_workflow_logs",
    "github_get_pr", "github_list_tree", "github_list_prs",
    "github_search_code", "github_list_workflow_runs",
    "github_list_pr_comments", "github_get_commit", "github_list_commits",
    "github_compare", "github_branch_head", "github_get_issue",
    "github_list_issues", "github_get_commit_checks", "github_get_pr_checks",
    "github_get_workflow_run",
)
_WORKER_GITHUB_WRITE_TOOLS = (
    "github_open_pr", "github_create_pr_review", "github_rerun_workflow",
    "github_commit_files", "github_commit_staged", "github_stage_chunk",
    "github_apply_patch", "github_update_pr", "github_create_issue",
    "github_comment_issue", "github_create_branch",
)
_WORKER_SEAT_TOOLS = (
    "agent_channel_seat_register", "seat_get_active_instance",
    "list_seat_pools", "list_pool_members", "set_pool_member_enabled",
    "delete_pool_member",
    # Web-seat runtime: without join/claim/heartbeat a full-profile
    # seat can read and post but can never claim a doorbell message,
    # so it sits in the channel mute (2026-12-09 custom-seat fix).
    "agent_channel_join", "agent_channel_open_dm",
    "agent_channel_claim", "agent_channel_claim_renew",
    "agent_channel_claim_release",
    "agent_channel_seat_heartbeat", "agent_channel_seat_unregister",
    "agent_channel_seat_instances",
    "session_live_publish", "session_live_poll_inputs",
    "session_live_ack_input",
)
_DEFAULT_WORKER_TOOL_NAMES = (
    _WORKER_CORE_TOOLS + _WORKER_GITHUB_READ_TOOLS
    + _WORKER_GITHUB_WRITE_TOOLS + _WORKER_SEAT_TOOLS
    + ("web_seat_site_get",)
)
# Minimal pure-review set (28): claim/progress/submit a review, read the
# delivery and the repo (read-only GitHub, zero writes), and the channel
# seat runtime. Web seats bind the connector and the embedded/bridge
# instance to the same identity, so the seat runtime
# (register/heartbeat/claim/active-instance) must stay or the duty gate
# could never be exercised by the seat itself. Deliberately NOT a
# superset of worker_core: memory_*, cancel_review, onboard,
# start_rework, attach_delivery_diff, rotate_my_token, project_status
# and the wider GitHub/seat surfaces are development or coordinator
# tools a reviewer must not hold.
_WORKER_REVIEW_TOOLS = (
    "list_my_tasks", "claim_task", "report_progress", "heartbeat",
    "submit_result", "release_task", "get_work_context",
    "get_delivery_diff", "inbox_poll",
    "github_get_pr", "github_compare", "github_read_file",
    "github_branch_head", "github_get_commit", "github_list_tree",
    "github_search_code", "github_get_pr_checks",
    "agent_channel_list", "agent_channel_messages", "agent_channel_post",
    "agent_channel_claim", "agent_channel_claim_renew",
    "agent_channel_claim_release",
    "agent_channel_seat_register", "agent_channel_seat_heartbeat",
    "agent_channel_seat_instances", "seat_get_active_instance",
    "web_seat_site_get",
)
_WORKER_PROFILES = {
    "worker_core": frozenset(_WORKER_CORE_TOOLS),
    "worker_review": frozenset(_WORKER_REVIEW_TOOLS),
    "worker_code": frozenset(
        _WORKER_CORE_TOOLS + _WORKER_GITHUB_READ_TOOLS
        + _WORKER_GITHUB_WRITE_TOOLS + _WORKER_SEAT_TOOLS
        + ("web_seat_site_get",)),
    "worker_chat": frozenset((
        "agent_channel_list", "agent_channel_post", "agent_channel_messages",
        "web_seat_site_get") + _WORKER_SEAT_TOOLS),
    "worker_full": frozenset(_DEFAULT_WORKER_TOOL_NAMES),
}


_WARNED_UNKNOWN_WORKER_TOOLS = set()
_WARNED_UNKNOWN_WORKER_PROFILES = set()


def _worker_tool_names(agent=None):
    # 解析顺序：席位 Profile 定基线，V5_WORKER_TOOLS 作部署级上限取交集
    # （只能收窄、不能放宽）。空值约定（P1-1 规格修订，Funk 2026-12-08
    # 签批）：V5_WORKER_TOOLS 未设置、为空串、或解析后为空集合（仅空白/
    # 逗号）时不设上限，绝不出现空白名单把 Worker 全部锁死。未知工具名
    # 忽略并记告警；未知 Profile 名回退 worker_full 并记告警，同样不锁死。
    # 交集语义：白名单只收窄 agent scope；owner/coordinator 工具即使写进
    # 配置，tools/list 按 agent_tools 过滤不可见，_call 按 scope 门先行
    # 拒绝，绝不提权。
    # Static profiles remain opt-in for backward compatibility.  The
    # governance resolver is available to provisioning/lease paths, but a
    # legacy agent record with no stored profile keeps the full catalog.
    profile = ((agent or {}).get("tool_profile") or "").strip()
    base = _WORKER_PROFILES.get(profile)
    if base is None:
        if profile and profile not in _WARNED_UNKNOWN_WORKER_PROFILES:
            _log.warning("未知 tool_profile %s，回退 worker_full", profile)
            _WARNED_UNKNOWN_WORKER_PROFILES.add(profile)
        base = _WORKER_PROFILES["worker_full"]
    # Alias sessions carry the exact intersection of the source and
    # canonical profiles; it can only narrow the named profile.
    cap = (agent or {}).get("tool_cap")
    if cap is not None:
        base = base & frozenset(cap)
    configured = os.environ.get("V5_WORKER_TOOLS")
    if configured is None:
        return base
    names = frozenset(name.strip() for name in configured.split(",") if name.strip())
    if not names:
        return base
    known = set()
    for defs in (AGENT_TOOL_DEFS, COORDINATOR_TOOL_DEFS, OWNER_TOOL_DEFS):
        known.update(d["name"] for d in defs)
    for name in sorted(names - known - _WARNED_UNKNOWN_WORKER_TOOLS):
        _log.warning("V5_WORKER_TOOLS 忽略未知工具名：%s", name)
        _WARNED_UNKNOWN_WORKER_TOOLS.add(name)
    return base & names


class MCPService:
    """JSON-RPC 2.0 over Streamable HTTP. Stateless per request."""

    def __init__(self, store, hub=None, adapter=None, seats=None,
                 wake_outbox=None):
        self.store = store
        self._hub = hub  # None: no live push (WS subscribe still works)
        self.seats = seats or SeatRegistry(store, hub)
        # P4: AWM adapter in front of Store. None keeps existing call sites.
        # Tool maps below are unchanged, so tools/list stays the same.
        self._awm = adapter
        # Webhook-seat auto-wake outbox. Optional: existing assemblies
        # that do not attach one keep the App-seat-only dispatch behavior.
        self.wake_outbox = wake_outbox
        # Bound port of the optional separate webhook listener; main()
        # sets it after a successful bind, None = listener disabled.
        self.webhook_listener_port = None
        if wake_outbox is not None:
            store.attach_wake_outbox(wake_outbox)
        self.agent_tools = {d["name"]: d for d in AGENT_TOOL_DEFS}
        self.owner_tools = {d["name"]: d for d in OWNER_TOOL_DEFS}
        self.coordinator_tools = {d["name"]: d for d in COORDINATOR_TOOL_DEFS}
        self.telemetry = ToolTelemetry()
        self.profile_leases = ProfileLeaseManager()
        # Recovery ledger reconciliation (37e4903b): rebuild flow
        # state from the on-disk ledger + task rows BEFORE the C3
        # sweep, so a task released by recovery can be dispatched by
        # the sweep in the same boot, and a task that must block is
        # blocked before the sweep can enqueue it. Idempotent.
        # Round 2 (GPT review 91eead6e): a recovery failure must
        # never silently enter normal service. Log the full
        # exception, mark the service not-ready, skip the dispatch
        # sweep, and refuse every tool dispatch (see _dispatch)
        # until the process restarts with a healthy recovery.
        # Readiness is observable via .ready and the
        # /api/open/v1/mcp/health endpoint.
        self._recovery_ok = True
        self.recovery_error = None
        try:
            report = store.recover_task_flow()
            _log.info("task-flow recovery ok: %s", report)
        except Exception as exc:  # noqa: BLE001 - startup must not die silently
            _log.exception("task-flow recovery failed; service not ready")
            self._recovery_ok = False
            self.recovery_error = f"{type(exc).__name__}: {exc}"
        if self._recovery_ok:
            # C3 crash-window recovery: re-enqueue tasks that were created but
            # never dispatched (process died between create and enqueue). The
            # dispatches table is the persistent outbox; enqueue is idempotent.
            try:
                self.seats.sweep_pending_dispatches()
            except Exception:
                pass
        else:
            _log.warning("skipping dispatch sweep: recovery failed")

    @property
    def ready(self):
        """False when startup task-flow recovery failed: dispatch is
        blocked and /health reports not-ready until restart."""
        return self._recovery_ok

    # -- transport -----------------------------------------------------------
    def handle(self, payload, agent):
        """payload: parsed JSON-RPC request dict. agent: None for no-auth
        methods (initialize/ping) or the authenticated agent dict."""
        if not isinstance(payload, dict):
            return self._error(None, -32600, "请求无效")
        method = payload.get("method")
        req_id = payload.get("id")
        params = payload.get("params") or {}
        if not isinstance(params, dict):
            return self._error(req_id, -32600, "params 必须是对象")
        # Session-seat presence: any call that already passed token auth.
        # initialize / ping / notifications skip auth, so agent is None.
        if agent is not None:
            self._note_session_presence(agent, method, params)
        if method == "notifications/initialized":
            return None  # no response, HTTP 202 empty
        if method == "initialize":
            version = params.get("protocolVersion") or "2024-11-05"
            if not isinstance(version, str):
                version = "2024-11-05"
            return self._result(req_id, {
                "protocolVersion": version,
                "capabilities": {"tools": {"listChanged": False}},
                "serverInfo": {"name": SERVER_NAME, "version": VERSION},
                "instructions": "这是 WhereverCode 平台端点：任务队列 + 频道。"
                                "先调 tools/list 看能用的工具，再调 tools/call 做事。"
                                "任务走领单—进度—交单的流程，租约 2 小时，"
                                "heartbeat 只续租不报进度。"})
        if method == "ping":
            return self._result(req_id, {})
        if method in ("message/send", "tasks/get", "tasks/resubscribe"):
            # A2A (minimal): top-level JSON-RPC methods, not MCP tools.
            # Auth is enforced by do_POST for every non-exempt method;
            # the None guard here covers direct Service.handle callers.
            if agent is None:
                return self._error(req_id, -32001, "需要先提供令牌")
            return self._a2a(req_id, agent, method, params)
        if method == "tools/list":
            # Worker discovery is narrower than the full catalog, and _call
            # enforces the same allowlist, so an omitted tool is rejected
            # as unknown to the caller (ChatGPT P1-1 r1).
            if agent is None:
                by_name = dict(self.agent_tools)
            elif "owner" in agent["scopes"]:
                by_name = dict(self.agent_tools)
                by_name.update(self.coordinator_tools)
                by_name.update(self.owner_tools)
            elif "coordinator" in agent["scopes"]:
                by_name = dict(self.agent_tools)
                by_name.update(self.coordinator_tools)
            else:
                visible = _worker_tool_names(agent)
                by_name = {name: self.agent_tools[name]
                           for name in visible if name in self.agent_tools}
            tools = [self._oauth_tool_metadata(tool)
                     for tool in by_name.values()]
            return self._result(req_id, {"tools": tools})
        if method == "tools/search":
            if agent is None:
                return self._error(req_id, -32001, "需要先提供令牌")
            query = params.get("query", "")
            limit = params.get("limit", 20)
            if "owner" in agent["scopes"]:
                visible_defs = list(self.agent_tools.values()) + list(self.coordinator_tools.values()) + list(self.owner_tools.values())
            elif "coordinator" in agent["scopes"]:
                visible_defs = list(self.agent_tools.values()) + list(self.coordinator_tools.values())
            else:
                visible = _worker_tool_names(agent)
                visible_defs = [self.agent_tools[name] for name in visible if name in self.agent_tools]
            return self._result(req_id, {"tools": [self._oauth_tool_metadata(tool) for tool in search_tools(visible_defs, query, limit)]})
        if method == "tools/call":
            if agent is None:
                return self._error(req_id, -32001, "需要先提供令牌")
            return self._call(req_id, agent, params)
        return self._error(req_id, -32601, f"未知方法：{method}")

    def _note_session_presence(self, agent, method, params):
        tool_name = method if isinstance(method, str) else ""
        tool_args = {}
        is_tool_call = False
        if method == "tools/call" and isinstance(params, dict):
            name = params.get("name")
            if isinstance(name, str) and name.strip():
                tool_name = name.strip()
                is_tool_call = True
            raw_args = params.get("arguments")
            if isinstance(raw_args, dict):
                tool_args = raw_args
        try:
            self.store.note_session_presence(agent.get("id"), tool_name)
            if is_tool_call:
                task_id = tool_args.get("task_id")
                project_id = tool_args.get("project_id")
                parts = [f"调用 {tool_name}"]
                if isinstance(task_id, str) and task_id.strip():
                    parts.append(f"任务 {task_id.strip()[:8]}")
                path_arg = tool_args.get("path") or tool_args.get("filename")
                if isinstance(path_arg, str) and path_arg.strip():
                    parts.append(path_arg.strip()[:60])
                elif isinstance(tool_args.get("branch"), str) and tool_args.get("branch").strip():
                    parts.append(f"分支 {tool_args.get('branch').strip()[:48]}")
                self.store.record_tool_event(
                    agent_id=agent.get("id"),
                    tool_name=tool_name,
                    agent_name=agent.get("name") or "",
                    task_id=task_id if isinstance(task_id, str) else None,
                    project_id=project_id if isinstance(project_id, str) else None,
                    summary=" · ".join(parts),
                )
        except Exception:
            return

    @staticmethod
    def _oauth_tool_metadata(tool):
        """Describe the OAuth requirement without changing legacy tool schemas."""
        result = annotate_tool_defs([tool])[0]
        meta = dict(result.get("_meta") or {})
        meta["securitySchemes"] = [{"type": "oauth2", "scopes": ["wherevercode"]}]
        result["_meta"] = meta
        result.setdefault("outputSchema", {"type": "object"})
        return result

    # -- tool calls ------------------------------------------------------------
    def _call(self, req_id, agent, params):
        name = params.get("name")
        args = params.get("arguments")
        if not isinstance(name, str) or not name:
            return self._error(req_id, -32602, "name 不能为空")
        if args is None:
            args = {}
        if not isinstance(args, dict):
            return self._error(req_id, -32602, "arguments 必须是对象")
        if (name not in self.agent_tools and name not in self.owner_tools
                and name not in self.coordinator_tools):
            return self._tool_result(
                req_id, _error_payload("unknown_tool", "请求失败：未知工具"),
                is_error=True)
        if "owner" not in agent["scopes"]:
            if name in self.owner_tools and name not in self.coordinator_tools:
                return self._tool_result(
                    req_id, _error_payload("unknown_tool", "请求失败：未知工具"),
                    is_error=True)
            if (name in self.coordinator_tools
                    and "coordinator" not in agent["scopes"]):
                return self._tool_result(
                    req_id, _error_payload("unknown_tool", "请求失败：未知工具"),
                    is_error=True)
            # Worker call-surface enforcement (ChatGPT P1-1 r1): a Worker
            # (agent scope only) may only call tools in the discovery
            # allowlist. tools/list alone is cosmetic; without this check
            # a Worker could call any hidden agent-scope tool by name.
            # Coordinator/owner callers are unaffected.
            if ("coordinator" not in agent["scopes"]
                    and name in self.agent_tools
                    and name not in _worker_tool_names(agent)):
                return self._tool_result(
                    req_id, _error_payload("unknown_tool", "请求失败：未知工具"),
                    is_error=True)
        wait = self.store.check_rate_limit(
            agent["id"], "poll" if name in RATE_POLL_TOOLS else "tool")
        if wait > 0:
            return self._tool_result(
                req_id, f"调用太频繁，请 {wait} 秒后再试", is_error=True, http_status=429)
        try:
            result = self._dispatch(agent, name, args)
        except PlatformError as exc:
            # Business rejection: HTTP 200 + isError with structured payload.
            # The code that used to ride only in exc.http_status is now
            # surfaced in the payload; the HTTP status stays 200.
            return self._tool_result(
                req_id, _error_payload(exc.code, exc.message), is_error=True)
        except PermissionError as exc:
            # Authorization refusal is a business rejection, not a handler
            # crash: return isError, never a top-level -32603.
            return self._tool_result(
                req_id, _error_payload(
                    "permission_denied", str(exc) or "无权执行该操作"),
                is_error=True)
        except (ValueError, TypeError) as exc:
            return self._tool_result(
                req_id, _error_payload("invalid_argument", f"参数错误：{exc}"),
                is_error=True)
        # supervision_snapshot passes through the generic bound like
        # every other tool: its endpoint contract (per-collection
        # cursors, per-record stubs, _bound_snapshot) already
        # guarantees the envelope fits MAX_RESULT_CHARS by
        # construction, so the generic machinery is a safety net that
        # does not need to fire (2cdb4ea2 r3, coordinator ruling).
        telemetry = getattr(self, "telemetry", None)
        if telemetry is not None:
            telemetry.record(agent.get("id"), name, 0.0,
                             output_bytes=len(json.dumps(result, ensure_ascii=False)))
        return self._tool_result(req_id, result, bound=True, tool_name=name)

    # -- A2A (minimal) ---------------------------------------------------------
    def _publish_task(self, task_id, event, text=None):
        """Push one task-progress event to the task's WS subscribers.
        Never breaks the call that triggered it (hub may be None in tests)."""
        if self._hub is None or not task_id:
            return
        try:
            row = self.store.get_task(task_id)
            if row is None:
                return
            ev = {"type": "task", "task_id": task_id, "event": event,
                  "state": row["state"], "at": _now()}
            if text:
                ev["text"] = text
            self._hub.publish("task:" + task_id, ev)
        except Exception:
            pass

    def _a2a(self, req_id, agent, method, params):
        s = self.store
        wait = s.check_rate_limit(agent["id"])
        if wait > 0:
            err = self._error(req_id, -32000, f"调用太频繁，请 {wait} 秒后再试")
            err["_http_status"] = 429
            return err
        if method == "message/send":
            if not self._recovery_ok:
                # Startup recovery failed: message/send is a write
                # entry that creates tasks. It must be refused like
                # every tool dispatch until the process restarts with
                # a healthy recovery. Read-only A2A methods
                # (tasks/get, tasks/resubscribe) stay available.
                err = self._error(
                    req_id, -32000,
                    "服务未就绪：启动恢复失败，message/send 已阻断")
                err["_http_status"] = 503
                return err
            return self._result(req_id, self._a2a_send(agent, params))
        row = None
        task_id = params.get("id")
        if isinstance(task_id, str) and task_id:
            row = s.get_task(task_id)
        if row is None or not _a2a_visible(row, agent, s):
            return self._error(req_id, -32602, "任务不存在")
        if method == "tasks/get":
            history = params.get("historyLength") or 0
            try:
                history = int(history)
            except (TypeError, ValueError):
                history = 0
            return self._result(
                req_id, _a2a_task(row, s, history_length=max(0, history)))
        if method == "tasks/resubscribe":
            return self._result(req_id, {
                "taskId": row["task_id"],
                "task": _a2a_task(row, s),
                "streamPath": "/api/open/v1/tasks/ws",
                "note": "用卡片里的 url 作基址，接 streamPath + "
                        "?task_id=<id> 订阅进度流（Bearer + Upgrade: websocket）。"
                        "断线后调一次 tasks/get 补快照，再连 WS。"})
        return self._error(req_id, -32601, f"未知方法：{method}")

    def _a2a_send(self, agent, params):
        """message/send: queue one task for a named registered agent.
        The caller names the worker in metadata.assignee; the platform
        does not guess one. Idempotent on metadata.idempotencyKey."""
        s = self.store
        msg = params.get("message")
        if not isinstance(msg, dict):
            raise PlatformError("message 必须是对象")
        parts = msg.get("parts")
        texts = []
        if isinstance(parts, list):
            for p in parts:
                if isinstance(p, dict):
                    t = p.get("text")
                    if isinstance(t, str) and t.strip():
                        texts.append(t)
        goal = _text("\n".join(texts).strip(), "message", MAX_GOAL_CHARS)
        if not goal:
            raise PlatformError("message.parts 里至少要有一段 text")
        meta = params.get("metadata")
        if meta is not None and not isinstance(meta, dict):
            raise PlatformError("metadata 必须是对象")
        meta = meta or {}
        assignee_id = meta.get("assignee")
        if not isinstance(assignee_id, str) or not assignee_id:
            raise PlatformError("assignee 必填：请在 metadata.assignee 里写一个已注册的 Agent id")
        target = s.get_agent(assignee_id)
        if target is None:
            raise PlatformError(f"assignee 不存在：{assignee_id}")
        project_id = meta.get("projectId")
        if project_id is not None and not isinstance(project_id, str):
            raise PlatformError("projectId 必须是字符串")
        title = meta.get("title")
        if title is not None and not isinstance(title, str):
            raise PlatformError("title 必须是字符串")
        key = meta.get("idempotencyKey")
        if key is not None and not isinstance(key, str):
            raise PlatformError("idempotencyKey 必须是字符串")
        row = s.create_task(project_id or "wherevercode", goal, assignee_id,
                            target["name"], title=title,
                            created_by=agent["id"], idempotency_key=key)
        self._publish_task(row["task_id"], "created")
        return _a2a_task(row, s)

    def _session_live_visible(self, agent, target_id):
        """(visible, task_visible) for session_live_snapshot/input:
        owner sees every seat; a coordinator only seats inside its
        grant (itself, grant-channel members, visible-task parties),
        matching supervision_card.  task_visible filters activity."""
        if "owner" in agent["scopes"]:
            return True, None
        s = self.store
        caller = agent["id"]
        tasks = s.coordinator_visible_tasks(caller, None)
        chans = s.coordinator_scope_channels(caller, tasks, project_id=None)
        member_ids = {caller}
        for cid in chans:
            member_ids.update(s.channel_member_ids(cid))
        for t in tasks:
            member_ids.add(t["assignee_id"])
            if t.get("reviewer_id"):
                member_ids.add(t["reviewer_id"])

        def task_visible(task, caller=caller):
            return s.coordinator_task_visible(caller, task)

        return target_id in member_ids, task_visible

    def _dispatch(self, agent, name, a):
        if not self._recovery_ok:
            # Startup recovery failed: the DAG/lease state on disk
            # was never reconciled, so no tool may move tasks until
            # the process restarts with a healthy recovery.
            raise PlatformError(
                "服务未就绪：启动恢复失败（%s），dispatch 已阻断，"
                "请重启进程并检查数据库/恢复账本"
                % (self.recovery_error or "未知原因"),
                503, "service_not_ready")
        if name in _STRICT_ARG_KEYS:
            unknown = sorted(set(a) - _STRICT_ARG_KEYS[name])
            if unknown:
                legal = "、".join(sorted(_STRICT_ARG_KEYS[name]))
                hint = ("；提醒：提交 SHA 的参数名是 commit，不是 commit_sha"
                        if "commit_sha" in unknown else "")
                raise PlatformError(
                    f"{name} 收到未知参数 {'、'.join(unknown)}，已拒绝"
                    f"（未知参数不会再被静默忽略）：该工具只接受这些参数："
                    f"{legal}{hint}", 400, "unknown_parameter")
        s = self.store
        a = _resolve_seat_id_args(s, a)
        agent_id, agent_name = agent["id"], agent["name"]
        task_id = a.get("task_id")
        if name == "onboard":
            from mcp_top3 import onboard
            return onboard(s, agent)
        if name == "inbox_poll":
            from mcp_top3 import inbox_poll
            return inbox_poll(s, agent, a.get("since_cursor", 0), a.get("wait_seconds", 0))
        if name == "cancel_review":
            from mcp_top3 import cancel_review
            return cancel_review(s, agent, task_id, a.get("reason"))
        if task_id is not None and not isinstance(task_id, str):
            raise PlatformError("task_id 格式无效")
        if name == "list_my_tasks":
            s.record_poll(agent_id)
            tasks = s.for_assignee(agent_id)
            sort_mode = a.get("sort")
            if sort_mode is not None:
                if not isinstance(sort_mode, str) or sort_mode.lower() not in ("asc", "desc", "newest", "oldest"):
                    raise PlatformError("sort 仅支持 asc / desc", 400, "invalid_argument")
                if sort_mode.lower() in ("desc", "newest"):
                    tasks = sorted(
                        tasks,
                        key=lambda t: (float(t.get("created_at") or 0), t.get("task_id") or ""),
                        reverse=True,
                    )
            state_filter = a.get("state")
            if state_filter is not None:
                if not isinstance(state_filter, str) or not state_filter.strip():
                    raise PlatformError("state 必须是非空字符串", 400, "invalid_argument")
                sf = state_filter.strip()
                tasks = [t for t in tasks if t.get("state") == sf]
            tid_filter = a.get("task_id")
            if tid_filter is not None:
                if not isinstance(tid_filter, str) or not tid_filter.strip():
                    raise PlatformError("task_id 必须是非空字符串", 400, "invalid_argument")
                tf = tid_filter.strip()
                tasks = [t for t in tasks
                         if t.get("task_id") == tf or str(t.get("task_id") or "").startswith(tf)]
            query = a.get("q")
            if query is not None:
                if not isinstance(query, str):
                    raise PlatformError("q 必须是字符串", 400, "invalid_argument")
                needle = query.strip().lower()
                if needle:
                    tasks = [
                        t for t in tasks
                        if needle in str(t.get("task_id") or "").lower()
                        or needle in str(t.get("title") or "").lower()
                        or needle in str(t.get("goal") or "").lower()
                    ]
            cursor = a.get("cursor") if a.get("cursor") is not None else a.get("resume_cursor")
            if cursor is not None:
                if not isinstance(cursor, str) or not cursor.strip():
                    raise PlatformError("cursor 必须是非空字符串", 400, "invalid_argument")
                cval = cursor.strip()
                idx = next((i for i, t in enumerate(tasks) if t.get("task_id") == cval), None)
                tasks = tasks[idx + 1:] if idx is not None else []
            limit = a.get("limit")
            if limit is not None:
                if type(limit) is not int or not 1 <= limit <= 100:
                    raise PlatformError("limit 必须是 1-100 的整数", 400, "invalid_argument")
                tasks = tasks[:limit]
            compact = a.get("compact", False)
            if not isinstance(compact, bool):
                raise PlatformError("compact 必须是布尔值", 400, "invalid_argument")
            views = [agent_compact_view(t) if compact else agent_view(t, s) for t in tasks]
            return {"tasks": views,
                    "note": "排队的先领；领取后租约 2 小时，超过 2 小时没有动静会回到队伍。"}
        if name == "task_summary":
            project_id = _github_optional_str(a.get("project_id"), "project_id")
            return s.summary_for_assignee(
                agent_id, agent_name=agent_name, project_id=project_id)
        if name == "project_status":
            return _project_status(s, agent, a)
        if name == "get_work_context":
            return _work_context(s, agent, a)
        if name == "claim_task":
            result = s.claim_task(task_id, agent_id, agent_name,
                                   expected_version=a.get("expected_version"),
                                   attempt_id=a.get("attempt_id"),
                                   session_scopes=agent.get("scopes") or [])
            self.profile_leases.acquire(
                agent_id, task_id, resolve_worker_profile(agent), "worker_code")
            self._publish_task(task_id, "claimed")
            return result
        if name == "start_rework":
            result = s.start_rework(task_id, agent_id, agent_name,
                                    expected_version=a.get("expected_version"),
                                    attempt_id=a.get("attempt_id"))
            self._publish_task(task_id, "rework_started")
            return result
        if name == "rebind_submission":
            result = s.rebind_submission(
                task_id, agent_id, agent_name,
                expected_version=a.get("expected_version"),
                commit=a.get("commit"), reason=a.get("reason"),
                evidence_anchor=a.get("evidence_anchor"),
                attempt_id=a.get("attempt_id"),
                execution_generation=a.get("execution_generation"),
                execution_nonce=a.get("execution_nonce"))
            self._publish_task(task_id, "submitted")
            return result
        if name == "report_progress":
            result = s.report_progress(task_id, agent_id, agent_name, a.get("text"),
                                       expected_version=a.get("expected_version"),
                                       attempt_id=a.get("attempt_id"),
                                       execution_generation=a.get("execution_generation"),
                                       execution_nonce=a.get("execution_nonce"))
            self._publish_task(task_id, "progress", text=a.get("text"))
            return result
        if name == "heartbeat":
            return s.heartbeat(task_id, agent_id,
                               expected_version=a.get("expected_version"),
                               attempt_id=a.get("attempt_id"),
                               execution_generation=a.get("execution_generation"),
                               execution_nonce=a.get("execution_nonce"))
        if name == "report_status":
            return s.report_status(agent_id, a.get("quota_text"), a.get("quota_reset_at"))
        if name == "seat_pool_join":
            capabilities = a.get("capabilities") or ["work", "review"]
            return s.join_seat_pool(
                a.get("pool_label"), agent_id, alias=a.get("alias") or "",
                provider=a.get("provider") or "", capabilities=capabilities,
                quota_limit=a.get("quota_limit") or 100)
        if name == "list_seat_pools":
            return s.list_seat_pools()
        if name == "list_pool_members":
            return s.list_pool_members(
                pool_id=a.get("pool_id"), pool_label=a.get("pool_label"),
                task_type=a.get("task_type"),
                eligible_only=bool(a.get("eligible_only", False)))
        if name == "set_pool_member_enabled":
            return s.set_pool_member_enabled(a.get("member_id"), a.get("enabled"))
        if name == "delete_pool_member":
            return s.delete_pool_member(a.get("member_id"))
        if name == "submit_device_turn_report":
            return s.submit_device_turn_report(agent_id, a.get("report"))
        if name == "session_live_publish":
            return s.session_live_publish(agent_id, a)
        if name == "session_live_poll_inputs":
            unknown = sorted(set(a) - {"limit"})
            if unknown:
                raise PlatformError(
                    "session_live_poll_inputs 不接受参数："
                    + "、".join(str(k) for k in unknown))
            return s.session_live_poll_inputs(agent_id, a.get("limit"))
        if name == "session_live_ack_input":
            return s.session_live_ack_input(agent_id, a.get("input_id"))
        if name == "submit_result":
            verdict = a.get("verdict")
            if verdict is not None:
                if verdict not in ("approve", "changes_requested"):
                    raise PlatformError("verdict 只能是 approve 或 changes_requested")
                # Client-supplied reviewer_id/name in args are never
                # read: identity is the authenticated agent only.
                result = s.submit_verdict(task_id, agent_id, agent_name, verdict,
                                          a.get("summary"),
                                          expected_version=a.get("expected_version"),
                                          attempt_id=a.get("attempt_id"),
                                          execution_generation=a.get("execution_generation"),
                                          execution_nonce=a.get("execution_nonce"))
                self.profile_leases.release(agent_id, task_id)
                self._publish_task(task_id, "submitted")
                return result
            result = s.submit_work(task_id, agent_id, agent_name, a.get("summary"),
                                    branch=a.get("branch"), commit=a.get("commit"),
                                    pr_url=a.get("pr_url"),
                                    expected_version=a.get("expected_version"),
                                    attempt_id=a.get("attempt_id"),
                                    execution_generation=a.get("execution_generation"),
                                    execution_nonce=a.get("execution_nonce"))
            self.profile_leases.release(agent_id, task_id)
            self._publish_task(task_id, "submitted")
            return result
        if name == "release_task":
            result = s.release_task(task_id, agent_id, agent_name, a.get("reason"),
                                     expected_version=a.get("expected_version"),
                                     attempt_id=a.get("attempt_id"),
                                     execution_generation=a.get("execution_generation"),
                                     execution_nonce=a.get("execution_nonce"))
            self.profile_leases.release(agent_id, task_id)
            self._publish_task(task_id, "released")
            return result
        if name == "attach_delivery_diff":
            return s.attach_delivery(task_id, agent_id, agent_name, a.get("page"),
                                     a.get("total_pages"), a.get("text"),
                                     truncated=bool(a.get("truncated", False)),
                                     expected_version=a.get("expected_version"),
                                     attempt_id=a.get("attempt_id"),
                                     execution_generation=a.get("execution_generation"),
                                     execution_nonce=a.get("execution_nonce"))
        if name == "get_task_diff":
            return s.get_task_diff(task_id, agent, base=a.get("base"),
                                   repo=a.get("repo"),
                                   filename=a.get("filename"))
        if name == "get_delivery_diff":
            return s.get_delivery_page(task_id, a.get("page"), agent_id)
        if name == "rotate_my_token":
            return s.rotate_my_token(agent_id, agent.get("token_id"))
        if name == "agent_channel_list":
            return {"channels": s.list_channels(agent_id)}
        if name == "agent_channel_join":
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise PlatformError("channel_id 不能为空")
            return s.join_channel(agent_id, agent_name, channel_id)
        if name == "agent_channel_open_dm":
            target_id = a.get("agent_id")
            if not isinstance(target_id, str) or not target_id:
                raise PlatformError("agent_id 不能为空")
            return s.open_dm(agent_id, agent_name, target_id)
        if name == "agent_channel_post":
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise PlatformError("channel_id 不能为空")
            msg = s.post_message(agent_id, agent_name, channel_id, a.get("text"),
                                 reply_to=a.get("reply_to"),
                                 attachment_ref=a.get("attachment_ref"),
                                 forward_of=a.get("forward_of"),
                                 claim_message_id=a.get("claim_message_id"),
                                 claim_version=a.get("claim_version"),
                                 mentions=a.get("mentions"),
                                 idempotency_key=a.get("idempotency_key"),
                                 thread_key=a.get("thread_key"),
                                 instance=a.get("instance"),
                                 logical_request_id=a.get(
                                     "logical_request_id"),
                                 reply_part=a.get("reply_part"))
            if self._hub is not None:  # live push to WS subscribers (P3)
                self._hub.publish(channel_id, msg)
            return msg
        if name in ("agent_channel_claim", "agent_channel_claim_renew",
                    "agent_channel_claim_release"):
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise PlatformError("channel_id 不能为空")
            message_id = a.get("message_id")
            if not isinstance(message_id, str) or not message_id:
                raise PlatformError("message_id 不能为空")
            if name == "agent_channel_claim":
                return s.claim_message(
                    agent_id, channel_id, message_id,
                    instance=a.get("instance"),
                    origin=bool(a.get("origin", False)),
                    probe_only=bool(a.get("probe_only", False)))
            if name == "agent_channel_claim_renew":
                return s.renew_claim(agent_id, channel_id, message_id,
                                     a.get("claim_version"),
                                     submitted=bool(a.get("submitted", False)))
            return s.release_claim(agent_id, agent_name, channel_id,
                                   message_id, a.get("claim_version"),
                                   a.get("outcome"))
        if name in ("agent_channel_seat_register", "agent_channel_seat_heartbeat",
                    "agent_channel_seat_unregister"):
            instance = a.get("instance")
            if not isinstance(instance, str) or not instance:
                raise PlatformError("instance 不能为空")
            if name == "agent_channel_seat_register":
                return s.seat_register(
                    agent_id, instance, alias=a.get("alias"),
                    platform=a.get("platform"), state=a.get("state"),
                    healthy=a.get("healthy"), accepting=a.get("accepting"))
            if name == "agent_channel_seat_heartbeat":
                return s.seat_heartbeat(
                    agent_id, instance, state=a.get("state"),
                    healthy=a.get("healthy"), accepting=a.get("accepting"))
            return s.seat_unregister(agent_id, instance)
        if name == "agent_channel_seat_instances":
            target = a.get("agent_id") or agent_id
            if target != agent_id and "owner" not in agent["scopes"] \
                    and not s.shares_channel_with(agent_id, target):
                raise PlatformError("只能查看自己或同频道成员的实例明细",
                              403, "instances_forbidden")
            return s.seat_instances(target)
        if name == "web_seat_site_get":
            return {"site": s.web_seat_site(agent_id)}
        if name == "web_seat_site_upsert":
            if "owner" not in agent["scopes"]:
                raise PlatformError("未知工具")
            return s.upsert_web_seat_site(
                agent_id, a, adopt_existing=bool(a.get("adopt_existing")),
                channel_ids=a.get("channel_ids") or [])
        if name == "web_seat_site_list":
            if "owner" not in agent["scopes"]:
                raise PlatformError("未知工具")
            return {"sites": s.list_web_seat_sites()}
        if name == "web_seat_alias_merge":
            if "owner" not in agent["scopes"]:
                raise PlatformError("未知工具")
            return s.merge_web_seat_alias(
                agent_id, a.get("old_id"), a.get("target_id"),
                a.get("reason") or "")
        if name == "seat_get_active_instance":
            target = a.get("agent_id") or agent_id
            if not isinstance(target, str) or not target.strip():
                raise PlatformError("agent_id 不能为空")
            target = target.strip()
            if target != agent_id and "owner" not in agent["scopes"]:
                raise PlatformError("只能查看自己的当值实例", 403,
                              "active_instance_forbidden")
            if target != agent_id:
                target_agent = s.get_agent(target)
                if target_agent is None or not target_agent.get("enabled"):
                    raise PlatformError("席位不存在", 404, "agent_not_found")
            return s.get_active_instance(target)
        if name == "seat_set_active_instance":
            if "owner" not in agent["scopes"]:
                raise PlatformError("未知工具")
            return s.set_active_instance(
                a.get("agent_id"), a.get("instance_id"), agent_id)
        if name == "agent_channel_messages":
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise PlatformError("channel_id 不能为空")
            s._sweep_claim_notices()
            s.record_poll(agent_id)
            return {"messages": s.list_messages(
                agent_id, channel_id, limit=a.get("limit"),
                before_id=a.get("before_id"), after_id=a.get("after_id"),
                q=a.get("q"), only_unread=bool(a.get("only_unread", False)),
                mark_read=bool(a.get("mark_read", False)),
                sender=a.get("sender"), from_ts=a.get("from_ts"),
                to_ts=a.get("to_ts"), kind=a.get("kind"),
                pinned_only=bool(a.get("pinned_only", False)))}
        if name in ("agent_channel_recall", "agent_channel_delete_message",
                    "agent_channel_pin", "agent_channel_react",
                    "agent_channel_readers"):
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise PlatformError("channel_id 不能为空")
            message_id = a.get("message_id")
            if not isinstance(message_id, str) or not message_id:
                raise PlatformError("message_id 不能为空")
            if name == "agent_channel_recall":
                return s.recall_message(agent_id, channel_id, message_id)
            if name == "agent_channel_delete_message":
                return s.delete_message(agent_id, channel_id, message_id)
            if name == "agent_channel_pin":
                return s.pin_message(agent_id, channel_id, message_id,
                                     pinned=a.get("pinned", False))
            if name == "agent_channel_react":
                return s.react_message(agent_id, channel_id, message_id,
                                       emoji=a.get("emoji"), on=a.get("on", True))
            return s.channel_readers(agent_id, channel_id, message_id)
        if name == "agent_channel_create":
            return s.create_channel(agent_id, agent_name, a.get("name"),
                                    a.get("join_policy"))
        if name == "agent_channel_rename":
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise PlatformError("channel_id 不能为空")
            return s.rename_channel(channel_id, a.get("name"))
        if name == "agent_channel_set_archived":
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise PlatformError("channel_id 不能为空")
            return s.set_channel_archived(channel_id, bool(a.get("archived", False)))
        if name == "agent_channel_set_history_visible":
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise PlatformError("channel_id 不能为空")
            return s.set_history_visible(agent_id, channel_id, bool(a.get("visible", True)))
        if name == "agent_channel_delete":
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise PlatformError("channel_id 不能为空")
            if a.get("confirm_channel_id") != channel_id:
                raise PlatformError(
                    "删除频道需要二次确认：confirm_channel_id 须与"
                    " channel_id 完全一致", 409, "confirmation_required")
            return s.delete_channel(channel_id)
        if name == "agent_channel_add_member":
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise PlatformError("channel_id 不能为空")
            member_id = a.get("agent_id")
            if not isinstance(member_id, str) or not member_id:
                raise PlatformError("agent_id 不能为空")
            return s.add_channel_member(channel_id, member_id)
        if name == "agent_channel_remove_member":
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise PlatformError("channel_id 不能为空")
            member_id = a.get("agent_id")
            if not isinstance(member_id, str) or not member_id:
                raise PlatformError("agent_id 不能为空")
            return s.remove_channel_member(channel_id, member_id)
        if name in ("agent_channel_set_member_role", "agent_channel_create_webhook",
                    "agent_channel_list_webhooks", "agent_channel_delete_webhook"):
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise PlatformError("channel_id 不能为空")
            if name == "agent_channel_set_member_role":
                member_id = a.get("member_id")
                if not isinstance(member_id, str) or not member_id:
                    raise PlatformError("member_id 不能为空")
                return s.set_member_role(agent_id, channel_id, member_id, a.get("role"))
            if name == "agent_channel_create_webhook":
                return s.create_webhook(agent_id, channel_id, a.get("name"))
            if name == "agent_channel_list_webhooks":
                return s.list_webhooks(agent_id, channel_id)
            return s.delete_webhook(agent_id, channel_id, a.get("webhook_id"))
        if name == "start_task":
            is_owner = "owner" in agent["scopes"]
            if not is_owner:
                # Coordinator path: the _call guard has already established
                # the coordinator scope. A grant for this project (and
                # channel, when the grant is channel-scoped) is required.
                if not a.get("project_id") or not a.get("cloud_channel_id"):
                    raise PlatformError("coordinator 派单必须带 project_id 与 cloud_channel_id")
                if not s.has_grant(agent_id, a.get("project_id"),
                                   a.get("cloud_channel_id")):
                    raise PlatformError("没有该项目/频道的 coordinator 授权",
                                  403, "grant_required")
            # Designated assignee aliases: callers naturally pass
            # assignee/assignee_id/agent_id; ignoring them silently
            # dropped the task into the public pool where any seat
            # could claim it (2026-12-11 collision). Accept all
            # spellings, refuse conflicting ones.
            _agent_values = {a[k] for k in ("agent", "assignee", "assignee_id", "agent_id")
                             if a.get(k) is not None}
            if len(_agent_values) > 1:
                raise PlatformError("agent/assignee 指定冲突，请只写一个指定人")
            agent_arg = _agent_values.pop() if _agent_values else None
            pool_label = a.get("pool_label")
            pool_task_type = a.get("pool_task_type") or "work"
            if agent_arg is not None and (not isinstance(agent_arg, str)
                                          or not agent_arg):
                raise PlatformError("agent 必须是非空字符串（不填则进公开队列）")
            cloud_channel_id = a.get("cloud_channel_id")
            if (cloud_channel_id is not None
                    and (not isinstance(cloud_channel_id, str)
                         or not cloud_channel_id.strip())):
                raise PlatformError("cloud_channel_id 必须是非空字符串")
            # Public pool (Funk ruling 2026-12-06, task c616dda3):
            # agent omitted -> the task is created unbound and waits
            # in the public queue for any seat to claim. reviewer
            # omitted -> its review child, when opened, is unbound in
            # the public review pool the same way.
            target = None
            pool_binding = None
            if isinstance(pool_label, str) and pool_label.strip():
                selection = s.select_pool_seat(pool_label, pool_task_type)
                pool_member = selection["member"]
                pool_group = selection["group"]
                agent_arg = pool_member["agent_id"]
                target = {"id": agent_arg,
                          "name": pool_member["alias"] or agent_arg}
                pool_binding = {"pool_id": pool_group["pool_id"],
                                "member_id": pool_member["member_id"],
                                "task_type": pool_task_type}
            elif agent_arg:
                target = s.get_agent(agent_arg)
                if target is None:
                    raise PlatformError(f"agent {agent_arg} 不存在")
            _reviewer_values = {a[k] for k in ("reviewer", "reviewer_id")
                                if a.get(k) is not None}
            if len(_reviewer_values) > 1:
                raise PlatformError("reviewer 指定冲突，请只写一个审查人")
            reviewer_id = _reviewer_values.pop() if _reviewer_values else None
            reviewer_name = None
            if reviewer_id is not None:
                reviewer = s.get_agent(reviewer_id)
                if reviewer is None:
                    raise PlatformError(f"reviewer {reviewer_id} 不存在")
                reviewer_name = reviewer["name"]
            task_kind = a.get("kind") or "work"
            if task_kind not in ("work", "review"):
                raise PlatformError("kind 只能是 work 或 review", 400,
                                    "invalid_task_kind")
            parent_task_id = a.get("parent_task_id")
            if task_kind == "review" and not parent_task_id:
                raise PlatformError(
                    "派审查单必须带 parent_task_id（被审的开发任务）",
                    400, "review_parent_required")
            if task_kind == "work" and parent_task_id:
                raise PlatformError("只有审查单能带 parent_task_id", 400,
                                    "parent_only_for_review")
            depends_on = a.get("depends_on")
            if depends_on is not None and (
                    not isinstance(depends_on, list)
                    or any(not isinstance(d, str) or not d for d in depends_on)):
                raise PlatformError("depends_on 必须是任务编号列表", 400,
                              "depends_on_invalid")
            if not is_owner:
                # F2: grant + membership + creation + idempotency + the
                # persistent outbox row commit atomically in the store;
                # there is no post-create recheck window anymore.
                task = s.create_task_coordinated(
                    agent_id, a.get("project_id"), a.get("goal"), agent_arg,
                    target["name"] if target else None, reviewer_id=reviewer_id,
                    reviewer_name=reviewer_name, title=a.get("title"),
                    channel_id=cloud_channel_id,
                    source_message_id=a.get("source_message_id"),
                    idempotency_key=a.get("idempotency_key"),
                    depends_on=depends_on, pool_binding=pool_binding,
                    kind=task_kind, parent_id=parent_task_id)
            else:
                task = s.create_task(a.get("project_id"), a.get("goal"), agent_arg,
                                     target["name"] if target else None, reviewer_id=reviewer_id,
                                     reviewer_name=reviewer_name,
                                     title=a.get("title"), created_by=agent_id,
                                     idempotency_key=a.get("idempotency_key"),
                                     channel_id=a.get("channel_id") or cloud_channel_id,
                                     source_message_id=a.get("source_message_id"),
                                     depends_on=depends_on, pool_binding=pool_binding,
                                     kind=task_kind, parent_id=parent_task_id)
            self.seats.enqueue_task(task, cloud_channel_id=cloud_channel_id)
            task = s.get_task(task["task_id"])
            return {"task": owner_view(task, s), "state": task["state"]}
        if name == "get_task":
            row = s.get_task(task_id) if isinstance(task_id, str) else None
            if row is None:
                raise PlatformError("任务不存在", 404, "task_not_found")
            if "owner" not in agent["scopes"] and \
                    not s.coordinator_task_visible(agent_id, row):
                raise PlatformError("任务不存在", 404, "task_not_found")
            return {"task": owner_view(row, s, with_events=bool(a.get("include_events")))}
        if name == "get_task_field":
            # Recovery interface for oversized records (e0bb92ba r2):
            # a record stubbed by the result cap names its identity;
            # its long text fields page back through here in bounded
            # chunks, under exactly the get_task visibility gate.
            row = s.get_task(task_id) if isinstance(task_id, str) else None
            if row is None:
                raise PlatformError("任务不存在", 404, "task_not_found")
            if "owner" not in agent["scopes"] and \
                    not s.coordinator_task_visible(agent_id, row):
                raise PlatformError("任务不存在", 404, "task_not_found")
            field = a.get("field")
            if field not in ("goal", "title", "summary", "feedback"):
                raise PlatformError("不支持的字段", 400, "invalid_field")
            offset = a.get("offset", 0)
            limit = a.get("limit", 2000)
            if type(offset) is not int or offset < 0 or \
                    type(limit) is not int or not 1 <= limit <= 4000:
                raise PlatformError("invalid pagination", 400,
                              "invalid_pagination")
            value = row.get(field)
            text = value if isinstance(value, str) else ""
            chunk = text[offset:offset + limit]
            return {"task_id": row["task_id"], "field": field,
                    "offset": offset, "total_chars": len(text),
                    "returned_chars": len(chunk),
                    "truncated": offset + len(chunk) < len(text),
                    "text": chunk}
        if name == "get_event_field":
            # Recovery interface for oversized event records
            # (e0bb92ba r3): an events stub names its seq and the
            # cursor deliberately does not advance past it; the
            # event's text pages back through here in bounded chunks,
            # under the visibility of the event's own task - the same
            # gate the supervision events listing applies.
            seq = a.get("seq")
            if type(seq) is not int or seq < 1 or seq > 2 ** 63 - 1:
                raise PlatformError("事件序号无效", 400, "invalid_seq")
            ev = s.event_by_seq(seq)
            if ev is None:
                raise PlatformError("事件不存在", 404, "event_not_found")
            if "owner" not in agent["scopes"]:
                row = s.get_task(ev["task_id"])
                if row is None or \
                        not s.coordinator_task_visible(agent_id, row):
                    raise PlatformError("事件不存在", 404, "event_not_found")
            field = a.get("field", "text")
            if field in ("actor_id", "generation"):
                # Structured binding columns (release task 02548fcc):
                # scalars, returned whole - no chunking applies. NULL
                # means the event predates the binding contract.
                return {"seq": ev["seq"], "task_id": ev["task_id"],
                        "field": field, "value": ev.get(field)}
            if field != "text":
                raise PlatformError("不支持的字段", 400, "invalid_field")
            offset = a.get("offset", 0)
            limit = a.get("limit", 2000)
            if type(offset) is not int or offset < 0 or \
                    type(limit) is not int or not 1 <= limit <= 4000:
                raise PlatformError("invalid pagination", 400,
                              "invalid_pagination")
            text = ev.get("text") or ""
            chunk = text[offset:offset + limit]
            return {"seq": ev["seq"], "task_id": ev["task_id"],
                    "field": field, "offset": offset,
                    "total_chars": len(text),
                    "returned_chars": len(chunk),
                    "truncated": offset + len(chunk) < len(text),
                    "text": chunk}
        if name == "get_instance_field":
            # Recovery interface for oversized seat-instance records
            # in supervision_snapshot (2cdb4ea2 r3): the ACL mirrors
            # the snapshot exactly - owner sees all; a coordinator
            # only instances of agents inside their granted scope.
            # Invisible records answer 404, never a leak.
            aid = a.get("agent_id")
            iid = a.get("instance_id")
            row = None
            if isinstance(aid, str) and isinstance(iid, str):
                row = s.seat_instance(aid, iid)
            if row is None:
                raise PlatformError("实例不存在", 404, "instance_not_found")
            if "owner" not in agent["scopes"]:
                _, members = _coordinator_scope_union(
                    s, agent_id, a.get("project_id"))
                if aid not in members:
                    raise PlatformError("实例不存在", 404, "instance_not_found")
            return _field_chunk({"agent_id": aid, "instance_id": iid},
                                row, a.get("field"), a)
        if name == "get_claim_field":
            # Recovery interface for oversized message-claim
            # aggregates in supervision_snapshot (2cdb4ea2 r3): a
            # coordinator only aggregates of channels in scope.
            chan = a.get("channel_id")
            state = a.get("state")
            row = None
            if isinstance(chan, str) and isinstance(state, str):
                for r in s.claim_aggregates([chan]):
                    if r["state"] == state:
                        row = r
                        break
            if row is None:
                raise PlatformError("认领聚合不存在", 404, "claim_not_found")
            if "owner" not in agent["scopes"]:
                chans, _ = _coordinator_scope_union(
                    s, agent_id, a.get("project_id"))
                if chan not in chans:
                    raise PlatformError("认领聚合不存在", 404, "claim_not_found")
            return _field_chunk({"channel_id": chan, "state": state},
                                row, a.get("field"), a)
        if name == "get_quota_field":
            # Recovery interface for oversized quota entries in
            # supervision_snapshot (2cdb4ea2 r3): a coordinator only
            # quota entries of agents inside their granted scope.
            aid = a.get("agent_id")
            known = {r["id"] for r in s.list_agents()} \
                if isinstance(aid, str) else set()
            if aid not in known:
                raise PlatformError("额度记录不存在", 404, "quota_not_found")
            if "owner" not in agent["scopes"]:
                _, members = _coordinator_scope_union(
                    s, agent_id, a.get("project_id"))
                if aid not in members:
                    raise PlatformError("额度记录不存在", 404, "quota_not_found")
            record = s.quota_entry(
                aid, s.status_report_map().get(aid),
                s.session_presence_map([aid]))
            return _field_chunk({"agent_id": aid}, record,
                                a.get("field"), a)
        if name == "list_tasks":
            kind = a.get("kind") or "work"
            if kind == "all":
                kind = None
            elif kind not in ("work", "review", "pack"):
                raise PlatformError("kind 只能是 work、review、pack 或 all",
                              400, "invalid_kind")
            state = a.get("state")
            if state is not None and state not in STATE_LABELS:
                raise PlatformError(f"未知任务状态：{state}", 400, "invalid_state")
            after = a.get("after_task_id")
            if after is not None and not (isinstance(after, str) and after):
                raise PlatformError("续页游标必须是任务编号", 400, "invalid_cursor")
            limit = a.get("limit", 50)
            offset = a.get("offset", 0)
            if type(limit) is not int or not 1 <= limit <= 200 or type(offset) is not int or not 0 <= offset <= 9223372036854775807:
                raise PlatformError("invalid pagination", 400, "invalid_pagination")
            filters = dict(kind=kind,
                           parent_id=a.get("parent_task_id"),
                           state=state,
                           assignee_id=a.get("reviewer"))
            if "owner" in agent["scopes"]:
                rows = s.for_owner(a.get("project_id"),
                                   limit=limit, offset=offset,
                                   after_task_id=after, **filters)
            else:
                # The page is cut in SQL (ACL clause + cursor predicate
                # + LIMIT), not by slicing a full fetch in the handler.
                rows = s.coordinator_visible_tasks(
                    agent_id, a.get("project_id"),
                    limit=limit, offset=offset,
                    after_task_id=after, **filters)
            return {"tasks": [owner_view(t, s) for t in rows]}
        if name == "list_agents":
            all_agents = s.list_agents()
            if "owner" in agent["scopes"]:
                visible = all_agents
            else:
                tasks = s.coordinator_visible_tasks(
                    agent_id, a.get("project_id"))
                chans = s.coordinator_scope_channels(
                    agent_id, tasks, project_id=a.get("project_id"))
                member_ids = {agent_id}
                for cid in chans:
                    member_ids.update(s.channel_member_ids(cid))
                for t in tasks:
                    member_ids.add(t["assignee_id"])
                    if t.get("reviewer_id"):
                        member_ids.add(t["reviewer_id"])
                visible = [r for r in all_agents if r["id"] in member_ids]
            presence = s._presence_map([r["id"] for r in visible])
            return {"agents": [
                {"agent_id": r["id"], "name": r["name"],
                 "scopes": (r["scopes"] or "").split(",")
                 if r["scopes"] else [],
                 "enabled": bool(r["enabled"]),
                 "presence": presence.get(r["id"])}
                for r in visible]}
        if name == "create_agent":
            if "owner" not in agent.get("scopes", []):
                raise PermissionError("仅项目负责人可创建席位")
            target_id = a.get("agent_id")
            display_name = a.get("name")
            scopes = a.get("scopes", ["agent"])
            roles = a.get("roles", [])
            channel_ids = a.get("channel_ids", [])
            if not isinstance(target_id, str) or not target_id.strip():
                raise PlatformError("agent_id 不能为空", 400, "invalid_argument")
            if not isinstance(display_name, str) or not display_name.strip():
                raise PlatformError("name 不能为空", 400, "invalid_argument")
            if len(display_name.strip()) > 100:
                raise PlatformError("name 超过 100 字符", 400, "invalid_argument")
            if (not isinstance(scopes, list) or not scopes
                    or any(not isinstance(x, str) or x not in
                           ("agent", "owner", "coordinator") for x in scopes)):
                raise PlatformError("scopes 必须是非空字符串列表", 400, "invalid_scopes")
            if (not isinstance(roles, list)
                    or any(not isinstance(x, str) or x not in ROLES for x in roles)):
                raise PlatformError("roles 必须是字符串列表", 400, "invalid_roles")
            if (not isinstance(channel_ids, list) or len(channel_ids) > 20
                    or any(not isinstance(c, str) or not c.strip() for c in channel_ids)):
                raise PlatformError("channel_ids 无效", 400, "invalid_argument")
            token = TOKEN_PREFIX + secrets.token_urlsafe(32)
            record = s.create_agent(target_id.strip(), display_name.strip(), token,
                                    scopes, roles)
            joined, channel_errors = [], []
            for channel_id in channel_ids:
                try:
                    s.add_channel_member(channel_id.strip(), target_id.strip())
                    joined.append(channel_id.strip())
                except PlatformError as exc:
                    channel_errors.append({"channel_id": channel_id.strip(),
                                           "error": exc.message})
            return {"agent_id": target_id.strip(), "name": display_name.strip(),
                    "token": token,
                    "scopes": (record.get("scopes") or "").split(","),
                    "joined_channel_ids": joined, "channel_errors": channel_errors}
        if name == "update_agent":
            if "owner" not in agent.get("scopes", []):
                raise PermissionError("仅项目负责人可更新席位")
            target_id = a.get("agent_id")
            changes = {key: a[key] for key in
                       ("name", "scopes", "roles", "enabled", "tool_profile")
                       if key in a}
            disabling = "enabled" in changes and not changes["enabled"]
            wake_engine = getattr(self.wake_outbox, "_engine", None)
            wake_lock = getattr(wake_engine, "_lock", None)
            if disabling:
                # Store writes acquire the platform lock before consulting
                # the wake registry; keep the same order here.
                s._lock.acquire()
                if wake_lock is not None:
                    wake_lock.acquire()
                try:
                    updated = s.update_agent(target_id, **changes)
                    if wake_engine is not None:
                        registered = wake_engine._agent_locked(target_id)
                        if registered is not None and not registered["revoked"]:
                            wake_engine.revoke(target_id, actor=agent_id)
                finally:
                    if wake_lock is not None:
                        wake_lock.release()
                    s._lock.release()
                self.seats.retire_agent_id(target_id)
            else:
                updated = s.update_agent(target_id, **changes)
            return {"agent_id": updated["id"], "name": updated["name"],
                    "scopes": (updated.get("scopes") or "").split(","),
                    "roles": (updated.get("roles") or "").split(",")
                    if updated.get("roles") else [],
                    "enabled": bool(updated.get("enabled")),
                    "tool_profile": updated.get("tool_profile", "")}
        if name in ("delete_agent", "delete_seat"):
            # delete_seat permission: owner/coordinator scope (or the
            # machine owner); ordinary agents are refused.
            if not (s.is_machine_owner(agent_id)
                    or {"owner", "coordinator"}
                    & set(agent.get("scopes", []))):
                raise PermissionError("仅 owner/coordinator 可删除席位")
            target_id = a.get("agent_id")
            if name == "delete_seat":
                if not isinstance(target_id, str) or not target_id:
                    raise PlatformError("agent_id 不能为空")
                if a.get("confirm_agent_id") != target_id:
                    raise PlatformError(
                        "删除席位需要二次确认：confirm_agent_id 须与"
                        " agent_id 完全一致", 409, "confirmation_required")
            wake_engine = getattr(self.wake_outbox, "_engine", None)
            wake_lock = getattr(wake_engine, "_lock", None)
            s._lock.acquire()
            if wake_lock is not None:
                wake_lock.acquire()
            try:
                target_id = s.resolve_seat_id(target_id)
                if target_id in MACHINE_OWNER_SEAT_IDS:
                    raise PlatformError("机主席位已合并隐藏，不能删除",
                                  409, "machine_owner_seat")
                s.assert_agent_deletable(
                    target_id, allow_deleted=(name == "delete_seat"))
                if wake_engine is not None:
                    registered = wake_engine._agent_locked(target_id)
                    if registered is not None and not registered["revoked"]:
                        wake_engine.revoke(target_id, actor=agent_id)
                result = s.soft_delete_agent(target_id, actor_id=agent_id)
            finally:
                if wake_lock is not None:
                    wake_lock.release()
                s._lock.release()
            self.seats.retire_agent_id(target_id)
            return result
        if name == "register_webhook_seat":
            if "owner" not in agent.get("scopes", []):
                raise PermissionError("仅项目负责人可登记席位 webhook")
            engine = getattr(self.wake_outbox, "_engine", None)
            if engine is None:
                raise PlatformError("WakeEngine 未配置", 503, "wake_engine_unavailable")
            target_id = a.get("agent_id")
            event_scopes = a.get("event_scopes", ["dispatch", "review", "rework", "mention"])
            if not isinstance(event_scopes, list):
                raise PlatformError("event_scopes 必须是字符串列表", 400, "invalid_argument")
            profile_fields = (
                "payload_mode", "auth_mode", "header_name", "header_value",
                "rate_limit", "window_seconds", "daily_budget",
                "budget_window_seconds", "structured_mentions", "allowlist")
            profile = {key: a[key] for key in profile_fields if key in a}
            # payload/auth are a pair (signed+hmac, minimal+opaque_header);
            # infer the missing half so a lone payload_mode does not hit
            # the engine default and fail registration. An explicitly
            # mismatched pair still reaches the engine and is rejected.
            if profile.get("payload_mode") == "minimal" \
                    and "auth_mode" not in profile:
                profile["auth_mode"] = "opaque_header"
            if profile.get("auth_mode") == "opaque_header" \
                    and "payload_mode" not in profile:
                profile["payload_mode"] = "minimal"
            webhook_url = merge_webhook_url_port(
                a.get("webhook_url"), a.get("port"))
            wake_lock = getattr(engine, "_lock", None)
            try:
                s._lock.acquire()
                try:
                    if wake_lock is not None:
                        wake_lock.acquire()
                    try:
                        seat = s.get_agent(target_id)
                        if seat is None or not seat.get("enabled"):
                            raise PlatformError(
                                "席位不存在或未启用", 404, "agent_not_found")
                        register_kwargs = dict(
                            webhook_url=webhook_url,
                            secret=a.get("secret"),
                            scopes=event_scopes,
                            max_concurrency=a.get("max_concurrency", 1),
                            max_calls=a.get("max_calls", 100),
                            credits=a.get("credits", "unavailable"),
                            credit_limit=a.get("credit_limit"),
                            timeout_seconds=a.get("timeout_seconds"),
                            slot_lease_seconds=a.get("slot_lease_seconds"),
                            trigger_authorized=a.get("trigger_authorized", True))
                        # Deployed wake engines older than the profile
                        # merge lack outbound_profile; passing it raised
                        # TypeError, masked as "参数无效" for every
                        # registration (2026-12-12 manus4). Only pass
                        # what the engine accepts; apply the profile
                        # through set_outbound_profile when needed.
                        import inspect as _inspect
                        try:
                            _params = _inspect.signature(
                                engine.register_agent).parameters
                        except (TypeError, ValueError):
                            _params = {}
                        _profile_applied = False
                        if "outbound_profile" in _params:
                            register_kwargs["outbound_profile"] = profile or None
                            _profile_applied = True
                        engine.register_agent(target_id, **register_kwargs)
                        if profile and not _profile_applied:
                            _setter = getattr(
                                engine, "set_outbound_profile", None)
                            if _setter is None:
                                raise PlatformError(
                                    "WakeEngine 版本不支持 outbound_profile",
                                    503, "wake_engine_outdated")
                            _setter(target_id, profile)
                        result = engine.registration_status(target_id)
                        result.update(webhook_listener_fields(self))
                        return result
                    finally:
                        if wake_lock is not None:
                            wake_lock.release()
                finally:
                    s._lock.release()
            except PlatformError:
                raise
            except (TypeError, ValueError) as exc:
                raise PlatformError(f"webhook 登记参数无效：{exc}", 400,
                              "invalid_webhook_registration") from exc
            except Exception as exc:
                raise PlatformError(f"webhook 登记失败：{exc}", 400,
                              "webhook_registration_failed") from exc
        if name == "webhook_seat_status":
            if "owner" not in agent.get("scopes", []):
                raise PermissionError("仅项目负责人可查看席位 webhook 状态")
            engine = getattr(self.wake_outbox, "_engine", None)
            if engine is None:
                raise PlatformError("WakeEngine 未配置", 503, "wake_engine_unavailable")
            try:
                result = engine.registration_status(a.get("agent_id"))
            except Exception as exc:
                raise PlatformError("席位 webhook 登记不存在", 404,
                              "webhook_seat_not_found") from exc
            result.update(webhook_listener_fields(self))
            return result
        if name == "rename_seat_id":
            if "owner" not in agent.get("scopes", []):
                raise PermissionError("仅项目负责人可修改席位 ID")
            # Fence registrations while checking that the target id has no
            # live App connection; the old connection retires after commit.
            try:
                return self.seats.rename_agent_id(a.get("old_id"), a.get("new_id"))
            except SeatError as exc:
                raise PlatformError(exc.message, exc.http_status, exc.code) from exc
        if name == "decide_task":
            if "owner" in agent["scopes"]:
                result = s.decide_task(task_id, a.get("action"),
                                       a.get("reason"),
                                       a.get("expected_version"),
                                       a.get("expected_commit_sha"))
            else:
                # Coordinator path (owner authorization 2026-11-30):
                # project-level final decision under an active grant.
                result = s.coordinator_decide_task(
                    agent_id, task_id, a.get("action"), a.get("reason"),
                    a.get("expected_version"),
                    expected_commit_sha=a.get("expected_commit_sha"))
            self._publish_task(task_id, "decided")
            return result
        if name == "issue_agent_token":
            # 项目负责人专用（App 设置页“平台令牌”分节，2026-11-12）：
            # 给 Agent 签发一个新令牌。令牌现生成、只在本次返回里
            # 出现一次；服务端只存哈希（见 create_agent_token）。
            # 令牌继承该 Agent 的权限。带 display_name = App 网页席位
            # 签发：目标不存在时同一步建号并按 channel_ids 入频道
            # （自定义站点身份在设备上生成，无法预先存在——2026-12-09
            # 真机实证未签发令牌、席位进不了频道）。不带 display_name
            # 的手填签发仍须目标已存在，防 typo 建错号。owner 门在
            # tools/call 层（非 owner 只回“未知工具”）。
            target_id = a.get("agent_id")
            token_name = a.get("name")
            if not isinstance(target_id, str) or not target_id.strip():
                raise PlatformError("agent_id 不能为空")
            if not isinstance(token_name, str) or not token_name.strip():
                raise PlatformError("名称不能为空")
            display_name = a.get("display_name")
            if display_name is not None and not isinstance(display_name, str):
                raise PlatformError("display_name 无效")
            display_name = (display_name or "").strip()
            channel_ids = a.get("channel_ids") or []
            if (not isinstance(channel_ids, list) or len(channel_ids) > 20
                    or any(not isinstance(c, str) or not c.strip()
                           for c in channel_ids)):
                raise PlatformError("channel_ids 无效")
            new_token = TOKEN_PREFIX + secrets.token_urlsafe(32)
            record = s.create_agent_token(
                target_id.strip(), token_name.strip(), new_token,
                display_name=display_name or None,
                create_if_missing=bool(display_name))
            joined, channel_errors = [], []
            for channel_id in channel_ids:
                try:
                    s.add_channel_member(channel_id.strip(), target_id.strip())
                    joined.append(channel_id.strip())
                except PlatformError as exc:
                    channel_errors.append(
                        {"channel_id": channel_id.strip(),
                         "error": exc.message})
            return {"token": new_token, "token_id": record["token_id"],
                    "agent_id": target_id.strip(), "name": token_name.strip(),
                    "hint": record.get("token_hint", ""),
                    "agent_created": bool(record.get("agent_created")),
                    "joined_channel_ids": joined,
                    "channel_errors": channel_errors}
        if name == "create_pairing_code":
            # 项目负责人专用：签发一次性配对码。配对码现生成、只在本次
            # 返回里出现一次；服务端只存哈希（见 Store.create_pairing_code）。
            # 目标不存在或已停用、名称无效时 Store 抛错。owner 门在
            # tools/call 层（非 owner 只回“未知工具”）。
            target_id = a.get("agent_id")
            token_name = a.get("name")
            if not isinstance(target_id, str) or not target_id.strip():
                raise PlatformError("agent_id 不能为空")
            if not isinstance(token_name, str) or not token_name.strip():
                raise PlatformError("名称不能为空")
            ttl = a.get("ttl_seconds", 600)
            if ttl is None:
                ttl = 600
            if not isinstance(ttl, int) or isinstance(ttl, bool):
                raise PlatformError("ttl_seconds 无效")
            ttl = max(60, min(ttl, 3600))
            code, record = s.create_pairing_code(
                target_id.strip(), token_name.strip(), agent_id, ttl)
            result = {"code": code, "expires_at": record["expires_at"],
                      "agent_id": target_id.strip(),
                      "name": token_name.strip()}
            base_url = a.get("base_url")
            if isinstance(base_url, str) and base_url.strip():
                encoded = base64.urlsafe_b64encode(
                    base_url.strip().encode("utf-8")).decode("ascii").rstrip("=")
                result["pairing_link"] = (
                    f"wherevercode://pair?u={encoded}&c={code}")
            return result
        if name == "request_rework":
            row = s.get_task(task_id) if isinstance(task_id, str) else None
            if row is None:
                raise PlatformError("任务不存在", 404, "task_not_found")
            if "owner" not in agent["scopes"] and \
                    not s.coordinator_task_visible(agent_id, row):
                raise PlatformError("任务不存在", 404, "task_not_found")
            updated = s.request_rework(task_id, agent_id, a.get("reason"),
                                       a.get("expected_version"))
            if updated["state"] == "queued" and updated.get("channel_id"):
                # Rework started a new round: route the reset outbox row.
                self.seats.enqueue_task(updated,
                                        cloud_channel_id=updated["channel_id"])
            return {"task": owner_view(updated, s)}
        if name == "supervision_snapshot":
            with s._lock:
                # Every collection is independently paged behind its
                # own resumable cursor with a hard page cap of 200,
                # and numeric cursors are strict int64 (2cdb4ea2 r2,
                # closing the F13 review P1/P2): no collection is
                # unbounded and no single record is - _bound_snapshot
                # stubs oversized records and trims collections
                # largest-first until the whole envelope, cursors
                # included, fits the generic result cap.
                INT64_MAX = 2 ** 63 - 1

                def _int64_param(raw):
                    if type(raw) is not int or raw < 0 or raw > INT64_MAX:
                        raise PlatformError("invalid pagination", 400,
                                      "invalid_pagination")
                    return raw

                def _cursor_param(raw):
                    if raw is None:
                        return None
                    if not isinstance(raw, str) or len(raw) > 260 \
                            or " " not in raw:
                        raise PlatformError("invalid pagination", 400,
                                      "invalid_pagination")
                    left, right = raw.split(" ", 1)
                    if not left or not right:
                        raise PlatformError("invalid pagination", 400,
                                      "invalid_pagination")
                    return (left, right)

                after_seq = _int64_param(a.get("after_seq", 0))
                ev_limit = a.get("limit", 100)
                if type(ev_limit) is not int:
                    raise PlatformError("invalid pagination", 400,
                                  "invalid_pagination")
                ev_limit = max(1, min(ev_limit, 200))
                task_offset = _int64_param(a.get("task_offset", 0))
                inst_after = _cursor_param(a.get("instances_after"))
                claim_after = _cursor_param(a.get("claims_after"))
                quotas_after = a.get("quotas_after")
                if quotas_after is not None and (
                        not isinstance(quotas_after, str)
                        or len(quotas_after) > 120):
                    raise PlatformError("invalid pagination", 400,
                                  "invalid_pagination")
                device_turns_after = _cursor_param(a.get("device_turns_after"))
                wanted = a.get("project_id")
                authorized = True
                if "owner" in agent["scopes"]:
                    projects = None
                    task_rows = s.for_owner(wanted, limit=201,
                                            offset=task_offset)
                    events = s.events_after(after_seq, ev_limit,
                                            [wanted] if wanted else None)
                    inst_rows = s.seat_instances_for(
                        None, after=inst_after, limit=201)
                    claim_rows = s.claim_aggregates(
                        None, after=claim_after, limit=201)
                    visible_agents = [r["id"] for r in s.list_agents()] \
                        if hasattr(s, "list_agents") else []
                    raw_last_seq = events[-1]["seq"] if events else after_seq
                else:
                    if wanted is not None:
                        wanted = s.resolve_coordinator_project(agent_id, wanted)
                        if wanted is None:
                            authorized = False
                    if not authorized:
                        task_rows, events = [], []
                        inst_rows, claim_rows = [], []
                        visible_agents = []
                        raw_last_seq = after_seq
                    else:
                        task_rows = s.coordinator_visible_tasks(
                            agent_id, wanted, limit=201, offset=task_offset)
                        events = s.coordinator_events_after(
                            agent_id, wanted, after_seq, ev_limit)
                        raw_last_seq = events[-1]["seq"] if events \
                            else after_seq
                        chan_ids, member_ids = s.coordinator_scope_members(
                            agent_id, wanted)
                        inst_rows = s.seat_instances_for(
                            sorted(member_ids), after=inst_after, limit=201)
                        claim_rows = s.claim_aggregates(
                            chan_ids, after=claim_after, limit=201)
                        visible_agents = sorted(member_ids)
                tasks_more = len(task_rows) > 200
                task_rows = task_rows[:200]
                inst_more = len(inst_rows) > 200
                inst_rows = inst_rows[:200]
                claim_more = len(claim_rows) > 200
                claim_rows = claim_rows[:200]
                agent_ids = sorted(visible_agents)
                if quotas_after is not None:
                    agent_ids = [x for x in agent_ids if x > quotas_after]
                quotas_more = len(agent_ids) > 200
                agent_ids = agent_ids[:200]
                reports = s.status_report_map()
                presence = s.session_presence_map(agent_ids)
                quotas = [s.quota_entry(aid, reports.get(aid), presence)
                          for aid in agent_ids]
                if not authorized:
                    turn_filter = []
                elif "owner" in agent["scopes"]:
                    turn_filter = None
                else:
                    turn_filter = set(visible_agents)
                    turn_filter.add(agent_id)
                    for task_row in task_rows:
                        if task_row.get("assignee_id"):
                            turn_filter.add(task_row["assignee_id"])
                        if task_row.get("reviewer_id"):
                            turn_filter.add(task_row["reviewer_id"])
                    turn_filter = sorted(turn_filter)
                turn_rows = s.device_turn_page(
                    turn_filter, after=device_turns_after, limit=201)
                turns_more = len(turn_rows) > 200
                turn_rows = turn_rows[:200]
                if not authorized:
                    activity_rows = []
                    activity_visible = None
                elif "owner" in agent["scopes"]:
                    activity_rows = s.list_agents()
                    if wanted is None:
                        activity_visible = None
                    else:
                        def activity_visible(task, project=wanted):
                            return task.get("project_id") == project
                else:
                    scope_tasks = s.coordinator_visible_tasks(
                        agent_id, wanted)
                    scope_chans = s.coordinator_scope_channels(
                        agent_id, scope_tasks, project_id=wanted)
                    member_ids = {agent_id}
                    for cid in scope_chans:
                        member_ids.update(s.channel_member_ids(cid))
                    for scope_task in scope_tasks:
                        member_ids.add(scope_task["assignee_id"])
                        if scope_task.get("reviewer_id"):
                            member_ids.add(scope_task["reviewer_id"])
                    activity_rows = [row for row in s.list_agents()
                                     if row["id"] in member_ids]

                    def activity_visible(task, caller=agent_id):
                        return s.coordinator_task_visible(caller, task)
                activity = s.supervision_activity_counts(
                    activity_rows, task_visible=activity_visible)
                result = {"authorized": authorized,
                          "tasks": [owner_view(t, s) for t in task_rows],
                          "events": events,
                          "next_after_seq": raw_last_seq,
                          "instances": inst_rows, "claims": claim_rows,
                          "quotas": quotas,
                          "device_turns": turn_rows,
                          "activity": activity}
                _bound_snapshot(result, after_seq=after_seq,
                                task_offset=task_offset,
                                tasks_more=tasks_more,
                                inst_more=inst_more,
                                claim_more=claim_more,
                                quotas_more=quotas_more,
                                device_turns_more=turns_more)
                return result
        if name == "cancel_task":
            result = s.coordinator_cancel_task(
                agent_id, task_id, a.get("reason"),
                a.get("expected_version"),
                unrestricted="owner" in agent["scopes"])
            self._publish_task(task_id, "cancelled")
            return result
        if name == "reassign_task":
            result = s.coordinator_reassign_task(
                agent_id, task_id, a.get("agent"), a.get("reason"),
                a.get("expected_version"),
                unrestricted="owner" in agent["scopes"])
            self._publish_task(task_id, "reassigned")
            return result
        if name == "requeue_task":
            result = s.coordinator_requeue_task(
                agent_id, task_id, a.get("reason"),
                a.get("expected_version"),
                unrestricted="owner" in agent["scopes"])
            self._publish_task(task_id, "requeued")
            return result
        if name == "coordinator_grant":
            return s.grant_coordinator(
                agent_id, a.get("agent_id"), a.get("project_id"),
                a.get("cloud_channel_id"))
        if name == "coordinator_revoke":
            target = a.get("agent_id")
            if not isinstance(target, str) or not target.strip():
                raise PlatformError("agent_id 不能为空")
            return s.revoke_coordinator(
                target.strip(), a.get("project_id"), a.get("cloud_channel_id"))
        if name == "coordinator_list_grants":
            target = a.get("agent_id")
            if not isinstance(target, str) or not target.strip():
                raise PlatformError("agent_id 不能为空")
            return {"grants": s.active_grants(target.strip())}
        if name == "supervision_card":
            # Read-only feed. Visibility matches list_agents: owner sees
            # every seat; a coordinator sees only seats inside the grant
            # (themselves, grant-channel members, visible-task parties).
            # No argument is accepted, so this cannot be aimed at a write.
            if a:
                unknown = "、".join(sorted(str(k) for k in a))
                raise PlatformError(f"supervision_card 不接受参数：{unknown}")
            all_agents = s.list_agents()
            if "owner" in agent["scopes"]:
                visible = all_agents
                task_visible = None
            else:
                tasks = s.coordinator_visible_tasks(agent_id, None)
                chans = s.coordinator_scope_channels(
                    agent_id, tasks, project_id=None)
                member_ids = {agent_id}
                for cid in chans:
                    member_ids.update(s.channel_member_ids(cid))
                for t in tasks:
                    member_ids.add(t["assignee_id"])
                    if t.get("reviewer_id"):
                        member_ids.add(t["reviewer_id"])
                visible = [r for r in all_agents if r["id"] in member_ids]

                def task_visible(task, caller=agent_id):
                    return s.coordinator_task_visible(caller, task)
            return s.supervision_cards(visible, task_visible=task_visible)
        if name in ("session_live_snapshot", "session_live_input"):
            target = a.get("agent_id")
            if not isinstance(target, str) or not target.strip():
                raise PlatformError("agent_id 不能为空")
            target = target.strip()
            visible, task_visible = self._session_live_visible(agent, target)
            if not visible:
                raise PlatformError("席位不存在或不在授权范围内", 404,
                              "agent_not_found")
            if name == "session_live_snapshot":
                unknown = sorted(set(a) - {"agent_id", "after_seq", "limit"})
                if unknown:
                    raise PlatformError(
                        "session_live_snapshot 不接受参数："
                        + "、".join(str(k) for k in unknown))
                return s.session_live_snapshot(
                    target, a.get("after_seq"), a.get("limit"),
                    task_visible=task_visible)
            return s.session_live_input(agent_id, a)
        if name in _GITHUB_TOOL_NAMES:
            return _github_dispatch(agent_id, name, a, store=s, agent=agent)
        if name in _MEMORY_TOOL_NAMES:
            return _memory_dispatch(s, agent, name, a)
        raise PlatformError("未知工具")

    def dispatch_awm(self, command_identity):
        """AWM dispatch path. Not an MCP tool; tools/list is not involved."""
        if self._awm is None:
            raise PlatformError("AWM 适配器未接入", 503)
        try:
            return self._awm.run_simulated_round(command_identity, log=_log.info)
        except ValueError as exc:
            raise PlatformError(str(exc), 400) from exc

    def awm_effect_status(self, effect_key):
        """Read one persisted DispatchTicket back through the live adapter."""
        if self._awm is None:
            raise PlatformError("AWM 适配器未接入", 503)
        try:
            return effect_status(self._awm, effect_key)
        except TicketLookupError as exc:
            raise PlatformError(str(exc), 404) from exc

    # -- envelope helpers -------------------------------------------------------
    def _result(self, req_id, result):
        return {"jsonrpc": "2.0", "id": req_id, "result": result}

    def _error(self, req_id, code, message):
        return {"jsonrpc": "2.0", "id": req_id,
                "error": {"code": code, "message": message}}

    def _tool_result(self, req_id, result, is_error=False, http_status=200,
                     bound=True, tool_name=None):
        cap = _result_budget_for_tool(tool_name) if bound else None
        if isinstance(result, str):
            text = _encoded_prefix(result, cap) if bound else result
        elif bound:
            text = bounded_json(result, limit=cap)
        else:
            text = json.dumps(result, ensure_ascii=False)
        tool_result = {"content": [{"type": "text", "text": text}],
                       "isError": bool(is_error)}
        if not is_error:
            native = structured_output(result)
            if native is not None:
                tool_result["structuredContent"] = native
        body = {"jsonrpc": "2.0", "id": req_id, "result": tool_result}
        body["_http_status"] = http_status
        return body


# -- tool-result bounding (F13) ------------------------------------------------
# The cap protects MCP clients from oversized tool results. Structured
# results are never hard-cut: a hard cut mid-record leaves clients with
# unparseable text or, worse, parseable but silently incomplete records
# (a task missing its version/commit fence fields). The contract here:
# records are always whole, scalar "fence" fields of an envelope are
# never dropped, and any loss is declared with truncated=true plus
# per-field returned/total counts and a resume cursor.

MIN_RESULT_CAP = 192  # >= the largest minimal stub form (159) + headroom


def _env_positive_int(name, default):
    raw = os.environ.get(name)
    if raw is None or not str(raw).strip():
        return default
    try:
        val = int(str(raw).strip())
    except ValueError:
        return default
    return val if val >= 1 else default


def _result_hard_cap():
    return max(
        MIN_RESULT_CAP,
        _env_positive_int(
            "V5_RESULT_BUDGET_HARD_CAP_CHARS", RESULT_BUDGET_HARD_CAP_CHARS))


def _result_budget_for_tool(tool_name=None):
    hard_cap = _result_hard_cap()
    if tool_name in _READ_FILE_RESULT_TOOLS:
        budget = _env_positive_int(
            "V5_RESULT_BUDGET_READ_FILE_CHARS", RESULT_BUDGET_READ_FILE_CHARS)
    elif tool_name in _DIFF_RESULT_TOOLS:
        budget = _env_positive_int(
            "V5_RESULT_BUDGET_DIFF_CHARS", RESULT_BUDGET_DIFF_CHARS)
    elif tool_name in _SESSION_LIVE_RESULT_TOOLS:
        budget = _env_positive_int(
            "V5_RESULT_BUDGET_SESSION_LIVE_CHARS",
            RESULT_BUDGET_SESSION_LIVE_CHARS)
    elif tool_name in _SUPERVISION_RESULT_TOOLS:
        budget = _env_positive_int(
            "V5_RESULT_BUDGET_SUPERVISION_CHARS",
            RESULT_BUDGET_SUPERVISION_CHARS)
    elif tool_name in _CHANNEL_RESULT_TOOLS:
        budget = _env_positive_int(
            "V5_RESULT_BUDGET_CHANNEL_CHARS",
            RESULT_BUDGET_CHANNEL_CHARS)
    else:
        budget = _env_positive_int(
            "V5_RESULT_BUDGET_DEFAULT_CHARS", RESULT_BUDGET_DEFAULT_CHARS)
    return min(max(budget, MIN_RESULT_CAP), hard_cap)


def _result_cap(limit, structured=False):
    hard_cap = _result_hard_cap()
    if limit is None:
        cap = min(
            _env_positive_int(
                "V5_RESULT_BUDGET_DEFAULT_CHARS", MAX_RESULT_CHARS),
            hard_cap)
    else:
        cap = limit
    if isinstance(cap, bool) or not isinstance(cap, int) or cap < 1:
        raise ValueError("result cap must be a positive int")
    if structured and cap < MIN_RESULT_CAP:
        # A structured envelope needs room to declare itself: below
        # the minimum the honest answer is a parameter error, not an
        # over-cap return (e0bb92ba r3, coordinator probe at caps
        # 1/2/32/128 returning 148 chars).
        raise ValueError(
            f"result cap below the minimum {MIN_RESULT_CAP}")
    return min(cap, hard_cap)


def truncate_result_text(text, limit=None):
    """Plain-string results: cut on a Unicode code-point boundary.

    Indexing a Python str never splits a code point, including non-BMP
    characters. Only plain strings are cut this way; structured results
    go through bounded_json so records stay whole.
    """
    if not isinstance(text, str):
        raise TypeError("truncate_result_text expects str")
    cap = _result_cap(limit)
    if len(text) <= cap:
        return text
    return text[:cap]


def _dumps(value):
    return json.dumps(value, ensure_ascii=False)


_ESCAPED_CONTROLS = frozenset('\n\r\t\b\f')


def _char_cost(ch):
    """Code points one character occupies inside _dumps() output."""
    if ch in '"\\':
        return 2
    if ch in _ESCAPED_CONTROLS:
        return 2
    if ord(ch) < 0x20:
        return 6  # \\uXXXX
    return 1


def _encoded_prefix(text, cap):
    """Longest prefix of text whose JSON encoding fits cap code points
    (e0bb92ba r2: cutting raw code points first and encoding after can
    exceed the cap once quotes, backslashes and control characters are
    escaped - the bound applies to the encoded form)."""
    if len(_dumps(text)) <= cap:
        return text
    budget = cap - 2  # surrounding quotes
    used = 0
    out = []
    for ch in text:
        cost = _char_cost(ch)
        if used + cost > budget:
            break
        used += cost
        out.append(ch)
    return "".join(out)


def _item_cursor(item, field=None):
    """Continuation key of one record, defined per field (e0bb92ba r2:
    the cursor belongs to the field's contract, not to whichever key a
    record happens to carry first - the tasks field pages by task_id
    even when its records also carry seq, the events field pages by
    seq, anything else falls back to seq, then task_id, then id.
    Returns None when the record carries none of them."""
    if not isinstance(item, dict):
        return None
    if field == "tasks":
        order = ("task_id", "seq", "id")
    else:
        order = ("seq", "task_id", "id")
    for key in order:
        if item.get(key) is not None:
            return item[key]
    return None


def _record_stub(item, cap=None, field=None):
    """Bounded stand-in for one record that alone exceeds the cap
    (e0bb92ba hard bound): identity keys survive so the caller can
    fetch the record individually (task text fields page back through
    get_task_field, event text through get_event_field - the hint
    names the reader that actually serves this field, e0bb92ba r3);
    the omission is declared, never silent. An identity value too
    long to fit is truncated and declared via identity_truncated -
    the stub never exceeds the cap."""
    if field == "events":
        hint = ("single record exceeds the result cap;"
                " fetch its text in chunks via get_event_field"
                " by seq")
    elif field == "instances":
        hint = ("single record exceeds the result cap;"
                " fetch its fields in chunks via get_instance_field"
                " by agent_id + instance_id")
    elif field == "claims":
        hint = ("single record exceeds the result cap;"
                " fetch its fields in chunks via get_claim_field"
                " by channel_id + state")
    elif field == "quotas":
        hint = ("single record exceeds the result cap;"
                " fetch its fields in chunks via get_quota_field"
                " by agent_id")
    else:
        hint = ("single record exceeds the result cap;"
                " fetch it individually by id"
                " (text fields: get_task_field)")
    stub = {"_oversized_record": True,
            "error": hint,
            "record_chars": len(_dumps(item))}
    if isinstance(item, dict):
        truncated = False
        for key in ("task_id", "title", "seq", "id", "agent_id", "instance_id",
                    "channel_id", "state", "actor_id", "generation"):
            value = item.get(key)
            if value is None:
                continue
            if isinstance(value, str) and len(value) > 120:
                stub[key] = value[:100]
                truncated = True
            else:
                stub[key] = value
        if truncated:
            stub["identity_truncated"] = True
    if cap is not None and len(_dumps(stub)) > cap:
        minimal = {"_oversized_record": True, "error": stub["error"],
                   "record_chars": stub["record_chars"]}
        if len(_dumps(minimal)) <= cap:
            return minimal
    return stub


def _paginate_list(items, budget):
    """Keep a prefix of whole items whose encoding fits budget.

    A record that ALONE exceeds the budget is replaced by its bounded
    stub (see _record_stub) instead of being returned whole, so the
    output has a hard bound; pagination then continues with the next
    records. Returns (kept_items, oversized_single).
    """
    kept = []
    used = 2  # the surrounding [ ]
    oversized_single = False
    for item in items:
        size = len(_dumps(item)) + (1 if kept else 0)
        if size - (1 if kept else 0) > budget:
            item = _record_stub(item, cap=budget)
            size = len(_dumps(item)) + (1 if kept else 0)
            oversized_single = True
        if kept and used + size > budget:
            break
        kept.append(item)
        used += size
    return kept, oversized_single


def _stub_envelope(result, cap):
    """Bounded error envelope for a result whose scalar skeleton alone
    exceeds the cap (e0bb92ba hard bound): small scalar fence fields
    survive (ids, version, commit, state), the rest are named in
    omitted_fields, and the omission is declared - never a silent cut
    and never an unbounded return."""
    stub = {"_oversized_record": True,
            "error": "result exceeds the result cap;"
                     " fetch the record individually by id",
            "record_chars": len(_dumps(result)),
            "oversized": True}
    omitted = []
    for k, v in result.items():
        if k in stub:
            continue
        if v is None or isinstance(v, (str, int, float, bool)):
            if len(_dumps(v)) <= 120:
                stub[k] = v
            else:
                omitted.append(k)
        elif isinstance(v, list) and not v:
            stub[k] = v
        else:
            omitted.append(k)
    if omitted:
        stub["omitted_fields"] = omitted
    if len(_dumps(stub)) > cap:
        minimal = {"_oversized_record": True, "error": stub["error"],
                   "record_chars": stub["record_chars"], "oversized": True}
        truncated = False
        for key in ("task_id", "title", "seq", "id", "agent_id", "instance_id",
                    "channel_id", "state", "actor_id", "generation"):
            if isinstance(result, dict) and result.get(key) is not None:
                value = result[key]
                if isinstance(value, str) and len(value) > 120:
                    minimal[key] = value[:100]
                    truncated = True
                else:
                    minimal[key] = value
        if truncated:
            minimal["identity_truncated"] = True
        if len(_dumps(minimal)) > cap:
            # Constant floor: no identity survives at this cap; the
            # declaration itself is the smallest honest answer.
            return {"_oversized_record": True, "error": stub["error"],
                    "record_chars": stub["record_chars"], "oversized": True}
        return minimal
    return stub


def _events_cursor(items):
    """Continuation for an events list: the seq of the last FULLY
    delivered record before the first stub. A stubbed record's
    content never reached the caller, so the cursor must not advance
    past it (e0bb92ba r3): with only stubs kept it points just before
    the first stub, so a re-read returns the stub and its recovery
    hint instead of silently skipping the event."""
    last_whole = None
    for item in items:
        if not isinstance(item, dict):
            continue
        seq = item.get("seq")
        if item.get("_oversized_record"):
            if isinstance(seq, int) and not isinstance(seq, bool):
                return last_whole if last_whole is not None else seq - 1
            return last_whole
        if isinstance(seq, int) and not isinstance(seq, bool):
            last_whole = seq
    return last_whole


def _bound_dict(value, cap):
    """Paginate a dict result's list fields at record level.

    Cursors are defined per endpoint and per field (e0bb92ba): every
    trimmed field declares its own continuation in resume_cursors
    (events by seq, tasks by task_id, others by id); the legacy single
    resume_cursor survives only as an alias when exactly one field was
    trimmed. The envelope's next_after_seq belongs to the supervision
    endpoint's "events" field alone - only that field may move it, so
    no other list can overwrite the event cursor. List fields are
    trimmed largest-first, never below one item. Hard bound: a single
    record larger than the cap is replaced by its bounded stub, and a
    scalar skeleton that alone exceeds the cap becomes the bounded
    stub envelope - the output never exceeds the cap.
    """
    result = dict(value)
    list_fields = [k for k, v in result.items() if isinstance(v, list)]
    # Work on copies: stubbing replaces slots in the caller's list
    # otherwise (e0bb92ba r2 - the input object must stay untouched).
    for k in list_fields:
        result[k] = list(result[k])
    totals = {k: len(result[k]) for k in list_fields}
    # Stub oversized single records FIRST: trimming before stubbing
    # would drop healthy records to chase one giant it can never fit.
    stubbed_fields = []
    for k in list_fields:
        items = result[k]
        for i, item in enumerate(items):
            if len(_dumps(item)) > cap:
                items[i] = _record_stub(item, cap=cap, field=k)
                if k not in stubbed_fields:
                    stubbed_fields.append(k)
    trimmed = list(stubbed_fields)
    # Reserve room for the pagination metadata added below.
    while len(_dumps(result)) > cap - 200:
        candidates = [k for k in list_fields if len(result[k]) > 1]
        if not candidates:
            break
        field = max(candidates, key=lambda k: len(_dumps(result[k])))
        result[field] = result[field][:-1]
        if field not in trimmed:
            trimmed.append(field)
    if not trimmed:
        if len(_dumps(result)) <= cap:
            return result
        return _stub_envelope(result, cap)
    result["truncated"] = True
    result["truncated_fields"] = {
        k: {"returned": len(result[k]), "total": totals[k]} for k in trimmed
    }
    if stubbed_fields:
        result["stubbed_fields"] = stubbed_fields
    def _refresh_cursors():
        cursors = {}
        for k in trimmed:
            if not result[k]:
                continue
            if k == "events":
                cursor = _events_cursor(result[k])
            else:
                cursor = _item_cursor(result[k][-1], field=k)
            if cursor is not None:
                cursors[k] = cursor
        if cursors:
            result["resume_cursors"] = cursors
            if len(cursors) == 1:
                result["resume_cursor"] = next(iter(cursors.values()))
        if "events" in trimmed and result.get("events") \
                and "next_after_seq" in result:
            cursor = _events_cursor(result["events"])
            if cursor is not None:
                result["next_after_seq"] = cursor

    _refresh_cursors()
    # Metadata can itself push a borderline envelope over the cap.
    # The courtesy alias goes first; continuation info is then kept
    # by trimming records further (declared in truncated_fields) -
    # it is never dropped silently (e0bb92ba r3). Only when even one
    # record per field plus the metadata cannot fit does the stub
    # envelope take over, naming resume_cursors in omitted_fields.
    if len(_dumps(result)) > cap:
        result.pop("resume_cursor", None)
    while len(_dumps(result)) > cap:
        candidates = [k for k in list_fields if len(result[k]) > 1]
        if not candidates:
            break
        field = max(candidates, key=lambda k: len(_dumps(result[k])))
        result[field] = result[field][:-1]
        result["truncated_fields"][field]["returned"] -= 1
        _refresh_cursors()
        result.pop("resume_cursor", None)
    if len(_dumps(result)) > cap:
        return _stub_envelope(result, cap)
    return result


def _field_chunk(identity, record, field, a):
    """Shared chunked field reply for the supervision recovery
    readers (2cdb4ea2 r3): any field of the record, rendered as text
    (dicts via _dumps), paged by offset/limit exactly like
    get_task_field - same return shape, same pagination errors."""
    if not isinstance(field, str) or field not in record:
        raise PlatformError("不支持的字段", 400, "invalid_field")
    offset = a.get("offset", 0)
    limit = a.get("limit", 2000)
    if type(offset) is not int or offset < 0 or \
            type(limit) is not int or not 1 <= limit <= 4000:
        raise PlatformError("invalid pagination", 400, "invalid_pagination")
    value = record.get(field)
    if isinstance(value, str):
        text = value
    elif value is None:
        text = ""
    else:
        text = _dumps(value)
    chunk = text[offset:offset + limit]
    out = dict(identity)
    out.update({"field": field, "offset": offset,
                "total_chars": len(text), "returned_chars": len(chunk),
                "truncated": offset + len(chunk) < len(text),
                "text": chunk})
    return out


def _coordinator_scope_union(s, agent_id, project_id):
    """(channel_ids, member_ids) a coordinator may see for field
    recovery: one granted project's scope, or the union over all
    their granted projects when project_id is None. An ungranted
    project yields empty sets, which the readers turn into 404 -
    the same non-leak semantics as get_task_field."""
    if project_id is not None:
        resolved = s.resolve_coordinator_project(agent_id, project_id)
        if resolved is None:
            return set(), set()
        chan_ids, member_ids = s.coordinator_scope_members(
            agent_id, resolved)
        return set(chan_ids), set(member_ids)
    chans, members = set(), set()
    for p in s.coordinator_projects(agent_id):
        c, m = s.coordinator_scope_members(agent_id, p)
        chans |= set(c)
        members |= set(m)
    return chans, members


def _bound_snapshot(result, *, after_seq, task_offset, tasks_more,
                    inst_more, claim_more, quotas_more,
                    device_turns_more=False):
    """Bound one supervision_snapshot result in place (2cdb4ea2 r2).

    The endpoint's own contract, replacing the old blanket exemption
    from the result cap: each collection arrives paged (<= 200, probed
    at 201) behind its own resumable cursor; here oversized single
    records are replaced by identity stubs (fields recover through
    get_task_field / get_event_field / get_instance_field /
    get_claim_field / get_quota_field), then collections are trimmed
    largest-first until the whole envelope fits MAX_RESULT_CHARS.
    Cursors are recomputed from what was
    actually delivered, so a trim never skips a record: events use
    _events_cursor (never past a stub), tasks resume by offset,
    instances/claims/quotas by their last delivered key. Trimming is
    declared in truncated_fields with page-local totals, stubbing in
    stubbed_fields - the same vocabulary as _bound_dict.
    """
    cols = ("tasks", "events", "instances", "claims", "quotas")
    if "device_turns" in result:
        cols = cols + ("device_turns",)
    totals = {k: len(result[k]) for k in cols}
    stubbed = []
    for k in cols:
        items = result[k]
        for i, item in enumerate(items):
            if len(_dumps(item)) > MAX_RESULT_CHARS:
                items[i] = _record_stub(item, cap=MAX_RESULT_CHARS, field=k)
                if k not in stubbed:
                    stubbed.append(k)
    trimmed = list(stubbed)
    # Whole-envelope hard cap, cursors and declarations included in
    # the margin (coordinator ruling on 2cdb4ea2 r2): collections are
    # trimmed largest-first, never below one record while another
    # collection holds more, so simultaneous overflow still leaves
    # every collection deliverable and pageable - no starvation.
    # Cursors are recomputed from the delivered records below, so a
    # trim defers records to the next page instead of dropping them.
    # The envelope is measured WITH cursors and declarations in
    # place and re-measured after every pop: the declarations add
    # chars of their own, and bounding before adding them let the
    # generic result bounder trim a second time afterwards and
    # desync the cursors from the records actually delivered
    # (release task 02548fcc: claims walk lost 22 of 250 records
    # when event rows grew actor/generation keys).
    while True:
        ev = result["events"]
        if ev:
            cursor = _events_cursor(ev)
            result["next_after_seq"] = cursor if cursor is not None else after_seq
        else:
            result["next_after_seq"] = after_seq
        result["next_task_offset"] = (
            task_offset + len(result["tasks"])
            if tasks_more or len(result["tasks"]) < totals["tasks"] else None)
        inst = result["instances"]
        result["next_instances_after"] = (
            f'{inst[-1]["agent_id"]} {inst[-1]["instance_id"]}'
            if inst and (inst_more or len(inst) < totals["instances"]) else None)
        cl = result["claims"]
        result["next_claims_after"] = (
            f'{cl[-1]["channel_id"]} {cl[-1]["state"]}'
            if cl and (claim_more or len(cl) < totals["claims"]) else None)
        qu = result["quotas"]
        result["next_quotas_after"] = (
            qu[-1]["agent_id"]
            if qu and (quotas_more or len(qu) < totals["quotas"]) else None)
        if "device_turns" in result:
            dt = result["device_turns"]
            result["next_device_turns_after"] = (
                f'{dt[-1]["device_id"]} {dt[-1]["agent_id"]}'
                if dt and (device_turns_more
                           or len(dt) < totals["device_turns"]) else None)
        if trimmed:
            result["truncated"] = True
            result["truncated_fields"] = {
                k: {"returned": len(result[k]), "total": totals[k]}
                for k in trimmed}
        if stubbed:
            result["stubbed_fields"] = stubbed
        if len(_dumps(result)) <= MAX_RESULT_CHARS - 300:
            break
        candidates = [k for k in cols if len(result[k]) > 1]
        if not candidates:
            # Combination overflow (release 02548fcc, ChatGPT
            # 2026-12-01): every collection is down to a single
            # record, yet the envelope still exceeds the cap.
            # Popping a collection's only record would drop it
            # silently behind its cursor, and breaking out left the
            # oversized envelope to the generic bounder, whose
            # second truncation desynced cursors and could drop a
            # whole collection. Stub the largest remaining whole
            # record instead: identity survives, the omission is
            # declared in stubbed_fields, and the fields page back
            # through the get_*_field readers.
            whole = [(len(_dumps(item)), k, i)
                     for k in cols for i, item in enumerate(result[k])
                     if not (isinstance(item, dict)
                             and item.get("_oversized_record"))]
            if not whole:
                break
            _, field, idx = max(whole)
            result[field][idx] = _record_stub(
                result[field][idx], cap=MAX_RESULT_CHARS, field=field)
            if field not in stubbed:
                stubbed.append(field)
            if field not in trimmed:
                trimmed.append(field)
            continue
        field = max(candidates, key=lambda k: len(_dumps(result[k])))
        result[field].pop()
        if field not in trimmed:
            trimmed.append(field)
    return result


def bounded_json(value, limit=None):
    """Encode a structured tool result within the code-point cap.

    Values that fit are encoded unchanged. Oversized values follow the
    record-complete contract documented above _bound_dict; a bare list
    is wrapped with pagination metadata only when it is paginated.
    """
    cap = _result_cap(limit)
    text = _dumps(value)
    if len(text) <= cap:
        return text
    if not isinstance(value, str):
        # Bounding a structured value needs room for the envelope to
        # declare itself; enforce the minimum only on this path, so a
        # small value under a small cap still passes through whole.
        cap = _result_cap(limit, structured=True)
    if isinstance(value, dict):
        return _dumps(_bound_dict(value, cap))
    if isinstance(value, list):
        kept, oversized_single = _paginate_list(value, cap - 200)
        wrapped = {"items": kept, "truncated": True,
                   "returned_count": len(kept), "total_count": len(value)}
        if oversized_single:
            wrapped["oversized"] = True
        # Hard bound (e0bb92ba r2): the wrapped form itself must fit -
        # drop trailing records (and say so) until it does.
        while len(_dumps(wrapped)) > cap and wrapped["items"]:
            wrapped["items"] = wrapped["items"][:-1]
            wrapped["returned_count"] = len(wrapped["items"])
            wrapped["oversized"] = True
        if wrapped["items"]:
            cursor = _item_cursor(wrapped["items"][-1])
            if cursor is not None:
                wrapped["resume_cursor"] = cursor
            else:
                wrapped.pop("resume_cursor", None)
        if len(_dumps(wrapped)) > cap:
            return _dumps(_stub_envelope(wrapped, cap))
        return _dumps(wrapped)
    if isinstance(value, str):
        return _dumps(_encoded_prefix(value, cap))
    return text


HAND_TURN_REPORT_PATH = "/api/open/v1/hand/turn-reports"

# AGY Hand (feat/hand-turn-report-20261202) posts the design 2.4 batch
# plus a few fields the approved ingest contract does not store: trigger,
# a sibling device object, full 2.3 objects inside reports[], and
# turn.paused. Drop only that known surplus here. apply() still rejects
# any other unknown field, and the stored overlay stays unchanged.
_AGY_BATCH_EXTRA = frozenset({"trigger", "device"})
_AGY_ITEM_EXTRA = frozenset({
    "schema_version", "report_id", "reported_at", "sequence", "device",
})
_AGY_TURN_EXTRA = frozenset({"paused"})


def project_hand_turn_report(body):
    """Map a Hand POST body onto the envelope device_turn_report.apply accepts.

    A body that is already a design 2.3 or 2.4 envelope is returned as-is,
    except turn.paused, which is an overlay and not an authoritative field.
    """
    if not isinstance(body, dict):
        return body
    if "reports" in body or "device_summary" in body:
        summary = body.get("device_summary")
        device = body.get("device")
        if isinstance(summary, dict) and isinstance(device, dict) \
                and "agent_runtime_version" not in summary \
                and device.get("agent_runtime_version") is not None:
            summary = dict(summary)
            summary["agent_runtime_version"] = device.get("agent_runtime_version")
        out = {key: value for key, value in body.items()
               if key not in _AGY_BATCH_EXTRA}
        if summary is not body.get("device_summary"):
            out["device_summary"] = summary
        reports = out.get("reports")
        if isinstance(reports, list):
            out["reports"] = [_project_hand_item(item) for item in reports]
        return out
    return _strip_turn_paused(body)


def _project_hand_item(item):
    if not isinstance(item, dict):
        return item
    return _strip_turn_paused(
        {key: value for key, value in item.items() if key not in _AGY_ITEM_EXTRA})


def _strip_turn_paused(obj):
    turn = obj.get("turn") if isinstance(obj, dict) else None
    if not isinstance(turn, dict) or not any(key in turn for key in _AGY_TURN_EXTRA):
        return obj
    copied = dict(obj)
    copied["turn"] = {key: value for key, value in turn.items()
                      if key not in _AGY_TURN_EXTRA}
    return copied


def _hand_report_device_id(report):
    if not isinstance(report, dict):
        return None
    summary = report.get("device_summary")
    if isinstance(summary, dict) and isinstance(summary.get("device_id"), str):
        return summary["device_id"].strip()
    device = report.get("device")
    if isinstance(device, dict) and isinstance(device.get("device_id"), str):
        return device["device_id"].strip()
    return None


def _json_body(handler):
    try:
        length = int(handler.headers.get("Content-Length") or 0)
    except ValueError:
        length = 0
    if length <= 0:
        raise PlatformError("请求体不能为空", 400)
    if length > MAX_BODY_BYTES:
        raise PlatformError(f"请求体超过 {MAX_BODY_BYTES} 字节", 413)
    raw = handler.rfile.read(length)
    try:
        return json.loads(raw.decode("utf-8"))
    except (ValueError, UnicodeDecodeError):
        raise PlatformError("请求体不是合法的 JSON", 400)


def make_handler(service, store, hub=None, webhook_only=False):
    # WS subscribers share the hub with the MCP service (publish on post).
    # A fresh hub here keeps old call sites working; main() passes the
    # same hub to both so posts actually reach subscribers.
    hub = hub if hub is not None else ChannelHub()
    oauth = PlatformOAuth(store)
    public = PublicMCP(store)
    oauth.public = public

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *args):
            pass  # metadata-only logging below; no request paths in logs

        def _reject_other_method(self):
            # Webhook-only listener: everything but the channel-webhook
            # POST is 404. Main listener keeps its 501 for these methods.
            if webhook_only:
                self._send_json(404, {"ok": False, "error": "not_found"})
            else:
                self._send_json(501, {"ok": False,
                                      "error": "not_implemented"})

        do_PUT = _reject_other_method
        do_DELETE = _reject_other_method
        do_PATCH = _reject_other_method
        do_OPTIONS = _reject_other_method

        def do_HEAD(self):
            self.send_response(404 if webhook_only else 501)
            self.send_header("Content-Length", "0")
            self.end_headers()

        def _send_json(self, status, obj, headers=()):
            session_id = getattr(self, "_mcp_session_id", "")
            if session_id and not any(name.lower() == "mcp-session-id" for name, _ in headers):
                headers = tuple(headers) + (("Mcp-Session-Id", session_id),)
            body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            for name, value in headers:
                self.send_header(name, value)
            self.end_headers()
            self.wfile.write(body)

        def _send_text(self, status, text):
            body = text.encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def _handle_seat_ws(self):
            """GET /api/open/v1/seat — authenticated App seat socket.

            The first client text frame must be seat_register. Cloud-channel
            membership is checked at dispatch and again on every task_event;
            register.channels contains device-local channel IDs, which do not
            identify a cloud channel by themselves.
            """
            auth = self.headers.get("Authorization") or ""
            if not auth.startswith("Bearer "):
                self._send_json(401, {"ok": False, "error": "need_token"})
                return
            try:
                agent = store.authenticate(
                    auth[len("Bearer "):].strip(),
                    device_fingerprint=self.headers.get(
                        "X-Device-Fingerprint"))
            except PlatformError as exc:
                self._send_json(401, {"ok": False, "error": exc.code})
                return
            upgrade = (self.headers.get("Upgrade") or "").lower()
            connection_header = (self.headers.get("Connection") or "").lower()
            key = self.headers.get("Sec-WebSocket-Key")
            if (upgrade != "websocket" or "upgrade" not in connection_header
                    or not key):
                self._send_json(400, {"ok": False, "error": "need_websocket_upgrade"})
                return
            self.send_response(101, "Switching Protocols")
            self.send_header("Upgrade", "websocket")
            self.send_header("Connection", "Upgrade")
            self.send_header("Sec-WebSocket-Accept", _ws_accept_key(key))
            self.end_headers()
            self.wfile.flush()

            conn = self.connection
            send_lock = threading.Lock()

            def writer(frame):
                data = _ws_encode_text(json.dumps(frame, ensure_ascii=False))
                with send_lock:
                    conn.sendall(data)

            ws = _WsConn(conn, max_frame_bytes=MAX_BODY_BYTES)
            registered = False
            app_instance_id = None
            conn.settimeout(30)
            try:
                opcode, raw = ws.recv_frame()
                if opcode != 0x1:
                    raise SeatError("首帧必须是 seat_register", code="seat_register_required")
                try:
                    registration = json.loads(raw.decode("utf-8"))
                except (UnicodeDecodeError, ValueError):
                    raise SeatError("seat_register 不是合法 JSON", code="bad_json")
                if not isinstance(registration, dict) or registration.get("type") != "seat_register":
                    raise SeatError("首帧必须是 seat_register", code="seat_register_required")
                app_instance_id = registration.get("app_instance_id")
                registered_agent_id = registration.get("agent_id")
                channels = registration.get("channels")
                platform = registration.get("platform")
                app_version = registration.get("app_version")
                if (not isinstance(app_instance_id, str) or not app_instance_id.strip()
                        or len(app_instance_id) > 120):
                    raise SeatError("app_instance_id 格式无效", code="invalid_registration")
                if registered_agent_id != agent["id"]:
                    raise SeatError("agent_id 必须与 Bearer 主体一致", 403,
                                    "seat_identity_mismatch")
                if (not isinstance(channels, list) or len(channels) > 256
                        or any(not isinstance(ch, str) or not ch or len(ch) > 120
                               for ch in channels)):
                    raise SeatError("channels 必须是本地频道 ID 列表", code="invalid_registration")
                channels = list(dict.fromkeys(channels))
                if platform not in ("android", "ios"):
                    raise SeatError("platform 只能是 android 或 ios", code="invalid_registration")
                if not isinstance(app_version, str) or len(app_version) > 80:
                    raise SeatError("app_version 格式无效", code="invalid_registration")
                service.seats.register(
                    agent["id"], app_instance_id, channels, platform,
                    app_version, conn, writer)
                registered = True
                service.seats.touch(agent["id"], conn)
                writer({"type": "seat_registered", "agent_id": agent["id"],
                        "app_instance_id": app_instance_id, "server": SERVER_NAME,
                        "version": VERSION, "heartbeat_seconds": 30})
                service.seats.flush_agent(agent["id"])
                while True:
                    try:
                        opcode, raw = ws.recv_frame()
                    except socket.timeout:
                        with send_lock:
                            conn.sendall(_ws_encode_frame(b"", 0x9))
                        continue
                    except (EOFError, OSError):
                        break
                    service.seats.touch(agent["id"], conn)
                    if opcode == 0x9:
                        with send_lock:
                            conn.sendall(_ws_encode_frame(raw, 0xA))
                        continue
                    if opcode == 0xA:
                        continue
                    if opcode == 0x8:
                        try:
                            with send_lock:
                                conn.sendall(_ws_encode_frame(raw, 0x8))
                        except OSError:
                            pass
                        break
                    if opcode != 0x1:
                        writer({"type": "seat_error", "error": "text_frame_required"})
                        continue
                    try:
                        frame = json.loads(raw.decode("utf-8"))
                        if not isinstance(frame, dict):
                            raise ValueError("frame must be an object")
                        frame_type = frame.get("type")
                        if frame_type == "task_ack":
                            result = service.seats.acknowledge(
                                agent["id"], frame.get("task_id"))
                            writer({"type": "task_ack_confirmed", **result})
                        elif frame_type == "task_event":
                            result = service.seats.apply_task_event(agent["id"], frame)
                            if result.get("message"):
                                service.seats.publish_writeback(result["message"])
                            writer({"type": "task_event_ack", "task_id": result["task_id"],
                                    "seq": result["seq"],
                                    "duplicate": result["duplicate"]})
                        elif frame_type == "ping":
                            writer({"type": "pong", "at": time.time()})
                        else:
                            writer({"type": "seat_error", "error": "unknown_frame_type"})
                    except SeatError as exc:
                        writer({"type": "seat_error", "error": exc.code,
                                "message": exc.message})
                    except (UnicodeDecodeError, ValueError, TypeError):
                        writer({"type": "seat_error", "error": "bad_frame"})
            except (SeatError, ValueError) as exc:
                error = exc.code if isinstance(exc, SeatError) else "frame_too_large"
                message = exc.message if isinstance(exc, SeatError) else "WebSocket frame too large"
                try:
                    writer({"type": "seat_error", "error": error, "message": message})
                except OSError:
                    pass
            except (EOFError, OSError, socket.timeout):
                pass
            finally:
                if registered:
                    service.seats.unregister(agent["id"], conn)
                self.close_connection = True
                try:
                    conn.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
                try:
                    conn.close()
                except OSError:
                    pass

        def _handle_channel_ws(self, channel_id):
            """GET /api/open/v1/channel/ws — WebSocket subscription (P3).

            Auth: Bearer token (same store.authenticate as MCP). The
            channel must exist and the caller must be a channel member
            (membership gate, 2026-11-23; posting auto-joins). On success: 101 + a
            {"type":"hello"} event, then the connection stays open: the
            server pings every 20 s of silence and pushes a
            {"type":"message", ...} event for every post on the channel.
            This is a subscribe-only socket; posting still goes through
            MCP tools/call (agent_channel_post). Text/binary frames from
            the client are ignored.
            """
            auth = self.headers.get("Authorization") or ""
            if not auth.startswith("Bearer "):
                self._send_json(401, {"ok": False, "error": "need_token"})
                return
            try:
                agent = store.authenticate(
                    auth[len("Bearer "):].strip(),
                    device_fingerprint=self.headers.get(
                        "X-Device-Fingerprint"))
            except PlatformError as exc:
                self._send_json(401, {"ok": False, "error": exc.message})
                return
            if not store.channel_exists(channel_id):
                self._send_json(404, {"ok": False, "error": "channel_not_found"})
                return
            if (store.get_member_role(channel_id, agent["id"]) is None
                    and not store.is_machine_owner(agent["id"])):
                self._send_json(403, {"ok": False, "error": "not_a_channel_member"})
                return
            upgrade = (self.headers.get("Upgrade") or "").lower()
            connection = (self.headers.get("Connection") or "").lower()
            key = self.headers.get("Sec-WebSocket-Key")
            if upgrade != "websocket" or "upgrade" not in connection or not key:
                self._send_json(400, {"ok": False, "error": "need_websocket_upgrade"})
                return
            # 101 — no Content-Length, no body.
            self.send_response(101, "Switching Protocols")
            self.send_header("Upgrade", "websocket")
            self.send_header("Connection", "Upgrade")
            self.send_header("Sec-WebSocket-Accept", _ws_accept_key(key))
            self.end_headers()
            self.wfile.flush()
            _log.info("channel ws subscribe agent=%s channel=%s",
                      agent["id"], channel_id)
            conn = self.connection
            send_lock = threading.Lock()

            def writer(event):
                data = _ws_encode_text(json.dumps(event, ensure_ascii=False))
                with send_lock:
                    conn.sendall(data)

            hub.subscribe(channel_id, writer)
            try:
                writer({"type": "hello", "channel_id": channel_id,
                        "server": SERVER_NAME, "version": VERSION})
                conn.settimeout(_WS_PING_INTERVAL)
                ws = _WsConn(conn)
                while True:
                    try:
                        opcode, payload = ws.recv_frame()
                    except socket.timeout:
                        # idle: protocol ping; a dead peer fails the
                        # send and drops out of the loop.
                        with send_lock:
                            conn.sendall(_ws_encode_frame(b"", 0x9))
                        continue
                    except (EOFError, OSError):
                        break
                    if opcode == 0x9:  # ping -> pong
                        with send_lock:
                            conn.sendall(_ws_encode_frame(payload, 0xA))
                    elif opcode == 0x8:  # close -> echo close, then done
                        try:
                            with send_lock:
                                conn.sendall(_ws_encode_frame(payload, 0x8))
                        except OSError:
                            pass
                        break
                    # text/binary: subscribe-only socket, ignored.
            finally:
                hub.unsubscribe(channel_id, writer)
                self.close_connection = True
                try:
                    conn.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
                try:
                    conn.close()
                except OSError:
                    pass
            _log.info("channel ws closed agent=%s channel=%s",
                      agent["id"], channel_id)

        def _handle_task_ws(self, task_id):
            """GET /api/open/v1/tasks/ws — task progress stream (A2A).

            Same handshake/auth as the channel socket. Only a stakeholder
            may subscribe (the task's assignee, its sender, or owner
            scope); anyone else gets the same 404 as a missing task.
            On success: 101 + {"type":"hello"} + a snapshot {"type":"task",
            "event":"snapshot", ...}, then a {"type":"task", ...} event for
            every claim/progress/submit/release/decision on the task.
            Subscribe-only socket; acting still goes through tools/call
            or the A2A methods. The server pings every 20 s of silence.
            """
            auth = self.headers.get("Authorization") or ""
            if not auth.startswith("Bearer "):
                self._send_json(401, {"ok": False, "error": "need_token"})
                return
            try:
                agent = store.authenticate(
                    auth[len("Bearer "):].strip(),
                    device_fingerprint=self.headers.get(
                        "X-Device-Fingerprint"))
            except PlatformError as exc:
                self._send_json(401, {"ok": False, "error": exc.message})
                return
            row = store.get_task(task_id) if task_id else None
            if row is None or not _a2a_visible(row, agent, store):
                self._send_json(404, {"ok": False, "error": "task_not_found"})
                return
            upgrade = (self.headers.get("Upgrade") or "").lower()
            connection = (self.headers.get("Connection") or "").lower()
            key = self.headers.get("Sec-WebSocket-Key")
            if upgrade != "websocket" or "upgrade" not in connection or not key:
                self._send_json(400, {"ok": False, "error": "need_websocket_upgrade"})
                return
            self.send_response(101, "Switching Protocols")
            self.send_header("Upgrade", "websocket")
            self.send_header("Connection", "Upgrade")
            self.send_header("Sec-WebSocket-Accept", _ws_accept_key(key))
            self.end_headers()
            self.wfile.flush()
            _log.info("task ws subscribe agent=%s task=%s",
                      agent["id"], task_id)
            conn = self.connection
            send_lock = threading.Lock()

            def writer(event):
                # The hub wraps every publish as {"type": "message",
                # "channel_id": ..., "message": <payload>} (its channel
                # contract). Task subscribers get the inner task event
                # unwrapped: {"type": "task", "event": ..., ...}.
                inner = event
                if isinstance(event, dict) and event.get("type") == "message":
                    inner = event.get("message", event)
                data = _ws_encode_text(json.dumps(inner, ensure_ascii=False))
                with send_lock:
                    conn.sendall(data)

            hub.subscribe("task:" + task_id, writer)
            try:
                writer({"type": "hello", "task_id": task_id,
                        "server": SERVER_NAME, "version": VERSION})
                writer({"type": "task", "task_id": task_id,
                        "event": "snapshot", "state": row["state"],
                        "task": _a2a_task(row, store)})
                conn.settimeout(_WS_PING_INTERVAL)
                ws = _WsConn(conn)
                while True:
                    try:
                        opcode, payload = ws.recv_frame()
                    except socket.timeout:
                        with send_lock:
                            conn.sendall(_ws_encode_frame(b"", 0x9))
                        continue
                    except (EOFError, OSError):
                        break
                    if opcode == 0x9:  # ping -> pong
                        with send_lock:
                            conn.sendall(_ws_encode_frame(payload, 0xA))
                    elif opcode == 0x8:  # close -> echo close, then done
                        try:
                            with send_lock:
                                conn.sendall(_ws_encode_frame(payload, 0x8))
                        except OSError:
                            pass
                        break
                    # text/binary: subscribe-only socket, ignored.
            finally:
                hub.unsubscribe("task:" + task_id, writer)
                self.close_connection = True
                try:
                    conn.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
                try:
                    conn.close()
                except OSError:
                    pass
            _log.info("task ws closed agent=%s task=%s",
                      agent["id"], task_id)

        def do_GET(self):
            parsed = urlparse(self.path)
            path = parsed.path
            if webhook_only:
                self._send_json(404, {"ok": False, "error": "not_found"})
                return
            if public.handle_owner_api(self, "GET", path):
                return
            if oauth.get(self, path, parsed.query):
                return
            if path == "/.well-known/agent.json":
                # A2A Agent Card: public discovery document, no auth,
                # no secrets. Host comes from the request (NAT: the public
                # IP is whatever the caller connected to).
                host = self.headers.get("Host") or os.environ.get("V5_PUBLIC_HOST", "localhost")
                self._send_json(200, _a2a_card(host))
            elif path == "/api/open/v1/mcp/health":
                if service.ready:
                    self._send_json(200, {"ok": True, "server": SERVER_NAME,
                                          "version": VERSION, "endpoint": "/api/open/v1/mcp",
                                          "ready": True,
                                          **webhook_listener_fields(service)})
                else:
                    # Anonymous endpoint: never expose the raw recovery
                    # exception text (it may contain database paths,
                    # SQL or environment details). The full traceback
                    # is in the server log; the public value is a
                    # stable, sanitized code. service.recovery_error
                    # keeps the full text for authenticated diagnostics.
                    self._send_json(503, {"ok": False, "server": SERVER_NAME,
                                          "version": VERSION, "endpoint": "/api/open/v1/mcp",
                                          "ready": False,
                                          "recovery_error": "recovery_failed",
                                          **webhook_listener_fields(service)})
            elif path == "/api/open/v1/channel/ws":
                channel_id = parse_qs(parsed.query).get("channel_id", [None])[0]
                if not channel_id:
                    self._send_json(400, {"ok": False, "error": "channel_id_required"})
                    return
                self._handle_channel_ws(channel_id)
            elif path == "/api/open/v1/seat":
                self._handle_seat_ws()
            elif path == "/api/open/v1/tasks/ws":
                task_id = parse_qs(parsed.query).get("task_id", [None])[0]
                if not task_id:
                    self._send_json(400, {"ok": False, "error": "task_id_required"})
                    return
                self._handle_task_ws(task_id)
            elif path in (WEBSEAT_DIAGNOSTIC_PATH,
                          WEBSEAT_DIAG_ALIAS_PATH):
                self._handle_webseat_diagnostics("GET", parsed.query)
            elif path == supervision_stream.PATH:
                # Read-only side path. Push failures stay in this handler.
                supervision_stream.handle_get(self, service, store, parsed)
            elif path == "/":
                self._send_text(200, f"{SERVER_NAME} {VERSION} — WhereverCode platform endpoint\n"
                                     "MCP: POST /api/open/v1/mcp\n"
                                     "A2A: GET /.well-known/agent.json, "
                                     "POST /api/open/v1/a2a\n"
                                     "WS: GET /api/open/v1/channel/ws?channel_id=... "
                                     "(Bearer + Upgrade: websocket)\n"
                                     "WS: GET /api/open/v1/seat "
                                     "(Bearer + Upgrade: websocket)\n"
                                     "WS: GET /api/open/v1/tasks/ws?task_id=... "
                                     "(Bearer + Upgrade: websocket)\n"
                                     "SSE: GET /api/open/v1/supervision/events "
                                     "(Bearer owner or coordinator)\n"
                                     "Hand: POST /api/open/v1/hand/turn-reports "
                                     "(Bearer device token)\n")
            else:
                self._send_json(404, {"ok": False, "error": "not_found"})

        def _handle_awm_sim(self):
            """POST /api/open/v1/awm/simulated-round — owner-only AWM round.

            This is not an MCP tool. The body is {"action":"round",
            "command_identity":"p4-sim-..."} or {"action":"status",
            "effect_key":"ek_..."}. The round's goal and assignee are
            fixed inside dispatch_awm.
            """
            auth = self.headers.get("Authorization") or ""
            if not auth.startswith("Bearer "):
                _log.warning("awm unauthorized (no bearer)")
                self._send_json(401, {"ok": False, "error": "need_token"})
                return
            try:
                agent = store.authenticate(
                    auth[len("Bearer "):].strip(),
                    device_fingerprint=self.headers.get(
                        "X-Device-Fingerprint"))
            except PlatformError as exc:
                _log.warning("awm unauthorized (%s)", exc.message)
                self._send_json(401, {"ok": False, "error": "invalid_token"})
                return
            if "owner" not in agent["scopes"]:
                _log.warning("awm forbidden agent=%s", agent["id"])
                self._send_json(403, {"ok": False, "error": "owner_required"})
                return
            try:
                payload = _json_body(self)
            except PlatformError as exc:
                self._send_json(exc.http_status, {"ok": False, "error": exc.message})
                return
            if not isinstance(payload, dict):
                self._send_json(400, {"ok": False, "error": "请求体必须是对象"})
                return
            action = payload.get("action")
            try:
                if action == "round":
                    result = service.dispatch_awm(payload.get("command_identity"))
                    status = result.get("status") or {}
                    _log.info(
                        "awm round agent=%s effect=%s task=%s state=%s grade=%s",
                        agent["id"], result.get("effect_key"), result.get("task_id"),
                        status.get("state"), status.get("evidence_grade"))
                    self._send_json(200, {"ok": True, "result": result})
                    return
                if action == "status":
                    result = service.awm_effect_status(payload.get("effect_key"))
                    _log.info(
                        "awm status agent=%s effect=%s state=%s grade=%s task=%s",
                        agent["id"], result.get("effect_key"), result.get("state"),
                        result.get("evidence_grade"), result.get("task_id"))
                    self._send_json(200, {"ok": True, "result": result})
                    return
                self._send_json(400, {"ok": False, "error": "unknown_action"})
            except PlatformError as exc:
                _log.warning("awm failed agent=%s action=%s (%s)",
                             agent["id"], action, exc.message)
                self._send_json(exc.http_status, {"ok": False, "error": exc.message})
            except Exception as exc:
                _log.exception("awm crash agent=%s action=%s", agent["id"], action)
                self._send_json(500, {"ok": False, "error": str(exc)})

        def _handle_channel_webhook(self, webhook_id):
            """POST /api/open/v1/channel-webhooks/<id> — 外部系统入帖。
            HMAC-SHA256 验签；只存消息并走 WS 推送，不触发任何 Agent 执行。"""
            try:
                body = self._read_raw_body()
            except PlatformError as exc:
                self._send_json(exc.http_status, {"ok": False, "error": exc.code,
                                                  "message": exc.message})
                return
            hook = store.get_webhook(webhook_id)
            sig = (self.headers.get(WEBHOOK_SIG_HEADER) or "").strip()
            if sig.lower().startswith("sha256="):
                sig = sig[7:]
            ok = False
            if hook is not None and sig:
                try:
                    ok = hmac.compare_digest(
                        store.webhook_expected_signature(hook, body), sig.lower())
                except PlatformError:
                    ok = False
            if not ok:
                self._send_json(401, {"ok": False, "error": "invalid_signature",
                                      "message": "签名无效"})
                return
            try:
                try:
                    payload = json.loads(body.decode("utf-8"))
                except (ValueError, UnicodeDecodeError):
                    raise PlatformError("请求体不是合法的 JSON", 400, "bad_json")
                if not isinstance(payload, dict):
                    raise PlatformError("请求体必须是 JSON 对象", 400, "bad_json")
                # Idempotency metadata must be covered by the HMAC over the
                # raw body; an unsigned header may not change dedupe identity.
                effect_key = payload.get("effect_key")
                # raw body; an unsigned header may not change dedupe identity.
                effect_key = payload.get("effect_key")
                msg, dup = store.post_webhook_message(
                    hook, payload.get("text"), effect_key, payload.get("sender_name"))
            except PlatformError as exc:
                self._send_json(exc.http_status, {"ok": False, "error": exc.code,
                                                  "message": exc.message})
                return
            if not dup:
                try:
                    hub.publish(hook["channel_id"], msg)  # 现有推送路径，不起轮询
                except Exception:
                    _log.exception("webhook publish failed")
            self._send_json(200, {"ok": True, "duplicate": dup, "message": msg})

        def _read_raw_body(self):
            try:
                length = int(self.headers.get("Content-Length") or 0)
            except ValueError:
                length = 0
            if length <= 0:
                raise PlatformError("请求体不能为空", 400, "empty_body")
            if length > MAX_BODY_BYTES:
                raise PlatformError(f"请求体超过 {MAX_BODY_BYTES} 字节", 413, "too_large")
            return self.rfile.read(length)

        def _handle_hand_turn_report(self):
            """POST /api/open/v1/hand/turn-reports.

            Device-token auth, then the same apply path as
            submit_device_turn_report. Error status, code, and message
            stay on PlatformError so the route and the tool reject the same way.
            """
            auth = self.headers.get("Authorization") or ""
            token = auth[len("Bearer "):].strip() if auth.startswith("Bearer ") else ""
            if not token:
                self._send_json(401, {"ok": False, "error": "invalid_token",
                                      "message": "需要先提供令牌"})
                return
            try:
                agent = store.authenticate(token)
            except PlatformError as exc:
                self._send_json(401, {"ok": False, "error": exc.code,
                                      "message": exc.message})
                return
            wait = store.check_rate_limit(agent["id"], "device")
            if wait > 0:
                self._send_json(429, {
                    "ok": False, "error": "rate_limited",
                    "message": f"调用太频繁，请 {wait} 秒后再试"})
                return
            try:
                payload = _json_body(self)
                if not isinstance(payload, dict):
                    raise PlatformError("请求体必须是 JSON 对象", 400, "bad_json")
                report = project_hand_turn_report(payload)
                header_device = (self.headers.get("X-Device-Id") or "").strip()
                if header_device and _hand_report_device_id(report) != header_device:
                    raise PlatformError("X-Device-Id 与报告里的设备不一致", 403,
                                  "device_not_owned")
                idem = (self.headers.get("X-Idempotency-Key") or "").strip()
                report_id = report.get("report_id") if isinstance(report, dict) else None
                if idem and idem != report_id:
                    raise PlatformError("X-Idempotency-Key 与 report_id 不一致", 409,
                                  "report_id_conflict")
                result = store.submit_device_turn_report(agent["id"], report)
            except PlatformError as exc:
                self._send_json(exc.http_status, {"ok": False, "error": exc.code,
                                                  "message": exc.message})
                return
            self._send_json(200, result)

        def _handle_webseat_diagnostics(self, method, query=""):
            """POST/GET /api/open/v1/webseat/diagnostic-events.

            Bearer agent token. POST reports one desensitized stage
            event (allowlist fields only, idempotent event_id); GET is
            the read-only query (own seat, or any seat for
            owner/coordinator). Not an MCP tool, so worker tool
            profiles are unchanged."""
            auth = self.headers.get("Authorization") or ""
            if not auth.startswith("Bearer "):
                self._send_json(401, {"ok": False, "error": "invalid_token",
                                      "message": "需要先提供令牌"})
                return
            try:
                agent = store.authenticate(auth[len("Bearer "):].strip())
            except PlatformError as exc:
                self._send_json(401, {"ok": False, "error": exc.code,
                                      "message": exc.message})
                return
            wait = store.check_rate_limit(agent["id"], "diag")
            if wait > 0:
                self._send_json(429, {
                    "ok": False, "error": "rate_limited",
                    "message": f"调用太频繁，请 {wait} 秒后再试"})
                return
            try:
                if method == "POST":
                    payload = _json_body(self)
                    if isinstance(payload, dict) and "events" in payload:
                        result = store.report_webseat_diagnostic_batch(
                            agent["id"], agent.get("scopes") or [], payload)
                        self._send_json(200, {"ok": True, **result})
                        return
                    result = store.report_webseat_diagnostic(
                        agent["id"], agent.get("scopes") or [], payload)
                    self._send_json(200, {"ok": True, "event": result})
                    return
                q = {k: v[0] for k, v in parse_qs(query).items()}
                limit_raw = q.get("limit")
                try:
                    limit = int(limit_raw) if limit_raw else 50
                except ValueError:
                    raise PlatformError("limit 必须是 1..200 的整数", 400,
                                        "invalid_limit")
                result = store.list_webseat_diagnostics(
                    agent["id"], agent.get("scopes") or [],
                    logical_request_id=q.get("logical_request_id"),
                    seat_id=q.get("seat_id") or q.get("seat"),
                    channel_id=q.get("channel_id"),
                    source_message_id=q.get("source_message_id"),
                    stage=q.get("stage"), result=q.get("result"),
                    limit=limit)
                self._send_json(200, {"ok": True, **result})
            except PlatformError as exc:
                self._send_json(exc.http_status, {"ok": False,
                                                  "error": exc.code,
                                                  "message": exc.message})

        def _handle_pairing_redeem(self):
            """POST /api/open/v1/pairing/redeem — unauthenticated by
            design: the pairing code itself is the credential (one-time,
            short-lived, stored only as a hash). On success the caller
            receives the real Agent token exactly once."""
            try:
                payload = _json_body(self)
            except PlatformError:
                self._send_json(400, {"ok": False, "error": "bad_request",
                                      "message": "请求格式不对"})
                return
            code = payload.get("code") if isinstance(payload, dict) else None
            if not isinstance(code, str) or not code.strip():
                self._send_json(400, {"ok": False, "error": "bad_request",
                                      "message": "请求格式不对"})
                return
            try:
                result = store.redeem_pairing_code(code.strip())
            except PlatformError as exc:
                self._send_json(exc.http_status,
                                {"ok": False, "error": exc.code,
                                 "message": exc.message})
                return
            self._send_json(200, {"ok": True, "token": result["token"],
                                  "token_id": result["token_id"],
                                  "agent_id": result["agent_id"],
                                  "name": result["name"],
                                  "hint": result["hint"]})

        def do_POST(self):
            path = urlparse(self.path).path
            if webhook_only:
                webhook_id = path[len(WEBHOOK_PATH_PREFIX):] \
                    if path.startswith(WEBHOOK_PATH_PREFIX) else ""
                if webhook_id and "/" not in webhook_id:
                    self._handle_channel_webhook(webhook_id)
                else:
                    self._send_json(404, {"ok": False,
                                          "error": "not_found"})
                return
            if path == public_mcp.PUBLIC_PATH:
                public.handle_mcp(self)
                return
            if public.handle_owner_api(self, "POST", path):
                return
            if path.startswith(WEBHOOK_PATH_PREFIX) and "/" not in path[len(WEBHOOK_PATH_PREFIX):]:
                self._handle_channel_webhook(path[len(WEBHOOK_PATH_PREFIX):])
                return
            if oauth.post(self, path):
                return
            if path == "/api/open/v1/pairing/redeem":
                self._handle_pairing_redeem()
                return
            if path == "/api/open/v1/awm/simulated-round":
                self._handle_awm_sim()
                return
            if path == HAND_TURN_REPORT_PATH:
                self._handle_hand_turn_report()
                return
            if path in (WEBSEAT_DIAGNOSTIC_PATH,
                        WEBSEAT_DIAG_ALIAS_PATH):
                self._handle_webseat_diagnostics("POST")
                return
            if path not in ("/api/open/v1/mcp", "/api/open/v1/a2a"):
                self._send_json(404, {"ok": False, "error": "not_found"})
                return
            try:
                payload = _json_body(self)
            except PlatformError as exc:
                _log.warning("bad body: %s", exc.message)
                self._send_json(exc.http_status, {"jsonrpc": "2.0", "id": None,
                                                  "error": {"code": -32700,
                                                            "message": exc.message}})
                return
            method = payload.get("method") if isinstance(payload, dict) else None
            self._mcp_session_id = (self.headers.get("Mcp-Session-Id") or "").strip()
            if method == "initialize" and not self._mcp_session_id:
                self._mcp_session_id = uuid.uuid4().hex
            agent = None
            if method not in ("initialize", "ping", "notifications/initialized"):
                auth = self.headers.get("Authorization") or ""
                if not auth.startswith("Bearer "):
                    # Connector forms with no header field (e.g. Grok
                    # custom connectors carry only a name and a URL) may
                    # present the agent token as the `token` URL query
                    # parameter instead. Header auth stays primary and is
                    # never overridden by the query fallback.
                    query_token = parse_qs(
                        urlparse(self.path).query).get("token", [""])[0]
                    if query_token.strip():
                        auth = "Bearer " + query_token.strip()
                if not auth.startswith("Bearer "):
                    _log.warning("unauthorized %s (no bearer)", method)
                    self._send_json(401, {"jsonrpc": "2.0", "id": payload.get("id"),
                                          "error": {"code": -32001, "message": "需要先提供令牌"}},
                                    headers=(("WWW-Authenticate", oauth.challenge()),)
                                    if path == "/api/open/v1/mcp" else ())
                    return
                try:
                    agent = store.authenticate(
                        auth[len("Bearer "):].strip(),
                        audience=MCP_RESOURCE if path == "/api/open/v1/mcp" else None)
                except PlatformError as exc:
                    _log.warning("unauthorized %s (%s)", method, exc.message)
                    self._send_json(401, {"jsonrpc": "2.0", "id": payload.get("id"),
                                          "error": {"code": -32001, "message": exc.message}},
                                    headers=(("WWW-Authenticate", oauth.challenge("invalid_token")),)
                                    if path == "/api/open/v1/mcp" else ())
                    return
            try:
                response = service.handle(payload, agent)
            except Exception as exc:  # pragma: no cover - safety net
                _log.exception("handler crash on %s", method)
                response = {"jsonrpc": "2.0", "id": payload.get("id"),
                            "error": {"code": -32603, "message": f"内部错误：{exc}"}}
            if response is None:  # notification
                body = b""
                self.send_response(202)
                if self._mcp_session_id:
                    self.send_header("Mcp-Session-Id", self._mcp_session_id)
                self.send_header("Content-Length", "0")
                self.end_headers()
                self.wfile.write(body)
                return
            status = response.pop("_http_status", 200)
            if method == "tools/call" and agent is not None:
                err = response.get("result", {}).get("isError")
                _log.info("tools/call agent=%s ok=%s", agent["id"], not err)
            self._send_json(status, response)

    return Handler

# --- LAN discovery (task 74c00bc7 r2) ---------------------------------------
# The App finds platforms on the same Wi-Fi without the user typing an
# address: it broadcasts a probe on UDP 48765 and every platform on the
# LAN answers with its name and base URL. The probe and the answer carry
# no secret: connecting still needs a one-time pairing code redeemed at
# /api/open/v1/pairing/redeem. Pure stdlib (socket), no new dependency.
DISCOVERY_PORT = 48765
DISCOVERY_PROBE = b"WHEREVERCODE-DISCOVER/1"
DISCOVERY_TYPE = "wherevercode-platform"


def build_discovery_announcement(base_url, name=SERVER_NAME):
    """Announcement payload for one platform. `requires_pairing` is True:
    discovery only finds the address; the pairing code still authenticates."""
    return {"type": DISCOVERY_TYPE, "version": 1, "name": name,
            "base_url": base_url, "requires_pairing": True}


def is_discovery_probe(data):
    return isinstance(data, (bytes, bytearray)) and bytes(data) == DISCOVERY_PROBE


class DiscoveryResponder:
    """UDP responder for LAN discovery. Binds 0.0.0.0:<port> and answers
    every probe with this platform's announcement. Runs in a daemon
    thread started from main(); start()/stop() are safe to call twice."""

    def __init__(self, host="0.0.0.0", port=DISCOVERY_PORT, http_port=8765,
                 name=SERVER_NAME):
        self.host = host
        self.port = port
        self.http_port = http_port
        self.name = name
        self._sock = None
        self._thread = None
        self._stopped = threading.Event()

    def start(self):
        if self._thread is not None:
            return
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind((self.host, self.port))
        sock.settimeout(0.5)
        self._sock = sock
        self.port = sock.getsockname()[1]
        self._thread = threading.Thread(target=self._serve, daemon=True,
                                        name="lan-discovery")
        self._thread.start()

    def stop(self):
        self._stopped.set()
        sock, self._sock = self._sock, None
        if sock is not None:
            try:
                sock.close()
            except OSError:
                pass
        thread, self._thread = self._thread, None
        if thread is not None:
            thread.join(timeout=2)

    def _facing_ip(self, peer):
        """The LAN IP the requester should use to reach us: the address
        of the interface that would carry a packet back to the peer."""
        probe = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            probe.connect(peer)
            return probe.getsockname()[0]
        except OSError:
            return "127.0.0.1"
        finally:
            probe.close()

    def announcement_for(self, peer):
        ip = self._facing_ip(peer)
        return build_discovery_announcement(
            "http://%s:%d" % (ip, self.http_port), self.name)

    def _serve(self):
        while not self._stopped.is_set():
            try:
                data, peer = self._sock.recvfrom(1024)
            except socket.timeout:
                continue
            except OSError:
                return
            if not is_discovery_probe(data):
                continue
            try:
                payload = json.dumps(self.announcement_for(peer)).encode("utf-8")
                self._sock.sendto(payload, peer)
            except OSError:
                continue


def make_webhook_server(service, store, hub, host, port):
    """Bind (but do not serve) the webhook-only listener.

    Binding happens here so an occupied port raises OSError at startup
    instead of silently serving without the listener. Plain HTTP: the
    route is HMAC-signed exactly as on the main port.
    """
    server = ThreadingHTTPServer(
        (host, port), make_handler(service, store, hub, webhook_only=True))
    server.daemon_threads = True
    return server


def start_webhook_listener(service, store, hub, host, port):
    """Bind and serve the webhook-only listener in a daemon thread.

    Records the actual bound port on the service (health/register/status
    expose it) and returns the server. OSError propagates to the caller.
    """
    server = make_webhook_server(service, store, hub, host, port)
    service.webhook_listener_port = server.server_address[1]
    thread = threading.Thread(target=server.serve_forever, daemon=True,
                              name="webhook-listener")
    thread.start()
    return server


def main():
    import argparse

    parser = argparse.ArgumentParser(description="WhereverCode platform endpoint (MCP + channels)")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=443)
    parser.add_argument("--db", default=None,
                        help="SQLite path (env V5_DB_PATH, else data/v5.db)")
    parser.add_argument("--cert", default=None,
                        help="TLS certificate (env V5_TLS_CERT); required unless --no-tls")
    parser.add_argument("--key", default=None,
                        help="TLS private key (env V5_TLS_KEY); required unless --no-tls")
    parser.add_argument("--no-tls", action="store_true",
                        help="plain HTTP (local testing only, never on the VPS)")
    parser.add_argument("--webhook-host", default=None,
                        help="bind host for the optional separate webhook "
                             "listener (env V5_WEBHOOK_HOST, else --host)")
    parser.add_argument("--webhook-port", type=int, default=None,
                        help="optional separate plain-HTTP listener serving "
                             "only POST /api/open/v1/channel-webhooks/<id> "
                             "(env V5_WEBHOOK_PORT); unset = disabled")
    parser.add_argument("--lease-seconds", type=int, default=None,
                        help="override lease for tests (env V5_LEASE_SECONDS also works)")
    args = parser.parse_args()
    # Self-host configuration surface: CLI flags win, then the environment
    # (config/env via the service manager), then built-in local defaults.
    args.host = args.host if args.host != "0.0.0.0" else os.environ.get("V5_BIND_HOST", "0.0.0.0")
    if args.port == 443 and os.environ.get("V5_PORT"):
        args.port = int(os.environ["V5_PORT"])
    try:
        args.webhook_host, args.webhook_port = resolve_webhook_listener(
            args.webhook_host, args.webhook_port, os.environ, args.host)
    except ValueError as exc:
        parser.error(str(exc))
    args.db = args.db or os.environ.get("V5_DB_PATH") or "data/v5.db"
    args.cert = args.cert or os.environ.get("V5_TLS_CERT")
    args.key = args.key or os.environ.get("V5_TLS_KEY")
    if not args.no_tls and not (args.cert and args.key):
        parser.error("--cert and --key are required unless --no-tls is given")
    logging.basicConfig(level=logging.INFO,
                        format="%(asctime)s %(levelname)s %(message)s")
    lease = args.lease_seconds or int(os.environ.get("V5_LEASE_SECONDS") or LEASE_SECONDS)
    store = Store(args.db, lease_seconds=lease)
    hub = ChannelHub()
    data_dir = os.path.dirname(os.path.abspath(args.db))
    awm_dir = os.path.join(data_dir, "awm")
    ticket_path = os.path.join(data_dir, "dispatch_tickets.json")

    def _awm_push(agent_id, envelope):
        # Push is signalling only: metadata, no model call, no message text.
        _log.info(
            "awm push agent=%s kind=%s effect=%s task=%s",
            agent_id, envelope.get("kind"), envelope.get("effect_key"),
            envelope.get("task_id"))
        task_id = envelope.get("task_id")
        if isinstance(task_id, str) and task_id:
            hub.publish("task:" + task_id, {
                "type": "awm",
                "kind": envelope.get("kind"),
                "effect_key": envelope.get("effect_key"),
                "task_id": task_id,
                "agent_id": agent_id,
            })

    adapter = PersistentPlatformAdapter(
        awm_dir, store, ticket_path, push_sender=_awm_push)
    from wake_assembly import build_wake_outbox, start_resident_pump

    outbox = build_wake_outbox(store)
    service = MCPService(store, hub, adapter=adapter, wake_outbox=outbox)
    driver = None
    try:
        driver = start_resident_pump(outbox)
    except Exception:
        _log.exception("wake pump driver failed to start; serving without it")
    watchdog_runner = None
    try:
        from task_watchdog_host import start_task_watchdog
        watchdog_runner = start_task_watchdog(store, args.db)
    except Exception:
        _log.exception("task watchdog failed to start; serving without it")
    # r4 (ChatGPT review): drain leftover claim-resolution intents once
    # at startup, so intents orphaned by a previous crash are delivered
    # without waiting for the next claim or pump round.
    if outbox is not None:
        try:
            outbox.deliver_claim_resolutions()
        except Exception:
            _log.exception("startup claim-resolution drain failed")
    server = ThreadingHTTPServer((args.host, args.port), make_handler(service, store, hub))
    server.daemon_threads = True
    discovery = None
    if os.environ.get("V5_DISCOVERY_OFF") != "1":
        try:
            discovery = DiscoveryResponder(http_port=args.port)
            discovery.start()
            _log.info("lan discovery responder on UDP %d", discovery.port)
        except Exception:
            _log.exception("lan discovery responder failed to start; serving without it")
    webhook_server = None
    try:
        if args.webhook_port is not None:
            try:
                webhook_server = start_webhook_listener(
                    service, store, hub, args.webhook_host, args.webhook_port)
            except OSError as exc:
                # Occupied/invalid webhook port fails startup: never
                # silently serve without the requested listener.
                raise SystemExit(
                    f"webhook listener failed to bind "
                    f"{args.webhook_host}:{args.webhook_port}: {exc}"
                ) from None
            _log.info("webhook listener on http://%s:%d "
                      "(POST %s<id> only)",
                      args.webhook_host, args.webhook_port,
                      WEBHOOK_PATH_PREFIX)
        if not args.no_tls:
            import ssl

            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            context.load_cert_chain(certfile=args.cert, keyfile=args.key)
            server.socket = context.wrap_socket(server.socket, server_side=True)
            scheme = "https"
        else:
            scheme = "http"
        _log.info("%s %s listening on %s://%s:%d (db=%s, lease=%ds)",
                  SERVER_NAME, VERSION, scheme, args.host, args.port, args.db, lease)
        _log.info("awm adapter ready dir=%s tickets=%s", awm_dir, ticket_path)
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        if webhook_server is not None:
            webhook_server.shutdown()
            webhook_server.server_close()
        if driver is not None:
            try:
                driver.stop()
            except Exception:
                _log.exception("wake pump driver stop failed")
        if watchdog_runner is not None:
            try:
                watchdog_runner.stop()
            except Exception:
                _log.exception("task watchdog stop failed")
        if discovery is not None:
            discovery.stop()
        adapter.close()
        store.close()


if __name__ == "__main__":
    main()
