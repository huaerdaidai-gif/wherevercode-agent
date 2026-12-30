"""Small, side-effect-scoped implementations for the top-three MCP tools.

The service owns authentication and tool exposure; this module only operates on
an already-authenticated Store and deliberately keeps onboard/inbox_poll read
only.  cancel_review is the sole state mutation and uses the Store lock plus a
single SQLite transaction so a review cannot leave its parent orphaned.
"""
from __future__ import annotations

import time

import rsi_gate


_MAX_WAIT = 60
_MAX_EVENTS = 200


def _visible(store, agent, row):
    scopes = set(agent.get("scopes") or [])
    if "owner" in scopes or "coordinator" in scopes:
        return True
    aid = agent.get("id")
    return aid in (row["assignee_id"], row["reviewer_id"], row["claimed_by_id"])


def onboard(store, agent):
    """Return a compact, role-filtered first-call guide; read only."""
    scopes = sorted(set(agent.get("scopes") or []))
    roles = sorted(set(agent.get("roles") or []))
    tasks = []
    for row in store.for_assignee(agent["id"]):
        tasks.append({"task_id": row["task_id"], "kind": row["kind"],
                      "title": row["title"], "state": row["state"],
                      "version": row["version"], "attempt": row["attempt"]})
    common = ["onboard", "inbox_poll", "list_my_tasks", "claim_task",
              "report_progress", "heartbeat", "submit_result"]
    if "review" in scopes or "review" in roles:
        common += ["get_delivery_diff", "submit_result"]
    if "coordinator" in scopes:
        common += ["start_task", "get_task", "list_tasks", "cancel_review"]
    if "owner" in scopes:
        common += ["start_task", "get_task", "list_tasks", "decide_task",
                   "cancel_review"]
    recommended = list(dict.fromkeys(common))
    next_step = ("领取列表中的首个任务，然后用 report_progress 续租并汇报。"
                 if tasks else "使用 inbox_poll(since_cursor=0) 等待新派单；有任务后先 claim_task。")
    return {"agent": {"id": agent.get("id"), "name": agent.get("name")},
            "scopes": scopes, "roles": roles, "current_tasks": tasks,
            "recommended_tools": recommended, "next_step": next_step}


def inbox_poll(store, agent, since_cursor=0, wait_seconds=0):
    """Read task_events after a monotonic seq cursor without consuming them.

    Rechecking the cursor after each short sleep makes timeout and disconnect
    harmless: callers can repeat the same cursor and never lose an event.
    """
    if isinstance(since_cursor, bool) or not isinstance(since_cursor, int) or since_cursor < 0:
        raise ValueError("since_cursor 必须是非负整数")
    if isinstance(wait_seconds, bool) or not isinstance(wait_seconds, (int, float)):
        raise ValueError("wait_seconds 必须是数字")
    wait_seconds = max(0.0, min(float(wait_seconds), _MAX_WAIT))
    deadline = time.monotonic() + wait_seconds
    while True:
        with store._lock:
            rows = store._conn.execute(
                "SELECT seq,task_id,at,who,kind,text,actor_id,generation "
                "FROM task_events WHERE seq>? ORDER BY seq LIMIT ?",
                (since_cursor, _MAX_EVENTS)).fetchall()
            events = []
            for row in rows:
                task = store._conn.execute("SELECT * FROM tasks WHERE task_id=?",
                                           (row["task_id"],)).fetchone()
                if task is not None and _visible(store, agent, task):
                    events.append(dict(row))
            if events:
                return {"events": events, "next_cursor": events[-1]["seq"],
                        "timed_out": False}
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return {"events": [], "next_cursor": since_cursor,
                    "timed_out": True}
        time.sleep(min(0.05, remaining))


def cancel_review(store, agent, task_id, reason):
    """Cancel a review child and atomically requeue its parent work item."""
    if not isinstance(task_id, str) or not task_id:
        raise ValueError("task_id 不能为空")
    if not isinstance(reason, str) or not reason.strip():
        raise ValueError("reason 不能为空")
    with store._lock:
        row = store._conn.execute("SELECT * FROM tasks WHERE task_id=?", (task_id,)).fetchone()
        if row is None or row["kind"] != "review":
            raise ValueError("task_id 不是审查子单")
        if not _visible(store, agent, row):
            raise PermissionError("无权取消该审查子单")
        if row["state"] not in ("queued", "dispatched", "claimed", "reviewing", "submitted"):
            raise ValueError("审查子单当前状态不可取消")
        parent = store._conn.execute("SELECT * FROM tasks WHERE task_id=?", (row["parent_id"],)).fetchone()
        if parent is None:
            raise ValueError("审查子单缺少有效父单")
        now = time.time()
        store._conn.execute("BEGIN IMMEDIATE")
        try:
            # Audit-chain integrity gate inside the same transaction:
            # broken chain fails closed, parent/child unchanged.
            if not rsi_gate.verify_chain_conn(store._conn):
                raise rsi_gate.GateRejected(
                    "cancel", "rsi audit chain broken (fail-closed)",
                    "审计链断裂，修复后重启验证")
            store._conn.execute(
                "UPDATE tasks SET state='cancelled', reviewer_id=NULL, reviewer_name=NULL, "
                "lease_until=NULL, claimed_by_id=NULL, claimed_by_name=NULL, version=version+1, updated_at=? "
                "WHERE task_id=?", (now, task_id))
            store._conn.execute(
                "UPDATE tasks SET state='queued', reviewer_id=NULL, reviewer_name=NULL, "
                "lease_until=NULL, claimed_by_id=NULL, claimed_by_name=NULL, cancel_pending=0, "
                "version=version+1, updated_at=? WHERE task_id=?",
                (now, parent["task_id"]))
            store._conn.execute(
                "INSERT INTO task_events(task_id,at,who,kind,text,actor_id,generation) VALUES(?,?,?,?,?,?,?)",
                (task_id, now, agent.get("name") or agent["id"], "review_cancelled", reason,
                 agent["id"], row["attempt"]))
            store._conn.execute(
                "INSERT INTO task_events(task_id,at,who,kind,text,actor_id,generation) VALUES(?,?,?,?,?,?,?)",
                (parent["task_id"], now, agent.get("name") or agent["id"], "review_requeued",
                 "审查子单已取消，父单回到待审：" + reason, agent["id"], parent["attempt"]))
            rsi_gate.audit_append(
                store._conn, agent["id"], "cancel", task_id, "pass",
                "cancel_review: " + reason)
            store._conn.commit()
        except Exception:
            store._conn.rollback()
            raise
        return {"ok": True, "review_task_id": task_id,
                "parent_task_id": parent["task_id"], "state": "queued"}
