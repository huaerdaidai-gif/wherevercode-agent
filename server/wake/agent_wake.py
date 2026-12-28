"""Universal agent wake engine (WO-AGENT-WAKE).

Agents are woken by a durable event, routed by exact agent id, and
delivered through a transport adapter. The built-in adapter is a webhook.
The default request is HMAC signed.
A seat can instead send only the wake ids and attach an opaque
header; that mode does not claim the receiver checks a signature.
A target may set daily_budget. Zero leaves that counter off. The
number is this engine's cap, not an outside balance.
``http_api``, ``hand``, ``cli``, ``message_bridge``, and ``poll_claim``
are reserved capability names. An adapter turns one on by calling
``register_transport``. That call does not change lease, dedup, budget,
unknown, or receipt code. MCP is not a wake transport.

HTTP success is only transport acceptance. The execution slot is
held only while the POST is in flight: once the transport outcome is
recorded, the slot is released and the event moves to ``pending``
(woken but not claimed). A ``pending`` event that gets no signed
receipt within PENDING_TIMEOUT_SECONDS is auto-abandoned and, for a
task wake below the resend cap, re-enqueued as a fresh attempt with
an exponential backoff; past the cap it is abandoned without resend.
The same idempotency key is not sent again within one attempt, and
duplicate prevention for the work itself stays at atomic task
claiming. Nothing in this module names a vendor.

``pump`` moves through idle, running, and stopped. A crash while
running reopens this wake file only: leased rows become unknown and
are not sent again. ``daily_budget`` is a local cap, never a verified
balance. The signed payload uses HMAC. An opaque header is a separate
mode and is never attached to the same request.

The platform core (platform / seats) is intentionally not
imported. Wire-up is the caller's job: ingest_* for tasks and
messages, as_awm_push_sender() for the existing AWM push path.
"""

from __future__ import annotations

import hashlib
import hmac
import json
import logging
import os
import re
import secrets
import sqlite3
import threading
import time
import urllib.error
import urllib.request
from typing import Callable, Optional

_log = logging.getLogger("wake.agent_wake")

SCHEMA = 6
EVENT_KINDS = ("dispatch", "mention", "review", "rework")
# The slot is delivery-only: it is held while the POST is in flight
# (state "leased") and released the moment the transport outcome is
# recorded. "pending" means transport done, slot free, awaiting a
# signed receipt. "transport_accepted" and "unknown" are legacy
# states no longer produced by _record_transport; rows written
# before this change drain through lease expiry.
HELD_STATES = ("leased",)
TERMINAL_STATES = ("completed", "not_started", "abandoned", "lease_expired")
# Capability catalog. Names are delivery modes, not products.
# built_in means the engine already has a sender. Everything else stays
# closed until some adapter calls register_transport. live_default is
# always false: registration never arms an outside trigger.
TRANSPORT_CAPABILITIES = (
    {
        "name": "webhook",
        "family": "http_webhook",
        "built_in": True,
        "summary": "HTTPS POST. A 2xx is transport acceptance, not an execution receipt.",
    },
    {
        "name": "http_api",
        "family": "http_api",
        "built_in": False,
        "summary": "Outbound HTTP API. Same lease, dedup, budget, unknown, and receipt rules.",
    },
    {
        "name": "hand",
        "family": "device_hand",
        "built_in": False,
        "summary": "Device hand. Name reserved until an adapter registers.",
    },
    {
        "name": "cli",
        "family": "device_cli",
        "built_in": False,
        "summary": "Device CLI. Name reserved until an adapter registers.",
    },
    {
        "name": "message_bridge",
        "family": "message_bridge",
        "built_in": False,
        "summary": "Message bridge. Name reserved until an adapter registers.",
    },
    {
        "name": "poll_claim",
        "family": "poll_claim",
        "built_in": False,
        "summary": "Target polls and claims. Name reserved until an adapter registers.",
    },
)
RESERVED_TRANSPORTS = tuple(
    row["name"] for row in TRANSPORT_CAPABILITIES if not row["built_in"]
)
# Inbound channel webhooks and our own wake echoes must not wake anyone.
# MCP is a poll/tool channel, not a push wake.
SILENT_SOURCE_PREFIXES = ("webhook:", "wake:", "mcp:")

_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._:-]{0,119}$")
_FENCE_RE = re.compile(r"```.*?(?:```|\Z)|`[^`\n]*`", re.S)
_QUOTE_ATTR_RE = re.compile(
    r"^(?:On .+ wrote:|.+写道[:：]|引用[:：]|Quoted message:|转发自[:：])"
)
_EFFECT_KEY_RE = re.compile(r"^[A-Za-z0-9._:-]{1,200}$")
_HTTP_URL_RE = re.compile(r"^https?://")
_HEADER_NAME_RE = re.compile(r"^[A-Za-z0-9-]{1,64}$")
_BLOCKED_HEADER_NAMES = frozenset((
    "content-type", "x-webhook-signature", "x-webhook-timestamp", "x-webhook-event",
))
_MINIMAL_FIELDS = frozenset(("event_id", "channel_id", "message_id", "task_id",
                             "target_id"))
_PROFILE_FIELDS = frozenset((
    "payload_mode", "auth_mode", "header_name", "header_value",
    "rate_limit", "window_seconds", "daily_budget", "budget_window_seconds",
    "structured_mentions", "allowlist",
))

DEFAULT_TIMEOUT_SECONDS = 120.0
# No signed receipt within this long releases the execution slot.
DEFAULT_SLOT_LEASE_SECONDS = 30 * 60
# A pending wake (transport done, no receipt yet) is given this long
# before the engine auto-abandons it and resends. The timeout doubles
# per resend attempt, so a seat that never answers is nudged at
# 150s, 300s, 600s and then abandoned at 1200s instead of being
# re-pinged forever.
PENDING_TIMEOUT_SECONDS = 150.0
PENDING_MAX_RESENDS = 3
PENDING_BACKOFF_BASE = 2.0
RECEIPT_WINDOW_SECONDS = 300.0
MAX_PAYLOAD_BYTES = 8000
MAX_RECEIPT_BYTES = 8192

PLATFORM_HOOKS = (
    {
        "site": "Store.create_task",
        "call": "ingest_task",
        "wakes": True,
        "when": "after the platform transaction commits, and only when this call inserted a new task",
    },
    {
        "site": "Store.post_message",
        "call": "ingest_channel_message",
        "wakes": True,
        "when": "after the message transaction commits",
    },
    {
        "site": "Store.post_webhook_message",
        "call": None,
        "wakes": False,
        "reason": "inbound channel webhook writes a message and must not execute an agent",
    },
    {
        "site": "MCPService.handle",
        "call": None,
        "wakes": False,
        "reason": "MCP is not an active wake protocol",
    },
    {
        "site": "PlatformAdapter.push_sender",
        "call": "as_awm_push_sender",
        "wakes": True,
        "when": "AWM outbox handoff; same effect_key dedupes with ingest_task",
    },
    {
        "site": "SeatRegistry.enqueue_task",
        "call": None,
        "wakes": False,
        "reason": "app_seat_dispatches is the seat outbox; a webhook wake must not also be enqueued",
    },
    {
        "site": "SeatRegistry.sweep_pending_dispatches",
        "call": None,
        "wakes": False,
        "reason": "startup sweep only redelivers the seat outbox",
    },
    {
        "site": "Store.request_rework",
        "call": None,
        "wakes": False,
        "reason": "rework_pending is a flag, not a new round and not a wake",
    },
)


class WakeError(Exception):
    """Base error. Fail closed: callers do not retry blindly."""


class WakeAuthError(WakeError):
    pass


class WakeRouteError(WakeError):
    pass


class WakeConfigError(WakeError):
    pass


class WakeStateError(WakeError):
    pass


HttpPoster = Callable[[str, bytes, dict], tuple]


def sign_webhook(secret: str, timestamp: str, body: bytes) -> str:
    mac = hmac.new(
        secret.encode("utf-8"),
        timestamp.encode("ascii") + b"." + body,
        hashlib.sha256,
    )
    return "sha256=" + mac.hexdigest()


def verify_webhook(secret: str, timestamp: str, body: bytes, signature: str,
                   now: Optional[float] = None,
                   window: float = RECEIPT_WINDOW_SECONDS) -> None:
    if not isinstance(timestamp, str) or not timestamp.isdigit():
        raise WakeAuthError("timestamp invalid")
    ts = int(timestamp)
    current = time.time() if now is None else float(now)
    if abs(current - ts) > window:
        raise WakeAuthError("timestamp outside window")
    expected = sign_webhook(secret, timestamp, body)
    if not isinstance(signature, str) or len(signature) != len(expected):
        raise WakeAuthError("signature mismatch")
    if not hmac.compare_digest(expected, signature.strip().lower()):
        raise WakeAuthError("signature mismatch")


def strip_untrusted_text(text: str) -> str:
    """Drop code and quote lines so a mention inside them cannot wake."""
    if not isinstance(text, str) or not text:
        return ""
    stripped = _FENCE_RE.sub(" ", text)
    kept = []
    for line in stripped.splitlines():
        probe = line.lstrip()
        if probe.startswith(">"):
            continue
        if _QUOTE_ATTR_RE.match(probe):
            continue
        kept.append(line)
    return "\n".join(kept)


def _mention_pattern(agent_id: str) -> re.Pattern:
    return re.compile(
        r"(?<![A-Za-z0-9_.+\-/@])@"
        + re.escape(agent_id)
        + r"(?![A-Za-z0-9._:-])"
    )


def directed_mentions(text: str, agent_ids) -> list:
    visible = strip_untrusted_text(text)
    found = []
    for agent_id in sorted(set(agent_ids)):
        if _mention_pattern(agent_id).search(visible):
            found.append(agent_id)
    return found


def _check_id(value: str, field: str) -> str:
    if not isinstance(value, str) or not _ID_RE.fullmatch(value):
        raise WakeRouteError(f"{field} must be an exact agent id token")
    return value


_WAKE_ID_FIELDS = {
    "agent_id", "source_agent_id", "target_agent_id", "assignee_id",
    "reviewer_id", "created_by", "target_id", "mentions",
}


def _rewrite_wake_identity(value, old_id, new_id, field=None):
    if isinstance(value, dict):
        return {key: _rewrite_wake_identity(item, old_id, new_id, key)
                for key, item in value.items()}
    if isinstance(value, list):
        if field == "mentions":
            return [new_id if item == old_id else item for item in value]
        return [_rewrite_wake_identity(item, old_id, new_id, field) for item in value]
    if isinstance(value, str) and field in _WAKE_ID_FIELDS and value == old_id:
        return new_id
    return value


def _rewrite_wake_key(key, old_id, new_id):
    key = key.replace(f":{old_id}:", f":{new_id}:")
    if key.endswith(f":{old_id}"):
        key = key[:-len(old_id)] + new_id
    if key.startswith(f"{old_id}:"):
        key = new_id + key[len(old_id):]
    return key


def _refuse_platform_db(path: str) -> None:
    if os.path.basename(os.path.realpath(path)) == "v5.db":
        raise WakeConfigError("refusing platform database")


def _webhook_host(url: str) -> str:
    rest = url.split("://", 1)[1]
    return rest.split("/", 1)[0].split("@")[-1].split(":")[0].lower()


def _placeholder_host(url: str) -> bool:
    host = _webhook_host(url)
    return host == "example.invalid" or host.endswith(".invalid")


def _check_webhook_url(url: str) -> str:
    if not isinstance(url, str) or not _HTTP_URL_RE.match(url):
        raise WakeConfigError("webhook_url must be http(s)")
    if len(url) > 2000 or " " in url:
        raise WakeConfigError("webhook_url invalid")
    # userinfo would embed a credential in the target URL
    rest = url.split("://", 1)[1]
    hostport = rest.split("/", 1)[0]
    if "@" in hostport or not hostport:
        raise WakeConfigError("webhook_url must not carry userinfo")
    return url


def _canonical(payload: dict) -> bytes:
    raw = json.dumps(payload, ensure_ascii=False, sort_keys=True,
                     separators=(",", ":")).encode("utf-8")
    if len(raw) > MAX_PAYLOAD_BYTES:
        raise WakeError("payload too large")
    return raw


def _scrub_payload(payload: Optional[dict]) -> dict:
    if payload is None:
        return {}
    if not isinstance(payload, dict):
        raise WakeError("payload must be an object")
    clean = {}
    for key, value in payload.items():
        if not isinstance(key, str) or key.lower() in ("secret", "token", "password", "authorization"):
            continue
        if isinstance(value, (str, int, float, bool)) or value is None:
            clean[key] = value
        elif isinstance(value, list) and all(isinstance(x, str) for x in value):
            clean[key] = list(value)
        else:
            raise WakeError("payload values must be scalars or string lists")
    _canonical(clean)
    return clean


def _minimal_body(event: dict) -> dict:
    """Ids only. Message text, titles, and credentials are not copied."""
    payload = event.get("payload")
    if isinstance(payload, str):
        payload = json.loads(payload)
    if not isinstance(payload, dict):
        payload = {}
    body = {
        "event_id": event["event_id"],
        "target_id": event["target_agent_id"],
    }
    channel_id = payload.get("channel_id")
    if isinstance(channel_id, str) and channel_id:
        body["channel_id"] = channel_id
    if event.get("kind") == "mention":
        message_id = payload.get("message_id")
        if not isinstance(message_id, str) or not message_id:
            raise WakeError("minimal payload missing message_id")
        body["message_id"] = message_id
    else:
        task_id = payload.get("task_id")
        if not isinstance(task_id, str) or not task_id:
            raise WakeError("minimal payload missing task_id")
        body["task_id"] = task_id
    if set(body) - _MINIMAL_FIELDS:
        raise WakeError("minimal payload expanded")
    return body


