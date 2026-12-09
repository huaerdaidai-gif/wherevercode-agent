# -*- coding: utf-8 -*-
"""High-concurrency regression for the shared-connection defect
(Grok Build's evidence, 报告-presence-sqlite.md): one sqlite3
connection shared by every request thread, with read paths
(list_channels -> _presence_map) running outside the store lock,
produced sqlite3.InterfaceError under mixed read/write load and
occasionally returned wrong member counts. This test drives the
REAL Store the way ThreadingHTTPServer does, and holds the full
regression bar: no errors, no missing/wrong reads, every thread
accounted for, real operation counts, and a single-threaded
control run whose final state must match."""
import os
import tempfile
import threading
import time
import unittest

from v5_platform import Store

# Load window / throughput floor. GitHub Actions shared runners are
# much slower than a local machine under 18-thread contention, and
# their speed varies run to run: fixed windows kept flaking (4s
# yielded 44/23 list_channels ops; 8s still yielded 19/22/27/29
# against a >30 floor) while every correctness assertion passed.
# The count floor is a liveness sanity check, not a throughput
# requirement, so the window is adaptive: run at least LOAD_SECONDS,
# then keep going until every op type clears the floor or the hard
# deadline hits. A slow runner just runs longer; a genuinely stuck
# store still fails at the deadline.
LOAD_SECONDS = 8.0
LOAD_DEADLINE_SECONDS = 60.0
OPS_FLOOR = 30


def _make_store(path):
    store = Store(path)
    members = []
    for i in range(8):
        aid = "agent-%d" % i
        members.append(aid)
        store._conn.execute(
            "INSERT INTO agents (id, name, scopes, enabled,"
            " token_hash, created_at) VALUES (?,?,?,1,?,0)",
            (aid, aid, "agent", (aid * 8)[:64]))
    store._conn.commit()
    try:
        ch = store.create_channel(members[0], members[0], "load-chan",
                                  join_policy="open")
    except TypeError:
        # Baseline Store (no channel ACL): channels are
        # unrestricted there, which is what this test needs.
        ch = store.create_channel(members[0], members[0], "load-chan")
    for aid in members[1:]:
        store.join_channel(aid, aid, ch["id"])
    return store, members, ch["id"]


class TestSharedConnectionConcurrency(unittest.TestCase):
    def test_mixed_load_matches_single_thread_control(self):
        fd, path = tempfile.mkstemp(suffix=".db")
        os.close(fd)
        cfd, cpath = tempfile.mkstemp(suffix="-control.db")
        os.close(cfd)
        try:
            store, members, chan_id = _make_store(path)
            stop = threading.Event()
            errors = []
            violations = []
            counts = {"list_channels": 0, "list_messages": 0,
                      "record_poll": 0, "post_message": 0}
            clock = threading.Lock()

            def bump(key):
                with clock:
                    counts[key] += 1

            def chan_reader():
                while not stop.is_set():
                    try:
                        chans = store.list_channels(members[1])
                        bump("list_channels")
                        hit = [c for c in chans if c["id"] == chan_id]
                        if not hit:
                            violations.append("target channel missing")
                        elif len(hit[0]["participants"]) != 8:
                            violations.append(
                                "participants=%d" % len(hit[0]["participants"]))
                    except Exception as e:  # noqa: BLE001
                        errors.append(e)

            def msg_reader():
                while not stop.is_set():
                    try:
                        store.list_messages(members[1], chan_id, limit=5)
                        bump("list_messages")
                    except Exception as e:  # noqa: BLE001
                        errors.append(e)

            def poll_writer():
                while not stop.is_set():
                    try:
                        store.record_poll(members[2])
                        bump("record_poll")
                    except Exception as e:  # noqa: BLE001
                        errors.append(e)

            def msg_writer(n):
                i = 0
                while not stop.is_set():
                    try:
                        store.post_message(members[3], members[3], chan_id,
                                           "load-%d-%d" % (n, i))
                        bump("post_message")
                        i += 1
                    except Exception as e:  # noqa: BLE001
                        errors.append(e)

            threads = ([threading.Thread(target=chan_reader) for _ in range(6)]
                       + [threading.Thread(target=msg_reader) for _ in range(4)]
                       + [threading.Thread(target=poll_writer) for _ in range(4)]
                       + [threading.Thread(target=msg_writer, args=(n,))
                          for n in range(4)])
            for t in threads:
                t.start()
            started = time.monotonic()
            while True:
                time.sleep(0.25)
                elapsed = time.monotonic() - started
                with clock:
                    cleared = all(n > OPS_FLOOR for n in counts.values())
                if elapsed >= LOAD_SECONDS and cleared:
                    break
                if elapsed >= LOAD_DEADLINE_SECONDS:
                    break
            stop.set()
            for t in threads:
                t.join(timeout=10)
            alive = [t for t in threads if t.is_alive()]
            self.assertEqual(alive, [], "worker threads did not exit")
            self.assertEqual(errors, [],
                             "concurrency errors: %r" % (errors[:3],))
            self.assertEqual(violations, [],
                             "bad reads: %r" % (violations[:3],))
            for key, n in counts.items():
                self.assertGreater(n, OPS_FLOOR,
                                   "too few %s ops: %d" % (key, n))

            # Single-threaded control: replay the same number of
            # message writes sequentially; final state must match.
            control, cmembers, cchan = _make_store(cpath)
            for i in range(counts["post_message"]):
                control.post_message(cmembers[3], cmembers[3], cchan,
                                     "control-%d" % i)
            # Final-state proof uses the database itself, not
            # list_messages: its limit is clamped to 100, so a
            # paged read cannot prove totals beyond 100. Compare
            # the real COUNT(*) against the successful-write count
            # and the control database, and require every written
            # text to be present exactly once.
            def _count(st, cid):
                return st._conn.execute(
                    "SELECT COUNT(*) FROM messages WHERE channel_id=?",
                    (cid,)).fetchone()[0]

            def _distinct(st, cid):
                return st._conn.execute(
                    "SELECT COUNT(DISTINCT text) FROM messages"
                    " WHERE channel_id=?", (cid,)).fetchone()[0]

            self.assertEqual(_count(store, chan_id),
                             counts["post_message"],
                             "DB total != successful write count")
            self.assertEqual(_count(control, cchan),
                             counts["post_message"],
                             "control DB total != successful write count")
            self.assertEqual(_distinct(store, chan_id),
                             counts["post_message"],
                             "duplicate or lost message texts under load")
            chans = store.list_channels(members[1])
            hit = [c for c in chans if c["id"] == chan_id]
            self.assertEqual(len(hit), 1)
            self.assertEqual(len(hit[0]["participants"]), 8)
        finally:
            os.unlink(path)
            os.unlink(cpath)


if __name__ == "__main__":
    unittest.main()
