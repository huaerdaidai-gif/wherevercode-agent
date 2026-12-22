"""Small, dependency-free MCP governance primitives.

The platform keeps authorization in platform; this module only adds
stable metadata, search, and bounded telemetry so they can be tested without
starting HTTP or SQLite.
"""
from collections import defaultdict
from threading import Lock
from time import monotonic

_READ_PREFIXES = ("github_read", "github_get", "github_list", "github_search",
                  "github_compare", "github_branch", "github_check")
_WRITE_PREFIXES = ("commit", "create", "delete", "update", "open", "rerun",
                   "stage", "apply", "comment", "post", "claim", "submit",
                   "release", "cancel", "start_rework")


def annotate_tool_defs(defs):
    """Return copies with MCP tool annotations and a stable human title.

    Existing schemas and descriptions remain byte-for-byte compatible except
    for the additive ``annotations`` object and ``title`` field.
    """
    result = []
    for tool in defs:
        item = dict(tool)
        name = str(item.get("name") or "")
        title = item.get("title") or name.replace("_", " ").title()
        read_only = name.startswith(_READ_PREFIXES) or name in {
            "onboard", "inbox_poll", "list_my_tasks", "task_summary",
            "get_work_context", "memory_list", "memory_get", "project_status",
            "seat_get_active_instance", "agent_channel_list",
            "agent_channel_messages", "heartbeat",
        }
        bare = name[len("github_"):] if name.startswith("github_") else name
        destructive = bare.startswith(_WRITE_PREFIXES) and not bare.startswith(
            ("create_branch", "create_issue", "create_pr"))
        item["title"] = title
        item["annotations"] = {
            "readOnlyHint": bool(read_only),
            "destructiveHint": bool(destructive),
            "idempotentHint": name in {
                "heartbeat", "report_progress", "list_my_tasks", "task_summary",
                "get_work_context", "memory_list", "memory_get", "project_status",
            } or name.startswith(("github_read", "github_get", "github_list",
                                  "github_search", "github_compare")),
        }
        result.append(item)
    return result


def search_tools(defs, query="", limit=20):
    """Return a bounded lightweight directory, matching name/title/description."""
    query = str(query or "").strip().lower()
    limit = max(1, min(int(limit or 20), 100))
    catalog = annotate_tool_defs(defs)
    if not query:
        return catalog[:limit]
    return [tool for tool in catalog if query in " ".join(
        str(tool.get(key) or "") for key in ("name", "title", "description")
    ).lower()][:limit]


def catalog_gap_report(defs, worker_full_names):
    """Return the exact non-worker portion of a tool catalog.

    The platform has one complete role catalog while the worker ``full``
    profile is intentionally only its 54-tool safe subset.  Keeping this as
    a set-derived report prevents the 98-vs-54 audit from drifting when a
    tool is added or renamed.  Reasons are stable policy labels, not tool
    descriptions, so callers can render a compact audit or assert counts.
    """
    full = {str(name) for name in worker_full_names}
    names = {str(item.get("name")) for item in defs if item.get("name")}
    gaps = sorted(names - full)

    def reason(name):
        if name.startswith("github_"):
            return "github capability outside worker full profile"
        if name.startswith("agent_channel_"):
            return "channel/seat administration outside worker full profile"
        if name.startswith("seat_"):
            return "seat administration outside worker full profile"
        if name.startswith(("start_", "cancel_")):
            return "coordinator control outside worker full profile"
        return "owner/coordinator control outside worker full profile"

    return [{"name": name, "reason": reason(name)} for name in gaps]


