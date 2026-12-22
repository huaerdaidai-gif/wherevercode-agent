"""Durable auto-wake outbox for wake-engine-registered webhook seats.

The platform dispatch outbox in :mod:`seats` only builds dispatch rows
for seats that run a native WhereverCode App instance. Seats the wake engine knows
under a webhook transport (for example a bridged Manus seat) used to get
no automatic wake: a human had to call the engine ingest by hand on every
dispatch. This module closes that gap without touching the App-seat outbox:

* A formal task dispatch to an engine-registered webhook seat produces one
  durable wake record; the platform then drives one engine ingest for it.
  A task returning for another round (``round`` > 1) is a rework wake
  (kind ``rework`` + round number), keyed separately at both layers, so
  it is never judged a duplicate of the round-1 dispatch — or of another
  round's rework wake.
* A structured mention of an engine-registered webhook seat in a channel
  message does the same through the mention ingest contract.
* The record is keyed by ``(event kind, target agent, source ref)`` — a
  rework wake additionally by its round number; a replay of the same
  event never inserts a second row and never calls the engine a second
  time.
* An engine/transport failure leaves the row in ``failed`` with an error
  and an attempt count, so a later :meth:`retry_failed` pass can replay it.
  Nothing is dropped silently.
* A dispatch or structured mention of a seat the engine does not register
  produces neither a row nor an engine call. A broadcast target is
  different: an unregistered or unreachable seat is stored as ``skipped``
  with a reason, and a raised error is stored as ``failed``. Registration
  is probed through the engine (or an injected probe); the platform stores
  no webhook URL or credential here.

This module deliberately imports neither the platform Store module nor the
wake engine: it works on the Store's SQLite connection and an engine
handle supplied by the service assembly. Engine addresses, secrets and
registration data live outside this repository.
"""

from __future__ import annotations

import json
import sqlite3
import threading
import time

DISPATCH_KIND = "dispatch"
REWORK_KIND = "rework"
MENTION_KIND = "mention"

