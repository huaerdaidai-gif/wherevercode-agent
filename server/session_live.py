"""Session-live storage: seat-published frames + queued remote inputs.

The App polls ``session_live_snapshot`` / sends ``session_live_input``
(owner/coordinator tools in platform).  A seat publishes text frames
for its own current session with ``session_live_publish`` and drains
queued inputs with ``session_live_poll_inputs`` /
``session_live_ack_input`` (agent tools, worker_full profile).  This
module owns only its three tables; it never writes task state.

Bounds: one current session per seat, the latest 200 frames of that
session, frame text at most 2000 chars, instruction text at most 2000
chars.  Inputs are idempotent per (caller, idempotency_key): the same
key with the same content replays the original receipt, the same key
with different content is a conflict.
"""
import hashlib
import json
import math

SCHEMA = """
CREATE TABLE IF NOT EXISTS session_live_sessions (
  agent_id TEXT PRIMARY KEY,
  session_id TEXT NOT NULL,
  title TEXT,
  state TEXT NOT NULL DEFAULT 'running',
  started_at REAL NOT NULL,
  last_frame_at REAL NOT NULL,
  last_seq INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS session_live_frames (
  agent_id TEXT NOT NULL,
  session_id TEXT NOT NULL,
  seq INTEGER NOT NULL,
  kind TEXT NOT NULL DEFAULT 'text',
  text TEXT NOT NULL,
  source TEXT NOT NULL DEFAULT 'seat',
  at REAL NOT NULL,
  PRIMARY KEY (agent_id, session_id, seq));
CREATE TABLE IF NOT EXISTS session_live_inputs (
  input_id TEXT PRIMARY KEY,
  agent_id TEXT NOT NULL,
  session_id TEXT,
  kind TEXT NOT NULL,
  payload_json TEXT NOT NULL,
  status TEXT NOT NULL DEFAULT 'queued',
  created_by TEXT NOT NULL,
  idempotency_key TEXT,
  content_hash TEXT NOT NULL,
  created_at REAL NOT NULL,
  delivered_at REAL,
  acked_at REAL);
CREATE UNIQUE INDEX IF NOT EXISTS idx_session_live_inputs_idem
  ON session_live_inputs(created_by, idempotency_key)
  WHERE idempotency_key IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_session_live_inputs_agent
  ON session_live_inputs(agent_id, status, created_at);
"""

MAX_FRAME_TEXT = 2000
MAX_FRAMES_KEPT = 200
INPUT_KINDS = ("instruction", "tap", "key")


class SessionLiveError(Exception):
    def __init__(self, message, http_status=400, code="session_live_error"):
        super().__init__(message)
        self.message = message
        self.http_status = http_status
        self.code = code


def _args_dict(args, allowed):
    if not isinstance(args, dict):
        raise SessionLiveError("参数必须是对象")
    unknown = sorted(set(args) - set(allowed))
    if unknown:
        raise SessionLiveError(
            "未知参数：" + "、".join(str(k) for k in unknown),
            400, "unknown_parameter")
    return args


def _clean_str(value, field, max_len, required=False):
    if value is None:
        if required:
            raise SessionLiveError(f"{field} 不能为空")
        return None
    if not isinstance(value, str):
        raise SessionLiveError(f"{field} 无效")
    value = value.strip()
    if required and not value:
        raise SessionLiveError(f"{field} 不能为空")
    if len(value) > max_len:
        raise SessionLiveError(f"{field} 过长（最多 {max_len} 字）")
    return value or None


def _clean_int(value, field, minimum=None):
    if isinstance(value, bool) or not isinstance(value, int):
        raise SessionLiveError(f"{field} 必须是整数")
    if minimum is not None and value < minimum:
        raise SessionLiveError(f"{field} 不能小于 {minimum}")
    return value


