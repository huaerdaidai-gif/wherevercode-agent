"""Call contract between main 2dd39d73 and the reused wake engine.

This module does not import ``v5_platform`` or ``v5_seats`` and it never
POSTs. Wire-up stays outside the platform process: call the ``on_*``
functions only after the platform transaction has committed.

One task uses one delivery plane. ``dispatch_route == "app"`` stays on
``app_seat_dispatches``. Every other route may enqueue a wake. The
engine's ``PLATFORM_HOOKS`` entry for ``Store.request_rework`` still says
``wakes=False`` because that snapshot was written before this main.
On 2dd39d73 both ``request_rework`` and a ``changes_requested`` verdict
can open a real round; ``on_round_opened`` is the rule for that case.
A flag-only rework does not wake.

Document registration still defaults ``trigger_authorized`` to false, so
a later pump does not take a slot and does not send.

Vendor seats, receiver self-reports, and header schemes are not part of
this contract. They live in ``wake_adapters`` and are imported by the
caller, never by this module. This file does not name a product, a
header scheme, or a receiver field.

The platform commit and the wake enqueue are two commits. A crash
after the first and before the second leaves no wake row.
``compensate_committed`` replays a caller-supplied snapshot of rows
that already committed. ``loss_window()["zero_loss"]`` is false: the
wake stays absent until that replay's own commit succeeds, and a row
the caller never supplies stays absent.
"""

from __future__ import annotations

import ast
import os

from agent_wake import PLATFORM_HOOKS, WakeError

MAIN_BASELINE = "2dd39d732c8e20b57a59db10d98d4ea55fb51cb0"
REUSED_COMMIT = "a25bc4c54ea7c18f01c5d6f4540a135b87202b59"
APP_ROUTE = "app"

# The enqueue runs only after the platform transaction commits, and it
# writes a different database. This is a real gap, not a lost-free handoff.
LOSS_WINDOW = {
    "name": "after_platform_commit_before_wake_commit",
    "zero_loss": False,
    "durable_source": (
        "a platform row that has already committed; this module does not "
        "open the platform database"
    ),
    "compensation": "compensate_committed",
    "persists_when": (
        "only after compensate_committed's own wake-database commit succeeds"
    ),
    "still_lost_when": (
        "the process dies after the platform commit and before that wake "
        "commit, and nobody later supplies the committed row; a leased or "
        "unknown delivery is not sent again"
    ),
    "closed_path": (
        "wake_producer.append_outbox joins the caller's open transaction; "
        "compensate_committed is not that path and still does not open "
        "the platform database"
    ),
}

# Read-only pins against the core files. Nothing here edits them.
CALL_SITES = (
    {
        "site": "Store.create_task",
        "file": "v5_platform.py",
        "symbol": "def create_task(",
        "adapter": "on_task_committed",
        "wakes": True,
    },
    {
        "site": "Store.create_task_coordinated",
        "file": "v5_platform.py",
        "symbol": "def create_task_coordinated(",
        "adapter": "on_task_committed",
        "wakes": True,
    },
    {
        "site": "Store._open_review",
        "file": "v5_platform.py",
        "symbol": "def _open_review(",
        "adapter": "on_review_committed",
        "wakes": True,
    },
    {
        "site": "Store.post_message",
        "file": "v5_platform.py",
        "symbol": "def post_message(",
        "adapter": "on_message_committed",
        "wakes": True,
    },
    {
        "site": "Store.request_rework",
        "file": "v5_platform.py",
        "symbol": "def request_rework(",
        "marker": "rework_started",
        "adapter": "on_round_opened",
        "wakes": True,
    },
    {
        "site": "Store.submit_verdict",
        "file": "v5_platform.py",
        "symbol": "def submit_verdict(",
        "marker": "changes_requested",
        "adapter": "on_round_opened",
        "wakes": True,
    },
    {
        "site": "PlatformAdapter.push_sender",
        "file": "awm/platform_adapter.py",
        "symbol": "push_sender",
        "adapter": "awm_push_sender",
        "wakes": True,
    },
    {
        "site": "Store.post_webhook_message",
        "file": "v5_platform.py",
        "symbol": "def post_webhook_message(",
        "adapter": None,
        "wakes": False,
    },
    {
        "site": "MCPService.handle",
        "file": "v5_platform.py",
        "symbol": "def handle(",
        "adapter": None,
        "wakes": False,
    },
    {
        "site": "SeatRegistry.enqueue_task",
        "file": "v5_seats.py",
        "symbol": "def enqueue_task(",
        "marker": 'route != "app"',
        "adapter": None,
        "wakes": False,
    },
    {
        "site": "SeatRegistry.sweep_pending_dispatches",
        "file": "v5_seats.py",
        "symbol": "def sweep_pending_dispatches(",
        "adapter": None,
        "wakes": False,
    },
)


