"""Task watchdog: timeout nudge / reassign / escalate for queued & claimed tasks.

Standalone, wiring-minimal module (单A). It does not modify the verdict /
kind / review state machine (单B) or workflows (单C). The host injects:

- ``notifier(action)``  -- send a structured channel message. ``action.mentions``
  carries the seat ids to @ (existing hook mechanism wakes them; this module
  never polls with a model).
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
    def audit(self, event: dict) -> None: ...


class MemoryStore:
    def __init__(self):
        self._lock = threading.Lock()
        self._notices: dict[str, float] = {}
        self._once: set[str] = set()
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
                 nudge_interval: float = DEFAULT_NUDGE_INTERVAL):
        self.notifier = notifier
        self.reassigner = reassigner
        self.idle_seats = idle_seats or (lambda: [])
        self.store = store or MemoryStore()
        self.clock = clock
        self.chair_seat = chair_seat
        self.nudge_interval = nudge_interval

    # -- internals ---------------------------------------------------------
    def _emit(self, action: WatchdogAction, *, dedup: bool = True) -> Optional[WatchdogAction]:
        if dedup and not self.store.claim_notice(
                action.idempotency_key, action.at, self.nudge_interval):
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

    def _idle_replacement(self, exclude: Optional[str]) -> Optional[str]:
        for seat in self.idle_seats() or []:
            if seat and seat != exclude and seat != self.chair_seat:
                return seat
        return None

    # -- main scan ---------------------------------------------------------
    def scan(self, tasks: Iterable[TaskSnapshot],
             now: Optional[float] = None) -> list[WatchdogAction]:
        now = self.clock() if now is None else now
        actions: list[WatchdogAction] = []
        for task in tasks:
            action = self._scan_one(task, now)
            if action is not None:
                actions.append(action)
        return actions

    def _scan_one(self, task: TaskSnapshot, now: float) -> Optional[WatchdogAction]:
        if task.state == "queued" and task.queued_at is not None:
            waited = now - task.queued_at
            if waited >= QUEUED_REASSIGN_AFTER:
                return self._reassign_or_escalate(task, now, waited)
            if waited >= QUEUED_NUDGE_AFTER and task.assignee:
                return self._emit(WatchdogAction(
                    kind="queued_nudge", task_id=task.task_id,
                    mentions=[task.assignee],
                    text=(f"@{task.assignee} 催领：任务 {task.task_id}「{task.title}」"
                          f"已 queued {int(waited // 60)} 分钟未领取，请立刻 claim "
                          f"并 report_progress；有阻塞立刻上报主席位，不许静默。"),
                    idempotency_key=f"watchdog:queued_nudge:{task.task_id}:v{task.version}",
                    old_seat=task.assignee, reason="queued_over_5m", at=now))
        elif task.state == "claimed" and task.last_progress_at is not None:
            silent = now - task.last_progress_at
            holder = task.claimed_by or task.assignee
            if silent >= CLAIMED_NUDGE_AFTER and holder:
                return self._emit(WatchdogAction(
                    kind="claimed_nudge", task_id=task.task_id,
                    mentions=[holder],
                    text=(f"@{holder} 催阻塞上报：任务 {task.task_id}「{task.title}」"
                          f"claimed 后已 {int(silent // 60)} 分钟无 progress，"
                          f"请立刻 report_progress 报进展或阻塞原因，不许静默停滞。"),
                    idempotency_key=f"watchdog:claimed_nudge:{task.task_id}:v{task.version}",
                    old_seat=holder, reason="claimed_no_progress_15m", at=now))
        return None

    def _reassign_or_escalate(self, task, now, waited):
        # Cross-scan idempotency (review blocker): at most one reassign /
        # escalate per task per round, ever. The once-key is claimed in
        # the persistent store before acting, so later scans (even after
        # a restart, even though reassign bumped the version) cannot
        # churn the seat again; they fall back to nudging the assignee.
        once_key = f"watchdog:reassign_once:{task.task_id}:r{task.round}"
        if not self.store.claim_once(once_key, now):
            self.store.audit({
                "kind": "queued_reassign", "task_id": task.task_id,
                "at": now, "result": "reassign_once_deduped",
                "idempotency_key": once_key})
            if task.assignee:
                return self._emit(WatchdogAction(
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
        replacement = self._idle_replacement(task.assignee)
        if replacement and self.reassigner is not None:
            # Fencing: host CAS on expected_version. Concurrent claim/reassign
            # bumps version, so exactly one of them can succeed.
            won = bool(self.reassigner(task.task_id, task.version, replacement))
            if not won:
                # CAS lost to a concurrent claim/reassign: release the
                # once-key so a later scan can retry if still queued.
                self.store.release_once(once_key)
                action = WatchdogAction(
                    kind="queued_reassign", task_id=task.task_id, mentions=[],
                    text="", old_seat=task.assignee, new_seat=replacement,
                    reason="queued_over_15m", at=now, conflict=True,
                    idempotency_key=f"watchdog:reassign:{task.task_id}:v{task.version}")
                self.store.audit({**asdict(action), "result": "cas_conflict"})
                return action
            return self._emit(WatchdogAction(
                kind="queued_reassign", task_id=task.task_id,
                mentions=[replacement, self.chair_seat],
                text=(f"@{replacement} @{self.chair_seat} 超时改派：任务 {task.task_id}"
                      f"「{task.title}」queued {int(waited // 60)} 分钟未领，"
                      f"由 {task.assignee} 改派 {replacement}（原因 queued_over_15m），"
                      f"请新席位立刻 claim 并 report_progress。"),
                idempotency_key=f"watchdog:reassign:{task.task_id}:v{task.version}",
                old_seat=task.assignee, new_seat=replacement,
                reason="queued_over_15m", at=now), dedup=False)
        # No idle seat (or no CAS port): escalate to chair, mention old seat too.
        mentions = [self.chair_seat] + ([task.assignee] if task.assignee else [])
        return self._emit(WatchdogAction(
            kind="queued_escalate", task_id=task.task_id, mentions=mentions,
            text=(f"@{self.chair_seat} 超时升级：任务 {task.task_id}「{task.title}」"
                  f"queued {int(waited // 60)} 分钟未领（原指派 {task.assignee}），"
                  f"无空闲席位可改派，请主席位接管或改派并明示。"),
            idempotency_key=f"watchdog:escalate:{task.task_id}:v{task.version}",
            old_seat=task.assignee, new_seat=self.chair_seat,
            reason="queued_over_15m_no_idle", at=now))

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
