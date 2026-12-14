"""Read-only supervision event stream (SSE).

The task state machine is not on this path. Subscribers tail rows the
existing tools already wrote. A failed push is counted and logged, then
the generator stops; it never writes tasks, leases, or events.

Contract: docs/SUPERVISION_EVENT_STREAM.md (App task ec9933ac).
"""
import json
import logging
import select
import socket
import threading
import time

_log = logging.getLogger("wherevercode.supervision_stream")

PATH = "/api/open/v1/supervision/events"
VERSION = 1
POLL_SECONDS = 0.25
HEARTBEAT_SECONDS = 15.0
INT64_MAX = 2 ** 63 - 1

# task_events.kind -> slim change type. Anything else is skipped so the
# stream stays limited to the sources named in the task.
TASK_KINDS = {
    "claimed": "task.claimed",
    "progress": "task.progress",
    "submitted": "task.submitted",
    "verdict": "task.verdict",
    "lease_expired": "task.requeued",
    "requeued": "task.requeued",
}
# Frames that can move executing_count / stalled_count. A poll may see
# the count rise and fall before it samples, so these still force one
# counts frame.
COUNT_TYPES = {"task.claimed", "task.submitted", "task.verdict", "task.requeued"}

_stats_lock = threading.Lock()
WRITE_FAILURES = 0
READ_FAILURES = 0

_stream_cond = threading.Condition()
_stream_epoch = 0

DETAIL_SUMMARY_MAX_CHARS = 240
RECENT_FEED_LIMIT = 40


def notify_stream():
    """Wake live supervision stream subscribers immediately after a write."""
    global _stream_epoch
    with _stream_cond:
        _stream_epoch += 1
        _stream_cond.notify_all()


def _current_stream_epoch():
    with _stream_cond:
        return _stream_epoch


def _client_left_now(handler):
    """Non-blocking hangup check on the subscriber socket."""
    try:
        readable, _, _ = select.select([handler.connection], [], [], 0)
    except (OSError, ValueError):
        return True
    if not readable:
        return False
    try:
        peeked = handler.connection.recv(1, socket.MSG_PEEK)
    except (BlockingIOError, InterruptedError):
        return False
    except OSError as exc:
        _log.warning("supervision stream peek failed: %s", type(exc).__name__)
        return True
    return peeked == b""


def _wait_for_change_or_leave(handler, seen_epoch):
    """Wait until notify_stream() fires, POLL_SECONDS elapses, or client leaves."""
    if _client_left_now(handler):
        return True
    timeout = max(0.01, float(POLL_SECONDS))
    with _stream_cond:
        if _stream_epoch == seen_epoch:
            _stream_cond.wait(timeout=timeout)
    return _client_left_now(handler)


def note_write_failure():
    global WRITE_FAILURES
    with _stats_lock:
        WRITE_FAILURES += 1
    _log.warning("supervision stream write failed")


def note_read_failure(exc):
    global READ_FAILURES
    with _stats_lock:
        READ_FAILURES += 1
    _log.warning("supervision stream read failed: %s", type(exc).__name__)


def _client_left(handler):
    """True when the subscriber has hung up. Wait one poll interval otherwise."""
    try:
        readable, _, _ = select.select([handler.connection], [], [], POLL_SECONDS)
    except (OSError, ValueError):
        return True
    if not readable:
        return False
    try:
        peeked = handler.connection.recv(1, socket.MSG_PEEK)
    except (BlockingIOError, InterruptedError):
        return False
    except OSError as exc:
        _log.warning("supervision stream peek failed: %s", type(exc).__name__)
        return True
    return peeked == b""


def slim_task_event(row):
    """id + change type only. Event text stays in the snapshot tool."""
    if not isinstance(row, dict):
        return None
    change = TASK_KINDS.get(row.get("kind"))
    if change is None:
        return None
    try:
        seq = int(row["seq"])
    except (KeyError, TypeError, ValueError):
        return None
    subject = row.get("task_id")
    if not isinstance(subject, str) or not subject:
        return None
    return {"v": VERSION, "type": change, "seq": seq, "subject_id": subject}


def _clean_summary(text, limit=DETAIL_SUMMARY_MAX_CHARS):
    if not isinstance(text, str):
        return ""
    one_line = " ".join(text.replace("\r", " ").replace("\n", " ").split())
    if len(one_line) <= limit:
        return one_line
    return one_line[:limit - 1] + "…"


_TASK_KIND_LABELS = {
    "claimed": "已领取任务",
    "progress": "汇报进度",
    "submitted": "已提交交付",
    "verdict": "已出审查结论",
    "lease_expired": "租约过期重排",
    "requeued": "已重排入队",
}


