"""Task autopilot: classify every stuck task and plan its release.

Deterministic framework, optional local-model judgement. The planner is
pure: snapshots in, actions out. The host executes actions through the
platform's own CAS paths (reassign / cancel / notify) and audits them.

Stuck causes handled (not only lease expiry):
- zombie review/pack subtask: parent terminal, or duplicate review
  child for the same parent (keep newest, cancel the rest);
- review queued/dispatched too long, or reviewer busy with another
  claimed task (one-seat-one-task): reassign to an idle reviewer;
- claimed with expired lease: expire back to queued;
- claimed silent too long: nudge, never force-release before lease;
- reviewing parent with no live review child: escalate to chair;
- needs_decision / blocked ageing: escalate to chair with cause;
- queued work ageing: reassign to idle seat (existing watchdog also
  covers this; planner emits it so one scan digests everything).

Local model judgement: ``judge(action, snapshot) -> "go"|"wait"`` may
veto ambiguous actions (reassign/escalate/nudge). Zombie cleanup and
lease expiry are factual, never vetoed. Fail-closed: without a judge,
or on bad output / stale state, ambiguous actions wait — deterministic
rules alone never execute an ambiguous action (round3).
"""
from __future__ import annotations

from dataclasses import dataclass
from typing import Callable, Optional

REVIEW_STALE_AFTER = 15 * 60
QUEUED_STALE_AFTER = 15 * 60
CLAIMED_SILENT_AFTER = 5 * 60
DECISION_STALE_AFTER = 30 * 60
TERMINAL = frozenset(("done", "cancelled", "approved"))
LIVE_REVIEW = frozenset(("queued", "dispatched", "claimed", "blocked"))


@dataclass(frozen=True)
class Snap:
    task_id: str
    title: str = ""
    state: str = "queued"
    kind: str = "work"
    assignee: Optional[str] = None
    claimed_by: Optional[str] = None
    parent_id: Optional[str] = None
    version: int = 0
    updated_at: float = 0.0
    lease_until: Optional[float] = None
    channel_id: Optional[str] = None


@dataclass(frozen=True)
class Action:
    kind: str  # cancel_zombie|reassign|expire_lease|nudge|escalate
    task_id: str
    cause: str
    new_seat: Optional[str] = None
    # Ordered fallback candidates for reassign: host tries each in
    # turn when eligibility rejects one (assignee_not_member), and
    # stops on success or on a CAS conflict.
    candidates: tuple = ()
    mentions: tuple = ()
    text: str = ""

    @property
    def key(self):
        return f"autopilot:{self.kind}:{self.task_id}:{self.cause}"


def plan(snaps, now, *, idle_work=(), idle_review=(), chair="muse",
         judge: Optional[Callable] = None):
    by_id = {s.task_id: s for s in snaps}

    def pool_candidates(pool, snap):
        # idle pools may be a plain sequence or a per-task callable
        # (host passes one filtered by the task's channel membership).
        return list(pool(snap) if callable(pool) else pool)
    busy = {s.claimed_by for s in snaps
            if s.state == "claimed" and s.claimed_by}
    actions = []

    def emit(action, snap, factual=False):
        if not factual and judge is None:
            return  # no judge wired: ambiguous actions fail closed
        if judge is not None and not factual:
            try:
                if judge(action, snap) != "go":
                    return
            except Exception:
                return  # bad model output: wait, never spam
        actions.append(action)

    # Duplicate live review children per parent: keep newest.
    reviews_by_parent = {}
    for s in snaps:
        if s.kind == "review" and s.parent_id and s.state in LIVE_REVIEW:
            reviews_by_parent.setdefault(s.parent_id, []).append(s)
    duplicates = set()
    for kids in reviews_by_parent.values():
        if len(kids) > 1:
            kids.sort(key=lambda s: s.updated_at)
            duplicates.update(s.task_id for s in kids[:-1])

    for s in snaps:
        age = now - (s.updated_at or now)
        parent = by_id.get(s.parent_id) if s.parent_id else None
        if s.kind in ("review", "pack") and s.state in LIVE_REVIEW | {"queued"}:
            if parent is not None and parent.state in TERMINAL:
                emit(Action("cancel_zombie", s.task_id, "parent_terminal",
                            text=f"僵尸子单自动清理：父单已终态 {s.task_id}"),
                     s, factual=True)
                continue
            if s.task_id in duplicates:
                emit(Action("cancel_zombie", s.task_id, "duplicate_review",
                            text=f"重复审查子单自动清理：{s.task_id}"),
                     s, factual=True)
                continue
        if s.state == "claimed" and s.lease_until and s.lease_until <= now:
            emit(Action("expire_lease", s.task_id, "lease_expired"),
                 s, factual=True)
            continue
        if s.kind == "review" and s.state in ("queued", "dispatched"):
            reviewer_busy = s.assignee in busy and s.assignee is not None
            if age >= REVIEW_STALE_AFTER or reviewer_busy:
                cands = [x for x in pool_candidates(idle_review, s)
                         if x != s.assignee
                         and not (parent and x == parent.assignee)]
                cand = cands[0] if cands else None
                if cand:
                    emit(Action("reassign", s.task_id,
                                "reviewer_busy" if reviewer_busy
                                else "review_stale", new_seat=cand,
                                candidates=tuple(cands),
                                mentions=(cand,),
                                text=f"审查自动分流：{s.title} 改派 {cand}，请领单审查"),
                         s)
                elif age >= REVIEW_STALE_AFTER:
                    emit(Action("escalate", s.task_id, "no_idle_reviewer",
                                mentions=(chair,),
                                text=f"审查单无空闲审查席：{s.title}"), s)
            continue
        if s.state == "queued" and s.kind == "work" \
                and age >= QUEUED_STALE_AFTER:
            cands = [x for x in pool_candidates(idle_work, s)
                     if x != s.assignee]
            cand = cands[0] if cands else None
            if cand:
                emit(Action("reassign", s.task_id, "queued_stale",
                            new_seat=cand, candidates=tuple(cands),
                            mentions=(cand,),
                            text=f"排队自动改派：{s.title} 改派 {cand}，请领单"),
                     s)
            else:
                emit(Action("escalate", s.task_id, "no_idle_seat",
                            mentions=(chair,),
                            text=f"排队单无空闲席位：{s.title}"), s)
            continue
        if s.state == "claimed" and age > CLAIMED_SILENT_AFTER:
            emit(Action("nudge", s.task_id, "claimed_silent",
                        mentions=(s.claimed_by,) if s.claimed_by else (),
                        text=f"停摆催报：已停摆 {int(age // 60)} 分钟（超 5 分钟无 progress），请立刻 report_progress：{s.title}"),
                 s)
            continue
        if s.state in ("needs_decision", "blocked") \
                and age >= DECISION_STALE_AFTER:
            emit(Action("escalate", s.task_id, s.state,
                        mentions=(chair,),
                        text=f"{s.state} 单积压待处理：{s.title}"), s)
            continue
        if s.state == "reviewing" and s.kind == "work":
            kids = reviews_by_parent.get(s.task_id, [])
            if not kids and age >= REVIEW_STALE_AFTER:
                emit(Action("escalate", s.task_id, "reviewing_no_child",
                            mentions=(chair,),
                            text=f"待审父单无审查子单：{s.title}"), s)
    return actions
