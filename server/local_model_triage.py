"""Local-model triage: watchdog judgement / message routing / task patrol.

Seat C of the local small-model seats (2026-12-24). This module is the
platform-side *judgement* layer only. It does not send channel messages,
claim/reassign/cancel tasks, or touch the database; the host feeds it a
fresh snapshot read from the store and executes (or ignores) the returned
decision through the existing watchdog/host paths.

Safety rules, in priority order:

1. Fresh state only. Every input carries ``fetched_at`` (epoch seconds,
   when the host read it from the store). A snapshot older than
   ``max_state_age`` is never judged: the decision is ``wait`` with
   reason ``stale_state`` and no message. Judging on expired state is
   how seats get nudged for work they already finished.
2. Rules bound the model. Deterministic rules first compute the set of
   *allowed* actions for the live state. The local model may only pick
   inside that set; a pick outside it, unparseable output, a timeout or
   an unavailable model all fall back to ``wait`` (host may escalate to
   the cloud judge). Never emit a message without a judgement -- no
   judgement, no spam.
3. Per-seat prompts never mix. A nudge message embeds exactly the
   target seat's own connector prompt from ``SEAT_PROMPTS``; an unknown
   seat gets no prompt and the decision escalates instead of guessing.
   Dispatch through the ``@V5 Platform`` mention is Gemini-only.
4. Message triage wakes nobody by default. An explicit ``mentions``
    field (including ``[]``) is the sole wake authority: exactly the
    mentioned known seats wake (never the sender), and a list that
    filters to empty waits instead of falling through to the model.
    Only when the field is absent may the body be read: a body
    ``@V5 Platform`` is Gemini-only and never reaches model triage,
    explicit body ``@seat`` mentions wake exactly those seats, and
    otherwise a seat is woken only when the sender is a dispatching
    seat (app/muse/chatgpt) *and* the model names a known seat with
    high confidence; model unavailable means wake nobody.
5. Patrol reports, never cancels. Stuck / duplicate / expired-
   prerequisite findings are report-only items for the chair.

Production stays off: the host keeps ``V5_WATCHDOG_OFF=1`` and nothing
here is wired into the running server by this change.
"""
from __future__ import annotations

import json
import re
import time
from dataclasses import dataclass, field
from typing import Callable, Iterable, Optional

# A judge is the local-model boundary (seat B resident service, or a
# cloud fallback). It receives one prompt and returns raw text (expected
# to contain one JSON object) or None when unavailable. It must not
# raise for ordinary unavailability; if it does, we treat it as None.
Judge = Callable[[str], Optional[str]]

MAX_STATE_AGE = 60.0          # seconds; older snapshots are not judged
QUEUED_NUDGE_AFTER = 5 * 60
QUEUED_REASSIGN_AFTER = 15 * 60
CLAIMED_NUDGE_AFTER = 15 * 60
CLAIMED_ESCALATE_AFTER = 60 * 60
HIGH_CONFIDENCE = 0.8

CHAIR_SEAT = "muse"
PLATFORM_MENTION = "v5-platform"   # "@V5 Platform" dispatch mention
PLATFORM_ONLY_SEAT = "gemini"      # ... may only dispatch Gemini
# Real channel messages carry "@V5 Platform" in the body text; there is
# no "v5-platform" channel member, so structured mentions never hold
# it. Match the live spelling, tolerating case and spacing variants.
PLATFORM_TEXT_RE = re.compile(r"@\s*V5\s+Platform\b", re.IGNORECASE)
BODY_MENTION_RE = re.compile(r"@([A-Za-z][A-Za-z0-9_-]*)")
DISPATCH_SENDERS = frozenset({"app", "local-app", "owner", "muse", "chatgpt"})

