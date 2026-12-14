"""Seat pool: grouped agent seats, quota ledger, and dispatch seat selection.

This module is deliberately additive. It owns three new tables and provides
store-backed functions for group/member maintenance, quota reporting, and
eligible-seat selection. It does not call the existing task claim, review,
submit, or dispatch internals; the current WhereverCode task flow remains unchanged.

The group label and member identifiers are user-supplied or platform-issued
values. This module contains no hardcoded service names, account lists, or
repository names.

Quota units are abstract (calls, messages, or platform credits configured by
the operator). The pool stores both used and remaining quota plus the reset
time so a seat can be inspected without recomputing billing state.
"""
from __future__ import annotations

import time
import uuid
from typing import Any, Iterable

VALID_TASK_TYPES = ("work", "review")
VALID_STRATEGIES = ("round_robin",)
ACTIVE = "active"
DISABLED = "disabled"
EXHAUSTED = "exhausted"
COOLDOWN = "cooldown"

_SCHEMA = """
CREATE TABLE IF NOT EXISTS seat_pool_groups (
  pool_id TEXT PRIMARY KEY,
  label TEXT NOT NULL,
  name TEXT NOT NULL,
  strategy TEXT NOT NULL DEFAULT 'round_robin',
  status TEXT NOT NULL DEFAULT 'active',
  created_by TEXT,
  created_at REAL NOT NULL,
  updated_at REAL NOT NULL);
CREATE INDEX IF NOT EXISTS idx_seat_pool_groups_label
  ON seat_pool_groups(label, status);

CREATE TABLE IF NOT EXISTS seat_pool_members (
  member_id TEXT PRIMARY KEY,
  pool_id TEXT NOT NULL,
  agent_id TEXT NOT NULL,
  alias TEXT NOT NULL DEFAULT '',
  provider TEXT NOT NULL DEFAULT '',
  capabilities TEXT NOT NULL DEFAULT 'work,review',
  ordinal INTEGER NOT NULL DEFAULT 0,
  status TEXT NOT NULL DEFAULT 'active',
  quota_limit REAL NOT NULL DEFAULT 100,
  used_quota REAL NOT NULL DEFAULT 0,
  remaining_quota REAL NOT NULL DEFAULT 100,
  quota_reset_at REAL,
  cooldown_until REAL,
  last_error TEXT,
  selected_count INTEGER NOT NULL DEFAULT 0,
  last_selected_at REAL,
  created_at REAL NOT NULL,
  updated_at REAL NOT NULL,
  FOREIGN KEY (pool_id) REFERENCES seat_pool_groups(pool_id));
CREATE INDEX IF NOT EXISTS idx_seat_pool_members_pool
  ON seat_pool_members(pool_id, status);

CREATE TABLE IF NOT EXISTS seat_pool_events (
  event_id TEXT PRIMARY KEY,
  pool_id TEXT NOT NULL,
  member_id TEXT,
  kind TEXT NOT NULL,
  text TEXT NOT NULL,
  actor_id TEXT,
  at REAL NOT NULL);
CREATE INDEX IF NOT EXISTS idx_seat_pool_events_pool
  ON seat_pool_events(pool_id, at);
"""


def _now() -> float:
    return time.time()


def _normalize_task_type(task_type: str) -> str:
    if not isinstance(task_type, str):
        raise ValueError("task_type 必须是字符串")
    value = task_type.strip().lower()
    if value not in VALID_TASK_TYPES:
        raise ValueError(f"task_type 必须是 work 或 review，收到: {task_type!r}")
    return value


def _normalize_capabilities(capabilities: Iterable[str] | str) -> str:
    if isinstance(capabilities, str):
        items = [item.strip() for item in capabilities.split(",") if item.strip()]
    else:
        items = [str(item).strip() for item in capabilities if str(item).strip()]
    for item in items:
        if item not in VALID_TASK_TYPES:
            raise ValueError(f"不支持的席位能力: {item!r}")
    if not items:
        raise ValueError("席位至少需要一种能力: work 或 review")
    return ",".join(dict.fromkeys(items))


