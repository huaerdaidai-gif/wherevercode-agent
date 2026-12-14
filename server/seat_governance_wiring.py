"""
WhereverCode Seat Governance Platform Wiring & Dual-End Projection Adapter
Task ID: b2ac19acc11d455d87b1ebf9639bbc34 (Round 2 Rework)

Inherits the local governance engine from commit ec85a40f without modifying or
reimplementing its core state-machine module. Adds:
1. Live MCP `agent_channel_seat_instances` payload adapter.
2. Deterministic reproduction of the legacy platform bug where a stale (>24h)
   instance row (e.g. Muse's `muse-vm-selftest`) forces `presence.state='offline'`
   despite fresh channel signaling, whereas `instances=[]` (e.g. `gpt-chat`)
   remains `online`.
3. Strict state orthogonality: separates `presence_state`, `activity_state`,
   `accepting`, and `dispatchable` so recent channel activity NEVER implies
   accepting/dispatchable capacity.
4. Dual-end (Server API + Android/iOS client) canonical projection with parity
   guarantees.
"""
from __future__ import annotations

import os
import sys
import time
from typing import Any, Dict, List, Optional

_UPSTREAM_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "ec85a40f_upstream")
if os.path.isdir(_UPSTREAM_DIR) and _UPSTREAM_DIR not in sys.path:
    sys.path.insert(0, _UPSTREAM_DIR)

from seat_state_governance import (  # noqa: E402
    HEARTBEAT_TIMEOUT_FRESH,
    HEARTBEAT_TIMEOUT_UNKNOWN,
    PRESENCE_ACTIVITY_TIMEOUT,
    STALE_INSTANCE_PURGE,
    SeatInstance,
    SeatPresence,
    SeatStatusGovernor,
)

GOVERNANCE_WIRING_VERSION = "b2ac19ac-r2-orthogonal-v1"

# Canonical dual-end (Android Kotlin/Compose & iOS SwiftUI) visual/semantic spec
CLIENT_PROJECTION_SPEC: Dict[str, Dict[str, Any]] = {
    "working": {
        "badge_key": "seat_working",
        "color_token": "status.working.blue",
        "label_zh": "执行中",
        "label_en": "Working",
        "is_working": True,
    },
    "online": {
        "badge_key": "seat_online",
        "color_token": "status.online.green",
        "label_zh": "在线可接单",
        "label_en": "Online",
        "is_working": False,
    },
    "recently_active": {
        "badge_key": "seat_recently_active",
        "color_token": "status.active.amber",
        "label_zh": "近期活跃（未挂接单实例）",
        "label_en": "Recently Active (No Accepting Instance)",
        "is_working": False,
    },
    "unknown": {
        "badge_key": "seat_unknown",
        "color_token": "status.unknown.gray",
        "label_zh": "重连/状态未知",
        "label_en": "Reconnecting / Unknown",
        "is_working": False,
    },
    "offline": {
        "badge_key": "seat_offline",
        "color_token": "status.offline.muted",
        "label_zh": "离线",
        "label_en": "Offline",
        "is_working": False,
    },
}


def legacy_platform_presence_bug(
    payload: Dict[str, Any],
    now: Optional[float] = None,
) -> Dict[str, Any]:
    """
    Reproduces the observed WhereverCode platform bug on `agent_channel_seat_instances`:
    - When `instances` is non-empty, the legacy projection computes
      `fresh_count = count(age <= 45s)` and overwrites `presence.state='offline'`
      whenever `fresh_count == 0` — even if `presence.last_seen` is < 5s old
      and the only row in `instances` is a >24h zombie (`muse-vm-selftest`).
    - When `instances` is empty (`[]`, e.g. `gpt-chat`), it falls back to
      `presence.last_seen <= 120s -> 'online'`.
    """
    curr = now if now is not None else time.time()
    raw_instances = payload.get("instances") or []
    raw_presence = payload.get("presence") or {}
    if raw_instances:
        fresh = [
            i for i in raw_instances
            if max(0.0, curr - float(i.get("last_seen", 0.0))) <= HEARTBEAT_TIMEOUT_FRESH
        ]
        state = "online" if fresh else "offline"
        return {
            "state": state,
            "instance_count": len(fresh),
            "bug_branch": "non_empty_instances_overrides_fresh_presence",
        }
    p_last = float(raw_presence.get("last_seen", 0.0))
    p_age = max(0.0, curr - p_last)
    return {
        "state": "online" if p_age <= PRESENCE_ACTIVITY_TIMEOUT else "offline",
        "instance_count": 0,
        "bug_branch": "empty_instances_uses_presence_fallback",
    }


