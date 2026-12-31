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
  comma-separated seat ids), further filtered by candidate exclusion:
  owner/app machine-owner seats, test seats, disabled/deleted seats and
  review-only seats (for work tasks) never receive a reassignment; a
  review task only goes to a seat whose roles include ``review``. With
  no eligible candidate the task stays queued and escalates to the
  chair instead of being forced onto an ineligible seat;
- dedup / once-keys / audit persist in ``watchdog.db`` beside the
  platform DB, so a restart cannot re-nudge or re-reassign.

Deployment is unchanged: ``platform.main`` starts this beside the
wake pump. Nothing here merges, deploys or restarts anything by
itself; it only takes effect when the operator deploys this build.
"""
from __future__ import annotations

import json
import logging
import os
import subprocess
import threading
import time

from task_watchdog import (ReassignRejected, SqliteStore, TaskSnapshot,
                           TaskWatchdog)
import task_autopilot

_log = logging.getLogger(__name__)
CHAIR_SEAT = "muse"
_PROGRESS_KINDS = ("progress",)
_CLAIMED_KINDS = ("claimed", "rework_started")
# Events that (re)enter queued / change the assignee: the queued timer
# anchors here, never on tasks.updated_at (any queued-state write
# would otherwise reset the timeout). A reassignment intentionally
# restarts the new assignee's timer.
_QUEUED_ANCHOR_KINDS = ("created", "reassigned", "requeued",
                        "changes_requested", "rework_started",
                        "lease_expired")


# Machine-owner seats never take reassigned work: ``app`` is the owner
# seat and ``local-app`` its merged local alias (platform
# MACHINE_OWNER_SEAT_IDS). ``owner`` scope is likewise excluded.
_NEVER_REASSIGN_IDS = frozenset(("app", "local-app", "owner"))


def _csv(value):
    if isinstance(value, (list, tuple, set)):
        return {str(v).strip() for v in value if str(v).strip()}
    return {v.strip() for v in str(value or "").split(",") if v.strip()}


def _candidate_eligible(agent, kind="work"):
    """Watchdog reassignment candidate exclusion (existing fields only).

    Excluded: disabled/deleted seats; owner/app/local-app machine-owner
    seats (id or ``owner`` scope); test seats (``test`` marker in id,
    name or tool_profile, e.g. local-app); review-only seats
    (roles == {review}) for work/pack tasks. Review tasks require the
    ``review`` role when roles are recorded; seats with no recorded
    roles keep the legacy behaviour for work but are not assumed
    review-eligible. No eligible candidate -> caller escalates and the
    task stays queued.
    """
    if not agent.get("enabled") or agent.get("deleted_at"):
        return False
    seat = agent.get("id") or ""
    scopes = _csv(agent.get("scopes"))
    roles = _csv(agent.get("roles"))
    if seat in _NEVER_REASSIGN_IDS or "owner" in scopes:
        return False
    marker = " ".join(str(agent.get(k) or "") for k in
                      ("id", "name", "tool_profile")).lower()
    if "test" in marker:
        return False
    if kind == "review":
        return "review" in roles
    if (agent.get("tool_profile") or "") in ("worker_review", "worker_chat"):
        return False
    return roles != {"review"}


def _command_judge(cmd, timeout=10):
    """Local-model judge provider: operator-configured command.

    The command receives one JSON object on stdin
    (``{"action": {...}, "task": {...}}``) and must print ``go`` or
    ``wait`` as its first stdout token. Non-zero exit, timeout or
    any other output raises, and the planner then waits on that
    ambiguous action (factual cleanup is never judged). Wired in
    production via env ``V5_AUTOPILOT_JUDGE_CMD``; unset means no
    judge and the deterministic rules run as-is.
    """
    def judge(action, snap):
        payload = json.dumps({
            "action": {"kind": action.kind, "task_id": action.task_id,
                       "cause": action.cause,
                       "new_seat": action.new_seat},
            "task": {"task_id": snap.task_id, "title": snap.title,
                     "state": snap.state, "kind": snap.kind,
                     "assignee": snap.assignee,
                     "claimed_by": snap.claimed_by,
                     "parent_id": snap.parent_id,
                     "channel_id": snap.channel_id}})
        out = subprocess.run(cmd, shell=True, input=payload,
                             capture_output=True, text=True,
                             timeout=timeout)
        if out.returncode != 0:
            raise RuntimeError(f"judge exit {out.returncode}")
        verdict = (out.stdout or "").strip().lower().split()
        if not verdict or verdict[0] not in ("go", "wait"):
            raise ValueError("bad judge output")
        return verdict[0]
    return judge


class WatchdogHost:
    def __init__(self, store, watchdog_db_path, *, clock=time.time,
                 seat_allowlist=None, judge=None, judge_cmd=None):
        self.store = store
        self.clock = clock
        self.seat_allowlist = seat_allowlist
        self.judge = judge if judge is not None else (
            _command_judge(judge_cmd) if judge_cmd else None)
        self._channels: dict[str, str] = {}
        self._member_channels: dict[str, str] = {}
        self._has_kind = None  # probed lazily (older test DBs lack kind)
        self._has_reserved = None  # probed lazily (older test DBs)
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
        if self._has_kind is None:
            with self.store._lock:
                cols = {r[1] for r in conn.execute("PRAGMA table_info(tasks)")}
            self._has_kind = "kind" in cols
            self._has_reserved = {"reserved_for_id", "reserved_until"} <= cols
        with self.store._lock:
            rows = conn.execute(
                "SELECT task_id, title, state, assignee_id, claimed_by_id,"
                " version, round, updated_at, created_at, channel_id,"
                " project_id," + (" kind," if self._has_kind else "")
                + (" reserved_for_id, reserved_until," if self._has_reserved else "")
                + " verdict, reviewed_at FROM tasks"
                " WHERE state IN ('queued','claimed')").fetchall()
            snaps, verdicts = [], {}
            for r in rows:
                r = dict(r)
                last = conn.execute(
                    "SELECT MAX(at) AS at FROM task_events"
                    " WHERE task_id=? AND kind IN (%s)"
                    % ",".join("?" * len(_PROGRESS_KINDS)),
                    (r["task_id"], *_PROGRESS_KINDS)).fetchone()["at"]
                claimed_at = conn.execute(
                    "SELECT MAX(at) AS at FROM task_events"
                    " WHERE task_id=? AND kind IN (%s)"
                    % ",".join("?" * len(_CLAIMED_KINDS)),
                    (r["task_id"], *_CLAIMED_KINDS)).fetchone()["at"]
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
                    last_progress_at=last,
                    claimed_at=claimed_at or r["updated_at"],
                    channel_id=channel,
                    kind=(r.get("kind") or "work") if self._has_kind else "work",
                    reserved_for_id=r.get("reserved_for_id") if self._has_reserved else None,
                    reserved_until=r.get("reserved_until") if self._has_reserved else None))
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
            kind = getattr(task, "kind", None) or "work"
            seats = [a["id"] for a in self.store.list_agents()
                     if a["id"] not in busy and a["id"] != CHAIR_SEAT
                     and _candidate_eligible(a, kind)]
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
    def _autopilot_once(self, now):
        """Digest every stuck cause, not only queued/claimed.

        Factual cleanup (zombie subtasks, expired leases) runs every
        scan; ambiguous actions are deduped by notice interval so a
        stuck task is nudged/escalated at most once per interval.
        """
        try:
            self.store.expire_leases()
        except Exception:
            _log.exception("autopilot expire_leases failed")
        conn = self.store._conn
        with self.store._lock:
            # Older DBs/test fakes may lack kind/parent/lease columns;
            # select NULL defaults for those instead of crashing scan.
            cols = {r[1] for r in conn.execute("PRAGMA table_info(tasks)")}
            def col(name):
                return name if name in cols else f"NULL AS {name}"
            select = ("SELECT task_id,title,state," + col("kind") +
                      ",assignee_id,claimed_by_id," + col("parent_id") +
                      ",version,updated_at," + col("lease_until") +
                      ",channel_id,project_id FROM tasks")
            rows = [dict(r) for r in conn.execute(
                select + " WHERE state NOT IN"
                " ('done','cancelled','approved')")]
            parents = {r["parent_id"] for r in rows
                       if r.get("parent_id")}
            extra = []
            for pid in parents:
                r = conn.execute(select + " WHERE task_id=?",
                                 (pid,)).fetchone()
                if r:
                    extra.append(dict(r))
        snaps = []
        for r in rows + extra:
            channel = r.get("channel_id") or r.get("project_id")
            self._channels[r["task_id"]] = channel
            self._member_channels[r["task_id"]] = r.get("channel_id")
            snaps.append(task_autopilot.Snap(
                task_id=r["task_id"], title=r["title"] or "",
                state=r["state"], kind=r.get("kind") or "work",
                assignee=r["assignee_id"], claimed_by=r["claimed_by_id"],
                parent_id=r.get("parent_id"), version=r["version"],
                updated_at=r["updated_at"] or now,
                lease_until=r.get("lease_until"), channel_id=channel))
        # Per-task candidate pools: _idle_seats(snap) filters by the
        # task's own channel membership and kind, so a review task
        # never gets a non-member head candidate for its channel.
        done = []
        for a in task_autopilot.plan(
                snaps, now,
                idle_work=lambda snap: self._idle_seats(snap),
                idle_review=lambda snap: self._idle_seats(snap),
                chair=CHAIR_SEAT, judge=self.judge):
            try:
                if a.cause in ("queued_stale", "no_idle_seat"):
                    # Queued-work reassign/escalate stays with the
                    # watchdog below (queued anchor + dedup); running
                    # it here too would reassign twice per scan.
                    continue
                if a.kind == "cancel_zombie":
                    snap = next((s for s in snaps
                                 if s.task_id == a.task_id), None)
                    if snap is None:
                        # No snapshot version to fence on: fail closed
                        # instead of an unfenced cancel.
                        _log.warning(
                            "autopilot cancel_zombie task=%s skipped: "
                            "no snapshot for CAS fence", a.task_id)
                        continue
                    try:
                        self.store.coordinator_cancel_task(
                            CHAIR_SEAT, a.task_id, a.text or a.cause,
                            expected_version=snap.version,
                            unrestricted=True)
                    except Exception as exc:
                        if getattr(exc, "code", None) == "stale_version" \
                                or "stale_version" in str(exc):
                            # Task moved after the planner snapshot
                            # (claimed / requeued / decided): record
                            # the CAS conflict and skip. Never re-read
                            # and blindly retry -- the next scan
                            # re-plans from fresh state.
                            _log.info(
                                "autopilot cancel_zombie task=%s CAS "
                                "conflict (snapshot v%s): %s; skipped",
                                a.task_id, snap.version, exc)
                            continue
                        raise
                elif a.kind == "reassign":
                    snap = next(s for s in snaps if s.task_id == a.task_id)
                    moved = False
                    for cand in a.candidates or (a.new_seat,):
                        try:
                            moved = self._reassign(a.task_id,
                                                   snap.version, cand)
                        except ReassignRejected:
                            continue  # ineligible: try next candidate
                        break  # success, or CAS conflict: stop
                    if not moved:
                        continue
                elif a.kind == "nudge":
                    continue  # claimed nudge stays with the watchdog
                elif a.kind == "expire_lease":
                    # expire_leases above normally sweeps first; this
                    # fires only if that sweep failed or raced, so
                    # re-run the platform sweep instead of dead code.
                    self.store.expire_leases()
                else:
                    if not self.watchdog.store.claim_notice(
                            a.key, now, 30 * 60):
                        continue
                    channel = self._channels.get(a.task_id)
                    if not channel:
                        continue
                    mentions = [m for m in a.mentions if m and
                                self.store.get_member_role(channel, m)
                                is not None]
                    self.store.post_message(
                        CHAIR_SEAT, "Muse", channel, a.text,
                        mentions=mentions or None,
                        idempotency_key=f"{a.key}:{int(now // 1800)}")
                done.append(a)
                _log.info("autopilot %s task=%s cause=%s seat=%s",
                          a.kind, a.task_id, a.cause, a.new_seat)
            except Exception:
                _log.exception("autopilot action failed %s %s",
                               a.kind, a.task_id)
        return done

    def scan_once(self, now=None):
        now = self.clock() if now is None else now
        self._autopilot_once(now)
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
    judge_cmd = env.get("V5_AUTOPILOT_JUDGE_CMD") or None
    host = WatchdogHost(store, os.path.join(data_dir, "watchdog.db"),
                        seat_allowlist=allowlist, judge_cmd=judge_cmd)
    runner = _Runner(host, interval).start()
    _log.info("task watchdog resident interval=%ss seats=%s judge=%s",
              interval, sorted(allowlist) if allowlist else "all-idle",
              "cmd" if judge_cmd else "off")
    return runner
