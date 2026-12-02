"""Runtime consumption of durable wake intents (release task 02548fcc).

commit_intent (mcp_wake_intent) durably records that an authorized
actor committed a wake inside the platform transaction; it never
sends anything. This module is the missing consumer: it claims
pending intents under a cross-process CAS lease, re-verifies scope
at consumption time (a grant or membership revoked after commit
refuses the dispatch), and drives the single-use owner approval
through dispatch_approved into the wake engine.

Terminal states recorded on the intent row:
- dispatched: the engine accepted the ingest (transport evidence
  only; execution is judged separately via mcp_wake_reconcile
  against platform-side behaviour, never from this state).
- refused_scope: scope no longer holds at consumption time.
- refused_revoked / refused_no_approval: the owner approval was
  revoked before use, or never existed.
- consumed_unverified: the approval was consumed but delivery is
  not proven by this path (transport failure after consumption, or
  an earlier consumer died mid-dispatch). Surfaced for read-only
  reconciliation, never silently retried: the approval is spent,
  and the engine dedups by message_id, so no second delivery can
  be forced from here either.
- failed: the claim attempts cap was exhausted without reaching a
  terminal state (a poison intent whose consumers keep dying
  mid-dispatch). Isolated so the intents queued behind it still
  complete; surfaced for operator reconciliation.

Terminal writes are fenced by the claim's attempts counter (the
lease generation): a consumer whose lease expired and whose intent
was reclaimed by a newer consumer cannot overwrite the newer
consumer's recorded terminal state with its own late result.

A consumer that dies while an intent is 'dispatching' leaves the
row claimable again once its lease expires; if the approval was
not yet consumed, the next consumer completes the dispatch
normally.
"""
import time

from .mcp_scope import verify_scope
from .mcp_wake_dispatch import dispatch_approved
from .mcp_wake_intent import commit_intent

LEASE_SECONDS = 60
MAX_ATTEMPTS = 5

_EXTRA_COLUMNS = (
    ("lease_until", "REAL"),
    ("attempts", "INTEGER NOT NULL DEFAULT 0"),
    ("event_id", "TEXT"),
    ("outcome", "TEXT"),
)


def _ensure_intent_table(store):
    store._conn.execute(
        "CREATE TABLE IF NOT EXISTS mcp_wake_intents ("
        "request_id TEXT PRIMARY KEY, actor TEXT NOT NULL,"
        " project TEXT NOT NULL, channel TEXT NOT NULL,"
        " seat TEXT NOT NULL, message_id TEXT NOT NULL,"
        " state TEXT NOT NULL,"
        " UNIQUE(channel, message_id, seat))")
    cols = [r[1] for r in store._conn.execute(
        "PRAGMA table_info(mcp_wake_intents)").fetchall()]
    for name, decl in _EXTRA_COLUMNS:
        if name not in cols:
            store._conn.execute(
                f"ALTER TABLE mcp_wake_intents ADD COLUMN {name} {decl}")


def commit_wake_intent_authenticated(store, token, audience, request_id,
                                     project, channel, seat, message_id):
    """Commit a wake intent for the AUTHENTICATED actor only.

    The actor identity comes from the presented credential, never
    from a caller-supplied field, so one agent cannot commit intents
    in another agent's name. Scope (grant, membership, own message,
    explicit mention) is enforced by commit_intent itself.
    """
    actor = store.authenticate(token, audience)
    return commit_intent(store, request_id, actor["id"], project,
                         channel, seat, message_id)


