"""Mock HTTP API adapter. In-process only. No socket.

Registering it calls ``register_transport`` and does not edit the engine's
lease, dedup, budget, unknown, or receipt path. Live arming stays off
unless the caller passes ``trigger_authorized=True`` itself.
"""

from __future__ import annotations

TRANSPORT_NAME = "http_api"
DEFAULT_TARGET = "http://mock-http.test/wake"


class MockHttpAdapter:
    """Records an HTTP-shaped attempt and returns transport acceptance."""

    def __init__(self):
        self.attempts = []

    def sender(self, event, target):
        self.attempts.append({
            "shape": "http",
            "event_id": event["event_id"],
            "target": target,
            "kind": event.get("kind"),
        })
        return {"http_status": 204, "error": None}

    def attach(self, engine) -> None:
        engine.register_transport(TRANSPORT_NAME, self.sender)

    def register_target(self, engine, agent_id, secret, *,
                        target=DEFAULT_TARGET, trigger_authorized=False,
                        now=None, **kwargs) -> dict:
        """Bind one seat. Default leaves the real trigger disabled."""
        self.attach(engine)
        return engine.register_agent(
            agent_id,
            webhook_url=target,
            secret=secret,
            transport=TRANSPORT_NAME,
            trigger_authorized=trigger_authorized,
            now=now,
            **kwargs,
        )