def rich_task_event(row):
    """Detail=1 task event frame with actor and bounded summary."""
    slim = slim_task_event(row)
    if slim is None:
        return None
    payload = dict(slim)
    payload["task_id"] = slim["subject_id"]
    at = row.get("at")
    if isinstance(at, (int, float)) and not isinstance(at, bool):
        payload["at"] = at
    actor_id = row.get("actor_id")
    if isinstance(actor_id, str) and actor_id.strip():
        payload["agent_id"] = actor_id.strip()
    who = row.get("who")
    if isinstance(who, str) and who.strip():
        payload["agent_name"] = who.strip()
    text = _clean_summary(row.get("text") or "")
    kind = row.get("kind") or ""
    payload["summary"] = text if text else _TASK_KIND_LABELS.get(kind, kind)
    return payload


def format_tool_event(row, task_cursor):
    """Detail=1 tool.call frame from a seat_tool_events row."""
    if not isinstance(row, dict):
        return None
    try:
        tool_seq = int(row["seq"])
    except (KeyError, TypeError, ValueError):
        return None
    agent_id = row.get("agent_id")
    tool_name = row.get("tool_name")
    if not isinstance(agent_id, str) or not agent_id:
        return None
    if not isinstance(tool_name, str) or not tool_name:
        return None
    payload = {
        "v": VERSION,
        "type": "tool.call",
        "seq": task_cursor,
        "tool_seq": tool_seq,
        "subject_id": agent_id,
        "agent_id": agent_id,
        "tool_name": tool_name,
    }
    agent_name = row.get("agent_name")
    if isinstance(agent_name, str) and agent_name.strip():
        payload["agent_name"] = agent_name.strip()
    task_id = row.get("task_id")
    if isinstance(task_id, str) and task_id.strip():
        payload["task_id"] = task_id.strip()
    at = row.get("at")
    if isinstance(at, (int, float)) and not isinstance(at, bool):
        payload["at"] = at
    summary = _clean_summary(row.get("summary") or "")
    payload["summary"] = summary if summary else f"调用工具 {tool_name}"
    return payload


def parse_bool_flag(raw):
    if raw is None or not isinstance(raw, str):
        return False
    return raw.strip().lower() in ("1", "true", "yes", "live", "on")


def parse_cursor(raw):
    """Return an int cursor, or None when the field is absent.

    Raises ValueError on a present but illegal value.
    """
    if raw is None:
        return None
    if isinstance(raw, bool) or not isinstance(raw, str):
        raise ValueError("cursor")
    text = raw.strip()
    if text == "":
        return None
    if not text.isdigit():
        raise ValueError("cursor")
    value = int(text)
    if value > INT64_MAX:
        raise ValueError("cursor")
    return value


def format_frame(event_id, name, payload):
    body = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
    if "\n" in body or "\r" in body:
        raise ValueError("sse data must be one line")
    return ("id: %s\nevent: %s\ndata: %s\n\n" % (event_id, name, body)).encode("utf-8")


def write_chunk(handler, payload):
    """One HTTP chunk. A broken client increments WRITE_FAILURES and raises."""
    packet = b"%X\r\n%s\r\n" % (len(payload), payload)
    try:
        handler.connection.sendall(packet)
    except Exception:
        note_write_failure()
        raise


def end_chunks(handler):
    try:
        handler.wfile.write(b"0\r\n\r\n")
        handler.wfile.flush()
    except Exception:
        note_write_failure()


def presence_marks(store, rows):
    """agent_id -> latest presence stamp, or None when nothing is stored.

    Same three clocks as the supervision card: seat last_seen, session
    last_action_at, instance last_seen. The value is not sent on the wire.
    """
    ids = [row["id"] for row in rows if isinstance(row, dict) and row.get("id")]
    session = store.session_presence_map(ids) if ids else {}
    instances = store.seat_instances_for(ids) if ids else []
    inst_max = {}
    for item in instances:
        aid = item.get("agent_id")
        seen = item.get("last_seen")
        if not isinstance(seen, (int, float)) or isinstance(seen, bool):
            continue
        prev = inst_max.get(aid)
        if prev is None or seen > prev:
            inst_max[aid] = seen
    marks = {}
    for row in rows:
        if not isinstance(row, dict) or not row.get("id"):
            continue
        aid = row["id"]
        candidates = []
        seen = row.get("last_seen")
        if isinstance(seen, (int, float)) and not isinstance(seen, bool):
            candidates.append(seen)
        action = (session.get(aid) or {}).get("last_action_at")
        if isinstance(action, (int, float)) and not isinstance(action, bool):
            candidates.append(action)
        if aid in inst_max:
            candidates.append(inst_max[aid])
        marks[aid] = max(candidates) if candidates else None
    return marks


