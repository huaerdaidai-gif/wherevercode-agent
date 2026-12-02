"""Durable auto-wake outbox for wake-engine-registered webhook seats.

The platform dispatch outbox in :mod:`v5_seats` only builds dispatch rows
for seats that run a native V5 App instance. Seats the wake engine knows
under a webhook transport (for example a bridged Manus seat) used to get
no automatic wake: a human had to call the engine ingest by hand on every
dispatch. This module closes that gap without touching the App-seat outbox:

* A formal task dispatch to an engine-registered webhook seat produces one
  durable wake record; the platform then drives one engine ingest for it.
* A structured mention of an engine-registered webhook seat in a channel
  message does the same through the mention ingest contract.
* The record is keyed by ``(event kind, target agent, source ref)``; a
  replay of the same event never inserts a second row and never calls the
  engine a second time.
* An engine/transport failure leaves the row in ``failed`` with an error
  and an attempt count, so a later :meth:`retry_failed` pass can replay it.
  Nothing is dropped silently.
* A seat the engine does not register produces neither a row nor an engine
  call. Registration is probed through the engine (or an injected probe);
  the platform stores no webhook URL or credential here.

This module deliberately imports neither the platform Store module nor the
wake engine: it works on the Store's SQLite connection and an engine
handle supplied by the service assembly. Engine addresses, secrets and
registration data live outside this repository.
"""

from __future__ import annotations

import json
import threading
import time

DISPATCH_KIND = "dispatch"
MENTION_KIND = "mention"

_STATUS_PENDING = "pending"
_STATUS_DISPATCHED = "dispatched"
_STATUS_FAILED = "failed"

_SCHEMA = """
CREATE TABLE IF NOT EXISTS webhook_wake_dispatches (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    idempotency_key TEXT NOT NULL UNIQUE,
    kind TEXT NOT NULL,
    target_agent_id TEXT NOT NULL,
    ref_id TEXT NOT NULL,
    channel_id TEXT,
    source_agent_id TEXT,
    status TEXT NOT NULL DEFAULT 'pending',
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    engine_event_id TEXT,
    payload_json TEXT NOT NULL,
    created_at REAL NOT NULL,
    updated_at REAL NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_webhook_wake_target
    ON webhook_wake_dispatches(target_agent_id, status, created_at);
"""

_TASK_PAYLOAD_KEYS = (
    "task_id", "project_id", "kind", "parent_id", "assignee_id",
    "assignee_name", "reviewer_id", "reviewer_name", "title", "goal",
    "state", "round", "max_rounds", "created_by", "channel_id",
    "source_message_id", "dispatch_route", "grant_id", "created_at",
)


class WebhookWakeError(Exception):
    """Outbox internal error. Engine transport failures are recorded on
    the row instead of being raised to the business write path."""


def _task_payload(task):
    if not isinstance(task, dict):
        return {}
    return {key: task.get(key) for key in _TASK_PAYLOAD_KEYS}


