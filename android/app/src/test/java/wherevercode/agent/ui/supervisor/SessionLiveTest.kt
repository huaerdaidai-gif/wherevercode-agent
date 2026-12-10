package wherevercode.agent.ui.supervisor

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 会话直播数据面单测：快照/回执解析、payload 构建与校验、点按归一化、帧合并。 */
class SessionLiveTest {

    @Test
    fun `parseSnapshot maps session frames inputs and activity`() {
        val root = JSONObject(
            """
            {
              "agent_id": "muse3",
              "session": {
                "session_id": "sess-1", "title": "干活中", "state": "running",
                "started_at": "2026-12-11T01:00:00Z", "last_frame_at": 1796927000, "last_seq": 12
              },
              "frames": [
                {"seq": 11, "kind": "text", "text": "第二帧", "at": "2026-12-11T01:01:00Z", "source": "seat"},
                {"seq": 10, "kind": "text", "text": "第一帧", "at": "2026-12-11T01:00:30Z", "source": "seat"},
                {"kind": "text", "text": "无 seq 应跳过"}
              ],
              "next_after_seq": 11,
              "inputs": [
                {"input_id": "in-1", "kind": "instruction", "status": "acked",
                 "created_at": "2026-12-11T01:02:00Z", "delivered_at": "2026-12-11T01:02:01Z",
                 "acked_at": null}
              ],
              "activity": [
                {"task_id": "task-1", "title": "某任务", "kind": "progress", "text": "进度更新", "at": 1796927100}
              ],
              "as_of": "2026-12-11T01:03:00Z"
            }
            """.trimIndent(),
        )
        val snapshot = SessionLiveJson.parseSnapshot(root)
        assertEquals("muse3", snapshot.agentId)
        assertEquals("sess-1", snapshot.session?.sessionId)
        assertEquals("running", snapshot.session?.state)
        assertEquals(12L, snapshot.session?.lastSeq)
        assertEquals("1796927000", snapshot.session?.lastFrameAt)
        assertEquals(listOf(10L, 11L), snapshot.frames.map { it.seq })
        assertEquals("第一帧", snapshot.frames.first().text)
        assertEquals(11L, snapshot.nextAfterSeq)
        assertEquals(1, snapshot.inputs.size)
        assertEquals("acked", snapshot.inputs.first().status)
        assertNull(snapshot.inputs.first().ackedAt)
        assertEquals("进度更新", snapshot.activity.first().text)
        assertEquals("2026-12-11T01:03:00Z", snapshot.asOf)
    }

    @Test
    fun `parseSnapshot tolerates null session and missing arrays`() {
        val snapshot = SessionLiveJson.parseSnapshot(
            JSONObject("""{"agent_id":"seat-a","session":null,"as_of":"2026-12-11T01:03:00Z"}"""),
        )
        assertEquals("seat-a", snapshot.agentId)
        assertNull(snapshot.session)
        assertTrue(snapshot.frames.isEmpty())
        assertTrue(snapshot.inputs.isEmpty())
        assertTrue(snapshot.activity.isEmpty())
        assertNull(snapshot.nextAfterSeq)
    }

    @Test
    fun `parseInputResult maps receipt`() {
        val result = SessionLiveJson.parseInputResult(
            JSONObject(
                """{"ok":true,"input_id":"in-9","agent_id":"muse3","kind":"tap",""" +
                    """"status":"queued","created_at":"2026-12-11T01:04:00Z","replayed":true}""",
            ),
        )
        assertTrue(result.ok)
        assertEquals("in-9", result.inputId)
        assertEquals("tap", result.kind)
        assertEquals("queued", result.status)
        assertTrue(result.replayed)
    }

    @Test
    fun `buildSnapshotArgs omits absent optionals`() {
        val bare = SessionLivePayload.buildSnapshotArgs(" muse3 ")
        assertEquals("muse3", bare.getString("agent_id"))
        assertFalse(bare.has("after_seq"))
        assertFalse(bare.has("limit"))

        val full = SessionLivePayload.buildSnapshotArgs("muse3", afterSeq = 11L, limit = 50)
        assertEquals(11L, full.getLong("after_seq"))
        assertEquals(50, full.getInt("limit"))
    }