def count_pair(store, rows, task_visible):
    if not rows:
        return (0, 0)
    activity = store.supervision_activity_counts(rows, task_visible=task_visible)
    return (int(activity.get("executing_count") or 0),
            int(activity.get("stalled_count") or 0))


def watch_scope(store, agent, project_id):
    """Return events_after, roster rows, task_visible, allowed.

    allowed is false when a coordinator names a project outside its
    grants. The caller still sends the snapshot the tool built (it
    already says authorized false) and then stays quiet.
    """
    agent_id = agent["id"]
    if "owner" in (agent.get("scopes") or []):
        def events_after(after_seq, limit=100):
            projects = [project_id] if project_id else None
            return store.events_after(after_seq, limit, projects)

        rows = store.list_agents()
        if project_id is None:
            visible = None
        else:
            def visible(task, project=project_id):
                return task.get("project_id") == project
            roster = store.project_roster_ids(project_id)
            roster.add(agent_id)
            rows = [row for row in rows if row["id"] in roster]
        return events_after, rows, visible, True

    if project_id is not None:
        project_id = store.resolve_coordinator_project(agent_id, project_id)
        if project_id is None:
            def events_after(after_seq, limit=100):
                return []
            return events_after, [], None, False

    def events_after(after_seq, limit=100):
        return store.coordinator_events_after(
            agent_id, project_id, after_seq, limit)

    scope_tasks = store.coordinator_visible_tasks(agent_id, project_id)
    channels = store.coordinator_scope_channels(
        agent_id, scope_tasks, project_id=project_id)
    member_ids = {agent_id}
    for channel_id in channels:
        member_ids.update(store.channel_member_ids(channel_id))
    for task in scope_tasks:
        if task.get("assignee_id"):
            member_ids.add(task["assignee_id"])
        if task.get("reviewer_id"):
            member_ids.add(task["reviewer_id"])
    rows = [row for row in store.list_agents() if row["id"] in member_ids]

    def visible(task, caller=agent_id):
        return store.coordinator_task_visible(caller, task)

    return events_after, rows, visible, True


def _query_one(parsed, name):
    values = parse_qs_values(parsed, name)
    if not values:
        return None
    if len(values) != 1:
        raise ValueError(name)
    return values[0]


def parse_qs_values(parsed, name):
    from urllib.parse import parse_qs
    return parse_qs(parsed.query, keep_blank_values=True).get(name, [])


def _reject(handler, status, code, message):
    handler._send_json(status, {"ok": False, "error": code, "message": message})


def handle_get(handler, service, store, parsed):
    """GET /api/open/v1/supervision/events. Blocks until the client leaves."""
    auth = handler.headers.get("Authorization") or ""
    token = auth[len("Bearer "):].strip() if auth.startswith("Bearer ") else ""
    if not token:
        _reject(handler, 401, "need_token", "需要先提供令牌")
        return
    try:
        agent = store.authenticate(token)
    except Exception as exc:
        code = getattr(exc, "code", None) or "invalid_token"
        message = getattr(exc, "message", None) or "令牌无效或已失效"
        _reject(handler, 401, code, message)
        return
    scopes = agent.get("scopes") or []
    if "owner" not in scopes and "coordinator" not in scopes:
        _reject(handler, 403, "supervision_forbidden",
                "监督事件流只对项目负责人或 coordinator 开放")
        return
    try:
        query_cursor = parse_cursor(_query_one(parsed, "after_seq"))
        header_cursor = parse_cursor(handler.headers.get("Last-Event-ID"))
        tool_cursor_arg = parse_cursor(_query_one(parsed, "after_tool_seq"))
        project_id = _query_one(parsed, "project_id")
        detail = parse_bool_flag(_query_one(parsed, "detail"))
    except ValueError:
        _reject(handler, 400, "invalid_cursor", "续页游标无效")
        return
    if project_id == "":
        project_id = None
    if project_id is not None and (len(project_id) > 120 or "\n" in project_id
                                   or "\r" in project_id):
        _reject(handler, 400, "invalid_project", "project_id 无效")
        return
    if header_cursor is not None and query_cursor is not None \
            and header_cursor != query_cursor:
        _reject(handler, 400, "cursor_conflict",
                "Last-Event-ID 与 after_seq 不一致")
        return
    resume = header_cursor if header_cursor is not None else query_cursor
    after_seq = 0 if resume is None else resume
    try:
        snapshot = service._dispatch(agent, "supervision_snapshot", {
            "after_seq": after_seq,
            **({"project_id": project_id} if project_id else {}),
        })
    except Exception as exc:
        code = getattr(exc, "code", None) or "snapshot_failed"
        _log.warning("supervision stream snapshot failed: %s", code)
        _reject(handler, getattr(exc, "http_status", None) or 500,
                code, "监督快照失败，事件流没有打开")
        return
    if not isinstance(snapshot, dict):
        _reject(handler, 500, "snapshot_failed", "监督快照失败，事件流没有打开")
        return
    try:
        handler.connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
    except Exception:
        pass
    try:
        handler.send_response(200)
        handler.send_header("Content-Type", "text/event-stream; charset=utf-8")
        handler.send_header("Cache-Control", "no-cache")
        handler.send_header("Connection", "keep-alive")
        handler.send_header("X-Accel-Buffering", "no")
        handler.send_header("Transfer-Encoding", "chunked")
        handler.end_headers()
        _pump(handler, store, agent, project_id, snapshot, after_seq,
              detail=detail, requested_tool_after=tool_cursor_arg)
    except Exception:
        _log.warning("supervision stream closed")
    finally:
        handler.close_connection = True