def publish(conn, agent_id, args, now):
    """Store one frame for the caller's own current session."""
    a = _args_dict(args, ("session_id", "seq", "kind", "text",
                          "title", "state", "source"))
    session_id = _clean_str(a.get("session_id"), "session_id", 120, True)
    seq = _clean_int(a.get("seq"), "seq", 0)
    kind = _clean_str(a.get("kind"), "kind", 40) or "text"
    text = a.get("text")
    if not isinstance(text, str):
        raise SessionLiveError("text 必须是字符串")
    if len(text) > MAX_FRAME_TEXT:
        raise SessionLiveError(f"text 过长（最多 {MAX_FRAME_TEXT} 字）")
    title = _clean_str(a.get("title"), "title", 200)
    state = _clean_str(a.get("state"), "state", 40) or "running"
    source = _clean_str(a.get("source"), "source", 40) or "seat"

    current = conn.execute(
        "SELECT * FROM session_live_sessions WHERE agent_id=?",
        (agent_id,)).fetchone()
    if current is not None and current["session_id"] == session_id:
        if seq <= current["last_seq"]:
            old = conn.execute(
                "SELECT kind, text, source FROM session_live_frames"
                " WHERE agent_id=? AND session_id=? AND seq=?",
                (agent_id, session_id, seq)).fetchone()
            if (old is not None and old["kind"] == kind
                    and old["text"] == text and old["source"] == source):
                return {"ok": True, "agent_id": agent_id,
                        "session_id": session_id, "seq": seq,
                        "last_seq": current["last_seq"], "replayed": True}
            raise SessionLiveError(
                "seq 已被不同内容占用或已回退", 409, "session_live_seq_conflict")
        started_at = current["started_at"]
        title = title if title is not None else current["title"]
    else:
        # A new session replaces the old one; its frames go with it so
        # a snapshot never mixes two sessions of the same seat.
        conn.execute(
            "DELETE FROM session_live_frames WHERE agent_id=?", (agent_id,))
        started_at = now
    conn.execute(
        "INSERT INTO session_live_frames"
        " (agent_id, session_id, seq, kind, text, source, at)"
        " VALUES (?,?,?,?,?,?,?)",
        (agent_id, session_id, seq, kind, text, source, now))
    conn.execute(
        "INSERT INTO session_live_sessions"
        " (agent_id, session_id, title, state, started_at,"
        "  last_frame_at, last_seq) VALUES (?,?,?,?,?,?,?)"
        " ON CONFLICT(agent_id) DO UPDATE SET session_id=excluded.session_id,"
        " title=excluded.title, state=excluded.state,"
        " started_at=excluded.started_at,"
        " last_frame_at=excluded.last_frame_at, last_seq=excluded.last_seq",
        (agent_id, session_id, title, state, started_at, now, seq))
    conn.execute(
        "DELETE FROM session_live_frames WHERE agent_id=? AND session_id=?"
        " AND seq NOT IN (SELECT seq FROM session_live_frames"
        "  WHERE agent_id=? AND session_id=? ORDER BY seq DESC LIMIT ?)",
        (agent_id, session_id, agent_id, session_id, MAX_FRAMES_KEPT))
    return {"ok": True, "agent_id": agent_id, "session_id": session_id,
            "seq": seq, "last_seq": seq, "replayed": False}


def snapshot(conn, agent_id, after_seq, limit, now, activity):
    """Contract shape the App parses (Android SessionLiveJson / iOS
    SessionLiveSnapshot.parse).  Without after_seq the latest ``limit``
    frames come back; with it, the next frames after the cursor."""
    if after_seq is not None:
        after_seq = _clean_int(after_seq, "after_seq", 0)
    if limit is None:
        limit = 50
    limit = max(1, min(_clean_int(limit, "limit"), 100))
    row = conn.execute(
        "SELECT * FROM session_live_sessions WHERE agent_id=?",
        (agent_id,)).fetchone()
    session = None
    frames = []
    if row is not None:
        session = {"session_id": row["session_id"], "title": row["title"],
                   "state": row["state"], "started_at": row["started_at"],
                   "last_frame_at": row["last_frame_at"],
                   "last_seq": row["last_seq"]}
        if after_seq is None:
            rows = conn.execute(
                "SELECT seq, kind, text, source, at FROM session_live_frames"
                " WHERE agent_id=? AND session_id=?"
                " ORDER BY seq DESC LIMIT ?",
                (agent_id, row["session_id"], limit)).fetchall()
            rows = list(reversed(rows))
        else:
            rows = conn.execute(
                "SELECT seq, kind, text, source, at FROM session_live_frames"
                " WHERE agent_id=? AND session_id=? AND seq>?"
                " ORDER BY seq LIMIT ?",
                (agent_id, row["session_id"], after_seq, limit)).fetchall()
        frames = [{"seq": r["seq"], "kind": r["kind"], "text": r["text"],
                   "at": r["at"], "source": r["source"]} for r in rows]
    if frames:
        next_after_seq = frames[-1]["seq"]
    elif after_seq is not None:
        next_after_seq = after_seq
    elif session is not None:
        next_after_seq = session["last_seq"]
    else:
        next_after_seq = None
    inputs = [
        {"input_id": r["input_id"], "kind": r["kind"],
         "status": r["status"], "created_at": r["created_at"],
         "delivered_at": r["delivered_at"], "acked_at": r["acked_at"]}
        for r in conn.execute(
            "SELECT input_id, kind, status, created_at, delivered_at,"
            " acked_at FROM session_live_inputs WHERE agent_id=?"
            " ORDER BY created_at DESC, input_id DESC LIMIT 20",
            (agent_id,)).fetchall()]
    return {"ok": True, "agent_id": agent_id, "session": session,
            "frames": frames, "next_after_seq": next_after_seq,
            "inputs": inputs, "activity": activity, "as_of": now}


