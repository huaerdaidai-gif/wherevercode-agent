"""Device turn reports for supervision phase 3.

Contract baseline: wherevercode-agent
docs/SUPERVISION_PHASE3_DESIGN.md @ e49fe691.

This module accepts a device report, normalizes it, and stores an
overlay. It never writes the task table or task events. Turn state is
not a task transition. Percent comes only from a verifiable step list:

    percent = clamp(round(100 * steps_done / steps_total), 0, 100)

Python round matches the design example (5/8 -> 62). A client-supplied
percent is not trusted. Missing steps store percent as null.

report_id is the idempotency key. sequence is monotonic per device_id.
A lower sequence never overwrites the current snapshot. An empty agent
list is rejected and does not clear stored rows. Same report_id with a
different normalized body is a conflict. Identical replay returns the
stored result and does not write again.

paused is not inferred: the platform has no pause-confirmation signal,
so the overlay stays false. stale is derived at read time from the
existing presence freshness window (PRESENCE_ONLINE_SECONDS), not from
the 900s stall threshold.
"""

import hashlib
import json
import math

SCHEMA = """
CREATE TABLE IF NOT EXISTS device_turn_reports (
  report_id TEXT PRIMARY KEY,
  device_id TEXT NOT NULL,
  sequence INTEGER NOT NULL,
  reported_at REAL NOT NULL,
  body_hash TEXT NOT NULL,
  result_json TEXT NOT NULL,
  reporter_id TEXT NOT NULL,
  received_at REAL NOT NULL);
CREATE TABLE IF NOT EXISTS device_turn_devices (
  device_id TEXT PRIMARY KEY,
  device_name TEXT NOT NULL DEFAULT '',
  runtime_version TEXT NOT NULL DEFAULT '',
  online INTEGER NOT NULL,
  healthy INTEGER NOT NULL,
  last_report_at REAL NOT NULL,
  last_sequence INTEGER NOT NULL,
  last_report_id TEXT NOT NULL,
  reporter_id TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS device_agent_turns (
  device_id TEXT NOT NULL,
  agent_id TEXT NOT NULL,
  agent_name TEXT NOT NULL DEFAULT '',
  agent_kind TEXT NOT NULL,
  turn_state TEXT NOT NULL,
  stage TEXT,
  last_activity_at REAL NOT NULL,
  reported_at REAL NOT NULL,
  sequence INTEGER NOT NULL,
  report_id TEXT NOT NULL,
  task_id TEXT,
  attempt_id TEXT,
  turn_id TEXT,
  claimed_at REAL,
  lease_until REAL,
  steps_total INTEGER,
  steps_done INTEGER,
  current_step TEXT,
  percent INTEGER,
  message TEXT,
  online INTEGER NOT NULL,
  healthy INTEGER NOT NULL,
  PRIMARY KEY (device_id, agent_id));
CREATE INDEX IF NOT EXISTS idx_device_agent_turns_agent
  ON device_agent_turns(agent_id);
"""

TURN_STATES = (
    "idle", "dispatched", "accepted", "preparing", "running",
    "waiting_blocked", "review_ready", "reviewing", "approved",
    "completed", "failed", "cancelled",
)
# Overlay names. They are not authoritative turn states.
_OVERLAY_ONLY = ("paused", "stale")
AGENT_KINDS = ("cli", "app", "webhook", "other")
_ACTIVE_IDLE = "idle"

