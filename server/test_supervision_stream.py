"""Supervision SSE: snapshot first, slim increments, auth, resume.

The stream only reads. These tests drive task changes through Store,
which is the same writer the tools use, and read the socket beside it.
"""
import json
import socket
import time
import unittest
import urllib.error
import urllib.request

import supervision_stream as ss
import platform  # noqa: F401  (handler wiring)
from test_platform import ServerMixin


SECRET = "ONLY-IN-PROGRESS-TEXT"
SHA = "a" * 40


def _http_status(port, token):
    req = urllib.request.Request(
        "http://127.0.0.1:%s%s" % (port, ss.PATH), method="GET")
    if token is not None:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=3) as resp:
            body = resp.read().decode()
            return resp.status, body
    except urllib.error.HTTPError as exc:
        return exc.code, exc.read().decode()


class ChunkedStream:
    def __init__(self, port, token, last_event_id=None, query=""):
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=5)
        self.sock.settimeout(5)
        path = ss.PATH + query
        lines = [
            "GET %s HTTP/1.1" % path,
            "Host: 127.0.0.1:%s" % port,
            "Accept: text/event-stream",
            "Authorization: Bearer %s" % token,
            "Connection: keep-alive",
        ]
        if last_event_id is not None:
            lines.append("Last-Event-ID: %s" % last_event_id)
        raw = ("\r\n".join(lines) + "\r\n\r\n").encode()
        self.sock.sendall(raw)
        self.buf = b""
        self.pending = b""
        self.status = None
        self.headers = b""
        self._read_headers()

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass

    def _fill(self):
        part = self.sock.recv(8192)
        if not part:
            raise EOFError("stream closed")
        self.buf += part

    def _read_headers(self):
        while b"\r\n\r\n" not in self.buf:
            self._fill()
        self.headers, self.buf = self.buf.split(b"\r\n\r\n", 1)
        first = self.headers.split(b"\r\n", 1)[0].decode()
        self.status = int(first.split(" ", 2)[1])

    def _chunk(self):
        while b"\r\n" not in self.buf:
            self._fill()
        line, self.buf = self.buf.split(b"\r\n", 1)
        size = int(line.split(b";", 1)[0], 16)
        if size == 0:
            raise EOFError("chunks ended")
        while len(self.buf) < size + 2:
            self._fill()
        data = self.buf[:size]
        self.buf = self.buf[size + 2:]
        return data

    def next_event(self, deadline):
        """Return {event, data, raw} or raise TimeoutError."""
        while time.monotonic() < deadline:
            if b"\n\n" in self.pending:
                block, self.pending = self.pending.split(b"\n\n", 1)
                return _parse_block(block)
            self.sock.settimeout(max(0.1, deadline - time.monotonic()))
            try:
                self.pending += self._chunk()
            except socket.timeout:
                continue
        raise TimeoutError("no sse event")


def _parse_block(block):
    name = None
    data = None
    raw = block.decode()
    for line in raw.split("\n"):
        if line.startswith("event:"):
            name = line.split(":", 1)[1].strip()
        elif line.startswith("data:"):
            data = json.loads(line.split(":", 1)[1].strip())
    if name is None or data is None:
        raise AssertionError("bad sse block %r" % raw)
    return {"event": name, "data": data, "raw": raw}