class ContractError(Exception):
    """The caller picked a site this contract does not treat as a no-op."""


def loss_window() -> dict:
    """Describe the post-commit gap. ``zero_loss`` stays false."""
    view = dict(LOSS_WINDOW)
    view["zero_loss"] = False
    return view


def compensate_committed(engine, committed, *, now=None) -> dict:
    """Replay platform rows that survived a crash after their commit.

    ``committed`` is a list the caller read back from the platform store.
    This function does not open that store and does not POST. A record is
    one of ``task``, ``review``, ``round``, or ``message``. Replaying the
    same row is a duplicate enqueue, not a second delivery. Until this
    function's own commit succeeds, the wake row is absent.
    """
    if not isinstance(committed, (list, tuple)):
        raise ContractError("committed snapshot must be a list")
    results = []
    for item in committed:
        results.append(_compensate_one(engine, item, now=now))
    flat = []
    for row in results:
        nested = row.get("results")
        if isinstance(nested, list):
            flat.extend(nested)
        else:
            flat.append(row)
    return {
        "zero_loss": False,
        "window": LOSS_WINDOW["name"],
        "durable_source": LOSS_WINDOW["durable_source"],
        "persists_when": LOSS_WINDOW["persists_when"],
        "still_lost_when": LOSS_WINDOW["still_lost_when"],
        "results": results,
        "enqueued": sum(
            1 for row in flat if row.get("accepted") and not row.get("duplicate")),
        "duplicates": sum(1 for row in flat if row.get("duplicate")),
        "posted": False,
    }


def was_inserted(prior_task_id, returned_task_id) -> bool:
    """True only when the idempotency lookup before create found no row.

    A replay of the same key returns the old task and must not wake again.
    Two racers that both saw no prior row can both pass True; the engine
    dedupes on the task id.
    """
    if not isinstance(returned_task_id, str) or not returned_task_id:
        return False
    return prior_task_id is None


def awm_push_sender(engine):
    """The existing AWM handoff. Queues one effect. Does not POST."""
    return engine.as_awm_push_sender()


def skip_site(site: str) -> dict:
    """Explicit no-op for a commit point that must not wake."""
    row = _site(site)
    if row["wakes"]:
        raise ContractError(
            f"{site} can wake; call {row['adapter']} after the platform commit")
    return _skip("forbidden_site", site=site)


def on_task_committed(engine, task, *, inserted, effect_key=None,
                      source_agent_id="system", now=None) -> dict:
    """After ``create_task`` or ``create_task_coordinated`` commits."""
    if not isinstance(task, dict):
        return _skip("bad_task")
    if not inserted:
        return _skip("not_inserted", target_agent_id=task.get("assignee_id"))
    if _is_app(task):
        return _skip("seat_outbox", target_agent_id=task.get("assignee_id"))
    kind = task.get("kind") or "work"
    if kind == "review":
        wake_kind = "review"
    elif kind == "work":
        wake_kind = "dispatch"
    else:
        return _skip("kind", target_agent_id=task.get("assignee_id"))
    return _ingest(
        engine,
        task_id=task.get("task_id"),
        target_agent_id=task.get("assignee_id"),
        kind=wake_kind,
        source_agent_id=source_agent_id,
        effect_key=effect_key,
        payload=_task_payload(task),
        now=now,
    )