class WebhookWakeOutbox:
    """One wake outbox bound to the platform Store's own connection.

    Args:
        store: Platform Store; its connection and lock are reused so the
            wake record shares the write path's serialization.
        engine: Wake engine handle. May be ``None`` on an unassembled
            service; in that case no seat can be registered and no
            delivery happens.
        registered_probe: Optional callable ``agent_id -> bool`` used in
            place of an engine-side registration probe. Kept for tests
            and assemblies that keep the registry outside the engine.
        now: Optional clock override (float epoch seconds).
    """

    def __init__(self, store, engine=None, registered_probe=None, *, now=None):
        self._store = store
        self._engine = engine
        self._probe = registered_probe
        self._clock = now if now is not None else time.time
        with store._lock:
            store._conn.executescript(_SCHEMA)
            store._conn.commit()

    # -- registration probe -------------------------------------------------

    def is_registered(self, agent_id):
        """True only when the wake engine (or probe) registers this seat.

        An unknown seat, a seat with no explicit registration answer, or
        a missing engine reads as unregistered: delivery fails closed
        rather than guessing a webhook target.
        """
        if not isinstance(agent_id, str) or not agent_id:
            return False
        if self._probe is not None:
            try:
                return bool(self._probe(agent_id))
            except Exception:
                return False
        engine = self._engine
        if engine is None:
            return False
        probe = getattr(engine, "is_registered", None)
        if callable(probe):
            try:
                return bool(probe(agent_id))
            except Exception:
                return False
        return False

    # -- public entry points -----------------------------------------------

    def wake_for_task(self, task, source_agent_id=None):
        """Record and deliver one wake for a formal dispatch to a seat."""
        target = task.get("assignee_id") if isinstance(task, dict) else None
        ref_id = task.get("task_id") if isinstance(task, dict) else None
        return self._submit(
            DISPATCH_KIND, target, ref_id,
            channel_id=task.get("channel_id") if isinstance(task, dict) else None,
            source_agent_id=source_agent_id,
            payload={"task": _task_payload(task)},
        )

    def wake_for_message(self, message, target_agent_id, source_agent_id=None):
        """Record and deliver one wake for a structured mention target."""
        if not isinstance(message, dict):
            message = {}
        mentions = message.get("mentions") or []
        if not isinstance(mentions, list):
            mentions = []
        source = source_agent_id or message.get("agent_id")
        return self._submit(
            MENTION_KIND, target_agent_id, message.get("id"),
            channel_id=message.get("channel_id"),
            source_agent_id=source,
            payload={"message": {
                "id": message.get("id"),
                "channel_id": message.get("channel_id"),
                "agent_id": message.get("agent_id"),
                "text": message.get("text"),
                "mentions": mentions,
            }},
        )

    def retry_failed(self, limit=50):
        """Replay rows still in ``failed``. Returns per-row reports."""
        rows = self._store._conn.execute(
            "SELECT idempotency_key, kind, target_agent_id, ref_id,"
            " channel_id, source_agent_id, payload_json"
            " FROM webhook_wake_dispatches WHERE status=?"
            " ORDER BY id LIMIT ?",
            (_STATUS_FAILED, int(limit))).fetchall()
        reports = []
        for row in rows:
            payload = json.loads(row["payload_json"])
            reports.append(self._deliver(
                row["idempotency_key"], row["kind"], row["target_agent_id"],
                row["ref_id"], payload,
                channel_id=row["channel_id"], source_agent_id=row["source_agent_id"]))
        return reports

    def count_rows(self, status=None):
        if status is None:
            row = self._store._conn.execute(
                "SELECT COUNT(*) AS n FROM webhook_wake_dispatches").fetchone()
        else:
            row = self._store._conn.execute(
                "SELECT COUNT(*) AS n FROM webhook_wake_dispatches WHERE status=?",
                (status,)).fetchone()
        return int(row["n"])

    # -- internals ----------------------------------------------------------

    def _submit(self, kind, target, ref_id, *, channel_id,
                source_agent_id, payload):
        if not self.is_registered(target):
            return {"state": "skipped_unregistered", "target_agent_id": target}
        if not isinstance(ref_id, str) or not ref_id:
            return {"state": "skipped_invalid_ref", "target_agent_id": target}
        key = f"{kind}:{target}:{ref_id}"
        now = float(self._clock())
        with self._store._lock:
            existing = self._store._conn.execute(
                "SELECT status, engine_event_id FROM webhook_wake_dispatches"
                " WHERE idempotency_key=?", (key,)).fetchone()
            if existing is not None:
                if existing["status"] == _STATUS_DISPATCHED:
                    return {"state": "duplicate", "target_agent_id": target,
                            "engine_event_id": existing["engine_event_id"]}
                # A retained pending/failed row is replayed only through
                # retry_failed; this event must not create another row.
                return {"state": "retained", "target_agent_id": target,
                        "status": existing["status"]}
            self._store._conn.execute(
                "INSERT INTO webhook_wake_dispatches"
                " (idempotency_key, kind, target_agent_id, ref_id, channel_id,"
                " source_agent_id, status, attempts, last_error, engine_event_id,"
                " payload_json, created_at, updated_at)"
                " VALUES (?,?,?,?,?,?, ?, 0, NULL, NULL, ?, ?, ?)",
                (key, kind, target, ref_id, channel_id, source_agent_id,
                 _STATUS_PENDING, json.dumps(payload, ensure_ascii=False),
                 now, now))
            self._store._conn.commit()
        return self._deliver(key, kind, target, ref_id, payload,
                             channel_id=channel_id, source_agent_id=source_agent_id)

    def _deliver(self, key, kind, target, ref_id, payload, *,
                 channel_id=None, source_agent_id=None):
        engine = self._engine
        now = float(self._clock())
        try:
            if engine is None:
                raise WebhookWakeError("wake engine not attached")
            if kind == DISPATCH_KIND:
                result = self._call_engine(
                    engine, "ingest_task", task=payload.get("task") or {})
            else:
                message = payload.get("message") or {}
                result = self._call_engine(
                    engine, "ingest_structured_mention",
                    message_id=message.get("id"),
                    channel_id=message.get("channel_id"),
                    sender_id=source_agent_id or message.get("agent_id"),
                    target_agent_id=target,
                    mentions=message.get("mentions") or [])
            accepted = isinstance(result, dict) and (
                result.get("accepted") or result.get("duplicate"))
            event_id = result.get("event_id") if isinstance(result, dict) else None
            with self._store._lock:
                if accepted:
                    self._store._conn.execute(
                        "UPDATE webhook_wake_dispatches SET status=?,"
                        " engine_event_id=?, updated_at=?, attempts=attempts+1"
                        " WHERE idempotency_key=? AND status!=?",
                        (_STATUS_DISPATCHED, event_id, now, key,
                         _STATUS_DISPATCHED))
                else:
                    self._store._conn.execute(
                        "UPDATE webhook_wake_dispatches SET status=?, last_error=?,"
                        " updated_at=?, attempts=attempts+1"
                        " WHERE idempotency_key=?",
                        (_STATUS_FAILED, "engine rejected the wake", now, key))
                self._store._conn.commit()
            return {"state": "dispatched" if accepted else "rejected",
                    "target_agent_id": target, "engine_event_id": event_id,
                    "duplicate": bool(isinstance(result, dict)
                                      and result.get("duplicate"))}
        except Exception as exc:
            error = str(exc)[:1000]
            with self._store._lock:
                self._store._conn.execute(
                    "UPDATE webhook_wake_dispatches SET status=?, last_error=?,"
                    " updated_at=?, attempts=attempts+1 WHERE idempotency_key=?",
                    (_STATUS_FAILED, error, now, key))
                self._store._conn.commit()
            return {"state": "failed", "target_agent_id": target,
                    "ref_id": ref_id, "error": error}

    @staticmethod
    def _call_engine(engine, method, **kwargs):
        handler = getattr(engine, method, None)
        if not callable(handler):
            raise WebhookWakeError(f"engine missing {method}")
        return handler(**kwargs)
