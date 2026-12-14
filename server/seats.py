"""App seat WebSocket registry, dispatch store-and-forward, and task mirror.

This module is deliberately coupled to the WhereverCode Store's SQLite connection so
dispatch records, event idempotency, ledger updates, and channel writeback can
be committed together.  Connections themselves remain process-local.
"""

import json
import threading
import time


class SeatError(Exception):
    def __init__(self, message, http_status=400, code="seat_error"):
        super().__init__(message)
        self.message = message
        self.http_status = http_status
        self.code = code


_SEAT_SCHEMA = """
CREATE TABLE IF NOT EXISTS app_seat_dispatches (
  task_id TEXT PRIMARY KEY, agent_id TEXT NOT NULL,
  cloud_channel_id TEXT NOT NULL, local_channel_id TEXT,
  status TEXT NOT NULL DEFAULT 'pending', created_at REAL NOT NULL,
  sent_at REAL, acked_at REAL, attempts INTEGER NOT NULL DEFAULT 0);
CREATE INDEX IF NOT EXISTS idx_app_seat_dispatches_agent
  ON app_seat_dispatches(agent_id, status, created_at);
CREATE TABLE IF NOT EXISTS app_seat_mappings (
  cloud_channel_id TEXT NOT NULL, app_instance_id TEXT NOT NULL,
  local_channel_id TEXT NOT NULL, agent_id TEXT NOT NULL,
  created_at REAL NOT NULL,
  PRIMARY KEY(cloud_channel_id, app_instance_id, local_channel_id));
CREATE TABLE IF NOT EXISTS app_seat_events (
  task_id TEXT NOT NULL, seq INTEGER NOT NULL, agent_id TEXT NOT NULL,
  kind TEXT NOT NULL, actor TEXT, event_at REAL NOT NULL,
  payload_json TEXT NOT NULL, received_at REAL NOT NULL,
  PRIMARY KEY(task_id, seq));
CREATE INDEX IF NOT EXISTS idx_app_seat_events_task
  ON app_seat_events(task_id, seq);
"""

_EVENT_KINDS = {
    "claimed", "progress", "submitted", "decided", "withdrawn",
    "lease_expired",
}
_EVENT_LABELS = {
    "claimed": "已领取", "progress": "进度更新", "submitted": "已提交",
    "decided": "已决定", "withdrawn": "已撤回",
    "lease_expired": "租约到期，任务回到等待接手",
}


