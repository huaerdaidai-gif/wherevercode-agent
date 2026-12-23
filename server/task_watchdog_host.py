"""Production host wiring for task_watchdog (review blocker fix).

The watchdog module alone never ran in production: nothing called
``scan``, no channel notifier was attached and no CAS reassigner was
bound. This host closes that loop inside the platform process:

- a daemon thread scans every ``interval`` seconds (default 60,
  env ``V5_WATCHDOG_INTERVAL``; ``V5_WATCHDOG_OFF=1`` disables);
- snapshots come from the live ``tasks`` / ``task_events`` tables;
- the notifier posts a real channel message with structured mentions
  via ``Store.post_message`` (the existing mention hook wakes seats;
  signalling only, no model call);
- the reassigner is the platform's own coordinator CAS path
  (``coordinator_reassign_task`` with ``expected_version`` fencing,
  unrestricted because the watchdog is the platform itself);
- idle seats are enabled agents holding no claimed task and no other
  queued assignment (optional allowlist env ``V5_WATCHDOG_SEATS``,
  comma-separated seat ids);
- dedup / once-keys / audit persist in ``watchdog.db`` beside the
  platform DB, so a restart cannot re-nudge or re-reassign.

Deployment is unchanged: ``platform.main`` starts this beside the
wake pump. Nothing here merges, deploys or restarts anything by
itself; it only takes effect when the operator deploys this build.
"""
from __future__ import annotations

import logging
import os
import threading
import time

from task_watchdog import (ReassignRejected, SqliteStore, TaskSnapshot,
                           TaskWatchdog)

_log = logging.getLogger(__name__)
CHAIR_SEAT = "muse"
_PROGRESS_KINDS = ("progress", "claimed", "rework_started")
# Events that (re)enter queued / change the assignee: the queued timer
# anchors here, never on tasks.updated_at (any queued-state write
# would otherwise reset the timeout). A reassignment intentionally
# restarts the new assignee's timer.
_QUEUED_ANCHOR_KINDS = ("created", "reassigned", "requeued",
                        "changes_requested", "rework_started",
                        "lease_expired")