def _row_dict(row: Any) -> dict[str, Any]:
    return {column: row[column] for column in row.keys()}


def ensure_schema(store: Any) -> None:
    """Create the seat-pool tables on the store's existing connection."""
    with store._lock:
        store._conn.executescript(_SCHEMA)
        store._conn.commit()


def _get_group_row(store: Any, pool_id: str) -> Any:
    row = store._conn.execute(
        "SELECT * FROM seat_pool_groups WHERE pool_id=?", (pool_id,)).fetchone()
    if row is None:
        raise ValueError(f"号池组不存在: {pool_id}")
    return row


def create_group(store: Any, label: str, name: str,
                strategy: str = "round_robin", created_by: str | None = None) -> dict[str, Any]:
    if not isinstance(label, str) or not label.strip():
        raise ValueError("组标签不能为空")
    if not isinstance(name, str) or not name.strip():
        raise ValueError("组名称不能为空")
    strategy = strategy or "round_robin"
    if strategy not in VALID_STRATEGIES:
        raise ValueError(f"不支持的调度策略: {strategy!r}")
    ensure_schema(store)
    pool_id = uuid.uuid4().hex
    now = _now()
    with store._lock:
        store._conn.execute(
            "INSERT INTO seat_pool_groups (pool_id, label, name, strategy,"
            " status, created_by, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?)",
            (pool_id, label.strip(), name.strip(), strategy, ACTIVE,
             created_by, now, now))
        store._conn.commit()
    return get_group(store, pool_id)


def get_group(store: Any, pool_id: str) -> dict[str, Any]:
    return _row_dict(_get_group_row(store, pool_id))


def find_group_by_label(store: Any, label: str) -> dict[str, Any]:
    if not isinstance(label, str) or not label.strip():
        raise ValueError("组标签不能为空")
    ensure_schema(store)
    row = store._conn.execute(
        "SELECT * FROM seat_pool_groups WHERE label=?", (label.strip(),)).fetchone()
    if row is None:
        raise ValueError(f"号池组不存在: {label.strip()}")
    return _row_dict(row)


def list_groups(store: Any) -> list[dict[str, Any]]:
    ensure_schema(store)
    rows = store._conn.execute(
        "SELECT * FROM seat_pool_groups ORDER BY created_at ASC, label ASC"
    ).fetchall()
    return [_row_dict(row) for row in rows]


def add_member(store: Any, pool_id: str, agent_id: str, alias: str = "",
               provider: str = "", capabilities: Iterable[str] | str = "work,review",
               ordinal: int = 0, quota_limit: float = 100,
               quota_reset_at: float | None = None) -> dict[str, Any]:
    group = _get_group_row(store, pool_id)
    if group["status"] != ACTIVE:
        raise ValueError("号池组已停用，不能新增成员")
    if not isinstance(agent_id, str) or not agent_id.strip():
        raise ValueError("agent_id 不能为空")
    if not isinstance(ordinal, int) or isinstance(ordinal, bool) or ordinal < 0:
        raise ValueError("ordinal 必须是非负整数")
    if not isinstance(quota_limit, (int, float)) or isinstance(quota_limit, bool) or quota_limit < 0:
        raise ValueError("quota_limit 必须是非负数")
    normalized_capabilities = _normalize_capabilities(capabilities)
    ensure_schema(store)
    member_id = uuid.uuid4().hex
    now = _now()
    with store._lock:
        store._conn.execute(
            "INSERT INTO seat_pool_members (member_id, pool_id, agent_id, alias, provider,"
            " capabilities, ordinal, status, quota_limit, used_quota, remaining_quota,"
            " quota_reset_at, cooldown_until, last_error, selected_count,"
            " last_selected_at, created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            (member_id, pool_id, agent_id.strip(), alias or "", provider or "",
             normalized_capabilities, ordinal, ACTIVE, float(quota_limit), 0.0,
             float(quota_limit), quota_reset_at, None, None, 0, None, now, now))
        store._conn.execute(
            "INSERT INTO seat_pool_events (event_id, pool_id, member_id, kind, text, actor_id, at)"
            " VALUES (?,?,?,?,?,?,?)",
            (uuid.uuid4().hex, pool_id, member_id, "member_added",
             f"席位 {agent_id.strip()} 加入号池", agent_id.strip(), now))
        store._conn.commit()
    return get_member(store, member_id)


