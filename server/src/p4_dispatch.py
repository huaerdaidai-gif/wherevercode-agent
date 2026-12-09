"""P4 wiring: persistent DispatchTicket map in front of platform_adapter.

The adapter keeps tickets in memory. This module reloads that map from
data/dispatch_tickets.json so a restart can still find the platform task
for an effect_key. It does not add MCP tools and does not change the
schemas of the existing ones.
"""

from __future__ import annotations

import json
import os
import re
import threading

from awm.evidence import EnvFingerprint
from awm.keys import EffectKey
from awm.platform_adapter import AdapterError, DispatchTicket, PlatformAdapter
from awm.store import UnknownEffect

COMMAND_RE = re.compile(r"p4-sim-[A-Za-z0-9._:-]{1,64}\Z")
EFFECT_KEY_RE = re.compile(r"ek_[0-9a-f]{40}\Z")

SIM_ASSIGNEE_ID = "p4-sim"
SIM_ASSIGNEE_NAME = "P4 Sim"
SIM_TARGET = "p4-sim-target"
SIM_PROJECT = "p4-sim"
SIM_BRANCH = "p4-sim"
SIM_ENV = EnvFingerprint("Apple", 13, SIM_ASSIGNEE_ID)
_TICKET_VERSION = 1


class TicketLookupError(Exception):
    """The effect_key is not a ticket this adapter can status."""


def simulated_round(adapter: PlatformAdapter, command_identity: str, log=None):
    """One full push dispatch through the platform Store, ending at E3.

    The payload is fixed. Callers only choose the command identity, so
    this entry cannot be used to dispatch an arbitrary goal.
    """
    if not isinstance(command_identity, str) or not COMMAND_RE.fullmatch(command_identity):
        raise ValueError("command_identity 格式无效")

    def _log(fmt, *args):
        if log is not None:
            log(fmt, *args)

    ticket = adapter.dispatch(
        command_identity=command_identity,
        target=SIM_TARGET,
        project_id=SIM_PROJECT,
        goal="P4 集成模拟派发。该任务只给 p4-sim，不进入生产 Agent 的队列。",
        assignee_id=SIM_ASSIGNEE_ID,
        assignee_name=SIM_ASSIGNEE_NAME,
        env=SIM_ENV,
        title="P4 simulated dispatch",
    )
    _log("awm dispatch effect=%s task=%s message=%s",
         ticket.effect_key, ticket.task_id, ticket.message_id)
    pushed = adapter.deliver_via_push()
    _log("awm push count=%s effect=%s", pushed, ticket.effect_key)
    adapter.on_transport_ack(ticket.message_id)
    _log("awm transported effect=%s state=%s",
         ticket.effect_key, adapter.status(ticket.effect_key)["state"])
    adapter.claim(ticket.effect_key, SIM_ASSIGNEE_ID, SIM_ASSIGNEE_NAME)
    _log("awm claimed effect=%s", ticket.effect_key)
    adapter.begin_action(ticket.effect_key, SIM_ASSIGNEE_ID)
    _log("awm action_attempted effect=%s", ticket.effect_key)
    result = adapter.submit_result(
        ticket.effect_key, SIM_ASSIGNEE_ID, SIM_ASSIGNEE_NAME,
        "P4 simulated dispatch submitted with branch p4-sim.",
        branch=SIM_BRANCH,
    )
    status = adapter.status(ticket.effect_key)
    _log("awm submitted effect=%s ok=%s state=%s grade=%s confirmed=%s platform_state=%s",
         ticket.effect_key, bool(isinstance(result, dict) and result.get("ok")),
         status.get("state"), status.get("evidence_grade"),
         status.get("effect_confirmed"), status.get("platform_state"))
    return {
        "effect_key": ticket.effect_key,
        "message_id": ticket.message_id,
        "task_id": ticket.task_id,
        "target": ticket.target,
        "assignee_id": ticket.assignee_id,
        "submit_ok": bool(isinstance(result, dict) and result.get("ok")),
        "status": status,
    }


def effect_status(adapter: PlatformAdapter, effect_key: str) -> dict:
    if not isinstance(effect_key, str) or not EFFECT_KEY_RE.fullmatch(effect_key):
        raise TicketLookupError("effect_key 格式无效")
    try:
        return adapter.status(effect_key)
    except (UnknownEffect, AdapterError) as exc:
        raise TicketLookupError(str(exc)) from exc