def _clean_profile(update: dict, prior: Optional[dict]) -> dict:
    if not isinstance(update, dict):
        raise WakeConfigError("profile must be an object")
    unknown = set(update) - _PROFILE_FIELDS
    if unknown:
        raise WakeConfigError("profile field not allowed")
    merged = dict(prior or {})
    merged.update(update)
    payload_mode = merged.get("payload_mode", "signed")
    auth_mode = merged.get("auth_mode", "hmac")
    if payload_mode not in ("signed", "minimal"):
        raise WakeConfigError("payload_mode invalid")
    if auth_mode not in ("hmac", "opaque_header"):
        raise WakeConfigError("auth_mode invalid")
    name = merged.get("header_name")
    value = merged.get("header_value")
    if name is not None:
        if not isinstance(name, str) or not _HEADER_NAME_RE.fullmatch(name):
            raise WakeConfigError("header name invalid")
        if name.lower() in _BLOCKED_HEADER_NAMES:
            raise WakeConfigError("header name collides with transport headers")
    if value is not None:
        if (not isinstance(value, str) or not value or len(value) > 500
                or "\n" in value or "\r" in value):
            raise WakeConfigError("header value invalid")
    rate = merged.get("rate_limit", 0)
    window = merged.get("window_seconds", 60)
    daily = merged.get("daily_budget", 0)
    budget_window = merged.get("budget_window_seconds", 86400)
    if isinstance(rate, bool) or not isinstance(rate, int) or rate < 0 or rate > 1000:
        raise WakeConfigError("rate_limit invalid")
    if isinstance(window, bool) or not isinstance(window, int) or window < 1 or window > 86400:
        raise WakeConfigError("window_seconds invalid")
    if isinstance(daily, bool) or not isinstance(daily, int) or daily < 0 or daily > 100000:
        raise WakeConfigError("daily_budget invalid")
    if (isinstance(budget_window, bool) or not isinstance(budget_window, int)
            or budget_window < 1 or budget_window > 604800):
        raise WakeConfigError("budget_window_seconds invalid")
    if auth_mode == "hmac":
        if payload_mode != "signed":
            raise WakeConfigError("hmac auth is only the signed payload")
        if name is not None or value is not None:
            raise WakeConfigError("hmac auth does not take an opaque header")
    elif payload_mode != "minimal":
        raise WakeConfigError("opaque header does not use the signature payload")
    raw_structured = merged.get("structured_mentions", False)
    if not isinstance(raw_structured, bool):
        raise WakeConfigError("structured_mentions must be bool")
    allow = merged.get("allowlist", [])
    if not isinstance(allow, list) or any(not isinstance(item, str) for item in allow):
        raise WakeConfigError("allowlist invalid")
    allow = [_check_id(item, "allowlist") for item in allow]
    return {
        "payload_mode": payload_mode,
        "auth_mode": auth_mode,
        "header_name": name,
        "header_value": value,
        "rate_limit": rate,
        "window_seconds": window,
        "daily_budget": daily,
        "budget_window_seconds": budget_window,
        "structured_mentions": raw_structured,
        "allowlist": allow,
    }


def _mixed_auth(profile: dict) -> bool:
    """Signed HMAC and an opaque header must never share one request."""
    payload_mode = profile.get("payload_mode", "signed")
    auth_mode = profile.get("auth_mode", "hmac")
    has_header = bool(profile.get("header_name") or profile.get("header_value"))
    if auth_mode == "hmac" and (payload_mode == "minimal" or has_header):
        return True
    if auth_mode == "opaque_header" and payload_mode not in ("minimal",):
        return True
    if payload_mode != "minimal" and has_header:
        return True
    if payload_mode == "minimal" and auth_mode == "hmac":
        return True
    return False


def _public_profile(profile: dict) -> dict:
    """Operator view. The header value stays in the wake store."""
    return {
        "payload_mode": profile.get("payload_mode", "signed"),
        "auth_mode": profile.get("auth_mode", "hmac"),
        "structured_mentions": bool(profile.get("structured_mentions", False)),
        "rate_limit": int(profile.get("rate_limit") or 0),
        "window_seconds": int(profile.get("window_seconds") or 60),
        "daily_budget": int(profile.get("daily_budget") or 0),
        "budget_window_seconds": int(profile.get("budget_window_seconds") or 86400),
        "allowlist": list(profile.get("allowlist") or []),
        "auth_header_name": profile.get("header_name"),
        "auth_header_set": bool(profile.get("header_value")),
        # A configured cap is not an outside balance, whatever the number is.
        "budget_is_verified_balance": False,
    }


class WebhookTransport:
    """HTTP POST. A 2xx here is not an execution receipt.

    The default body is HMAC signed. ``payload_mode=minimal`` sends only
    wake ids and, when asked, one opaque header. It does not add a
    signature header, because this mode is for receivers whose signature
    support is not established.
    """

    transport_id = "webhook"

    def __init__(self, poster: Optional[HttpPoster] = None, timeout: float = 5.0):
        self._poster = poster
        self._timeout = timeout

    def send(self, url: str, secret: str, event: dict, now: float,
             profile: Optional[dict] = None) -> dict:
        profile = profile or {}
        if _mixed_auth(profile):
            return {"http_status": None, "error": "auth_mode_mismatch"}
        if profile.get("payload_mode") == "minimal":
            try:
                body = _canonical(_minimal_body(event))
            except (WakeError, json.JSONDecodeError):
                return {"http_status": None, "error": "minimal_payload"}
            name = profile.get("header_name")
            value = profile.get("header_value")
            if profile.get("auth_mode") != "opaque_header" or not name or not value:
                return {"http_status": None, "error": "trigger_auth_unset"}
            headers = {"Content-Type": "application/json", name: value}
        else:
            body_obj = {
                "schema": SCHEMA,
                "event_id": event["event_id"],
                "kind": event["kind"],
                "target_agent_id": event["target_agent_id"],
                "source_agent_id": event["source_agent_id"],
                "source_ref": event["source_ref"],
                "cursor": event["seq"],
                "created_at": event["created_at"],
                "assignee_id": event["target_agent_id"],
                "payload": json.loads(event["payload"]),
            }
            body = _canonical(body_obj)
            timestamp = str(int(now))
            signature = sign_webhook(secret, timestamp, body)
            headers = {
                "Content-Type": "application/json",
                "X-Webhook-Timestamp": timestamp,
                "X-Webhook-Signature": signature,
                "X-Webhook-Event": event["kind"],
            }
        try:
            if self._poster is not None:
                status, _resp = self._poster(url, body, headers)
            else:
                status = _urllib_post(url, body, headers, self._timeout)
        except Exception as exc:
            return {"http_status": None, "error": type(exc).__name__}
        try:
            status_i = int(status)
        except (TypeError, ValueError):
            return {"http_status": None, "error": "bad_status"}
        return {"http_status": status_i, "error": None}


def _urllib_post(url: str, body: bytes, headers: dict, timeout: float) -> int:
    req = urllib.request.Request(url, data=body, headers=headers, method="POST")
    import os as _os
    _proxy = _os.environ.get("WAKE_HTTPS_PROXY", "http://127.0.0.1:18080")
    _opener = urllib.request.build_opener(
        urllib.request.ProxyHandler({"https": _proxy, "http": _proxy}))
    try:
        with _opener.open(req, timeout=timeout) as resp:
            return int(resp.status)
    except urllib.error.HTTPError as exc:
        return int(exc.code)
    except urllib.error.URLError as exc:
        # Only a refused proxy connection proves the request was never
        # sent; timeouts/TLS/read errors are unknown-outcome and must
        # not re-POST (duplicate wake). Those propagate to retry/dedup.
        if not isinstance(exc.reason, ConnectionRefusedError):
            raise
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                return int(resp.status)
        except urllib.error.HTTPError as exc2:
            return int(exc2.code)


def _task_row_to_ingest(task, task_id, target_agent_id, kind,
                        source_agent_id, payload):
    """Map a platform task dict onto ingest_task's keyword contract.

    The outbox passes the row as ``task=``. Platform kind ``work`` is a
    dispatch wake. Explicit keyword arguments win over the row.
    """
    if not isinstance(task, dict):
        raise WakeRouteError("task must be an object")
    if task_id is None:
        task_id = task.get("task_id")
    if target_agent_id is None:
        target_agent_id = task.get("assignee_id") or task.get("target_agent_id")
    if kind is None:
        raw = task.get("kind")
        if raw in ("dispatch", "review", "rework"):
            kind = raw
        elif raw in ("work", None):
            kind = "dispatch"
        else:
            raise WakeRouteError("task kind must be dispatch, review, or rework")
    if source_agent_id == "system":
        created_by = task.get("created_by")
        if isinstance(created_by, str) and _ID_RE.fullmatch(created_by):
            source_agent_id = created_by
    if payload is None:
        payload = {}
        if isinstance(task_id, str):
            payload["task_id"] = task_id
        if isinstance(target_agent_id, str):
            payload["assignee_id"] = target_agent_id
        title = task.get("title")
        if isinstance(title, str) and title:
            payload["title"] = title[:200]
        project_id = task.get("project_id")
        if isinstance(project_id, str) and project_id:
            payload["project_id"] = project_id[:200]
    return task_id, target_agent_id, kind, source_agent_id, payload