_SINGLE_KEYS = {
    "schema_version", "report_id", "reported_at", "sequence",
    "device", "agent", "task", "turn", "progress", "health",
}
_BATCH_KEYS = {
    "schema_version", "report_id", "reported_at", "sequence",
    "device_summary", "reports",
}
_DEVICE_KEYS = {"device_id", "device_name", "agent_runtime_version"}
_SUMMARY_KEYS = {
    "device_id", "device_name", "agent_runtime_version",
    "online", "healthy", "agent_count", "active_agent_count",
    "last_report_at",
}
_AGENT_KEYS = {"agent_id", "agent_name", "agent_kind"}
_TASK_KEYS = {"task_id", "attempt_id", "turn_id"}
_TURN_KEYS = {
    "state", "stage", "last_activity_at", "claimed_at", "lease_until",
}
_PROGRESS_KEYS = {
    "steps_total", "steps_done", "current_step", "percent", "message",
}
_HEALTH_KEYS = {"online", "healthy"}
_ITEM_KEYS = {
    "agent", "agent_id", "agent_name", "agent_kind",
    "task", "turn", "progress", "health",
}


class DeviceTurnError(Exception):
    def __init__(self, message, code="device_turn_invalid", http_status=409):
        super().__init__(message)
        self.message = message
        self.code = code
        self.http_status = http_status


def _fail(message, code="device_turn_invalid", http_status=409):
    raise DeviceTurnError(message, code, http_status)


def _obj(value, field):
    if not isinstance(value, dict):
        _fail(f"{field} 必须是对象")
    return value


def _exact_keys(value, allowed, field):
    extra = sorted(set(value) - allowed)
    if extra:
        _fail(f"{field} 含未定义字段：{'、'.join(extra)}")


def _ident(value, field, max_len=120):
    if not isinstance(value, str):
        _fail(f"{field} 必须是字符串")
    text = value.strip()
    if not text or len(text) > max_len or any(ch.isspace() for ch in text):
        _fail(f"{field} 无效")
    return text


def _opt_text(value, field, max_len):
    if value is None:
        return None
    if not isinstance(value, str):
        _fail(f"{field} 必须是字符串")
    text = value.strip()
    if not text:
        return None
    if len(text) > max_len:
        _fail(f"{field} 不能超过 {max_len} 个字符")
    return text


def _epoch(value, field, required):
    if value is None:
        if required:
            _fail(f"{field} 不能为空")
        return None
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        _fail(f"{field} 必须是时间戳秒数")
    if isinstance(value, float) and not math.isfinite(value):
        _fail(f"{field} 必须是有限数值")
    if value < 0:
        _fail(f"{field} 不能为负")
    return float(value)


def _bool(value, field):
    if not isinstance(value, bool):
        _fail(f"{field} 必须是布尔值")
    return value


def _int_step(value, field):
    if value is None:
        return None
    if type(value) is not int or value < 0:
        _fail(f"{field} 必须是非负整数")
    return value


def _sequence(value):
    if type(value) is not int or value < 0 or value > 2 ** 63 - 1:
        _fail("sequence 必须是非负整数")
    return value


def _percent_from_steps(steps_done, steps_total):
    """Verifiable percent only. None when the step list is absent."""
    if steps_total is None and steps_done is None:
        return None
    if steps_total is None or steps_done is None:
        _fail("steps_done 与 steps_total 必须同时给出或同时为空")
    if steps_total <= 0:
        _fail("steps_total 必须大于 0 才能计算进度")
    if steps_done > steps_total:
        _fail("steps_done 不能大于 steps_total")
    raw = round(100 * steps_done / steps_total)
    if raw < 0:
        return 0
    if raw > 100:
        return 100
    return int(raw)


