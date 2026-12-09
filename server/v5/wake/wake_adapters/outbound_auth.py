"""Outbound auth and local delivery caps for one wake seat.

The named modes are ``hmac`` and ``bearer``. One request uses one of
them. The engine keeps a generic header profile and does not import
this module. Nothing here opens a socket or authorizes a live trigger.

``rate_limit`` / ``window_seconds`` and ``daily_budget`` /
``budget_window_seconds`` are this adapter's send caps. The wake
store counts leased deliveries, so the numbers survive a restart.
Past the cap, ``pump`` leaves the event queued and writes an audit
line. Completion-receipt credits are a separate gate.
"""

from __future__ import annotations

from wake_call_contract import ContractError

AUTH_MODES = ("hmac", "bearer")
BEARER_HEADER = "Authorization"
_SCHEME = "Bearer"


def classify_request(headers: dict) -> str:
    """Return ``hmac`` or ``bearer``. Mixed or missing auth is an error."""
    if not isinstance(headers, dict):
        raise ContractError("headers invalid")
    folded = {}
    for key, value in headers.items():
        if not isinstance(key, str):
            raise ContractError("headers invalid")
        folded[key.lower()] = value
    signed = "x-webhook-signature" in folded or "x-webhook-timestamp" in folded
    authorization = folded.get("authorization", "")
    is_bearer = (
        isinstance(authorization, str)
        and authorization.startswith(_SCHEME + " ")
        and authorization.strip() != _SCHEME
    )
    if signed and (is_bearer or "authorization" in folded):
        raise ContractError("hmac and bearer mixed")
    if signed:
        return "hmac"
    if is_bearer:
        return "bearer"
    raise ContractError("auth_mode unset")


def apply_auth_mode(engine, agent_id, mode, *, token=None, now=None) -> dict:
    """Store one auth mode. Does not POST and does not return the token."""
    if mode not in AUTH_MODES:
        raise ContractError("auth_mode invalid")
    if mode == "hmac":
        if token is not None:
            raise ContractError("hmac auth does not take a bearer token")
        status = engine.set_outbound_profile(agent_id, {
            "payload_mode": "signed",
            "auth_mode": "hmac",
            "header_name": None,
            "header_value": None,
        }, now=now)
        status["auth_mode"] = "hmac"
        status["bearer_set"] = False
        status["hmac_on_same_request"] = False
        return status
    _check_token(token)
    status = engine.set_outbound_profile(agent_id, {
        "payload_mode": "minimal",
        "auth_mode": "opaque_header",
        "header_name": BEARER_HEADER,
        "header_value": _SCHEME + " " + token,
    }, now=now)
    if _contains(status, token) or _contains(status, _SCHEME + " "):
        raise ContractError("token leaked into the status view")
    status["auth_mode"] = "bearer"
    status["bearer_set"] = True
    status["hmac_on_same_request"] = False
    return status


def set_delivery_caps(engine, agent_id, *, rate_limit, window_seconds=60,
                      daily_budget=0, budget_window_seconds=86400,
                      now=None) -> dict:
    """Per-seat send caps. Zero turns that one cap off. Does not POST.

    A positive cap is not an outside balance. Credits blocking still
    runs on its own.
    """
    _check_cap("rate_limit", rate_limit, 1000)
    _check_cap("window_seconds", window_seconds, 86400, low=1)
    _check_cap("daily_budget", daily_budget, 100000)
    _check_cap("budget_window_seconds", budget_window_seconds, 604800, low=1)
    status = engine.set_outbound_profile(agent_id, {
        "rate_limit": rate_limit,
        "window_seconds": window_seconds,
        "daily_budget": daily_budget,
        "budget_window_seconds": budget_window_seconds,
    }, now=now)
    status["caps_persistent"] = True
    status["caps_parallel_to_credits"] = True
    status["over_limit"] = "hold_and_audit"
    status["budget_is_verified_balance"] = False
    return status


def _check_token(token) -> None:
    if not isinstance(token, str) or token != token.strip() or not token:
        raise ContractError("token invalid")
    if len(token) > 400 or any(ch in token for ch in "\r\n "):
        raise ContractError("token invalid")
    if token.lower().startswith(_SCHEME.lower()):
        raise ContractError("token must not include the scheme")


def _check_cap(name: str, value, high: int, low: int = 0) -> None:
    if isinstance(value, bool) or not isinstance(value, int):
        raise ContractError(name + " invalid")
    if value < low or value > high:
        raise ContractError(name + " invalid")


def _contains(value, needle: str) -> bool:
    if isinstance(value, str):
        return needle in value
    if isinstance(value, dict):
        return any(_contains(key, needle) or _contains(item, needle) for key, item in value.items())
    if isinstance(value, (list, tuple)):
        return any(_contains(item, needle) for item in value)
    return False