# One connector prompt per seat. A message for seat X embeds only
# SEAT_PROMPTS[X]; prompts are never concatenated or substituted.
SEAT_PROMPTS = {
    "muse": "主席位：请用连接器 list_my_tasks 查单、claim_task 领单、"
            "get_work_context 看材料、submit_result 交结论。阻塞立刻 report_progress 上报。",
    "muse1": "请用连接器 list_my_tasks 查单、claim_task 领单、"
             "get_work_context 看材料、submit_result 交结论。阻塞立刻 report_progress 上报。",
    "muse2": "请用连接器 list_my_tasks 查单、claim_task 领单、"
             "get_work_context 看材料、submit_result 交结论。阻塞立刻 report_progress 上报。",
    "muse3": "请用连接器 list_my_tasks 查单、claim_task 领单、"
             "get_work_context 看材料、submit_result 交结论。阻塞立刻 report_progress 上报。",
    "muse4": "请用连接器 list_my_tasks 查单、claim_task 领单、"
             "get_work_context 看材料、submit_result 交结论。阻塞立刻 report_progress 上报。",
    "chatgpt": "审查席：请用连接器 list_my_tasks 查审查单、claim_task 领单、"
               "get_work_context 看材料、submit_result 交 verdict。阻塞立刻上报。",
    # No "@V5 Platform" in the prompt itself: seat_message adds it once
    # for Gemini, so a rendered message never mentions it twice.
    "gemini": "请用连接器 list_my_tasks 查单、claim_task 领单、"
              "get_work_context 看材料、submit_result 交结论。阻塞立刻上报。",
    "doubao": "请用连接器 list_my_tasks 查单、claim_task 领单、"
              "get_work_context 看材料、submit_result 交结论。阻塞立刻上报。",
}


@dataclass
class Decision:
    action: str            # wait | nudge | reassign | escalate | wake | report
    reason: str
    source: str            # rule | model | fallback
    seat: Optional[str] = None        # target seat, if any
    mentions: list = field(default_factory=list)
    text: str = ""                    # short message; "" means send nothing
    idempotency_key: str = ""


def _fresh(fetched_at: Optional[float], now: float, max_age: float) -> bool:
    return fetched_at is not None and 0 <= now - fetched_at <= max_age


def _ask(judge: Optional[Judge], prompt: str) -> Optional[dict]:
    """Run the judge and parse one JSON object; None on any failure."""
    if judge is None:
        return None
    try:
        raw = judge(prompt)
    except Exception:
        return None
    if not raw or not isinstance(raw, str):
        return None
    start, end = raw.find("{"), raw.rfind("}")
    if start < 0 or end <= start:
        return None
    try:
        obj = json.loads(raw[start:end + 1])
    except (ValueError, TypeError):
        return None
    return obj if isinstance(obj, dict) else None


def validate_dispatch(mention: Optional[str], seat: Optional[str]) -> bool:
    """@V5 Platform dispatches Gemini only; other mentions unrestricted."""
    if mention == PLATFORM_MENTION:
        return seat == PLATFORM_ONLY_SEAT
    return True


def seat_message(seat: str, headline: str) -> Optional[str]:
    """Short message carrying only this seat's own connector prompt."""
    prompt = SEAT_PROMPTS.get(seat)
    if prompt is None:
        return None
    # Gemini is dispatched through the platform mention, exactly once;
    # other seats are mentioned by their own seat id.
    mention = "@V5 Platform" if seat == PLATFORM_ONLY_SEAT else f"@{seat}"
    return f"{mention} {headline} {prompt}"


# ---------------------------------------------------------------- watchdog

def allowed_watchdog_actions(task: dict, now: float) -> list:
    """Deterministic bound: what may happen to this task right now."""
    state = task.get("state")
    if state == "queued":
        queued_at = task.get("queued_at")
        if queued_at is None:
            return ["wait"]
        age = now - queued_at
        if age >= QUEUED_REASSIGN_AFTER:
            return ["wait", "nudge", "reassign", "escalate"]
        if age >= QUEUED_NUDGE_AFTER:
            return ["wait", "nudge", "escalate"]
        return ["wait"]
    if state == "claimed":
        last = task.get("last_progress_at")
        if last is None:
            return ["wait"]
        age = now - last
        if age >= CLAIMED_ESCALATE_AFTER:
            return ["wait", "nudge", "escalate"]
        if age >= CLAIMED_NUDGE_AFTER:
            return ["wait", "nudge"]
        return ["wait"]
    # reviewing / approved / done / unknown: watchdog does not act.
    return ["wait"]