def _normalize_agent(item, inherited_health):
    item = _obj(item, "reports[]")
    _exact_keys(item, _ITEM_KEYS, "reports[]")
    if "agent" in item and any(
            key in item for key in ("agent_id", "agent_name", "agent_kind")):
        _fail("agent 对象与平铺的 agent_id 不能同时出现")
    if "agent" in item:
        agent = _obj(item["agent"], "agent")
        _exact_keys(agent, _AGENT_KEYS, "agent")
        agent_id = _ident(agent.get("agent_id"), "agent.agent_id")
        agent_name = _opt_text(agent.get("agent_name"), "agent.agent_name", 120)
        kind = agent.get("agent_kind")
    else:
        if "agent_id" not in item:
            _fail("agent.agent_id 不能为空")
        agent_id = _ident(item.get("agent_id"), "agent_id")
        agent_name = _opt_text(item.get("agent_name"), "agent_name", 120)
        kind = item.get("agent_kind")
    if kind not in AGENT_KINDS:
        _fail("agent_kind 必须是 cli、app、webhook 或 other")
    turn = _obj(item.get("turn"), "turn")
    _exact_keys(turn, _TURN_KEYS, "turn")
    state = turn.get("state")
    if state in _OVERLAY_ONLY:
        _fail("turn.state 不能使用派生覆盖态 paused 或 stale")
    if state not in TURN_STATES:
        _fail("turn.state 不在轮次状态全集内")
    stage = _opt_text(turn.get("stage"), "turn.stage", 80)
    last_activity_at = _epoch(turn.get("last_activity_at"),
                              "turn.last_activity_at", True)
    claimed_at = _epoch(turn.get("claimed_at"), "turn.claimed_at", False)
    lease_until = _epoch(turn.get("lease_until"), "turn.lease_until", False)
    task_id = attempt_id = turn_id = None
    if "task" in item and item["task"] is not None:
        task = _obj(item["task"], "task")
        _exact_keys(task, _TASK_KEYS, "task")
        if task.get("task_id") is not None:
            task_id = _ident(task["task_id"], "task.task_id")
        attempt_id = _opt_text(task.get("attempt_id"), "task.attempt_id", 120)
        turn_id = _opt_text(task.get("turn_id"), "task.turn_id", 120)
    if state != "idle" and not task_id:
        _fail("活动轮次必须带 task.task_id")
    steps_total = steps_done = None
    current_step = message = None
    client_percent = None
    if "progress" in item and item["progress"] is not None:
        progress = _obj(item["progress"], "progress")
        _exact_keys(progress, _PROGRESS_KEYS, "progress")
        steps_total = _int_step(progress.get("steps_total"), "progress.steps_total")
        steps_done = _int_step(progress.get("steps_done"), "progress.steps_done")
        current_step = _opt_text(progress.get("current_step"),
                                 "progress.current_step", 200)
        message = _opt_text(progress.get("message"), "progress.message", 500)
        if "percent" in progress:
            client_percent = progress.get("percent")
            if client_percent is not None and (
                    type(client_percent) is not int
                    or client_percent < 0 or client_percent > 100):
                _fail("progress.percent 必须是 0 到 100 的整数或 null")
    percent = _percent_from_steps(steps_done, steps_total)
    percent_replaced = client_percent is not None and client_percent != percent
    if "health" in item and item["health"] is not None:
        health = _obj(item["health"], "health")
        _exact_keys(health, _HEALTH_KEYS, "health")
        online = _bool(health.get("online"), "health.online")
        healthy = _bool(health.get("healthy"), "health.healthy")
    elif inherited_health is not None:
        online, healthy = inherited_health
    else:
        _fail("health.online 与 health.healthy 不能为空")
    return {
        "agent_id": agent_id,
        "agent_name": agent_name or "",
        "agent_kind": kind,
        "turn_state": state,
        "stage": stage,
        "last_activity_at": last_activity_at,
        "claimed_at": claimed_at,
        "lease_until": lease_until,
        "task_id": task_id,
        "attempt_id": attempt_id,
        "turn_id": turn_id,
        "steps_total": steps_total,
        "steps_done": steps_done,
        "current_step": current_step,
        "percent": percent,
        "percent_replaced": percent_replaced,
        "message": message,
        "online": online,
        "healthy": healthy,
    }