def on_review_committed(engine, review, *, inserted, effect_key=None,
                        source_agent_id="system", now=None) -> dict:
    """After ``_open_review`` inserts a review row. Pack rows are not reviews."""
    if not isinstance(review, dict):
        return _skip("bad_task")
    if review.get("kind") not in (None, "review"):
        return _skip("kind", target_agent_id=review.get("assignee_id"))
    review = dict(review)
    review["kind"] = "review"
    return on_task_committed(
        engine, review, inserted=inserted, effect_key=effect_key,
        source_agent_id=source_agent_id, now=now)


def on_round_opened(engine, before, after, *, effect_key=None,
                    source_agent_id="system", now=None) -> dict:
    """After ``request_rework`` or ``submit_verdict`` commits.

    Wakes only when a new round is actually queued and the route is not
    the App seat outbox. ``rework_pending`` alone does not wake.
    """
    if not isinstance(before, dict) or not isinstance(after, dict):
        return _skip("bad_task")
    target = after.get("assignee_id")
    if _is_app(after):
        return _skip("seat_outbox", target_agent_id=target)
    opened, round_no = _round_opened(before, after)
    if not opened:
        return _skip("flag_only", target_agent_id=target)
    return _ingest(
        engine,
        task_id=after.get("task_id"),
        target_agent_id=target,
        kind="rework",
        round_no=round_no,
        source_agent_id=source_agent_id,
        effect_key=effect_key,
        payload=_task_payload(after),
        now=now,
    )


def on_message_committed(engine, message, *, now=None) -> list:
    """After ``post_message`` commits. Do not call this for inbound webhooks."""
    if not isinstance(message, dict):
        return [_skip("bad_message")]
    try:
        results = engine.ingest_channel_message(
            message_id=message.get("message_id"),
            channel_id=message.get("channel_id"),
            sender_id=message.get("sender_id"),
            text=message.get("text") if isinstance(message.get("text"), str) else "",
            source=message.get("source"),
            forward_of=message.get("forward_of"),
            now=now,
        )
    except WakeError as exc:
        return [_skip("wake_error", error=type(exc).__name__)]
    except Exception as exc:
        return [_skip("wake_error", error=type(exc).__name__)]
    return [_engine_view(item) for item in results]


def pin_core_sources(root: str) -> list:
    """Confirm the named symbols still exist. Reads text only. Does not import."""
    missing = []
    for row in CALL_SITES:
        path = os.path.join(root, row["file"])
        try:
            with open(path, encoding="utf-8") as handle:
                text = handle.read()
        except OSError:
            missing.append(row["site"] + ":unreadable")
            continue
        if row["symbol"] not in text:
            missing.append(row["site"] + ":symbol")
        marker = row.get("marker")
        if marker and marker not in text:
            missing.append(row["site"] + ":marker")
    if missing:
        raise ContractError("core pins drifted: " + ", ".join(missing))
    return [row["site"] for row in CALL_SITES]


def superseded_rework_hook() -> dict:
    """The reused engine hook, kept so the correction stays explicit."""
    for row in PLATFORM_HOOKS:
        if row["site"] == "Store.request_rework":
            return dict(row)
    raise ContractError("reused engine is missing the request_rework hook")


def _ingest(engine, **kwargs) -> dict:
    target = kwargs.get("target_agent_id")
    try:
        result = engine.ingest_task(**kwargs)
    except WakeError as exc:
        return _skip("wake_error", error=type(exc).__name__, target_agent_id=target)
    except Exception as exc:
        return _skip("wake_error", error=type(exc).__name__, target_agent_id=target)
    return _engine_view(result)


