package wherevercode.agent.brain.muse

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import wherevercode.agent.brain.BrainEvent
import wherevercode.agent.brain.BrainKind
import wherevercode.agent.brain.ChatMessage
import wherevercode.agent.brain.ChatRequest
import wherevercode.agent.brain.ToolDef
import wherevercode.agent.core.agent.PlatformChannelMessage
import wherevercode.agent.core.agent.PlatformChannelTransport

class MuseSeatBrainAdapterTest {
    private class FakeTransport(
        private val replyText: String,
        private val replyAgent: String = "seat-muse-1",
    ) : PlatformChannelTransport {
        var postChannel: String? = null
        var postText: String? = null
        var postMentions: List<String>? = null
        val pollCursors = mutableListOf<String?>()

        override suspend fun postMessage(channelId: String, text: String): String =
            postMessage(channelId, text, null)

        override suspend fun postMessage(
            channelId: String,
            text: String,
            mentions: List<String>?,
        ): String {
            postChannel = channelId
            postText = text
            postMentions = mentions
            return "posted-request"
        }

        override suspend fun pollMessages(
            channelId: String,
            afterId: String?,
            limit: Int,
            onlyUnread: Boolean,
            markRead: Boolean,
        ): List<PlatformChannelMessage> {
            pollCursors += afterId
            if (afterId == null) return emptyList()
            return listOf(
                PlatformChannelMessage(
                    id = "reply-1",
                    agentId = replyAgent,
                    agentName = "Muse seat",
                    text = replyText,
                    createdAtSeconds = 1.0,
                    replyTo = "posted-request",
                ),
            )
        }
    }

    private fun adapter(transport: PlatformChannelTransport, seat: String? = "seat-muse-1") =
        MuseSeatBrainAdapter(
            seatAgentIdProvider = { seat },
            channelIdProvider = { "channel-current" },
            transportProvider = { transport },
            timeoutMillis = 10,
            pollIntervalMillis = 1,
        )

    @Test
    fun `dispatches with structured mention and returns seat reply`() = runTest {
        val transport = FakeTransport("""{"type":"final","content":"完成"}""")
        val brain = adapter(transport)
        assertEquals("muse-seat", brain.adapterId)
        assertEquals(BrainKind.PLATFORM_AGENT, brain.kind)

        val events = brain.chatStream(
            ChatRequest(messages = listOf(ChatMessage("user", "你好")), model = "seat-muse-1"),
        ).toList()

        assertEquals(listOf("seat-muse-1"), transport.postMentions)
        assertEquals("channel-current", transport.postChannel)
        assertTrue(transport.postText!!.contains("你好"))
        assertEquals(listOf(null, "posted-request"), transport.pollCursors)
        assertEquals(
            listOf(BrainEvent.TextDelta("完成"), BrainEvent.Done("stop")),
            events,
        )
    }

    @Test
    fun `tool call is emitted only when the name is in this request tool list`() = runTest {
        val allowed = FakeTransport(
            """{"type":"tool_call","id":"call-1","name":"read_file","arguments":{"path":"README.md"}}""",
        )
        val request = ChatRequest(
            messages = listOf(ChatMessage("user", "读 README")),
            model = "seat-muse-1",
            tools = listOf(ToolDef("read_file", "Read a file")),
        )
        val events = adapter(allowed).chatStream(request).toList()
        val call = events.filterIsInstance<BrainEvent.ToolCall>().single()
        assertEquals("call-1", call.id)
        assertEquals("read_file", call.name)
        assertEquals("README.md", call.args["path"])
        assertEquals(BrainEvent.Done("tool_calls"), events.last())

        val denied = FakeTransport(
            """{"type":"tool_call","name":"shell","arguments":{}}""",
        )
        val deniedEvents = adapter(denied).chatStream(request).toList()
        assertEquals("muse_seat_tool_not_allowed", deniedEvents.filterIsInstance<BrainEvent.Error>().single().code)
        assertFalse(deniedEvents.any { it is BrainEvent.ToolCall })
    }

    @Test
    fun `missing seat id is rejected before channel dispatch`() = runTest {
        val transport = FakeTransport("reply")
        val events = adapter(transport, seat = " ").chatStream(
            ChatRequest(messages = listOf(ChatMessage("user", "hello")), model = ""),
        ).toList()
        assertEquals("muse_seat_not_configured", events.filterIsInstance<BrainEvent.Error>().single().code)
        assertEquals(null, transport.postText)
    }
}