class SeatRegistry:
    """Live agent_id -> App connection registry plus durable dispatch queue."""

    def __init__(self, store, hub=None):
        self.store = store
        self.hub = hub
        self._lock = threading.RLock()
        self._seats = {}
        with self.store._lock:
            self.store._conn.executescript(_SEAT_SCHEMA)
            self.store._conn.commit()

    def register(self, agent_id, app_instance_id, channels, platform,
                 app_version, connection, writer):
        old = None
        seat = {"agent_id": agent_id, "app_instance_id": app_instance_id,
                "channels": list(channels), "platform": platform,
                "app_version": app_version, "last_seen": time.time(),
                "connection": connection, "writer": writer}
        with self._lock:
            old = self._seats.get(agent_id)
            self._seats[agent_id] = seat
        # A new connection for the same authenticated identity replaces the
        # old one. Its handler's finally block is fenced by connection identity.
        if old and old.get("connection") is not None and old["connection"] is not connection:
            try:
                old["connection"].shutdown(2, 1)
            except OSError:
                pass
            try:
                old["connection"].close()
            except OSError:
                pass
        return seat

    def unregister(self, agent_id, connection):
        with self._lock:
            seat = self._seats.get(agent_id)
            if seat is not None and seat.get("connection") is connection:
                seat["last_seen"] = time.time()
                seat["connection"] = None
                seat["writer"] = None

    def retire_agent_id(self, agent_id):
        """Close a live App seat connection after its canonical id changes."""
        with self._lock:
            seat = self._seats.pop(agent_id, None)
        if seat is None:
            return False
        connection = seat.get("connection")
        if connection is not None:
            try:
                connection.shutdown(2, 1)
            except OSError:
                pass
            try:
                connection.close()
            except OSError:
                pass
        return True

    def rename_agent_id(self, old_id, new_id):
        """Reject a live target connection and migrate while registrations are fenced."""
        with self._lock:
            target = self._seats.get(new_id)
            if target is not None and target.get("connection") is not None:
                raise SeatError(
                    f"目标席位 ID {new_id} 已有活跃的 App 连接；请先断开后再迁移",
                    409, "seat_rename_conflict")
            result = self.store.rename_seat_id(old_id, new_id)
            self.retire_agent_id(old_id)
            return result

    def touch(self, agent_id, connection):
        with self._lock:
            seat = self._seats.get(agent_id)
            if seat is not None and seat.get("connection") is connection:
                seat["last_seen"] = time.time()

    def get_seat(self, agent_id):
        with self._lock:
            seat = self._seats.get(agent_id)
            return dict(seat) if seat is not None else None

    def _online(self, agent_id):
        with self._lock:
            seat = self._seats.get(agent_id)
            if seat and seat.get("connection") is not None:
                return seat
        return None

    def sweep_pending_dispatches(self):
        """Re-enqueue work tasks that carry a channel backlink, are still
        queued, and have no dispatch row (create->enqueue crash window).
        Idempotent: enqueue_task uses INSERT OR IGNORE per task_id."""
        rows = self.store._conn.execute(
            "SELECT * FROM tasks WHERE channel_id IS NOT NULL"
            " AND state='queued' AND kind='work'"
            " AND (dispatch_route IS NULL OR dispatch_route='app')"
            " AND task_id NOT IN"
            " (SELECT task_id FROM app_seat_dispatches)").fetchall()
        swept = 0
        for row in rows:
            # F2, judged by the grant record (remediation 2026-11-30):
            # a task created under a coordinator grant must never be
            # (re)dispatched after that grant is gone - and removing
            # the creator's coordinator scope afterwards must not
            # resurrect it, so current scopes are never consulted here.
            # Owner- and agent-created tasks are not grant-bound.
            if not self.store.creator_grant_active(dict(row)):
                with self.store._lock:
                    self.store._event(
                        row["task_id"], "平台", "dispatch_blocked",
                        "创建方 coordinator 授权已撤销，清扫跳过派发")
                    self.store._conn.commit()
                continue
            if self.enqueue_task(dict(row), cloud_channel_id=row["channel_id"]):
                swept += 1
        return swept

    def enqueue_task(self, task, cloud_channel_id=None):
        """Persist an eligible channel task; route immediately when online.

        Routing context is supplied by the start_task call.  project_id is
        task ownership metadata and is never used as a seat routing key.
        """
        channel_id = cloud_channel_id
        assignee_id = task.get("assignee_id")
        if (not isinstance(channel_id, str) or not channel_id
                or not isinstance(assignee_id, str) or not assignee_id
                or not self.store.channel_exists(channel_id)):
            return False
        if self.store.get_member_role(channel_id, assignee_id) is None:
            # No dispatch or task data is sent to a seat that is not a member.
            return False
        route = task.get("dispatch_route")
        if route is None:
            current = self.store._row(task["task_id"])
            route = current["dispatch_route"] if current else None
        if route != "app":
            # The task's persisted route - decided once at creation
            # from the assignee's declared seats - is not the App
            # lane. Claim-lane tasks stay queued for the agent task
            # queue; a seat registering (or unregistering) later never
            # re-lanes an existing task (remediation 2026-11-30).
            return False
        now = time.time()
        with self.store._lock:
            row = self.store._row(task["task_id"])
            if row is None or row["state"] != "queued":
                # Atomic state fence (remediation 2026-11-30): only a
                # task that is still queued may enter the dispatch
                # lane. A task claimed in the meantime - or otherwise
                # moved on - is left exactly as it is: no dispatch
                # row is created and its state is never flipped here.
                return False
            cur = self.store._conn.execute(
                "INSERT OR IGNORE INTO app_seat_dispatches"
                " (task_id, agent_id, cloud_channel_id, status, created_at)"
                " VALUES (?,?,?,'pending',?)",
                (task["task_id"], assignee_id, channel_id, now))
            created = cur.rowcount == 1
            if not created:
                # A pre-existing pending row (atomic coordinator dispatch
                # or a rework round reset) routes exactly like a fresh
                # one; other statuses are left untouched.
                existing = self.store._conn.execute(
                    "SELECT status FROM app_seat_dispatches WHERE task_id=?",
                    (task["task_id"],)).fetchone()
                created = bool(existing and existing["status"] == "pending")
            if created:
                # The fence above guarantees the task is still queued.
                self.store._update(task["task_id"], state="dispatched")
                self.store._event(task["task_id"], "平台", "dispatched",
                                  "云端任务已进入 App 席位派发队列")
                self.store._conn.commit()
        if created:
            seat = self._online(assignee_id)
            if seat is not None:
                self._send_dispatch(task["task_id"], seat)
        return True

    def map_local_channel(self, cloud_channel_id, app_instance_id,
                          local_channel_id, agent_id):
        """Set the server-side local-channel mapping for one cloud channel.

        A multi-channel seat must have an explicit mapping before dispatch.
        The selected local channel must be present in the live seat_register.
        """
        values = (cloud_channel_id, app_instance_id, local_channel_id, agent_id)
        if any(not isinstance(value, str) or not value for value in values):
            raise SeatError("频道映射参数无效", code="invalid_channel_mapping")
        seat = self._online(agent_id)
        if (seat is None or seat["app_instance_id"] != app_instance_id
                or local_channel_id not in seat["channels"]):
            raise SeatError("本地频道必须由当前席位登记", code="local_channel_not_registered")
        if (not self.store.channel_exists(cloud_channel_id)
                or self.store.get_member_role(cloud_channel_id, agent_id) is None):
            raise SeatError("席位不是目标云端频道成员", 403, "channel_membership_required")
        with self.store._lock:
            self.store._conn.execute(
                "DELETE FROM app_seat_mappings"
                " WHERE cloud_channel_id=? AND app_instance_id=?",
                (cloud_channel_id, app_instance_id))
            self.store._conn.execute(
                "INSERT INTO app_seat_mappings"
                " (cloud_channel_id, app_instance_id, local_channel_id, agent_id, created_at)"
                " VALUES (?,?,?,?,?)",
                (cloud_channel_id, app_instance_id, local_channel_id,
                 agent_id, time.time()))
            self.store._conn.commit()
        # A mapping can be assigned after registration, including while a
        # dispatch is waiting because the seat reported multiple channels.
        self.flush_agent(agent_id)
        return {"cloud_channel_id": cloud_channel_id,
                "app_instance_id": app_instance_id,
                "local_channel_id": local_channel_id}

    def _queue_rows(self, agent_id):
        with self.store._lock:
            return self.store._conn.execute(
                "SELECT d.task_id, d.cloud_channel_id, t.created_at"
                " FROM app_seat_dispatches d JOIN tasks t ON t.task_id=d.task_id"
                " WHERE d.agent_id=? AND d.status IN ('pending','sent')"
                " ORDER BY t.created_at, d.created_at, d.task_id", (agent_id,)
            ).fetchall()

    def flush_agent(self, agent_id):
        seat = self._online(agent_id)
        if seat is None or not seat.get("channels"):
            return 0
        sent = 0
        for row in self._queue_rows(agent_id):
            current = self._online(agent_id)
            if current is None or current.get("connection") is not seat.get("connection"):
                break
            if self._send_dispatch(row["task_id"], current,
                                   row["cloud_channel_id"]):
                sent += 1
        return sent

    def _send_dispatch(self, task_id, seat, cloud_channel_id=None):
        if not seat.get("channels"):
            return False
        with self.store._lock:
            row = self.store._conn.execute(
                "SELECT d.*, t.* FROM app_seat_dispatches d"
                " JOIN tasks t ON t.task_id=d.task_id WHERE d.task_id=?",
                (task_id,)).fetchone()
            if row is None or row["agent_id"] != seat["agent_id"]:
                return False
            channel_id = row["cloud_channel_id"]
            if cloud_channel_id is not None and cloud_channel_id != channel_id:
                return False
            if self.store.get_member_role(channel_id, seat["agent_id"]) is None:
                # Membership may have been revoked while the task was offline.
                self.store._conn.execute(
                    "UPDATE app_seat_dispatches SET status='blocked' WHERE task_id=?",
                    (task_id,))
                task = self.store._row(task_id)
                if task and task["state"] == "dispatched":
                    self.store._update(task_id, state="queued")
                    self.store._event(task_id, "平台", "seat_dispatch_blocked",
                                      "App 席位已不再是目标频道成员，未下发任务")
                self.store._conn.commit()
                return False
            task_now = self.store._row(task_id)
            if task_now is not None and not self.store.creator_grant_active(task_now):
                # F2: the creating coordinator's grant was revoked after
                # dispatch; the task must not reach the seat.
                self.store._conn.execute(
                    "UPDATE app_seat_dispatches SET status='blocked' WHERE task_id=?",
                    (task_id,))
                if task_now["state"] == "dispatched":
                    self.store._update(task_id, state="queued")
                self.store._event(task_id, "平台", "dispatch_blocked",
                                  "创建方 coordinator 授权已撤销，未下发任务")
                self.store._conn.commit()
                return False
            mappings = self.store._conn.execute(
                "SELECT local_channel_id, agent_id FROM app_seat_mappings"
                " WHERE cloud_channel_id=? AND app_instance_id=?",
                (channel_id, seat["app_instance_id"])).fetchall()
            if len(mappings) > 1:
                # Ambiguous server state must not silently pick a channel.
                return False
            if mappings:
                mapping = mappings[0]
                local_channel_id = mapping["local_channel_id"]
                if (mapping["agent_id"] != seat["agent_id"]
                        or local_channel_id not in seat["channels"]):
                    return False
            elif len(seat["channels"]) == 1:
                # The sole reported local channel is unambiguous by contract.
                local_channel_id = seat["channels"][0]
                self.store._conn.execute(
                    "INSERT INTO app_seat_mappings"
                    " (cloud_channel_id, app_instance_id, local_channel_id, agent_id, created_at)"
                    " VALUES (?,?,?,?,?)",
                    (channel_id, seat["app_instance_id"], local_channel_id,
                     seat["agent_id"], time.time()))
            else:
                # A multi-channel registration requires an explicit server map.
                return False
            self.store._conn.execute(
                "UPDATE app_seat_dispatches SET local_channel_id=?, status='sent',"
                " sent_at=?, attempts=attempts+1 WHERE task_id=?",
                (local_channel_id, time.time(), task_id))
            task = self.store._row(task_id)
            self.store._conn.commit()
        if not task:
            return False
        payload = {
            key: task.get(key) for key in (
                "task_id", "project_id", "kind", "parent_id", "assignee_id",
                "assignee_name", "reviewer_id", "reviewer_name", "title", "goal",
                "state", "round", "max_rounds", "lease_until", "summary",
                "branch", "commit_sha", "pr_url", "verdict", "feedback",
                "decision_reason", "claimed_by_id", "claimed_by_name", "version",
                "attempt", "attempt_id", "cancel_pending", "created_at", "updated_at",
            )
        }
        payload["commit"] = payload.pop("commit_sha")
        payload["source"] = "wherevercode_server"
        payload["task_ref"] = "wherevercode:" + task_id
        payload["channel_mapping"] = {
            "cloud_channel_id": channel_id,
            "app_instance_id": seat["app_instance_id"],
            "local_channel_id": local_channel_id,
        }
        try:
            seat["writer"]({"type": "task_dispatch",
                            "cloud_channel_id": channel_id,
                            "task": payload})
            return True
        except Exception:
            self.unregister(seat["agent_id"], seat["connection"])
            return False

    def acknowledge(self, agent_id, task_id):
        if not isinstance(task_id, str) or not task_id:
            raise SeatError("task_id 不能为空", code="task_id_required")
        now = time.time()
        with self.store._lock:
            row = self.store._conn.execute(
                "SELECT agent_id, status FROM app_seat_dispatches WHERE task_id=?",
                (task_id,)).fetchone()
            if row is None or row["agent_id"] != agent_id:
                raise SeatError("任务不属于该席位", 404, "task_not_found")
            task_row = self.store._row(task_id)
            if task_row is not None and not self.store.creator_grant_active(task_row):
                self.store._conn.execute(
                    "UPDATE app_seat_dispatches SET status='blocked' WHERE task_id=?",
                    (task_id,))
                self.store._event(task_id, "平台", "dispatch_blocked",
                                  "创建方 coordinator 授权已撤销，席位确认被阻断")
                self.store._conn.commit()
                raise SeatError("创建方 coordinator 授权已撤销，派发已阻断",
                                403, "grant_revoked")
            duplicate = row["status"] == "acked"
            if not duplicate:
                self.store._conn.execute(
                    "UPDATE app_seat_dispatches SET status='acked', acked_at=?"
                    " WHERE task_id=?", (now, task_id))
                task = self.store._row(task_id)
                if task and task["state"] == "dispatched":
                    self.store._update(task_id, state="queued")
                self.store._event(task_id, agent_id, "task_ack", "App 已确认本地建单")
                self.store._conn.commit()
        return {"task_id": task_id, "duplicate": duplicate}

    def apply_task_event(self, agent_id, event):
        task_id = event.get("task_id")
        seq = event.get("seq")
        kind = event.get("kind")
        if not isinstance(task_id, str) or not task_id:
            raise SeatError("task_id 不能为空", code="task_id_required")
        if not isinstance(seq, int) or isinstance(seq, bool) or seq < 1:
            raise SeatError("seq 必须是正整数", code="invalid_seq")
        if kind not in _EVENT_KINDS:
            raise SeatError("task_event kind 无效", code="invalid_event_kind")
        payload = event.get("payload") or {}
        if not isinstance(payload, dict):
            raise SeatError("payload 必须是对象", code="invalid_payload")
        actor = event.get("actor")
        if actor is not None and (not isinstance(actor, str) or len(actor) > 120):
            raise SeatError("actor 格式无效", code="invalid_actor")
        event_at = event.get("at")
        if not isinstance(event_at, (int, float)) or isinstance(event_at, bool):
            event_at = time.time()
        encoded_payload = json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
        message = None
        with self.store._lock:
            dispatch = self.store._conn.execute(
                "SELECT agent_id, cloud_channel_id, status FROM app_seat_dispatches"
                " WHERE task_id=?", (task_id,)).fetchone()
            if dispatch is None or dispatch["agent_id"] != agent_id:
                raise SeatError("任务不属于该席位", 404, "task_not_found")
            task = self.store._row(task_id)
            if task is None:
                raise SeatError("任务不存在", 404, "task_not_found")
            channel_id = dispatch["cloud_channel_id"]
            if self.store.get_member_role(channel_id, agent_id) is None:
                raise SeatError("你不是该频道成员", 403, "not_a_channel_member")
            existing = self.store._conn.execute(
                "SELECT 1 FROM app_seat_events WHERE task_id=? AND seq=?",
                (task_id, seq)).fetchone()
            if existing:
                return {"task_id": task_id, "seq": seq, "duplicate": True,
                        "message": None}
            self.store._begin_atomic()
            try:
                if not self.store.creator_grant_active(task):
                    raise SeatError("创建方 coordinator 授权已撤销，事件不可写入",
                                    403, "grant_revoked")
                latest = self.store._conn.execute(
                    "SELECT MAX(seq) AS seq FROM app_seat_events WHERE task_id=?",
                    (task_id,)).fetchone()["seq"]
                if latest is not None and seq <= latest:
                    raise SeatError("seq 必须严格递增", 409, "stale_seq")
                self.store._conn.execute(
                    "INSERT INTO app_seat_events"
                    " (task_id, seq, agent_id, kind, actor, event_at, payload_json, received_at)"
                    " VALUES (?,?,?,?,?,?,?,?)",
                    (task_id, seq, agent_id, kind, actor, float(event_at),
                     encoded_payload, time.time()))
                changes = self._state_changes(kind, payload, agent_id, task)
                self.store._update(task_id, **changes)
                label = _EVENT_LABELS[kind]
                detail = self._event_detail(payload)
                event_text = (label + ("：" + detail if detail else ""))[:2000]
                self.store._event(task_id, agent_id, kind, event_text)
                writeback = self._writeback_text(task, task_id, kind, label, detail)
                agent = self.store.get_agent(agent_id) or {"name": agent_id}
                import uuid
                msg_id = uuid.uuid4().hex
                self.store._conn.execute(
                    "INSERT INTO messages"
                    " (id, channel_id, agent_id, agent_name, text, reply_to, created_at, source)"
                    " VALUES (?,?,?,?,?,?,?,'task')",
                    (msg_id, channel_id, agent_id, agent["name"], writeback,
                     None, time.time()))
                self.store._commit()
                message = self.store._message_dict(msg_id, viewer_id=agent_id)
            except BaseException:
                self.store._end_atomic(ok=False)
                raise
            self.store._end_atomic(ok=True)
        return {"task_id": task_id, "seq": seq, "duplicate": False,
                "message": message}

    @staticmethod
    def _event_detail(payload):
        for key in ("text", "summary", "reason", "verdict", "action", "state"):
            value = payload.get(key)
            if isinstance(value, str) and value.strip():
                return value.strip()[:1200]
        return ""

    def _state_changes(self, kind, payload, agent_id, task):
        changes = {}
        if kind == "claimed":
            agent = self.store.get_agent(agent_id) or {"name": agent_id}
            changes.update(state="claimed", claimed_by_id=agent_id,
                           claimed_by_name=agent["name"],
                           lease_until=time.time() + self.store.lease_seconds)
        elif kind == "progress":
            if task["state"] in ("dispatched", "queued"):
                agent = self.store.get_agent(agent_id) or {"name": agent_id}
                changes.update(state="claimed", claimed_by_id=agent_id,
                               claimed_by_name=agent["name"],
                               lease_until=time.time() + self.store.lease_seconds)
            else:
                changes["lease_until"] = time.time() + self.store.lease_seconds
        elif kind == "submitted":
            changes["state"] = "submitted"
            for source, target in (("summary", "summary"), ("branch", "branch"),
                                   ("commit", "commit_sha"), ("pr_url", "pr_url")):
                value = payload.get(source)
                if isinstance(value, str):
                    changes[target] = value
            changes["lease_until"] = None
        elif kind == "decided":
            state = payload.get("state")
            action = payload.get("action")
            if state in ("done", "cancelled", "needs_decision"):
                changes["state"] = state
            elif action in ("cancel", "cancelled", "withdrawn"):
                changes["state"] = "cancelled"
            else:
                changes["state"] = "done"
            if isinstance(payload.get("reason"), str):
                changes["decision_reason"] = payload["reason"][:2000]
            changes["lease_until"] = None
        elif kind == "withdrawn":
            changes.update(state="cancelled", lease_until=None,
                           cancel_pending=0)
        elif kind == "lease_expired":
            changes.update(state="queued", lease_until=None,
                           claimed_by_id=None, claimed_by_name=None)
        return changes

    @staticmethod
    def _writeback_text(task, task_id, kind, label, detail):
        lines = [f"任务状态：{task.get('title') or task_id}", f"状态：{label}"]
        if detail:
            lines.append(detail[:1500])
        # Keep the task marker on the final line for channel/task correlation.
        lines.append(f"[task:{task_id}]")
        return "\n".join(lines)[:3999]

    def publish_writeback(self, message):
        if self.hub is not None and message:
            self.hub.publish(message["channel_id"], message)