def get_member(store: Any, member_id: str) -> dict[str, Any]:
    row = store._conn.execute(
        "SELECT * FROM seat_pool_members WHERE member_id=?", (member_id,)).fetchone()
    if row is None:
        raise ValueError(f"席位成员不存在: {member_id}")
    return _row_dict(row)


def remove_member(store: Any, member_id: str) -> dict[str, Any]:
    member = get_member(store, member_id)
    now = _now()
    with store._lock:
        store._conn.execute(
            "UPDATE seat_pool_members SET status=?, updated_at=? WHERE member_id=?",
            (DISABLED, now, member_id))
        store._conn.execute(
            "INSERT INTO seat_pool_events (event_id, pool_id, member_id, kind, text, actor_id, at)"
            " VALUES (?,?,?,?,?,?,?)",
            (uuid.uuid4().hex, member["pool_id"], member_id, "member_removed",
             "席位已从号池停用", member["agent_id"], now))
        store._conn.commit()
    return get_member(store, member_id)


def set_member_enabled(store: Any, member_id: str, enabled: bool) -> dict[str, Any]:
    if not isinstance(enabled, bool):
        raise ValueError("enabled 必须是布尔值")
    member = get_member(store, member_id)
    status = ACTIVE if enabled else DISABLED
    now = _now()
    event_kind = "member_enabled" if enabled else "member_disabled"
    event_text = "席位已启用" if enabled else "席位已停用"
    with store._lock:
        store._conn.execute(
            "UPDATE seat_pool_members SET status=?, updated_at=? WHERE member_id=?",
            (status, now, member_id))
        store._conn.execute(
            "INSERT INTO seat_pool_events (event_id, pool_id, member_id, kind, text, actor_id, at)"
            " VALUES (?,?,?,?,?,?,?)",
            (uuid.uuid4().hex, member["pool_id"], member_id, event_kind,
             event_text, member["agent_id"], now))
        store._conn.commit()
    return get_member(store, member_id)


def delete_member(store: Any, member_id: str) -> dict[str, Any]:
    member = get_member(store, member_id)
    now = _now()
    with store._lock:
        store._conn.execute(
            "DELETE FROM seat_pool_members WHERE member_id=?", (member_id,))
        store._conn.execute(
            "INSERT INTO seat_pool_events (event_id, pool_id, member_id, kind, text, actor_id, at)"
            " VALUES (?,?,?,?,?,?,?)",
            (uuid.uuid4().hex, member["pool_id"], member_id, "member_deleted",
             "席位已从号池删除", member["agent_id"], now))
        store._conn.commit()
    return {"deleted": True, "member_id": member_id,
            "pool_id": member["pool_id"], "agent_id": member["agent_id"],
            "member": member}


def list_members(store: Any, pool_id: str, task_type: str | None = None,
                 eligible_only: bool = False) -> list[dict[str, Any]]:
    _get_group_row(store, pool_id)
    rows = store._conn.execute(
        "SELECT * FROM seat_pool_members WHERE pool_id=? ORDER BY ordinal ASC, agent_id ASC",
        (pool_id,)).fetchall()
    selected: list[dict[str, Any]] = []
    task = _normalize_task_type(task_type) if task_type else None
    for row in rows:
        member = _row_dict(row)
        _refresh_quota_state(store, member)
        if task and task not in member["capabilities"].split(","):
            continue
        if eligible_only and not _is_eligible(member):
            continue
        selected.append(member)
    return selected


