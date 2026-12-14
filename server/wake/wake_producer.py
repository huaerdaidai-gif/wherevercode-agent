"""Transactional outbox on the caller's own SQLite connection.

The business write and the outbox row share one transaction. Rollback
removes both. A committed outbox row is still there after the process
reopens this file. ``drain`` publishes it into the wake engine and marks
the row only after that enqueue has committed. A crash before the mark
leaves the row unpublished; the next drain is a duplicate enqueue, not a
second send.

This module does not import the platform, does not open a database named
``v5.db``, and does not POST. ``wake_call_contract.compensate_committed``
is the other path: it still has a gap, and this file does not close that
gap by itself. The platform call sites are not wired here.
"""

from __future__ import annotations

import json
import os
import re
import sqlite3
import threading
import time

from wake_call_contract import compensate_committed

_KEY_RE = re.compile(r"^[A-Za-z0-9._:-]{1,200}$")
_TABLE_RE = re.compile(r"^[A-Za-z_][A-Za-z0-9_]{0,40}$")
_OPS = ("task", "review", "round", "message")
_SECRET_KEYS = frozenset((
    "secret", "token", "password", "authorization", "header_value",
))
_PERMANENT_SKIPS = frozenset((
    "seat_outbox", "not_inserted", "kind", "bad_task", "bad_snapshot",
    "bad_message", "flag_only",
))
_SCHEMA = """
CREATE TABLE IF NOT EXISTS wake_producer_outbox (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    idempotency_key TEXT NOT NULL UNIQUE,
    op TEXT NOT NULL,
    body TEXT NOT NULL,
    published INTEGER NOT NULL DEFAULT 0,
    published_at REAL,
    created_at REAL NOT NULL
);
"""


class ProducerError(Exception):
    """Fail closed. Nothing is sent."""


def open_check(path: str) -> None:
    if os.path.basename(os.path.realpath(path)) == "v5.db":
        raise ProducerError("refusing platform database")


def _database_file(conn) -> str:
    row = conn.execute("PRAGMA database_list").fetchone()
    if row is None:
        return ""
    return row[2] or ""


def _guard_conn(conn) -> None:
    file_name = _database_file(conn)
    if file_name and os.path.basename(file_name) == "v5.db":
        raise ProducerError("refusing platform database")


def _fsync(conn) -> None:
    file_name = _database_file(conn)
    if not file_name:
        return
    for suffix in ("", "-wal"):
        try:
            fd = os.open(file_name + suffix, os.O_RDWR)
        except OSError:
            continue
        try:
            os.fsync(fd)
        finally:
            os.close(fd)


def _reject_secrets(value) -> None:
    if isinstance(value, dict):
        for key, item in value.items():
            if str(key).lower() in _SECRET_KEYS:
                raise ProducerError("outbox record must not carry a credential")
            _reject_secrets(item)
    elif isinstance(value, (list, tuple)):
        for item in value:
            _reject_secrets(item)


def _check_record(record: dict) -> tuple:
    if not isinstance(record, dict):
        raise ProducerError("outbox record must be an object")
    _reject_secrets(record)
    op = record.get("op")
    if op not in _OPS:
        raise ProducerError("outbox op invalid")
    key = record.get("idempotency_key")
    if not isinstance(key, str) or not _KEY_RE.fullmatch(key):
        raise ProducerError("idempotency_key invalid")
    if op in ("task", "review"):
        body = record.get("task" if op == "task" else "review")
        if not isinstance(body, dict):
            raise ProducerError("outbox subject invalid")
        if not isinstance(record.get("inserted"), bool):
            raise ProducerError("inserted must be bool")
    elif op == "round":
        if not isinstance(record.get("before"), dict) or not isinstance(record.get("after"), dict):
            raise ProducerError("outbox round invalid")
    elif not isinstance(record.get("message"), dict):
        raise ProducerError("outbox message invalid")
    stored = dict(record)
    stored.pop("idempotency_key", None)
    raw = json.dumps(stored, sort_keys=True, separators=(",", ":"))
    if len(raw.encode("utf-8")) > 8000:
        raise ProducerError("outbox record too large")
    return key, raw


def ensure_outbox(conn) -> None:
    """Create the outbox table. Call this before the business transaction."""
    _guard_conn(conn)
    if conn.in_transaction:
        raise ProducerError("ensure_outbox waits until the transaction ends")
    conn.executescript(_SCHEMA)


def append_outbox(conn, record, *, now=None) -> None:
    """Insert one outbox row. Does not commit. The caller commits."""
    _guard_conn(conn)
    if not conn.in_transaction:
        raise ProducerError("outbox row must join an open transaction")
    key, raw = _check_record(record)
    stamp = time.time() if now is None else float(now)
    try:
        conn.execute(
            "INSERT INTO wake_producer_outbox "
            "(idempotency_key, op, body, published, created_at) VALUES (?,?,?,0,?)",
            (key, record["op"], raw, stamp))
    except sqlite3.IntegrityError as exc:
        raise ProducerError("duplicate outbox key") from exc


def _settled(result) -> bool:
    if not isinstance(result, dict):
        return False
    nested = result.get("results")
    if isinstance(nested, list):
        if not nested:
            return result.get("reason") == "message"
        return all(_settled(item) for item in nested)
    if result.get("accepted") or result.get("duplicate"):
        return True
    return result.get("reason") in _PERMANENT_SKIPS


