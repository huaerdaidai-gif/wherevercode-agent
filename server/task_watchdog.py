"""Task watchdog: timeout nudge / reassign / escalate for queued & claimed tasks.

Standalone, wiring-minimal module (单A). It does not modify the verdict /
kind / review state machine (单B) or workflows (单C). The host injects:

- ``notifier(action)``  -- send a structured channel message. ``action.mentions``
  carries the seat ids to @ (existing hook mechanism wakes them; this module
  never polls with a model).
- ``judge(context)`` -- optional local-model judge (see
  local_model_judge.py). When injected, the timer only decides a task
  is overdue enough to ask; the model decides wait / nudge / reassign
  / escalate. Hard guards (candidate eligibility, reservation, dedup,
  CAS) stay in this framework and override the model. Judge failure
  or ``wait`` sends nothing -- fail closed, never spam.
- ``reassigner(task_id, expected_version, new_seat) -> bool`` -- atomic CAS
  reassignment in the host store. Returning False means a concurrent claim /
  reassign won the race; the watchdog then audits the conflict and does not
  announce a reassign that did not happen.
- ``idle_seats() -> list[str]`` -- currently idle seat ids (may be empty).
- ``store`` -- dedup + audit persistence (MemoryStore / SqliteStore below).
- ``clock() -> float`` -- injectable epoch seconds for tests.

All actions are audited and carry an idempotency key. Repeated scans inside
the nudge interval do not re-notify the same task for the same reason.
"""
from __future__ import annotations

import json
import sqlite3
import threading
import time
from dataclasses import dataclass, field, asdict
from typing import Callable, Iterable, Optional, Protocol

QUEUED_NUDGE_AFTER = 5 * 60
QUEUED_REASSIGN_AFTER = 15 * 60
CLAIMED_NUDGE_AFTER = 15 * 60
DEFAULT_NUDGE_INTERVAL = 5 * 60
CHAIR_SEAT = "muse"


class ReassignRejected(Exception):
    """Candidate is ineligible (e.g. not a channel member): not a CAS
    conflict. The watchdog excludes this candidate and tries the next
    idle seat instead of retrying the same head candidate forever."""


@dataclass(frozen=True)
class TaskSnapshot:
    task_id: str
    title: str
    state: str  # queued | claimed | reviewing | ...
    assignee: Optional[str] = None
    claimed_by: Optional[str] = None
    version: int = 0
    round: int = 1                         # task round; reassign-once scope
    queued_at: Optional[float] = None      # when it entered queued
    last_progress_at: Optional[float] = None  # last report_progress / claim
    channel_id: Optional[str] = None
    kind: str = "work"  # work | review | pack; candidate eligibility
    reserved_for_id: Optional[str] = None  # rework reservation holder
    reserved_until: Optional[float] = None  # reservation expiry (epoch)
    holder_note: str = ""  # optional host note, e.g. device unavailable


@dataclass
class WatchdogAction:
    kind: str  # queued_nudge | queued_reassign | queued_escalate | claimed_nudge | changes_requested_notice
    task_id: str
    mentions: list
    text: str
    idempotency_key: str
    old_seat: Optional[str] = None
    new_seat: Optional[str] = None
    reason: str = ""
    at: float = 0.0
    delivered: bool = False
    conflict: bool = False


class Store(Protocol):
    def claim_notice(self, key: str, now: float, interval: float) -> bool:
        """Atomically record a notice; True iff caller may send it now."""
    def claim_once(self, key: str, now: float) -> bool:
        """Atomically claim a permanent once-key; True iff first caller."""
    def release_once(self, key: str) -> None:
        """Release a once-key (CAS lost; a later scan may retry)."""
    def put_pending(self, key: str, payload: dict, state: str) -> None:
        """Persist a notice outbox row: state intent|ready."""
    def set_pending_state(self, key: str, state: str) -> None: ...
    def drop_pending(self, key: str) -> None: ...
    def list_pending(self) -> list: ...
    def once_claimed(self, key) -> bool: ...
    def claim_once_with_pending(self, once_key, now, key, payload, state) -> bool: ...
    def drop_pending_and_release(self, key, once_key) -> None: ...
    def replace_pending(self, old_key, key, payload, state) -> None:
        """Atomically swap one outbox row for another (same txn/lock)."""
    def audit(self, event: dict) -> None: ...