def normalize(report):
    """Return (header, agents) from a 2.3 single report or a 2.4 batch.

    header keys: report_id, sequence, reported_at, device_id, device_name,
    runtime_version, online, healthy.
    """
    report = _obj(report, "report")
    if "reports" in report or "device_summary" in report:
        _exact_keys(report, _BATCH_KEYS, "report")
        if "reports" not in report or "device_summary" not in report:
            _fail("多 Agent 报告必须同时带 device_summary 与 reports")
        summary = _obj(report["device_summary"], "device_summary")
        _exact_keys(summary, _SUMMARY_KEYS, "device_summary")
        device_id = _ident(summary.get("device_id"), "device_summary.device_id")
        device_name = _opt_text(summary.get("device_name"),
                                "device_summary.device_name", 120) or ""
        runtime = _opt_text(summary.get("agent_runtime_version"),
                            "device_summary.agent_runtime_version", 120) or ""
        online = _bool(summary.get("online"), "device_summary.online")
        healthy = _bool(summary.get("healthy"), "device_summary.healthy")
        if "agent_count" in summary and summary["agent_count"] is not None:
            _int_step(summary["agent_count"], "device_summary.agent_count")
        if "active_agent_count" in summary and summary["active_agent_count"] is not None:
            _int_step(summary["active_agent_count"],
                      "device_summary.active_agent_count")
        if "last_report_at" in summary:
            _epoch(summary.get("last_report_at"),
                   "device_summary.last_report_at", False)
        items = report["reports"]
        if not isinstance(items, list) or not items:
            _fail("reports 不能为空，空报告不会清空已有快照", "empty_report")
        inherited = (online, healthy)
    else:
        _exact_keys(report, _SINGLE_KEYS, "report")
        device = _obj(report.get("device"), "device")
        _exact_keys(device, _DEVICE_KEYS, "device")
        device_id = _ident(device.get("device_id"), "device.device_id")
        device_name = _opt_text(device.get("device_name"),
                                "device.device_name", 120) or ""
        runtime = _opt_text(device.get("agent_runtime_version"),
                            "device.agent_runtime_version", 120) or ""
        health = _obj(report.get("health"), "health")
        _exact_keys(health, _HEALTH_KEYS, "health")
        online = _bool(health.get("online"), "health.online")
        healthy = _bool(health.get("healthy"), "health.healthy")
        item = {
            "agent": report.get("agent"),
            "turn": report.get("turn"),
        }
        if "task" in report:
            item["task"] = report["task"]
        if "progress" in report:
            item["progress"] = report["progress"]
        item["health"] = report["health"]
        items = [item]
        inherited = None
    schema = report.get("schema_version")
    if type(schema) is not int or schema != 1:
        _fail("schema_version 必须是 1")
    report_id = _ident(report.get("report_id"), "report_id", 200)
    sequence = _sequence(report.get("sequence"))
    reported_at = _epoch(report.get("reported_at"), "reported_at", True)
    agents = [_normalize_agent(item, inherited) for item in items]
    seen = set()
    for agent in agents:
        if agent["agent_id"] in seen:
            _fail("同一份报告里 agent_id 不能重复")
        seen.add(agent["agent_id"])
    agents.sort(key=lambda row: row["agent_id"])
    header = {
        "report_id": report_id,
        "sequence": sequence,
        "reported_at": reported_at,
        "device_id": device_id,
        "device_name": device_name,
        "runtime_version": runtime,
        "online": online,
        "healthy": healthy,
    }
    return header, agents


def _canonical(header, agents):
    body = {
        "report_id": header["report_id"],
        "sequence": header["sequence"],
        "reported_at": header["reported_at"],
        "device_id": header["device_id"],
        "device_name": header["device_name"],
        "runtime_version": header["runtime_version"],
        "online": header["online"],
        "healthy": header["healthy"],
        "agents": [
            {k: agent[k] for k in (
                "agent_id", "agent_name", "agent_kind", "turn_state", "stage",
                "last_activity_at", "claimed_at", "lease_until", "task_id",
                "attempt_id", "turn_id", "steps_total", "steps_done",
                "current_step", "percent", "message", "online", "healthy")}
            for agent in agents],
    }
    raw = json.dumps(body, ensure_ascii=False, sort_keys=True,
                     separators=(",", ":"))
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def _owns_device(conn, reporter_id, device_id):
    if device_id == reporter_id:
        return True
    row = conn.execute(
        "SELECT 1 FROM seat_instances WHERE agent_id=? AND instance_id=?",
        (reporter_id, device_id)).fetchone()
    return row is not None