def judge_watchdog(task: dict, *, judge: Optional[Judge] = None,
                   now: Optional[float] = None,
                   max_state_age: float = MAX_STATE_AGE,
                   idle_seats: Iterable[str] = ()) -> Decision:
    """Decide wait / nudge / reassign / escalate for one live task.

    ``task`` is a fresh store snapshot: task_id, title, state, assignee,
    claimed_by, version, queued_at, last_progress_at, fetched_at.
    Reassign additionally requires a known idle seat other than the
    current assignee; without one it degrades to escalate.
    """
    now = time.time() if now is None else now
    task_id = str(task.get("task_id") or "")
    key = f"watchdog:{task_id}:v{task.get('version', 0)}"
    if not _fresh(task.get("fetched_at"), now, max_state_age):
        return Decision("wait", "stale_state", "fallback",
                        idempotency_key=key)
    allowed = allowed_watchdog_actions(task, now)
    if allowed == ["wait"]:
        return Decision("wait", "within_threshold", "rule",
                        idempotency_key=key)

    prompt = (
        "你是任务看门狗判断器。只输出一个JSON对象:"
        '{"action":"wait|nudge|reassign|escalate","reason":"简短原因"}。'
        f"允许动作:{allowed}。任务实时状态:{json.dumps(task, ensure_ascii=False)}"
        f"当前时间:{now}。状态刚从库里读出,不要假设过期信息。"
    )
    verdict = _ask(judge, prompt)
    if verdict is None:
        # No judgement -> no message. Host may retry / go cloud.
        return Decision("wait", "model_unavailable", "fallback",
                        idempotency_key=key)
    action = verdict.get("action")
    if action not in allowed:
        return Decision("wait", "model_out_of_bounds", "fallback",
                        idempotency_key=key)
    reason = str(verdict.get("reason") or "model")[:200]
    if action == "wait":
        return Decision("wait", reason, "model", idempotency_key=key)

    assignee = task.get("claimed_by") or task.get("assignee")
    title = str(task.get("title") or task_id)
    if action == "reassign":
        candidates = [s for s in idle_seats
                      if s and s != assignee and s in SEAT_PROMPTS]
        if not candidates:
            action, reason = "escalate", "no_idle_candidate"
        else:
            seat = candidates[0]
            text = seat_message(seat, f"任务 {task_id[:8]}《{title}》改派给你。")
            return Decision("reassign", reason, "model", seat=seat,
                            mentions=[seat], text=text or "",
                            idempotency_key=key)
    if action == "nudge":
        if not assignee or assignee not in SEAT_PROMPTS:
            return Decision("escalate", "unknown_assignee", "fallback",
                            seat=CHAIR_SEAT, mentions=[CHAIR_SEAT],
                            text=seat_message(
                                CHAIR_SEAT,
                                f"任务 {task_id[:8]}《{title}》超时且席位未知,请裁定。") or "",
                            idempotency_key=key)
        text = seat_message(assignee, f"任务 {task_id[:8]}《{title}》等待超时,请领单/报进度。")
        return Decision("nudge", reason, "model", seat=assignee,
                        mentions=[assignee], text=text or "",
                        idempotency_key=key)
    # escalate
    text = seat_message(CHAIR_SEAT,
                        f"任务 {task_id[:8]}《{title}》超时升级:{reason}。请裁定催领/改派。")
    return Decision("escalate", reason, "model", seat=CHAIR_SEAT,
                    mentions=[CHAIR_SEAT], text=text or "",
                    idempotency_key=key)


# ----------------------------------------------------------------- triage

