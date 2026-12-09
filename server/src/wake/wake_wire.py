"""Unarmed seam for the producer bridge and the post-commit gap.

The platform database is not opened here. ``stage`` only appends outbox
rows on a transaction the caller already opened, and it does not commit.
``record_committed`` stores a snapshot of rows that have already committed
somewhere else; that write is a second commit on the producer file. If the
process dies between those two commits, ``compensate`` is the replay.
``loss_window`` stays not zero-loss on that replay. ``drain_unarmed``
publishes committed outbox rows and does not POST. ``pump_unarmed`` runs
one pump pass only when every stored trigger is still unauthorized.

Nothing in this module authorizes a trigger, creates an external
subscription, or imports the platform.
"""

from __future__ import annotations

import os
import sqlite3

from wake_call_contract import compensate_committed
from wake_producer import ProducerError, append_outbox


def live_arm() -> dict:
    """Integration default. This seam cannot turn a real trigger on."""
    return {
        "trigger_authorized": False,
        "pump_started": False,
        "posted": False,
        "real_trigger": False,
    }


def stage(conn, records, *, now=None) -> dict:
    """Append outbox rows. The caller commits. No drain and no pump."""
    if not isinstance(records, (list, tuple)) or not records:
        raise ProducerError("stage requires at least one record")
    for record in records:
        append_outbox(conn, record, now=now)
    report = live_arm()
    report["staged"] = len(records)
    report["committed"] = False
    return report


def record_committed(store, records, *, now=None) -> dict:
    """Commit one snapshot on the producer file only.

    The caller's other database is not joined. A crash before this returns
    leaves the producer without those rows; the caller still holds the
    snapshot and must use ``compensate``.
    """
    if not isinstance(records, (list, tuple)) or not records:
        raise ProducerError("record_committed requires at least one record")
    with store.transaction() as txn:
        for record in records:
            txn.append(record, now=now)
    report = live_arm()
    report["staged"] = len(records)
    report["producer_committed"] = True
    report["platform_commit_joined"] = False
    return report


def drain_unarmed(store, engine, *, now=None) -> dict:
    """Publish committed outbox rows. Does not call the pump."""
    report = dict(store.drain(engine, now=now))
    if report.get("posted") is not False:
        raise ProducerError("drain must not post")
    report.update(live_arm())
    return report


def compensate(engine, committed, *, now=None) -> dict:
    """Replay the post-commit gap. Does not pump and does not claim zero loss."""
    report = dict(compensate_committed(engine, committed, now=now))
    if report.get("zero_loss") is not False or report.get("posted") is not False:
        raise ProducerError("compensation must not claim zero loss or a post")
    report["pump_started"] = False
    report["trigger_authorized"] = False
    report["real_trigger"] = False
    return report


def _armed_triggers(engine) -> int:
    path = getattr(engine, "_path", "") or ""
    if not path or os.path.basename(path) == "v5.db":
        raise ProducerError("refusing pump without an independent wake file")
    conn = sqlite3.connect(path, timeout=1)
    try:
        conn.execute("PRAGMA query_only=ON")
        row = conn.execute(
            "SELECT COUNT(*) AS n FROM agents "
            "WHERE revoked=0 AND trigger_authorized!=0").fetchone()
    finally:
        conn.close()
    return int(row[0])


def pump_unarmed(engine, *, now=None) -> dict:
    """Run one pump pass only while every stored trigger is unauthorized.

    An authorized trigger makes this raise before ``pump`` is called, so
    this seam does not send. The engine's own lease also skips seats whose
    trigger is off.
    """
    if _armed_triggers(engine):
        raise ProducerError("refusing pump while a trigger is authorized")
    results = engine.pump(now=now)
    if results:
        raise ProducerError("unarmed pump must not lease")
    report = live_arm()
    report["pump_started"] = True
    report["results"] = results
    return report