class TestSlimEvents(unittest.TestCase):
    def test_task_events_keep_id_and_type_only(self):
        slim = ss.slim_task_event({
            "seq": 4, "task_id": "t-1", "kind": "verdict",
            "text": SECRET, "who": "muse"})
        self.assertEqual(slim, {
            "v": 1, "type": "task.verdict", "seq": 4, "subject_id": "t-1"})
        self.assertIsNone(ss.slim_task_event({
            "seq": 5, "task_id": "t-1", "kind": "review_opened", "text": "x"}))
        self.assertEqual(
            ss.slim_task_event({
                "seq": 6, "task_id": "t-1", "kind": "lease_expired", "text": "小时",
            })["type"], "task.requeued")
        encoded = json.dumps(slim, ensure_ascii=False)
        self.assertNotIn(SECRET, encoded)

    def test_cursor_and_write_failure(self):
        self.assertIsNone(ss.parse_cursor(None))
        self.assertIsNone(ss.parse_cursor("  "))
        self.assertEqual(ss.parse_cursor("12"), 12)
        with self.assertRaises(ValueError):
            ss.parse_cursor("-1")
        with self.assertRaises(ValueError):
            ss.parse_cursor("1.5")
        before = ss.WRITE_FAILURES

        class Boom:
            def sendall(self, data):
                raise BrokenPipeError("down")

        class Handler:
            connection = Boom()

        with self.assertRaises(BrokenPipeError):
            ss.write_chunk(Handler(), b"abc")
        self.assertEqual(ss.WRITE_FAILURES, before + 1)


