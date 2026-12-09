"""First vendor sample. Not part of the wake core.

The engine and the call contract never import this module. Names, the
self-reported receiver shape, and the header scheme stay here. Nothing
in this file opens a socket or authorizes a live trigger.
"""

from __future__ import annotations

from agent_wake import WakeError
from wake_adapters.outbound_auth import apply_auth_mode, set_delivery_caps
from wake_call_contract import ContractError, _engine_view, _ingest, _is_app, _skip

TARGET_ID = "manus"
RATE_LIMIT = 5
WINDOW_SECONDS = 60
_EXECUTION = {
    "mode": "new_execution",
    "read": "official_mcp",
    "then": "claim_and_reply",
    "mcp_called": False,
    "body_is_authorization": False,
    "credentials_in_channel": False,
}

# Self-report only. The engine does not read this, does not batch to
# merge_limit_claimed, and does not treat any figure as a balance.
RECEIVER_REPORT = {
    "verified": False,
    "source": "self_report",
    "transport": "post_json",
    "preferred_auth": "authorization_bearer",
    "event_filter": "unverified",
    "merge_limit_claimed": 20,
    "create_immediately_enabled": True,
    "draft": False,
    "free_quota": "unknown",
    "cost_per_delivery": "unknown",
    "relied_on": False,
}


def configure_manus_target(engine, *, rate_limit=RATE_LIMIT,
                           window_seconds=WINDOW_SECONDS,
                           daily_budget=0, budget_window_seconds=86400,
                           now=None) -> dict:
    """Mark the sample seat. Does not authorize and does not POST.

    The default window is this adapter's own gate. It is not a figure
    published by the receiver. daily_budget 0 leaves the daily counter
    off; the outside quota stays unknown until an owner sets a cap.
    """
    if isinstance(rate_limit, bool) or not isinstance(rate_limit, int) or not 0 <= rate_limit <= 1000:
        raise ContractError("rate_limit invalid")
    if isinstance(window_seconds, bool) or not isinstance(window_seconds, int) or not 1 <= window_seconds <= 86400:
        raise ContractError("window_seconds invalid")
    if isinstance(daily_budget, bool) or not isinstance(daily_budget, int) or not 0 <= daily_budget <= 100000:
        raise ContractError("daily_budget invalid")
    if (isinstance(budget_window_seconds, bool) or not isinstance(budget_window_seconds, int)
            or not 1 <= budget_window_seconds <= 604800):
        raise ContractError("budget_window_seconds invalid")
    engine.set_outbound_profile(TARGET_ID, {
        "payload_mode": "minimal",
        "auth_mode": "opaque_header",
        "structured_mentions": True,
        "allowlist": [TARGET_ID],
    }, now=now)
    status = set_delivery_caps(
        engine, TARGET_ID,
        rate_limit=rate_limit,
        window_seconds=window_seconds,
        daily_budget=daily_budget,
        budget_window_seconds=budget_window_seconds,
        now=now,
    )
    status["auth_mode"] = "bearer"
    status["hmac_on_same_request"] = False
    status["posted"] = False
    status["execution"] = dict(_EXECUTION)
    return status


def set_manus_authorization_bearer(engine, token, *, now=None) -> dict:
    """Preferred header for the self-reported receiver. Does not POST.

    Support for this header is unverified. The token is not returned and
    is not written to the audit line. Passing the scheme inside the token
    is rejected so the value cannot be doubled.
    """
    if not isinstance(token, str) or token != token.strip() or not token:
        raise ContractError("token invalid")
    if len(token) > 400 or any(ch in token for ch in "\r\n "):
        raise ContractError("token invalid")
    if token.lower().startswith("bearer"):
        raise ContractError("token must not include the scheme")
    status = apply_auth_mode(engine, TARGET_ID, "bearer", token=token, now=now)
    status["posted"] = False
    status["execution"] = dict(_EXECUTION)
    return status


def manus_live_arm_blockers(engine) -> list:
    """Why this seat must not be armed. Does not authorize and does not POST."""
    status = engine.outbound_status(TARGET_ID)
    blockers = []
    if not status.get("auth_header_set"):
        blockers.append("auth_header_unset")
    if int(status.get("daily_budget") or 0) < 1:
        blockers.append("daily_budget_unset")
    if not engine.quota(TARGET_ID).get("trigger_authorized"):
        blockers.append("trigger_not_authorized")
    blockers.append("receiver_report_unverified")
    blockers.append("vendor_quota_unknown")
    return blockers