    @Test
    fun `buildInputArgs builds instruction tap and key payloads`() {
        val instruction = SessionLivePayload.buildInputArgs(
            agentId = "muse3",
            kind = SessionLiveInputKind.INSTRUCTION,
            text = " 继续干 ",
            sessionId = "sess-1",
            idempotencyKey = "idem-1",
        )
        assertEquals("instruction", instruction.getString("kind"))
        assertEquals("继续干", instruction.getString("text"))
        assertEquals("sess-1", instruction.getString("session_id"))
        assertEquals("idem-1", instruction.getString("idempotency_key"))
        assertFalse(instruction.has("x"))

        val tap = SessionLivePayload.buildInputArgs(
            agentId = "muse3",
            kind = SessionLiveInputKind.TAP,
            x = 0.25,
            y = 0.75,
        )
        assertEquals("tap", tap.getString("kind"))
        assertEquals(0.25, tap.getDouble("x"), 0.0)
        assertEquals(0.75, tap.getDouble("y"), 0.0)
        assertFalse(tap.has("text"))

        val key = SessionLivePayload.buildInputArgs(
            agentId = "muse3",
            kind = SessionLiveInputKind.KEY,
            key = "Enter",
        )
        assertEquals("key", key.getString("kind"))
        assertEquals("Enter", key.getString("key"))
    }

    @Test
    fun `buildInputArgs rejects invalid payloads`() {
        assertIllegalArgument {
            SessionLivePayload.buildInputArgs(" ", SessionLiveInputKind.INSTRUCTION, text = "hi")
        }
        assertIllegalArgument {
            SessionLivePayload.buildInputArgs("muse3", SessionLiveInputKind.INSTRUCTION, text = "  ")
        }
        assertIllegalArgument {
            SessionLivePayload.buildInputArgs("muse3", SessionLiveInputKind.TAP, x = 1.2, y = 0.5)
        }
        assertIllegalArgument {
            SessionLivePayload.buildInputArgs("muse3", SessionLiveInputKind.TAP, x = 0.5)
        }
        assertIllegalArgument {
            SessionLivePayload.buildInputArgs("muse3", SessionLiveInputKind.KEY, key = "")
        }
        assertIllegalArgument { SessionLivePayload.buildSnapshotArgs("muse3", limit = 0) }
    }

    @Test
    fun `normalizeSessionLiveTap clamps and rejects invalid size`() {
        assertEquals(0.25 to 0.75, normalizeSessionLiveTap(50f, 150f, 200, 200))
        assertEquals(0.0 to 1.0, normalizeSessionLiveTap(-10f, 999f, 200, 200))
        assertNull(normalizeSessionLiveTap(10f, 10f, 0, 200))
        assertNull(normalizeSessionLiveTap(10f, 10f, 200, 0))
    }

    @Test
    fun `mergeSessionLiveFrames dedupes sorts and caps`() {
        fun frame(seq: Long, text: String = "f$seq") =
            SessionLiveFrame(seq = seq, kind = "text", text = text, at = null, source = "seat")
        val merged = mergeSessionLiveFrames(
            existing = listOf(frame(1), frame(3)),
            incoming = listOf(frame(2), frame(3, "new")),
            cap = 2,
        )
        assertEquals(listOf(2L, 3L), merged.map { it.seq })
        assertEquals("new", merged.last().text)
    }

    @Test
    fun `parseSnapshot accepts string seq values`() {
        val snapshot = SessionLiveJson.parseSnapshot(
            JSONObject(
                """{"agent_id":"seat-a","session":null,"""
                    + """"frames":[{"seq":"7","text":"hi"}],"next_after_seq":"7"}""",
            ),
        )
        assertEquals(listOf(7L), snapshot.frames.map { it.seq })
        assertEquals(7L, snapshot.nextAfterSeq)
    }

    private fun assertIllegalArgument(block: () -> Unit) {
        try {
            block()
            fail("expected IllegalArgumentException")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