def triage_message(message: dict, *, judge: Optional[Judge] = None,
                   now: Optional[float] = None,
                   max_state_age: float = MAX_STATE_AGE,
                   known_seats: Optional[Iterable[str]] = None) -> Decision:
    """Decide which seats a new channel message wakes.

    ``message`` must carry ``fetched_at`` (epoch seconds, when the host
    read the message from the store), like every other snapshot here:
    a missing or older-than-``max_state_age`` ``fetched_at`` is never
    judged and returns ``wait``/``stale_state`` waking nobody. The host
    sets it at read time; it is not the message's own send time.

    The sender id is read from ``sender`` or, for raw channel/store
    records, ``agent_id``. An explicit ``mentions`` field -- present
    even when empty (``[]`` means wake nobody) -- is the sole wake
    authority and never falls through to model triage, even when
    filtering (unknown seat, the sender themself) empties it. Only a
    missing ``mentions`` field lets the body speak. A ``@V5 Platform``
    dispatch, whether structured or written in the body text, is
    Gemini-only: platform-only (or platform plus non-Gemini seats)
    wakes nobody and never reaches the model; with no ``mentions``
    field it wakes Gemini only on an explicit body ``@gemini``.
    Explicit body ``@seat`` mentions wake exactly those seats. With
    no mention signal at all, only a dispatching sender plus a
    high-confidence model pick of a known seat wakes anyone;
    otherwise nobody (无@不乱唤醒).
    """
    now = time.time() if now is None else now
    known = set(SEAT_PROMPTS if known_seats is None else known_seats)
    sender = message.get("sender") or message.get("agent_id")
    key = f"triage:{message.get('id') or ''}"
    if not _fresh(message.get("fetched_at"), now, max_state_age):
        return Decision("wait", "stale_state", "fallback",
                        idempotency_key=key)
    text = message.get("text") or ""
    if not isinstance(text, str):
        text = str(text)
    mentions_present = "mentions" in message
    raw_mentions = message.get("mentions")
    if not isinstance(raw_mentions, (list, tuple, set)):
        raw_mentions = []
    mentions = []
    for m in raw_mentions:
        if m in known and m != sender and m not in mentions:
            mentions.append(m)
    body_tokens = [name.lower()
                   for name in BODY_MENTION_RE.findall(text)]
    body_mentions = []
    for seat in body_tokens:
        if seat in known and seat != sender and seat not in body_mentions:
            body_mentions.append(seat)
    if PLATFORM_MENTION in raw_mentions or PLATFORM_TEXT_RE.search(text):
        # @V5 Platform may only dispatch Gemini, in structured mentions
        # or in the body text where real channel messages carry it.
        # This guard runs before any known-seat filtering can empty a
        # list, so a platform dispatch waits here instead of falling
        # through to model triage and waking some other seat. With an
        # explicit mentions field only it may name Gemini; without
        # one, only an explicit body @gemini may.
        candidates = mentions if mentions_present else body_mentions
        mentions = [m for m in candidates
                    if validate_dispatch(PLATFORM_MENTION, m)]
        if not mentions:
            return Decision("wait", "platform_gemini_only", "rule",
                            idempotency_key=key)
        return Decision("wake", "explicit_mention", "rule",
                        mentions=mentions, idempotency_key=key)
    if mentions_present:
        # Explicit mentions (including []) are the sole authority:
        # filtered to empty means wake nobody, never ask the model.
        if not mentions:
            return Decision("wait", "explicit_mentions_no_wake", "rule",
                            idempotency_key=key)
        return Decision("wake", "explicit_mention", "rule",
                        mentions=mentions, idempotency_key=key)
    if body_mentions:
        return Decision("wake", "explicit_mention", "rule",
                        mentions=body_mentions, idempotency_key=key)
    if body_tokens:
        # An explicit body @signal naming no known seat (e.g. a sealed
        # or unknown seat) is still explicit: wait, never let the
        # model substitute an unrelated seat.
        return Decision("wait", "explicit_mentions_no_wake", "rule",
                        idempotency_key=key)
    if sender not in DISPATCH_SENDERS:
        return Decision("wait", "no_mention_no_wake", "rule",
                        idempotency_key=key)
    prompt = (
        "你是频道消息分拣器。只输出一个JSON对象:"
        '{"seat":"席位id或null","confidence":0到1}。'
        f"已知席位:{sorted(known)}。无明确指派时seat必须为null,不要乱唤醒。"
        f"消息:{json.dumps(message, ensure_ascii=False)}"
    )
    verdict = _ask(judge, prompt)
    if verdict is None:
        return Decision("wait", "model_unavailable", "fallback",
                        idempotency_key=key)
    seat = verdict.get("seat")
    try:
        confidence = float(verdict.get("confidence") or 0)
    except (TypeError, ValueError):
        confidence = 0.0
    if seat not in known or seat == sender or confidence < HIGH_CONFIDENCE:
        return Decision("wait", "low_confidence_or_unknown", "model",
                        idempotency_key=key)
    return Decision("wake", "model_dispatch", "model", seat=seat,
                    mentions=[seat], idempotency_key=key)