def set_manus_trigger_header(engine, header_name, header_value, *, now=None) -> dict:
    """Store an opaque Settings header. Does not authorize and does not POST.

    The value is not returned. This does not read the environment and does
    not open a socket. A real header still waits for the owner's secure path.
    """
    status = engine.set_outbound_profile(TARGET_ID, {
        "payload_mode": "minimal",
        "auth_mode": "opaque_header",
        "header_name": header_name,
        "header_value": header_value,
    }, now=now)
    if _contains(status, header_value):
        raise ContractError("trigger header leaked into the status view")
    status["posted"] = False
    status["execution"] = dict(_EXECUTION)
    return status


def _contains(value, needle: str) -> bool:
    if isinstance(value, str):
        return needle in value
    if isinstance(value, dict):
        return any(_contains(key, needle) or _contains(item, needle) for key, item in value.items())
    if isinstance(value, (list, tuple)):
        return any(_contains(item, needle) for item in value)
    return False


def on_manus_structured_mention(engine, message, *, now=None) -> dict:
    """Structured mention of this sample only. The body cannot authorize a wake."""
    if not isinstance(message, dict):
        return _with_execution(_skip("bad_message"))
    mentions = message.get("mentions")
    text = message.get("text") if isinstance(message.get("text"), str) else ""
    if not isinstance(mentions, list) or TARGET_ID not in mentions:
        reason = "body_not_authorization" if "@" + TARGET_ID in text else "whitelist"
        return _with_execution(_skip(reason, target_agent_id=TARGET_ID))
    if message.get("forward_of"):
        return _with_execution(_skip("suppressed_forward", target_agent_id=TARGET_ID))
    source = message.get("source")
    if isinstance(source, str) and source.startswith(("webhook:", "wake:", "mcp:")):
        return _with_execution(_skip("suppressed_source", target_agent_id=TARGET_ID))
    sender = message.get("sender_id")
    if sender == TARGET_ID:
        return _with_execution(_skip("suppressed_self", target_agent_id=TARGET_ID))
    try:
        result = engine.ingest_structured_mention(
            message_id=message.get("message_id"),
            channel_id=message.get("channel_id"),
            sender_id=sender,
            target_agent_id=TARGET_ID,
            mentions=[TARGET_ID],
            now=now,
        )
    except WakeError as exc:
        return _with_execution(_skip(
            "wake_error", error=type(exc).__name__, target_agent_id=TARGET_ID))
    except Exception as exc:
        return _with_execution(_skip(
            "wake_error", error=type(exc).__name__, target_agent_id=TARGET_ID))
    return _with_execution(_engine_view(result))


def on_manus_task_assigned(engine, task, *, inserted, now=None) -> dict:
    """``task.assigned`` for this sample's allowlist. Other kinds stay out."""
    if not isinstance(task, dict):
        return _with_execution(_skip("bad_task"))
    target = task.get("assignee_id")
    if target != TARGET_ID:
        return _with_execution(_skip("whitelist", target_agent_id=target))
    if not inserted:
        return _with_execution(_skip("not_inserted", target_agent_id=TARGET_ID))
    if _is_app(task):
        return _with_execution(_skip("seat_outbox", target_agent_id=TARGET_ID))
    if (task.get("kind") or "work") != "work":
        return _with_execution(_skip("kind", target_agent_id=TARGET_ID))
    payload = {}
    task_id = task.get("task_id")
    if isinstance(task_id, str):
        payload["task_id"] = task_id
    channel_id = task.get("channel_id")
    if isinstance(channel_id, str) and channel_id:
        payload["channel_id"] = channel_id
    view = _ingest(
        engine,
        task_id=task_id,
        target_agent_id=TARGET_ID,
        kind="dispatch",
        source_agent_id="system",
        payload=payload,
        now=now,
    )
    return _with_execution(view)


def _with_execution(view: dict) -> dict:
    view["execution"] = dict(_EXECUTION)
    return view