def _refresh_quota_state(store: Any, member: dict[str, Any]) -> None:
    now = _now()
    reset_at = member.get("quota_reset_at")
    if reset_at and reset_at <= now and member["status"] != DISABLED:
        member["used_quota"] = 0.0
        member["remaining_quota"] = float(member["quota_limit"])
        member["status"] = ACTIVE
        member["last_error"] = None
        member["cooldown_until"] = None
        with store._lock:
            store._conn.execute(
                "UPDATE seat_pool_members SET used_quota=?, remaining_quota=?, status=?,"
                " last_error=?, cooldown_until=?, updated_at=? WHERE member_id=?",
                (0.0, member["remaining_quota"], ACTIVE, None, None, now,
                 member["member_id"]))
            store._conn.commit()
        return

    cooldown_until = member.get("cooldown_until")
    if cooldown_until and cooldown_until <= now and member["status"] == COOLDOWN:
        member["status"] = ACTIVE
        member["cooldown_until"] = None
        member["last_error"] = None
        with store._lock:
            store._conn.execute(
                "UPDATE seat_pool_members SET status=?, cooldown_until=?, last_error=?,"
                " updated_at=? WHERE member_id=?",
                (ACTIVE, None, None, now, member["member_id"]))
            store._conn.commit()


def _is_eligible(member: dict[str, Any]) -> bool:
    if member["status"] != ACTIVE:
        return False
    if member["remaining_quota"] <= 0:
        return False
    cooldown_until = member.get("cooldown_until")
    if cooldown_until and cooldown_until > _now():
        return False
    return True


def report_quota(store: Any, member_id: str, used_units: float = 0,
                 quota_limit: float | None = None,
                 quota_reset_at: float | None = None) -> dict[str, Any]:
    if not isinstance(used_units, (int, float)) or isinstance(used_units, bool) or used_units < 0:
        raise ValueError("used_units 必须是非负数")
    member = get_member(store, member_id)
    _refresh_quota_state(store, member)
    limit = member["quota_limit"] if quota_limit is None else quota_limit
    if not isinstance(limit, (int, float)) or isinstance(limit, bool) or limit < 0:
        raise ValueError("quota_limit 必须是非负数")
    used = float(member["used_quota"]) + float(used_units)
    remaining = max(0.0, float(limit) - used)
    status = EXHAUSTED if remaining <= 0 else ACTIVE
    now = _now()
    with store._lock:
        store._conn.execute(
            "UPDATE seat_pool_members SET quota_limit=?, used_quota=?, remaining_quota=?,"
            " quota_reset_at=?, status=?, updated_at=? WHERE member_id=?",
            (float(limit), used, remaining, quota_reset_at, status, now, member_id))
        store._conn.execute(
            "INSERT INTO seat_pool_events (event_id, pool_id, member_id, kind, text, actor_id, at)"
            " VALUES (?,?,?,?,?,?,?)",
            (uuid.uuid4().hex, member["pool_id"], member_id, "quota_reported",
             f"上报用量 {used_units:g}，剩余 {remaining:g}", member["agent_id"], now))
        store._conn.commit()
    return get_member(store, member_id)


def record_failure(store: Any, member_id: str, error: str,
                   cooldown_seconds: float = 300) -> dict[str, Any]:
    if not isinstance(cooldown_seconds, (int, float)) or isinstance(cooldown_seconds, bool) \
            or cooldown_seconds < 0:
        raise ValueError("cooldown_seconds 必须是非负数")
    member = get_member(store, member_id)
    now = _now()
    cooldown_until = now + float(cooldown_seconds) if cooldown_seconds > 0 else None
    with store._lock:
        store._conn.execute(
            "UPDATE seat_pool_members SET status=?, cooldown_until=?, last_error=?,"
            " updated_at=? WHERE member_id=?",
            (COOLDOWN, cooldown_until, error, now, member_id))
        store._conn.execute(
            "INSERT INTO seat_pool_events (event_id, pool_id, member_id, kind, text, actor_id, at)"
            " VALUES (?,?,?,?,?,?,?)",
            (uuid.uuid4().hex, member["pool_id"], member_id, "member_failed",
             error, member["agent_id"], now))
        store._conn.commit()
    return get_member(store, member_id)