_STATUS_PENDING = "pending"
_STATUS_DISPATCHED = "dispatched"
_STATUS_FAILED = "failed"
_STATUS_SKIPPED = "skipped"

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
-- Claim-resolution intents (G2 intent-first, Claude review 2026-12-08).
-- Written in the SAME transaction as the platform claim (Store.claim_task),
-- so a crash between claim commit and engine resolve cannot lose the
-- "already claimed" fact. Drained by deliver_claim_resolutions, which calls
-- the engine's resolve_claimed_task and deletes the intent on success.
-- r5 (ChatGPT review): the key is (task_id, agent_id, claim_attempt), one
-- row per actual claim. A plain (task_id, agent_id) key silently drops a
-- second claim's intent via INSERT OR IGNORE, losing the new round's
-- resolve forever.
CREATE TABLE IF NOT EXISTS wake_claim_resolutions (
    task_id TEXT NOT NULL,
    agent_id TEXT NOT NULL,
    claim_attempt INTEGER NOT NULL DEFAULT 0,
    created_at REAL NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0,
    last_error TEXT,
    PRIMARY KEY (task_id, agent_id, claim_attempt)
);
"""

def _schema_statements():
    """Split _SCHEMA into single statements (r8).

    executescript() implicitly commits any open transaction, which
    breaks the migration's atomicity promise (P1-B, ChatGPT r7
    review): even if the caller had opened a transaction, it could
    be committed before the migration runs. Applying the schema
    statement by statement with execute() keeps an outer transaction
    intact, so the migration can join it. Lines starting with "--"
    are comments and are dropped.
    """
    stmts = []
    buf = []
    for line in _SCHEMA.splitlines():
        if line.strip().startswith("--"):
            continue
        buf.append(line)
        if sqlite3.complete_statement("\n".join(buf)):
            stmt = "\n".join(buf).strip()
            if stmt:
                stmts.append(stmt)
            buf = []
    tail = "\n".join(buf).strip()
    if tail:
        stmts.append(tail)
    return stmts


_TASK_PAYLOAD_KEYS = (
    "task_id", "project_id", "kind", "parent_id", "assignee_id",
    "assignee_name", "reserved_for_id", "claimed_by_id",
    "claimed_by_name", "reviewer_id", "reviewer_name", "title", "goal",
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


def _task_wake_kind(task):
    """Dispatch wake vs rework wake for one task row.

    Round 1 is a dispatch. A task returning for another round
    (``round`` > 1) is a rework wake: the engine keys it
    ``task:{id}:{target}:rework:{round}``, so it is never judged a
    duplicate of the round-1 dispatch, at either the outbox layer
    (distinct ``rework:{target}:{task_id}:{round}`` key) or the
    engine layer.
    """
    if isinstance(task, dict):
        round_no = task.get("round")
        if isinstance(round_no, int) and not isinstance(round_no, bool) \
                and round_no > 1:
            return REWORK_KIND
    return DISPATCH_KIND


def _task_wake_target(task):
    """Seat a task wake must reach.

    A rework wake (round > 1) goes to the original executor saved in
    ``reserved_for_id`` (falling back to ``claimed_by_id``): a
    public-pool parent may have no assignee at all, and targeting
    ``assignee_id`` there classified as unregistered and recorded no
    wake row (review 2026-12-23 r2). Dispatch wakes keep targeting
    the assignee.
    """
    if not isinstance(task, dict):
        return None
    if _task_wake_kind(task) == REWORK_KIND:
        return (task.get("reserved_for_id") or task.get("claimed_by_id")
                or task.get("assignee_id"))
    return task.get("assignee_id")


def _task_round_no(task):
    """Round number carried by a task dict, or None.

    Only used for rework wakes: the outbox key and the engine call
    must agree on the round, so both read it from the same place.
    Returns the round only when it is a real rework round (an int
    above 1); anything else is None and the key falls back the way
    :func:`_wake_key` does.
    """
    if isinstance(task, dict):
        round_no = task.get("round")
        if isinstance(round_no, int) and not isinstance(round_no, bool) \
                and round_no > 1:
            return round_no
    return None


def _wake_key(kind, target, ref_id, round_no=None):
    """Idempotency key for one wake row.

    A rework wake carries its round number: round 2 and round 3 of
    the same task are distinct wakes, never duplicates of each other.
    The suffix mirrors the clamp in
    :meth:`WebhookWakeOutbox._deliver` (a rework wake with no usable
    round is delivered as round 2), so the key and the engine call
    can never disagree. Dispatch and mention wakes keep the
    historical key.
    """
    if kind == REWORK_KIND:
        if not isinstance(round_no, int) or isinstance(round_no, bool) \
                or round_no < 1 or round_no > 99:
            round_no = 2
        return f"{kind}:{target}:{ref_id}:{round_no}"
    return f"{kind}:{target}:{ref_id}"


class WebhookWakeOutbox:
    """One wake outbox bound to the platform Store's own connection.

    Standalone writes in this class go through ``store._commit()``,
    never a raw ``commit()``: the outbox runs both on its own (pump,
    direct wake) and inside a caller's transaction (post_message /
    create_task), and a raw commit would end an outer transaction
    early (P0-2 r3). ``_commit()`` is a no-op while an outer
    transaction is open, so the outer layer owns the commit.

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
            # r8 (ChatGPT r7 review, P1-B): do NOT use executescript()
            # here -- it implicitly commits any open transaction, so a
            # caller that opened one would lose it before the migration
            # runs. Apply the schema statement by statement; execute()
            # joins an open transaction instead of committing it.
            #
            # r9 (ChatGPT r8 review, P1-B): do NOT commit here at all.
            # The constructor must never change the caller's
            # transaction ownership. The schema DDL autocommits when
            # no transaction is open (default sqlite3 isolation), and
            # the migration commits the transaction it opened itself
            # inside _migrate_claim_resolutions_locked(). An outer
            # transaction the caller opened stays entirely theirs to
            # commit or roll back.
            for stmt in _schema_statements():
                store._conn.execute(stmt)
            self._migrate_claim_resolutions_locked()

    def _migrate_claim_resolutions_locked(self):
        """Rebuild wake_claim_resolutions if it still has the old key (r8).

        r5 changed the key to (task_id, agent_id, claim_attempt), but
        CREATE TABLE IF NOT EXISTS never alters an existing table. If
        an r3/r4 deployment already created the table with the old
        (task_id, agent_id) key, a fresh-DB test passes while the live
        DB keeps swallowing second-round intents.

        r8 hardening (ChatGPT r7 review, P1-A/P1-B): the transaction
        opens BEFORE any read. The r7 code read the row-count baseline
        (SELECT COUNT) outside the transaction, so an external
        connection could change the data between COUNT and BEGIN and
        the baseline would not be in the same snapshot as the actual
        migration. Now the order is: BEGIN IMMEDIATE first, then
        re-read schema and row count inside the transaction, clean up
        _new, create/copy/replace, verify row count and key, then
        COMMIT; every exception rolls back. And __init__ no longer
        uses executescript(), which would implicitly commit an outer
        transaction before this function runs. State detection stays
        strict: complete new key (1,2,3) skips, complete old key (1,2)
        migrates, anything else refuses startup with a specific schema
        error. Runs under the store lock.
        """
        conn = self._store._conn
        own_txn = not conn.in_transaction
        if own_txn:
            # P1-A: open the transaction before ANY read, so the
            # schema inspection and the row-count baseline share one
            # snapshot with the rebuild itself.
            conn.execute("BEGIN IMMEDIATE")
        try:
            self._migrate_claim_resolutions_in_txn(conn)
            if own_txn:
                conn.execute("COMMIT")
        except Exception:
            if own_txn:
                conn.execute("ROLLBACK")
            raise

    def _migrate_claim_resolutions_in_txn(self, conn):
        """Inspect and rebuild wake_claim_resolutions in a transaction.

        Assumes the caller already opened a transaction (or joined an
        outer one). Every read and write here is inside it.
        """
        row = conn.execute(
            "SELECT name FROM sqlite_master WHERE type='table'"
            " AND name='wake_claim_resolutions'").fetchone()
        if row is None:
            return
        cols = conn.execute(
            "PRAGMA table_info(wake_claim_resolutions)").fetchall()
        # cols: (cid, name, type, notnull, dflt_value, pk)
        names = {c[1] for c in cols}
        pk_entries = sorted((c[5], c[1]) for c in cols if c[5] > 0)
        pk_cols = tuple(name for _, name in pk_entries)
        if pk_cols == ("task_id", "agent_id", "claim_attempt"):
            # Complete new key. All six columns must be present.
            if names >= {"task_id", "agent_id", "claim_attempt",
                         "created_at", "attempts", "last_error"}:
                return
            raise RuntimeError(
                "wake_claim_resolutions has the new key but incomplete"
                " columns %r; refusing to start" % (sorted(names),))
        if pk_cols != ("task_id", "agent_id"):
            raise RuntimeError(
                "wake_claim_resolutions has an unexpected primary key %r;"
                " refusing to start (expected (task_id, agent_id) or"
                " (task_id, agent_id, claim_attempt))" % (pk_cols,))
        # Old key (1,2). The five non-attempt columns must exist;
        # claim_attempt itself may legitimately be missing (filled 0).
        missing = {"task_id", "agent_id", "created_at", "attempts",
                   "last_error"} - names
        if missing:
            raise RuntimeError(
                "wake_claim_resolutions is missing columns %r;"
                " refusing to start" % (sorted(missing),))
        has_attempt = "claim_attempt" in names
        before = conn.execute(
            "SELECT COUNT(*) FROM wake_claim_resolutions").fetchone()[0]
        attempt_expr = "claim_attempt" if has_attempt else "0"
        # Clean up a _new table left by a crashed earlier attempt
        # (the r6 code had no explicit transaction, so its CREATE
        # TABLE could commit independently and strand it).
        conn.execute(
            "DROP TABLE IF EXISTS wake_claim_resolutions_new")
        conn.execute(
            "CREATE TABLE wake_claim_resolutions_new ("
            "task_id TEXT NOT NULL, agent_id TEXT NOT NULL,"
            " claim_attempt INTEGER NOT NULL DEFAULT 0,"
            " created_at REAL NOT NULL,"
            " attempts INTEGER NOT NULL DEFAULT 0,"
            " last_error TEXT,"
            " PRIMARY KEY (task_id, agent_id, claim_attempt))")
        conn.execute(
            "INSERT INTO wake_claim_resolutions_new"
            " (task_id, agent_id, claim_attempt, created_at, attempts,"
            " last_error) SELECT task_id, agent_id, %s, created_at,"
            " attempts, last_error FROM wake_claim_resolutions"
            % attempt_expr)
        conn.execute("DROP TABLE wake_claim_resolutions")
        conn.execute(
            "ALTER TABLE wake_claim_resolutions_new"
            " RENAME TO wake_claim_resolutions")
        after = conn.execute(
            "SELECT COUNT(*) FROM wake_claim_resolutions").fetchone()[0]
        if after != before:
            raise RuntimeError(
                "wake_claim_resolutions migration lost rows: %s -> %s"
                % (before, after))
        new_cols = conn.execute(
            "PRAGMA table_info(wake_claim_resolutions)").fetchall()
        new_pk = tuple(
            name for _, name in sorted(
                (c[5], c[1]) for c in new_cols if c[5] > 0))
        if new_pk != ("task_id", "agent_id", "claim_attempt"):
            raise RuntimeError(
                "wake_claim_resolutions migration did not install the"
                " (task_id, agent_id, claim_attempt) key: %r" % (new_pk,))

    # -- registration probe -------------------------------------------------

    def _classify(self, agent_id):
        """Return ``registered``, ``unregistered``, or ``unreachable``.

        A probe that raises, or no engine at all, is unreachable: this
        process cannot ask. An explicit false answer is unregistered.
        Dispatch and structured mentions still persist nothing for either
        negative result. Broadcast targets persist the reason.
        """
        if not isinstance(agent_id, str) or not agent_id:
            return "unregistered"
        if self._probe is not None:
            try:
                return "registered" if self._probe(agent_id) else "unregistered"
            except Exception:
                return "unreachable"
        engine = self._engine
        if engine is None:
            return "unreachable"
        probe = getattr(engine, "is_registered", None)
        if not callable(probe):
            return "unregistered"
        try:
            return "registered" if probe(agent_id) else "unregistered"
        except Exception:
            return "unreachable"

    def is_registered(self, agent_id):
        """True only when the wake engine (or probe) registers this seat.

        An unknown seat, a probe error, or a missing engine reads as not
        registered: delivery fails closed rather than guessing a webhook.
        """
        return self._classify(agent_id) == "registered"

    # -- public entry points -----------------------------------------------

    def wake_for_task(self, task, source_agent_id=None):
        """Record and deliver one wake for a formal dispatch to a seat.

        Round > 1 is a rework wake (kind ``rework`` + round number),
        not a second dispatch: the engine keys it separately, so the
        rework is never judged a duplicate of the round-1 dispatch.
        """
        target = _task_wake_target(task)
        ref_id = task.get("task_id") if isinstance(task, dict) else None
        return self._submit(
            _task_wake_kind(task), target, ref_id,
            channel_id=task.get("channel_id") if isinstance(task, dict) else None,
            source_agent_id=source_agent_id,
            payload={"task": _task_payload(task)},
            round_no=_task_round_no(task),
        )

    def record_pending_for_task(self, task, source_agent_id=None):
        """Record the dispatch wake for a task inside the caller's txn.

        Same payload as :meth:`wake_for_task`, but only the pending
        row is written (no commit, no delivery). The caller delivers
        it after commit via :meth:`deliver_pending`. Round > 1 records
        a rework wake (see :meth:`wake_for_task`); the row is keyed
        with the same round number, so consecutive rounds each get
        their own wake.
        """
        target = _task_wake_target(task)
        ref_id = task.get("task_id") if isinstance(task, dict) else None
        return self.record_pending(
            _task_wake_kind(task), target, ref_id,
            channel_id=task.get("channel_id") if isinstance(task, dict) else None,
            source_agent_id=source_agent_id,
            payload={"task": _task_payload(task)},
            round_no=_task_round_no(task),
        )

    def resolve_claimed_task(self, task_id, target_agent_id):
        """Resolve live engine wakes for a task just claimed.

        A claim proves the wake served its purpose, so the engine must
        not resend it into a fresh session that would bounce off the
        claim fence. No engine attached reads as nothing to resolve
        (tests / unassembled services). An engine without the method
        raises through :meth:`_call_engine` and the caller decides.
        """
        engine = self._engine
        if engine is None:
            return {"task_id": task_id, "target_agent_id": target_agent_id,
                    "resolved": []}
        return self._call_engine(engine, "resolve_claimed_task",
                                 task_id=task_id,
                                 target_agent_id=target_agent_id)

    def record_claim_resolution(self, task_id, agent_id, claim_attempt=0):
        """Record a claim-resolution intent inside the caller's txn.

        Called from Store.claim_task BEFORE the claim commits, so the
        intent and the claim land atomically (G2 intent-first, Claude
        review 2026-12-08). If the process dies between claim commit
        and engine resolve, the intent survives in v5.db and
        deliver_claim_resolutions drains it. No commit here: the
        caller's transaction owns it. INSERT OR IGNORE keeps a
        re-claim idempotent.

        Raises on any failure (r4, ChatGPT review): the intent is a
        NECESSARY condition for the claim to commit. A failed insert
        must abort the claim transaction, never be swallowed and let
        the claim land without a durable resolve record.
        """
        if not isinstance(task_id, str) or not task_id:
            raise ValueError("record_claim_resolution needs task_id")
        if not isinstance(agent_id, str) or not agent_id:
            raise ValueError("record_claim_resolution needs agent_id")
        self._store._conn.execute(
            "CREATE TABLE IF NOT EXISTS wake_claim_resolutions ("
            "task_id TEXT NOT NULL, agent_id TEXT NOT NULL,"
            " claim_attempt INTEGER NOT NULL DEFAULT 0,"
            " created_at REAL NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,"
            " last_error TEXT,"
            " PRIMARY KEY (task_id, agent_id, claim_attempt))")
        self._store._conn.execute(
            "INSERT OR IGNORE INTO wake_claim_resolutions"
            " (task_id, agent_id, claim_attempt, created_at, attempts)"
            " VALUES (?,?,?,?,0)",
            (task_id, agent_id, int(claim_attempt or 0), self._clock()))
        return True

    def deliver_claim_resolutions(self):
        """Drain pending claim-resolution intents into the engine.

        For each intent, call engine.resolve_claimed_task with the
        intent's claim_attempt and created_at cutoff: the engine only
        resolves wakes created at or before the claim, so a lingering
        old intent cannot hurt a later re-queued round's fresh wakes
        (r4 boundary, ChatGPT review). On success delete the intent
        from v5.db. On failure bump attempts and keep it for the next
        drain. No engine attached leaves the intents untouched (they
        drain once the engine is available). The resident pump driver
        calls this every round, so recovery does not depend on the
        next claim. Returns {"drained": [...], "failed": [...]}.
        Best-effort: never raises into the caller.
        """
        drained = []
        failed = []
        try:
            rows = self._store._conn.execute(
                "SELECT task_id, agent_id, claim_attempt, created_at"
                " FROM wake_claim_resolutions ORDER BY created_at").fetchall()
        except Exception:
            return {"drained": drained, "failed": failed}
        for row in rows:
            task_id = row[0] if isinstance(row, tuple) else row["task_id"]
            agent_id = row[1] if isinstance(row, tuple) else row["agent_id"]
            claim_attempt = row[2] if isinstance(row, tuple) else row["claim_attempt"]
            created_at = row[3] if isinstance(row, tuple) else row["created_at"]
            engine = self._engine
            if engine is None:
                break
            try:
                self._call_engine(engine, "resolve_claimed_task",
                                  task_id=task_id,
                                  target_agent_id=agent_id,
                                  claim_attempt=int(claim_attempt or 0),
                                  before=float(created_at))
            except Exception as exc:  # noqa: BLE001 - one bad intent must not stall the drain
                try:
                    self._store._conn.execute(
                        "UPDATE wake_claim_resolutions SET attempts=attempts+1,"
                        " last_error=? WHERE task_id=? AND agent_id=?"
                        " AND claim_attempt=?",
                        (str(exc)[:200], task_id, agent_id,
                         int(claim_attempt or 0)))
                    self._store._commit()
                except Exception:
                    pass
                failed.append((task_id, agent_id))
                continue
            try:
                # r5: delete with the FULL unique key, or a drain would
                # wipe other rounds' intents for the same task.
                self._store._conn.execute(
                    "DELETE FROM wake_claim_resolutions"
                    " WHERE task_id=? AND agent_id=? AND claim_attempt=?",
                    (task_id, agent_id, int(claim_attempt or 0)))
                self._store._commit()
            except Exception:
                pass
            drained.append((task_id, agent_id))
        return {"drained": drained, "failed": failed}

    @staticmethod
    def broadcast_report_visible(report):
        """True when this return value already names a stored row.

        A bare ``skipped_unregistered`` (no ``recorded``) is the historical
        mention contract and is not a row. Dispatched, failed, rejected,
        retained, and duplicate returns are rows. A recorded skip is a row.
        """
        if not isinstance(report, dict):
            return False
        if report.get("recorded") is True:
            return True
        return report.get("state") in (
            "dispatched", "duplicate", "failed", "rejected", "retained")

    def wake_for_message(self, message, target_agent_id, source_agent_id=None,
                         *, broadcast=False):
        """Record and deliver one wake for one message target.

        ``broadcast=False`` keeps the mention contract: an unregistered
        seat still produces no row. ``broadcast=True`` is one target of a
        privileged @所有人 fan-out. The payload still carries
        ``mentions_all`` so the seat can tell a broadcast from a direct
        mention. An unregistered or unreachable broadcast target is stored
        as ``skipped`` and is not sent to the engine.
        """
        kind, source, payload, ref_id, channel_id = self._compose_wake(
            message, source_agent_id, broadcast)
        return self._submit(
            kind, target_agent_id, ref_id,
            channel_id=channel_id,
            source_agent_id=source,
            payload=payload,
            record_skip=bool(broadcast),
        )

    def record_pending_for_message(self, message, target_agent_id,
                                   source_agent_id=None, *, broadcast=False):
        """Record a message wake inside the caller's transaction.

        Same payload as :meth:`wake_for_message`, but only the pending
        (or skipped, for broadcast targets) row is written. The caller
        delivers it after commit via :meth:`deliver_pending`.
        """
        kind, source, payload, ref_id, channel_id = self._compose_wake(
            message, source_agent_id, broadcast)
        return self.record_pending(
            kind, target_agent_id, ref_id,
            channel_id=channel_id, source_agent_id=source,
            payload=payload, record_skip=bool(broadcast))

    def ensure_broadcast_recorded(self, message, target_agent_id,
                                  source_agent_id=None, *, report=None,
                                  error=None):
        """Store a broadcast target the caller could not see a row for.

        ``wake_for_message(..., broadcast=True)`` already inserts. This
        covers a raised call, or a skip return that did not record. An
        existing row is kept. No engine call.
        """
        if error is None and self.broadcast_report_visible(report):
            return report
        if error is not None:
            self._rollback_quietly()
        kind, source, payload, ref_id, channel_id = self._compose_wake(
            message, source_agent_id, True)
        if not isinstance(ref_id, str) or not ref_id:
            return {"state": "skipped_invalid_ref",
                    "target_agent_id": target_agent_id, "recorded": False}
        key = f"{kind}:{target_agent_id}:{ref_id}"
        with self._store._lock:
            existing = self._existing(key)
            if existing is not None:
                found = self._existing_report(existing, target_agent_id)
                found["recorded"] = True
                return found
        if error is None:
            reason = "unregistered"
            if isinstance(report, dict):
                raw = report.get("reason") or ""
                state = report.get("state")
                if not raw and isinstance(state, str) and state.startswith("skipped_"):
                    raw = state[len("skipped_"):]
                if raw in ("unregistered", "unreachable"):
                    reason = raw
            return self._record_skipped(
                kind, target_agent_id, ref_id, channel_id=channel_id,
                source_agent_id=source, payload=payload, reason=reason)
        return self._insert_status(
            key, kind, target_agent_id, ref_id, channel_id, source, payload,
            status=_STATUS_FAILED, last_error=str(error)[:1000])

    def _compose_wake(self, message, source_agent_id, broadcast):
        if not isinstance(message, dict):
            message = {}
        mentions = message.get("mentions") or []
        if not isinstance(mentions, list):
            mentions = []
        source = source_agent_id or message.get("agent_id")
        mentions_all = bool(message.get("mentions_all")) or bool(broadcast)
        payload = {"message": {
            "id": message.get("id"),
            "channel_id": message.get("channel_id"),
            "agent_id": message.get("agent_id"),
            "text": message.get("text"),
            "mentions": mentions,
            "mentions_all": mentions_all,
        }}
        return (MENTION_KIND, source, payload, message.get("id"),
                message.get("channel_id"))

    def _rollback_quietly(self):
        try:
            with self._store._lock:
                self._store._conn.rollback()
        except Exception:
            return None
        return None

    def _insert_status(self, key, kind, target, ref_id, channel_id, source,
                       payload, *, status, last_error):
        now = float(self._clock())
        with self._store._lock:
            existing = self._existing(key)
            if existing is not None:
                found = self._existing_report(existing, target)
                found["recorded"] = True
                return found
            self._store._conn.execute(
                "INSERT INTO webhook_wake_dispatches"
                " (idempotency_key, kind, target_agent_id, ref_id, channel_id,"
                " source_agent_id, status, attempts, last_error, engine_event_id,"
                " payload_json, created_at, updated_at)"
                " VALUES (?,?,?,?,?,?, ?, 0, ?, NULL, ?, ?, ?)",
                (key, kind, target, ref_id, channel_id, source, status,
                 last_error, json.dumps(payload, ensure_ascii=False), now, now))
            self._store._commit()
        return {"state": status, "target_agent_id": target, "recorded": True,
                "status": status, "reason": last_error}

    def _insert_row(self, key, kind, target, ref_id, channel_id, source,
                    payload, *, status, last_error):
        """Insert one dispatch row. No lock, no commit.

        The caller holds ``store._lock`` and runs inside its own
        transaction; the row commits (or rolls back) with the caller's
        state change. That is the Transactional Outbox half: the
        pending delivery is durable exactly when the state change is.
        Returns True when a row was inserted, False when the key
        already exists (INSERT OR IGNORE on the unique key).
        """
        now = float(self._clock())
        cur = self._store._conn.execute(
            "INSERT OR IGNORE INTO webhook_wake_dispatches"
            " (idempotency_key, kind, target_agent_id, ref_id, channel_id,"
            " source_agent_id, status, attempts, last_error, engine_event_id,"
            " payload_json, created_at, updated_at)"
            " VALUES (?,?,?,?,?,?, ?, 0, ?, NULL, ?, ?, ?)",
            (key, kind, target, ref_id, channel_id, source, status,
             last_error, json.dumps(payload, ensure_ascii=False), now, now))
        return cur.rowcount == 1

    def record_pending(self, kind, target, ref_id, *, channel_id,
                       source_agent_id, payload, record_skip=False,
                       round_no=None):
        """Record a pending wake inside the caller's transaction.

        Called while the caller holds ``store._lock`` and inside the
        transaction that commits the state change (task creation or
        message post). No commit and no delivery happen here: the row
        commits with the state, and the caller delivers it right after
        commit via :meth:`deliver_pending` (or the pump reaps it).

        Classification runs first, exactly as :meth:`_submit` does:
        an unregistered / unreachable target gets no pending row (a
        skipped row only when ``record_skip`` is set, for broadcast
        fan-out). A probe failure is treated as unreachable, never
        raised into the caller's transaction.
        Returns a report dict; ``recorded`` is True when a row now
        exists for the key.
        """
        if not isinstance(ref_id, str) or not ref_id:
            return {"state": "skipped_invalid_ref",
                    "target_agent_id": target, "recorded": False}
        try:
            classification = self._classify(target)
        except Exception:
            classification = "unreachable"
        key = _wake_key(kind, target, ref_id, round_no)
        if classification != "registered":
            if not record_skip:
                return {"state": "skipped_unregistered",
                        "target_agent_id": target, "recorded": False}
            inserted = self._insert_row(
                key, kind, target, ref_id, channel_id, source_agent_id,
                payload, status=_STATUS_SKIPPED, last_error=classification)
            if not inserted:
                existing = self._existing(key)
                if existing is not None:
                    found = self._existing_report(existing, target)
                    found["recorded"] = True
                    return found
            return {"state": "skipped_" + classification,
                    "target_agent_id": target, "recorded": True,
                    "status": _STATUS_SKIPPED, "reason": classification}
        inserted = self._insert_row(
            key, kind, target, ref_id, channel_id, source_agent_id,
            payload, status=_STATUS_PENDING, last_error=None)
        if inserted:
            return {"state": "pending", "target_agent_id": target,
                    "recorded": True, "status": _STATUS_PENDING}
        existing = self._existing(key)
        if existing is not None:
            found = self._existing_report(existing, target)
            found["recorded"] = True
            return found
        return {"state": "pending", "target_agent_id": target,
                "recorded": True, "status": _STATUS_PENDING}

    def deliver_pending(self, *, kind=None, target=None, ref_id=None,
                        limit=50, min_age_seconds=0):
        """Deliver pending rows. The pump step of the outbox.

        Picks rows with status ``pending`` (optionally filtered by
        kind/target/ref_id and by age) and runs each through
        :meth:`_deliver`. A row inserted by an in-flight request is
        only picked once it is older than ``min_age_seconds``; callers
        delivering their own just-recorded row pass 0. Returns the
        per-row reports.
        """
        now = float(self._clock())
        query = ("SELECT idempotency_key, kind, target_agent_id, ref_id,"
                 " channel_id, source_agent_id, payload_json"
                 " FROM webhook_wake_dispatches WHERE status=?")
        params = [_STATUS_PENDING]
        if kind is not None:
            query += " AND kind=?"
            params.append(kind)
        if target is not None:
            query += " AND target_agent_id=?"
            params.append(target)
        if ref_id is not None:
            query += " AND ref_id=?"
            params.append(ref_id)
        if min_age_seconds:
            query += " AND created_at<=?"
            params.append(now - float(min_age_seconds))
        query += " ORDER BY id LIMIT ?"
        params.append(int(limit))
        rows = self._store._conn.execute(query, params).fetchall()
        reports = []
        for row in rows:
            payload = json.loads(row["payload_json"])
            reports.append(self._deliver(
                row["idempotency_key"], row["kind"], row["target_agent_id"],
                row["ref_id"], payload,
                channel_id=row["channel_id"],
                source_agent_id=row["source_agent_id"]))
        return reports

    def reap_wake_outbox(self, limit=50, stale_pending_seconds=60):
        """Retry failed rows and reap stale pending rows.

        Called by the resident pump each round (cheap no-op when
        nothing is outstanding). A ``failed`` row is retried via
        :meth:`retry_failed`; a ``pending`` row older than
        ``stale_pending_seconds`` belongs to a deliverer that died
        between the row commit and the status update, so it is
        delivered now. Returns the combined reports.
        """
        reports = self.retry_failed(limit=limit)
        reports.extend(self.deliver_pending(
            limit=limit, min_age_seconds=stale_pending_seconds))
        return reports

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
                source_agent_id, payload, record_skip=False, round_no=None):
        classification = self._classify(target)
        if classification != "registered":
            if record_skip:
                return self._record_skipped(
                    kind, target, ref_id, channel_id=channel_id,
                    source_agent_id=source_agent_id, payload=payload,
                    reason=classification, round_no=round_no)
            return {"state": "skipped_unregistered", "target_agent_id": target}
        if not isinstance(ref_id, str) or not ref_id:
            return {"state": "skipped_invalid_ref", "target_agent_id": target}
        key = _wake_key(kind, target, ref_id, round_no)
        now = float(self._clock())
        with self._store._lock:
            existing = self._existing(key)
            if existing is not None:
                return self._existing_report(existing, target)
            self._store._conn.execute(
                "INSERT INTO webhook_wake_dispatches"
                " (idempotency_key, kind, target_agent_id, ref_id, channel_id,"
                " source_agent_id, status, attempts, last_error, engine_event_id,"
                " payload_json, created_at, updated_at)"
                " VALUES (?,?,?,?,?,?, ?, 0, NULL, NULL, ?, ?, ?)",
                (key, kind, target, ref_id, channel_id, source_agent_id,
                 _STATUS_PENDING, json.dumps(payload, ensure_ascii=False),
                 now, now))
            self._store._commit()
        return self._deliver(key, kind, target, ref_id, payload,
                             channel_id=channel_id, source_agent_id=source_agent_id)

    def _record_skipped(self, kind, target, ref_id, *, channel_id,
                        source_agent_id, payload, reason, round_no=None):
        """Persist a broadcast skip. No engine call.

        A later replay of the same key does not insert a second row.
        ``retry_failed`` does not pick ``skipped`` rows up.
        """
        if reason not in ("unregistered", "unreachable"):
            reason = "unregistered"
        if not isinstance(ref_id, str) or not ref_id:
            return {"state": "skipped_invalid_ref", "target_agent_id": target,
                    "recorded": False, "reason": reason}
        key = _wake_key(kind, target, ref_id, round_no)
        now = float(self._clock())
        with self._store._lock:
            existing = self._existing(key)
            if existing is not None:
                report = self._existing_report(existing, target)
                report["duplicate"] = True
                report["recorded"] = True
                return report
            self._store._conn.execute(
                "INSERT INTO webhook_wake_dispatches"
                " (idempotency_key, kind, target_agent_id, ref_id, channel_id,"
                " source_agent_id, status, attempts, last_error, engine_event_id,"
                " payload_json, created_at, updated_at)"
                " VALUES (?,?,?,?,?,?, ?, 0, ?, NULL, ?, ?, ?)",
                (key, kind, target, ref_id, channel_id, source_agent_id,
                 _STATUS_SKIPPED, reason,
                 json.dumps(payload, ensure_ascii=False), now, now))
            self._store._commit()
        return {"state": "skipped_" + reason, "target_agent_id": target,
                "recorded": True, "status": _STATUS_SKIPPED, "reason": reason}

    def _existing(self, key):
        return self._store._conn.execute(
            "SELECT status, engine_event_id, last_error"
            " FROM webhook_wake_dispatches WHERE idempotency_key=?",
            (key,)).fetchone()

    @staticmethod
    def _existing_report(existing, target):
        if existing["status"] == _STATUS_DISPATCHED:
            return {"state": "duplicate", "target_agent_id": target,
                    "engine_event_id": existing["engine_event_id"],
                    "recorded": True}
        if existing["status"] == _STATUS_SKIPPED:
            reason = existing["last_error"] or "unregistered"
            return {"state": "skipped_" + reason, "target_agent_id": target,
                    "recorded": True, "status": _STATUS_SKIPPED,
                    "reason": reason}
        return {"state": "retained", "target_agent_id": target,
                "status": existing["status"], "recorded": True}

    def _deliver(self, key, kind, target, ref_id, payload, *,
                 channel_id=None, source_agent_id=None):
        engine = self._engine
        now = float(self._clock())
        try:
            if engine is None:
                raise WebhookWakeError("wake engine not attached")
            if kind in (DISPATCH_KIND, REWORK_KIND):
                task = payload.get("task") or {}
                if kind == REWORK_KIND:
                    round_no = task.get("round")
                    if not isinstance(round_no, int) \
                            or isinstance(round_no, bool) \
                            or round_no < 1 or round_no > 99:
                        round_no = 2
                    result = self._call_engine(
                        engine, "ingest_task", task=task,
                        kind=REWORK_KIND, round_no=round_no)
                else:
                    result = self._call_engine(
                        engine, "ingest_task", task=task)
            else:
                message = payload.get("message") or {}
                mentions = message.get("mentions") or []
                if message.get("mentions_all") and target not in mentions:
                    # A broadcast mentions the whole channel: the target is
                    # a mentioned party even though no per-target list
                    # exists. The engine rejects a mention whose target is
                    # absent from the list, so say so explicitly.
                    mentions = list(mentions) + [target]
                result = self._call_engine(
                    engine, "ingest_structured_mention",
                    message_id=message.get("id"),
                    channel_id=message.get("channel_id"),
                    sender_id=source_agent_id or message.get("agent_id"),
                    target_agent_id=target,
                    mentions=mentions)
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
                self._store._commit()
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
                self._store._commit()
            return {"state": "failed", "target_agent_id": target,
                    "ref_id": ref_id, "error": error}

    @staticmethod
    def _call_engine(engine, method, **kwargs):
        handler = getattr(engine, method, None)
        if not callable(handler):
            raise WebhookWakeError(f"engine missing {method}")
        return handler(**kwargs)
