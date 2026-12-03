#!/usr/bin/env python3
"""V5 platform endpoint (MCP + channel service) — independent of the old platform.

Runs on a host the operator chooses as the V5 App's own platform endpoint.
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
  channel creation stays blocked; the V5 channel is seeded server-side).
  No submit_note, no list_projects/list_agents, no project_* tools
  (V5 has no project/device registry; tasks are pure queue tasks).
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
- Channels: one seeded V5 channel ("V5"). Posting auto-joins the poster;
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
  printed once at issuance (v5adm.py) and never stored or logged.
  Scopes: agent (task + channel tools) / owner (everything).
  Roles: dev / review / pack (attach_delivery_diff needs pack).
  Rate limit: 60 tool calls/min per agent (same as old), 429 + wait message.
- Persistence: SQLite (WAL), one file, survives restarts. No other store.
- TLS: HTTPS on 443, self-signed cert supplied by the operator for their
  own host/IP. No domain, no DNS change, no CA. The App pins the cert fingerprint (see DELIVERY.md
  and the App's endpoint branch). Plain HTTP is only for
  local testing (--no-tls, never in production).
- Logging: metadata only (tool, agent name, task/channel id, outcome).
  Never token values, never message text, never task goals.

Usage (production):
    python3 v5_platform.py --host 0.0.0.0 --port 443 \
        --db data/v5.db \
        --cert certs/cert.pem \
        --key certs/key.pem
Local test:
    python3 v5_platform.py --host 127.0.0.1 --port 18081 --no-tls \
        --db /tmp/v5-test.db
Admin (tokens, channels, tasks): see v5adm.py.
"""

import base64
import hashlib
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
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, urlparse

from awm.webhook_wake_outbox import WebhookWakeOutbox
from p4_dispatch import PersistentPlatformAdapter, TicketLookupError, effect_status
import device_turn_report
import supervision_stream
from v5_oauth import MCP_RESOURCE, OAUTH_ISSUER, V5OAuth
from v5_seats import SeatError, SeatRegistry

VERSION = "1.3.0"
SERVER_NAME = "V5-Platform"