def _require_agents(conn, agents):
    for agent in agents:
        row = conn.execute(
            "SELECT enabled FROM agents WHERE id=?",
            (agent["agent_id"],)).fetchone()
        if row is None or not row["enabled"]:
            _fail("agent 不存在或未启用", "agent_not_found", 404)


def _public_agent(agent):
    return {
        "agent_id": agent["agent_id"],
        "agent_name": agent["agent_name"],
        "agent_kind": agent["agent_kind"],
        "turn_state": agent["turn_state"],
        "stage": agent["stage"],
        "steps_total": agent["steps_total"],
        "steps_done": agent["steps_done"],
        "current_step": agent["current_step"],
        "percent": agent["percent"],
        "percent_replaced": agent["percent_replaced"],
        "message": agent["message"],
        "task_id": agent["task_id"],
    }


def _result_payload(header, agents, idempotent_replay, summary_counts):
    return {
        "ok": True,
        "idempotent_replay": idempotent_replay,
        "report_id": header["report_id"],
        "device_id": header["device_id"],
        "sequence": header["sequence"],
        "reported_at": header["reported_at"],
        "applied": [_public_agent(agent) for agent in agents],
        "device_summary": {
            "device_id": header["device_id"],
            "device_name": header["device_name"],
            "online": header["online"],
            "healthy": header["healthy"],
            "agent_count": summary_counts[0],
            "active_agent_count": summary_counts[1],
            "last_report_at": header["reported_at"],
        },
    }


def _counts(conn, device_id):
    rows = conn.execute(
        "SELECT turn_state FROM device_agent_turns WHERE device_id=?",
        (device_id,)).fetchall()
    total = len(rows)
    active = sum(1 for row in rows if row["turn_state"] != _ACTIVE_IDLE)
    return total, active