def _closed_store(exc):
    text = str(exc).lower()
    return "closed database" in text or "cannot operate on a closed database" in text


def _emit_task_events(handler, batch, cursor, detail=False):
    """Return (cursor, count_relevant).

    count_relevant is true when a claimed/submitted/verdict/requeued
    frame was sent. The net executing count can return to its old
    value inside one poll (claim then submit); the client still needs
    one counts frame so it refetches.
    """
    relevant = False
    for row in batch:
        try:
            seq = int(row["seq"])
        except (KeyError, TypeError, ValueError):
            continue
        if seq <= cursor:
            continue
        cursor = seq
        item = rich_task_event(row) if detail else slim_task_event(row)
        if item is None:
            continue
        if item["type"] in COUNT_TYPES:
            relevant = True
        write_chunk(handler, format_frame(item["seq"], item["type"], item))
    return cursor, relevant


def _emit_tool_events(handler, batch, task_cursor, tool_cursor):
    """Emit detail=1 tool.call frames and return updated tool_cursor."""
    for row in batch:
        try:
            tseq = int(row["seq"])
        except (KeyError, TypeError, ValueError):
            continue
        if tseq <= tool_cursor:
            continue
        tool_cursor = tseq
        item = format_tool_event(row, task_cursor)
        if item is None:
            continue
        write_chunk(handler, format_frame(task_cursor, item["type"], item))
    return tool_cursor


def _build_recent_stream_events(store, snapshot, rows, project_id, allowed,
                                requested_tool_after=None):
    """Collect initial recent task+tool stream events for detail=1 snapshot."""
    if not allowed:
        return [], 0
    feed = []
    snap_events = snapshot.get("events") if isinstance(snapshot, dict) else None
    if isinstance(snap_events, list):
        for row in snap_events:
            item = rich_task_event(row)
            if item is not None:
                feed.append(item)
    visible_ids = [r["id"] for r in rows if isinstance(r, dict) and r.get("id")]
    projects = [project_id] if project_id else None
    tool_cursor = 0
    if hasattr(store, "recent_tool_events") and visible_ids:
        if requested_tool_after is not None and hasattr(store, "tool_events_after"):
            trows = store.tool_events_after(
                requested_tool_after, limit=RECENT_FEED_LIMIT,
                agent_ids=visible_ids, project_ids=projects)
            tool_cursor = requested_tool_after
        else:
            trows = store.recent_tool_events(
                limit=RECENT_FEED_LIMIT, agent_ids=visible_ids,
                project_ids=projects)
        for row in trows:
            try:
                tseq = int(row["seq"])
                if tseq > tool_cursor:
                    tool_cursor = tseq
            except (KeyError, TypeError, ValueError):
                pass
            item = format_tool_event(row, _seq_of(snapshot, 0))
            if item is not None:
                feed.append(item)
    feed.sort(key=lambda x: (float(x.get("at") or 0.0),
                             int(x.get("seq") or 0),
                             int(x.get("tool_seq") or 0)))
    if len(feed) > RECENT_FEED_LIMIT:
        feed = feed[-RECENT_FEED_LIMIT:]
    return feed, tool_cursor


def _seq_of(snapshot, fallback):
    raw = snapshot.get("next_after_seq")
    if isinstance(raw, bool) or not isinstance(raw, int):
        return fallback
    if raw < 0:
        return fallback
    return raw