def _engine_view(result) -> dict:
    if not isinstance(result, dict):
        return _skip("wake_error", error="bad_result")
    accepted = bool(result.get("accepted"))
    return {
        "accepted": accepted,
        "duplicate": bool(result.get("duplicate")),
        "reason": result.get("reason") or ("accepted" if accepted else "rejected"),
        "event_id": result.get("event_id"),
        "state": result.get("state"),
        "target_agent_id": result.get("target_agent_id"),
        "posted": False,
    }


def _skip(reason, **extra) -> dict:
    view = {
        "accepted": False,
        "duplicate": False,
        "reason": reason,
        "event_id": None,
        "state": None,
        "target_agent_id": None,
        "posted": False,
    }
    view.update(extra)
    return view


def _is_app(task) -> bool:
    return task.get("dispatch_route") == APP_ROUTE


def _round_opened(before, after):
    if after.get("state") != "queued":
        return False, None
    try:
        before_round = int(before.get("round"))
        after_round = int(after.get("round"))
    except (TypeError, ValueError):
        return False, None
    if isinstance(before.get("round"), bool) or isinstance(after.get("round"), bool):
        return False, None
    if after_round <= before_round or after_round < 1:
        return False, None
    return True, after_round


def _task_payload(task) -> dict:
    payload = {}
    for key in ("title", "project_id", "dispatch_route", "kind"):
        value = task.get(key)
        if isinstance(value, str) and value:
            payload[key] = value[:200]
    if isinstance(task.get("round"), int) and not isinstance(task.get("round"), bool):
        payload["round"] = task["round"]
    return payload


def _compensate_one(engine, item, *, now):
    if not isinstance(item, dict):
        return _skip("bad_snapshot")
    op = item.get("op")
    kwargs = _compensate_kwargs(item, now)
    if op == "task":
        return on_task_committed(
            engine, item.get("task"), inserted=bool(item.get("inserted")), **kwargs)
    if op == "review":
        return on_review_committed(
            engine, item.get("review"), inserted=bool(item.get("inserted")), **kwargs)
    if op == "round":
        return on_round_opened(engine, item.get("before"), item.get("after"), **kwargs)
    if op == "message":
        rows = on_message_committed(engine, item.get("message"), now=kwargs.get("now"))
        return {
            "accepted": any(row.get("accepted") for row in rows),
            "duplicate": any(row.get("duplicate") for row in rows),
            "reason": "message",
            "results": rows,
            "posted": False,
        }
    return _skip("bad_snapshot")


def _compensate_kwargs(item, now):
    kwargs = {}
    if "effect_key" in item:
        kwargs["effect_key"] = item["effect_key"]
    if "source_agent_id" in item:
        kwargs["source_agent_id"] = item["source_agent_id"]
    if now is not None:
        kwargs["now"] = now
    elif item.get("now") is not None:
        kwargs["now"] = item["now"]
    return kwargs


def _site(site: str) -> dict:
    for row in CALL_SITES:
        if row["site"] == site:
            return row
    raise ContractError(f"unknown site {site}")


def _module_imports_no_platform() -> None:
    """Import-time guard so a later edit cannot pull the platform in."""
    path = __file__
    with open(path, encoding="utf-8") as handle:
        tree = ast.parse(handle.read(), filename=path)
    banned = ("v5_platform", "v5_seats", "urllib", "requests", "http.client")
    for node in ast.walk(tree):
        if isinstance(node, ast.Import):
            names = [alias.name for alias in node.names]
        elif isinstance(node, ast.ImportFrom):
            names = [node.module or ""]
        else:
            continue
        for name in names:
            if name.split(".")[0] in banned or name in banned:
                raise ContractError(f"wake_call_contract must not import {name}")


_module_imports_no_platform()