def apply(conn, reporter_id, report, now):
    """Validate, dedupe, and persist. Caller commits or rolls back.

    Does not touch tasks or task_events.
    """
    header, agents = normalize(report)
    if not _owns_device(conn, reporter_id, header["device_id"]):
        _fail("只能上报本席位已登记的设备", "device_not_owned", 403)
    _require_agents(conn, agents)
    body_hash = _canonical(header, agents)
    existing = conn.execute(
        "SELECT device_id, body_hash, result_json FROM device_turn_reports"
        " WHERE report_id=?", (header["report_id"],)).fetchone()
    if existing is not None:
        if existing["device_id"] != header["device_id"] \
                or existing["body_hash"] != body_hash:
            _fail("report_id 已用于另一份报告", "report_id_conflict")
        stored = json.loads(existing["result_json"])
        stored["idempotent_replay"] = True
        return stored
    current = conn.execute(
        "SELECT last_sequence FROM device_turn_devices WHERE device_id=?",
        (header["device_id"],)).fetchone()
    if current is not None:
        last = current["last_sequence"]
        if header["sequence"] < last:
            _fail("sequence 回退，拒绝覆盖当前快照", "sequence_regression")
        if header["sequence"] == last:
            _fail("sequence 重复，拒绝覆盖当前快照", "sequence_duplicate")
    for agent in agents:
        conn.execute(
            "INSERT INTO device_agent_turns ("
            " device_id, agent_id, agent_name, agent_kind, turn_state, stage,"
            " last_activity_at, reported_at, sequence, report_id, task_id,"
            " attempt_id, turn_id, claimed_at, lease_until, steps_total,"
            " steps_done, current_step, percent, message, online, healthy)"
            " VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)"
            " ON CONFLICT(device_id, agent_id) DO UPDATE SET"
            " agent_name=excluded.agent_name, agent_kind=excluded.agent_kind,"
            " turn_state=excluded.turn_state, stage=excluded.stage,"
            " last_activity_at=excluded.last_activity_at,"
            " reported_at=excluded.reported_at, sequence=excluded.sequence,"
            " report_id=excluded.report_id, task_id=excluded.task_id,"
            " attempt_id=excluded.attempt_id, turn_id=excluded.turn_id,"
            " claimed_at=excluded.claimed_at, lease_until=excluded.lease_until,"
            " steps_total=excluded.steps_total, steps_done=excluded.steps_done,"
            " current_step=excluded.current_step, percent=excluded.percent,"
            " message=excluded.message, online=excluded.online,"
            " healthy=excluded.healthy",
            (header["device_id"], agent["agent_id"], agent["agent_name"],
             agent["agent_kind"], agent["turn_state"], agent["stage"],
             agent["last_activity_at"], header["reported_at"],
             header["sequence"], header["report_id"], agent["task_id"],
             agent["attempt_id"], agent["turn_id"], agent["claimed_at"],
             agent["lease_until"], agent["steps_total"], agent["steps_done"],
             agent["current_step"], agent["percent"], agent["message"],
             1 if agent["online"] else 0, 1 if agent["healthy"] else 0))
    conn.execute(
        "INSERT INTO device_turn_devices ("
        " device_id, device_name, runtime_version, online, healthy,"
        " last_report_at, last_sequence, last_report_id, reporter_id)"
        " VALUES (?,?,?,?,?,?,?,?,?)"
        " ON CONFLICT(device_id) DO UPDATE SET"
        " device_name=excluded.device_name,"
        " runtime_version=excluded.runtime_version,"
        " online=excluded.online, healthy=excluded.healthy,"
        " last_report_at=excluded.last_report_at,"
        " last_sequence=excluded.last_sequence,"
        " last_report_id=excluded.last_report_id,"
        " reporter_id=excluded.reporter_id",
        (header["device_id"], header["device_name"], header["runtime_version"],
         1 if header["online"] else 0, 1 if header["healthy"] else 0,
         header["reported_at"], header["sequence"], header["report_id"],
         reporter_id))
    counts = _counts(conn, header["device_id"])
    result = _result_payload(header, agents, False, counts)
    conn.execute(
        "INSERT INTO device_turn_reports ("
        " report_id, device_id, sequence, reported_at, body_hash,"
        " result_json, reporter_id, received_at)"
        " VALUES (?,?,?,?,?,?,?,?)",
        (header["report_id"], header["device_id"], header["sequence"],
         header["reported_at"], body_hash, json.dumps(
             result, ensure_ascii=False, sort_keys=True, separators=(",", ":")),
         reporter_id, float(now)))
    return result


def _stale(now, reported_at, freshness):
    if reported_at is None:
        return False
    return (now - reported_at) > freshness


def _turn_view(row, device, now, freshness):
    reported_at = row["reported_at"]
    return {
        "state": row["turn_state"],
        "stage": row["stage"],
        "device_id": row["device_id"],
        "device_name": (device["device_name"] or None) if device else None,
        "agent_id": row["agent_id"],
        "agent_name": row["agent_name"] or None,
        "agent_kind": row["agent_kind"],
        "steps_total": row["steps_total"],
        "steps_done": row["steps_done"],
        "current_step": row["current_step"],
        "percent": row["percent"],
        "message": row["message"],
        "last_report_at": reported_at,
        "last_activity_at": row["last_activity_at"],
        "task_id": row["task_id"],
        "attempt_id": row["attempt_id"],
        "turn_id": row["turn_id"],
        "claimed_at": row["claimed_at"],
        "lease_until": row["lease_until"],
        "online": bool(device["online"]) if device else bool(row["online"]),
        "healthy": bool(device["healthy"]) if device else bool(row["healthy"]),
        "stale": _stale(now, reported_at, freshness),
        "paused": False,
        "sequence": row["sequence"],
    }