def _pump(handler, store, agent, project_id, snapshot, requested_after,
          detail=False, requested_tool_after=None):
    cursor = _seq_of(snapshot, requested_after)
    try:
        events_after, rows, visible, allowed = watch_scope(store, agent, project_id)
    except Exception as exc:
        note_read_failure(exc)
        events_after, rows, visible, allowed = (lambda *a, **k: []), [], None, False
    if not allowed:
        rows = []
    tool_cursor = requested_tool_after or 0
    frame = {"v": VERSION, "type": "snapshot", "seq": cursor, "snapshot": snapshot}
    if detail:
        recent_feed, init_tool_cursor = _build_recent_stream_events(
            store, snapshot, rows, project_id, allowed,
            requested_tool_after=requested_tool_after)
        tool_cursor = max(tool_cursor, init_tool_cursor)
        frame["detail"] = True
        frame["next_after_tool_seq"] = tool_cursor
        frame["recent_stream_events"] = recent_feed
    write_chunk(handler, format_frame(cursor, "snapshot", frame))
    presence = presence_marks(store, rows)
    activity = snapshot.get("activity") if isinstance(snapshot.get("activity"), dict) else {}
    if "executing_count" in activity or "stalled_count" in activity:
        counts = (int(activity.get("executing_count") or 0),
                  int(activity.get("stalled_count") or 0))
    else:
        counts = count_pair(store, rows, visible) if allowed else (0, 0)
    subject = project_id or "*"
    last_beat = time.monotonic()
    pending_count_relevant = False
    while True:
        seen_epoch = _current_stream_epoch()
        try:
            events_after, rows, visible, allowed = watch_scope(store, agent, project_id)
            batch = events_after(cursor, 100) if allowed else []
        except Exception as exc:
            if _closed_store(exc):
                return
            note_read_failure(exc)
            if _wait_for_change_or_leave(handler, seen_epoch):
                return
            continue
        if not allowed:
            rows = []
        cursor, count_relevant = _emit_task_events(
            handler, batch, cursor, detail=detail)
        pending_count_relevant = pending_count_relevant or count_relevant
        tool_batch = []
        if detail and allowed and rows and hasattr(store, "tool_events_after"):
            try:
                visible_ids = [r["id"] for r in rows if isinstance(r, dict) and r.get("id")]
                projects = [project_id] if project_id else None
                tool_batch = store.tool_events_after(
                    tool_cursor, limit=100, agent_ids=visible_ids,
                    project_ids=projects)
            except Exception as exc:
                if _closed_store(exc):
                    return
                note_read_failure(exc)
                tool_batch = []
            if tool_batch:
                tool_cursor = _emit_tool_events(
                    handler, tool_batch, cursor, tool_cursor)
        if allowed and rows:
            try:
                new_presence = presence_marks(store, rows)
                new_counts = count_pair(store, rows, visible)
            except Exception as exc:
                if _closed_store(exc):
                    return
                note_read_failure(exc)
                if _wait_for_change_or_leave(handler, seen_epoch):
                    return
                continue
            presence_changed = any(
                presence.get(aid) != mark for aid, mark in new_presence.items())
            if presence_changed or new_counts != counts:
                # A task row may have committed after the read above.
                # Send it before the signal that tells the client to refetch.
                try:
                    extra = events_after(cursor, 100)
                except Exception as exc:
                    if _closed_store(exc):
                        return
                    note_read_failure(exc)
                    if _wait_for_change_or_leave(handler, seen_epoch):
                        return
                    continue
                if extra:
                    before = cursor
                    cursor, more = _emit_task_events(
                        handler, extra, cursor, detail=detail)
                    pending_count_relevant = pending_count_relevant or more
                    if cursor != before:
                        continue
            for aid, mark in new_presence.items():
                if presence.get(aid) == mark:
                    continue
                payload = {"v": VERSION, "type": "seat.presence",
                           "seq": cursor, "subject_id": aid}
                write_chunk(handler, format_frame(cursor, "seat.presence", payload))
            presence = new_presence
            if pending_count_relevant or new_counts != counts:
                payload = {"v": VERSION, "type": "supervision.counts",
                           "seq": cursor, "subject_id": subject}
                write_chunk(handler, format_frame(
                    cursor, "supervision.counts", payload))
                counts = new_counts
                pending_count_relevant = False
        now = time.monotonic()
        if now - last_beat >= HEARTBEAT_SECONDS:
            payload = {"v": VERSION, "type": "heartbeat", "seq": cursor}
            write_chunk(handler, format_frame(cursor, "heartbeat", payload))
            last_beat = now
        if len(batch) < 100 and len(tool_batch) < 100 \
                and _wait_for_change_or_leave(handler, seen_epoch):
            return