def claim_intent(store, now=None):
    """Atomically claim one consumable intent, or return None.

    Consumable = committed and not yet consumed, or left in
    'dispatching' by a consumer whose lease has expired.
    """
    now = time.time() if now is None else now
    store._begin_atomic()
    ok = False
    try:
        _ensure_intent_table(store)
        # Poison isolation: an intent whose consumers keep dying
        # mid-dispatch is retired instead of reclaimed forever, so
        # it cannot head-of-line block the queue behind it.
        store._conn.execute(
            "UPDATE mcp_wake_intents SET state='failed', lease_until=NULL,"
            " outcome='attempts exhausted before a terminal state'"
            " WHERE state='dispatching' AND lease_until<? AND attempts>=?",
            (now, MAX_ATTEMPTS))
        row = store._conn.execute(
            "SELECT request_id, actor, project, channel, seat, message_id,"
            " attempts FROM mcp_wake_intents"
            " WHERE state='pending_reconciliation'"
            " OR (state='dispatching' AND lease_until<?)"
            " ORDER BY request_id LIMIT 1", (now,)).fetchone()
        if row is None:
            ok = True
            return None
        intent = dict(row)
        cur = store._conn.execute(
            "UPDATE mcp_wake_intents SET state='dispatching',"
            " lease_until=?, attempts=attempts+1"
            " WHERE request_id=? AND (state='pending_reconciliation'"
            " OR (state='dispatching' AND lease_until<?))",
            (now + LEASE_SECONDS, intent["request_id"], now))
        if cur.rowcount != 1:
            ok = True
            return None
        intent["attempts"] += 1
        ok = True
        return intent
    finally:
        store._end_atomic(ok=ok)


def _finish(store, request_id, state, expected_attempts,
            event_id=None, outcome=None):
    """Record a terminal state, fenced by the claim generation.

    The write lands only while the row is still 'dispatching' under
    the attempts counter this consumer claimed with. A consumer
    that returns late - after its lease expired and a newer
    consumer reclaimed and finished the intent - gets False and
    changes nothing.
    """
    store._begin_atomic()
    ok = False
    try:
        cur = store._conn.execute(
            "UPDATE mcp_wake_intents SET state=?, lease_until=NULL,"
            " event_id=?, outcome=? WHERE request_id=?"
            " AND state='dispatching' AND attempts=?",
            (state, event_id, outcome, request_id, expected_attempts))
        landed = cur.rowcount == 1
        ok = True
        return landed
    finally:
        store._end_atomic(ok=ok)


def _row_state(store, request_id):
    row = store._conn.execute(
        "SELECT state FROM mcp_wake_intents WHERE request_id=?",
        (request_id,)).fetchone()
    return row[0] if row else None


def _approval_state(approvals, request_id):
    row = approvals.db.execute(
        "SELECT state FROM wake_authorizations WHERE request_id=?",
        (request_id,)).fetchone()
    return row[0] if row else None


def consume_once(store, approvals, engine, now=None):
    """Consume one pending wake intent. Returns a summary dict, or
    None when no intent is consumable."""
    intent = claim_intent(store, now=now)
    if intent is None:
        return None
    rid = intent["request_id"]
    fence = intent["attempts"]
    base = {"request_id": rid, "seat": intent["seat"]}

    def finish(state, **kw):
        if _finish(store, rid, state, fence, **kw):
            return {**base, "state": state}
        return {**base, "state": _row_state(store, rid),
                "superseded": True}

    if not verify_scope(store, intent["actor"], intent["project"],
                        intent["channel"], intent["seat"],
                        intent["message_id"]):
        return finish("refused_scope",
                      outcome="scope revoked or invalid at consumption")
    message = store._message_dict(intent["message_id"])
    if message is None:
        return finish("refused_scope",
                      outcome="message no longer readable at consumption")
    try:
        result = dispatch_approved(engine, approvals, rid,
                                   intent["actor"], intent["project"],
                                   message, intent["seat"])
    except PermissionError:
        state = _approval_state(approvals, rid)
        if state == "revoked":
            terminal = "refused_revoked"
        elif state == "consumed":
            terminal = "consumed_unverified"
        else:
            terminal = "refused_no_approval"
        return finish(terminal,
                      outcome=f"approval state at refusal: {state}")
    if isinstance(result, dict) and result.get("state") == "enqueued":
        out = finish("dispatched", event_id=result.get("event_id"),
                     outcome="duplicate" if result.get("duplicate")
                     else "enqueued")
        if "superseded" not in out:
            out["event_id"] = result.get("event_id")
            out["duplicate"] = result.get("duplicate") is True
        return out
    return finish("consumed_unverified",
                  outcome=f"dispatch outcome: {result!r}")


def consume_all(store, approvals, engine, now=None, limit=100):
    """Drain consumable intents; returns the list of summaries."""
    out = []
    for _ in range(limit):
        item = consume_once(store, approvals, engine, now=now)
        if item is None:
            break
        out.append(item)
    return out