class PersistentPlatformAdapter(PlatformAdapter):
    """PlatformAdapter plus a durable DispatchTicket map."""

    def __init__(self, awm_dir: str, platform, ticket_path: str,
                 push_sender=None):
        super().__init__(awm_dir, platform, push_sender=push_sender)
        self._ticket_path = ticket_path
        self._lock = threading.RLock()
        try:
            self._load()
        except Exception:
            self.close()
            raise

    def dispatch(self, *args, **kwargs) -> DispatchTicket:
        with self._lock:
            ticket = super().dispatch(*args, **kwargs)
            self._save()
            return ticket

    def resend_after_human_denial(self, *args, **kwargs) -> DispatchTicket:
        with self._lock:
            ticket = super().resend_after_human_denial(*args, **kwargs)
            self._save()
            return ticket

    def status(self, effect_key: str) -> dict:
        with self._lock:
            return super().status(effect_key)

    def run_simulated_round(self, command_identity: str, log=None) -> dict:
        with self._lock:
            result = simulated_round(self, command_identity, log=log)
            self._save()
            return result

    def _snapshot(self) -> dict:
        return {
            "version": _TICKET_VERSION,
            "tickets": [
                {
                    "effect_key": ticket.effect_key,
                    "message_id": ticket.message_id,
                    "task_id": ticket.task_id,
                    "target": ticket.target,
                    "assignee_id": ticket.assignee_id,
                }
                for ticket in self._tickets.values()
            ],
            "envs": {
                key: {
                    "oem": env.oem,
                    "os_api_level": env.os_api_level,
                    "actor_id": env.actor_id,
                }
                for key, env in self._envs.items()
            },
            "mints": [
                {
                    "value": key.value,
                    "command_identity": key.command_identity,
                    "target_resource": key.target_resource,
                    "minted_via": key.minted_via,
                    "supersedes": key.supersedes,
                }
                for key in self._mint._by_value.values()
            ],
            "wake_modes": dict(self._wake_modes),
            "read_messages": sorted(self._read_messages),
        }

    def _save(self) -> None:
        payload = self._snapshot()
        parent = os.path.dirname(self._ticket_path)
        if parent:
            os.makedirs(parent, mode=0o700, exist_ok=True)
        tmp = self._ticket_path + ".tmp"
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w", encoding="utf-8") as handle:
            json.dump(payload, handle, ensure_ascii=False, indent=2)
            handle.write("\n")
        os.replace(tmp, self._ticket_path)
        os.chmod(self._ticket_path, 0o600)

    def _load(self) -> None:
        if not os.path.exists(self._ticket_path):
            return
        with open(self._ticket_path, encoding="utf-8") as handle:
            payload = json.load(handle)
        if not isinstance(payload, dict) or payload.get("version") != _TICKET_VERSION:
            raise ValueError(f"dispatch ticket file is unreadable: {self._ticket_path}")
        tickets = payload.get("tickets")
        if not isinstance(tickets, list):
            raise ValueError("dispatch ticket file has no tickets list")
        for item in tickets:
            ticket = DispatchTicket(
                effect_key=item["effect_key"],
                message_id=item["message_id"],
                task_id=item["task_id"],
                target=item["target"],
                assignee_id=item["assignee_id"],
            )
            self._tickets[ticket.effect_key] = ticket
            self._by_message[ticket.message_id] = ticket.effect_key
        envs = payload.get("envs") or {}
        for key, env in envs.items():
            self._envs[key] = EnvFingerprint(
                env["oem"], int(env["os_api_level"]), env["actor_id"])
        for item in payload.get("mints") or []:
            key = EffectKey(
                value=item["value"],
                command_identity=item["command_identity"],
                target_resource=item["target_resource"],
                minted_via=item["minted_via"],
                supersedes=item.get("supersedes"),
            )
            self._mint._by_value[key.value] = key
            self._mint._by_pair[(key.command_identity, key.target_resource)] = key
        wake_modes = payload.get("wake_modes") or {}
        if isinstance(wake_modes, dict):
            self._wake_modes.update(wake_modes)
        for message_id in payload.get("read_messages") or []:
            self._read_messages.add(message_id)