def create_input(conn, caller_id, args, now, input_id):
    """Queue one remote input for a seat; returns the App receipt."""
    a = _args_dict(args, ("agent_id", "kind", "text", "x", "y", "key",
                          "session_id", "idempotency_key"))
    agent_id = _clean_str(a.get("agent_id"), "agent_id", 120, True)
    kind = _clean_str(a.get("kind"), "kind", 20, True)
    if kind not in INPUT_KINDS:
        raise SessionLiveError("kind 只能是 instruction、tap 或 key")
    payload = {}
    if kind == "instruction":
        payload["text"] = _clean_str(a.get("text"), "text", 2000, True)
    elif kind == "tap":
        for axis in ("x", "y"):
            value = a.get(axis)
            if (isinstance(value, bool)
                    or not isinstance(value, (int, float))
                    or not math.isfinite(value)
                    or not 0.0 <= float(value) <= 1.0):
                raise SessionLiveError(f"{axis} 必须是 0..1 的归一化坐标")
            payload[axis] = float(value)
    else:
        payload["key"] = _clean_str(a.get("key"), "key", 40, True)
    session_id = _clean_str(a.get("session_id"), "session_id", 120)
    if session_id is not None:
        current = conn.execute(
            "SELECT session_id FROM session_live_sessions WHERE agent_id=?",
            (agent_id,)).fetchone()
        if current is None or current["session_id"] != session_id:
            raise SessionLiveError(
                "session_id 与该席位当前会话不一致，输入未下发",
                409, "session_live_session_mismatch")
    idem = _clean_str(a.get("idempotency_key"), "idempotency_key", 120)
    content = {"agent_id": agent_id, "kind": kind, "payload": payload,
               "session_id": session_id}
    digest = hashlib.sha256(json.dumps(
        content, ensure_ascii=False, sort_keys=True).encode("utf-8")
    ).hexdigest()
    if idem is not None:
        old = conn.execute(
            "SELECT * FROM session_live_inputs"
            " WHERE created_by=? AND idempotency_key=?",
            (caller_id, idem)).fetchone()
        if old is not None:
            if old["content_hash"] != digest:
                raise SessionLiveError(
                    "idempotency_key 已被不同内容占用",
                    409, "session_live_idempotency_conflict")
            return {"ok": True, "input_id": old["input_id"],
                    "agent_id": old["agent_id"], "kind": old["kind"],
                    "status": old["status"],
                    "created_at": old["created_at"], "replayed": True}
    conn.execute(
        "INSERT INTO session_live_inputs"
        " (input_id, agent_id, session_id, kind, payload_json, status,"
        "  created_by, idempotency_key, content_hash, created_at)"
        " VALUES (?,?,?,?,?,'queued',?,?,?,?)",
        (input_id, agent_id, session_id, kind,
         json.dumps(payload, ensure_ascii=False), caller_id, idem,
         digest, now))
    return {"ok": True, "input_id": input_id, "agent_id": agent_id,
            "kind": kind, "status": "queued", "created_at": now,
            "replayed": False}


def poll_inputs(conn, agent_id, limit, now):
    """Drain the caller's own queued inputs, marking them delivered."""
    if limit is None:
        limit = 20
    limit = max(1, min(_clean_int(limit, "limit"), 50))
    rows = conn.execute(
        "SELECT * FROM session_live_inputs"
        " WHERE agent_id=? AND status='queued'"
        " ORDER BY created_at, input_id LIMIT ?",
        (agent_id, limit)).fetchall()
    inputs = []
    for r in rows:
        conn.execute(
            "UPDATE session_live_inputs SET status='delivered',"
            " delivered_at=? WHERE input_id=? AND status='queued'",
            (now, r["input_id"]))
        item = {"input_id": r["input_id"], "kind": r["kind"],
                "session_id": r["session_id"], "status": "delivered",
                "created_by": r["created_by"],
                "created_at": r["created_at"], "delivered_at": now}
        item.update(json.loads(r["payload_json"]))
        inputs.append(item)
    return {"ok": True, "agent_id": agent_id, "inputs": inputs}


def ack_input(conn, agent_id, input_id, now):
    input_id = _clean_str(input_id, "input_id", 120, True)
    row = conn.execute(
        "SELECT * FROM session_live_inputs WHERE input_id=? AND agent_id=?",
        (input_id, agent_id)).fetchone()
    if row is None:
        raise SessionLiveError("input 不存在", 404, "session_live_input_not_found")
    if row["status"] == "acked":
        return {"ok": True, "input_id": input_id, "agent_id": agent_id,
                "kind": row["kind"], "status": "acked",
                "acked_at": row["acked_at"], "replayed": True}
    conn.execute(
        "UPDATE session_live_inputs SET status='acked', acked_at=?"
        " WHERE input_id=?", (now, input_id))
    return {"ok": True, "input_id": input_id, "agent_id": agent_id,
            "kind": row["kind"], "status": "acked", "acked_at": now,
            "replayed": False}
