"""Task dependency DAG + persistent recovery ledger (task 37e4903b).

Two gaps in the platform task layer are closed here:

1. Dependencies were not a platform concept at all: a task could not
   declare "start only after X finishes", so multi-step plans were
   coordinated by hand in chat. This module stores dependency edges in
   the platform database and wires them into the task state machine:
   a task whose dependencies are not all satisfied sits in the
   `blocked` state and cannot be claimed; when a dependency reaches a
   satisfying terminal state (done / approved) its dependents are
   re-evaluated and unblock level by level; when a dependency is
   cancelled, dependents that have not started are cancelled with it
   (cascade). Propagation runs from the single choke point every task
   transition passes through (Store._update), so no handler can move
   a task to a terminal state without the DAG reacting.

2. Recovery after a process restart relied on lazy, per-read fixes
   (expire_leases on list) plus one dispatch sweep. This module adds
   an append-only recovery ledger (table task_ledger): every
   flow-driven transition is recorded with a unique, deterministic
   event_id before/with the state write, in the same transaction.
   Startup recovery (TaskFlow.recover, invoked from MCPService init)
   reconciles on-disk state - blocked/queued tasks against their
   dependencies, claimed tasks against their leases - and is itself
   idempotent: replaying the same event_id, or re-running recovery,
   changes nothing the second time.

The module is coupled to the WhereverCode Store's SQLite connection exactly
like seats.SeatRegistry: ledger writes, dependency edges and task
state writes commit together, or not at all.
"""

from __future__ import annotations

import contextlib
import time

BLOCKED = "blocked"
QUEUED = "queued"
CANCELLED = "cancelled"

# A dependency is satisfied only by a successful terminal state.
SATISFIED_STATES = frozenset({"done", "approved"})
# A dependency in one of these states can never be satisfied again.
FAILED_STATES = frozenset({"cancelled"})
TERMINAL_STATES = SATISFIED_STATES | FAILED_STATES
# States the flow layer may move a task out of. In-flight (claimed,
# dispatched, reviewing, submitted, needs_decision) and terminal
# tasks are never touched by dependency evaluation.
_FLOW_STATES = frozenset({QUEUED, BLOCKED})

_SCHEMA = """
CREATE TABLE IF NOT EXISTS task_dependencies (
  task_id TEXT NOT NULL, depends_on_task_id TEXT NOT NULL,
  created_at REAL NOT NULL,
  PRIMARY KEY (task_id, depends_on_task_id));
CREATE INDEX IF NOT EXISTS idx_task_deps_task
  ON task_dependencies(task_id);
CREATE INDEX IF NOT EXISTS idx_task_deps_dep
  ON task_dependencies(depends_on_task_id);
CREATE TABLE IF NOT EXISTS task_ledger (
  seq INTEGER PRIMARY KEY AUTOINCREMENT,
  event_id TEXT NOT NULL UNIQUE,
  task_id TEXT NOT NULL, kind TEXT NOT NULL, actor TEXT,
  from_state TEXT, to_state TEXT, detail TEXT,
  generation INTEGER NOT NULL DEFAULT 0,
  at REAL NOT NULL);
CREATE INDEX IF NOT EXISTS idx_task_ledger_task
  ON task_ledger(task_id, seq);
"""


class TaskFlowError(Exception):
    """Dependency/ledger error carrying the platform error shape."""

    def __init__(self, message, http_status=409, code=None):
        super().__init__(message)
        self.message = message
        self.http_status = http_status
        self.code = code or "task_flow_error"


@contextlib.contextmanager
def _hook_guard(store):
    """Suppress the Store._update terminal hook while the flow layer
    performs its own transitions; the cascade is driven explicitly
    by the flow worklist, never by hook recursion."""
    prev = getattr(store, "_flow_propagating", False)
    store._flow_propagating = True
    try:
        yield
    finally:
        store._flow_propagating = prev