class ToolTelemetry:
    """Thread-safe bounded counters; no arguments or output payloads are stored."""
    def __init__(self):
        self._lock = Lock()
        self._stats = defaultdict(lambda: {"calls": 0, "errors": 0,
                                            "duration_ms": 0.0,
                                            "output_bytes": 0})

    def record(self, seat, tool, duration_ms, error=False, output_bytes=0):
        key = (str(seat or "unknown"), str(tool or "unknown"))
        with self._lock:
            row = self._stats[key]
            row["calls"] += 1
            row["errors"] += int(bool(error))
            row["duration_ms"] += max(0.0, float(duration_ms))
            row["output_bytes"] += max(0, int(output_bytes or 0))

    def snapshot(self):
        with self._lock:
            return [{"seat": seat, "tool": tool, **dict(values)}
                    for (seat, tool), values in sorted(self._stats.items())]

    def measure(self):
        return monotonic()


# Second-phase governance: explicit seat tiers are derived from the stable
# seat identity only when an administrator has not assigned tool_profile.
# Names are intentionally normalized conservatively; unknown seats keep the
# full legacy catalog rather than being accidentally locked out.
SEAT_PROFILE_ALIASES = {
    "chatgpt": "worker_review", "小豆": "worker_review", "xiaodou": "worker_review",
    "trae": "worker_review", "muse": "worker_code",
    "agy": "worker_core", "manus": "worker_core",
    "管理席": "worker_full", "management": "worker_full", "admin": "worker_full",
}


def resolve_worker_profile(agent, explicit=None):
    """Resolve a tier without widening an explicit administrator profile."""
    if isinstance(explicit, str) and explicit.strip():
        return explicit.strip()
    agent = agent or {}
    for value in (agent.get("name"), agent.get("id")):
        key = str(value or "").strip().lower()
        if key in SEAT_PROFILE_ALIASES:
            return SEAT_PROFILE_ALIASES[key]
        # Platform seat ids commonly carry a stable suffix (for example
        # ``manus-2``).  Match only a complete alias prefix so ``agyx``
        # cannot accidentally inherit AGY's permissions.
        for alias, profile in SEAT_PROFILE_ALIASES.items():
            if key.startswith(alias + "-"):
                return profile
    return "worker_full"


class ProfileLeaseManager:
    """Small thread-safe lease ledger for temporary elevated profiles.

    The manager is deliberately independent of SQLite so it can be used by
    the HTTP service and deterministic unit tests alike.  Acquisition is
    idempotent per (agent, task); release restores the previous profile and
    reap removes expired leases.
    """
    def __init__(self, clock=None):
        self._clock = clock or __import__("time").time
        self._lock = Lock()
        self._leases = {}

    def acquire(self, agent_id, task_id, previous_profile, elevated_profile,
                ttl_seconds=7200):
        now = float(self._clock())
        key = (str(agent_id), str(task_id))
        with self._lock:
            old = self._leases.get(key)
            if old and old["expires_at"] > now:
                return dict(old)
            lease = {"agent_id": key[0], "task_id": key[1],
                     "previous_profile": previous_profile or "",
                     "profile": elevated_profile,
                     "issued_at": now,
                     "expires_at": now + max(1, int(ttl_seconds))}
            self._leases[key] = lease
            return dict(lease)

    def release(self, agent_id, task_id):
        with self._lock:
            return self._leases.pop((str(agent_id), str(task_id)), None)

    def reap(self):
        now = float(self._clock())
        with self._lock:
            expired = [lease for lease in self._leases.values()
                       if lease["expires_at"] <= now]
            for lease in expired:
                self._leases.pop((lease["agent_id"], lease["task_id"]), None)
            return [dict(lease) for lease in expired]

    def get(self, agent_id, task_id):
        with self._lock:
            lease = self._leases.get((str(agent_id), str(task_id)))
            return dict(lease) if lease else None


def structured_output(result):
    """Return the MCP structuredContent value for JSON-native tool results."""
    return result if isinstance(result, (dict, list, int, float, bool)) or result is None else None


def output_schema(result=None):
    """Generic schema accepted by clients while preserving legacy text output."""
    if isinstance(result, list):
        return {"type": "array"}
    if isinstance(result, dict) or result is None:
        return {"type": "object"}
    return {"type": "string"}