class AgentWakeEngine:
    """Durable queue, exact routing, slots, receipts. One SQLite file."""

    def __init__(self, path: str, timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
                 transport: Optional[WebhookTransport] = None,
                 now: Optional[float] = None,
                 slot_lease_seconds: float = DEFAULT_SLOT_LEASE_SECONDS,
                 task_still_assigned=None):
        # Optional probe (task_id, agent_id) -> bool, consulted before
        # a pending-timeout resend. A wake whose task was reassigned,
        # cancelled, or finished while pending must be abandoned, not
        # resent: the seat can never claim it, so every resend burns
        # a fresh session for nothing (2026-12-08 evidence:
        # reassign two minutes after delivery, three resends).
        self._task_still_assigned = task_still_assigned
        path = os.fspath(path)
        _refuse_platform_db(path)
        parent = os.path.dirname(path)
        if parent:
            os.makedirs(parent, mode=0o700, exist_ok=True)
        self._path = path
        self._timeout = float(timeout_seconds)
        self._slot_lease = float(slot_lease_seconds)
        if self._slot_lease <= 0:
            raise WakeConfigError("slot_lease_seconds invalid")
        self._transport = transport or WebhookTransport()
        self._extra_transports = {}
        self._lock = threading.RLock()
        self._pumps_in_flight = 0
        self._recovered_unknown = 0
        self._enqueue_listeners = []
        self._secure_store_files()
        old_umask = os.umask(0o077)
        try:
            self._conn = sqlite3.connect(
                path, isolation_level=None, check_same_thread=False)
        finally:
            os.umask(old_umask)
        try:
            self._secure_store_files()
            self._conn.row_factory = sqlite3.Row
            self._conn.execute("PRAGMA journal_mode=WAL")
            self._secure_store_files()
            self._conn.execute("PRAGMA synchronous=FULL")
            self._conn.execute("PRAGMA foreign_keys=ON")
            self._migrate()
            self._secure_store_files()
            self._recover(time.time() if now is None else float(now))
        except Exception:
            self._conn.close()
            raise

    # -- durability -------------------------------------------------------

    def _fsync(self) -> None:
        for suffix in ("", "-wal"):
            try:
                fd = os.open(self._path + suffix, os.O_RDWR)
            except OSError:
                continue
            try:
                os.fsync(fd)
            finally:
                os.close(fd)

    def _begin(self) -> None:
        self._conn.execute("BEGIN IMMEDIATE")

    def _commit(self) -> None:
        try:
            self._conn.commit()
        except sqlite3.Error:
            self._conn.rollback()
            raise
        self._fsync()

    def _migrate(self) -> None:
        self._begin()
        try:
            self._conn.executescript(_SCHEMA)
            row = self._conn.execute("SELECT v FROM meta WHERE k='schema'").fetchone()
            if row is None:
                self._conn.execute(
                    "INSERT INTO meta (k, v) VALUES ('schema', ?)", (str(SCHEMA),))
            else:
                version = int(row["v"])
                if version == 1:
                    cols = {item["name"] for item in self._conn.execute("PRAGMA table_info(agents)")}
                    if "trigger_authorized" not in cols:
                        self._conn.execute(
                            "ALTER TABLE agents ADD COLUMN trigger_authorized "
                            "INTEGER NOT NULL DEFAULT 1")
                    version = 2
                if version < SCHEMA:
                    cols = {item["name"] for item in self._conn.execute("PRAGMA table_info(agents)")}
                    if "slot_lease_seconds" not in cols:
                        self._conn.execute(
                            "ALTER TABLE agents ADD COLUMN slot_lease_seconds "
                            "REAL NOT NULL DEFAULT " + str(int(DEFAULT_SLOT_LEASE_SECONDS)))
                    if version < 5:
                        # r5: claim_resolutions key becomes
                        # (task_id, agent_id, claim_attempt) so a second
                        # claim's intent is not swallowed by INSERT OR
                        # IGNORE, and the retry keeps its own cutoff.
                        # Rebuild the table (it is new in schema 4 and
                        # not yet deployed, so no production rows exist).
                        res_cols = {item["name"] for item in self._conn.execute(
                            "PRAGMA table_info(claim_resolutions)")}
                        if res_cols and "claim_attempt" not in res_cols:
                            self._conn.execute(
                                "ALTER TABLE claim_resolutions"
                                " RENAME TO claim_resolutions_old")
                            self._conn.execute(
                                "CREATE TABLE claim_resolutions ("
                                "task_id TEXT NOT NULL,"
                                " agent_id TEXT NOT NULL,"
                                " claim_attempt INTEGER NOT NULL DEFAULT 0,"
                                " created_at REAL NOT NULL,"
                                " before_cutoff REAL,"
                                " attempts INTEGER NOT NULL DEFAULT 0,"
                                " last_error TEXT,"
                                " PRIMARY KEY (task_id, agent_id, claim_attempt))")
                            self._conn.execute(
                                "INSERT INTO claim_resolutions"
                                " (task_id, agent_id, claim_attempt, created_at,"
                                " attempts, last_error)"
                                " SELECT task_id, agent_id, 0, created_at,"
                                " attempts, last_error"
                                " FROM claim_resolutions_old")
                            self._conn.execute(
                                "DROP TABLE claim_resolutions_old")
                    self._conn.execute(
                        "UPDATE meta SET v=? WHERE k='schema'", (str(SCHEMA),))
                elif version != SCHEMA:
                    raise WakeError(f"unsupported wake schema {row['v']}")
            self._commit()
        except Exception:
            self._conn.rollback()
            raise

    def _recover(self, now: float) -> None:
        """A crash mid-HTTP leaves the outcome unknown. Never resend it."""
        self._begin()
        try:
            leased = self._conn.execute(
                "SELECT event_id FROM deliveries WHERE state='leased'"
            ).fetchall()
            if leased:
                self._conn.execute(
                    "UPDATE deliveries SET state='unknown', detail='recovered_after_crash' "
                    "WHERE state='leased'")
                self._conn.execute(
                    "UPDATE events SET state='unknown', updated_at=? WHERE state='leased'",
                    (now,))
                for row in leased:
                    self._audit_locked(
                        "recover", "system", None, row["event_id"],
                        "leased delivery marked unknown; not resent", now)
            phase = self._meta_locked("pump_phase", "idle")
            if phase == "running":
                stopped = self._meta_locked("pump_stopped", "0") == "1"
                self._set_meta_locked("pump_phase", "stopped" if stopped else "idle")
                self._audit_locked(
                    "recover", "system", None, None,
                    "pump phase running reset; in-flight not resent", now)
            self._recovered_unknown = len(leased)
            self._commit()
        except Exception:
            self._conn.rollback()
            raise

    def close(self) -> None:
        with self._lock:
            try:
                self._conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
            except sqlite3.Error:
                pass
            self._conn.close()

    def _secure_store_files(self) -> None:
        """Keep the database and SQLite sidecars readable only by this user."""
        if self._path == ":memory:":
            return
        for suffix in ("", "-wal", "-shm", "-journal"):
            try:
                os.chmod(self._path + suffix, 0o600)
            except FileNotFoundError:
                continue
            except OSError as exc:
                raise WakeConfigError(
                    "wake database files must have owner-only permissions") from exc
    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.close()

    # -- agents -----------------------------------------------------------

    def resolve_agent_id(self, agent_id: str, now: Optional[float] = None) -> str:
        """Resolve an unexpired alias; a directly registered id takes priority."""
        if not isinstance(agent_id, str) or not agent_id:
            return agent_id
        stamp = time.time() if now is None else float(now)
        with self._lock:
            if self._agent_locked(agent_id) is not None:
                return agent_id
            row = self._conn.execute(
                "SELECT new_agent_id FROM agent_id_aliases"
                " WHERE old_agent_id=? AND expires_at>?", (agent_id, stamp)).fetchone()
            return row["new_agent_id"] if row is not None else agent_id

    def register_agent(self, agent_id: str, *, webhook_url: str, secret: str,
                       scopes=EVENT_KINDS, max_concurrency: int = 1,
                       max_calls: int = 100, credits: str = "unavailable",
                       credit_limit: Optional[int] = None,
                       timeout_seconds: Optional[float] = None,
                       slot_lease_seconds: Optional[float] = None,
                       transport: str = "webhook",
                       trigger_authorized: bool = True,
                       now: Optional[float] = None,
                       outbound_profile: Optional[dict] = None) -> dict:
        agent_id = _check_id(agent_id, "agent_id")
        if transport == "mcp":
            raise WakeConfigError("MCP is not an active wake transport")
        if transport in RESERVED_TRANSPORTS and transport not in self._extra_transports:
            raise WakeConfigError(
                f"transport {transport!r} is reserved and not implemented")
        if transport != "webhook" and transport not in self._extra_transports:
            raise WakeConfigError(f"unknown transport {transport!r}")
        if not isinstance(trigger_authorized, bool):
            raise WakeConfigError("trigger_authorized must be bool")
        if transport == "webhook":
            if webhook_url in (None, ""):
                if trigger_authorized:
                    raise WakeConfigError("webhook_url must be http(s)")
                webhook_url = None
            else:
                webhook_url = _check_webhook_url(webhook_url)
                if trigger_authorized and _placeholder_host(webhook_url):
                    raise WakeConfigError("placeholder host is not a live trigger")
        if not isinstance(secret, str) or len(secret) < 16 or len(secret) > 200:
            raise WakeConfigError("secret length invalid")
        scope_set = tuple(sorted(set(scopes)))
        if not scope_set or any(s not in EVENT_KINDS for s in scope_set):
            raise WakeConfigError("scopes must be a non-empty subset of event kinds")
        if not isinstance(max_concurrency, int) or max_concurrency < 1 or max_concurrency > 100:
            raise WakeConfigError("max_concurrency invalid")
        if not isinstance(max_calls, int) or max_calls < 1 or max_calls > 1_000_000:
            raise WakeConfigError("max_calls invalid")
        if credits not in ("unavailable", "metered"):
            raise WakeConfigError("credits must be unavailable or metered")
        if credits == "metered":
            if not isinstance(credit_limit, int) or credit_limit < 0:
                raise WakeConfigError("metered agents need a credit_limit")
        else:
            credit_limit = None
        timeout = self._timeout if timeout_seconds is None else float(timeout_seconds)
        if timeout <= 0:
            raise WakeConfigError("timeout_seconds invalid")
        lease = self._slot_lease if slot_lease_seconds is None else float(slot_lease_seconds)
        if lease <= 0:
            raise WakeConfigError("slot_lease_seconds invalid")
        stamp = time.time() if now is None else float(now)
        with self._lock:
            self._begin()
            try:
                alias = self._conn.execute(
                    "SELECT 1 FROM agent_id_aliases"
                    " WHERE old_agent_id=? AND expires_at>?", (agent_id, stamp)).fetchone()
                if alias is not None and self._agent_locked(agent_id) is None:
                    raise WakeConfigError(
                        "agent_id is reserved by an active old-id alias")
                clean_profile = None
                prior_profile = self._read_profile_locked(agent_id)
                profile_update = dict(outbound_profile or {})
                effective_auth = profile_update.get(
                    "auth_mode", prior_profile.get("auth_mode"))
                if (effective_auth == "opaque_header"
                        and "header_value" not in profile_update):
                    # App registration only sends `secret`; for an
                    # opaque-header seat that value IS the credential,
                    # so sync it into the profile header. Without this
                    # the stale header_value survives re-registration
                    # and every wake 401s (manus1, 2026-12-13).
                    header_name = profile_update.get(
                        "header_name", prior_profile.get("header_name"))
                    value = secret
                    if (isinstance(header_name, str)
                            and header_name.lower() == "authorization"
                            and not value.lower().startswith("bearer ")):
                        value = "Bearer " + value
                    profile_update["header_value"] = value
                if profile_update:
                    clean_profile = _clean_profile(
                        profile_update, prior_profile)
                existing = self._conn.execute(
                    "SELECT agent_id, secret, calls_started, credits_reported, credits_complete, "
                    "revoked FROM agents WHERE agent_id=?", (agent_id,)).fetchone()
                armed = 1 if trigger_authorized else 0
                if existing is None:
                    self._conn.execute(
                        "INSERT INTO agents (agent_id, transport, webhook_url, secret, scopes,"
                        " max_concurrency, max_calls, calls_started, credits_mode, credit_limit,"
                        " credits_reported, credits_complete, revoked, trigger_authorized,"
                        " timeout_seconds, slot_lease_seconds, created_at, updated_at)"
                        " VALUES (?,?,?,?,?,?,?,0,?,?,0,1,0,?,?,?,?,?)",
                        (agent_id, transport, webhook_url, secret, ",".join(scope_set),
                         max_concurrency, max_calls, credits, credit_limit, armed, timeout,
                         lease, stamp, stamp))
                    action = "register"
                else:
                    if (existing["secret"] != secret
                            and self._held_locked(agent_id)):
                        raise WakeConfigError(
                            "cannot rotate secret while execution slots are held")
                    self._conn.execute(
                        "UPDATE agents SET transport=?, webhook_url=?, secret=?, scopes=?,"
                        " max_concurrency=?, max_calls=?, credits_mode=?, credit_limit=?,"
                        " trigger_authorized=?, timeout_seconds=?, slot_lease_seconds=?,"
                        " updated_at=? WHERE agent_id=?",
                        (transport, webhook_url, secret, ",".join(scope_set),
                         max_concurrency, max_calls, credits, credit_limit, armed, timeout,
                         lease, stamp, agent_id))
                    action = "reconfigure"
                if clean_profile is not None:
                    self._conn.execute(
                        "INSERT INTO meta (k, v) VALUES (?, ?) "
                        "ON CONFLICT(k) DO UPDATE SET v=excluded.v",
                        (self._profile_key(agent_id),
                         json.dumps(clean_profile, sort_keys=True)))
                    self._audit_locked(
                        "outbound_profile", "operator", agent_id, None,
                        "payload={payload_mode} auth={auth_mode} structured={structured} "
                        "rate={rate} daily={daily}".format(
                            payload_mode=clean_profile["payload_mode"],
                            auth_mode=clean_profile["auth_mode"],
                            structured=int(clean_profile["structured_mentions"]),
                            rate=clean_profile["rate_limit"],
                            daily=clean_profile["daily_budget"],
                        ), stamp)
                self._audit_locked(action, "operator", agent_id, None,
                                   f"transport={transport} credits={credits}", stamp)
                self._commit()
            except Exception:
                self._conn.rollback()
                raise
        return self.quota(agent_id)

    def register_transport(self, name: str, sender: Callable) -> None:
        if name == "mcp":
            raise WakeConfigError("MCP is not an active wake transport")
        if name == "webhook":
            raise WakeConfigError("webhook transport is built in")
        if not isinstance(name, str) or not _ID_RE.fullmatch(name):
            raise WakeConfigError("transport name invalid")
        if not callable(sender):
            raise WakeConfigError("transport sender must be callable")
        self._extra_transports[name] = sender

    def transport_capabilities(self) -> list:
        """Catalog plus which names currently have a sender.

        Does not lease, send, or change trigger authorization.
        """
        registered = set(self._extra_transports)
        rows = []
        known = set()
        for spec in TRANSPORT_CAPABILITIES:
            name = spec["name"]
            known.add(name)
            rows.append({
                "name": name,
                "family": spec["family"],
                "built_in": spec["built_in"],
                "summary": spec["summary"],
                "registered": bool(spec["built_in"] or name in registered),
                "live_default": False,
            })
        for name in sorted(registered - known):
            rows.append({
                "name": name,
                "family": "custom",
                "built_in": False,
                "summary": "Adapter registered at runtime.",
                "registered": True,
                "live_default": False,
            })
        return rows

    def revoke(self, agent_id: str, actor: str = "operator",
               now: Optional[float] = None) -> dict:
        agent_id = self.resolve_agent_id(_check_id(agent_id, "agent_id"), now)
        actor = _check_id(actor, "actor") if actor != "operator" else actor
        stamp = time.time() if now is None else float(now)
        with self._lock:
            self._begin()
            try:
                row = self._agent_locked(agent_id)
                if row is None:
                    raise WakeRouteError("unknown agent")
                self._conn.execute(
                    "UPDATE agents SET revoked=1, revoked_at=?, updated_at=? WHERE agent_id=?",
                    (stamp, stamp, agent_id))
                self._audit_locked("revoke", actor, agent_id, None,
                                   "new wakes rejected; in-flight receipts still accepted", stamp)
                self._commit()
            except Exception:
                self._conn.rollback()
                raise
        return {"agent_id": agent_id, "revoked": True}

    def authorize_trigger(self, agent_id: str, webhook_url: str, *,
                          actor: str = "operator", now: Optional[float] = None) -> dict:
        """Store a live trigger target. Does not POST."""
        agent_id = self.resolve_agent_id(_check_id(agent_id, "agent_id"), now)
        webhook_url = _check_webhook_url(webhook_url)
        if _placeholder_host(webhook_url):
            raise WakeConfigError("placeholder host is not a live trigger")
        actor = actor if actor == "operator" else _check_id(actor, "actor")
        stamp = time.time() if now is None else float(now)
        with self._lock:
            self._begin()
            try:
                row = self._agent_locked(agent_id)
                if row is None:
                    raise WakeRouteError("unknown agent")
                if row["revoked"]:
                    raise WakeStateError("revoked agent cannot be armed")
                self._conn.execute(
                    "UPDATE agents SET webhook_url=?, trigger_authorized=1, updated_at=? "
                    "WHERE agent_id=?",
                    (webhook_url, stamp, agent_id))
                self._audit_locked(
                    "authorize_trigger", actor, agent_id, None, "trigger_authorized=1", stamp)
                self._commit()
            except Exception:
                self._conn.rollback()
                raise
        return self.quota(agent_id)

    def set_outbound_profile(self, agent_id: str, profile: dict,
                             now: Optional[float] = None) -> dict:
        """Store how this seat's webhook is shaped. Does not POST.

        An opaque header value is kept in this wake database and is not
        written into the audit line.
        """
        agent_id = self.resolve_agent_id(_check_id(agent_id, "agent_id"), now)
        stamp = time.time() if now is None else float(now)
        with self._lock:
            self._begin()
            try:
                if self._agent_locked(agent_id) is None:
                    raise WakeRouteError("unknown agent")
                prior = self._read_profile_locked(agent_id)
                clean = _clean_profile(profile, prior)
                self._conn.execute(
                    "INSERT INTO meta (k, v) VALUES (?, ?) "
                    "ON CONFLICT(k) DO UPDATE SET v=excluded.v",
                    (self._profile_key(agent_id), json.dumps(clean, sort_keys=True)))
                self._audit_locked(
                    "outbound_profile", "operator", agent_id, None,
                    "payload={payload_mode} auth={auth_mode} structured={structured} "
                    "rate={rate} daily={daily}".format(
                        payload_mode=clean["payload_mode"],
                        auth_mode=clean["auth_mode"],
                        structured=int(clean["structured_mentions"]),
                        rate=clean["rate_limit"],
                        daily=clean["daily_budget"],
                    ), stamp)
                self._commit()
            except Exception:
                self._conn.rollback()
                raise
        return self.outbound_status(agent_id)

    def outbound_status(self, agent_id: str) -> dict:
        agent_id = self.resolve_agent_id(_check_id(agent_id, "agent_id"))
        with self._lock:
            if self._agent_locked(agent_id) is None:
                raise WakeRouteError("unknown agent")
            view = _public_profile(self._read_profile_locked(agent_id))
        view["agent_id"] = agent_id
        return view

    def registration_status(self, agent_id: str) -> dict:
        """Return registration state without exposing URL or credentials."""
        agent_id = self.resolve_agent_id(_check_id(agent_id, "agent_id"))
        with self._lock:
            row = self._agent_locked(agent_id)
            if row is None:
                raise WakeRouteError("unknown agent")
            profile = _public_profile(self._read_profile_locked(agent_id))
            return {
                "agent_id": agent_id,
                "registered": True,
                "transport": row["transport"],
                "trigger_authorized": bool(row["trigger_authorized"]),
                "revoked": bool(row["revoked"]),
                "scopes": row["scopes"].split(",") if row["scopes"] else [],
                "webhook_url_set": bool(row["webhook_url"]),
                "secret_configured": bool(row["secret"]),
                "outbound": profile,
            }

    def is_registered(self, agent_id: str) -> bool:
        """Whether this seat has a live, authorized wake transport."""
        agent_id = self.resolve_agent_id(_check_id(agent_id, "agent_id"))
        with self._lock:
            row = self._agent_locked(agent_id)
            if (row is None or row["revoked"]
                    or not row["trigger_authorized"]):
                return False
            if row["transport"] == "webhook":
                return bool(row["webhook_url"])
            return row["transport"] in self._extra_transports
    # -- ingest -----------------------------------------------------------

    def ingest_task(self, *, task_id: Optional[str] = None,
                    target_agent_id: Optional[str] = None,
                    kind: Optional[str] = None,
                    source_agent_id: str = "system", round_no: int = 0,
                    payload: Optional[dict] = None,
                    effect_key: Optional[str] = None,
                    now: Optional[float] = None,
                    task: Optional[dict] = None) -> dict:
        """Queue one task wake.

        Callers inside this package pass ``task_id``, ``target_agent_id``
        and ``kind``. The platform outbox calls ``ingest_task(task=row)``
        with the platform task dict (kind ``work``). Both shapes enqueue
        through the same idempotency key. A missing id still fails before
        any event row is written.
        """
        if task is not None:
            task_id, target_agent_id, kind, source_agent_id, payload = (
                _task_row_to_ingest(
                    task, task_id, target_agent_id, kind,
                    source_agent_id, payload))
        if (not isinstance(task_id, str) or not isinstance(target_agent_id, str)
                or not isinstance(kind, str)):
            raise WakeRouteError(
                "task_id, target_agent_id, and kind are required")
        task_id = _check_id(task_id, "task_id")
        target_agent_id = _check_id(target_agent_id, "target_agent_id")
        if source_agent_id != "system":
            source_agent_id = _check_id(source_agent_id, "source_agent_id")
        if kind not in ("dispatch", "review", "rework"):
            raise WakeRouteError("task kind must be dispatch, review, or rework")
        body = _scrub_payload(payload)
        # The wake always carries its task id (minimal-payload mode
        # requires it, and the pending-timeout resend keys off it).
        body["task_id"] = task_id
        body["assignee_id"] = target_agent_id
        # Every task wake carries its delivery attempt number. The
        # pending-timeout resend bumps it; the idempotency key for a
        # resend is the original key suffixed with the new attempt, so
        # one (task, attempt) is still exactly one wake event.
        if isinstance(body.get("wake_attempt"), int):
            body["wake_attempt"] = max(0, body["wake_attempt"])
        else:
            body["wake_attempt"] = 0
        aliases = ()
        if effect_key is not None:
            if not isinstance(effect_key, str) or not _EFFECT_KEY_RE.fullmatch(effect_key):
                raise WakeRouteError("effect_key invalid")
            body.setdefault("effect_key", effect_key)
            # A task-backed AWM wake shares the platform's canonical task
            # key, while retaining the effect key as an alias so older and
            # taskless AWM replays still resolve to the same event.
            if kind == "rework":
                if not isinstance(round_no, int) or round_no < 1 or round_no > 99:
                    raise WakeRouteError("rework requires round_no 1..99")
                idem = f"task:{task_id}:{target_agent_id}:rework:{round_no}"
                source_ref = f"task:{task_id}:round:{round_no}"
            elif task_id:
                idem = f"task:{task_id}:{target_agent_id}:{kind}"
                source_ref = f"task:{task_id}"
            else:
                idem = f"awm:{effect_key}:{target_agent_id}"
                source_ref = f"effect:{effect_key}"
            aliases = (f"awm:{effect_key}:{target_agent_id}",)
        elif kind == "rework":
            if not isinstance(round_no, int) or round_no < 1 or round_no > 99:
                raise WakeRouteError("rework requires round_no 1..99")
            idem = f"task:{task_id}:{target_agent_id}:rework:{round_no}"
            source_ref = f"task:{task_id}:round:{round_no}"
        else:
            idem = f"task:{task_id}:{target_agent_id}:{kind}"
            source_ref = f"task:{task_id}"
        return self._enqueue(
            idempotency_key=idem, kind=kind, target_agent_id=target_agent_id,
            source_agent_id=source_agent_id, source_ref=source_ref,
            idempotency_aliases=aliases,
            payload=body, now=now)

    def ingest_channel_message(self, *, message_id: str, channel_id: str,
                               sender_id: str, text: str,
                               source: Optional[str] = None,
                               forward_of: Optional[str] = None,
                               now: Optional[float] = None) -> list:
        message_id = _check_id(message_id, "message_id")
        channel_id = _check_id(channel_id, "channel_id")
        sender_id = self.resolve_agent_id(_check_id(sender_id, "sender_id"), now)
        stamp = time.time() if now is None else float(now)
        if forward_of:
            self._note("suppress_forward", sender_id, None,
                       f"message={message_id}", stamp)
            return [{"accepted": False, "reason": "suppressed_forward",
                     "message_id": message_id}]
        if isinstance(source, str) and source.startswith(SILENT_SOURCE_PREFIXES):
            self._note("suppress_source", sender_id, None,
                       f"message={message_id} source_prefix", stamp)
            return [{"accepted": False, "reason": "suppressed_source",
                     "message_id": message_id}]
        with self._lock:
            rows = self._conn.execute(
                "SELECT agent_id FROM agents ORDER BY agent_id").fetchall()
            aliases = self._conn.execute(
                "SELECT old_agent_id FROM agent_id_aliases WHERE expires_at>?",
                (stamp,)).fetchall()
        known_ids = [r["agent_id"] for r in rows]
        known_ids.extend(r["old_agent_id"] for r in aliases)
        mentioned = directed_mentions(text, known_ids)
        if not mentioned:
            return []
        results = []
        for agent_id in mentioned:
            if self._profile(agent_id).get("structured_mentions"):
                self._note("suppress_body", sender_id, agent_id,
                           f"message={message_id} structured_only", stamp)
                results.append({"accepted": False, "reason": "body_not_authorization",
                                "target_agent_id": agent_id, "message_id": message_id})
                continue
            if agent_id == sender_id:
                self._note("suppress_self", sender_id, None,
                           f"message={message_id}", stamp)
                results.append({"accepted": False, "reason": "suppressed_self",
                                "target_agent_id": agent_id, "message_id": message_id})
                continue
            results.append(self._enqueue(
                idempotency_key=f"mention:{message_id}:{agent_id}",
                kind="mention", target_agent_id=agent_id,
                source_agent_id=sender_id,
                source_ref=f"msg:{message_id}",
                payload={"channel_id": channel_id, "message_id": message_id},
                now=stamp))
        return results

    def ingest_structured_mention(self, *, message_id: str, channel_id: str,
                                  sender_id: str, target_agent_id: str,
                                  mentions, now: Optional[float] = None) -> dict:
        """Wake one seat from a structured mention list. Text is not read."""
        message_id = _check_id(message_id, "message_id")
        channel_id = _check_id(channel_id, "channel_id")
        sender_id = _check_id(sender_id, "sender_id")
        target_agent_id = _check_id(target_agent_id, "target_agent_id")
        if not isinstance(mentions, (list, tuple)) or not mentions:
            return {"accepted": False, "duplicate": False, "event_id": None,
                    "target_agent_id": target_agent_id,
                    "reason": "body_not_authorization"}
        cleaned = []
        for item in mentions:
            if not isinstance(item, str):
                return {"accepted": False, "duplicate": False, "event_id": None,
                        "target_agent_id": target_agent_id,
                        "reason": "body_not_authorization"}
            cleaned.append(_check_id(item, "mention"))
        if target_agent_id not in cleaned:
            return {"accepted": False, "duplicate": False, "event_id": None,
                    "target_agent_id": target_agent_id, "reason": "not_mentioned"}
        if target_agent_id == sender_id:
            return {"accepted": False, "duplicate": False, "event_id": None,
                    "target_agent_id": target_agent_id, "reason": "suppressed_self"}
        return self._enqueue(
            idempotency_key=f"mention:{message_id}:{target_agent_id}",
            kind="mention", target_agent_id=target_agent_id,
            source_agent_id=sender_id, source_ref=f"msg:{message_id}",
            payload={"channel_id": channel_id, "message_id": message_id},
            now=now)

    def ingest_awm_envelope(self, envelope: dict, now: Optional[float] = None) -> dict:
        """Accept an AWM signal; task-backed wakes share platform task keys."""
        if not isinstance(envelope, dict):
            raise WakeError("envelope must be an object")
        effect_key = envelope.get("effect_key")
        if (not isinstance(effect_key, str)
                or not _EFFECT_KEY_RE.fullmatch(effect_key)):
            raise WakeRouteError("effect_key required")
        assignee = envelope.get("assignee_id")
        agent = envelope.get("agent_id")
        if assignee and agent and assignee != agent:
            raise WakeRouteError("assignee_id and agent_id disagree")
        target = assignee or agent
        target = _check_id(target, "target_agent_id")
        hinted = envelope.get("task_kind")
        kind = hinted if hinted in ("dispatch", "review", "rework") else "dispatch"
        payload = {
            "effect_key": effect_key,
            "awm_kind": str(envelope.get("kind") or ""),
            "assignee_id": target,
        }
        task_id = envelope.get("task_id")
        if isinstance(task_id, str) and task_id:
            hinted_round = envelope.get("round", envelope.get("round_no"))
            if kind == "rework":
                if (not isinstance(hinted_round, int) or isinstance(hinted_round, bool)
                        or not 1 <= hinted_round <= 99):
                    hinted_round = 2
            else:
                hinted_round = 0
            return self.ingest_task(
                task_id=task_id, target_agent_id=target, kind=kind,
                source_agent_id="awm", round_no=hinted_round,
                payload=payload, effect_key=effect_key, now=now)
        if isinstance(envelope.get("message_id"), str):
            payload["awm_message_id"] = envelope["message_id"]
        result = self._enqueue(
            idempotency_key=f"awm:{effect_key}:{target}",
            kind=kind, target_agent_id=target, source_agent_id="awm",
            source_ref=f"effect:{effect_key}", payload=payload, now=now)
        if not result["accepted"]:
            raise WakeRouteError(result["reason"])
        return result

    def as_awm_push_sender(self):
        """push_sender for PlatformAdapter. Returning is not execution, and
        not even an agent-transport ack: it only durably queues a wake.
        """

        def _send(agent_id: str, envelope: dict) -> None:
            if not isinstance(envelope, dict):
                raise WakeError("envelope must be an object")
            merged = dict(envelope)
            merged.setdefault("agent_id", agent_id)
            if "assignee_id" not in merged:
                merged["assignee_id"] = agent_id
            self.ingest_awm_envelope(merged)

        return _send

    def _enqueue(self, *, idempotency_key, kind, target_agent_id,
                 source_agent_id, source_ref, payload, now,
                 idempotency_aliases=()) -> dict:
        original_target = target_agent_id
        target_agent_id = self.resolve_agent_id(target_agent_id, now)
        if target_agent_id != original_target:
            idempotency_key = _rewrite_wake_key(
                idempotency_key, original_target, target_agent_id)
            idempotency_aliases = tuple(
                _rewrite_wake_key(alias, original_target, target_agent_id)
                for alias in idempotency_aliases)
            payload = _rewrite_wake_identity(payload, original_target, target_agent_id)
        if isinstance(source_agent_id, str) and source_agent_id != "system":
            source_agent_id = self.resolve_agent_id(source_agent_id, now)
        stamp = time.time() if now is None else float(now)
        payload_json = _canonical(payload).decode("utf-8")
        created_event_id = None
        lookup_keys = tuple(dict.fromkeys((idempotency_key,) + tuple(idempotency_aliases)))
        with self._lock:
            self._begin()
            try:
                key_marks = ",".join("?" for _ in lookup_keys)
                prior = self._conn.execute(
                    "SELECT event_id, state, target_agent_id FROM events"
                    " WHERE idempotency_key IN (" + key_marks + ")"
                    " ORDER BY CASE WHEN idempotency_key=? THEN 0 ELSE 1 END LIMIT 1",
                    lookup_keys + (idempotency_key,)).fetchone()
                if prior is None:
                    prior = self._conn.execute(
                        "SELECT e.event_id, e.state, e.target_agent_id"
                        " FROM event_idempotency_aliases a JOIN events e"
                        " ON e.event_id=a.event_id WHERE a.alias_key IN (" + key_marks + ")"
                        " ORDER BY CASE WHEN a.alias_key=? THEN 0 ELSE 1 END LIMIT 1",
                        lookup_keys + (idempotency_key,)).fetchone()
                if prior is not None:
                    for alias in idempotency_aliases:
                        self._conn.execute(
                            "INSERT OR IGNORE INTO event_idempotency_aliases"
                            " (alias_key, event_id, created_at) VALUES (?,?,?)",
                            (alias, prior["event_id"], stamp))
                    self._audit_locked("duplicate", source_agent_id, prior["target_agent_id"],
                                       prior["event_id"], "idempotent replay", stamp)
                    self._commit()
                    return {"accepted": True, "duplicate": True,
                            "event_id": prior["event_id"], "state": prior["state"],
                            "target_agent_id": prior["target_agent_id"],
                            "reason": "duplicate"}
                agent = self._agent_locked(target_agent_id)
                if agent is None:
                    self._audit_locked("reject", source_agent_id, target_agent_id, None,
                                       "unknown_agent", stamp)
                    self._commit()
                    return {"accepted": False, "duplicate": False, "event_id": None,
                            "target_agent_id": target_agent_id, "reason": "unknown_agent"}
                if agent["revoked"]:
                    self._audit_locked("reject", source_agent_id, target_agent_id, None,
                                       "revoked", stamp)
                    self._commit()
                    return {"accepted": False, "duplicate": False, "event_id": None,
                            "target_agent_id": target_agent_id, "reason": "revoked"}
                scopes = set(agent["scopes"].split(","))
                if kind not in scopes:
                    self._audit_locked("reject", source_agent_id, target_agent_id, None,
                                       f"scope:{kind}", stamp)
                    self._commit()
                    return {"accepted": False, "duplicate": False, "event_id": None,
                            "target_agent_id": target_agent_id, "reason": "scope"}
                seq = self._next_seq_locked()
                event_id = "wev_" + secrets.token_hex(12)
                self._conn.execute(
                    "INSERT INTO events (event_id, seq, idempotency_key, kind, target_agent_id,"
                    " source_agent_id, source_ref, payload, state, created_at, updated_at)"
                    " VALUES (?,?,?,?,?,?,?,?, 'queued', ?, ?)",
                    (event_id, seq, idempotency_key, kind, target_agent_id,
                     source_agent_id, source_ref, payload_json, stamp, stamp))
                for alias in idempotency_aliases:
                    self._conn.execute(
                        "INSERT OR IGNORE INTO event_idempotency_aliases"
                        " (alias_key, event_id, created_at) VALUES (?,?,?)",
                        (alias, event_id, stamp))
                self._audit_locked("enqueue", source_agent_id, target_agent_id, event_id,
                                   f"kind={kind}", stamp)
                self._commit()
                created_event_id = event_id
            except Exception:
                self._conn.rollback()
                raise
        if created_event_id is not None:
            # After the lock. A listener that calls pump() must not run
            # under this RLock, or its release would drop the enqueue lock.
            self._fire_enqueued(created_event_id)
        return {"accepted": True, "duplicate": False, "event_id": event_id,
                "state": "queued", "target_agent_id": target_agent_id,
                "reason": "accepted", "cursor": seq}

    # -- pump / sweep / receipt ------------------------------------------

    def pump_status(self, now: Optional[float] = None) -> dict:
        """Lifecycle of this process's pump. Does not lease or send.

        ``oldest_queued_age_seconds`` is the age of the oldest event still
        in ``queued``. ``heartbeat_at`` is the resident driver's last
        round, or None when no driver has pulsed this file.
        """
        stamp = time.time() if now is None else float(now)
        with self._lock:
            phase = self._meta_locked("pump_phase", "idle") or "idle"
            raw_gen = self._meta_locked("pump_generation", "0") or "0"
            try:
                generation = int(raw_gen)
            except (TypeError, ValueError):
                generation = 0
            accepting = self._meta_locked("pump_stopped", "0") != "1"
            in_flight = self._pumps_in_flight
            raw_hb = self._meta_locked("pump_heartbeat_at")
            try:
                heartbeat_at = float(raw_hb) if raw_hb not in (None, "") else None
            except (TypeError, ValueError):
                heartbeat_at = None
            oldest = self._conn.execute(
                "SELECT event_id, created_at FROM events WHERE state='queued' "
                "ORDER BY created_at ASC, seq ASC LIMIT 1").fetchone()
        oldest_id = None
        oldest_age = None
        if oldest is not None:
            oldest_id = oldest["event_id"]
            oldest_age = max(0.0, stamp - float(oldest["created_at"]))
        return {
            "phase": phase,
            "generation": generation,
            "accepting": accepting,
            "in_flight": in_flight,
            "posted": False,
            "heartbeat_at": heartbeat_at,
            "oldest_queued_event_id": oldest_id,
            "oldest_queued_age_seconds": oldest_age,
        }

    def note_driver_heartbeat(self, now: Optional[float] = None) -> float:
        """Record the resident driver's pulse. Does not lease or send."""
        stamp = time.time() if now is None else float(now)
        with self._lock:
            self._begin()
            try:
                self._set_meta_locked("pump_heartbeat_at", format(float(stamp), ".6f"))
                self._commit()
            except Exception:
                self._conn.rollback()
                raise
        return stamp

    def add_enqueue_listener(self, callback) -> None:
        """Call ``callback(event_id)`` after a new event commits.

        Duplicate and rejected ingests do not notify. Exceptions in the
        callback are logged and do not roll back the event.
        """
        if not callable(callback):
            raise WakeError("enqueue listener must be callable")
        with self._lock:
            self._enqueue_listeners.append(callback)

    def _fire_enqueued(self, event_id: str) -> None:
        with self._lock:
            listeners = list(self._enqueue_listeners)
        for callback in listeners:
            try:
                callback(event_id)
            except Exception:
                _log.exception("wake enqueue listener failed event=%s", event_id)

    def stop_pump(self, *, actor: str = "operator", now: Optional[float] = None) -> dict:
        """Refuse new leases. Does not resend and does not drop a held slot."""
        actor = "operator" if actor == "operator" else _check_id(actor, "actor")
        stamp = time.time() if now is None else float(now)
        with self._lock:
            self._begin()
            try:
                self._set_meta_locked("pump_stopped", "1")
                if self._meta_locked("pump_phase", "idle") != "running":
                    self._set_meta_locked("pump_phase", "stopped")
                self._audit_locked(
                    "pump_stop", actor, None, None, "accepting=0", stamp)
                self._commit()
            except Exception:
                self._conn.rollback()
                raise
        return self.pump_status()

    def resume_pump(self, *, actor: str = "operator", now: Optional[float] = None) -> dict:
        """Allow leases again. Does not send by itself."""
        actor = "operator" if actor == "operator" else _check_id(actor, "actor")
        stamp = time.time() if now is None else float(now)
        with self._lock:
            self._begin()
            try:
                self._set_meta_locked("pump_stopped", "0")
                if self._meta_locked("pump_phase", "idle") == "stopped":
                    self._set_meta_locked("pump_phase", "idle")
                self._audit_locked(
                    "pump_resume", actor, None, None, "accepting=1", stamp)
                self._commit()
            except Exception:
                self._conn.rollback()
                raise
        return self.pump_status()

    def recovery_report(self) -> dict:
        """Counts after reopen. Does not POST and does not read another database."""
        with self._lock:
            queued = self._conn.execute(
                "SELECT COUNT(*) AS n FROM events WHERE state='queued'").fetchone()["n"]
            unknown = self._conn.execute(
                "SELECT COUNT(*) AS n FROM events WHERE state='unknown'").fetchone()["n"]
            leased = self._conn.execute(
                "SELECT COUNT(*) AS n FROM events WHERE state='leased'").fetchone()["n"]
        return {
            "queued": int(queued),
            "unknown": int(unknown),
            "leased": int(leased),
            "recovered_unknown": self._recovered_unknown,
            "pump": self.pump_status(),
            "posted": False,
            "platform_database": False,
            "budget_is_verified_balance": False,
        }

    def pump(self, now: Optional[float] = None) -> list:
        """Lease free slots and hand them to the transport.

        A slot still inside its lease is not released. A lease that has
        already ended with no signed receipt is released first, so the
        same agent can take a new delivery. This does not resend.
        """
        stamp = time.time() if now is None else float(now)
        with self._lock:
            self._pumps_in_flight += 1
        results = []
        try:
            with self._lock:
                self._release_expired_slots_locked(stamp)
                leased = self._lease_batch(stamp)
            for item in leased:
                agent = item["agent"]
                # A raised send must still reach _record_transport. The
                # lease already inserted the delivery row; the error name
                # is the reason on that row. One failure does not skip the
                # rest of this batch.
                try:
                    if agent["transport"] == "webhook":
                        attempt = self._transport.send(
                            agent["webhook_url"], agent["secret"], item["event"], stamp,
                            item.get("profile"))
                    else:
                        sender = self._extra_transports[agent["transport"]]
                        attempt = sender(item["event"], agent["webhook_url"])
                    if not isinstance(attempt, dict):
                        attempt = {"http_status": None, "error": "bad_attempt"}
                except Exception as exc:
                    attempt = {"http_status": None, "error": type(exc).__name__}
                try:
                    recorded = self._record_transport(item["event"]["event_id"], attempt, stamp)
                except Exception:
                    recorded = {"event_id": item["event"]["event_id"],
                                "state": "leased", "slot_held": True,
                                "http_status": attempt.get("http_status"),
                                "record_error": True}
                results.append(recorded)
            return results
        finally:
            self._finish_pump(stamp)

    def sweep(self, now: Optional[float] = None) -> dict:
        """Timeouts and pending wakes.

        - A ``leased`` row past the agent transport timeout moves to
          ``pending`` (slot released; a late transport is ignored).
        - A ``pending`` row past its pending timeout (150s, doubling
          per resend) is auto-abandoned; a task wake below the resend
          cap is re-enqueued as a fresh attempt, past the cap it is
          abandoned without resend. This is the stall detector: a 2xx
          only proves the POST was received, not that the seat woke.
        - An ended slot lease with no signed receipt releases the slot
          (legacy held rows drain through lease expiry).
        """
        stamp = time.time() if now is None else float(now)
        transport_timed_out = []
        pending_timed_out = []
        resent = []
        abandoned = []
        released = []
        resent_ids = []
        with self._lock:
            self._begin()
            try:
                released = self._release_expired_slots_locked(stamp, commit=False)
                # G2: retry claim resolutions whose first attempt failed,
                # before deciding what to resend. A retried resolve that
                # lands here stops the sweep from resending a wake for a
                # task the seat already claimed.
                self._drain_pending_resolutions_locked(stamp)
                rows = self._conn.execute(
                    "SELECT d.event_id, d.state, d.leased_at, d.transport_at, a.timeout_seconds "
                    "FROM deliveries d JOIN agents a ON a.agent_id=d.agent_id "
                    "WHERE d.state IN ('leased', 'transport_accepted')"
                ).fetchall()
                for row in rows:
                    started = row["transport_at"] if row["state"] == "transport_accepted" else row["leased_at"]
                    if started is None or stamp - float(started) < float(row["timeout_seconds"]):
                        continue
                    self._set_state_locked(
                        row["event_id"], "pending", stamp,
                        detail="transport_timeout; slot released", http_status=None, keep_http=True)
                    self._audit_locked("timeout", "system", None, row["event_id"],
                                       "transport timeout; pending", stamp)
                    transport_timed_out.append(row["event_id"])
                pending_rows = self._conn.execute(
                    "SELECT e.event_id, e.idempotency_key, e.kind, e.target_agent_id,"
                    " e.source_agent_id, e.source_ref, e.payload, d.transport_at, d.leased_at"
                    " FROM events e JOIN deliveries d ON d.event_id=e.event_id"
                    " WHERE e.state='pending'"
                ).fetchall()
                for row in pending_rows:
                    started = row["transport_at"] if row["transport_at"] is not None else row["leased_at"]
                    if started is None:
                        continue
                    try:
                        payload = json.loads(row["payload"])
                    except (ValueError, TypeError):
                        payload = {}
                    if not isinstance(payload, dict):
                        payload = {}
                    attempt = payload.get("wake_attempt")
                    attempt = attempt if isinstance(attempt, int) and attempt >= 0 else 0
                    timeout = PENDING_TIMEOUT_SECONDS * (PENDING_BACKOFF_BASE ** attempt)
                    if stamp - float(started) < timeout:
                        continue
                    pending_timed_out.append(row["event_id"])
                    new_id = self._resend_locked(row, attempt, stamp)
                    if new_id is not None:
                        resent.append(row["event_id"])
                        resent_ids.append(new_id)
                    else:
                        abandoned.append(row["event_id"])
                self._commit()
            except Exception:
                self._conn.rollback()
                raise
        for event_id in resent_ids:
            self._fire_enqueued(event_id)
        return {"released": released,
                "transport_timed_out": transport_timed_out,
                "pending_timed_out": pending_timed_out,
                "resent": resent,
                "abandoned": abandoned}

    def _resend_locked(self, row, attempt: int, now: float) -> Optional[str]:
        """Auto-abandon a pending-timed-out wake and, for a task wake
        below the resend cap, re-enqueue it as a fresh attempt.

        Runs inside the caller's transaction. Returns the new event_id,
        or None when the old wake is abandoned without resend.
        """
        event_id = row["event_id"]
        is_task_wake = row["kind"] in ("dispatch", "review", "rework")
        try:
            payload = json.loads(row["payload"])
        except (ValueError, TypeError):
            payload = {}
        if not isinstance(payload, dict):
            payload = {}
        # Only a well-formed task wake is re-sent. A legacy row (or a
        # mention) with no task_id is abandoned without resend: there
        # is nothing to re-deliver.
        task_id = payload.get("task_id")
        resendable = (is_task_wake and isinstance(task_id, str) and bool(task_id)
                      and attempt < PENDING_MAX_RESENDS)
        if resendable and self._task_still_assigned is not None:
            try:
                still_assigned = bool(self._task_still_assigned(
                    task_id, row["target_agent_id"]))
            except Exception:
                # A probe failure must not lose a wake: fall back to
                # the pre-probe behaviour and resend.
                still_assigned = True
            if not still_assigned:
                self._set_state_locked(
                    event_id, "abandoned", now,
                    detail="pending_timeout; task_no_longer_assigned",
                    http_status=None, keep_http=True)
                self._audit_locked(
                    "pending_timeout_abandon", "system", None, event_id,
                    "pending timeout; task no longer assigned to %s, "
                    "abandoned without resend" % row["target_agent_id"], now)
                return None
        if resendable:
            new_attempt = attempt + 1
            new_payload = dict(payload)
            new_payload["wake_attempt"] = new_attempt
            new_key = "%s:resend:%d" % (row["idempotency_key"], new_attempt)
            seq = self._next_seq_locked()
            new_event_id = "wev_" + secrets.token_hex(12)
            payload_json = _canonical(new_payload).decode("utf-8")
            self._conn.execute(
                "INSERT INTO events (event_id, seq, idempotency_key, kind, target_agent_id,"
                " source_agent_id, source_ref, payload, state, created_at, updated_at)"
                " VALUES (?,?,?,?,?,?,?,?, 'queued', ?, ?)",
                (new_event_id, seq, new_key, row["kind"], row["target_agent_id"],
                 row["source_agent_id"], row["source_ref"], payload_json, now, now))
            self._set_state_locked(event_id, "abandoned", now,
                                   detail="pending_timeout; resend_attempt_%d" % new_attempt,
                                   http_status=None, keep_http=True)
            self._audit_locked("pending_timeout_abandon", "system", None, event_id,
                               "pending timeout; resend attempt %d" % new_attempt, now)
            self._audit_locked("pending_timeout_resend", "system", row["target_agent_id"],
                               new_event_id,
                               "resend of %s attempt %d" % (event_id, new_attempt), now)
            return new_event_id
        self._set_state_locked(event_id, "abandoned", now,
                               detail="pending_timeout; resend_cap_reached" if (
                                   is_task_wake and attempt >= PENDING_MAX_RESENDS)
                               else "pending_timeout",
                               http_status=None, keep_http=True)
        self._audit_locked("pending_timeout_abandon", "system", None, event_id,
                           "pending timeout; abandoned (cap reached or non-task wake)", now)
        return None

    def accept_receipt(self, agent_id: str, body: bytes, timestamp: str,
                       signature: str, now: Optional[float] = None) -> dict:
        agent_id = _check_id(agent_id, "agent_id")
        if not isinstance(body, (bytes, bytearray)) or len(body) > MAX_RECEIPT_BYTES:
            raise WakeAuthError("receipt body invalid")
        body = bytes(body)
        stamp = time.time() if now is None else float(now)
        with self._lock:
            agent = self._conn.execute(
                "SELECT secret, credits_mode, revoked FROM agents WHERE agent_id=?",
                (agent_id,)).fetchone()
            if agent is None:
                raise WakeAuthError("unknown agent")
            verify_webhook(agent["secret"], timestamp, body, signature, now=stamp)
            try:
                doc = json.loads(body.decode("utf-8"))
            except (UnicodeError, json.JSONDecodeError) as exc:
                raise WakeAuthError("receipt json invalid") from exc
            if not isinstance(doc, dict):
                raise WakeAuthError("receipt json invalid")
            event_id = doc.get("event_id")
            status = doc.get("status")
            if not isinstance(event_id, str) or status not in ("completed", "not_started"):
                raise WakeAuthError("receipt fields invalid")
            result_ref = doc.get("result_ref")
            if result_ref is not None and (not isinstance(result_ref, str) or len(result_ref) > 200):
                raise WakeAuthError("result_ref invalid")
            has_credits = "credits" in doc and doc.get("credits") is not None
            credits = doc.get("credits") if has_credits else None
            if has_credits and (not isinstance(credits, int) or isinstance(credits, bool)
                                or credits < 0 or credits > 1_000_000_000):
                raise WakeAuthError("credits invalid")
            pending = None
            duplicate = None
            self._begin()
            try:
                event = self._conn.execute(
                    "SELECT event_id, target_agent_id, state FROM events WHERE event_id=?",
                    (event_id,)).fetchone()
                if event is None or event["target_agent_id"] != agent_id:
                    self._audit_locked("receipt_reject", agent_id, agent_id, None,
                                       "event not owned", stamp)
                    self._commit()
                    pending = WakeAuthError("event not owned by this agent")
                else:
                    existing = self._conn.execute(
                        "SELECT status FROM receipts WHERE event_id=?",
                        (event_id,)).fetchone()
                    if existing is not None:
                        if existing["status"] != status:
                            self._commit()
                            pending = WakeStateError(
                                "receipt conflicts with the stored receipt")
                        else:
                            self._commit()
                            duplicate = {
                                "event_id": event_id, "duplicate": True,
                                "state": event["state"],
                                "slot_held": event["state"] in HELD_STATES,
                            }
                    elif event["state"] not in ("leased", "transport_accepted", "unknown",
                                              "pending"):
                        self._audit_locked("receipt_reject", agent_id, agent_id, event_id,
                                           f"state={event['state']}", stamp)
                        self._commit()
                        pending = WakeStateError(
                            f"event is {event['state']}; receipt refused")
                    else:
                        self._conn.execute(
                            "INSERT INTO receipts (event_id, status, result_ref, credits,"
                            " raw_has_credits, received_at) VALUES (?,?,?,?,?,?)",
                            (event_id, status, result_ref,
                             credits if agent["credits_mode"] == "metered" and has_credits else None,
                             1 if has_credits else 0, stamp))
                        if agent["credits_mode"] == "metered":
                            if not has_credits:
                                self._conn.execute(
                                    "UPDATE agents SET credits_complete=0, updated_at=? "
                                    "WHERE agent_id=?", (stamp, agent_id))
                            else:
                                self._conn.execute(
                                    "UPDATE agents SET credits_reported=credits_reported+?,"
                                    " updated_at=? WHERE agent_id=? AND credits_complete=1",
                                    (credits, stamp, agent_id))
                        self._set_state_locked(event_id, status, stamp, detail="receipt",
                                               http_status=None, keep_http=True)
                        self._audit_locked(
                            "receipt", agent_id, agent_id, event_id,
                            f"status={status} credits="
                            f"{'unknown' if not has_credits else 'reported'}", stamp)
                        self._commit()
            except Exception:
                self._conn.rollback()
                raise
            if pending is not None:
                raise pending
            if duplicate is not None:
                return duplicate
        view = self.event(event_id)
        view["duplicate"] = False
        view["slot_held"] = False
        return view

    def abandon(self, event_id: str, actor: str, reason: str,
                now: Optional[float] = None) -> dict:
        """Operator release of an unknown, merely-transported, or
        pending slot. Does not invent a result and does not requeue."""
        if not isinstance(event_id, str) or not event_id.startswith("wev_"):
            raise WakeStateError("event_id invalid")
        if actor != "operator":
            actor = _check_id(actor, "actor")
        if not isinstance(reason, str) or not reason.strip() or len(reason) > 200:
            raise WakeStateError("reason required")
        stamp = time.time() if now is None else float(now)
        with self._lock:
            self._begin()
            try:
                event = self._conn.execute(
                    "SELECT state, target_agent_id FROM events WHERE event_id=?",
                    (event_id,)).fetchone()
                if event is None:
                    raise WakeStateError("unknown event")
                if event["state"] not in ("unknown", "transport_accepted", "pending"):
                    raise WakeStateError(
                        f"cannot abandon state {event['state']}; slot not force-released")
                self._set_state_locked(event_id, "abandoned", stamp, detail="abandon",
                                       http_status=None, keep_http=True)
                self._audit_locked("abandon", actor, event["target_agent_id"], event_id,
                                   reason.strip(), stamp)
                self._commit()
            except Exception:
                self._conn.rollback()
                raise
        return self.event(event_id)

    def resolve_claimed_task(self, task_id: str, target_agent_id: str,
                             actor: str = "platform",
                             now: Optional[float] = None,
                             claim_attempt: Optional[int] = None,
                             before: Optional[float] = None) -> dict:
        """Resolve live wakes for a task the target just claimed.

        A claim proves the wake served its purpose: the seat read the
        task and took it. Any wake event for this (task_id,
        target_agent_id) still in a live state (queued / pending /
        transport_accepted / unknown / leased) is abandoned with detail
        "claimed; wake served", so the sweep never resends it into a
        fresh session that would bounce off the claim fence
        (rotation_silent_period) and burn a session for nothing.
        Terminal rows (completed / not_started / abandoned /
        lease_expired) are untouched, as are other tasks' and other
        agents' wakes. Returns {"task_id", "target_agent_id",
        "resolved": [event_ids]}.

        G1: "leased" is included. A POST still in flight when the
        claim lands is abandoned here; the late transport completion
        (_record_transport) already keeps a non-leased state instead
        of promoting it to pending, so the event never resurfaces
        for the sweep to resend.

        G2: the resolve intent is durably recorded FIRST (own
        transaction) and cleared only after the apply succeeds. If
        the apply raises, the intent stays pending and the sweep
        retries it via _drain_pending_resolutions_locked, so one
        transient engine failure cannot permanently lose the
        "already claimed" fact. The platform's best-effort hook may
        log and move on; the retry lives here.

        r4 boundary: ``before`` (the platform intent's created_at,
        i.e. the claim time) limits the resolve to wakes created at
        or before the claim. A lingering old intent cannot hurt a
        later re-queued round's fresh wakes. ``claim_attempt`` is
        accepted for the caller's audit trail; the time cutoff is
        the enforced boundary.
        """
        task_id = _check_id(task_id, "task_id")
        target_agent_id = _check_id(target_agent_id, "target_agent_id")
        if actor != "operator":
            actor = _check_id(actor, "actor")
        stamp = time.time() if now is None else float(now)
        self._record_pending_resolution(
            task_id, target_agent_id, stamp,
            claim_attempt=claim_attempt, before=before)
        # Apply may raise; the intent stays pending for sweep retry.
        resolved = self._apply_claim_resolution(
            task_id, target_agent_id, actor, stamp, before=before)
        self._clear_pending_resolution(
            task_id, target_agent_id, claim_attempt=claim_attempt)
        return {"task_id": task_id, "target_agent_id": target_agent_id,
                "resolved": resolved}

    def _record_pending_resolution(self, task_id: str, agent_id: str,
                                   stamp: float,
                                   claim_attempt: Optional[int] = None,
                                   before: Optional[float] = None) -> None:
        """Durably record a claim-resolution intent (G2).

        Own transaction, INSERT OR IGNORE. This is the durability
        anchor: it commits before the apply runs, so a failure in
        the apply cannot lose the notification. r5: keyed by
        (task_id, agent_id, claim_attempt), one row per actual claim,
        and the retry cutoff (``before``) is stored so a later retry
        uses the claim's own boundary, not a newer one.
        """
        with self._lock:
            self._begin()
            try:
                self._conn.execute(
                    "INSERT OR IGNORE INTO claim_resolutions"
                    " (task_id, agent_id, claim_attempt, created_at,"
                    " before_cutoff, attempts)"
                    " VALUES (?,?,?,?,?,0)",
                    (task_id, agent_id, int(claim_attempt or 0), stamp,
                     None if before is None else float(before)))
                self._commit()
            except Exception:
                self._conn.rollback()
                raise

    def _clear_pending_resolution(self, task_id: str, agent_id: str,
                                  claim_attempt: Optional[int] = None) -> None:
        """Clear a claim-resolution intent after a successful apply (G2).

        r5: deletes with the FULL unique key, so clearing one round
        never wipes another round's pending intent for the same task.
        """
        with self._lock:
            self._begin()
            try:
                self._conn.execute(
                    "DELETE FROM claim_resolutions"
                    " WHERE task_id=? AND agent_id=? AND claim_attempt=?",
                    (task_id, agent_id, int(claim_attempt or 0)))
                self._commit()
            except Exception:
                self._conn.rollback()
                raise

    def _apply_claim_resolution(self, task_id: str, target_agent_id: str,
                                actor: str, stamp: float,
                                before: Optional[float] = None) -> list:
        """Mark live wakes for a claimed (task, agent) as abandoned.

        Own lock + transaction. Includes the "leased" state (G1).
        Raises on failure; the caller keeps the pending intent so
        the sweep can retry it. ``before`` (r4 boundary): only
        resolve wakes created at or before this time, so a lingering
        old intent cannot hurt a later re-queued round's fresh wakes.
        """
        resolved = []
        with self._lock:
            self._begin()
            try:
                resolved = self._resolve_live_wakes_locked(
                    task_id, target_agent_id, actor, stamp, before=before)
                self._commit()
            except Exception:
                self._conn.rollback()
                raise
        return resolved

    def _resolve_live_wakes_locked(self, task_id: str, target_agent_id: str,
                                   actor: str, stamp: float,
                                   before: Optional[float] = None) -> list:
        """Mark matching live wakes abandoned. Caller holds the lock
        and an open transaction (no begin/commit here). ``before``:
        only wakes created at or before this time are resolved; newer
        wakes belong to a later round and must not be touched."""
        resolved = []
        rows = self._conn.execute(
            "SELECT event_id, state, payload, created_at FROM events"
            " WHERE target_agent_id=? AND state IN"
            " ('queued', 'pending', 'transport_accepted', 'unknown', 'leased')",
            (target_agent_id,)).fetchall()
        for row in rows:
            if before is not None and float(row["created_at"]) > float(before):
                continue
            try:
                payload = json.loads(row["payload"])
            except (ValueError, TypeError):
                continue
            if not isinstance(payload, dict):
                continue
            if payload.get("task_id") != task_id:
                continue
            self._set_state_locked(
                row["event_id"], "abandoned", stamp,
                detail="claimed; wake served", http_status=None,
                keep_http=True)
            self._audit_locked(
                "wake_resolved_claimed", actor, target_agent_id,
                row["event_id"],
                "task %s claimed by %s; wake served, no resend"
                % (task_id, target_agent_id), stamp)
            resolved.append(row["event_id"])
        return resolved

    def _drain_pending_resolutions_locked(self, stamp: float) -> list:
        """Retry claim resolutions whose first attempt failed (G2).

        Called from sweep, inside sweep's lock + transaction. For
        each pending intent, re-apply the resolve; on success delete
        the intent (even when nothing was left to resolve -- the live
        wakes may already be terminal). On failure bump attempts and
        keep the intent for the next sweep. A partially applied retry
        is benign: already-abandoned wakes are no longer live, so the
        next retry simply finds nothing left to do.
        """
        rows = self._conn.execute(
            "SELECT task_id, agent_id, claim_attempt, created_at,"
            " before_cutoff, attempts FROM claim_resolutions"
            " ORDER BY created_at").fetchall()
        retried = []
        for row in rows:
            task_id = row["task_id"]
            agent_id = row["agent_id"]
            claim_attempt = row["claim_attempt"]
            before = row["before_cutoff"]
            if before is None:
                before = float(row["created_at"])
            try:
                resolved = self._resolve_live_wakes_locked(
                    task_id, agent_id, "system", stamp,
                    before=float(before))
            except Exception as exc:  # noqa: BLE001 - one bad row must not stall the sweep
                self._conn.execute(
                    "UPDATE claim_resolutions SET attempts=attempts+1, last_error=?"
                    " WHERE task_id=? AND agent_id=? AND claim_attempt=?",
                    (str(exc)[:200], task_id, agent_id,
                     int(claim_attempt or 0)))
                self._audit_locked(
                    "wake_resolve_retry_failed", "system", agent_id, None,
                    "task %s resolve retry failed: %s"
                    % (task_id, str(exc)[:150]), stamp)
                continue
            self._conn.execute(
                "DELETE FROM claim_resolutions"
                " WHERE task_id=? AND agent_id=? AND claim_attempt=?",
                (task_id, agent_id, int(claim_attempt or 0)))
            self._audit_locked(
                "wake_resolved_claimed", "system", agent_id, None,
                "task %s pending resolve retried; resolved %s"
                % (task_id, resolved), stamp)
            retried.append((task_id, agent_id))
        return retried

    # -- reads ------------------------------------------------------------

    def quota(self, agent_id: str) -> dict:
        agent_id = self.resolve_agent_id(_check_id(agent_id, "agent_id"))
        with self._lock:
            row = self._conn.execute("SELECT * FROM agents WHERE agent_id=?",
                                     (agent_id,)).fetchone()
            if row is None:
                raise WakeRouteError("unknown agent")
            held = self._held_locked(agent_id)
        credits_unknown = row["credits_mode"] != "metered" or not row["credits_complete"]
        out = {
            "agent_id": agent_id,
            "revoked": bool(row["revoked"]),
            "transport": row["transport"],
            "scopes": row["scopes"].split(","),
            "max_concurrency": row["max_concurrency"],
            "slots_held": held,
            "calls_started": row["calls_started"],
            "calls_limit": row["max_calls"],
            "trigger_authorized": bool(row["trigger_authorized"]),
            "credits": "unknown" if credits_unknown else int(row["credits_reported"]),
            "budget_is_verified_balance": False,
        }
        if not credits_unknown:
            out["credits_source"] = "completion_receipts"
            out["credit_limit"] = row["credit_limit"]
        return out

    def event(self, event_id: str) -> dict:
        with self._lock:
            row = self._conn.execute(
                "SELECT e.*, d.http_status, d.detail AS delivery_detail "
                "FROM events e LEFT JOIN deliveries d ON d.event_id=e.event_id "
                "WHERE e.event_id=?", (event_id,)).fetchone()
            if row is None:
                raise WakeStateError("unknown event")
            return _public_event(row)

    def list_events(self, agent_id: str, secret: str, after_cursor: int = 0,
                    limit: int = 50) -> dict:
        """Permission-isolated read. Does not release slots or count a call."""
        agent_id = self.resolve_agent_id(_check_id(agent_id, "agent_id"))
        if not isinstance(after_cursor, int) or after_cursor < 0:
            raise WakeError("cursor invalid")
        if not isinstance(limit, int) or limit < 1 or limit > 100:
            raise WakeError("limit invalid")
        with self._lock:
            self._require_secret(agent_id, secret)
            rows = self._conn.execute(
                "SELECT e.*, d.http_status, d.detail AS delivery_detail "
                "FROM events e LEFT JOIN deliveries d ON d.event_id=e.event_id "
                "WHERE e.target_agent_id=? AND e.seq>? ORDER BY e.seq LIMIT ?",
                (agent_id, after_cursor, limit)).fetchall()
        return {"agent_id": agent_id, "events": [_public_event(r) for r in rows]}

    def ack_cursor(self, agent_id: str, secret: str, cursor: int,
                   now: Optional[float] = None) -> dict:
        agent_id = self.resolve_agent_id(_check_id(agent_id, "agent_id"), now)
        if not isinstance(cursor, int) or cursor < 0:
            raise WakeError("cursor invalid")
        stamp = time.time() if now is None else float(now)
        with self._lock:
            self._require_secret(agent_id, secret)
            self._begin()
            try:
                self._conn.execute(
                    "INSERT INTO read_cursors (agent_id, cursor, updated_at) VALUES (?,?,?) "
                    "ON CONFLICT(agent_id) DO UPDATE SET cursor=excluded.cursor, updated_at=excluded.updated_at "
                    "WHERE excluded.cursor>=read_cursors.cursor",
                    (agent_id, cursor, stamp))
                self._commit()
            except Exception:
                self._conn.rollback()
                raise
            row = self._conn.execute(
                "SELECT cursor FROM read_cursors WHERE agent_id=?", (agent_id,)).fetchone()
        return {"agent_id": agent_id, "cursor": row["cursor"]}

    def audit(self, limit: int = 50) -> list:
        if not isinstance(limit, int) or limit < 1 or limit > 200:
            raise WakeError("limit invalid")
        with self._lock:
            rows = self._conn.execute(
                "SELECT id, at, actor, action, agent_id, event_id, detail "
                "FROM audit ORDER BY id DESC LIMIT ?", (limit,)).fetchall()
        return [dict(r) for r in rows]

    def held_slots(self, agent_id: str) -> int:
        agent_id = self.resolve_agent_id(_check_id(agent_id, "agent_id"))
        with self._lock:
            return self._held_locked(agent_id)

    # -- internals --------------------------------------------------------

    def _agent_locked(self, agent_id: str):
        return self._conn.execute(
            "SELECT * FROM agents WHERE agent_id=?", (agent_id,)).fetchone()

    def _require_secret(self, agent_id: str, secret: str) -> None:
        row = self._conn.execute(
            "SELECT secret FROM agents WHERE agent_id=?", (agent_id,)).fetchone()
        if row is None or not isinstance(secret, str) or len(secret) != len(row["secret"]):
            raise WakeAuthError("permission denied")
        if not hmac.compare_digest(row["secret"], secret):
            raise WakeAuthError("permission denied")

    def _held_locked(self, agent_id: str) -> int:
        # Delivery-only slot: only a POST still in flight ("leased")
        # holds a slot. A pending wake (transport done, awaiting a
        # receipt) holds nothing, so the seat's max_concurrency no
        # longer blocks the next wake.
        row = self._conn.execute(
            "SELECT COUNT(*) AS n FROM deliveries WHERE agent_id=? AND state IN "
            "('leased')", (agent_id,)).fetchone()
        return int(row["n"])

    def _next_seq_locked(self) -> int:
        row = self._conn.execute("SELECT v FROM meta WHERE k='seq'").fetchone()
        current = 0 if row is None else int(row["v"])
        nxt = current + 1
        self._conn.execute(
            "INSERT INTO meta (k, v) VALUES ('seq', ?) "
            "ON CONFLICT(k) DO UPDATE SET v=excluded.v", (str(nxt),))
        return nxt

    def _profile_key(self, agent_id: str) -> str:
        return "outbound:" + agent_id

    def _read_profile_locked(self, agent_id: str) -> dict:
        row = self._conn.execute(
            "SELECT v FROM meta WHERE k=?", (self._profile_key(agent_id),)).fetchone()
        if row is None:
            return {}
        try:
            data = json.loads(row["v"])
        except json.JSONDecodeError:
            return {}
        return data if isinstance(data, dict) else {}

    def _profile(self, agent_id: str) -> dict:
        agent_id = self.resolve_agent_id(agent_id)
        with self._lock:
            return self._read_profile_locked(agent_id)

    def _rate_open_locked(self, agent_id: str, profile: dict, now: float) -> bool:
        limit = int(profile.get("rate_limit") or 0)
        if limit < 1:
            return True
        window = int(profile.get("window_seconds") or 60)
        cutoff = now - window
        row = self._conn.execute(
            "SELECT COUNT(*) AS n FROM deliveries WHERE agent_id=? AND leased_at IS NOT NULL "
            "AND leased_at>?", (agent_id, cutoff)).fetchone()
        return int(row["n"]) < limit

    def _budget_open_locked(self, agent_id: str, profile: dict, now: float) -> bool:
        limit = int(profile.get("daily_budget") or 0)
        if limit < 1:
            return True
        window = int(profile.get("budget_window_seconds") or 86400)
        cutoff = now - window
        row = self._conn.execute(
            "SELECT COUNT(*) AS n FROM deliveries WHERE agent_id=? AND leased_at IS NOT NULL "
            "AND leased_at>?", (agent_id, cutoff)).fetchone()
        return int(row["n"]) < limit

    def _profile_ready_locked(self, agent, profile: dict, now: float) -> bool:
        """Whitelist, opaque-header presence, and the rate window. No HTTP."""
        agent_id = agent["agent_id"]
        allow = profile.get("allowlist") or []
        if allow and agent_id not in allow:
            return False
        if profile.get("payload_mode") == "minimal":
            if profile.get("auth_mode") != "opaque_header":
                return False
            if not profile.get("header_name") or not profile.get("header_value"):
                return False
        if not self._rate_open_locked(agent_id, profile, now):
            queued = self._conn.execute(
                "SELECT event_id FROM events WHERE target_agent_id=? AND state='queued' LIMIT 1",
                (agent_id,)).fetchone()
            if queued is not None:
                self._audit_locked(
                    "rate_limited", "system", agent_id, queued["event_id"],
                    "window held; not sent", now)
            return False
        if not self._budget_open_locked(agent_id, profile, now):
            queued = self._conn.execute(
                "SELECT event_id FROM events WHERE target_agent_id=? AND state='queued' LIMIT 1",
                (agent_id,)).fetchone()
            if queued is not None:
                self._audit_locked(
                    "rate_limited", "system", agent_id, queued["event_id"],
                    "daily budget held; not sent", now)
            return False
        return True

    def _credits_block_locked(self, agent) -> bool:
        if agent["credits_mode"] != "metered" or not agent["credits_complete"]:
            return False
        if agent["credit_limit"] is None:
            return False
        return int(agent["credits_reported"]) >= int(agent["credit_limit"])

    def _finish_pump(self, now: float) -> None:
        try:
            with self._lock:
                self._pumps_in_flight = max(0, self._pumps_in_flight - 1)
                if self._pumps_in_flight > 0:
                    return
                try:
                    self._begin()
                except sqlite3.Error:
                    return
                try:
                    stopped = self._meta_locked("pump_stopped", "0") == "1"
                    leased = self._conn.execute(
                        "SELECT COUNT(*) AS n FROM deliveries WHERE state='leased'"
                    ).fetchone()["n"]
                    if leased:
                        self._set_meta_locked("pump_phase", "running")
                    else:
                        self._set_meta_locked(
                            "pump_phase", "stopped" if stopped else "idle")
                    self._commit()
                except Exception:
                    try:
                        self._conn.rollback()
                    except sqlite3.Error:
                        pass
        except Exception:
            return

    def _meta_locked(self, key: str, default=None):
        row = self._conn.execute(
            "SELECT v FROM meta WHERE k=?", (key,)).fetchone()
        if row is None:
            return default
        return row["v"]

    def _set_meta_locked(self, key: str, value: str) -> None:
        self._conn.execute(
            "INSERT INTO meta (k, v) VALUES (?, ?) "
            "ON CONFLICT(k) DO UPDATE SET v=excluded.v",
            (key, str(value)))

    def _release_expired_slots_locked(self, stamp: float, commit: bool = True) -> list:
        """Release held slots whose lease ended with no signed receipt.

        The caller holds the engine lock. When commit is false, the caller
        already has a transaction. Does not POST and does not requeue.
        """
        if commit:
            self._begin()
        released = []
        try:
            rows = self._conn.execute(
                "SELECT d.event_id, d.agent_id, d.leased_at, d.transport_at, "
                "a.slot_lease_seconds "
                "FROM deliveries d JOIN agents a ON a.agent_id=d.agent_id "
                "WHERE d.state IN ('leased', 'transport_accepted', 'unknown')"
            ).fetchall()
            for row in rows:
                started = row["transport_at"] if row["transport_at"] is not None else row["leased_at"]
                if started is None:
                    continue
                lease = float(row["slot_lease_seconds"])
                if stamp - float(started) < lease:
                    continue
                receipt = self._conn.execute(
                    "SELECT 1 AS n FROM receipts WHERE event_id=?",
                    (row["event_id"],)).fetchone()
                if receipt is not None:
                    continue
                self._set_state_locked(
                    row["event_id"], "lease_expired", stamp,
                    detail="no signed receipt", http_status=None, keep_http=True)
                self._audit_locked(
                    "slot_lease_release", "system", row["agent_id"], row["event_id"],
                    "no signed receipt; slot released", stamp)
                released.append(row["event_id"])
            if commit:
                self._commit()
        except Exception:
            if commit:
                self._conn.rollback()
            raise
        return released

    def _lease_batch(self, now: float) -> list:
        leased = []
        self._begin()
        try:
            if self._meta_locked("pump_stopped", "0") == "1":
                self._commit()
                return []
            agents = self._conn.execute(
                "SELECT * FROM agents WHERE revoked=0 ORDER BY agent_id").fetchall()
            for agent in agents:
                if not agent["trigger_authorized"] or not agent["webhook_url"]:
                    continue
                if _placeholder_host(agent["webhook_url"]):
                    continue
                profile = self._read_profile_locked(agent["agent_id"])
                if not self._profile_ready_locked(agent, profile, now):
                    continue
                if agent["calls_started"] >= agent["max_calls"]:
                    continue
                if self._credits_block_locked(agent):
                    continue
                room = agent["max_concurrency"] - self._held_locked(agent["agent_id"])
                if room < 1:
                    continue
                room = min(room, agent["max_calls"] - agent["calls_started"])
                rows = self._conn.execute(
                    "SELECT * FROM events WHERE target_agent_id=? AND state='queued' "
                    "ORDER BY seq LIMIT ?", (agent["agent_id"], room)).fetchall()
                for event in rows:
                    if not self._rate_open_locked(agent["agent_id"], profile, now):
                        self._audit_locked(
                            "rate_limited", "system", agent["agent_id"], event["event_id"],
                            "window held; not sent", now)
                        break
                    if not self._budget_open_locked(agent["agent_id"], profile, now):
                        self._audit_locked(
                            "rate_limited", "system", agent["agent_id"], event["event_id"],
                            "daily budget held; not sent", now)
                        break
                    if profile.get("payload_mode") == "minimal":
                        try:
                            _minimal_body(dict(event))
                        except (WakeError, json.JSONDecodeError):
                            self._audit_locked(
                                "reject", "system", agent["agent_id"], event["event_id"],
                                "minimal_payload_refused", now)
                            continue
                    self._conn.execute(
                        "UPDATE events SET state='leased', updated_at=? WHERE event_id=? AND state='queued'",
                        (now, event["event_id"]))
                    self._conn.execute(
                        "INSERT INTO deliveries (event_id, agent_id, state, attempt_count, leased_at)"
                        " VALUES (?,?, 'leased', 1, ?)",
                        (event["event_id"], agent["agent_id"], now))
                    self._conn.execute(
                        "UPDATE agents SET calls_started=calls_started+1, updated_at=? WHERE agent_id=?",
                        (now, agent["agent_id"]))
                    self._audit_locked("lease", "system", agent["agent_id"], event["event_id"],
                                       "slot held before transport", now)
                    fresh = self._conn.execute(
                        "SELECT * FROM events WHERE event_id=?", (event["event_id"],)).fetchone()
                    leased.append({"event": dict(fresh), "agent": dict(agent),
                                   "profile": profile})
            if leased:
                generation = int(self._meta_locked("pump_generation", "0") or "0") + 1
                self._set_meta_locked("pump_generation", str(generation))
                self._set_meta_locked("pump_phase", "running")
            self._commit()
        except Exception:
            self._conn.rollback()
            raise
        return leased

    def _record_transport(self, event_id: str, attempt: dict, now: float) -> dict:
        status = attempt.get("http_status")
        with self._lock:
            self._begin()
            try:
                row = self._conn.execute(
                    "SELECT state FROM deliveries WHERE event_id=?", (event_id,)).fetchone()
                if row is None:
                    self._commit()
                    raise WakeStateError("missing delivery")
                if row["state"] != "leased":
                    # Timed out, recovered, or lease-released while the POST
                    # was in flight. Keep that state. Do not promote or resend.
                    self._conn.execute(
                        "UPDATE deliveries SET http_status=?, detail=? WHERE event_id=?",
                        (status, "late_transport_ignored", event_id))
                    self._audit_locked("late_transport", "system", None, event_id,
                                       f"http={status} state_kept={row['state']}", now)
                    self._commit()
                    view = self._event_locked(event_id)
                    view["slot_held"] = view["state"] in HELD_STATES
                    return view
                if isinstance(status, int) and 200 <= status < 300:
                    # Delivery-only slot: the POST is done, so the slot
                    # is released now. The event waits in "pending"
                    # (woken but not claimed) for a signed receipt;
                    # the pending timeout, not the slot lease, is the
                    # stall detector from here on.
                    new_state = "pending"
                    detail = "http_accepted_not_complete"
                else:
                    # Failure/timeout also releases the slot, with the
                    # same pending-timeout resend (backoff) as a 2xx.
                    # The error stays on the delivery row.
                    new_state = "pending"
                    detail = attempt.get("error") or f"http_{status}"
                self._set_state_locked(event_id, new_state, now, detail=detail,
                                       http_status=status if isinstance(status, int) else None,
                                       keep_http=False)
                self._audit_locked("transport", "system", None, event_id,
                                   f"state={new_state} http={status}", now)
                self._commit()
            except Exception:
                self._conn.rollback()
                raise
            view = self._event_locked(event_id)
        view["slot_held"] = view["state"] in HELD_STATES
        view["execution_complete"] = False
        return view

    def _set_state_locked(self, event_id: str, state: str, now: float, *,
                          detail: str, http_status, keep_http: bool) -> None:
        self._conn.execute(
            "UPDATE events SET state=?, updated_at=? WHERE event_id=?",
            (state, now, event_id))
        if keep_http:
            self._conn.execute(
                "UPDATE deliveries SET state=?, detail=?, resolved_at=?,"
                " transport_at=COALESCE(transport_at, leased_at) WHERE event_id=?",
                (state, detail, now if state in TERMINAL_STATES or state == "unknown" else None,
                 event_id))
        else:
            self._conn.execute(
                "UPDATE deliveries SET state=?, http_status=?, detail=?, transport_at=? WHERE event_id=?",
                (state, http_status, detail, now, event_id))

    def _event_locked(self, event_id: str) -> dict:
        row = self._conn.execute(
            "SELECT e.*, d.http_status, d.detail AS delivery_detail "
            "FROM events e LEFT JOIN deliveries d ON d.event_id=e.event_id "
            "WHERE e.event_id=?", (event_id,)).fetchone()
        return _public_event(row)

    def _audit_locked(self, action, actor, agent_id, event_id, detail, now) -> None:
        safe = str(detail)[:300]
        self._conn.execute(
            "INSERT INTO audit (at, actor, action, agent_id, event_id, detail) VALUES (?,?,?,?,?,?)",
            (now, actor, action, agent_id, event_id, safe))

    def _note(self, action, actor, agent_id, detail, now) -> None:
        with self._lock:
            self._begin()
            try:
                self._audit_locked(action, actor, agent_id, None, detail, now)
                self._commit()
            except Exception:
                self._conn.rollback()
                raise