class MemoryStore:
    def __init__(self):
        self._lock = threading.Lock()
        self._notices: dict[str, float] = {}
        self._once: set[str] = set()
        self._pending: dict[str, dict] = {}
        self.events: list[dict] = []

    def claim_notice(self, key, now, interval):
        with self._lock:
            last = self._notices.get(key)
            if last is not None and now - last < interval:
                return False
            self._notices[key] = now
            return True

    def claim_once(self, key, now):
        with self._lock:
            if key in self._once:
                return False
            self._once.add(key)
            return True

    def release_once(self, key):
        with self._lock:
            self._once.discard(key)

    def put_pending(self, key, payload, state):
        with self._lock:
            self._pending[key] = {"key": key, "payload": dict(payload),
                                  "state": state}

    def set_pending_state(self, key, state):
        with self._lock:
            if key in self._pending:
                self._pending[key]["state"] = state

    def drop_pending(self, key):
        with self._lock:
            self._pending.pop(key, None)

    def list_pending(self):
        with self._lock:
            return [dict(v) for v in self._pending.values()]

    def once_claimed(self, key) -> bool: ...
    def once_claimed(self,key):
        with self._lock: return key in self._once
    def claim_once_with_pending(self, once_key, now, key, payload, state):
        with self._lock:
            if once_key in self._once: return False
            self._once.add(once_key)
            self._pending[key]={"key":key,"payload":dict(payload),"state":state}
            return True
    def drop_pending_and_release(self, key, once_key):
        with self._lock:
            self._pending.pop(key,None); self._once.discard(once_key)
    def replace_pending(self, old_key, key, payload, state):
        with self._lock:
            if old_key != key:
                self._pending.pop(old_key, None)
            self._pending[key] = {"key": key, "payload": dict(payload),
                                  "state": state}
    def audit(self, event):
        with self._lock:
            self.events.append(dict(event))


