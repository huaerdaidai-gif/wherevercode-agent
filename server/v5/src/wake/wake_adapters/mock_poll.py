"""Mock poll-and-claim adapter. Different shape from the HTTP mock.

The sender only parks a claim ticket. It does not build an HTTP body and
does not open a socket. The engine still applies the same dedup, slot,
unknown, and receipt rules. ``claim`` is local bookkeeping for the test;
it does not release a slot. A signed receipt still does that.
"""

from __future__ import annotations

TRANSPORT_NAME = "poll_claim"
DEFAULT_TARGET = "http://mock-poll.test/claim"


class MockPollAdapter:
    def __init__(self):
        self.claims = []

    def sender(self, event, target):
        self.claims.append({
            "shape": "poll_claim",
            "event_id": event["event_id"],
            "target": target,
            "claimed": False,
        })
        return {"http_status": 202, "error": None}

    def claim(self, event_id):
        for ticket in self.claims:
            if ticket["event_id"] == event_id and not ticket["claimed"]:
                ticket["claimed"] = True
                return dict(ticket)
        return None

    def attach(self, engine) -> None:
        engine.register_transport(TRANSPORT_NAME, self.sender)

    def register_target(self, engine, agent_id, secret, *,
                        target=DEFAULT_TARGET, trigger_authorized=False,
                        now=None, **kwargs) -> dict:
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