def parse_mcp_seat_payload(
    agent_id: str,
    payload: Dict[str, Any],
) -> tuple[List[SeatInstance], Optional[SeatPresence]]:
    """Convert raw `agent_channel_seat_instances` JSON into ec85a40f dataclasses."""
    instances: List[SeatInstance] = []
    for raw in payload.get("instances") or []:
        instances.append(
            SeatInstance(
                instance_id=str(raw.get("instance_id", "")),
                alias=str(raw.get("alias", "")),
                platform=str(raw.get("platform", "")),
                last_seen=float(raw.get("last_seen", 0.0)),
                state=str(raw.get("state", "offline")),
                healthy=bool(raw.get("healthy", True)),
                accepting=bool(raw.get("accepting", True)),
                answering=bool(raw.get("answering", False)),
            )
        )
    raw_p = payload.get("presence")
    presence: Optional[SeatPresence] = None
    if isinstance(raw_p, dict) and raw_p.get("last_seen") is not None:
        presence = SeatPresence(
            agent_id=agent_id,
            last_seen=float(raw_p.get("last_seen", 0.0)),
            state=str(raw_p.get("state", "offline")),
            instance_count=int(raw_p.get("instance_count", 0)),
        )
    return instances, presence


def evaluate_orthogonal_seat_state(
    agent_id: str,
    payload: Dict[str, Any],
    is_task_claimed: bool = False,
    now: Optional[float] = None,
) -> Dict[str, Any]:
    """
    Wraps ec85a40f's SeatStatusGovernor with strict state orthogonality:
    - Reuses `SeatStatusGovernor.evaluate_status` and `filter_active_instances`.
    - Separates `presence_state`, `activity_state`, `accepting`, `dispatchable`.
    - Enforces `recent activity != accepting`: channel presence alone can yield
      `recently_active` (or `working` if `is_task_claimed=True`), NEVER
      `accepting=True` or `dispatchable=True`.
    """
    curr = now if now is not None else time.time()
    instances, presence = parse_mcp_seat_payload(agent_id, payload)
    governor = SeatStatusGovernor(now_fn=lambda: curr)

    base = governor.evaluate_status(
        agent_id=agent_id,
        instances=instances,
        presence=presence,
        is_task_claimed=is_task_claimed,
    )
    retained = governor.filter_active_instances(instances)
    stale_purged_count = len(instances) - len(retained)
    fresh_instances = [i for i in retained if i.is_fresh(curr)]
    fresh_accepting = [i for i in fresh_instances if i.healthy and i.accepting]

    has_fresh = len(fresh_instances) > 0
    presence_active = presence.is_recently_active(curr) if presence else False
    is_answering = any(i.answering for i in fresh_instances)
    is_working = is_answering or is_task_claimed

    # Orthogonal state determination
    if has_fresh:
        presence_state = "working" if is_working else "online"
        activity_state = "active"
        accepting = len(fresh_accepting) > 0
        dispatchable = accepting and not is_working
        reason = base["reason"]
    elif presence_active:
        presence_state = "working" if is_task_claimed else "recently_active"
        activity_state = "active"
        accepting = False
        dispatchable = False
        reason = (
            "Recent channel presence active (<=120s) with no fresh accepting "
            "instance; stale instances purged=%d (recent activity != accepting)"
            % stale_purged_count
        )
    elif base["reconnecting_instance_count"] > 0:
        presence_state = "unknown"
        activity_state = "reconnecting"
        accepting = False
        dispatchable = False
        reason = base["reason"]
    else:
        presence_state = "offline"
        activity_state = "inactive"
        accepting = False
        dispatchable = False
        reason = base["reason"]

    return {
        "agent_id": agent_id,
        "presence_state": presence_state,
        "activity_state": activity_state,
        "is_working": presence_state == "working",
        "accepting": accepting,
        "dispatchable": dispatchable,
        "fresh_instance_count": len(fresh_instances),
        "fresh_accepting_instance_count": len(fresh_accepting),
        "reconnecting_instance_count": base["reconnecting_instance_count"],
        "retained_instance_count": len(retained),
        "stale_purged_count": stale_purged_count,
        "presence_last_seen_age": base["presence_last_seen_age"],
        "reason": reason,
        "upstream_ec85a40f_status": base["status"],
        "governance_version": GOVERNANCE_WIRING_VERSION,
    }


