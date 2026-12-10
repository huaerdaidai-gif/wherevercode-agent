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
        private val replyTo: String? = "posted-request",
        private val postedId: String = "posted-request",
        private val earlierReplies: List<Pair<String, String?>> = emptyList(),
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
            return postedId
        }

        override suspend fun pollMessages(
            channelId: String,
            afterId: String?,
            limit: Int,
            onlyUnread: Boolean,
            markRead: Boolean,
        ): List<PlatformChannelMessage> {
            pollCursors += afterId
            if (afterId == null) return listOf(
                PlatformChannelMessage("baseline", "", "", "", 0.0, null),
            )
            val requestId = Regex("""request_id=([A-Za-z0-9-]+)""")
                .find(postText.orEmpty())?.groupValues?.get(1).orEmpty()
            fun message(id: String, text: String, parent: String?) = PlatformChannelMessage(
                id = id,
                agentId = replyAgent,
                agentName = "Muse seat",
                text = text.replace("__REQUEST_ID__", requestId),
                createdAtSeconds = 1.0,
                replyTo = parent,
            )
            return earlierReplies.mapIndexed { index, (text, parent) ->
                message("interleaved-$index", text, parent)
            } + message("reply-1", replyText, replyTo)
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
    fun `interleaved null reply from another request cannot cross into this request`() = runTest {
        val transport = FakeTransport(
            replyText = """{"request_id":"__REQUEST_ID__","type":"final","content":"answer B"}""",
            replyTo = null,
            earlierReplies = listOf(
                """{"request_id":"request-A","type":"final","content":"answer A"}""" to null,
            ),
        )
        val events = adapter(transport).chatStream(
            ChatRequest(messages = listOf(ChatMessage("user", "request B")), model = "seat-muse-1"),
        ).toList()
        assertEquals(
            listOf(BrainEvent.TextDelta("answer B"), BrainEvent.Done("stop")),
            events,
        )
    }

    @Test
    fun `posted reply with a conflicting request id is rejected`() = runTest {
        val transport = FakeTransport(
            replyText = """{\"request_id\":\"request-A\",\"type\":\"final\",\"content\":\"wrong\"}""",
        )
        val events = adapter(transport).chatStream(
            ChatRequest(messages = listOf(ChatMessage("user", "request B")), model = "seat-muse-1"),
        ).toList()

        assertEquals("muse_seat_timeout", events.filterIsInstance<BrainEvent.Error>().single().code)
        assertFalse(events.any { it is BrainEvent.TextDelta })
    }

    @Test
    fun `missing posted id accepts only an exact request id echo`() = runTest {
        val matching = FakeTransport(
            replyText = """{"request_id":"__REQUEST_ID__","type":"final","content":"matched"}""",
            replyTo = null,
            postedId = "",
        )
        val matchedEvents = adapter(matching).chatStream(
            ChatRequest(messages = listOf(ChatMessage("user", "hello")), model = "seat-muse-1"),
        ).toList()
        assertEquals(listOf(BrainEvent.TextDelta("matched"), BrainEvent.Done("stop")), matchedEvents)

        val unrelated = FakeTransport(
            replyText = """{"request_id":"request-A","type":"final","content":"wrong"}""",
            replyTo = null,
            postedId = "",
        )
        val unrelatedEvents = adapter(unrelated).chatStream(
            ChatRequest(messages = listOf(ChatMessage("user", "request B")), model = "seat-muse-1"),
        ).toList()
        assertEquals("muse_seat_timeout", unrelatedEvents.filterIsInstance<BrainEvent.Error>().single().code)
        assertFalse(unrelatedEvents.any { it is BrainEvent.TextDelta })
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