# ----------------------------------------------------------------- patrol

def patrol_tasks(tasks: Iterable[dict], *, now: Optional[float] = None,
                 max_state_age: float = MAX_STATE_AGE,
                 stuck_after: float = CLAIMED_ESCALATE_AFTER) -> list:
    """Scan fresh snapshots for stuck / duplicate / expired-prerequisite.

    Report-only: every finding is a ``report`` decision for the chair;
    this function never cancels, reassigns or nudges on its own. Stale
    snapshots are skipped and counted in a single stale finding.
    """
    now = time.time() if now is None else now
    findings: list = []
    fresh: list = []
    stale = 0
    for task in tasks:
        if _fresh(task.get("fetched_at"), now, max_state_age):
            fresh.append(task)
        else:
            stale += 1
    if stale:
        findings.append(Decision(
            "report", f"stale_snapshots_skipped:{stale}", "rule",
            seat=CHAIR_SEAT, mentions=[CHAIR_SEAT],
            text=seat_message(
                CHAIR_SEAT,
                f"巡检:{stale} 个任务快照过期(>{int(max_state_age)}秒)"
                "已跳过未判断,请宿主实时重读后再巡检。") or "",
            idempotency_key=f"patrol:stale:{int(now // 3600)}"))

    seen: dict = {}
    for task in fresh:
        task_id = str(task.get("task_id") or "")
        state = task.get("state")
        if state == "claimed":
            last = task.get("last_progress_at")
            if last is not None and now - last >= stuck_after:
                findings.append(Decision(
                    "report", "stuck_claimed", "rule", seat=CHAIR_SEAT,
                    mentions=[CHAIR_SEAT],
                    text=seat_message(
                        CHAIR_SEAT,
                        f"巡检:任务 {task_id[:8]}《{task.get('title') or ''}》"
                        f"claimed 无进度 {int((now - last) // 60)} 分钟,请裁定。") or "",
                    idempotency_key=f"patrol:stuck:{task_id}:v{task.get('version', 0)}"))
        if state == "queued":
            dup_key = (str(task.get("title") or "").strip(),
                       task.get("assignee"))
            if dup_key[0] and dup_key in seen:
                findings.append(Decision(
                    "report", "duplicate_queued", "rule", seat=CHAIR_SEAT,
                    mentions=[CHAIR_SEAT],
                    text=seat_message(
                        CHAIR_SEAT,
                        f"巡检:疑似重复单 {seen[dup_key][:8]} 与 {task_id[:8]}"
                        f"《{dup_key[0]}》同题同席位 queued,请裁定(不擅自取消)。") or "",
                    idempotency_key=f"patrol:dup:{task_id}"))
            elif dup_key[0]:
                seen[dup_key] = task_id
            reserved_until = task.get("reserved_until")
            if reserved_until is not None and reserved_until < now:
                findings.append(Decision(
                    "report", "expired_reservation", "rule",
                    seat=CHAIR_SEAT, mentions=[CHAIR_SEAT],
                    text=seat_message(
                        CHAIR_SEAT,
                        f"巡检:任务 {task_id[:8]}《{task.get('title') or ''}》"
                        "返修预留已过期仍 queued,请裁定。") or "",
                    idempotency_key=f"patrol:expired:{task_id}:v{task.get('version', 0)}"))
        prereq = task.get("prerequisite_state")
        if state == "queued" and prereq in ("done", "approved", "cancelled"):
            findings.append(Decision(
                "report", f"prerequisite_{prereq}", "rule",
                seat=CHAIR_SEAT, mentions=[CHAIR_SEAT],
                text=seat_message(
                    CHAIR_SEAT,
                    f"巡检:任务 {task_id[:8]}《{task.get('title') or ''}》"
                    f"前置已 {prereq} 仍 queued,请裁定派单。") or "",
                idempotency_key=f"patrol:prereq:{task_id}:v{task.get('version', 0)}"))
    return findings