class SqliteStore:
    """Persistent dedup + audit. claim_notice is a single conditional upsert,
    so concurrent scanners cannot both win the same notice slot."""

    def __init__(self, path: str):
        self._lock = threading.Lock()
        self._db = sqlite3.connect(path, check_same_thread=False)
        with self._lock, self._db:
            self._db.execute(
                "CREATE TABLE IF NOT EXISTS watchdog_notices "
                "(key TEXT PRIMARY KEY, sent_at REAL NOT NULL)")
            self._db.execute(
                "CREATE TABLE IF NOT EXISTS watchdog_audit "
                "(id INTEGER PRIMARY KEY AUTOINCREMENT, at REAL, event TEXT)")
            self._db.execute(
                "CREATE TABLE IF NOT EXISTS watchdog_once "
                "(key TEXT PRIMARY KEY, claimed_at REAL NOT NULL)")
            self._db.execute(
                "CREATE TABLE IF NOT EXISTS watchdog_pending "
                "(key TEXT PRIMARY KEY, payload TEXT NOT NULL, "
                "state TEXT NOT NULL)")

    def claim_notice(self, key, now, interval):
        with self._lock, self._db:
            cur = self._db.execute(
                "INSERT INTO watchdog_notices(key, sent_at) VALUES(?,?) "
                "ON CONFLICT(key) DO UPDATE SET sent_at=excluded.sent_at "
                "WHERE watchdog_notices.sent_at <= ?",
                (key, now, now - interval))
            return cur.rowcount == 1

    def claim_once(self, key, now):
        with self._lock, self._db:
            cur = self._db.execute(
                "INSERT OR IGNORE INTO watchdog_once(key, claimed_at) "
                "VALUES(?,?)", (key, now))
            return cur.rowcount == 1

    def release_once(self, key):
        with self._lock, self._db:
            self._db.execute(
                "DELETE FROM watchdog_once WHERE key=?", (key,))

    def put_pending(self, key, payload, state):
        with self._lock, self._db:
            self._db.execute(
                "INSERT INTO watchdog_pending(key, payload, state) "
                "VALUES(?,?,?) ON CONFLICT(key) DO UPDATE SET "
                "payload=excluded.payload, state=excluded.state",
                (key, json.dumps(payload, ensure_ascii=False), state))

    def set_pending_state(self, key, state):
        with self._lock, self._db:
            self._db.execute(
                "UPDATE watchdog_pending SET state=? WHERE key=?",
                (state, key))

    def drop_pending(self, key):
        with self._lock, self._db:
            self._db.execute(
                "DELETE FROM watchdog_pending WHERE key=?", (key,))

    def list_pending(self):
        with self._lock:
            rows = self._db.execute(
                "SELECT key, payload, state FROM watchdog_pending").fetchall()
            return [{"key": k, "payload": json.loads(pl), "state": st}
                    for k, pl, st in rows]

    def once_claimed(self, key) -> bool: ...
    def once_claimed(self,key):
        with self._lock: return self._db.execute('SELECT 1 FROM watchdog_once WHERE key=?',(key,)).fetchone() is not None
    def claim_once_with_pending(self, once_key, now, key, payload, state):
        with self._lock, self._db:
            cur=self._db.execute("INSERT OR IGNORE INTO watchdog_once(key,claimed_at) VALUES(?,?)",(once_key,now))
            if cur.rowcount!=1: return False
            self._db.execute("INSERT INTO watchdog_pending(key,payload,state) VALUES(?,?,?) ON CONFLICT(key) DO UPDATE SET payload=excluded.payload,state=excluded.state",(key,json.dumps(payload,ensure_ascii=False),state))
            return True
    def drop_pending_and_release(self, key, once_key):
        with self._lock, self._db:
            self._db.execute("DELETE FROM watchdog_pending WHERE key=?",(key,))
            if once_key: self._db.execute("DELETE FROM watchdog_once WHERE key=?",(once_key,))
    def replace_pending(self, old_key, key, payload, state):
        # One transaction: the old intent is never deleted without its
        # replacement already durable, so a crash mid candidate-switch
        # (or switching to the escalate intent) cannot strand the
        # once-key with no pending row to recover from.
        with self._lock, self._db:
            if old_key != key:
                self._db.execute(
                    "DELETE FROM watchdog_pending WHERE key=?", (old_key,))
            self._db.execute(
                "INSERT INTO watchdog_pending(key,payload,state) VALUES(?,?,?) "
                "ON CONFLICT(key) DO UPDATE SET payload=excluded.payload,"
                "state=excluded.state",
                (key, json.dumps(payload, ensure_ascii=False), state))
    def audit(self, event):
        with self._lock, self._db:
            self._db.execute(
                "INSERT INTO watchdog_audit(at, event) VALUES(?,?)",
                (event.get("at"), json.dumps(event, ensure_ascii=False)))