def register_webhook_agent(engine: "AgentWakeEngine", config: dict, secret: str,
                           now: Optional[float] = None) -> dict:
    """Register one webhook agent from a generic document.

    The document must not contain a secret. The caller resolves
    ``secret_env`` (or any other store) and passes the secret in.
    No vendor id is special.
    """
    if not isinstance(config, dict):
        raise WakeConfigError("config must be an object")
    if "secret" in config or "token" in config or "password" in config:
        raise WakeConfigError("secret must not be stored in the config document")
    scopes = config.get("scopes", EVENT_KINDS)
    armed = config.get("trigger_authorized", False)
    if not isinstance(armed, bool):
        raise WakeConfigError("trigger_authorized must be bool")
    return engine.register_agent(
        config.get("agent_id"),
        webhook_url=config.get("webhook_url"),
        secret=secret,
        scopes=scopes,
        max_concurrency=int(config.get("max_concurrency", 1)),
        max_calls=int(config.get("max_calls", 100)),
        credits=config.get("credits", "unavailable"),
        credit_limit=config.get("credit_limit"),
        timeout_seconds=config.get("timeout_seconds"),
        slot_lease_seconds=config.get("slot_lease_seconds"),
        transport=config.get("transport", "webhook"),
        trigger_authorized=armed,
        now=now,
    )