class TaskFlow:
    """Dependency DAG + recovery ledger over the platform Store."""

    def __init__(self, store):
        self.store = store
        with store._lock:
            store._conn.executescript(_SCHEMA)
            store._conn.commit()

    # -- ledger ---------------------------------------------------------

    def record_event(self, event_id, task_id, kind, actor=None,
                     from_state=None, to_state=None, detail=None,
                     generation=0):
        """Append one ledger row. Returns True when the event is new,
        False when this event_id was already recorded (replay: the
        ledger is the idempotency boundary, so a duplicate event can
        never produce a second transition or side effect)."""
        with self.store._lock:
            cur = self.store._conn.execute(
                "INSERT OR IGNORE INTO task_ledger"
                " (event_id, task_id, kind, actor, from_state, to_state,"
                " detail, generation, at) VALUES (?,?,?,?,?,?,?,?,?)",
                (event_id, task_id, kind, actor, from_state, to_state,
                 detail, int(generation or 0), time.time()))
            return cur.rowcount == 1

    def has_event(self, event_id):
        with self.store._lock:
            row = self.store._conn.execute(
                "SELECT 1 FROM task_ledger WHERE event_id=?",
                (event_id,)).fetchone()
            return row is not None

    def ledger_events(self, task_id):
        with self.store._lock:
            rows = self.store._conn.execute(
                "SELECT * FROM task_ledger WHERE task_id=? ORDER BY seq",
                (task_id,)).fetchall()
            return [dict(r) for r in rows]

    # -- dependency edges -------------------------------------------------

    def dependencies(self, task_id):
        with self.store._lock:
            rows = self.store._conn.execute(
                "SELECT depends_on_task_id FROM task_dependencies"
                " WHERE task_id=? ORDER BY depends_on_task_id",
                (task_id,)).fetchall()
            return [r["depends_on_task_id"] for r in rows]

    def dependents(self, task_id):
        with self.store._lock:
            rows = self.store._conn.execute(
                "SELECT task_id FROM task_dependencies"
                " WHERE depends_on_task_id=? ORDER BY task_id",
                (task_id,)).fetchall()
            return [r["task_id"] for r in rows]

    def dependency_states(self, task_id):
        """{dep_task_id: state} for every declared dependency.

        The stored row is the only truth: dependency evaluation
        never accepts an asserted state. (Round 2, GPT review
        91eead6e: an external event used to assert a dependency's
        state for one evaluation pass while the source row stayed
        non-terminal, so dependents could unlock ahead of the
        source task. That path is gone; apply_event now settles
        the source row first.)"""
        out = {}
        for dep_id in self.dependencies(task_id):
            row = self.store._row(dep_id)
            out[dep_id] = row["state"] if row else None
        return out

    def unsatisfied(self, task_id):
        return [d for d, s in self.dependency_states(task_id).items()
                if s not in SATISFIED_STATES]

    def failed(self, task_id):
        return [d for d, s in self.dependency_states(task_id).items()
                if s in FAILED_STATES]

    def validate_dependencies(self, dep_ids, for_task_id=None):
        """Validate a proposed dependency list. Returns the cleaned
        list (deduped, order-stable). Raises TaskFlowError on a
        missing/cancelled dependency, a self-reference, or a cycle."""
        if dep_ids is None:
            return []
        if not isinstance(dep_ids, (list, tuple)):
            raise TaskFlowError("depends_on 必须是任务编号列表", 400,
                                "depends_on_invalid")
        cleaned = []
        for dep_id in dep_ids:
            if not isinstance(dep_id, str) or not dep_id:
                raise TaskFlowError("depends_on 里有无效的任务编号", 400,
                                    "depends_on_invalid")
            if dep_id not in cleaned:
                cleaned.append(dep_id)
        if for_task_id is not None and for_task_id in cleaned:
            raise TaskFlowError("任务不能依赖自己", 400, "dependency_self")
        for dep_id in cleaned:
            row = self.store._row(dep_id)
            if row is None:
                raise TaskFlowError(f"前置任务 {dep_id} 不存在", 400,
                                    "dependency_not_found")
            if row["state"] in FAILED_STATES:
                raise TaskFlowError(
                    f"前置任务 {dep_id} 已取消，不能再作为依赖", 409,
                    "dependency_cancelled")
            if for_task_id is not None and self._reaches(dep_id, for_task_id):
                raise TaskFlowError(
                    f"依赖成环：{dep_id} 已经（间接）依赖本任务", 409,
                    "dependency_cycle")
        return cleaned

    def _reaches(self, start_id, target_id):
        """True when target_id is reachable from start_id following
        dependency edges (start depends on ... target)."""
        seen = set()
        stack = [start_id]
        while stack:
            cur = stack.pop()
            if cur == target_id:
                return True
            if cur in seen:
                continue
            seen.add(cur)
            stack.extend(self.dependencies(cur))
        return False

    def set_dependencies(self, task_id, dep_ids, actor=None):
        """Replace a task's dependency set (validated), record it in
        the ledger, and immediately evaluate the task's flow state."""
        dep_ids = self.validate_dependencies(dep_ids, for_task_id=task_id)
        row = self.store._row(task_id)
        if row is None:
            raise TaskFlowError("任务不存在", 404, "task_not_found")
        with self.store._lock:
            self.store._conn.execute(
                "DELETE FROM task_dependencies WHERE task_id=?", (task_id,))
            now = time.time()
            for dep_id in dep_ids:
                self.store._conn.execute(
                    "INSERT INTO task_dependencies"
                    " (task_id, depends_on_task_id, created_at)"
                    " VALUES (?,?,?)", (task_id, dep_id, now))
            self.record_event(
                f"deps:{task_id}:{','.join(dep_ids) or '-'}",
                task_id, "deps_set", actor=actor,
                detail="前置任务：" + ("、".join(dep_ids) if dep_ids else "无"),
                generation=row.get("attempt", 0))
        self.evaluate(task_id, actor=actor or "平台")
        return dep_ids

    def record_dependencies(self, task_id, dep_ids, actor=None):
        """Creation-time edge insert. Validation has already run
        (before the task row existed); this only persists the edges,
        the ledger record, and the initial flow state."""
        if not dep_ids:
            return []
        with self.store._lock:
            now = time.time()
            for dep_id in dep_ids:
                self.store._conn.execute(
                    "INSERT OR IGNORE INTO task_dependencies"
                    " (task_id, depends_on_task_id, created_at)"
                    " VALUES (?,?,?)", (task_id, dep_id, now))
            row = self.store._row(task_id)
            self.record_event(
                f"deps:{task_id}:{','.join(dep_ids)}",
                task_id, "deps_set", actor=actor,
                detail="前置任务：" + "、".join(dep_ids),
                generation=(row or {}).get("attempt", 0))
        self.evaluate(task_id, actor=actor or "平台")
        return dep_ids

    # -- the flow state machine ------------------------------------------

    def _transition(self, row, to_state, kind, event_id, actor, text):
        """One flow-driven transition: ledger first (idempotency
        boundary), then the task row + the platform event stream, all
        in the caller's transaction. Returns True when it happened."""
        task_id = row["task_id"]
        if not self.record_event(
                event_id, task_id, kind, actor=actor,
                from_state=row["state"], to_state=to_state, detail=text,
                generation=row.get("attempt", 0)):
            return False
        with _hook_guard(self.store):
            if to_state == CANCELLED:
                self.store._update(task_id, state=CANCELLED, lease_until=None,
                                   claimed_by_id=None, claimed_by_name=None)
            else:
                self.store._update(task_id, state=to_state)
        self.store._event(task_id, actor, kind, text)
        return True

    def evaluate(self, task_id, actor="平台"):
        """Drive one task's flow state from its dependencies' states.

        Rules (the only legal flow transitions):
          queued  -> blocked    a dependency is not yet satisfied
          blocked -> queued     every dependency is satisfied
          queued|blocked -> cancelled   a dependency was cancelled
        In-flight and terminal tasks are never moved. Returns the
        transition kind performed, or None."""
        with self.store._lock:
            row = self.store._row(task_id)
            if row is None or row["state"] not in _FLOW_STATES:
                return None
            failed = self.failed(task_id)
            if failed:
                text = ("前置任务 " + "、".join(failed) +
                        " 已取消，本任务无法执行，一并取消")
                if self._transition(
                        row, CANCELLED, "dep_cancelled",
                        f"flow:{task_id}:dep_cancelled:{','.join(failed)}",
                        actor, text):
                    return "dep_cancelled"
                return None
            unsat = self.unsatisfied(task_id)
            if unsat and row["state"] == QUEUED:
                text = "等前置任务完成：" + "、".join(unsat)
                if self._transition(
                        row, BLOCKED, "blocked",
                        f"flow:{task_id}:blocked:{','.join(unsat)}",
                        actor, text):
                    return "blocked"
                return None
            if not unsat and row["state"] == BLOCKED:
                if self._transition(
                        row, QUEUED, "unblocked",
                        f"flow:{task_id}:unblocked:"
                        f"{','.join(self.dependencies(task_id))}",
                        actor, "前置任务全部完成，任务可以领取"):
                    return "unblocked"
            return None

    def on_terminal(self, task_id, state, actor="平台"):
        """A task reached a terminal state (called from the Store
        transition choke point). Record it, then re-evaluate every
        dependent; cancellations cascade down the DAG."""
        with self.store._lock:
            row = self.store._row(task_id)
            if row is None:
                return
            self.record_event(
                f"terminal:{task_id}:{state}:v{row['version']}",
                task_id, "terminal", actor=actor, to_state=state,
                generation=row.get("attempt", 0))
            worklist = list(self.dependents(task_id))
            seen = set()
            while worklist:
                dependent = worklist.pop(0)
                if dependent in seen:
                    continue
                seen.add(dependent)
                kind = self.evaluate(dependent, actor=actor)
                if kind == "dep_cancelled":
                    worklist.extend(self.dependents(dependent))

    def apply_event(self, event):
        """Apply one external flow event, idempotently.

        event = {"event_id": str, "task_id": str,
                 "kind": "completed"|"cancelled", "actor": str?}
        The event is an assertion from an authoritative external
        source (e.g. an external executor reporting completion)
        about the source task. The source task's own row is the
        only truth for dependency evaluation, so the event SETTLES
        the source row in the same transaction before any
        dependent is driven (round 2, GPT review 91eead6e):
          - source already in the asserted terminal state: the
            row already agrees; dependents are re-driven on real
            rows (covers crash windows where propagation was lost);
          - source in a non-terminal state: the row is moved to
            the asserted terminal state through the platform
            transition choke point, so the terminal hook drives
            dependents on real rows and a held lease/claim is
            cleared; the settle is committed with the event;
          - source in a DIFFERENT terminal state: the event
            contradicts settled platform truth -> 409
            event_source_conflict; nothing is recorded or moved.
        Any replay of the same event_id is a pure no-op."""
        if not isinstance(event, dict):
            raise TaskFlowError("event 必须是对象", 400, "event_invalid")
        event_id = event.get("event_id")
        task_id = event.get("task_id")
        kind = event.get("kind")
        actor = event.get("actor") or "平台"
        if not isinstance(event_id, str) or not event_id:
            raise TaskFlowError("event_id 不能为空", 400, "event_invalid")
        if not isinstance(task_id, str) or not task_id:
            raise TaskFlowError("task_id 不能为空", 400, "event_invalid")
        if kind not in ("completed", "cancelled"):
            raise TaskFlowError("kind 只能是 completed 或 cancelled", 400,
                                "event_invalid")
        with self.store._lock:
            if self.has_event(event_id):
                return {"event_id": event_id, "task_id": task_id,
                        "duplicate": True, "applied": False}
            row = self.store._row(task_id)
            if row is None:
                raise TaskFlowError("任务不存在", 404, "task_not_found")
            state = "done" if kind == "completed" else "cancelled"
            current = row["state"]
            if current in TERMINAL_STATES and current != state:
                raise TaskFlowError(
                    f"外部事件与源任务已落定状态冲突：任务已是 {current}，"
                    f"事件断言 {state}", 409, "event_source_conflict")
            # Snapshot the whole downstream closure before the
            # settle, so the caller can see exactly which downstream
            # tasks moved (including transitive cancellations).
            downstream = []
            seen = set()
            stack = list(self.dependents(task_id))
            while stack:
                d = stack.pop(0)
                if d in seen:
                    continue
                seen.add(d)
                downstream.append(d)
                stack.extend(self.dependents(d))
            before = {d: (self.store._row(d) or {}).get("state")
                      for d in downstream}
            # Round 3 (GPT review 91eead6e): the event record, the
            # source-row settle and the downstream propagation are one
            # explicit transaction. If any step fails mid-way (source
            # update or the terminal hook), the whole apply rolls back:
            # no half-written ledger row, no partially settled source,
            # no partially driven dependents - and the connection
            # stays usable for the next call.
            self.store._begin_atomic()
            try:
                self.record_event(event_id, task_id, "external_" + kind,
                                  actor=actor, from_state=current, to_state=state,
                                  generation=row.get("attempt", 0))
                if current not in TERMINAL_STATES:
                    # Settle the source row through the platform choke
                    # point: the terminal hook re-evaluates dependents
                    # on real rows in this same transaction.
                    fields = {"state": state}
                    if current == "claimed":
                        fields.update(lease_until=None, claimed_by_id=None,
                                      claimed_by_name=None)
                    self.store._update(task_id, **fields)
                else:
                    # Already settled to the asserted state: re-drive
                    # dependents on real rows (crash-window catch-up).
                    self.on_terminal(task_id, state, actor=actor)
            except BaseException:
                self.store._end_atomic(ok=False)
                raise
            self.store._end_atomic(ok=True)
            changed = []
            for d in downstream:
                after = (self.store._row(d) or {}).get("state")
                if after != before[d]:
                    if after == CANCELLED:
                        k = "dep_cancelled"
                    elif before[d] == BLOCKED and after == QUEUED:
                        k = "unblocked"
                    elif before[d] == QUEUED and after == BLOCKED:
                        k = "blocked"
                    else:
                        k = "changed"
                    changed.append({"task_id": d, "kind": k})
            return {"event_id": event_id, "task_id": task_id,
                    "duplicate": False, "applied": True,
                    "source_state": state, "changed": changed}

    # -- startup recovery ---------------------------------------------------

    def recover(self, now=None):
        """Reconcile on-disk flow state after a restart.

        Pass 1 re-evaluates every queued/blocked task that carries
        dependencies (a task parked in queued with unsatisfied deps
        from a crash window is blocked; a blocked task whose deps
        completed meanwhile is released; a cancelled dep cancels).
        Pass 2 returns claimed tasks whose lease expired while the
        process was down to the queue, ledger-recorded as recovered.
        Idempotent: every action is state-checked and ledger-keyed,
        so a second run reports all zeros."""
        now = time.time() if now is None else now
        report = {"blocked": 0, "unblocked": 0, "dep_cancelled": 0,
                  "lease_recovered": 0}
        with self.store._lock:
            rows = self.store._conn.execute(
                "SELECT DISTINCT t.task_id FROM tasks t"
                " JOIN task_dependencies d ON d.task_id = t.task_id"
                " WHERE t.state IN ('queued','blocked')").fetchall()
            for r in rows:
                kind = self.evaluate(r["task_id"], actor="平台")
                if kind in report:
                    report[kind] += 1
            stale = self.store._conn.execute(
                "SELECT task_id, attempt, version, claimed_by_name,"
                " assignee_name FROM tasks"
                " WHERE state='claimed' AND lease_until IS NOT NULL"
                " AND lease_until < ?", (now,)).fetchall()
            for r in stale:
                task_id = r["task_id"]
                if not self.record_event(
                        f"flow:{task_id}:lease_recovered:"
                        f"a{r['attempt']}:v{r['version']}",
                        task_id, "lease_recovered", actor="平台",
                        from_state="claimed", to_state=QUEUED,
                        detail="进程重启恢复：租约已过期，任务回到等待接手",
                        generation=r["attempt"]):
                    continue
                with _hook_guard(self.store):
                    self.store._update(
                        task_id, state=QUEUED, lease_until=None,
                        claimed_by_id=None, claimed_by_name=None)
                self.store._event(
                    task_id, "平台", "lease_expired",
                    f"{r['claimed_by_name'] or r['assignee_name']}"
                    " 的租约在停机期间到期，任务回到等待接手（恢复账本）")
                report["lease_recovered"] += 1
        return report
