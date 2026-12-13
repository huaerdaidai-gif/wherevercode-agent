"""Duty gate helper for Mac web-leg bridges.

The bridge code itself lives outside this repository on the owner's Mac.
Import this module from each bridge (or copy it beside the bridge) and call
``DutyGate.may_answer`` immediately before touching the provider composer.
It registers/heartbeats this Mac as one instance of the stable seat and
fails closed on any transport or protocol error.

No token is stored here.  The caller supplies its existing MCP ``call_tool``
function, which owns authentication in the bridge's existing config.
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Any, Callable


CallTool = Callable[[str, dict[str, Any]], dict[str, Any]]


@dataclass(frozen=True)
class DutyDecision:
    may_answer: bool
    state: str
    active_instance: str | None = None


class DutyGate:
    """One bridge process = one instance of one stable seat."""

    def __init__(
        self,
        call_tool: CallTool,
        *,
        instance_id: str,
        alias: str = "Mac 网页腿",
        platform: str = "mac",
    ) -> None:
        if not instance_id.strip():
            raise ValueError("instance_id must not be empty")
        self._call_tool = call_tool
        self.instance_id = instance_id.strip()
        self.alias = alias
        self.platform = platform

    def register(self, *, healthy: bool, accepting: bool = True) -> bool:
        try:
            self._call_tool(
                "agent_channel_seat_register",
                {
                    "instance": self.instance_id,
                    "alias": self.alias,
                    "platform": self.platform,
                    "state": "online",
                    "healthy": bool(healthy),
                    "accepting": bool(accepting),
                },
            )
            return True
        except Exception:
            return False

    def heartbeat(self, *, healthy: bool, accepting: bool = True) -> bool:
        try:
            self._call_tool(
                "agent_channel_seat_heartbeat",
                {
                    "instance": self.instance_id,
                    "state": "online",
                    "healthy": bool(healthy),
                    "accepting": bool(accepting),
                },
            )
            return True
        except Exception:
            return False

    def decision(self) -> DutyDecision:
        """Return whether this instance is the selected duty instance.

        Unset duty means all instances stand by.  Query failure also means
        stand by: a bridge must never guess that it is on duty.
        """
        try:
            result = self._call_tool("seat_get_active_instance", {})
        except Exception:
            return DutyDecision(False, "duty_query_failed")
        if not isinstance(result, dict):
            return DutyDecision(False, "duty_query_failed")
        active = result.get("instance_id")
        if not isinstance(active, str) or not active:
            return DutyDecision(False, "all_instances_standby")
        if active != self.instance_id:
            return DutyDecision(False, "standby", active)
        return DutyDecision(True, "duty", active)

    def may_answer(self) -> bool:
        return self.decision().may_answer

    def claim(self, channel_id: str, message_id: str) -> dict[str, Any]:
        """Atomically claim after the duty check.

        Only ``state == "claimed"`` authorizes touching the composer.
        ``standby``/``duty_offline``/claim errors all fail closed.
        """
        if not self.may_answer():
            return {"state": "standby"}
        try:
            result = self._call_tool(
                "agent_channel_claim",
                {
                    "channel_id": channel_id,
                    "message_id": message_id,
                    "instance": self.instance_id,
                },
            )
        except Exception:
            return {"state": "claim_failed"}
        return result if isinstance(result, dict) else {"state": "claim_failed"}