def project_platform_api_response(
    agent_id: str,
    payload: Dict[str, Any],
    is_task_claimed: bool = False,
    now: Optional[float] = None,
) -> Dict[str, Any]:
    """
    Platform-side projection for `agent_channel_seat_instances` and channel
    seat presence endpoints. Filters >24h stale zombie instances out of active
    view while preserving backward-compatible keys and adding orthogonal fields.
    """
    curr = now if now is not None else time.time()
    governed = evaluate_orthogonal_seat_state(
        agent_id=agent_id,
        payload=payload,
        is_task_claimed=is_task_claimed,
        now=curr,
    )
    active_raw_instances = []
    purged_instance_ids = []
    for raw in payload.get("instances") or []:
        age = max(0.0, curr - float(raw.get("last_seen", 0.0)))
        if age > STALE_INSTANCE_PURGE:
            purged_instance_ids.append(str(raw.get("instance_id", "")))
            continue
        item = dict(raw)
        item["age_seconds"] = int(round(age))
        item["fresh"] = age <= HEARTBEAT_TIMEOUT_FRESH
        active_raw_instances.append(item)

    raw_presence = dict(payload.get("presence") or {})
    projected_presence = {
        "state": governed["presence_state"],
        "activity_state": governed["activity_state"],
        "accepting": governed["accepting"],
        "dispatchable": governed["dispatchable"],
        "is_working": governed["is_working"],
        "last_seen": raw_presence.get("last_seen"),
        "last_seen_age_seconds": (
            int(round(governed["presence_last_seen_age"]))
            if governed["presence_last_seen_age"] is not None
            else None
        ),
        "instance_count": governed["fresh_instance_count"],
        "fresh_accepting_instance_count": governed["fresh_accepting_instance_count"],
        "stale_purged_count": governed["stale_purged_count"],
        "purged_instance_ids": purged_instance_ids,
        "reason": governed["reason"],
        "governance_version": GOVERNANCE_WIRING_VERSION,
    }
    return {
        "agent_id": agent_id,
        "instances": active_raw_instances,
        "presence": projected_presence,
    }


def project_dual_client_view(platform_projection: Dict[str, Any]) -> Dict[str, Dict[str, Any]]:
    """
    Projects the canonical platform seat response into both Android
    (Kotlin/Compose) and iOS (SwiftUI) view-model payloads with guaranteed
    semantic parity.
    """
    p = platform_projection["presence"]
    state = p["state"]
    if state not in CLIENT_PROJECTION_SPEC:
        raise ValueError(f"Unsupported canonical seat state: {state!r}")
    spec = CLIENT_PROJECTION_SPEC[state]

    # Android view model (camelCase Kotlin data class fields)
    android_vm = {
        "agentId": platform_projection["agent_id"],
        "canonicalState": state,
        "badgeKey": spec["badge_key"],
        "colorToken": spec["color_token"],
        "labelZh": spec["label_zh"],
        "labelEn": spec["label_en"],
        "isWorking": bool(p["is_working"]),
        "isAccepting": bool(p["accepting"]),
        "canDispatch": bool(p["dispatchable"]),
        "freshInstanceCount": int(p["instance_count"]),
        "stalePurgedCount": int(p["stale_purged_count"]),
        "governanceVersion": p["governance_version"],
    }

    # iOS view model (camelCase Swift struct fields, 1:1 semantic parity)
    ios_vm = {
        "agentId": platform_projection["agent_id"],
        "canonicalState": state,
        "badgeKey": spec["badge_key"],
        "colorToken": spec["color_token"],
        "labelZh": spec["label_zh"],
        "labelEn": spec["label_en"],
        "isWorking": bool(p["is_working"]),
        "isAccepting": bool(p["accepting"]),
        "canDispatch": bool(p["dispatchable"]),
        "freshInstanceCount": int(p["instance_count"]),
        "stalePurgedCount": int(p["stale_purged_count"]),
        "governanceVersion": p["governance_version"],
    }

    return {"android": android_vm, "ios": ios_vm}