# --- limits (same as the old platform where it matters) -------------------
LEASE_SECONDS = 7200            # 2-hour claim lease
CLAIM_LEASE_SECONDS = 180       # web-seat claim lease; exceeds typical cloud turns
# Same-seat nonce rotation (task 1f10be4c, revised design). A reclaim
# that does not present the persisted nonce never renews the lease.
# Rotation is allowed only after this much silence since the last
# nonce-authenticated report, submit, or release, and at most once
# per task per interval. Heartbeats do not reset the silence clock.
NONCE_SILENT_SECONDS = 15 * 60
NONCE_ROTATION_INTERVAL = 30 * 60
CLAIM_MAX_TOTAL_SECONDS = 600   # bounded renewal window per holder (10 minutes)
PRESENCE_ONLINE_SECONDS = 45    # seat-instance heartbeat lease: fresh = online/background
PRESENCE_HEARTBEAT_SECONDS = 15 # advised client heartbeat cadence
# Supervision card stall facts. Strict inequalities: 900s is not stalled,
# 600s of lease left is not expiring. Independent of presence online judgment.
SUPERVISION_STALL_SECONDS = 900
SUPERVISION_LEASE_EXPIRING_SECONDS = 600
CLAIM_MAX_ATTEMPTS = 3          # web-seat shared attempt cap per message
CLAIM_PRIORITY_SECONDS = 3      # origin-device priority window
CLAIM_DEADLINE_SECONDS = 600    # aggregate failure notice deadline
CLAIM_UNKNOWN_SECONDS = 180     # submitted-unknown closing window
RATE_PER_MINUTE = 60            # tool calls per agent per fixed minute
MAX_BODY_BYTES = 65_536         # max JSON-RPC request body
MAX_RESULT_CHARS = 6_000           # tool result text cap, Unicode code points (F13)
MAX_GOAL_CHARS = 20_000         # start_task goal (cloud-agent tasks)
MAX_SUMMARY_CHARS = 8_000
MAX_PROGRESS_CHARS = 2_000
MAX_PAGE_CHARS = 65_536         # one delivery-diff page
MAX_DELIVERY_BYTES = 2 * 1024 * 1024   # whole delivery, all pages
MAX_DELIVERY_PAGES = 200
MAX_ROUNDS = 3                  # rework rounds before owner decision
TOKEN_PREFIX = "v5_"
_TOKEN_RE = re.compile(r"^v5_[A-Za-z0-9_-]{43}$")
V5_CHANNEL_NAME = "V5"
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
CLAIMED = "claimed"
DISPATCHED = "dispatched"
SUBMITTED = "submitted"
REVIEWING = "reviewing"
DONE = "done"
CANCELLED = "cancelled"
NEEDS_DECISION = "needs_decision"
APPROVED = "approved"
STATE_LABELS = {
    QUEUED: "等待接手", DISPATCHED: "已下发 App", CLAIMED: "进行中",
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

_log = logging.getLogger("v5-platform")


def _now():
    return time.time()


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


class V5Error(Exception):
    """A tool-level or protocol error with a Chinese message for the caller."""

    def __init__(self, message, http_status=409, code=None):
        super().__init__(message)
        self.message = message
        self.http_status = http_status
        self.code = code or "v5_error"


def _text(value, field, max_len, required=True):
    if value is None:
        if required:
            raise V5Error(f"{field} 不能为空")
        return None
    if not isinstance(value, str) or (required and not value.strip()):
        raise V5Error(f"{field} 不能为空")
    if len(value) > max_len:
        raise V5Error(f"{field} 不能超过 {max_len} 个字符")
    return value.strip() if required else value


def _opt_ref(value, field, pattern):
    if value is None:
        return None
    if not isinstance(value, str) or not pattern.match(value):
        raise V5Error(f"{field} 格式无效")
    return value


def _opt_url(value):
    if value is None:
        return None
    if not isinstance(value, str) or not _URL_RE.match(value):
        raise V5Error("pr_url 格式无效")
    return value

# --- store (SQLite, one file, WAL) ----------------------------------------

_SCHEMA = """
CREATE TABLE IF NOT EXISTS meta (
  key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS agents (
  id TEXT PRIMARY KEY, name TEXT NOT NULL,
  token_hash TEXT NOT NULL UNIQUE, scopes TEXT NOT NULL,
  roles TEXT NOT NULL DEFAULT '', enabled INTEGER NOT NULL DEFAULT 1,
  created_at REAL NOT NULL, last_seen REAL);
CREATE TABLE IF NOT EXISTS agent_tokens (
  token_id TEXT PRIMARY KEY, agent_id TEXT NOT NULL, name TEXT NOT NULL,
  token_hash TEXT NOT NULL UNIQUE, token_hint TEXT NOT NULL,
  created_at REAL NOT NULL, last_used_at REAL, revoked_at REAL,
  rotated_from TEXT);
CREATE INDEX IF NOT EXISTS idx_agent_tokens_agent
  ON agent_tokens(agent_id, created_at);
CREATE TABLE IF NOT EXISTS tasks (
  task_id TEXT PRIMARY KEY, project_id TEXT NOT NULL,
  kind TEXT NOT NULL, parent_id TEXT,
  assignee_id TEXT NOT NULL, assignee_name TEXT NOT NULL,
  reviewer_id TEXT, reviewer_name TEXT,
  title TEXT NOT NULL, goal TEXT NOT NULL, state TEXT NOT NULL,
  round INTEGER NOT NULL DEFAULT 1, max_rounds INTEGER NOT NULL DEFAULT 3,
  lease_until REAL,
  summary TEXT, branch TEXT, commit_sha TEXT, pr_url TEXT,
  verdict TEXT, feedback TEXT, decision_reason TEXT,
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
  forward_of TEXT);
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
  created_at REAL NOT NULL);
CREATE TABLE IF NOT EXISTS oauth_tokens (
  token_hash TEXT PRIMARY KEY, token_type TEXT NOT NULL,
  agent_id TEXT NOT NULL, client_id TEXT NOT NULL, resource TEXT NOT NULL,
  created_at REAL NOT NULL, expires_at REAL NOT NULL,
  source_token_id TEXT);
CREATE TABLE IF NOT EXISTS channel_webhooks (
  webhook_id TEXT PRIMARY KEY, channel_id TEXT NOT NULL,
  name TEXT NOT NULL, secret_hash TEXT NOT NULL,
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
CREATE TABLE IF NOT EXISTS seat_session_presence (
  agent_id TEXT PRIMARY KEY,
  last_action_at REAL NOT NULL,
  tool_name TEXT NOT NULL DEFAULT '');
CREATE INDEX IF NOT EXISTS idx_tasks_state ON tasks(state, created_at);
CREATE INDEX IF NOT EXISTS idx_tasks_assignee ON tasks(assignee_id, state);
CREATE INDEX IF NOT EXISTS idx_messages_channel ON messages(channel_id, created_at, id);
CREATE INDEX IF NOT EXISTS idx_events_task ON task_events(task_id, seq);
"""


def _hash_token(token):
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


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
        raise V5Error(
            "任务有待消费的返工标记：须先由被指派席开启返工轮或经裁定"
            "处理，不能直接关闭收口",
            409, "rework_pending_unresolved")
    if expected_version is None:
        raise V5Error("close 必须带 expected_version（版本围栏不可省略）")
    if not isinstance(expected_version, int) \
            or isinstance(expected_version, bool):
        raise V5Error("expected_version 必须是整数")
    if expected_version != row["version"]:
        raise V5Error(
            f"版本已变（当前 v{row['version']}，你给的是 "
            f"v{expected_version}）：请重新读取任务后再试",
            409, "stale_version")
    if not row["commit_sha"]:
        raise V5Error(
            "任务没有在案 commit_sha：仅凭分支或 PR 不能把关闭绑定到"
            "已审查的提交，拒绝 close（须先补交带 commit SHA 的交付）",
            409, "close_unbound_submission")
    if not expected_commit_sha:
        raise V5Error(
            "close 必须带 expected_commit_sha（绑定已审查的提交）")
    if expected_commit_sha != row["commit_sha"]:
        raise V5Error(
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
        self._lock = threading.RLock()
        self._txn_depth = 0
        self._pending_nonce_audit = None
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
            self._conn.executescript(device_turn_report.SCHEMA)
            self._conn.commit()
            # The coordinated-dispatch outbox is defined by the seats
            # layer (v5_seats.py); the Store ensures it too, so a
            # coordinated create can never silently lose its outbox
            # row on a Store that has not built a SeatRegistry yet.
            # Identical IF NOT EXISTS definition as in v5_seats.
            self._conn.executescript(
                "CREATE TABLE IF NOT EXISTS app_seat_dispatches ("
                " task_id TEXT PRIMARY KEY, agent_id TEXT NOT NULL,"
                " cloud_channel_id TEXT NOT NULL, local_channel_id TEXT,"
                " status TEXT NOT NULL DEFAULT 'pending',"
                " created_at REAL NOT NULL, sent_at REAL, acked_at REAL,"
                " attempts INTEGER NOT NULL DEFAULT 0);"
                "CREATE INDEX IF NOT EXISTS idx_app_seat_dispatches_agent"
                " ON app_seat_dispatches(agent_id, status, created_at);")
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
                    ("forward_of", "TEXT")):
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
                    token_id = "v5tok_legacy_" + secrets.token_urlsafe(12)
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
                # The seeded V5 lobby is the platform's public room:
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

    def v5_channel_id(self):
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
            raise V5Error("agent id 格式无效")
        scopes = sorted({s for s in scopes if s in ("agent", "owner", "coordinator")})
        if not scopes:
            raise V5Error("scope 至少要有一个（agent、owner 或 coordinator）")
        roles = sorted({r for r in roles if r in ROLES})
        with self._lock:
            created_at = _now()
            try:
                self._conn.execute(
                    "INSERT INTO agents (id, name, token_hash, scopes, roles, created_at)"
                    " VALUES (?,?,?,?,?,?)",
                    (agent_id, name, _hash_token(token), ",".join(scopes),
                     ",".join(roles), created_at))
                token_id = "v5tok_legacy_" + secrets.token_urlsafe(12)
                self._conn.execute(
                    "INSERT INTO agent_tokens"
                    " (token_id, agent_id, name, token_hash, token_hint, created_at)"
                    " VALUES (?,?,?,?,?,?)",
                    (token_id, agent_id, "Agent initial token", _hash_token(token),
                     self._token_hint(token), created_at))
                self._conn.commit()
            except sqlite3.IntegrityError:
                self._conn.rollback()
                raise V5Error(f"agent {agent_id} 已存在（或令牌已被用过）")
        return self.get_agent(agent_id)

    def get_agent(self, agent_id):
        row = self._conn.execute(
            "SELECT id, name, scopes, roles, enabled, created_at, last_seen"
            " FROM agents WHERE id=?", (agent_id,)).fetchone()
        return dict(row) if row else None

    def list_agents(self):
        rows = self._conn.execute(
            "SELECT id, name, scopes, roles, enabled, created_at, last_seen"
            " FROM agents ORDER BY created_at").fetchall()
        return [dict(r) for r in rows]

    def set_agent_enabled(self, agent_id, enabled):
        with self._lock:
            cur = self._conn.execute(
                "UPDATE agents SET enabled=? WHERE id=?", (1 if enabled else 0, agent_id))
            self._conn.commit()
            if cur.rowcount == 0:
                raise V5Error(f"agent {agent_id} 不存在", 404)
        return self.get_agent(agent_id)

    def revoke_agent(self, agent_id):
        """Delete the agent row: its token stops working immediately."""
        with self._lock:
            self._conn.execute("DELETE FROM oauth_tokens WHERE agent_id=?", (agent_id,))
            self._conn.execute("DELETE FROM agent_tokens WHERE agent_id=?", (agent_id,))
            cur = self._conn.execute("DELETE FROM agents WHERE id=?", (agent_id,))
            self._conn.commit()
            if cur.rowcount == 0:
                raise V5Error(f"agent {agent_id} 不存在", 404)

    @staticmethod
    def _token_hint(token):
        return token[:7] + "…" + token[-4:]

    def create_agent_token(self, agent_id, name, token, rotated_from=None):
        """Add an independently revocable token to an existing Agent."""
        if not isinstance(name, str) or not name.strip() or len(name.strip()) > 100:
            raise V5Error("令牌名称无效")
        if not isinstance(token, str) or not _TOKEN_RE.fullmatch(token):
            raise V5Error("V5 令牌格式无效")
        token_id = "v5tok_" + secrets.token_urlsafe(18)
        with self._lock:
            agent = self._conn.execute(
                "SELECT enabled FROM agents WHERE id=?", (agent_id,)).fetchone()
            if not agent or not agent["enabled"]:
                raise V5Error("Agent 不存在或已停用", 404)
            if rotated_from:
                prior = self._conn.execute(
                    "SELECT token_id, agent_id, token_hash, revoked_at FROM agent_tokens"
                    " WHERE token_id=?", (rotated_from,)).fetchone()
                if not prior or prior["agent_id"] != agent_id or prior["revoked_at"] is not None:
                    raise V5Error("要轮换的令牌不存在或已撤销", 404)
            now = _now()
            self._conn.execute(
                "INSERT INTO agent_tokens"
                " (token_id, agent_id, name, token_hash, token_hint, created_at, rotated_from)"
                " VALUES (?,?,?,?,?,?,?)",
                (token_id, agent_id, name.strip(), _hash_token(token),
                 self._token_hint(token), now, rotated_from))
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
        return self.get_agent_token(token_id)

    def list_agent_tokens(self, agent_id=None):
        query = ("SELECT t.token_id, t.agent_id, t.name, t.token_hint, t.created_at,"
                 " t.last_used_at, t.revoked_at, t.rotated_from, a.scopes, a.roles, a.enabled"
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
                    "revoked-v5-token:" + secrets.token_urlsafe(32))
                self._conn.execute(
                    "UPDATE agents SET token_hash=? WHERE id=?",
                    (replacement_hash, item["agent_id"]))
            self._conn.commit()
            return True

    def get_agent_token(self, token_id):
        with self._lock:
            row = self._conn.execute(
                "SELECT t.token_id, t.agent_id, t.name, t.token_hint, t.created_at,"
                " t.last_used_at, t.revoked_at, t.rotated_from, a.scopes, a.roles, a.enabled"
                " FROM agent_tokens t LEFT JOIN agents a ON a.id=t.agent_id"
                " WHERE t.token_id=?",
                (token_id,)).fetchone()
        return dict(row) if row else None

    def register_oauth_client(self, client_name, redirect_uris,
                              grant_types=("authorization_code", "refresh_token")):
        """Persist a public DCR client; redirect URIs were allowlisted upstream."""
        client_id = "v5client_" + secrets.token_urlsafe(24)
        with self._lock:
            self._conn.execute(
                "INSERT INTO oauth_clients"
                " (client_id, client_name, redirect_uris, grant_types, created_at)"
                " VALUES (?,?,?,?,?)",
                (client_id, client_name, json.dumps(redirect_uris),
                 json.dumps(list(grant_types)), _now()))
            self._conn.commit()
        return client_id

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
        """Issue a one-hour access token and 30-day refresh token for one V5 agent."""
        with self._lock:
            row = self._conn.execute(
                "SELECT enabled FROM agents WHERE id=?", (agent_id,)).fetchone()
            if not row or not row["enabled"]:
                raise V5Error("agent 已失效", 401, "invalid_token")
            if source_token_id:
                source = self._conn.execute(
                    "SELECT agent_id, revoked_at FROM agent_tokens WHERE token_id=?",
                    (source_token_id,)).fetchone()
                if (not source or source["agent_id"] != agent_id
                        or source["revoked_at"] is not None):
                    raise V5Error("源 Agent 令牌已失效", 401, "invalid_token")
            now = _now()
            self._conn.execute("DELETE FROM oauth_tokens WHERE expires_at<=?", (now,))
            access = "v5oauth_" + secrets.token_urlsafe(32)
            refresh = "v5refresh_" + secrets.token_urlsafe(32) if allow_refresh else None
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
            raise V5Error("refresh token 无效", 401, "invalid_token")
        with self._lock:
            row = self._conn.execute(
                "SELECT token_type, agent_id, client_id, resource, expires_at, source_token_id"
                " FROM oauth_tokens WHERE token_hash=?", (_hash_token(refresh_token),)).fetchone()
            now = _now()
            if (not row or row["token_type"] != "refresh" or row["expires_at"] <= now
                    or row["client_id"] != client_id or row["resource"] != resource):
                raise V5Error("refresh token 无效", 401, "invalid_token")
            agent = self._conn.execute(
                "SELECT enabled FROM agents WHERE id=?", (row["agent_id"],)).fetchone()
            if not agent or not agent["enabled"]:
                raise V5Error("agent 已失效", 401, "invalid_token")
            if row["source_token_id"]:
                parent = self._conn.execute(
                    "SELECT revoked_at FROM agent_tokens WHERE token_id=? AND agent_id=?",
                    (row["source_token_id"], row["agent_id"])).fetchone()
                if not parent or parent["revoked_at"] is not None:
                    raise V5Error("源 Agent 令牌已失效", 401, "invalid_token")
            self._conn.execute("DELETE FROM oauth_tokens WHERE expires_at<=?", (now,))
            self._conn.execute("DELETE FROM oauth_tokens WHERE token_hash=?",
                               (_hash_token(refresh_token),))
            access = "v5oauth_" + secrets.token_urlsafe(32)
            refresh = "v5refresh_" + secrets.token_urlsafe(32)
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

    def authenticate(self, token, audience=None):
        """Verify a legacy V5 token or an OAuth access token for its audience."""
        return self.authenticate_credential(token, audience)[0]

    def authenticate_credential(self, token, audience=None):
        """Return (Agent, managed source token id or None) for OAuth bootstrap."""
        if not isinstance(token, str) or not token:
            raise V5Error("令牌无效或已失效", 401, "invalid_token")
        digest = _hash_token(token)
        with self._lock:
            oauth = self._conn.execute(
                "SELECT token_type, agent_id, resource, expires_at, source_token_id FROM oauth_tokens"
                " WHERE token_hash=?", (digest,)).fetchone()
            if oauth:
                if (oauth["token_type"] != "access" or oauth["expires_at"] <= _now()
                        or not audience or oauth["resource"] != audience):
                    raise V5Error("令牌无效或已失效", 401, "invalid_token")
                row = self._conn.execute(
                    "SELECT id, name, scopes, roles, enabled FROM agents WHERE id=?",
                    (oauth["agent_id"],)).fetchone()
                if not row or not row["enabled"]:
                    raise V5Error("令牌无效或已失效", 401, "invalid_token")
                if oauth["source_token_id"]:
                    source = self._conn.execute(
                        "SELECT revoked_at FROM agent_tokens WHERE token_id=? AND agent_id=?",
                        (oauth["source_token_id"], oauth["agent_id"])).fetchone()
                    if not source or source["revoked_at"] is not None:
                        raise V5Error("令牌无效或已失效", 401, "invalid_token")
                agent = dict(row)
                agent["scopes"] = agent["scopes"].split(",") if agent["scopes"] else []
                agent["roles"] = agent["roles"].split(",") if agent["roles"] else []
                self._conn.execute("UPDATE agents SET last_seen=? WHERE id=?",
                                   (_now(), agent["id"]))
                self._conn.commit()
                return agent, oauth["source_token_id"]
            managed = self._conn.execute(
                "SELECT token_id, agent_id, revoked_at FROM agent_tokens WHERE token_hash=?",
                (digest,)).fetchone()
            if managed:
                if managed["revoked_at"] is not None:
                    raise V5Error("令牌无效或已失效", 401, "invalid_token")
                row = self._conn.execute(
                    "SELECT id, name, scopes, roles, enabled FROM agents WHERE id=?",
                    (managed["agent_id"],)).fetchone()
                if not row or not row["enabled"]:
                    raise V5Error("令牌无效或已失效", 401, "invalid_token")
                agent = dict(row)
                agent["scopes"] = agent["scopes"].split(",") if agent["scopes"] else []
                agent["roles"] = agent["roles"].split(",") if agent["roles"] else []
                now = _now()
                self._conn.execute("UPDATE agent_tokens SET last_used_at=? WHERE token_id=?",
                                   (now, managed["token_id"]))
                self._conn.execute("UPDATE agents SET last_seen=? WHERE id=?", (now, agent["id"]))
                self._conn.commit()
                return agent, managed["token_id"]
        row = self._conn.execute(
            "SELECT id, name, token_hash, scopes, roles, enabled FROM agents").fetchall()
        for r in row:
            if hmac.compare_digest(r["token_hash"], digest):
                if not r["enabled"]:
                    raise V5Error("令牌无效或已失效", 401, "invalid_token")
                agent = dict(r)
                agent["scopes"] = agent["scopes"].split(",") if agent["scopes"] else []
                agent["roles"] = agent["roles"].split(",") if agent["roles"] else []
                with self._lock:
                    self._conn.execute(
                        "UPDATE agents SET last_seen=? WHERE id=?", (_now(), agent["id"]))
                    self._conn.commit()
                return agent, None
        raise V5Error("令牌无效或已失效", 401, "invalid_token")

    def check_rate_limit(self, agent_id):
        """60 tool calls/min per agent. Returns seconds to wait, else 0."""
        minute = int(_now() // 60)
        with self._lock:
            bucket = self._rate.get(agent_id)
            if not bucket or bucket[0] != minute:
                bucket = self._rate[agent_id] = [minute, 0]
            bucket[1] += 1
            if bucket[1] > RATE_PER_MINUTE:
                return 60 - int(_now()) % 60
        return 0

    # -- tasks ---------------------------------------------------------------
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
                raise V5Error("actor_id 格式无效", 400, "invalid_actor_id")
            actor_id = actor_id.strip()
        self._conn.execute(
            "INSERT INTO task_events (task_id, at, who, kind, text,"
            " actor_id, generation)"
            " VALUES (?,?,?,?,?,?,?)",
            (task_id, _now(), who, kind, text, actor_id, generation))

    def _update(self, task_id, expected_version=None, **fields):
        fields["updated_at"] = _now()
        if expected_version is None:
            fields["version"] = self._conn.execute(
                "SELECT version FROM tasks WHERE task_id=?", (task_id,)).fetchone()["version"] + 1
            assignments = ", ".join(f"{k}=?" for k in fields)
            self._conn.execute(
                f"UPDATE tasks SET {assignments} WHERE task_id=?",
                (*fields.values(), task_id))
            return
        if isinstance(expected_version, bool) or not isinstance(expected_version, int):
            raise V5Error("expected_version 必须是整数")
        fields["version"] = expected_version + 1
        assignments = ", ".join(f"{k}=?" for k in fields)
        cur = self._conn.execute(
            f"UPDATE tasks SET {assignments} WHERE task_id=? AND version=?",
            (*fields.values(), task_id, expected_version))
        if cur.rowcount != 1:
            raise V5Error(
                "版本已变：这次写入没有落上，任务保持原样。请重新读取后再试。",
                409, "stale_version")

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
                raise V5Error("attempt_id 格式无效")
            row = self._conn.execute(
                "SELECT result FROM idempotency WHERE task_id=? AND action=? AND attempt_id=?",
                (task["task_id"], action, attempt_id)).fetchone()
            if row is not None:
                return json.loads(row["result"])
        if expected_version is not None:
            if not isinstance(expected_version, int) or isinstance(expected_version, bool):
                raise V5Error("expected_version 必须是整数")
            if expected_version != task["version"]:
                raise V5Error(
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
            raise V5Error(
                "必须带上 execution_generation。代次只认本人本次领取或返工"
                "响应里的值，调用方必须自行持久化。旧客户端省略此字段不会"
                "降级为不校验。丢失或冲突时停手对账，禁止刷新代次后重放旧产物。",
                409, "execution_generation_required")
        if isinstance(execution_generation, bool) \
                or not isinstance(execution_generation, int):
            raise V5Error("execution_generation 必须是整数",
                          400, "invalid_execution_generation")
        if execution_generation != current:
            raise V5Error(
                "执行代次已变：给出的代次不属于本次执行，已拒绝，没有改任务。"
                "停手对账，禁止刷新代次后重放旧产物。",
                409, "stale_execution_generation")
        stored = task.get("generation_nonce")
        if not isinstance(execution_nonce, str) or not execution_nonce:
            raise V5Error(
                "必须带上 execution_nonce。凭证只随本次领取或返工响应返回"
                "一次，调用方必须自行持久化。丢失或冲突时停手对账，禁止刷新"
                "代次后重放旧产物。",
                409, "execution_nonce_required")
        if not isinstance(stored, str) or len(stored) != len(execution_nonce) \
                or not hmac.compare_digest(stored, execution_nonce):
            if int(task.get("nonce_epoch") or 0) >= 1:
                raise V5Error(
                    "凭证已轮换（nonce_rotated）：这次用的是轮换前的旧凭证，"
                    "已拒绝，没有改任务，也不会返回新凭证。停手对账。",
                    409, "nonce_rotated")
            raise V5Error(
                "执行代次凭证冲突：与本次领取或返工响应不一致，已拒绝，"
                "没有改任务。停手对账，禁止刷新代次后重放旧产物。",
                409, "execution_nonce_conflict")

    def _stored_attempt(self, task_id, action, attempt_id):
        if not attempt_id:
            return None
        if not isinstance(attempt_id, str) or len(attempt_id) > 120:
            raise V5Error("attempt_id 格式无效")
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
        except V5Error as exc:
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

    def _rotate_or_refuse(self, row, agent_id, agent_name):
        """Rotate this claimed epoch, or refuse without touching the lease.

        Caller holds the write transaction and has re-read `row`.
        Generation, attempt_id and bound_generation stay put.
        """
        now = _now()
        block = self._rotation_block(row, now)
        if block == "rotation_silent_period":
            raise V5Error(
                "静默期未满（rotation_silent_period）：最近一次带凭证的"
                "汇报、提交或释放距今不足 15 分钟。同席重领不轮换凭证，"
                "也不续租。持有原凭证请用 report_progress 或 heartbeat 续租。",
                409, "rotation_silent_period")
        if block == "rotation_rate_limited":
            raise V5Error(
                "轮换限频（rotation_rate_limited）：本任务 30 分钟内已经"
                "轮换过一次。此次不轮换、不续租。",
                409, "rotation_rate_limited")
        if block:
            raise V5Error("同席轮换被拒绝", 409, block)
        nonce = secrets.token_hex(16)
        epoch = int(row.get("nonce_epoch") or 0) + 1
        self._update(
            row["task_id"], expected_version=row["version"],
            generation_nonce=nonce, nonce_epoch=epoch,
            last_nonce_rotation_at=now, last_nonce_activity_at=now,
            lease_until=now + self.lease_seconds)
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
            raise V5Error(f"创建方 coordinator 授权已撤销，{what}",
                          403, "grant_revoked")
        if task.get("parent_id"):
            parent = self._row(task["parent_id"])
            if parent is not None and not self.creator_grant_active(parent):
                raise V5Error(f"创建方 coordinator 授权已撤销，{what}",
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
            raise V5Error(
                "本审查单没有执行代次绑定。禁止把空绑定回填成当前代次，"
                "也禁止实现方按当前代次重新交付。旧执行保持冻结，须由协调者"
                "对父任务走既有正式返工（request_rework）或其后的取消重开，"
                "由新领取铸出的新代次另开带绑定的审查单。",
                409, "execution_generation_unbound")
        parent = self._row(review["parent_id"]) if review.get("parent_id") else None
        if parent is not None and int(parent["attempt"] or 0) != int(bound):
            raise V5Error(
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
                    self._update(work["task_id"], state=NEEDS_DECISION, decision_reason="no_pack_agent")
                    self._event(work["task_id"], "平台", "pack_skipped", "没有在线的递代码 Agent，转为需要你决定")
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
        try:
            self._txn_depth -= 1
            if self._txn_depth == 0:
                self._conn.execute("COMMIT" if ok else "ROLLBACK")
                if not ok:
                    pending = self._pending_nonce_audit
                self._pending_nonce_audit = None
        finally:
            self._lock.release()
        if pending:
            self._audit_nonce_rotated(**pending)

    def attach_wake_outbox(self, wake_outbox):
        """Bind the webhook-seat auto-wake outbox.

        This collaborator is independent of the App-seat registry in
        v5_seats: attaching or detaching it leaves app_seat_dispatches
        and the seat routing untouched.
        """
        self.wake_outbox = wake_outbox

    def create_task(self, project_id, goal, assignee_id, assignee_name,
                    reviewer_id=None, reviewer_name=None, title=None,
                    created_by="owner", idempotency_key=None,
                    channel_id=None, source_message_id=None,
                    dispatch_route=None, grant_id=None):
        goal = _text(goal, "goal", MAX_GOAL_CHARS)
        project_id = _text(project_id, "project_id", 120)
        title = (title.strip()[:100] if isinstance(title, str) and title.strip()
                 else goal.splitlines()[0][:100])
        # F6: a named source message must exist and belong to the named
        # channel; a cross-channel backlink is rejected, never stored.
        if source_message_id and not channel_id:
            raise V5Error("指定来源消息必须同时给出频道", 400,
                          "source_channel_required")
        if channel_id and source_message_id:
            mrow = self._conn.execute(
                "SELECT channel_id FROM messages WHERE id=?",
                (source_message_id,)).fetchone()
            if mrow is None:
                raise V5Error("来源消息不存在", 400, "source_message_not_found")
            if mrow["channel_id"] != channel_id:
                raise V5Error("来源消息不属于指定频道", 400,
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
                 "channel_id": channel_id,
                 "source_message_id": source_message_id,
                 "created_by": created_by},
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
                                raise V5Error(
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
                        " assignee_name, reviewer_id, reviewer_name, title, goal, state,"
                        " round, max_rounds, created_at, updated_at, created_by,"
                        " channel_id, source_message_id, dispatch_route, grant_id)"
                        " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                        (task_id, project_id, "work", None, assignee_id, assignee_name,
                         reviewer_id, reviewer_name, title, goal, QUEUED, 1, 3, now, now,
                         created_by, channel_id, source_message_id,
                         dispatch_route, grant_id))
                    self._event(task_id, created_by, "created", f"任务已派给 {assignee_name}",
                                actor_id=created_by, generation=0)
                    if idempotency_key:
                        self._record_attempt(task_id, "start_task", idempotency_key,
                                             {"task_id": task_id})
                    self._commit()
                    if sp_active:
                        self._conn.execute("RELEASE ct_claim")
                        sp_active = False
                if self.wake_outbox is not None:
                    # App-seat dispatch rows are owned by SeatRegistry and
                    # unchanged here. This hook only records a wake for a
                    # seat the wake engine registered under a webhook
                    # transport. Delivery failures live on the outbox row;
                    # a defensive guard keeps an outbox defect from rolling
                    # an already-committed task back.
                    try:
                        self.wake_outbox.wake_for_task(
                            self._row(task_id), source_agent_id=created_by)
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
                else:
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

    # Platforms the native V5 App declares when it registers a seat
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
                                idempotency_key=None):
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
                raise V5Error("没有该项目/频道的 coordinator 授权",
                              403, "grant_required")
            if channel_id is not None:
                if self.get_member_role(channel_id, assignee_id) is None:
                    raise V5Error("负责的 Agent 不是该频道成员，不能派单",
                                  409, "assignee_not_member")
                if reviewer_id is not None and \
                        self.get_member_role(channel_id, reviewer_id) is None:
                    raise V5Error("审查的 Agent 不是该频道成员，不能派单",
                                  409, "reviewer_not_member")
            grant = self.authorizing_grant(caller_id, project_id,
                                           channel_id)
            task = self.create_task(
                project_id, goal, assignee_id, assignee_name,
                reviewer_id=reviewer_id, reviewer_name=reviewer_name,
                title=title, created_by=caller_id,
                idempotency_key=idempotency_key, channel_id=channel_id,
                source_message_id=source_message_id,
                grant_id=grant["grant_id"] if grant else None)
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

    def for_assignee(self, agent_id):
        """Tasks an agent may act on: its own queued/claimed tasks, FIFO."""
        self.expire_leases()
        rows = self._conn.execute(
            "SELECT * FROM tasks WHERE (state IN (?,?)"
            " AND (assignee_id=? OR claimed_by_id=?)) OR"
            " (state IN (?,?) AND kind='work' AND rework_pending=1"
            " AND assignee_id=? AND round<max_rounds)"
            " ORDER BY created_at",
            (QUEUED, CLAIMED, agent_id, agent_id,
             NEEDS_DECISION, APPROVED, agent_id)).fetchall()
        return [dict(r) for r in rows]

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
                raise V5Error("续页游标不在当前列表范围内", 400,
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
            raise V5Error(f"agent {agent_id} 不存在", 404, "agent_not_found")
        if "coordinator" not in (target.get("scopes") or []):
            raise V5Error("目标 Agent 没有 coordinator scope，不能授权",
                          409, "not_coordinator")
        project_id = _text(project_id, "project_id", 120)
        if cloud_channel_id is not None:
            if not isinstance(cloud_channel_id, str) or not cloud_channel_id.strip():
                raise V5Error("cloud_channel_id 必须是非空字符串")
            if not self.channel_exists(cloud_channel_id):
                raise V5Error("频道不存在", 404, "channel_not_found")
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
        projects = [project_id] if project_id \
            else self.coordinator_projects(agent_id)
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
                    raise V5Error("续页游标不在当前列表范围内", 400,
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
        chans = {g["cloud_channel_id"] for g in self.active_grants(agent_id)
                 if g["cloud_channel_id"]
                 and (project_id is None
                      or g["project_id"] == project_id)}
        for t in visible_tasks:
            if t.get("channel_id"):
                chans.add(t["channel_id"])
        return sorted(chans)

    def _owned_open(self, task_id, agent_id, states):
        row = self._row(task_id)
        if row is None or (row["assignee_id"] != agent_id
                           and row["claimed_by_id"] != agent_id):
            raise V5Error("任务不存在", 404, "task_not_found")
        if row["state"] not in states:
            raise V5Error(f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，做不了这一步",
                          409, "task_state_" + row["state"])
        if row["state"] == CLAIMED and row["lease_until"] is not None \
                and row["lease_until"] <= _now():
            raise V5Error("租约已过期，请重新领取", 409, "stale_attempt")
        return row

    def claim_task(self, task_id, agent_id, agent_name, expected_version=None, attempt_id=None):
        self.expire_leases()
        self._begin_atomic()
        try:
            row = self._row(task_id)
            if row is None:
                raise V5Error("任务不存在", 404, "task_not_found")
            stored = self._check_fencing(row, expected_version, attempt_id, "claim_task")
            if stored is not None:
                self._end_atomic(ok=True)
                return stored
            if not self.creator_grant_active(row):
                raise V5Error("创建方 coordinator 授权已撤销，任务不可领取",
                              403, "grant_revoked")
            if row["state"] == CLAIMED:
                if row["claimed_by_id"] == agent_id or row["assignee_id"] == agent_id:
                    # Re-read under this write transaction so a submit
                    # that committed first cannot be rotated from a
                    # stale snapshot. Same generation, same attempt_id.
                    row = self._row(task_id)
                    if row["state"] != CLAIMED or (
                            row["claimed_by_id"] != agent_id
                            and row["assignee_id"] != agent_id):
                        raise V5Error("任务已被别人领走", 409, "task_state_claimed")
                    result = self._rotate_or_refuse(row, agent_id, agent_name)
                    self._record_attempt(task_id, "claim_task", attempt_id, result)
                    self._end_atomic(ok=True)
                    return result
                raise V5Error("任务已被别人领走", 409, "task_state_claimed")
            if row["state"] != QUEUED:
                raise V5Error(f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，领不了",
                              409, "task_state_" + row["state"])
            if row["assignee_id"] != agent_id:
                raise V5Error("任务不存在", 404, "task_not_found")
            if row.get("reserved_for_id") and row.get("reserved_until"):
                if row["reserved_until"] > _now() and row["reserved_for_id"] != agent_id:
                    raise V5Error("这轮返工只留给上次的实现方，租约到期后才回到队伍",
                                  409, "task_reserved")
            nonce = secrets.token_hex(16)
            now = _now()
            self._update(task_id, state=CLAIMED, lease_until=now + self.lease_seconds,
                         claimed_by_id=agent_id, claimed_by_name=agent_name,
                         attempt=row["attempt"] + 1, attempt_id=attempt_id,
                         generation_nonce=nonce, nonce_epoch=0,
                         last_nonce_rotation_at=None,
                         last_nonce_activity_at=now)
            self._event(task_id, agent_name, "claimed",
                        f"{agent_name} 接手了" + (f"（第 {row['round']} 轮）" if row["round"] > 1 else ""),
                        actor_id=agent_id, generation=row["attempt"] + 1)
            task = self._row(task_id)
            result = {"task": agent_view(task, self),
                      "lease_seconds": self.lease_seconds,
                      "execution_generation": int(task["attempt"] or 0),
                      "execution_nonce": task["generation_nonce"]}
            self._record_attempt(task_id, "claim_task", attempt_id, result)
            self._end_atomic(ok=True)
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
            raise V5Error("start_rework 必须带 expected_version 和 attempt_id")
        if not isinstance(attempt_id, str) or len(attempt_id) > 120:
            raise V5Error("attempt_id 格式无效")
        if not isinstance(expected_version, int) \
                or isinstance(expected_version, bool):
            raise V5Error("expected_version 必须是整数")
        self._begin_atomic()
        try:
            row = self._row(task_id)
            if row is None or row["assignee_id"] != agent_id:
                raise V5Error("任务不存在", 404, "task_not_found")
            # Authorization precedes the idempotent replay (review
            # 2026-12-01): a result cached before the creator grant was
            # revoked must never be replayed after revocation.
            if not self.creator_grant_active(row):
                raise V5Error("创建方 coordinator 授权已撤销，任务不可返工",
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
                raise V5Error(
                    f"版本已变（当前 v{row['version']}，你给的是 "
                    f"v{expected_version}）：请重新读取任务后再试",
                    409, "stale_version")
            if not row["rework_pending"]:
                raise V5Error("任务没有待消费的返工标记",
                              409, "rework_not_pending")
            if row["state"] not in (NEEDS_DECISION, APPROVED):
                raise V5Error(
                    f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，不能开启返工轮",
                    409, "task_state_" + row["state"])
            if row["round"] >= row["max_rounds"]:
                raise V5Error(
                    f"返工轮次已达上限（{row['max_rounds']} 轮），"
                    "须由项目负责人裁定，不能再开启新轮",
                    409, "round_limit")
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
            raise V5Error("rebind_submission 必须带 expected_version 和 attempt_id")
        if not isinstance(attempt_id, str) or len(attempt_id) > 120:
            raise V5Error("attempt_id 格式无效")
        if not isinstance(expected_version, int) \
                or isinstance(expected_version, bool):
            raise V5Error("expected_version 必须是整数")
        commit = _text(commit, "commit", 64)
        if not _SHA40_RE.match(commit):
            raise V5Error("补正的 commit 必须是完整 40 位 SHA",
                          422, "invalid_commit_sha")
        reason = _text(reason, "reason", 2000)
        evidence_anchor = _text(evidence_anchor, "evidence_anchor", 200)
        self._begin_atomic()
        try:
            row = self._row(task_id)
            if row is None or row["assignee_id"] != agent_id:
                raise V5Error("任务不存在", 404, "task_not_found")
            # Authorization precedes the idempotent replay (coordinator
            # ruling 2026-12-01): a result cached before the creator
            # grant was revoked must never be replayed after revocation.
            if not self.creator_grant_active(row):
                raise V5Error("创建方 coordinator 授权已撤销，不可补正",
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
                raise V5Error(
                    f"版本已变（当前 v{row['version']}，你给的是 "
                    f"v{expected_version}）：请重新读取任务后再试",
                    409, "stale_version")
            self._fence_execution(
                row, execution_generation, execution_nonce,
                agent_id, agent_name, "rebind_submission")
            if row["kind"] != "work":
                raise V5Error("只有开发任务可以补正交付证据",
                              409, "rebind_not_work_task")
            if row["state"] not in (REVIEWING, NEEDS_DECISION):
                raise V5Error(
                    f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，不能补正交付证据",
                    409, "task_state_" + row["state"])
            if not self._anchor_matches(task_id, row, evidence_anchor):
                raise V5Error(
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
                raise V5Error(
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
            if row["reviewer_id"] and open_pack is None:
                fields["state"] = REVIEWING
                fields["decision_reason"] = None
            self._update(task_id, **fields)
            if row["reviewer_id"] and open_pack is None:
                new_review_id = self._open_review(
                    self._row(task_id), summary=row["summary"],
                    branch=row["branch"], commit=commit,
                    pr_url=row["pr_url"])
                self._event(task_id, "平台", "review_opened",
                            f"证据补正后已按新 SHA 交给 {row['reviewer_name']} 重新审查")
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
                raise V5Error("expected_version 必须是整数")
            if expected_version != row["version"]:
                raise V5Error(
                    f"版本已变（当前 v{row['version']}，你给的是 "
                    f"v{expected_version}）：请重新读取任务后再试",
                    409, "stale_version")
        return None

    def _load_delivery_target(self, task_id, agent_id):
        """Pack row an attach_delivery_diff call is allowed to write."""
        row = self._row(task_id)
        if row is None:
            raise V5Error("任务不存在", 404, "task_not_found")
        if row["kind"] == "work":
            pack = self._conn.execute(
                "SELECT * FROM tasks WHERE parent_id=? AND kind='pack'"
                " ORDER BY created_at DESC LIMIT 1", (task_id,)).fetchone()
            if pack is None:
                raise V5Error("任务不存在", 404, "task_not_found")
            row = dict(pack)
        if row["kind"] != "pack":
            raise V5Error("只有递代码任务能递 diff", 409,
                          "use_attach_for_pack_tasks")
        agent = self.get_agent(agent_id)
        if agent is None or "pack" not in agent["roles"]:
            raise V5Error("只有带递代码角色的 Agent 能递 diff", 409,
                          "pack_role_required")
        if row["state"] != CLAIMED or (
                row["assignee_id"] != agent_id
                and row["claimed_by_id"] != agent_id):
            raise V5Error("任务不存在", 404, "task_not_found")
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
            raise V5Error("quota_text 不能超过 500 个字符")
        if reset is not None and len(reset) > 120:
            raise V5Error("quota_reset_at 不能超过 120 个字符")
        if not text and not reset:
            raise V5Error("quota_text 和 quota_reset_at 至少填一个")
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
            raise V5Error("交付需要证据：请带上 branch、commit 或 pr_url 其中至少一个",
                          422, "evidence_required")
        with self._lock:
            row = self._row(task_id)
            if row is None or (row["assignee_id"] != agent_id
                               and row["claimed_by_id"] != agent_id):
                raise V5Error("任务不存在", 404, "task_not_found")
            if not self.creator_grant_active(row):
                raise V5Error("创建方 coordinator 授权已撤销，结果不可提交",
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
                    raise V5Error("创建方 coordinator 授权已撤销，结果不可提交",
                                  403, "grant_revoked")
                row = self._row(task_id)
                if row is None or (row["assignee_id"] != agent_id
                                   and row["claimed_by_id"] != agent_id):
                    raise V5Error("任务不存在", 404, "task_not_found")
                if row["state"] != CLAIMED:
                    raise V5Error(
                        f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，做不了这一步",
                        409, "task_state_" + row["state"])
                if row["lease_until"] is not None and row["lease_until"] <= _now():
                    raise V5Error("租约已过期，请重新领取", 409, "stale_attempt")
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
                    raise V5Error("递代码任务请用 attach_delivery_diff 递 diff，不用 submit_result",
                                  409, "use_attach_for_pack_tasks")
                if row["kind"] != "work":
                    raise V5Error("审查任务请用 verdict 交结论", 409, "use_verdict_for_review_tasks")
                # Evidence binding (task 3a688455 / ledger L15): a
                # submission that enters the review lane (a reviewer is
                # designated, so the task can be approved and then
                # closed) must be bound to a fixed commit. A commit it
                # carries must be a full 40-char SHA, and a pr_url can
                # never substitute for one; otherwise the submit is
                # refused here instead of stranding the task in an
                # unclosable review. Branch-only stays the legacy
                # evidence form (its close remains fenced, and
                # rebind_submission is the legal correction); tasks
                # without a reviewer take the owner-decision lane,
                # which has no SHA-bound close.
                if row["reviewer_id"]:
                    if commit is not None and not _SHA40_RE.match(commit):
                        raise V5Error(
                            "进入审查的交付必须绑定完整 40 位 commit SHA"
                            f"（你给的 commit 是 {len(commit)} 位）："
                            "请用完整 SHA 重新提交", 409, "submit_unbound")
                    if commit is None and pr_url:
                        raise V5Error(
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
                pack_agent = self._find_pack_agent()
                if pack_agent is not None and branch:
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
                    self._event(task_id, "平台", "pack_opened", "已排递代码活，改动递到后自动开审查")
                elif row["reviewer_id"]:
                    self._update(task_id, expected_version=opened_version,
                                 state=REVIEWING, **fields)
                    self._open_review(row, summary=summary, branch=branch, commit=commit, pr_url=pr_url)
                    opened = f"已交给 {row['reviewer_name']} 审查"
                    if recovered:
                        opened += "（recovered）"
                    self._event(task_id, "平台", "review_opened", opened)
                else:
                    self._update(task_id, expected_version=opened_version,
                                 state=NEEDS_DECISION, decision_reason="no_reviewer", **fields)
                self._commit()
                task = self._row(task_id)
                note = ("已排递代码，改动递到后自动交给审查方。" if pack_agent is not None and branch
                        else "已交给审查方，结论出来后会自动通知；要返工时这个任务会重新出现在 list_my_tasks。"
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
            raise V5Error("verdict 只能是 approve 或 changes_requested")
        summary = _text(summary, "summary", MAX_SUMMARY_CHARS)
        with self._lock:
            row = self._row(task_id)
            if row is None or (row["assignee_id"] != agent_id
                               and row["claimed_by_id"] != agent_id):
                raise V5Error("任务不存在", 404, "task_not_found")
            parent = self._row(row["parent_id"]) if row.get("parent_id") else None
            if parent is not None and not self.creator_grant_active(parent):
                raise V5Error("创建方 coordinator 授权已撤销，审查结论不可提交",
                              403, "grant_revoked")
            replay = self._stored_attempt(task_id, "submit_result", attempt_id)
            if replay is not None:
                return replay
            row = self._owned_open(task_id, agent_id, {CLAIMED})
            parent = self._row(row["parent_id"]) if row.get("parent_id") else None
            if row["kind"] != "review":
                raise V5Error("开发任务请用 submit_result 交 summary + branch/commit，不要用 verdict",
                              409, "use_submit_for_work_tasks")
            self._require_review_binding(row)
            # Stale-review guard (task 3a688455): a review is bound to
            # the submission commit it was opened against. If the work
            # task's recorded commit has moved since (evidence rebind),
            # a verdict arriving now is late and must not take effect.
            _work = self._row(row["parent_id"]) if row["parent_id"] else None
            if _work is not None and _work["state"] == REVIEWING \
                    and _work["commit_sha"] \
                    and row["commit_sha"] != _work["commit_sha"]:
                raise V5Error(
                    "本审查单绑定的提交已变更（审查单绑定 "
                    f"{(row['commit_sha'] or '')[:12]}，任务当前 "
                    f"{_work['commit_sha'][:12]}）：旧审查结论已失效，"
                    "拒绝迟到结论", 409, "stale_review")
            self._begin_atomic()
            try:
                row = self._row(task_id)
                if row is None or row["state"] != CLAIMED:
                    raise V5Error("任务不存在", 404, "task_not_found")
                stored = self._authorize_fenced_write(
                    row, expected_version, attempt_id, "submit_result",
                    execution_generation, execution_nonce,
                    agent_id, agent_name)
                if stored is not None:
                    self._end_atomic(ok=True)
                    return stored
                self._update(task_id, expected_version=row["version"],
                             state=DONE, verdict=verdict, feedback=summary,
                             lease_until=None, claimed_by_id=None, claimed_by_name=None,
                             last_nonce_activity_at=_now())
                verdict_text = f"审查结论：{verdict}\n" + summary
                if int(row.get("nonce_epoch") or 0) >= 1:
                    verdict_text = "recovered\n" + verdict_text
                self._event(task_id, agent_name, "verdict", verdict_text,
                            actor_id=agent_id, generation=execution_generation)
                work = self._row(row["parent_id"]) if row["parent_id"] else None
                note = "结论已记录，团队流程会据此继续。"
                if work is None:
                    pass
                elif work["state"] != REVIEWING:
                    self._event(work["task_id"], agent_name, "verdict_ignored", "任务已不在审查中，结论未生效",
                                actor_id=agent_id, generation=row.get("bound_generation"))
                elif verdict == "approve":
                    self._update(work["task_id"], state=APPROVED, verdict=verdict, feedback=summary,
                                 decision_reason=None, claimed_by_id=None, claimed_by_name=None,
                                 reserved_for_id=None, reserved_until=None)
                    self._event(work["task_id"], agent_name, "approved", "审查通过\n" + summary,
                                actor_id=agent_id, generation=row.get("bound_generation"))
                elif work["round"] < work["max_rounds"]:
                    reserved = work.get("claimed_by_id")
                    self._update(work["task_id"], state=QUEUED, verdict=verdict, feedback=summary,
                                 round=work["round"] + 1, claimed_by_id=None, claimed_by_name=None,
                                 rework_pending=0,
                                 reserved_for_id=reserved,
                                 reserved_until=_now() + self.lease_seconds if reserved else None)
                    self._event(work["task_id"], agent_name, "changes_requested",
                                f"审查要求修改，自动打回给 {work['claimed_by_name'] or work['assignee_name']}"
                                f"（第 {work['round'] + 1} 轮）\n" + summary,
                                actor_id=agent_id, generation=row.get("bound_generation"))
                    note = "结论已转给实现方，任务已打回返工。"
                else:
                    self._update(work["task_id"], state=NEEDS_DECISION, verdict=verdict,
                                 feedback=summary, decision_reason="rounds_exceeded",
                                 claimed_by_id=None, claimed_by_name=None,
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
                self._end_atomic(ok=False)
                raise
            self._end_atomic(ok=True)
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
        self._conn.execute(
            "INSERT INTO tasks (task_id, project_id, kind, parent_id, assignee_id,"
            " assignee_name, title, goal, state, round, max_rounds,"
            " summary, branch, commit_sha, pr_url, created_at, updated_at,"
            " channel_id, source_message_id, bound_generation)"
            " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            (review_id, work["project_id"], "review", work["task_id"],
             work["reviewer_id"], work["reviewer_name"],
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
            raise V5Error("page/total_pages 无效（1 <= page <= total_pages <= 200）")
        if not isinstance(text, str) or len(text) > MAX_PAGE_CHARS:
            raise V5Error("一页 diff 不能超过 65536 个字符")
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
                            raise V5Error("total_pages 与前面几页不一致")
                    stored_bytes = sum(
                        len(o["text"]) for o in existing if o["page"] != page
                    ) + len(text)
                    if stored_bytes > MAX_DELIVERY_BYTES:
                        raise V5Error("整份 diff 不能超过 2 MB")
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
                        if work["reviewer_id"]:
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
                            self._update(
                                work_id, state=NEEDS_DECISION,
                                decision_reason="no_reviewer")
                            self._event(
                                work_id, "平台", "pack_done",
                                f"递代码完成（{total_pages} 页），等你查看")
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
            raise V5Error("page 无效")
        row = self._row(task_id)
        if row is None:
            raise V5Error("任务不存在", 404, "task_not_found")
        if row["kind"] == "review" and not row["parent_id"]:
            raise V5Error("独立审查任务没有递代码", 409, "no_delivery_diff")
        work_id = row["parent_id"] if row["kind"] == "review" else task_id
        work = self._row(work_id)
        if work is None or work["kind"] != "work":
            raise V5Error("任务不存在", 404, "task_not_found")
        review = self.review_of(work_id)
        allowed = review is not None and (review["assignee_id"] == agent_id
                                          or review.get("claimed_by_id") == agent_id)
        if not allowed:
            raise V5Error("任务不存在", 404, "task_not_found")
        found = self._conn.execute(
            "SELECT text, total_pages FROM delivery_pages WHERE task_id=? AND page=?",
            (work_id, page)).fetchone()
        count = self._conn.execute(
            "SELECT COUNT(*) FROM delivery_pages WHERE task_id=?", (work_id,)).fetchone()[0]
        if found is None:
            raise V5Error("这一页 diff 还没到", 404, "delivery_page_missing")
        return {"ok": True, "work_id": work_id, "page": page,
                "total_pages": found["total_pages"], "pages_received": count,
                "truncated": bool(work.get("delivery_truncated")),
                "changed_files": json.loads(work.get("delivery_files") or "[]"),
                "text": found["text"]}

    def decide_task(self, task_id, action, reason, expected_version=None,
                    expected_commit_sha=None):
        if action not in ("done", "cancel", "close"):
            raise V5Error("action 只能是 done（确认完成）、cancel（取消）"
                          "或 close（approved 后关闭收口）")
        reason = _text(reason, "reason", MAX_PROGRESS_CHARS)
        with self._lock:
            row = self._row(task_id)
            if row is None:
                raise V5Error("任务不存在", 404, "task_not_found")
            if action == "close":
                if row["state"] != APPROVED:
                    raise V5Error(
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
                raise V5Error(f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，不需要决定",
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
            raise V5Error("任务不存在", 404, "task_not_found")
        if expected_version is not None:
            if not isinstance(expected_version, int) \
                    or isinstance(expected_version, bool):
                raise V5Error("expected_version 必须是整数")
            if expected_version != row["version"]:
                raise V5Error(
                    f"版本已变（当前 v{row['version']}，你给的是 "
                    f"v{expected_version}）：请重新读取任务后再试",
                    409, "stale_version")
        return row

    def coordinator_decide_task(self, agent_id, task_id, action, reason,
                                expected_version=None, unrestricted=False,
                                expected_commit_sha=None):
        if action not in ("done", "cancel", "close"):
            raise V5Error("action 只能是 done（确认完成）、cancel（取消）"
                          "或 close（approved 后关闭收口）")
        reason = _text(reason, "reason", MAX_PROGRESS_CHARS)
        with self._lock:
            row = self._coordinator_guard(agent_id, task_id,
                                          expected_version, unrestricted)
            if action == "close":
                if row["state"] != APPROVED:
                    raise V5Error(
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
                raise V5Error(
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
                raise V5Error(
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
                raise V5Error(
                    f"任务当前状态是{STATE_LABELS.get(row['state'], row['state'])}，不能转交",
                    409, "task_state_" + row["state"])
            target = self.get_agent(new_agent_id) \
                if isinstance(new_agent_id, str) else None
            if target is None:
                raise V5Error(f"agent {new_agent_id} 不存在")
            channel_id = row.get("channel_id")
            if channel_id and \
                    self.get_member_role(channel_id, new_agent_id) is None:
                raise V5Error("新执行者不是该频道的成员",
                              409, "assignee_not_member")
            old_name = row["assignee_name"]
            self._update(task_id, assignee_id=new_agent_id,
                         assignee_name=target["name"])
            if row["state"] == DISPATCHED:
                self._conn.execute(
                    "UPDATE app_seat_dispatches SET agent_id=?,"
                    " status='pending', attempts=0, sent_at=NULL,"
                    " acked_at=NULL WHERE task_id=? AND status IN"
                    " ('pending','sent','blocked')",
                    (new_agent_id, task_id))
            self._event(task_id, agent_id, "reassigned",
                        f"转交：{old_name} → {target['name']}：{reason}")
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
                    raise V5Error(
                        "任务租约未过期，不能重排（执行者可能仍在工作）",
                        409, "lease_active")
            elif row["state"] == DISPATCHED:
                if now - (row.get("updated_at") or now) < 3600:
                    raise V5Error("任务下发未满 1 小时，不能重排",
                                  409, "dispatch_too_fresh")
            elif row["state"] == NEEDS_DECISION:
                if row.get("decision_reason") != "released":
                    raise V5Error(
                        "任务当前处于待裁定状态，仅 decision_reason=released 可重排",
                        409, "decision_reason_not_requeueable")
                if expected_version is None:
                    raise V5Error(
                        "重排已放弃待裁定任务必须带 expected_version（版本围栏不可省略）",
                        409, "expected_version_required")
            else:
                raise V5Error(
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
                raise V5Error("任务不存在", 404, "task_not_found")
            if row["state"] in (DONE, CANCELLED):
                raise V5Error("任务已终态，不能请求返工", 409, "task_terminal")
            if row["state"] in (QUEUED, DISPATCHED):
                # DISPATCHED is parked in the App dispatch lane but no
                # work has started and nothing was delivered - the same
                # not-started bucket as QUEUED. (Production defect found
                # 2026-11-30: a dispatched, never-claimed task accepted a
                # rework request and had its version bumped.) The check
                # sits before the version check and before any event or
                # update, so a rejection has zero side effects.
                raise V5Error("任务尚未开始执行，没有可返工的交付",
                              409, "task_not_started")
            if expected_version is not None and \
                    expected_version != row["version"]:
                raise V5Error("任务版本已变化，请重新读取后再请求返工",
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
                        "participants": [{"agent_id": m["agent_id"], "agent_name": m["agent_name"],
                                          "role": m["role"],
                                          "is_self": m["agent_id"] == agent_id,
                                          "presence": presence.get(m["agent_id"])}
                                       for m in members]})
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
               "participants": [{"agent_id": m["agent_id"], "agent_name": m["agent_name"],
                                 "role": m["role"],
                                 "is_self": viewer_id is not None and m["agent_id"] == viewer_id,
                                 "presence": presence.get(m["agent_id"])}
                              for m in members]}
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
            raise V5Error("join_policy 只能是 open 或 restricted", 400,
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
        if target_id == agent_id:
            raise V5Error("不能与自己私聊")
        target = self.get_agent(target_id)
        if target is None:
            raise V5Error(f"agent {target_id} 不存在")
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
            raise V5Error("频道不存在", 404, "channel_not_found")
        with self._lock:
            self._conn.execute(
                "UPDATE channels SET name=? WHERE id=?", (name, channel_id))
            self._conn.commit()
        return self._channel_dict(channel_id)

    def set_history_visible(self, caller_id, channel_id, visible):
        """新成员历史可见开关（No.12-4）。仅 owner / coordinator 可改。"""
        with self._lock:
            if self._channel_dict(channel_id) is None:
                raise V5Error("频道不存在", 404, "channel_not_found")
            if self.get_member_role(channel_id, caller_id) not in PRIVILEGED_CHANNEL_ROLES:
                raise V5Error("只有频道 owner 或协调员才能修改历史可见设置", 403, "forbidden")
            self._conn.execute(
                "UPDATE channels SET history_visible=? WHERE id=?",
                (1 if visible else 0, channel_id))
            self._conn.commit()
        return self._channel_dict(channel_id, viewer_id=caller_id)

    def set_channel_archived(self, channel_id, archived):
        """归档 / 取消归档。只改标记，不删消息。频道补全一期。"""
        if self._channel_dict(channel_id) is None:
            raise V5Error("频道不存在", 404, "channel_not_found")
        with self._lock:
            self._conn.execute(
                "UPDATE channels SET archived=? WHERE id=?",
                (1 if archived else 0, channel_id))
            self._conn.commit()
        return self._channel_dict(channel_id)

    def delete_channel(self, channel_id):
        """删除频道，连同频道内的消息、成员与已读标记一起删除。频道补全一期。"""
        if self._channel_dict(channel_id) is None:
            raise V5Error("频道不存在", 404, "channel_not_found")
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
            raise V5Error("频道不存在", 404, "channel_not_found")
        target = self.get_agent(agent_id)
        if target is None:
            raise V5Error(f"agent {agent_id} 不存在")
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
            raise V5Error("频道不存在", 404, "channel_not_found")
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
            raise V5Error("role 只能是 owner / coordinator(协调者) / member(成员)")
        return role

    def get_member_role(self, channel_id, agent_id):
        row = self._conn.execute(
            "SELECT role FROM channel_members WHERE channel_id=? AND agent_id=?",
            (channel_id, agent_id)).fetchone()
        return row["role"] if row else None

    def set_member_role(self, caller_id, channel_id, member_id, role):
        """owner 专用。校验与写入在同一把锁、同一事务内；失败抛错并回滚。"""
        role = self.normalize_channel_role(role)
        with self._lock:
            if self._channel_dict(channel_id) is None:
                raise V5Error("频道不存在", 404, "channel_not_found")
            if self.get_member_role(channel_id, caller_id) != "owner":
                raise V5Error("只有频道 owner 才能设置成员角色", 403, "forbidden")
            current = self.get_member_role(channel_id, member_id)
            if current is None:
                raise V5Error("目标不是该频道成员", 404, "member_not_found")
            if current == "owner" and member_id != caller_id:
                raise V5Error("owner 的角色不能被他人更改", 403, "forbidden")
            if current == "owner" and role != "owner":
                owners = self._conn.execute(
                    "SELECT COUNT(*) AS n FROM channel_members"
                    " WHERE channel_id=? AND role='owner'", (channel_id,)).fetchone()["n"]
                if owners <= 1:
                    raise V5Error("频道至少要保留一个 owner，最后一个 owner 不能降级",
                                  409, "last_owner")
            try:
                cur = self._conn.execute(
                    "UPDATE channel_members SET role=? WHERE channel_id=? AND agent_id=?",
                    (role, channel_id, member_id))
                if cur.rowcount != 1:
                    raise V5Error("角色写入失败", 500, "write_failed")
                self._conn.commit()
            except Exception:
                self._conn.rollback()
                raise
        return {"channel_id": channel_id, "member_id": member_id, "role": role,
                "role_label": CHANNEL_ROLE_LABELS[role], "previous_role": current}

    # -- 频道补全包：频道级 Webhook ---------------------------------------------
    def _require_privileged(self, channel_id, agent_id):
        if self._channel_dict(channel_id) is None:
            raise V5Error("频道不存在", 404, "channel_not_found")
        if self.get_member_role(channel_id, agent_id) not in PRIVILEGED_CHANNEL_ROLES:
            raise V5Error("只有频道 owner / 协调者才能管理 Webhook", 403, "forbidden")

    def create_webhook(self, caller_id, channel_id, name):
        name = _text(name, "name", 100)
        with self._lock:
            self._require_privileged(channel_id, caller_id)
            webhook_id = "whk_" + secrets.token_urlsafe(12)
            secret = "whsec_" + secrets.token_urlsafe(32)
            self._conn.execute(
                "INSERT INTO channel_webhooks (webhook_id, channel_id, name, secret_hash,"
                " created_by, created_at) VALUES (?,?,?,?,?,?)",
                (webhook_id, channel_id, name, _hash_token(secret), caller_id, _now()))
            self._conn.commit()
        return {"webhook_id": webhook_id, "channel_id": channel_id, "name": name,
                "secret": secret,
                "url_path": WEBHOOK_PATH_PREFIX + webhook_id,
                "signature": "请求头 X-Webhook-Signature: sha256=HMAC_SHA256(key=sha256_hex(secret), body)",
                "note": "secret 只在这一次返回，库里只存哈希，丢了只能删掉重建。"}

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
            raise V5Error("webhook_id 不能为空")
        with self._lock:
            self._require_privileged(channel_id, caller_id)
            row = self._conn.execute(
                "SELECT webhook_id FROM channel_webhooks WHERE webhook_id=? AND channel_id=?",
                (webhook_id, channel_id)).fetchone()
            if row is None:
                raise V5Error("Webhook 不存在", 404, "webhook_not_found")
            self._conn.execute("DELETE FROM webhook_effects WHERE webhook_id=?", (webhook_id,))
            self._conn.execute("DELETE FROM channel_webhooks WHERE webhook_id=?", (webhook_id,))
            self._conn.commit()
        return {"deleted": True, "webhook_id": webhook_id}

    def get_webhook(self, webhook_id):
        return self._conn.execute(
            "SELECT webhook_id, channel_id, name, secret_hash FROM channel_webhooks"
            " WHERE webhook_id=?", (webhook_id,)).fetchone()

    @staticmethod
    def webhook_signature(secret_hash, body):
        return hmac.new(secret_hash.encode("ascii"), body, hashlib.sha256).hexdigest()

    def post_webhook_message(self, webhook, text, effect_key, sender_name=None):
        """入帖：只写消息（外部来源），不触发任何 Agent 执行。
        返回 (message_dict, duplicate)。"""
        text = _text(text, "text", 4000)
        if not isinstance(effect_key, str) or not _EFFECT_KEY_RE.match(effect_key):
            raise V5Error("effect_key 必填，且为 1-120 位字母数字/._:-", 400, "bad_effect_key")
        display = sender_name if isinstance(sender_name, str) and sender_name.strip() else webhook["name"]
        display = "[Webhook] " + display.strip()[:100]
        wid = webhook["webhook_id"]
        with self._lock:
            ch = self._conn.execute(
                "SELECT archived FROM channels WHERE id=?", (webhook["channel_id"],)).fetchone()
            if ch is None:
                raise V5Error("频道不存在", 404, "channel_not_found")
            if ch["archived"]:
                raise V5Error("频道已归档，拒绝入帖", 409, "channel_archived")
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
            raise V5Error("频道不存在", 404, "channel_not_found")
        if ch["kind"] != "dm" and ch["join_policy"] != "open":
            already = self.get_member_role(channel_id, agent_id)
            caller = self.get_agent(agent_id)
            owner_scope = bool(caller) and "owner" in \
                ((caller["scopes"] or "").split(",")
                 if caller["scopes"] else [])
            if already is None and not owner_scope:
                raise V5Error("该频道为受限频道，只能由成员邀请加入",
                              403, "channel_restricted")
        if ch["kind"] == "dm":
            # 私聊是恰好两名成员的封闭频道（open_dm 靠成员数=2 匹配），
            # 不许第三人自行加入；私聊成员由 open_dm 直接写入。
            raise V5Error("私聊频道不能自行加入", 403, "dm_not_joinable")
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
        """Self-only detail: this agent's instances + which one is answering."""
        rows = self._conn.execute(
            "SELECT * FROM seat_instances WHERE agent_id=?"
            " ORDER BY last_seen DESC", (agent_id,)).fetchall()
        now = _now()
        answering = {r["holder_instance"] for r in self._conn.execute(
            "SELECT DISTINCT holder_instance FROM message_claims"
            " WHERE seat_id=? AND state IN ('claimed','submitted')"
            " AND expires_at IS NOT NULL AND expires_at > ?",
            (agent_id, now)).fetchall() if r["holder_instance"]}
        return {"instances": [self._seat_instance_row_dict(
                    r, r["instance_id"] in answering) for r in rows],
                "presence": self._presence_map([agent_id]).get(agent_id)}

    def _presence_map(self, agent_ids):
        """Aggregate presence per agent: registered instances first,
        recent poll/post activity as fallback. Aggregate only: state,
        last_seen, fresh instance count — never per-instance detail."""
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
        for aid in ids:
            rows = inst.get(aid, [])
            last_seen = None
            fresh_states = []
            for r in rows:
                last_seen = r["last_seen"] if last_seen is None else max(
                    last_seen, r["last_seen"])
                if (r["state"] != "offline"
                        and (now - r["last_seen"]) <= PRESENCE_ONLINE_SECONDS):
                    fresh_states.append(r["state"])
            for src_at in (polls.get(aid), posts.get(aid)):
                if src_at is not None:
                    last_seen = src_at if last_seen is None else max(
                        last_seen, src_at)
            if fresh_states:
                state = "online" if "online" in fresh_states else "background"
            elif rows:
                state = "offline"
            elif last_seen is not None and (now - last_seen) <= PRESENCE_ONLINE_SECONDS:
                state = "online"
            else:
                state = "offline"
            out[aid] = {"state": state, "last_seen": last_seen,
                        "instance_count": len(fresh_states)}
        return out

    # ---- on-duty instance (one pointer per seat; not a seat_instances row)
    # ---- and session-seat presence (any authenticated call) ----
    def set_active_instance(self, seat_id, instance_id, updated_by):
        """Point a seat at one registered instance. One row per seat.

        The instance must already exist in seat_instances. This does not
        register, heartbeat, or change that row. Unset stays "no row".
        """
        seat_id = _text(seat_id, "agent_id", 120)
        instance_id = _text(instance_id, "instance_id", 120)
        updated_by = _text(updated_by, "updated_by", 120)
        agent = self.get_agent(seat_id)
        if agent is None or not agent.get("enabled"):
            raise V5Error("席位不存在", 404, "agent_not_found")
        now = _now()
        with self._lock:
            registered = self._conn.execute(
                "SELECT 1 FROM seat_instances WHERE agent_id=? AND instance_id=?",
                (seat_id, instance_id)).fetchone()
            if registered is None:
                raise V5Error("实例未登记", 404, "instance_not_registered")
            self._conn.execute(
                "INSERT INTO seat_active_instance"
                " (agent_id, instance_id, updated_by, updated_at)"
                " VALUES (?,?,?,?)"
                " ON CONFLICT(agent_id) DO UPDATE SET"
                " instance_id=excluded.instance_id,"
                " updated_by=excluded.updated_by,"
                " updated_at=excluded.updated_at",
                (seat_id, instance_id, updated_by, now))
            self._conn.commit()
        return self.get_active_instance(seat_id)

    def get_active_instance(self, seat_id):
        """Read the on-duty pointer. No row means every instance stands by."""
        seat_id = _text(seat_id, "agent_id", 120)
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
        ids = [r["id"] for r in rows]
        empty = {"as_of": now, "bound": "visible_seats", "seat_count": 0,
                 "stall_after_seconds": SUPERVISION_STALL_SECONDS,
                 "lease_expiring_within_seconds": SUPERVISION_LEASE_EXPIRING_SECONDS,
                 "executing_count": 0, "stalled_count": 0,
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
                "SELECT task_id, title, state, assignee_id, claimed_by_id,"
                " lease_until, updated_at, project_id, channel_id, parent_id"
                " FROM tasks WHERE state IN (?,?)"
                " AND (assignee_id IN (%s) OR claimed_by_id IN (%s))"
                % (marks, marks),
                (CLAIMED, QUEUED, *ids, *ids)).fetchall()
        open_rows = [dict(r) for r in open_rows]
        if task_visible is not None:
            open_rows = [r for r in open_rows if task_visible(r)]
        claimed_rows = [r for r in open_rows if r["state"] == CLAIMED]
        task_ids = [r["task_id"] for r in claimed_rows]
        event_at = {}
        if task_ids:
            tmarks = ",".join("?" for _ in task_ids)
            with self._lock:
                evs = self._conn.execute(
                    "SELECT task_id, kind, MAX(at) AS at FROM task_events"
                    " WHERE kind IN ('claimed','progress')"
                    " AND task_id IN (%s) GROUP BY task_id, kind" % tmarks,
                    tuple(task_ids)).fetchall()
            for ev in evs:
                event_at[(ev["task_id"], ev["kind"])] = ev["at"]
        presence = {aid: p["last_action_at"] for aid, p in
                    self.session_presence_map(ids).items()}
        instances = {}
        for r in inst_rows:
            instances.setdefault(r["agent_id"], []).append({
                "instance_id": r["instance_id"],
                "state": r["state"],
                "healthy": bool(r["healthy"]),
                "accepting": bool(r["accepting"]),
                "last_seen": r["last_seen"],
            })
        queued = {}
        for r in open_rows:
            if r["state"] == QUEUED and r["assignee_id"] in ids:
                queued[r["assignee_id"]] = queued.get(r["assignee_id"], 0) + 1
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
                }
            cards.append({
                "agent_id": aid,
                "name": agent_row.get("name") or aid,
                "presence": {
                    "last_action_at": presence.get(aid),
                    "instances": seat_instances,
                },
                "current_task": current,
                "queued_count": queued.get(aid, 0),
                "executing": executing,
                "stalled": flags["stalled"],
                "seconds_since_progress": flags["seconds_since_progress"],
                "seconds_since_activity": flags["seconds_since_activity"],
                "last_activity_at": flags["last_activity_at"],
                "lease_expiring": flags["lease_expiring"],
                "turn": turns.get(aid) or device_turn_report._empty_turn(),
            })
        return {"as_of": now, "bound": "visible_seats",
                "seat_count": len(cards),
                "stall_after_seconds": SUPERVISION_STALL_SECONDS,
                "lease_expiring_within_seconds": SUPERVISION_LEASE_EXPIRING_SECONDS,
                "executing_count": executing_count,
                "stalled_count": stalled_count,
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
                "stalled_count": cards["stalled_count"]}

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
                return result
            except device_turn_report.DeviceTurnError as exc:
                try:
                    self._conn.rollback()
                except Exception:
                    pass
                raise V5Error(exc.message, exc.http_status, exc.code)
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

    def quota_entry(self, agent_id, last_report, presence):
        found = presence.get(agent_id) or {}
        return {"agent_id": agent_id, "quota": "unknown",
                "last_report": last_report,
                "last_action_at": found.get("last_action_at"),
                "last_tool": found.get("tool_name")}

    # ---- web-seat multi-device claim (health gate lives on-device;
    # ---- the platform arbitrates atomically) ----
    def _claim_row(self, channel_id, message_id, seat_id):
        return self._conn.execute(
            "SELECT * FROM message_claims WHERE channel_id=? AND message_id=?"
            " AND seat_id=?", (channel_id, message_id, seat_id)).fetchone()

    def _claim_notice_locked(self, channel_id, seat_id, text=None):
        row = self._conn.execute(
            "SELECT name FROM agents WHERE id=?", (seat_id,)).fetchone()
        seat_name = row["name"] if row else seat_id
        msg_id = _new_id()
        self._conn.execute(
            "INSERT INTO messages (id, channel_id, agent_id, agent_name, text,"
            " reply_to, created_at, mentions_all, attachment_ref, forward_of)"
            " VALUES (?,?,?,?,?,?,?,?,?,?)",
            (msg_id, channel_id, seat_id, seat_name,
             text or "未能完成回复：这个席位的多台设备暂时都无法应答，请稍后再试。",
             None, _now(), 0, None, None))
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
                self._claim_notice_locked(r["channel_id"], r["seat_id"])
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
                    "如需重试，请重新发送一次。")
                self._conn.execute(
                    "UPDATE message_claims SET notice_sent=1,"
                    " state='unknown_final', updated_at=?"
                    " WHERE channel_id=? AND message_id=? AND seat_id=?",
                    (now, r["channel_id"], r["message_id"], r["seat_id"]))
            if rows or unknown_rows:
                self._conn.commit()

    def claim_message(self, agent_id, channel_id, message_id, instance=None,
                      origin=False, probe_only=False):
        self._sweep_claim_notices()
        ch = self._conn.execute(
            "SELECT id FROM channels WHERE id=?", (channel_id,)).fetchone()
        if ch is None:
            raise V5Error("频道不存在", 404, "channel_not_found")
        msg = self._conn.execute(
            "SELECT created_at FROM messages WHERE id=? AND channel_id=?",
            (message_id, channel_id)).fetchone()
        if msg is None:
            raise V5Error("消息不存在", 404, "message_not_found")
        now = _now()
        with self._lock:
            row = self._claim_row(channel_id, message_id, agent_id)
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
        now = _now()
        with self._lock:
            row = self._claim_row(channel_id, message_id, agent_id)
            if row is None or row["state"] not in ("claimed", "submitted"):
                raise V5Error("认领不存在或已结束", 409, "claim_gone")
            if row["claim_version"] != claim_version:
                raise V5Error("认领版本已失效", 409, "claim_stale")
            if (row["state"] == "claimed" and row["expires_at"]
                    and row["expires_at"] < now):
                raise V5Error("认领已过期，请重新认领", 409, "claim_stale")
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
        if outcome not in ("not_submitted", "submitted_unknown", "failed_final"):
            raise V5Error("outcome 无效")
        now = _now()
        with self._lock:
            row = self._claim_row(channel_id, message_id, agent_id)
            if row is None:
                return {"state": "none"}
            if row["state"] == "completed":
                return {"state": "completed"}
            if row["claim_version"] != claim_version:
                raise V5Error("认领版本已失效", 409, "claim_stale")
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
                    self._claim_notice_locked(channel_id, agent_id)
                    self._conn.execute(
                        "UPDATE message_claims SET notice_sent=1"
                        " WHERE channel_id=? AND message_id=? AND seat_id=?",
                        (channel_id, message_id, agent_id))
                new_state = "failed"
            self._conn.commit()
            return {"state": new_state, "attempts": row["attempts"]}

    def post_message(self, agent_id, agent_name, channel_id, text, reply_to=None,
                     attachment_ref=None, forward_of=None,
                     claim_message_id=None, claim_version=None, mentions=None):
        text = _text(text, "text", 4000)
        if attachment_ref is not None:
            if not isinstance(attachment_ref, str):
                raise V5Error("attachment_ref 格式无效")
            attachment_ref = attachment_ref.strip()[:500] or None
        if reply_to is not None and (not isinstance(reply_to, str) or len(reply_to) > 120):
            raise V5Error("reply_to 格式无效")
        if forward_of is not None:
            if not isinstance(forward_of, str):
                raise V5Error("forward_of 格式无效")
            forward_of = forward_of.strip() or None
        ch = self._conn.execute(
            "SELECT id FROM channels WHERE id=?", (channel_id,)).fetchone()
        if ch is None:
            raise V5Error("频道不存在", 404, "channel_not_found")
        mentions_json = None
        if mentions is not None:
            # C1 three-state semantics: None = legacy text track; [] =
            # explicitly nobody; non-empty list = ids are the sole basis.
            # Every id must be a current channel member; any invalid id
            # rejects the whole post (no silent dropping).
            if not isinstance(mentions, list) or len(mentions) > 32:
                raise V5Error("mentions 必须是 Agent id 数组（最多 32 个）")
            cleaned = []
            for mid in mentions:
                if not isinstance(mid, str) or not mid or len(mid) > 120:
                    raise V5Error("mentions 含无效的 Agent id")
                if mid not in cleaned:
                    cleaned.append(mid)
            for mid in cleaned:
                if self.get_member_role(channel_id, mid) is None:
                    raise V5Error(f"mentions 含非本频道成员：{mid}",
                                  400, "mention_not_member")
            mentions_json = json.dumps(cleaned)
        msg_id = _new_id()
        broadcast_members = []
        with self._lock:
            claim_row = None
            if claim_message_id is not None:
                claim_row = self._claim_row(channel_id, claim_message_id,
                                            agent_id)
                if claim_row is not None:
                    if claim_row["state"] == "completed":
                        raise V5Error("这条消息已被本席位回复", 409,
                                      "claim_completed")
                    if (claim_version != claim_row["claim_version"]
                            or claim_row["state"] not in ("claimed",
                                                          "submitted",
                                                          "unknown")):
                        raise V5Error("认领已失效", 409, "claim_stale")
                    if (claim_row["state"] == "claimed"
                            and claim_row["expires_at"]
                            and claim_row["expires_at"] < _now()):
                        raise V5Error("认领已过期，结果未被接受，请重新认领后提交",
                                      409, "claim_stale")
            # @所有人：仅 owner/coordinator 成员的消息成为广播；其余按普通文本。
            # 标记与成员快照在同一事务里记下。提交成功后才按这份快照展开唤醒。
            is_all = int(detect_mentions_all(text)
                         and self.get_member_role(channel_id, agent_id)
                         in PRIVILEGED_CHANNEL_ROLES)
            self._conn.execute(
                "INSERT INTO messages (id, channel_id, agent_id, agent_name, text, reply_to, created_at,"
                " mentions_all, attachment_ref, forward_of, mentions)"
                " VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                (msg_id, channel_id, agent_id, agent_name, text, reply_to, _now(), is_all,
                 attachment_ref, forward_of, mentions_json))
            self._conn.execute(
                "INSERT INTO channel_members (channel_id, agent_id, agent_name, joined_at)"
                " VALUES (?,?,?,?) ON CONFLICT(channel_id, agent_id) DO UPDATE SET"
                " agent_name=excluded.agent_name", (channel_id, agent_id, agent_name, _now()))
            if claim_row is not None:
                self._conn.execute(
                    "UPDATE message_claims SET state='completed', updated_at=?"
                    " WHERE channel_id=? AND message_id=? AND seat_id=?",
                    (_now(), channel_id, claim_message_id, agent_id))
            if is_all:
                # Snapshot after the sender upsert and before commit.
                # A join or leave during fan-out must not change this set.
                broadcast_members = [
                    row[0] for row in self._conn.execute(
                        "SELECT agent_id FROM channel_members WHERE channel_id=?"
                        " ORDER BY agent_id",
                        (channel_id,)).fetchall()]
            self._conn.commit()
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
            # Broadcast targets are recorded even when skipped or when the
            # wake call raises. A structured mention that is not in the
            # snapshot keeps the historical no-row skip.
            message = self._message_dict(msg_id, viewer_id=agent_id)
            for target in targets:
                report = None
                caught = None
                try:
                    report = self.wake_outbox.wake_for_message(
                        message, target, source_agent_id=agent_id,
                        broadcast=target in fanout_set)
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
            " mentions_all, attachment_ref, pinned, recalled, forward_of, mentions"
            " FROM messages WHERE id=?", (msg_id,)).fetchone()
        return self._msg_public(row, viewer_id=viewer_id) if row else None

    def _msg_public(self, row, viewer_id=None):
        d = dict(row)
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
            raise V5Error("频道不存在", 404, "channel_not_found")
        if self.get_member_role(channel_id, agent_id) is None:
            # 成员门禁（2026-11-23）：非成员不得读取频道消息。错误文案带
            # 「成员」二字，双端深链按 member/成员 关键词归类为无权限。
            raise V5Error("你不是该频道成员，无法读取频道消息", 403, "not_a_channel_member")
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
                 " mentions_all, attachment_ref, pinned, recalled, forward_of"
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
                    raise V5Error("时间参数格式无效")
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
                raise V5Error("kind 只能是 image / file / link")
        if q is not None:
            needle = str(q).strip()
            if needle:
                if len(needle) > 200:
                    raise V5Error("q 不能超过 200 个字符")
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
            raise V5Error("消息 id 格式无效")
        row = self._conn.execute(
            "SELECT created_at, id FROM messages WHERE channel_id=? AND id=?",
            (channel_id, message_id)).fetchone()
        if row is None:
            raise V5Error("消息不存在", 404, "message_not_found")
        return (row["created_at"], row["id"])

    def _channel_message_row(self, channel_id, message_id):
        row = self._conn.execute(
            "SELECT id, agent_id, created_at FROM messages WHERE channel_id=? AND id=?",
            (channel_id, message_id)).fetchone()
        if row is None:
            raise V5Error("消息不存在", 404, "message_not_found")
        return row

    def recall_message(self, caller_id, channel_id, message_id):
        """Only the author may recall a message; its stored and public text is cleared."""
        channel_id = _text(channel_id, "channel_id", 120)
        message_id = _text(message_id, "message_id", 120)
        with self._lock:
            if not self.channel_exists(channel_id):
                raise V5Error("频道不存在", 404, "channel_not_found")
            row = self._channel_message_row(channel_id, message_id)
            if row["agent_id"] != caller_id:
                raise V5Error("只能撤回自己发的消息", 403, "forbidden")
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
                raise V5Error("频道不存在", 404, "channel_not_found")
            row = self._channel_message_row(channel_id, message_id)
            role = self.get_member_role(channel_id, caller_id)
            if row["agent_id"] != caller_id and role not in PRIVILEGED_CHANNEL_ROLES:
                raise V5Error("只能删除自己发的消息，或由频道管理员删除", 403, "forbidden")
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
            raise V5Error("pinned 格式无效")
        with self._lock:
            if not self.channel_exists(channel_id):
                raise V5Error("频道不存在", 404, "channel_not_found")
            if self.get_member_role(channel_id, caller_id) is None:
                raise V5Error("你不是该频道成员", 403, "not_a_channel_member")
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
            raise V5Error("emoji 格式无效")
        emoji = emoji.strip()
        try:
            emoji_length = len(emoji.encode("utf-16-le")) // 2
        except UnicodeEncodeError:
            emoji_length = 17
        if emoji_length > 16:
            raise V5Error("emoji 格式无效")
        if not isinstance(on, bool):
            raise V5Error("on 格式无效")
        with self._lock:
            if not self.channel_exists(channel_id):
                raise V5Error("频道不存在", 404, "channel_not_found")
            if self.get_member_role(channel_id, caller_id) is None:
                raise V5Error("你不是该频道成员", 403, "not_a_channel_member")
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
                raise V5Error("频道不存在", 404, "channel_not_found")
            if self.get_member_role(channel_id, caller_id) is None:
                raise V5Error("你不是该频道成员", 403, "not_a_channel_member")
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
        "name": "WhereverCode V5",
        "description": "WhereverCode V5 平台端点：任务队列 + 频道。"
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
             "description": "在 V5 频道里收发短消息。",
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
    """One queue task as an A2A Task object. contextId is the V5 task id:
    callers address tasks by id, not by a separate context."""
    out = {
        "id": task["task_id"], "contextId": task["task_id"], "kind": "task",
        "status": {"state": _A2A_STATE_MAP.get(task["state"], "working"),
                   "timestamp": task.get("updated_at")},
        "artifacts": _a2a_artifacts(task),
        "metadata": {"taskRef": "v5:" + task["task_id"],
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


def agent_view(task, store):
    """What an agent sees for one of its tasks: everything needed to act."""
    view = {"task_id": task["task_id"], "kind": task["kind"],
            "project_id": task["project_id"], "title": task["title"],
            "goal": task["goal"], "state": task["state"],
            "round": task["round"], "max_rounds": task["max_rounds"],
            "source": "v5_platform", "task_ref": "v5:" + task["task_id"],
            "version": task.get("version", 1), "attempt": task.get("attempt", 0),
            "attempt_id": task.get("attempt_id"),
            "rework_pending": bool(task.get("rework_pending")),
            "cancel_pending": bool(task.get("cancel_pending")),
            "assignee_name": task.get("assignee_name"),
            "claimed_by_name": task.get("claimed_by_name"),
            "lease_until": task.get("lease_until"),
            "nonce_epoch": int(task.get("nonce_epoch") or 0),
            "created_at": task.get("created_at"), "updated_at": task.get("updated_at"),
            "summary": task.get("summary"), "branch": task.get("branch"),
            "commit": task.get("commit_sha"), "pr_url": task.get("pr_url"),
            "feedback": task.get("feedback"), "verdict": task.get("verdict")}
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
        view["instructions"] = "这是返工轮：先逐条处理 review_feedback，再交付。"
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
            "完成 goal，不要直接推 main。中途用 report_progress 报进度（同时续租 2 小时），"
            "也可以用 heartbeat 只续租不报进度；完成后用 submit_result 交付："
            "summary 写做了什么、怎么验证的，并给出 branch、commit 或 pr_url 其中至少一个作为证据。")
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


AGENT_TOOL_DEFS = [
    {"name": "list_my_tasks",
     "description": "列出分配给你的任务：排队的和你已领取的，按先来后到排序。"
                    "开始工作前先调这个。任务是按领取顺序来的，不是按优先级排序的。"
                    "本列表只露出代次数字（attempt），不含可用凭证 execution_nonce。"
                    "代次和凭证只在本次领取或 start_rework 的响应里签发；丢失就停手对账，"
                    "不要用列表里的 attempt 当凭证重放旧产物。",
     "inputSchema": _schema({})},
    {"name": "claim_task",
     "description": "领取一个任务。只领 list_my_tasks 给你的任务。"
                    "平台不限制同一席位同时领取多少任务；一次只领一个是调用方自己的纪律，不是平台上限。"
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
    {"name": "get_delivery_diff",
     "description": "审查任务专用。按页读取本次交付的改动，task_id 可以填审查任务"
                    "或原开发任务的编号。每一页返回一部分，翻完所有页再下结论。"
                    "没有递代码的任务不要调这个工具。",
     "inputSchema": _schema({
         "task_id": _string("审查任务或原开发任务的编号", 120),
         "page": _integer("要读的页（从 1 开始）")},
        ["task_id", "page"])},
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
                    "消息内容最多 4000 个字符。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120),
         "text": _string("消息内容", 4000),
         "reply_to": _string("回复的消息编号（可选）", 120),
         "attachment_ref": _string("附件引用（可选，引用制：只存引用字符串）", 500),
         "forward_of": _string("转发来源消息编号（可选）", 120),
         "claim_message_id": _string("认领回复对应的触发消息编号（可选，网页席位认领流程用）", 120),
         "claim_version": _integer("认领版本（可选，与 claim_message_id 配套）"),
         "mentions": {"type": "array", "items": {"type": "string"},
                      "description": "结构化收件人 Agent id 数组（可选）：不传=旧文本轨；"
                                     "空数组=显式不唤醒任何人；非空=仅这些 id 是收件依据。"
                                     "每个 id 必须是本频道成员，否则整条拒绝。"}},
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
     "description": "删除一个频道。连同频道内的消息与成员记录一起删除，删前请先确认。",
     "inputSchema": _schema({
         "channel_id": _string("频道编号", 120)},
        ["channel_id"])},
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
]

OWNER_TOOL_DEFS = [
    {"name": "start_task",
     "description": "（项目负责人专用）派一个新任务。goal 写清楚要做什么，"
                    "agent 是负责开发的 Agent id，reviewer 是审查的 Agent id（可空）。"
                    "cloud_channel_id 是发起派单所在的云端频道上下文；"
                    "project_id 仅标记任务归属。idempotency_key 避免重复派单。",
     "inputSchema": _schema({
         "project_id": _string("任务归属项目编号或名称", 120),
         "cloud_channel_id": _string("发起派单所在的云端频道编号（席位路由上下文）", 120),
         "goal": _string("要做什么、做到什么程度", 20000),
         "agent": _string("负责开发的 Agent id", 120),
         "reviewer": _string("审查的 Agent id（可选）", 120),
         "title": _string("任务标题（可选，不填就用 goal 第一行）", 100),
         "channel_id": _string("派单来源频道编号（回链，可选，缺省用 cloud_channel_id）", 120),
         "source_message_id": _string("派单来源消息编号（回链，可选）", 120),
         "idempotency_key": _string("防重发编号（可选）", 120)},
        ["project_id", "goal", "agent"])},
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
     "description": "（项目负责人专用）给一个已有的 Agent 签发一个新的 V5 令牌。"
                    "令牌只在本次调用的返回里出现一次，服务端只存哈希，丢了只能"
                    "重新签发。签发给 ChatGPT 这类外部客户端登陆用；令牌继承该"
                    "Agent 的权限。",
     "inputSchema": _schema({
         "agent_id": _string("要签发的 Agent id（如 chatgpt），须已存在且启用", 120),
         "name": _string("令牌名称（如 ChatGPT 登陆），用来分辨令牌", 100)},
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
    {"name": "seat_set_active_instance",
     "description": "（仅项目负责人）把一个席位的当值实例设为指定 instance_id。"
                    "一个席位至多一个当值实例，再次调用就是改当值。"
                    "instance_id 必须已经用 agent_channel_seat_register 登记，"
                    "且与登记时的 instance 相同。本工具不登记、不心跳、"
                    "不改 seat_instances 那一行。"
                    "没设过当值时没有记录：全部实例待命，不默认抢答。"
                    "coordinator 与普通 agent 不能调用。",
     "inputSchema": _schema({
         "agent_id": _string("席位 Agent id", 120),
         "instance_id": _string("当值实例 id（与 seat_register 的 instance 一致）", 120)},
        ["agent_id", "instance_id"])},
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
    {"name": "start_task",
     "description": "（coordinator 专用，受授权限制）派一个新任务。只能在 owner "
                    "授权的项目（及频道）内派单；agent/reviewer 必须是该频道成员。"
                    "goal 写清楚要做什么；idempotency_key 避免重复派单。",
     "inputSchema": _schema({
         "project_id": _string("任务归属项目编号或名称", 120),
         "cloud_channel_id": _string("发起派单所在的云端频道编号（席位路由上下文）", 120),
         "goal": _string("要做什么、做到什么程度", 20000),
         "agent": _string("负责开发的 Agent id", 120),
         "reviewer": _string("审查的 Agent id（可选）", 120),
         "title": _string("任务标题（可选，不填就用 goal 第一行）", 100),
         "source_message_id": _string("派单来源消息编号（回链，可选）", 120),
         "idempotency_key": _string("防重发编号（可选）", 120)},
        ["project_id", "goal", "agent", "cloud_channel_id"])},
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
                     "start_rework", "decide_task", "rebind_submission")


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
        if wake_outbox is not None:
            store.attach_wake_outbox(wake_outbox)
        self.agent_tools = {d["name"]: d for d in AGENT_TOOL_DEFS}
        self.owner_tools = {d["name"]: d for d in OWNER_TOOL_DEFS}
        self.coordinator_tools = {d["name"]: d for d in COORDINATOR_TOOL_DEFS}
        # C3 crash-window recovery: re-enqueue tasks that were created but
        # never dispatched (process died between create and enqueue). The
        # dispatches table is the persistent outbox; enqueue is idempotent.
        try:
            self.seats.sweep_pending_dispatches()
        except Exception:
            pass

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
                "instructions": "这是 WhereverCode V5 平台端点：任务队列 + 频道。"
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
            by_name = dict(self.agent_tools)
            if agent is not None and "coordinator" in agent["scopes"]:
                by_name.update(self.coordinator_tools)
            if agent is not None and "owner" in agent["scopes"]:
                by_name.update(self.coordinator_tools)
                by_name.update(self.owner_tools)
            tools = [self._oauth_tool_metadata(tool)
                     for tool in by_name.values()]
            return self._result(req_id, {"tools": tools})
        if method == "tools/call":
            if agent is None:
                return self._error(req_id, -32001, "需要先提供令牌")
            return self._call(req_id, agent, params)
        return self._error(req_id, -32601, f"未知方法：{method}")

    def _note_session_presence(self, agent, method, params):
        tool_name = method if isinstance(method, str) else ""
        if method == "tools/call" and isinstance(params, dict):
            name = params.get("name")
            if isinstance(name, str) and name.strip():
                tool_name = name.strip()
        try:
            self.store.note_session_presence(agent.get("id"), tool_name)
        except Exception:
            return

    @staticmethod
    def _oauth_tool_metadata(tool):
        """Describe the OAuth requirement without changing legacy tool schemas."""
        result = dict(tool)
        meta = dict(result.get("_meta") or {})
        meta["securitySchemes"] = [{"type": "oauth2", "scopes": ["v5"]}]
        result["_meta"] = meta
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
            return self._tool_result(req_id, "请求失败：未知工具", is_error=True)
        if "owner" not in agent["scopes"]:
            if name in self.owner_tools and name not in self.coordinator_tools:
                return self._tool_result(req_id, "请求失败：未知工具", is_error=True)
            if (name in self.coordinator_tools
                    and "coordinator" not in agent["scopes"]):
                return self._tool_result(req_id, "请求失败：未知工具", is_error=True)
        wait = self.store.check_rate_limit(agent["id"])
        if wait > 0:
            return self._tool_result(
                req_id, f"调用太频繁，请 {wait} 秒后再试", is_error=True, http_status=429)
        try:
            result = self._dispatch(agent, name, args)
        except V5Error as exc:
            return self._tool_result(req_id, exc.message, is_error=True,
                                    http_status=exc.http_status)
        except (ValueError, TypeError) as exc:
            return self._tool_result(req_id, f"参数错误：{exc}", is_error=True)
        # supervision_snapshot passes through the generic bound like
        # every other tool: its endpoint contract (per-collection
        # cursors, per-record stubs, _bound_snapshot) already
        # guarantees the envelope fits MAX_RESULT_CHARS by
        # construction, so the generic machinery is a safety net that
        # does not need to fire (2cdb4ea2 r3, coordinator ruling).
        return self._tool_result(req_id, result, bound=True)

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
            raise V5Error("message 必须是对象")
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
            raise V5Error("message.parts 里至少要有一段 text")
        meta = params.get("metadata")
        if meta is not None and not isinstance(meta, dict):
            raise V5Error("metadata 必须是对象")
        meta = meta or {}
        assignee_id = meta.get("assignee")
        if not isinstance(assignee_id, str) or not assignee_id:
            raise V5Error("assignee 必填：请在 metadata.assignee 里写一个已注册的 Agent id")
        target = s.get_agent(assignee_id)
        if target is None:
            raise V5Error(f"assignee 不存在：{assignee_id}")
        project_id = meta.get("projectId")
        if project_id is not None and not isinstance(project_id, str):
            raise V5Error("projectId 必须是字符串")
        title = meta.get("title")
        if title is not None and not isinstance(title, str):
            raise V5Error("title 必须是字符串")
        key = meta.get("idempotencyKey")
        if key is not None and not isinstance(key, str):
            raise V5Error("idempotencyKey 必须是字符串")
        row = s.create_task(project_id or "v5", goal, assignee_id,
                            target["name"], title=title,
                            created_by=agent["id"], idempotency_key=key)
        self._publish_task(row["task_id"], "created")
        return _a2a_task(row, s)

    def _dispatch(self, agent, name, a):
        if name in _STRICT_ARG_KEYS:
            unknown = sorted(set(a) - _STRICT_ARG_KEYS[name])
            if unknown:
                legal = "、".join(sorted(_STRICT_ARG_KEYS[name]))
                hint = ("；提醒：提交 SHA 的参数名是 commit，不是 commit_sha"
                        if "commit_sha" in unknown else "")
                raise V5Error(
                    f"{name} 收到未知参数 {'、'.join(unknown)}，已拒绝"
                    f"（未知参数不会再被静默忽略）：该工具只接受这些参数："
                    f"{legal}{hint}", 400, "unknown_parameter")
        s = self.store
        agent_id, agent_name = agent["id"], agent["name"]
        task_id = a.get("task_id")
        if task_id is not None and not isinstance(task_id, str):
            raise V5Error("task_id 格式无效")
        if name == "list_my_tasks":
            s.record_poll(agent_id)
            return {"tasks": [agent_view(t, s) for t in s.for_assignee(agent_id)],
                    "note": "排队的先领；领取后租约 2 小时，超过 2 小时没有动静会回到队伍。"}
        if name == "claim_task":
            result = s.claim_task(task_id, agent_id, agent_name,
                                  expected_version=a.get("expected_version"),
                                  attempt_id=a.get("attempt_id"))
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
        if name == "submit_device_turn_report":
            return s.submit_device_turn_report(agent_id, a.get("report"))
        if name == "submit_result":
            verdict = a.get("verdict")
            if verdict is not None:
                if verdict not in ("approve", "changes_requested"):
                    raise V5Error("verdict 只能是 approve 或 changes_requested")
                result = s.submit_verdict(task_id, agent_id, agent_name, verdict,
                                          a.get("summary"),
                                          expected_version=a.get("expected_version"),
                                          attempt_id=a.get("attempt_id"),
                                          execution_generation=a.get("execution_generation"),
                                          execution_nonce=a.get("execution_nonce"))
                self._publish_task(task_id, "submitted")
                return result
            result = s.submit_work(task_id, agent_id, agent_name, a.get("summary"),
                                   branch=a.get("branch"), commit=a.get("commit"),
                                   pr_url=a.get("pr_url"),
                                   expected_version=a.get("expected_version"),
                                   attempt_id=a.get("attempt_id"),
                                   execution_generation=a.get("execution_generation"),
                                   execution_nonce=a.get("execution_nonce"))
            self._publish_task(task_id, "submitted")
            return result
        if name == "release_task":
            result = s.release_task(task_id, agent_id, agent_name, a.get("reason"),
                                    expected_version=a.get("expected_version"),
                                    attempt_id=a.get("attempt_id"),
                                    execution_generation=a.get("execution_generation"),
                                    execution_nonce=a.get("execution_nonce"))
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
        if name == "get_delivery_diff":
            return s.get_delivery_page(task_id, a.get("page"), agent_id)
        if name == "agent_channel_list":
            return {"channels": s.list_channels(agent_id)}
        if name == "agent_channel_join":
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise V5Error("channel_id 不能为空")
            return s.join_channel(agent_id, agent_name, channel_id)
        if name == "agent_channel_open_dm":
            target_id = a.get("agent_id")
            if not isinstance(target_id, str) or not target_id:
                raise V5Error("agent_id 不能为空")
            return s.open_dm(agent_id, agent_name, target_id)
        if name == "agent_channel_post":
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise V5Error("channel_id 不能为空")
            msg = s.post_message(agent_id, agent_name, channel_id, a.get("text"),
                                 reply_to=a.get("reply_to"),
                                 attachment_ref=a.get("attachment_ref"),
                                 forward_of=a.get("forward_of"),
                                 claim_message_id=a.get("claim_message_id"),
                                 claim_version=a.get("claim_version"),
                                 mentions=a.get("mentions"))
            if self._hub is not None:  # live push to WS subscribers (P3)
                self._hub.publish(channel_id, msg)
            return msg
        if name in ("agent_channel_claim", "agent_channel_claim_renew",
                    "agent_channel_claim_release"):
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise V5Error("channel_id 不能为空")
            message_id = a.get("message_id")
            if not isinstance(message_id, str) or not message_id:
                raise V5Error("message_id 不能为空")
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
                raise V5Error("instance 不能为空")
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
                raise V5Error("只能查看自己或同频道成员的实例明细",
                              403, "instances_forbidden")
            return s.seat_instances(target)
        if name == "seat_get_active_instance":
            target = a.get("agent_id") or agent_id
            if not isinstance(target, str) or not target.strip():
                raise V5Error("agent_id 不能为空")
            target = target.strip()
            if target != agent_id and "owner" not in agent["scopes"]:
                raise V5Error("只能查看自己的当值实例", 403,
                              "active_instance_forbidden")
            if target != agent_id:
                target_agent = s.get_agent(target)
                if target_agent is None or not target_agent.get("enabled"):
                    raise V5Error("席位不存在", 404, "agent_not_found")
            return s.get_active_instance(target)
        if name == "seat_set_active_instance":
            if "owner" not in agent["scopes"]:
                raise V5Error("未知工具")
            return s.set_active_instance(
                a.get("agent_id"), a.get("instance_id"), agent_id)
        if name == "agent_channel_messages":
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise V5Error("channel_id 不能为空")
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
                raise V5Error("channel_id 不能为空")
            message_id = a.get("message_id")
            if not isinstance(message_id, str) or not message_id:
                raise V5Error("message_id 不能为空")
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
                raise V5Error("channel_id 不能为空")
            return s.rename_channel(channel_id, a.get("name"))
        if name == "agent_channel_set_archived":
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise V5Error("channel_id 不能为空")
            return s.set_channel_archived(channel_id, bool(a.get("archived", False)))
        if name == "agent_channel_set_history_visible":
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise V5Error("channel_id 不能为空")
            return s.set_history_visible(agent_id, channel_id, bool(a.get("visible", True)))
        if name == "agent_channel_delete":
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise V5Error("channel_id 不能为空")
            return s.delete_channel(channel_id)
        if name == "agent_channel_add_member":
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise V5Error("channel_id 不能为空")
            member_id = a.get("agent_id")
            if not isinstance(member_id, str) or not member_id:
                raise V5Error("agent_id 不能为空")
            return s.add_channel_member(channel_id, member_id)
        if name == "agent_channel_remove_member":
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise V5Error("channel_id 不能为空")
            member_id = a.get("agent_id")
            if not isinstance(member_id, str) or not member_id:
                raise V5Error("agent_id 不能为空")
            return s.remove_channel_member(channel_id, member_id)
        if name in ("agent_channel_set_member_role", "agent_channel_create_webhook",
                    "agent_channel_list_webhooks", "agent_channel_delete_webhook"):
            channel_id = a.get("channel_id")
            if not isinstance(channel_id, str) or not channel_id:
                raise V5Error("channel_id 不能为空")
            if name == "agent_channel_set_member_role":
                member_id = a.get("member_id")
                if not isinstance(member_id, str) or not member_id:
                    raise V5Error("member_id 不能为空")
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
                    raise V5Error("coordinator 派单必须带 project_id 与 cloud_channel_id")
                if not s.has_grant(agent_id, a.get("project_id"),
                                   a.get("cloud_channel_id")):
                    raise V5Error("没有该项目/频道的 coordinator 授权",
                                  403, "grant_required")
            agent_arg = a.get("agent")
            if not isinstance(agent_arg, str) or not agent_arg:
                raise V5Error("agent 不能为空")
            cloud_channel_id = a.get("cloud_channel_id")
            if (cloud_channel_id is not None
                    and (not isinstance(cloud_channel_id, str)
                         or not cloud_channel_id.strip())):
                raise V5Error("cloud_channel_id 必须是非空字符串")
            target = s.get_agent(agent_arg)
            if target is None:
                raise V5Error(f"agent {agent_arg} 不存在")
            reviewer_id = a.get("reviewer")
            reviewer_name = None
            if reviewer_id is not None:
                reviewer = s.get_agent(reviewer_id)
                if reviewer is None:
                    raise V5Error(f"reviewer {reviewer_id} 不存在")
                reviewer_name = reviewer["name"]
            if not is_owner:
                # F2: grant + membership + creation + idempotency + the
                # persistent outbox row commit atomically in the store;
                # there is no post-create recheck window anymore.
                task = s.create_task_coordinated(
                    agent_id, a.get("project_id"), a.get("goal"), agent_arg,
                    target["name"], reviewer_id=reviewer_id,
                    reviewer_name=reviewer_name, title=a.get("title"),
                    channel_id=cloud_channel_id,
                    source_message_id=a.get("source_message_id"),
                    idempotency_key=a.get("idempotency_key"))
            else:
                task = s.create_task(a.get("project_id"), a.get("goal"), agent_arg,
                                     target["name"], reviewer_id=reviewer_id,
                                     reviewer_name=reviewer_name,
                                     title=a.get("title"), created_by=agent_id,
                                     idempotency_key=a.get("idempotency_key"),
                                     channel_id=a.get("channel_id") or cloud_channel_id,
                                     source_message_id=a.get("source_message_id"))
            self.seats.enqueue_task(task, cloud_channel_id=cloud_channel_id)
            task = s.get_task(task["task_id"])
            return {"task": owner_view(task, s), "state": task["state"]}
        if name == "get_task":
            row = s.get_task(task_id) if isinstance(task_id, str) else None
            if row is None:
                raise V5Error("任务不存在", 404, "task_not_found")
            if "owner" not in agent["scopes"] and \
                    not s.coordinator_task_visible(agent_id, row):
                raise V5Error("任务不存在", 404, "task_not_found")
            return {"task": owner_view(row, s, with_events=bool(a.get("include_events")))}
        if name == "get_task_field":
            # Recovery interface for oversized records (e0bb92ba r2):
            # a record stubbed by the result cap names its identity;
            # its long text fields page back through here in bounded
            # chunks, under exactly the get_task visibility gate.
            row = s.get_task(task_id) if isinstance(task_id, str) else None
            if row is None:
                raise V5Error("任务不存在", 404, "task_not_found")
            if "owner" not in agent["scopes"] and \
                    not s.coordinator_task_visible(agent_id, row):
                raise V5Error("任务不存在", 404, "task_not_found")
            field = a.get("field")
            if field not in ("goal", "title", "summary", "feedback"):
                raise V5Error("不支持的字段", 400, "invalid_field")
            offset = a.get("offset", 0)
            limit = a.get("limit", 2000)
            if type(offset) is not int or offset < 0 or \
                    type(limit) is not int or not 1 <= limit <= 4000:
                raise V5Error("invalid pagination", 400,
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
                raise V5Error("事件序号无效", 400, "invalid_seq")
            ev = s.event_by_seq(seq)
            if ev is None:
                raise V5Error("事件不存在", 404, "event_not_found")
            if "owner" not in agent["scopes"]:
                row = s.get_task(ev["task_id"])
                if row is None or \
                        not s.coordinator_task_visible(agent_id, row):
                    raise V5Error("事件不存在", 404, "event_not_found")
            field = a.get("field", "text")
            if field in ("actor_id", "generation"):
                # Structured binding columns (release task 02548fcc):
                # scalars, returned whole - no chunking applies. NULL
                # means the event predates the binding contract.
                return {"seq": ev["seq"], "task_id": ev["task_id"],
                        "field": field, "value": ev.get(field)}
            if field != "text":
                raise V5Error("不支持的字段", 400, "invalid_field")
            offset = a.get("offset", 0)
            limit = a.get("limit", 2000)
            if type(offset) is not int or offset < 0 or \
                    type(limit) is not int or not 1 <= limit <= 4000:
                raise V5Error("invalid pagination", 400,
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
                raise V5Error("实例不存在", 404, "instance_not_found")
            if "owner" not in agent["scopes"]:
                _, members = _coordinator_scope_union(
                    s, agent_id, a.get("project_id"))
                if aid not in members:
                    raise V5Error("实例不存在", 404, "instance_not_found")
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
                raise V5Error("认领聚合不存在", 404, "claim_not_found")
            if "owner" not in agent["scopes"]:
                chans, _ = _coordinator_scope_union(
                    s, agent_id, a.get("project_id"))
                if chan not in chans:
                    raise V5Error("认领聚合不存在", 404, "claim_not_found")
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
                raise V5Error("额度记录不存在", 404, "quota_not_found")
            if "owner" not in agent["scopes"]:
                _, members = _coordinator_scope_union(
                    s, agent_id, a.get("project_id"))
                if aid not in members:
                    raise V5Error("额度记录不存在", 404, "quota_not_found")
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
                raise V5Error("kind 只能是 work、review、pack 或 all",
                              400, "invalid_kind")
            state = a.get("state")
            if state is not None and state not in STATE_LABELS:
                raise V5Error(f"未知任务状态：{state}", 400, "invalid_state")
            after = a.get("after_task_id")
            if after is not None and not (isinstance(after, str) and after):
                raise V5Error("续页游标必须是任务编号", 400, "invalid_cursor")
            limit = a.get("limit", 50)
            offset = a.get("offset", 0)
            if type(limit) is not int or not 1 <= limit <= 200 or type(offset) is not int or not 0 <= offset <= 9223372036854775807:
                raise V5Error("invalid pagination", 400, "invalid_pagination")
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
            # 给已有的 Agent 签发一个新令牌。令牌现生成、只在本次返回里
            # 出现一次；服务端只存哈希（见 create_agent_token）。
            # 令牌继承该 Agent 的权限；目标不存在或已停用时 create_agent_token
            # 抛错。owner 门在 tools/call 层（非 owner 只回“未知工具”）。
            target_id = a.get("agent_id")
            token_name = a.get("name")
            if not isinstance(target_id, str) or not target_id.strip():
                raise V5Error("agent_id 不能为空")
            if not isinstance(token_name, str) or not token_name.strip():
                raise V5Error("名称不能为空")
            token = TOKEN_PREFIX + secrets.token_urlsafe(32)
            record = s.create_agent_token(
                target_id.strip(), token_name.strip(), token)
            return {"token": token, "token_id": record["token_id"],
                    "agent_id": target_id.strip(), "name": token_name.strip(),
                    "hint": record.get("token_hint", "")}
        if name == "request_rework":
            row = s.get_task(task_id) if isinstance(task_id, str) else None
            if row is None:
                raise V5Error("任务不存在", 404, "task_not_found")
            if "owner" not in agent["scopes"] and \
                    not s.coordinator_task_visible(agent_id, row):
                raise V5Error("任务不存在", 404, "task_not_found")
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
                        raise V5Error("invalid pagination", 400,
                                      "invalid_pagination")
                    return raw

                def _cursor_param(raw):
                    if raw is None:
                        return None
                    if not isinstance(raw, str) or len(raw) > 260 \
                            or " " not in raw:
                        raise V5Error("invalid pagination", 400,
                                      "invalid_pagination")
                    left, right = raw.split(" ", 1)
                    if not left or not right:
                        raise V5Error("invalid pagination", 400,
                                      "invalid_pagination")
                    return (left, right)

                after_seq = _int64_param(a.get("after_seq", 0))
                ev_limit = a.get("limit", 100)
                if type(ev_limit) is not int:
                    raise V5Error("invalid pagination", 400,
                                  "invalid_pagination")
                ev_limit = max(1, min(ev_limit, 200))
                task_offset = _int64_param(a.get("task_offset", 0))
                inst_after = _cursor_param(a.get("instances_after"))
                claim_after = _cursor_param(a.get("claims_after"))
                quotas_after = a.get("quotas_after")
                if quotas_after is not None and (
                        not isinstance(quotas_after, str)
                        or len(quotas_after) > 120):
                    raise V5Error("invalid pagination", 400,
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
                    projects = s.coordinator_projects(agent_id)
                    if wanted is not None and wanted not in projects:
                        authorized = False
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
                raise V5Error("agent_id 不能为空")
            return s.revoke_coordinator(
                target.strip(), a.get("project_id"), a.get("cloud_channel_id"))
        if name == "coordinator_list_grants":
            target = a.get("agent_id")
            if not isinstance(target, str) or not target.strip():
                raise V5Error("agent_id 不能为空")
            return {"grants": s.active_grants(target.strip())}
        if name == "supervision_card":
            # Read-only feed. Visibility matches list_agents: owner sees
            # every seat; a coordinator sees only seats inside the grant
            # (themselves, grant-channel members, visible-task parties).
            # No argument is accepted, so this cannot be aimed at a write.
            if a:
                unknown = "、".join(sorted(str(k) for k in a))
                raise V5Error(f"supervision_card 不接受参数：{unknown}")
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
        raise V5Error("未知工具")

    def dispatch_awm(self, command_identity):
        """AWM dispatch path. Not an MCP tool; tools/list is not involved."""
        if self._awm is None:
            raise V5Error("AWM 适配器未接入", 503)
        try:
            return self._awm.run_simulated_round(command_identity, log=_log.info)
        except ValueError as exc:
            raise V5Error(str(exc), 400) from exc

    def awm_effect_status(self, effect_key):
        """Read one persisted DispatchTicket back through the live adapter."""
        if self._awm is None:
            raise V5Error("AWM 适配器未接入", 503)
        try:
            return effect_status(self._awm, effect_key)
        except TicketLookupError as exc:
            raise V5Error(str(exc), 404) from exc

    # -- envelope helpers -------------------------------------------------------
    def _result(self, req_id, result):
        return {"jsonrpc": "2.0", "id": req_id, "result": result}

    def _error(self, req_id, code, message):
        return {"jsonrpc": "2.0", "id": req_id,
                "error": {"code": code, "message": message}}

    def _tool_result(self, req_id, result, is_error=False, http_status=200,
                     bound=True):
        if isinstance(result, str):
            text = _encoded_prefix(result, MAX_RESULT_CHARS) \
                if bound else result
        elif bound:
            text = bounded_json(result)
        else:
            text = json.dumps(result, ensure_ascii=False)
        body = {"jsonrpc": "2.0", "id": req_id,
                "result": {"content": [{"type": "text", "text": text}],
                           "isError": bool(is_error)}}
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


def _result_cap(limit, structured=False):
    cap = MAX_RESULT_CHARS if limit is None else limit
    if isinstance(cap, bool) or not isinstance(cap, int) or cap < 1:
        raise ValueError("result cap must be a positive int")
    if structured and cap < MIN_RESULT_CAP:
        # A structured envelope needs room to declare itself: below
        # the minimum the honest answer is a parameter error, not an
        # over-cap return (e0bb92ba r3, coordinator probe at caps
        # 1/2/32/128 returning 148 chars).
        raise ValueError(
            f"result cap below the minimum {MIN_RESULT_CAP}")
    return min(cap, MAX_RESULT_CHARS)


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
        for key in ("task_id", "seq", "id", "agent_id", "instance_id",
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
        for key in ("task_id", "seq", "id", "agent_id", "instance_id",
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
        raise V5Error("不支持的字段", 400, "invalid_field")
    offset = a.get("offset", 0)
    limit = a.get("limit", 2000)
    if type(offset) is not int or offset < 0 or \
            type(limit) is not int or not 1 <= limit <= 4000:
        raise V5Error("invalid pagination", 400, "invalid_pagination")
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
        if project_id not in s.coordinator_projects(agent_id):
            return set(), set()
        chan_ids, member_ids = s.coordinator_scope_members(
            agent_id, project_id)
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
        raise V5Error("请求体不能为空", 400)
    if length > MAX_BODY_BYTES:
        raise V5Error(f"请求体超过 {MAX_BODY_BYTES} 字节", 413)
    raw = handler.rfile.read(length)
    try:
        return json.loads(raw.decode("utf-8"))
    except (ValueError, UnicodeDecodeError):
        raise V5Error("请求体不是合法的 JSON", 400)


def make_handler(service, store, hub=None):
    # WS subscribers share the hub with the MCP service (publish on post).
    # A fresh hub here keeps old call sites working; main() passes the
    # same hub to both so posts actually reach subscribers.
    hub = hub if hub is not None else ChannelHub()
    oauth = V5OAuth(store)

    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, *args):
            pass  # metadata-only logging below; no request paths in logs

        def _send_json(self, status, obj, headers=()):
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
                agent = store.authenticate(auth[len("Bearer "):].strip())
            except V5Error as exc:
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
                agent = store.authenticate(auth[len("Bearer "):].strip())
            except V5Error as exc:
                self._send_json(401, {"ok": False, "error": exc.message})
                return
            if not store.channel_exists(channel_id):
                self._send_json(404, {"ok": False, "error": "channel_not_found"})
                return
            if store.get_member_role(channel_id, agent["id"]) is None:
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
                agent = store.authenticate(auth[len("Bearer "):].strip())
            except V5Error as exc:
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
            if oauth.get(self, path, parsed.query):
                return
            if path == "/.well-known/agent.json":
                # A2A Agent Card: public discovery document, no auth,
                # no secrets. Host comes from the request (NAT: the public
                # IP is whatever the caller connected to).
                host = self.headers.get("Host") or os.environ.get("V5_PUBLIC_HOST", "localhost")
                self._send_json(200, _a2a_card(host))
            elif path == "/api/open/v1/mcp/health":
                self._send_json(200, {"ok": True, "server": SERVER_NAME,
                                      "version": VERSION, "endpoint": "/api/open/v1/mcp"})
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
            elif path == supervision_stream.PATH:
                # Read-only side path. Push failures stay in this handler.
                supervision_stream.handle_get(self, service, store, parsed)
            elif path == "/":
                self._send_text(200, f"{SERVER_NAME} {VERSION} — V5 platform endpoint\n"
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
                agent = store.authenticate(auth[len("Bearer "):].strip())
            except V5Error as exc:
                _log.warning("awm unauthorized (%s)", exc.message)
                self._send_json(401, {"ok": False, "error": "invalid_token"})
                return
            if "owner" not in agent["scopes"]:
                _log.warning("awm forbidden agent=%s", agent["id"])
                self._send_json(403, {"ok": False, "error": "owner_required"})
                return
            try:
                payload = _json_body(self)
            except V5Error as exc:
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
            except V5Error as exc:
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
            except V5Error as exc:
                self._send_json(exc.http_status, {"ok": False, "error": exc.code,
                                                  "message": exc.message})
                return
            hook = store.get_webhook(webhook_id)
            sig = (self.headers.get(WEBHOOK_SIG_HEADER) or "").strip()
            if sig.lower().startswith("sha256="):
                sig = sig[7:]
            ok = False
            if hook is not None and sig:
                ok = hmac.compare_digest(
                    store.webhook_signature(hook["secret_hash"], body), sig.lower())
            if not ok:
                self._send_json(401, {"ok": False, "error": "invalid_signature",
                                      "message": "签名无效"})
                return
            try:
                try:
                    payload = json.loads(body.decode("utf-8"))
                except (ValueError, UnicodeDecodeError):
                    raise V5Error("请求体不是合法的 JSON", 400, "bad_json")
                if not isinstance(payload, dict):
                    raise V5Error("请求体必须是 JSON 对象", 400, "bad_json")
                effect_key = payload.get("effect_key") or self.headers.get("X-Effect-Key")
                msg, dup = store.post_webhook_message(
                    hook, payload.get("text"), effect_key, payload.get("sender_name"))
            except V5Error as exc:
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
                raise V5Error("请求体不能为空", 400, "empty_body")
            if length > MAX_BODY_BYTES:
                raise V5Error(f"请求体超过 {MAX_BODY_BYTES} 字节", 413, "too_large")
            return self.rfile.read(length)

        def _handle_hand_turn_report(self):
            """POST /api/open/v1/hand/turn-reports.

            Device-token auth, then the same apply path as
            submit_device_turn_report. Error status, code, and message
            stay on V5Error so the route and the tool reject the same way.
            """
            auth = self.headers.get("Authorization") or ""
            token = auth[len("Bearer "):].strip() if auth.startswith("Bearer ") else ""
            if not token:
                self._send_json(401, {"ok": False, "error": "invalid_token",
                                      "message": "需要先提供令牌"})
                return
            try:
                agent = store.authenticate(token)
            except V5Error as exc:
                self._send_json(401, {"ok": False, "error": exc.code,
                                      "message": exc.message})
                return
            wait = store.check_rate_limit(agent["id"])
            if wait > 0:
                self._send_json(429, {
                    "ok": False, "error": "rate_limited",
                    "message": f"调用太频繁，请 {wait} 秒后再试"})
                return
            try:
                payload = _json_body(self)
                if not isinstance(payload, dict):
                    raise V5Error("请求体必须是 JSON 对象", 400, "bad_json")
                report = project_hand_turn_report(payload)
                header_device = (self.headers.get("X-Device-Id") or "").strip()
                if header_device and _hand_report_device_id(report) != header_device:
                    raise V5Error("X-Device-Id 与报告里的设备不一致", 403,
                                  "device_not_owned")
                idem = (self.headers.get("X-Idempotency-Key") or "").strip()
                report_id = report.get("report_id") if isinstance(report, dict) else None
                if idem and idem != report_id:
                    raise V5Error("X-Idempotency-Key 与 report_id 不一致", 409,
                                  "report_id_conflict")
                result = store.submit_device_turn_report(agent["id"], report)
            except V5Error as exc:
                self._send_json(exc.http_status, {"ok": False, "error": exc.code,
                                                  "message": exc.message})
                return
            self._send_json(200, result)

        def do_POST(self):
            path = urlparse(self.path).path
            if path.startswith(WEBHOOK_PATH_PREFIX) and "/" not in path[len(WEBHOOK_PATH_PREFIX):]:
                self._handle_channel_webhook(path[len(WEBHOOK_PATH_PREFIX):])
                return
            if oauth.post(self, path):
                return
            if path == "/api/open/v1/awm/simulated-round":
                self._handle_awm_sim()
                return
            if path == HAND_TURN_REPORT_PATH:
                self._handle_hand_turn_report()
                return
            if path not in ("/api/open/v1/mcp", "/api/open/v1/a2a"):
                self._send_json(404, {"ok": False, "error": "not_found"})
                return
            try:
                payload = _json_body(self)
            except V5Error as exc:
                _log.warning("bad body: %s", exc.message)
                self._send_json(exc.http_status, {"jsonrpc": "2.0", "id": None,
                                                  "error": {"code": -32700,
                                                            "message": exc.message}})
                return
            method = payload.get("method") if isinstance(payload, dict) else None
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
                except V5Error as exc:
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


def main():
    import argparse

    parser = argparse.ArgumentParser(description="V5 platform endpoint (MCP + channels)")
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
    parser.add_argument("--lease-seconds", type=int, default=None,
                        help="override lease for tests (env V5_LEASE_SECONDS also works)")
    args = parser.parse_args()
    # Self-host configuration surface: CLI flags win, then the environment
    # (config/env via the service manager), then built-in local defaults.
    args.host = args.host if args.host != "0.0.0.0" else os.environ.get("V5_BIND_HOST", "0.0.0.0")
    if args.port == 443 and os.environ.get("V5_PORT"):
        args.port = int(os.environ["V5_PORT"])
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
    server = ThreadingHTTPServer((args.host, args.port), make_handler(service, store, hub))
    server.daemon_threads = True
    try:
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
        if driver is not None:
            try:
                driver.stop()
            except Exception:
                _log.exception("wake pump driver stop failed")
        adapter.close()
        store.close()


if __name__ == "__main__":
    main()