class WatchdogHost:
    def __init__(self, store, watchdog_db_path, *, clock=time.time,
                 seat_allowlist=None):
        self.store = store
        self.clock = clock
        self.seat_allowlist = seat_allowlist
        self._channels: dict[str, str] = {}
        self._member_channels: dict[str, str] = {}
        self.watchdog = TaskWatchdog(
            notifier=self._notify,
            reassigner=self._reassign,
            idle_seats=self._idle_seats,
            store=SqliteStore(watchdog_db_path),
            clock=clock,
            chair_seat=CHAIR_SEAT)

    # -- snapshot ------------------------------------------------------
    def snapshots(self):
        conn = self.store._conn
        with self.store._lock:
            rows = conn.execute(
                "SELECT task_id, title, state, assignee_id, claimed_by_id,"
                " version, round, updated_at, created_at, channel_id,"
                " project_id,"
                " verdict, reviewed_at FROM tasks"
                " WHERE state IN ('queued','claimed')").fetchall()
            snaps, verdicts = [], {}
            for r in rows:
                r = dict(r)
                last = conn.execute(
                    "SELECT MAX(at) AS at FROM task_events"
                    " WHERE task_id=? AND kind IN (?,?,?)",
                    (r["task_id"], *_PROGRESS_KINDS)).fetchone()["at"]
                anchor = conn.execute(
                    "SELECT MAX(at) AS at FROM task_events"
                    " WHERE task_id=? AND kind IN (%s)"
                    % ",".join("?" * len(_QUEUED_ANCHOR_KINDS)),
                    (r["task_id"], *_QUEUED_ANCHOR_KINDS)).fetchone()["at"]
                channel = r.get("channel_id") or r.get("project_id")
                self._channels[r["task_id"]] = channel
                self._member_channels[r["task_id"]] = r.get("channel_id")
                snaps.append(TaskSnapshot(
                    task_id=r["task_id"], title=r["title"],
                    state=r["state"], assignee=r["assignee_id"],
                    claimed_by=r["claimed_by_id"], version=r["version"],
                    round=r["round"] or 1,
                    queued_at=anchor or r.get("created_at") or r["updated_at"],
                    last_progress_at=last or r["updated_at"],
                    channel_id=channel))
                if r["state"] == "queued" and r.get("verdict") == "changes_requested":
                    verdicts[r["task_id"]] = r.get("reviewed_at")
            return snaps, verdicts

    # -- ports -----------------------------------------------------------
    def _notify(self, action):
        channel = self._channels.get(action.task_id)
        if not channel:
            raise RuntimeError(f"no channel for task {action.task_id}")
        mentions = [m for m in action.mentions
                    if self.store.get_member_role(channel, m) is not None]
        self.store.post_message(
            CHAIR_SEAT, "Muse", channel, action.text,
            mentions=mentions or None,
            idempotency_key=action.idempotency_key)

    def _reassign(self, task_id, expected_version, new_seat):
        try:
            self.store.coordinator_reassign_task(
                CHAIR_SEAT, task_id, new_seat,
                "watchdog: queued 超 15 分钟未领，自动改派空闲席位",
                expected_version=expected_version, unrestricted=True)
            return True
        except Exception as exc:
            code = getattr(exc, "code", "")
            if code == "assignee_not_member" or "不存在" in str(exc):
                # Eligibility rejection, not a CAS race: let the
                # watchdog exclude this candidate and try the next.
                raise ReassignRejected(f"{code or exc}: seat={new_seat}")
            _log.info("watchdog reassign lost task=%s seat=%s: %s",
                      task_id, new_seat, exc)
            return False

    def _idle_seats(self, task=None):
        conn = self.store._conn
        with self.store._lock:
            busy = {r[0] for r in conn.execute(
                "SELECT claimed_by_id FROM tasks WHERE state='claimed'"
                " AND claimed_by_id IS NOT NULL")}
            busy |= {r[0] for r in conn.execute(
                "SELECT assignee_id FROM tasks WHERE state='queued'"
                " AND assignee_id IS NOT NULL")}
            seats = [a["id"] for a in self.store.list_agents()
                     if a.get("enabled") and a["id"] not in busy
                     and a["id"] != CHAIR_SEAT]
        if self.seat_allowlist is not None:
            seats = [s for s in seats if s in self.seat_allowlist]
        # Membership filter (review blocker): coordinator_reassign_task
        # rejects non-members of the task channel, so a non-member
        # head candidate must never be offered for that task.
        member_channel = None
        if task is not None:
            member_channel = (self._member_channels.get(task.task_id)
                              or getattr(task, "channel_id", None))
        if member_channel:
            seats = [s for s in seats
                     if self.store.get_member_role(member_channel, s)
                     is not None]
        return seats

    # -- scan --------------------------------------------------------------
    def scan_once(self, now=None):
        now = self.clock() if now is None else now
        snaps, verdicts = self.snapshots()
        actions = self.watchdog.scan(snaps, now)
        by_id = {s.task_id: s for s in snaps}
        for task_id, reviewed_at in verdicts.items():
            action = self.watchdog.on_changes_requested(
                by_id[task_id],
                verdict_id=f"reviewed:{reviewed_at}" if reviewed_at else None,
                now=now)
            if action is not None:
                actions.append(action)
        return actions


class _Runner:
    def __init__(self, host, interval):
        self.host = host
        self.interval = interval
        self._stop = threading.Event()
        self._thread = threading.Thread(
            target=self._loop, name="task-watchdog", daemon=True)

    def _loop(self):
        while True:
            try:
                actions = self.host.scan_once()
                for a in actions:
                    _log.info("watchdog %s task=%s delivered=%s conflict=%s",
                              a.kind, a.task_id, a.delivered, a.conflict)
            except Exception:
                _log.exception("watchdog scan failed; retrying next tick")
            if self._stop.wait(self.interval):
                return

    def start(self):
        self._thread.start()
        return self

    def stop(self):
        self._stop.set()


def start_task_watchdog(store, db_path, *, environ=None):
    """Start the resident watchdog beside the wake pump. Returns a
    runner with ``stop()``, or None when disabled by env."""
    env = os.environ if environ is None else environ
    if env.get("V5_WATCHDOG_OFF") == "1":
        _log.info("task watchdog disabled by V5_WATCHDOG_OFF=1")
        return None
    interval = float(env.get("V5_WATCHDOG_INTERVAL") or 60)
    allow = env.get("V5_WATCHDOG_SEATS")
    allowlist = ({s.strip() for s in allow.split(",") if s.strip()}
                 if allow else None)
    data_dir = os.path.dirname(os.path.abspath(db_path))
    host = WatchdogHost(store, os.path.join(data_dir, "watchdog.db"),
                        seat_allowlist=allowlist)
    runner = _Runner(host, interval).start()
    _log.info("task watchdog resident interval=%ss seats=%s",
              interval, sorted(allowlist) if allowlist else "all-idle")
    return runner
