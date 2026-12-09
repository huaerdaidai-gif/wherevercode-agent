"""
WhereverCode Seat Status Governance & State Machine Engine
Task ID: f7a2ea113b394f129b7f1d4ee939ef5e

Governs real seat status across WhereverCode agents, bridges, and channel instances.
Resolves:
1. Muse fresh presence activity yet erroneously reported as 'offline' due to stale instance.
2. Differentiation between 'online', 'working', 'unknown', and 'offline'.
3. Bridge fresh/age consistency and transient disconnect resilience.
4. Old instance purging on restart and no-instance fallback.
"""
from dataclasses import dataclass, field
import time
from typing import Dict, List, Optional, Tuple


# Thresholds (seconds)
HEARTBEAT_INTERVAL = 15.0
HEARTBEAT_TIMEOUT_FRESH = 45.0      # <= 45s considered fresh
HEARTBEAT_TIMEOUT_UNKNOWN = 180.0   # 45s < age <= 180s considered unknown/reconnecting
STALE_INSTANCE_PURGE = 86400.0      # > 24h considered dead old instance
PRESENCE_ACTIVITY_TIMEOUT = 120.0   # <= 120s channel presence considered active


@dataclass
class SeatInstance:
    instance_id: str
    alias: str
    platform: str
    last_seen: float
    state: str = "offline"  # raw reported state
    healthy: bool = True
    accepting: bool = True
    answering: bool = False

    def age(self, now: Optional[float] = None) -> float:
        now = now or time.time()
        return max(0.0, now - self.last_seen)

    def is_fresh(self, now: Optional[float] = None) -> bool:
        return self.age(now) <= HEARTBEAT_TIMEOUT_FRESH

    def is_stale_purgeable(self, now: Optional[float] = None) -> bool:
        return self.age(now) > STALE_INSTANCE_PURGE


@dataclass
class SeatPresence:
    agent_id: str
    last_seen: float
    state: str = "offline"
    instance_count: int = 0

    def age(self, now: Optional[float] = None) -> float:
        now = now or time.time()
        return max(0.0, now - self.last_seen)

    def is_recently_active(self, now: Optional[float] = None) -> bool:
        return self.age(now) <= PRESENCE_ACTIVITY_TIMEOUT


class SeatStatusGovernor:
    """Evaluates unified agent status combining seat instances and channel presence."""

    def __init__(self, now_fn=None):
        self._now_fn = now_fn or time.time

    def now(self) -> float:
        return self._now_fn()

    def filter_active_instances(self, instances: List[SeatInstance]) -> List[SeatInstance]:
        """Filters out dead/abandoned instances while retaining fresh and reconnecting ones."""
        curr = self.now()
        return [inst for inst in instances if not inst.is_stale_purgeable(curr)]

    def evaluate_status(
        self,
        agent_id: str,
        instances: List[SeatInstance],
        presence: Optional[SeatPresence] = None,
        is_task_claimed: bool = False
    ) -> Dict:
        """
        Determines the true state of an agent seat.
        Possible states:
        - 'working': Online and currently processing a task or answering in channel.
        - 'online': Fresh heartbeats or fresh channel activity, ready to accept tasks.
        - 'unknown': Disconnected / network jitter (45s < age <= 180s) or unmonitored.
        - 'offline': No active instances and no recent presence activity.
        """
        curr = self.now()
        active_instances = self.filter_active_instances(instances)
        
        fresh_instances = [i for i in active_instances if i.is_fresh(curr)]
        reconnecting_instances = [
            i for i in active_instances 
            if HEARTBEAT_TIMEOUT_FRESH < i.age(curr) <= HEARTBEAT_TIMEOUT_UNKNOWN
        ]

        has_fresh_instance = len(fresh_instances) > 0
        has_reconnecting = len(reconnecting_instances) > 0
        presence_active = presence.is_recently_active(curr) if presence else False

        # Check if any fresh instance is currently answering or task claimed
        is_answering = any(i.answering for i in fresh_instances) or is_task_claimed

        # State determination
        if has_fresh_instance:
            if is_answering:
                final_state = "working"
            else:
                final_state = "online"
            reason = f"Fresh instance heartbeat ({len(fresh_instances)} active)"
        elif presence_active:
            # The Muse Root-Cause Case:
            # Active in channel / sending messages / event updates, even if instance is missing or stale.
            if is_answering:
                final_state = "working"
            else:
                final_state = "online"
            reason = "Channel presence active (activity age <= 120s, unmanaged/daemonless)"
        elif has_reconnecting:
            # Transient disconnect case:
            final_state = "unknown"
            reason = "Instance heartbeat jitter (45s < age <= 180s)"
        else:
            final_state = "offline"
            reason = "No fresh instances and no recent presence activity"

        return {
            "agent_id": agent_id,
            "status": final_state,
            "reason": reason,
            "is_working": final_state == "working",
            "is_available": final_state == "online",
            "fresh_instance_count": len(fresh_instances),
            "reconnecting_instance_count": len(reconnecting_instances),
            "presence_last_seen_age": presence.age(curr) if presence else None,
            "retained_instance_count": len(active_instances)
        }