class TestSupervisionStream(ServerMixin, unittest.TestCase):
    def setUp(self):
        ss.POLL_SECONDS = 0.05
        ss.HEARTBEAT_SECONDS = 15
        ss.WRITE_FAILURES = 0
        self.start_server()
        self.owner_id, self.owner = self.make_owner()
        self.dev_id, self.dev = self.make_agent(name="dev")
        self.streams = []

    def tearDown(self):
        for stream in self.streams:
            stream.close()
        time.sleep(0.15)
        self.stop_server()

    def _open(self, token=None, last_event_id=None, query=""):
        stream = ChunkedStream(
            self.port, token or self.owner, last_event_id, query)
        self.streams.append(stream)
        return stream

    def _until(self, stream, pred, seconds=3):
        deadline = time.monotonic() + seconds
        seen = []
        while time.monotonic() < deadline:
            try:
                event = stream.next_event(deadline)
            except TimeoutError:
                break
            seen.append(event)
            if pred(event, seen):
                return seen
        self.fail("missing event in %s" % [item["event"] for item in seen])

    def _claim(self, title="live"):
        task = self.store.create_task(
            "proj-x", "goal " + title, self.dev_id, "dev", title=title)
        claimed = self.store.claim_task(task["task_id"], self.dev_id, "dev")
        return task["task_id"], claimed

    def test_auth_rejected(self):
        status, body = _http_status(self.port, None)
        self.assertEqual(status, 401)
        self.assertEqual(json.loads(body)["error"], "need_token")
        status, body = _http_status(self.port, "v5_not-a-real-token")
        self.assertEqual(status, 401)
        self.assertEqual(json.loads(body)["error"], "invalid_token")
        _, plain = self.make_agent(name="plain")
        status, body = _http_status(self.port, plain)
        self.assertEqual(status, 403)
        self.assertEqual(json.loads(body)["error"], "supervision_forbidden")

    def test_snapshot_then_ordered_slim_increments(self):
        stream = self._open()
        self.assertEqual(stream.status, 200)
        first = stream.next_event(time.monotonic() + 2)
        self.assertEqual(first["event"], "snapshot")
        self.assertEqual(first["data"]["v"], 1)
        self.assertIn("executing_count", first["data"]["snapshot"]["activity"])
        self.assertEqual(
            first["data"]["snapshot"]["activity"]["stall_after_seconds"], 900)
        self.assertEqual(first["data"]["seq"],
                         first["data"]["snapshot"]["next_after_seq"])
        task_id, claimed = self._claim()
        self.store.report_progress(
            task_id, self.dev_id, "dev", SECRET,
            execution_generation=claimed["execution_generation"],
            execution_nonce=claimed["execution_nonce"])
        self.store.submit_work(
            task_id, self.dev_id, "dev", "done",
            branch="task/stream-test", commit=SHA,
            execution_generation=claimed["execution_generation"],
            execution_nonce=claimed["execution_nonce"])
        seen = self._until(
            stream,
            lambda event, all_events: _types(all_events, task_id) == [
                "task.claimed", "task.progress", "task.submitted"]
            and any(item["event"] == "supervision.counts" for item in all_events),
            seconds=4)
        types = _types(seen, task_id)
        self.assertEqual(types, ["task.claimed", "task.progress", "task.submitted"])
        seqs = [item["data"]["seq"] for item in seen
                if item["data"].get("subject_id") == task_id]
        self.assertEqual(seqs, sorted(seqs))
        self.assertEqual(len(set(seqs)), 3)
        for item in seen:
            if item["event"] == "snapshot":
                continue
            self.assertNotIn(SECRET, item["raw"])
            self.assertNotIn("text", item["data"])
            if item["event"].startswith("task."):
                self.assertEqual(set(item["data"]),
                                 {"v", "type", "seq", "subject_id"})
        counts = [item for item in seen if item["event"] == "supervision.counts"]
        self.assertTrue(counts)
        self.assertEqual(counts[0]["data"]["subject_id"], "*")
        self.assertNotIn("executing_count", counts[0]["data"])
        claimed_at = next(i for i, item in enumerate(seen)
                          if item["event"] == "task.claimed")
        count_at = next(i for i, item in enumerate(seen)
                        if item["event"] == "supervision.counts")
        self.assertLess(claimed_at, count_at)

    def test_lease_expiry_presence_and_hidden_from_coordinator(self):
        _, coord = self.make_agent(scope="coordinator", name="coord")
        outsider = self._open(coord, query="?project_id=proj-x")
        snap = outsider.next_event(time.monotonic() + 2)
        self.assertEqual(snap["event"], "snapshot")
        self.assertFalse(snap["data"]["snapshot"]["authorized"])
        owner = self._open()
        owner.next_event(time.monotonic() + 2)
        task_id, _claimed = self._claim("lease")
        self.store._conn.execute(
            "UPDATE tasks SET lease_until=? WHERE task_id=?",
            (time.time() - 5, task_id))
        self.store._conn.commit()
        self.store.expire_leases()
        seen = self._until(
            owner,
            lambda event, all_events: _types(all_events, task_id) == [
                "task.claimed", "task.requeued"])
        self.assertEqual(_types(seen, task_id), ["task.claimed", "task.requeued"])
        for item in seen:
            if item["event"] != "snapshot":
                self.assertNotIn("小时", item["raw"])
        self.store._conn.execute(
            "INSERT INTO seat_session_presence (agent_id, last_action_at, tool_name)"
            " VALUES (?,?,?)",
            (self.dev_id, time.time(), "heartbeat"))
        self.store._conn.commit()
        presence = self._until(
            owner, lambda event, all_events: any(
                item["event"] == "seat.presence"
                and item["data"]["subject_id"] == self.dev_id
                for item in all_events))
        hit = next(item for item in presence if item["event"] == "seat.presence")
        self.assertEqual(set(hit["data"]), {"v", "type", "seq", "subject_id"})
        leaked = []
        deadline = time.monotonic() + 0.6
        while time.monotonic() < deadline:
            try:
                leaked.append(outsider.next_event(deadline))
            except (TimeoutError, socket.timeout, EOFError):
                break
        self.assertFalse(any(item["event"] == "task.claimed" for item in leaked))

    def test_owner_project_stream_hides_other_project_presence(self):
        other_id, _other = self.make_agent(name="other-dev")
        self.store.create_task(
            "proj-y", "goal other", other_id, "other-dev", title="other")
        self._claim("mine")
        scoped = self._open(query="?project_id=proj-x")
        scoped.next_event(time.monotonic() + 2)
        time.sleep(0.3)
        now = time.time()
        self.store._conn.execute(
            "INSERT INTO seat_session_presence (agent_id, last_action_at, tool_name)"
            " VALUES (?,?,?)", (self.dev_id, now, "heartbeat"))
        self.store._conn.execute(
            "INSERT INTO seat_session_presence (agent_id, last_action_at, tool_name)"
            " VALUES (?,?,?)", (other_id, now, "heartbeat"))
        self.store._conn.commit()
        seen = self._until(
            scoped,
            lambda event, all_events: any(
                item["event"] == "seat.presence"
                and item["data"]["subject_id"] == self.dev_id
                for item in all_events))
        self.assertTrue(any(
            item["event"] == "seat.presence"
            and item["data"]["subject_id"] == self.dev_id for item in seen))
        leaked = []
        deadline = time.monotonic() + 0.8
        while time.monotonic() < deadline:
            try:
                leaked.append(scoped.next_event(deadline))
            except (TimeoutError, socket.timeout, EOFError):
                break
        self.assertFalse(any(
            item["event"] == "seat.presence"
            and item["data"].get("subject_id") == other_id
            for item in leaked))

    def test_reconnect_resumes_after_cursor(self):
        stream = self._open()
        stream.next_event(time.monotonic() + 2)
        task_id, claimed = self._claim("resume")
        seen = self._until(
            stream, lambda event, all_events: _types(all_events, task_id) == [
                "task.claimed"])
        claim_seq = next(item["data"]["seq"] for item in seen
                         if item["event"] == "task.claimed")
        stream.close()
        self.streams.remove(stream)
        self.store.report_progress(
            task_id, self.dev_id, "dev", SECRET,
            execution_generation=claimed["execution_generation"],
            execution_nonce=claimed["execution_nonce"])
        resumed = self._open(last_event_id=str(claim_seq))
        first = resumed.next_event(time.monotonic() + 2)
        self.assertEqual(first["event"], "snapshot")
        kinds = [item["kind"] for item in first["data"]["snapshot"]["events"]]
        self.assertIn("progress", kinds)
        self.assertNotIn("claimed", kinds)
        self.store.submit_work(
            task_id, self.dev_id, "dev", "done",
            branch="task/stream-test", commit=SHA,
            execution_generation=claimed["execution_generation"],
            execution_nonce=claimed["execution_nonce"])
        followed = self._until(
            resumed,
            lambda event, all_events: any(
                item["event"] == "task.submitted" for item in all_events))
        slim_types = [item["event"] for item in followed
                      if item["event"].startswith("task.")]
        self.assertNotIn("task.claimed", slim_types)
        self.assertEqual(slim_types[0], "task.submitted")
        submitted = next(item for item in followed
                         if item["event"] == "task.submitted")
        self.assertGreater(submitted["data"]["seq"], claim_seq)
        self.assertNotIn(SECRET, submitted["raw"])

    def test_heartbeat_and_push_failure_leaves_the_claim(self):
        ss.HEARTBEAT_SECONDS = 0.2
        stream = self._open()
        stream.next_event(time.monotonic() + 2)
        beat = self._until(
            stream, lambda event, all_events: any(
                item["event"] == "heartbeat" for item in all_events),
            seconds=3)
        heart = next(item for item in beat if item["event"] == "heartbeat")
        self.assertEqual(set(heart["data"]), {"v", "type", "seq"})
        stream.close()
        self.streams.remove(stream)
        # The subscriber leaving must not block a later claim, and must
        # not keep a handler spinning on a closed database.
        time.sleep(0.3)
        task_id, _claimed = self._claim("still")
        row = self.store.get_task(task_id)
        self.assertEqual(row["state"], "claimed")

    def test_detail_stream_pushes_task_progress_and_tool_calls(self):
        self.store.record_tool_event(
            self.dev_id, "github_read_file", agent_name="dev",
            project_id="proj-x", summary="调用 github_read_file · server/platform.py")
        stream = self._open(query="?detail=1")
        self.assertEqual(stream.status, 200)
        first = stream.next_event(time.monotonic() + 2)
        self.assertEqual(first["event"], "snapshot")
        self.assertTrue(first["data"].get("detail"))
        self.assertGreaterEqual(first["data"].get("next_after_tool_seq", 0), 1)
        initial_feed = first["data"].get("recent_stream_events") or []
        self.assertTrue(any(
            item.get("type") == "tool.call" and item.get("tool_name") == "github_read_file"
            for item in initial_feed))
        init_tool_seq = first["data"]["next_after_tool_seq"]

        task_id, claimed = self._claim("realtime-live")
        self.store.report_progress(
            task_id, self.dev_id, "dev", "正在跑单测并验证 SSE 流水",
            execution_generation=claimed["execution_generation"],
            execution_nonce=claimed["execution_nonce"])
        # Ignored supervision polling tool must not appear in stream.
        self.store.record_tool_event(
            self.dev_id, "supervision_card", agent_name="dev",
            task_id=task_id, project_id="proj-x", summary="should be ignored")
        self.store.record_tool_event(
            self.dev_id, "github_commit_staged", agent_name="dev",
            task_id=task_id, project_id="proj-x",
            summary="调用 github_commit_staged · 分支 feat/supervision-stream")

        seen = self._until(
            stream,
            lambda event, all_events: any(
                item["event"] == "task.progress"
                and item["data"].get("task_id") == task_id
                for item in all_events)
            and any(
                item["event"] == "tool.call"
                and item["data"].get("tool_name") == "github_commit_staged"
                for item in all_events),
            seconds=4)
        prog = next(item["data"] for item in seen
                    if item["event"] == "task.progress"
                    and item["data"].get("task_id") == task_id)
        self.assertEqual(prog["agent_name"], "dev")
        self.assertIn("正在跑单测并验证 SSE 流水", prog["summary"])
        self.assertIsInstance(prog.get("at"), (int, float))

        tool_ev = next(item["data"] for item in seen
                       if item["event"] == "tool.call"
                       and item["data"].get("tool_name") == "github_commit_staged")
        self.assertEqual(tool_ev["agent_id"], self.dev_id)
        self.assertEqual(tool_ev["agent_name"], "dev")
        self.assertEqual(tool_ev["task_id"], task_id)
        self.assertGreater(tool_ev["tool_seq"], init_tool_seq)
        self.assertFalse(any(
            item["event"] == "tool.call"
            and item["data"].get("tool_name") == "supervision_card"
            for item in seen))

        # Reconnect with after_tool_seq should not replay old tool calls.
        resumed = self._open(
            query="?detail=1&after_seq=%s&after_tool_seq=%s"
            % (prog["seq"], tool_ev["tool_seq"]))
        first2 = resumed.next_event(time.monotonic() + 2)
        self.assertEqual(first2["event"], "snapshot")
        replayed_tools = [
            item for item in (first2["data"].get("recent_stream_events") or [])
            if item.get("type") == "tool.call"
        ]
        self.assertEqual(replayed_tools, [])

    def test_supervision_cards_report_status_honest_for_silent_cloud_seat(self):
        silent_id, _ = self.make_agent(name="cloud-silent")
        task = self.store.create_task(
            "proj-x", "cloud work", silent_id, "cloud-silent", title="云席任务")
        self.store.claim_task(task["task_id"], silent_id, "cloud-silent")

        active_task, active_claimed = self._claim("active-work")
        self.store.report_progress(
            active_task, self.dev_id, "dev", "正在实现双端流水滚动",
            execution_generation=active_claimed["execution_generation"],
            execution_nonce=active_claimed["execution_nonce"])

        cards = {
            c["agent_id"]: c
            for c in self.store.supervision_cards(self.store.list_agents())["cards"]
        }
        silent_card = cards[silent_id]
        self.assertTrue(silent_card["executing"])
        self.assertEqual(silent_card["report_status"], "no_report")
        self.assertIsNone(silent_card["activity_summary"])
        self.assertIsNone(silent_card["current_task"]["latest_progress_text"])

        active_card = cards[self.dev_id]
        self.assertTrue(active_card["executing"])
        self.assertEqual(active_card["report_status"], "reporting")
        self.assertEqual(active_card["activity_summary"], "正在实现双端流水滚动")
        self.assertEqual(
            active_card["current_task"]["latest_progress_text"],
            "正在实现双端流水滚动")


def _types(events, task_id):
    return [item["event"] for item in events
            if item["data"].get("subject_id") == task_id]