def recover_independent_store(path: str, *, now: Optional[float] = None) -> dict:
    """Reopen one wake file. Does not open the platform database and does not POST."""
    _refuse_platform_db(path)
    engine = AgentWakeEngine(path, now=now)
    try:
        report = engine.recovery_report()
    finally:
        engine.close()
    report["reopened"] = True
    return report


def _public_event(row) -> dict:
    payload = json.loads(row["payload"])
    return {
        "event_id": row["event_id"],
        "cursor": row["seq"],
        "kind": row["kind"],
        "target_agent_id": row["target_agent_id"],
        "source_agent_id": row["source_agent_id"],
        "source_ref": row["source_ref"],
        "state": row["state"],
        "created_at": row["created_at"],
        "payload": payload,
        "http_status": row["http_status"],
        "slot_held": row["state"] in HELD_STATES,
        "execution_complete": row["state"] == "completed",
    }


_SCHEMA = f"""
CREATE TABLE IF NOT EXISTS meta (
    k TEXT PRIMARY KEY,
    v TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS agents (
    agent_id TEXT PRIMARY KEY,
    transport TEXT NOT NULL,
    webhook_url TEXT,
    secret TEXT NOT NULL,
    scopes TEXT NOT NULL,
    max_concurrency INTEGER NOT NULL,
    max_calls INTEGER NOT NULL,
    calls_started INTEGER NOT NULL DEFAULT 0,
    credits_mode TEXT NOT NULL,
    credit_limit INTEGER,
    credits_reported INTEGER NOT NULL DEFAULT 0,
    credits_complete INTEGER NOT NULL DEFAULT 1,
    revoked INTEGER NOT NULL DEFAULT 0,
    revoked_at REAL,
    trigger_authorized INTEGER NOT NULL DEFAULT 1,
    timeout_seconds REAL NOT NULL,
    slot_lease_seconds REAL NOT NULL DEFAULT {int(DEFAULT_SLOT_LEASE_SECONDS)},
    created_at REAL NOT NULL,
    updated_at REAL NOT NULL
);
CREATE TABLE IF NOT EXISTS agent_id_aliases (
    old_agent_id TEXT PRIMARY KEY,
    new_agent_id TEXT NOT NULL,
    created_at REAL NOT NULL,
    expires_at REAL NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_agent_id_aliases_expiry
    ON agent_id_aliases(expires_at);
CREATE TABLE IF NOT EXISTS events (
    event_id TEXT PRIMARY KEY,
    seq INTEGER NOT NULL UNIQUE,
    idempotency_key TEXT NOT NULL UNIQUE,
    kind TEXT NOT NULL,
    target_agent_id TEXT NOT NULL,
    source_agent_id TEXT NOT NULL,
    source_ref TEXT NOT NULL,
    payload TEXT NOT NULL,
    state TEXT NOT NULL,
    created_at REAL NOT NULL,
    updated_at REAL NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_events_target_seq ON events(target_agent_id, seq);
CREATE TABLE IF NOT EXISTS event_idempotency_aliases (
    alias_key TEXT PRIMARY KEY,
    event_id TEXT NOT NULL,
    created_at REAL NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_event_idempotency_aliases_event
    ON event_idempotency_aliases(event_id);
CREATE TABLE IF NOT EXISTS deliveries (
    event_id TEXT PRIMARY KEY,
    agent_id TEXT NOT NULL,
    state TEXT NOT NULL,
    http_status INTEGER,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    leased_at REAL,
    transport_at REAL,
    resolved_at REAL,
    detail TEXT
);
CREATE INDEX IF NOT EXISTS idx_deliveries_agent_state ON deliveries(agent_id, state);
CREATE TABLE IF NOT EXISTS receipts (
    event_id TEXT PRIMARY KEY,
    status TEXT NOT NULL,
    result_ref TEXT,
    credits INTEGER,
    raw_has_credits INTEGER NOT NULL,
    received_at REAL NOT NULL
);
CREATE TABLE IF NOT EXISTS audit (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    at REAL NOT NULL,
    actor TEXT NOT NULL,
    action TEXT NOT NULL,
    agent_id TEXT,
    event_id TEXT,
    detail TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS read_cursors (
    agent_id TEXT PRIMARY KEY,
    cursor INTEGER NOT NULL,
    updated_at REAL NOT NULL
);
CREATE TABLE IF NOT EXISTS claim_resolutions (
    task_id TEXT NOT NULL,
    agent_id TEXT NOT NULL,
    claim_attempt INTEGER NOT NULL DEFAULT 0,
    created_at REAL NOT NULL,
    before_cutoff REAL,
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    PRIMARY KEY (task_id, agent_id, claim_attempt)
);
"""