class TaskWatchdog:
    def __init__(self, *, notifier: Callable[[WatchdogAction], None],
                 reassigner: Optional[Callable[[str, int, str], bool]] = None,
                 idle_seats: Optional[Callable[[], list]] = None,
                 store: Optional[Store] = None,
                 clock: Callable[[], float] = time.time,
                 chair_seat: str = CHAIR_SEAT,
                 nudge_interval: float = DEFAULT_NUDGE_INTERVAL,
                 judge=None, judge_max_per_scan: int = 1):
        self.notifier = notifier
        self.reassigner = reassigner
        self.idle_seats = idle_seats or (lambda: [])
        self.store = store or MemoryStore()
        self.clock = clock
        self.chair_seat = chair_seat
        self.nudge_interval = nudge_interval
        self.judge = judge
        self.judge_max_per_scan = max(1, int(judge_max_per_scan))
        self._judge_calls = 0
        self._judged_at = {}  # (task_id, version, state) -> last judge time

    # -- internals ---------------------------------------------------------
    def _emit(self, action: WatchdogAction, *, dedup: bool = True,
              dedup_key: Optional[str] = None) -> Optional[WatchdogAction]:
        # dedup_key (stable per task+version) gates repeat nudges to
        # one per nudge_interval, while the action's idempotency_key
        # carries a time bucket: channel post_message 409s on same
        # key + different text, and nudge text embeds waited minutes,
        # so a stable key would make every repeat nudge undeliverable.
        if dedup and not self.store.claim_notice(
                dedup_key or action.idempotency_key, action.at,
                self.nudge_interval):
            self.store.audit({**asdict(action), "result": "deduped"})
            return None
        try:
            self.notifier(action)
            action.delivered = True
        except Exception as exc:  # audit, never crash the scan loop
            self.store.audit({**asdict(action), "result": "notify_failed",
                              "error": repr(exc)})
            return action
        self.store.audit({**asdict(action), "result": "sent"})
        return action

    def _emit_nudge(self, action: WatchdogAction) -> Optional[WatchdogAction]:
        # Base key dedups to one nudge per interval; bucketed key is
        # what reaches post_message, so repeat nudges with updated
        # waited-minutes text never 409 on same-key-different-text.
        base = action.idempotency_key
        bucket = (int(action.at // self.nudge_interval)
                  if self.nudge_interval > 0 else 0)
        action.idempotency_key = f"{base}:n{bucket}"
        return self._emit(action, dedup_key=base)

    def _idle_candidates(self, task: TaskSnapshot) -> list:
        # Host may filter by the task's channel membership; older
        # zero-arg callables stay supported.
        try:
            seats = self.idle_seats(task)
        except TypeError:
            seats = self.idle_seats()
        out = []
        for seat in seats or []:
            if seat and seat != task.assignee and seat != self.chair_seat \
                    and seat not in out:
                out.append(seat)
        return out

    def _flush_pending(self, tasks, now) -> list:
        """Reliable notice outbox: a reassign/escalate notice persisted
        before/with the CAS is (re)sent on a later scan if the process
        died or the channel post failed. 'intent' rows (persisted
        before CAS) only send once the live snapshot proves the new
        seat actually holds the task; otherwise they are dropped, so
        a crash before CAS never announces a reassign that did not
        happen, and a crash after CAS never loses the notice."""
        by_id = {t.task_id: t for t in tasks}
        recovered = []
        for row in self.store.list_pending():
            payload, key, state = row["payload"], row["key"], row["state"]
            snap = by_id.get(payload.get("task_id"))
            if snap is None:
                self.store.drop_pending_and_release(key,payload.get("_once_key"))
                self.store.audit({**payload,"result":"pending_orphan_dropped"})
                continue
            if state == "intent":
                proven = snap is not None and payload.get("new_seat") in (
                    snap.assignee, snap.claimed_by)
                if not proven:
                    if snap is not None:
                        self.store.drop_pending_and_release(key,payload.get("_once_key"))
                        self.store.audit({**payload,
                                          "result": "pending_intent_dropped"})
                    continue
                self.store.set_pending_state(key, "ready")
            clean={k:v for k,v in payload.items() if not k.startswith("_")}
            action = WatchdogAction(**{**clean, "delivered": False,
                                       "conflict": False})
            try:
                self.notifier(action)
            except Exception as exc:
                self.store.audit({**asdict(action),
                                  "result": "pending_notify_failed",
                                  "error": repr(exc)})
                continue
            action.delivered = True
            self.store.drop_pending(key)
            self.store.audit({**asdict(action), "result": "pending_sent"})
            recovered.append(action)
        return recovered

    def _emit_reliable(self, action: WatchdogAction) -> WatchdogAction:
        """Send a notice already persisted as ready in the outbox;
        on failure it stays pending for the next scan to retry."""
        try:
            self.notifier(action)
            action.delivered = True
        except Exception as exc:
            self.store.audit({**asdict(action), "result": "notify_failed",
                              "error": repr(exc)})
            return action
        self.store.drop_pending(action.idempotency_key)
        self.store.audit({**asdict(action), "result": "sent"})
        return action

    # -- main scan ---------------------------------------------------------
    def scan(self, tasks: Iterable[TaskSnapshot],
             now: Optional[float] = None) -> list[WatchdogAction]:
        now = self.clock() if now is None else now
        tasks = list(tasks)
        self._judge_calls = 0
        actions: list[WatchdogAction] = self._flush_pending(tasks, now)
        for task in tasks:
            action = self._scan_one(task, now)
            if action is not None:
                actions.append(action)
        return actions


    # -- local-model judge -------------------------------------------------
    _CONNECTOR_HINT = ("@V5 Platform 请用连接器：list_my_tasks 查单、"
                       "claim_task 领单、get_work_context 看材料、"
                       "submit_result 交结论。")

    def _ask_judge(self, task, now, waited, holder, candidates):
        key = (task.task_id, task.version, task.state)
        last = self._judged_at.get(key)
        if last is not None and now - last < self.nudge_interval:
            return {"action": "wait", "target": "", "reason": "judge_cached"}
        if self._judge_calls >= self.judge_max_per_scan:
            return {"action": "wait", "target": "",
                    "reason": "judge_budget_next_scan"}
        self._judge_calls += 1
        self._judged_at[key] = now
        context = {
            "task_id": task.task_id, "title": (task.title or "")[:120],
            "state": task.state, "kind": task.kind,
            "assignee": task.assignee, "claimed_by": task.claimed_by,
            "holder": holder, "holder_note": task.holder_note,
            "waited_minutes": int(waited // 60),
            "idle_candidates": candidates,
            "reserved_for": task.reserved_for_id if (
                task.reserved_until and task.reserved_until > now) else None,
        }
        try:
            decision = self.judge(context) or {}
        except Exception as exc:  # judge failure: fail closed, no spam
            decision = {"action": "wait", "target": "",
                        "reason": "judge_error", "model_error": repr(exc)}
        if decision.get("action") not in ("wait", "nudge", "reassign",
                                          "escalate"):
            decision = {"action": "wait", "target": "",
                        "reason": "judge_invalid_action"}
        self.store.audit({"kind": "local_model_judge",
                          "task_id": task.task_id, "at": now,
                          "result": decision.get("action"),
                          "target": decision.get("target", ""),
                          "reason": decision.get("reason", ""),
                          "model_seconds": decision.get("model_seconds")})
        return decision

    def _judged_action(self, task, now, waited, holder, claimed=False):
        candidates = self._idle_candidates(task) if not claimed else []
        decision = self._ask_judge(task, now, waited, holder, candidates)
        action_name = decision.get("action", "wait")
        reason = str(decision.get("reason") or "")[:80]
        if action_name == "wait":
            return None
        reserved = bool(task.reserved_for_id and task.reserved_until
                        and task.reserved_until > now)
        if action_name == "reassign":
            target = decision.get("target") or ""
            if claimed or waited < QUEUED_REASSIGN_AFTER \
                    or target not in candidates:
                self.store.audit({"kind": "local_model_judge",
                                  "task_id": task.task_id, "at": now,
                                  "result": "reassign_rejected_by_guard",
                                  "target": target})
                return None
            if reserved:  # reservation outranks the model
                return self._reassign_or_escalate(task, now, waited)
            return self._reassign_or_escalate(
                task, now, waited, preferred=target, model_reason=reason)
        if action_name == "escalate" and not claimed \
                and waited >= QUEUED_REASSIGN_AFTER:
            return self._reassign_or_escalate(
                task, now, waited, force_escalate=True, model_reason=reason)
        if action_name == "escalate":
            mentions = [self.chair_seat] + ([holder] if holder else [])
            return self._emit_nudge(WatchdogAction(
                kind="queued_escalate" if not claimed else "claimed_escalate",
                task_id=task.task_id, mentions=mentions,
                text=(f"@{self.chair_seat} 本地模型判断升级：任务 "
                      f"{task.task_id} 已等 {int(waited // 60)} 分钟，"
                      f"原席位 {holder}。{reason}"),
                idempotency_key=(f"watchdog:judge_escalate:{task.task_id}"
                                 f":v{task.version}"),
                old_seat=holder, new_seat=self.chair_seat,
                reason=f"local_model_escalate:{reason}", at=now))
        # nudge: short message + connector hint, never a long dispatch
        if not holder or holder in ("app", "local-app", "owner"):
            return None
        verb = "催阻塞上报" if claimed else "催领"
        return self._emit_nudge(WatchdogAction(
            kind="claimed_nudge" if claimed else "queued_nudge",
            task_id=task.task_id, mentions=[holder],
            text=(f"@{holder} {verb}：任务 {task.task_id}，"
                  f"已等 {int(waited // 60)} 分钟。{self._CONNECTOR_HINT}"
                  f"阻塞立刻上报。"),
            idempotency_key=(f"watchdog:{'claimed' if claimed else 'queued'}"
                             f"_nudge:{task.task_id}:v{task.version}"),
            old_seat=holder, reason=f"local_model_nudge:{reason}", at=now))

    def _scan_one(self, task: TaskSnapshot, now: float) -> Optional[WatchdogAction]:
        if task.state == "queued" and task.queued_at is not None:
            waited = now - task.queued_at
            if self.judge is not None and waited >= QUEUED_NUDGE_AFTER:
                holder = task.reserved_for_id if (
                    task.reserved_for_id and task.reserved_until
                    and task.reserved_until > now) else task.assignee
                return self._judged_action(task, now, waited, holder)
            if waited >= QUEUED_REASSIGN_AFTER:
                return self._reassign_or_escalate(task, now, waited)
            holder = task.reserved_for_id if (
                task.reserved_for_id and task.reserved_until
                and task.reserved_until > now) else task.assignee
            if waited >= QUEUED_NUDGE_AFTER and holder:
                return self._emit_nudge(WatchdogAction(
                    kind="queued_nudge", task_id=task.task_id,
                    mentions=[holder],
                    text=(f"@{holder} 催领：任务 {task.task_id}「{task.title}」"
                          f"已 queued {int(waited // 60)} 分钟未领取，请立刻 claim "
                          f"并 report_progress；有阻塞立刻上报主席位，不许静默。"),
                    idempotency_key=f"watchdog:queued_nudge:{task.task_id}:v{task.version}",
                    old_seat=holder, reason="queued_over_5m", at=now))
        elif task.state == "claimed" and task.last_progress_at is not None:
            silent = now - task.last_progress_at
            holder = task.claimed_by or task.assignee
            if self.judge is not None and silent >= CLAIMED_NUDGE_AFTER:
                return self._judged_action(task, now, silent, holder,
                                           claimed=True)
            if silent >= CLAIMED_NUDGE_AFTER and holder:
                return self._emit_nudge(WatchdogAction(
                    kind="claimed_nudge", task_id=task.task_id,
                    mentions=[holder],
                    text=(f"@{holder} 催阻塞上报：任务 {task.task_id}「{task.title}」"
                          f"claimed 后已 {int(silent // 60)} 分钟无 progress，"
                          f"请立刻 report_progress 报进展或阻塞原因，不许静默停滞。"),
                    idempotency_key=f"watchdog:claimed_nudge:{task.task_id}:v{task.version}",
                    old_seat=holder, reason="claimed_no_progress_15m", at=now))
        return None

    def _reassign_or_escalate(self, task, now, waited, preferred=None,
                              force_escalate=False, model_reason=""):
        # Active rework reservation: watchdog must NOT reassign (and
        # therefore never transfers the reservation). The reservation
        # window (lease_seconds, ~2h) outranks the 15m queued timeout;
        # auto-reassigning would strip the previous executor's rework
        # right after 15m, and reassigning without transferring would
        # strand the new seat with task_reserved. Keep nudging the
        # reserved holder and escalate to the chair once for a human
        # (coordinator) decision. This check runs BEFORE claiming the
        # reassign_once key, so after the reservation expires a later
        # scan can still auto-reassign this round.
        if task.reserved_for_id and task.reserved_until \
                and task.reserved_until > now:
            holder = task.reserved_for_id
            esc_key = (f"watchdog:reserved_escalate_once:"
                       f"{task.task_id}:r{task.round}")
            action = WatchdogAction(
                kind="queued_escalate", task_id=task.task_id,
                mentions=[self.chair_seat, holder],
                text=(f"@{self.chair_seat} @{holder} 返工保留期内超时："
                      f"任务 {task.task_id}「{task.title}」queued "
                      f"{int(waited // 60)} 分钟未领，保留席 {holder} "
                      f"保留期未到，watchdog 不自动改派、不转保留席；"
                      f"请 {holder} 立刻 claim，或主席位人工改派裁定。"),
                idempotency_key=esc_key,
                old_seat=holder, new_seat=self.chair_seat,
                reason="queued_over_15m_reserved", at=now)
            # Reliable outbox (same as no-idle escalate): persist
            # pending atomically with the once-key BEFORE posting, so
            # a post failure / crash cannot burn the once-key and
            # lose the chair escalation forever; _flush_pending
            # retries it next scan, exactly once on success.
            payload = {**asdict(action), "_once_key": esc_key}
            if self.store.claim_once_with_pending(
                    esc_key, now, esc_key, payload, "ready"):
                return self._emit_reliable(action)
            return self._emit_nudge(WatchdogAction(
                kind="queued_nudge", task_id=task.task_id,
                mentions=[holder],
                text=(f"@{holder} 催领：任务 {task.task_id}「{task.title}」"
                      f"返工保留期内 queued {int(waited // 60)} 分钟未领取，"
                      f"请立刻 claim 并 report_progress；有阻塞立刻上报"
                      f"主席位，不许静默。"),
                idempotency_key=f"watchdog:queued_nudge:{task.task_id}:v{task.version}",
                old_seat=holder, reason="queued_over_15m_reserved", at=now))
        # Cross-scan idempotency (review blocker): at most one reassign /
        # escalate per task per round, ever. The once-key is claimed in
        # the persistent store before acting, so later scans (even after
        # a restart, even though reassign bumped the version) cannot
        # churn the seat again; they fall back to nudging the assignee.
        once_key = f"watchdog:reassign_once:{task.task_id}:r{task.round}"
        if self.store.once_claimed(once_key):
            self.store.audit({
                "kind": "queued_reassign", "task_id": task.task_id,
                "at": now, "result": "reassign_once_deduped",
                "idempotency_key": once_key})
            if task.assignee:
                return self._emit_nudge(WatchdogAction(
                    kind="queued_nudge", task_id=task.task_id,
                    mentions=[task.assignee],
                    text=(f"@{task.assignee} 催领：任务 {task.task_id}「{task.title}」"
                          f"已 queued {int(waited // 60)} 分钟未领取（本轮已改派/升级过，"
                          f"不再重复改派），请立刻 claim 并 report_progress；"
                          f"有阻塞立刻上报主席位，不许静默。"),
                    idempotency_key=f"watchdog:queued_nudge:{task.task_id}:v{task.version}",
                    old_seat=task.assignee, reason="queued_over_15m_after_reassign",
                    at=now))
            return None
        candidates = self._idle_candidates(task)
        if preferred and preferred in candidates:
            candidates = [preferred] + [c for c in candidates
                                        if c != preferred]
        if force_escalate:
            candidates = []
        if candidates and self.reassigner is not None:
            rejected = []; claimed=False; pending_key=None
            for replacement in candidates:
                action = WatchdogAction(
                    kind="queued_reassign", task_id=task.task_id,
                    mentions=[replacement, self.chair_seat],
                    text=(f"@{replacement} 改派：任务 {task.task_id}，"
                          f"queued {int(waited // 60)} 分钟未领，"
                          f"由 {task.assignee} 改派 {replacement}。"
                          + (f"本地模型判断：{model_reason}。" if model_reason else "")
                          + self._CONNECTOR_HINT + "阻塞立刻上报。"),
                    idempotency_key=f"watchdog:reassign:{task.task_id}:v{task.version}",
                    old_seat=task.assignee, new_seat=replacement,
                    reason="queued_over_15m", at=now)
                # Outbox intent BEFORE the CAS, ready AFTER it: crash
                # either side is recoverable (see _flush_pending).
                payload={**asdict(action),"_once_key":once_key}
                if not claimed:
                    if not self.store.claim_once_with_pending(once_key,now,action.idempotency_key,payload,"intent"):
                        return None
                    claimed=True
                else:
                    # Atomic swap: previous (rejected) intent stays
                    # durable until this candidate's intent replaces it.
                    self.store.replace_pending(pending_key,
                        action.idempotency_key,payload,"intent")
                pending_key=action.idempotency_key
                try:
                    # Fencing: host CAS on expected_version.
                    won = bool(self.reassigner(
                        task.task_id, task.version, replacement))
                except ReassignRejected as exc:
                    # Ineligible candidate (e.g. non-member): exclude
                    # and try the next idle seat, never retry the head.
                    rejected.append(replacement)
                    # Keep this intent durable: it is only replaced
                    # atomically by the next candidate / escalate
                    # intent. A crash before that replacement leaves
                    # an unproven intent that _flush_pending drops
                    # while releasing the once-key, so a restart
                    # retries instead of stranding the round.
                    self.store.audit({**asdict(action),
                                      "result": "candidate_rejected",
                                      "error": repr(exc)})
                    continue
                if not won:
                    # CAS lost: release once-key + intent, retry later.
                    self.store.drop_pending_and_release(action.idempotency_key,once_key)
                    action.mentions, action.text = [], ""
                    action.conflict = True
                    self.store.audit({**asdict(action),
                                      "result": "cas_conflict"})
                    return action
                self.store.set_pending_state(action.idempotency_key, "ready")
                return self._emit_reliable(action)
            # Every candidate ineligible: fall through to escalate
            # (once-key stays consumed; no unbounded retry loop).
            self.store.audit({"kind": "queued_reassign",
                              "task_id": task.task_id, "at": now,
                              "result": "all_candidates_rejected",
                              "rejected": rejected})
        # No idle seat (or no CAS port): escalate to chair, mention old seat too.
        mentions = [self.chair_seat] + ([task.assignee] if task.assignee else [])
        action = WatchdogAction(
            kind="queued_escalate", task_id=task.task_id, mentions=mentions,
            text=(f"@{self.chair_seat} 超时升级：任务 {task.task_id}「{task.title}」"
                  f"queued {int(waited // 60)} 分钟未领（原指派 {task.assignee}），"
                  f"无空闲合法席位可改派，请主席位接管或改派并明示。"),
            idempotency_key=f"watchdog:escalate:{task.task_id}:v{task.version}",
            old_seat=task.assignee, new_seat=self.chair_seat,
            reason="queued_over_15m_no_idle", at=now)
        payload={**asdict(action),"_once_key":once_key}
        if 'claimed' in locals() and claimed:
            # All candidates rejected: atomically turn the last
            # candidate intent into the escalate intent.
            self.store.replace_pending(pending_key,
                action.idempotency_key,payload,"ready")
        elif not self.store.claim_once_with_pending(once_key,now,action.idempotency_key,payload,"ready"):
            return None
        return self._emit_reliable(action)

    # -- 单B interface ------------------------------------------------------
    def on_changes_requested(self, task: TaskSnapshot,
                             verdict_id: Optional[str] = None,
                             now: Optional[float] = None) -> Optional[WatchdogAction]:
        """Call after 单B records a changes_requested verdict. Immediately
        @s the original seat; deduped per task+version/verdict."""
        now = self.clock() if now is None else now
        seat = task.assignee or task.claimed_by
        if not seat:
            self.store.audit({"kind": "changes_requested_notice",
                              "task_id": task.task_id, "at": now,
                              "result": "no_seat"})
            return None
        suffix = verdict_id or f"v{task.version}"
        return self._emit(WatchdogAction(
            kind="changes_requested_notice", task_id=task.task_id,
            mentions=[seat],
            text=(f"@{seat} 打回通知：任务 {task.task_id}「{task.title}」"
                  f"changes_requested，请立刻 start_rework 返工并 report_progress；"
                  f"有阻塞立刻上报主席位。"),
            idempotency_key=f"watchdog:changes_requested:{task.task_id}:{suffix}",
            old_seat=seat, reason="changes_requested", at=now))