def _empty_turn():
    return {
        "state": None, "stage": None, "device_id": None, "device_name": None,
        "steps_total": None, "steps_done": None, "current_step": None,
        "percent": None, "message": None, "last_report_at": None,
        "last_activity_at": None, "stale": False, "paused": False,
        "online": None, "healthy": None, "agent_kind": None,
        "task_id": None,
    }


def card_overlay(conn, agent_ids, now, freshness):
    """Latest turn per agent, plus device groups of those agents only.

    Groups do not average percent. An agent with no report gets the
    empty overlay. Counts are the visible agents on that device.
    """
    ids = [a for a in agent_ids if isinstance(a, str) and a]
    latest = {aid: _empty_turn() for aid in ids}
    groups = []
    if not ids:
        return latest, groups
    marks = ",".join("?" for _ in ids)
    rows = conn.execute(
        "SELECT * FROM device_agent_turns WHERE agent_id IN (%s)"
        " ORDER BY device_id, agent_id" % marks, tuple(ids)).fetchall()
    if not rows:
        return latest, groups
    device_ids = sorted({r["device_id"] for r in rows})
    dmarks = ",".join("?" for _ in device_ids)
    devices = {r["device_id"]: r for r in conn.execute(
        "SELECT * FROM device_turn_devices WHERE device_id IN (%s)" % dmarks,
        tuple(device_ids)).fetchall()}
    best = {}
    grouped = {}
    for row in rows:
        view = _turn_view(row, devices.get(row["device_id"]), now, freshness)
        rank = (row["reported_at"], row["sequence"], row["device_id"])
        prev = best.get(row["agent_id"])
        if prev is None or rank > prev[0]:
            best[row["agent_id"]] = (rank, view)
        grouped.setdefault(row["device_id"], []).append(view)
    for aid, (_, view) in best.items():
        latest[aid] = view
    for device_id in device_ids:
        agents = grouped[device_id]
        device = devices.get(device_id)
        reported_at = device["last_report_at"] if device else agents[0]["last_report_at"]
        groups.append({
            "device_id": device_id,
            "device_name": (device["device_name"] or None) if device else None,
            "online": bool(device["online"]) if device else None,
            "healthy": bool(device["healthy"]) if device else None,
            "agent_count": len(agents),
            "active_agent_count": sum(
                1 for agent in agents if agent["state"] != _ACTIVE_IDLE),
            "last_report_at": reported_at,
            "stale": _stale(now, reported_at, freshness),
            "agents": agents,
        })
    return latest, groups


def snapshot_page(conn, agent_ids, after, limit, now, freshness):
    """One row per device+agent. agent_ids None means every stored row."""
    sql = ("SELECT t.*, d.device_name, d.online AS device_online,"
           " d.healthy AS device_healthy, d.last_report_at AS device_reported_at"
           " FROM device_agent_turns t"
           " LEFT JOIN device_turn_devices d ON d.device_id=t.device_id")
    values = []
    where = []
    if agent_ids is not None:
        if not agent_ids:
            return []
        marks = ",".join("?" for _ in agent_ids)
        where.append(f"t.agent_id IN ({marks})")
        values.extend(list(agent_ids))
    if after is not None:
        where.append(
            "(t.device_id > ? OR (t.device_id = ? AND t.agent_id > ?))")
        values.extend([after[0], after[0], after[1]])
    if where:
        sql += " WHERE " + " AND ".join(where)
    sql += " ORDER BY t.device_id, t.agent_id"
    if limit is not None:
        sql += " LIMIT ?"
        values.append(int(limit))
    rows = conn.execute(sql, tuple(values)).fetchall()
    out = []
    for row in rows:
        device = {
            "device_name": row["device_name"] or "",
            "online": row["device_online"] if row["device_online"] is not None else row["online"],
            "healthy": row["device_healthy"] if row["device_healthy"] is not None else row["healthy"],
        }
        view = _turn_view(row, device, now, freshness)
        view["device_id"] = row["device_id"]
        view["agent_id"] = row["agent_id"]
        out.append(view)
    return out