class ProducerStore:
    """One independent producer file. Not the platform database."""

    def __init__(self, path: str):
        open_check(path)
        parent = os.path.dirname(path)
        if parent:
            os.makedirs(parent, mode=0o700, exist_ok=True)
        self.path = path
        self._lock = threading.RLock()
        self._conn = sqlite3.connect(path, isolation_level=None, check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self._conn.execute("PRAGMA journal_mode=WAL")
        self._conn.execute("PRAGMA synchronous=FULL")
        ensure_outbox(self._conn)

    def close(self) -> None:
        with self._lock:
            try:
                self._conn.execute("PRAGMA wal_checkpoint(TRUNCATE)")
            except sqlite3.Error:
                pass
            self._conn.close()

    def transaction(self):
        return _Transaction(self)

    def bootstrap(self, sql: str) -> None:
        """Create the caller's business table on this same file."""
        text = sql.strip()
        head = text.split(None, 1)[0].lower() if text else ""
        if head != "create" or not text.lower().startswith("create table"):
            raise ProducerError("bootstrap only creates a table")
        if "attach" in text.lower() or "wherevercode" in text.lower():
            raise ProducerError("bootstrap refused")
        with self._lock:
            if self._conn.in_transaction:
                raise ProducerError("bootstrap waits until the transaction ends")
            self._conn.execute(sql)

    def count_table(self, table: str) -> int:
        if not _TABLE_RE.fullmatch(table):
            raise ProducerError("table name invalid")
        with self._lock:
            if self._conn.in_transaction:
                raise ProducerError("count waits until the transaction ends")
            row = self._conn.execute(
                "SELECT COUNT(*) AS n FROM " + table).fetchone()
        return int(row["n"])

    def pending(self) -> dict:
        with self._lock:
            if self._conn.in_transaction:
                raise ProducerError("pending waits until the transaction ends")
            row = self._conn.execute(
                "SELECT "
                "COALESCE(SUM(CASE WHEN published=0 THEN 1 ELSE 0 END), 0) AS unpublished, "
                "COALESCE(SUM(CASE WHEN published=1 THEN 1 ELSE 0 END), 0) AS published "
                "FROM wake_producer_outbox").fetchone()
        return {
            "unpublished": int(row["unpublished"]),
            "published": int(row["published"]),
            "posted": False,
        }

    def drain(self, engine, *, now=None) -> dict:
        """Publish committed rows. Does not POST."""
        with self._lock:
            if self._conn.in_transaction:
                raise ProducerError("drain waits until the producer transaction commits")
            rows = self._conn.execute(
                "SELECT id, body FROM wake_producer_outbox "
                "WHERE published=0 ORDER BY id").fetchall()
        enqueued = duplicates = skipped = published = 0
        held = 0
        for row in rows:
            body = json.loads(row["body"])
            report = compensate_committed(engine, [body], now=now)
            enqueued += int(report["enqueued"])
            duplicates += int(report["duplicates"])
            results = report.get("results") or []
            if results and all(_settled(item) for item in results):
                if int(report["enqueued"]) == 0 and int(report["duplicates"]) == 0:
                    skipped += 1
                self._mark_published(row["id"], now)
                published += 1
            else:
                held += 1
        pending = self.pending()
        return {
            "path": "transactional_outbox",
            "zero_loss": True,
            "applies_to": "rows committed in the same transaction as the outbox",
            "not_this_path": "wake_call_contract.compensate_committed",
            "enqueued": enqueued,
            "duplicates": duplicates,
            "skipped": skipped,
            "published": published,
            "held": held,
            "unpublished": pending["unpublished"],
            "posted": False,
        }

    def _mark_published(self, row_id: int, now) -> None:
        stamp = time.time() if now is None else float(now)
        with self._lock:
            self._conn.execute("BEGIN IMMEDIATE")
            try:
                self._conn.execute(
                    "UPDATE wake_producer_outbox SET published=1, published_at=? "
                    "WHERE id=? AND published=0",
                    (stamp, row_id))
                self._conn.commit()
            except Exception:
                self._conn.rollback()
                raise
            _fsync(self._conn)


class _Transaction:
    def __init__(self, store: ProducerStore):
        self._store = store

    def __enter__(self):
        with self._store._lock:
            if self._store._conn.in_transaction:
                raise ProducerError("producer transaction already open")
            self._store._conn.execute("BEGIN IMMEDIATE")
        return self

    def __exit__(self, exc_type, exc, tb):
        with self._store._lock:
            if exc_type is None:
                self._store._conn.commit()
                _fsync(self._store._conn)
            else:
                self._store._conn.rollback()
        return False

    def execute(self, sql: str, params=()):
        text = sql.lstrip()
        head = text.split(None, 1)[0].lower() if text else ""
        if head not in ("insert", "update", "delete"):
            raise ProducerError("transaction write must be insert, update, or delete")
        if "attach" in text.lower():
            raise ProducerError("attach refused")
        with self._store._lock:
            if not self._store._conn.in_transaction:
                raise ProducerError("transaction is not open")
            self._store._conn.execute(sql, params)

    def query(self, sql: str, params=()):
        text = sql.lstrip()
        head = text.split(None, 1)[0].lower() if text else ""
        if head != "select":
            raise ProducerError("query must be select")
        with self._store._lock:
            if not self._store._conn.in_transaction:
                raise ProducerError("transaction is not open")
            return self._store._conn.execute(sql, params).fetchall()

    def append(self, record, *, now=None) -> None:
        with self._store._lock:
            append_outbox(self._store._conn, record, now=now)