def select_seat(store: Any, pool_id: str, task_type: str,
                min_quota: float = 0) -> dict[str, Any]:
    """Select an eligible seat for a pool group and dispatch task type.

    Returns ``{"selected": True, "group": ..., "member": ...}`` on success.
    On failure returns ``{"selected": False, "reason": ..., "candidates": [...]}``.
    Selection does not consume quota; call report_quota after work is charged.
    """
    task = _normalize_task_type(task_type)
    group = _get_group_row(store, pool_id)
    if group["status"] != ACTIVE:
        return {"selected": False, "reason": "号池组已停用", "group": _row_dict(group),
                "candidates": []}
    if not isinstance(min_quota, (int, float)) or isinstance(min_quota, bool) or min_quota < 0:
        raise ValueError("min_quota 必须是非负数")
    ensure_schema(store)
    with store._lock:
        rows = store._conn.execute(
            "SELECT * FROM seat_pool_members WHERE pool_id=? ORDER BY ordinal ASC,"
            " last_selected_at ASC, selected_count ASC", (pool_id,)).fetchall()

    candidates: list[dict[str, Any]] = []
    eligible: list[dict[str, Any]] = []
    for row in rows:
        member = _row_dict(row)
        _refresh_quota_state(store, member)
        if task not in member["capabilities"].split(","):
            continue
        candidates.append(member)
        if _is_eligible(member) and member["remaining_quota"] >= min_quota:
            eligible.append(member)

    if not eligible:
        reason = f"号池组 {pool_id} 没有可承接 {task} 的额度充足席位"
        return {"selected": False, "reason": reason, "group": _row_dict(group),
                "candidates": candidates}

    chosen = eligible[0]
    now = _now()
    with store._lock:
        store._conn.execute(
            "UPDATE seat_pool_members SET selected_count=selected_count+1,"
            " last_selected_at=?, updated_at=? WHERE member_id=?",
            (now, now, chosen["member_id"]))
        store._conn.execute(
            "INSERT INTO seat_pool_events (event_id, pool_id, member_id, kind, text, actor_id, at)"
            " VALUES (?,?,?,?,?,?,?)",
            (uuid.uuid4().hex, group["pool_id"], chosen["member_id"], "seat_selected",
             f"选中席位承接 {task} 任务", chosen["agent_id"], now))
        store._conn.commit()
    chosen = get_member(store, chosen["member_id"])
    return {"selected": True, "group": _row_dict(group), "member": chosen, "candidates": candidates}


def dispatch_for_label(store: Any, pool_label: str, task_type: str,
                       min_quota: float = 0) -> dict[str, Any]:
    group = find_group_by_label(store, pool_label)
    return select_seat(store, group["pool_id"], task_type, min_quota=min_quota)


def join_group(store: Any, pool_label: str, agent_id: str, alias: str = "",
               provider: str = "", capabilities: Iterable[str] | str = "work,review",
               ordinal: int = 0, quota_limit: float = 100) -> dict[str, Any]:
    try:
        group = find_group_by_label(store, pool_label)
    except ValueError:
        group = create_group(store, pool_label, pool_label, created_by=agent_id)
    return add_member(store, group["pool_id"], agent_id, alias=alias,
                       provider=provider, capabilities=capabilities,
                       ordinal=ordinal, quota_limit=quota_limit)


def fail_member(store: Any, member_id: str, error: str, used_units: float = 0,
                cooldown_seconds: float = 300) -> dict[str, Any]:
    if used_units:
        report_quota(store, member_id, used_units=used_units)
    return record_failure(store, member_id, error, cooldown_seconds=cooldown_seconds)


def next_seat_after(store: Any, member: dict[str, Any], task_type: str) -> dict[str, Any]:
    result = select_seat(store, member["pool_id"], task_type)
    if result["selected"] and result["member"]["member_id"] == member["member_id"]:
        for candidate in result.get("candidates", []):
            if candidate["member_id"] != member["member_id"] and _is_eligible(candidate):
                result["member"] = candidate
                break
    return result
