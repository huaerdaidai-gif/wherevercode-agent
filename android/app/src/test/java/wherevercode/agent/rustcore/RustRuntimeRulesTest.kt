package wherevercode.agent.rustcore

import java.io.File
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RustRuntimeRulesTest {
    @After
    fun tearDown() {
        RustRuntimeRules.judgeOverride = null
        RustRuntimeRules.close()
    }

    /** Records every judge call; returns deterministic verdicts. */
    private class FakeJudge : RustRuntimeJudge {
        val calls = mutableListOf<String>()
        var openedRoot: String? = null

        override fun open(rootPath: String): Boolean {
            calls += "open"
            openedRoot = rootPath
            return true
        }

        override fun status(): String = "status-ok"
        override fun close(): Boolean = true

        override fun relayVerdict(
            channelId: String,
            messageId: String,
            consumerSeatId: String,
            nowMs: Long,
        ): Boolean? = when (messageId) {
            "fresh" -> true
            "dup" -> false
            else -> null
        }

        override fun hostSubmit(key: String, payload: ByteArray, deadlineMs: Long, nowMs: Long): String {
            calls += "hostSubmit:$key"
            return "$key:queued::duplicate=false:"
        }

        override fun hostRunNext(nowMs: Long): String = "k:finished:completed:duplicate=false:validated"
        override fun hostCancel(key: String): Boolean = key == "k"
        override fun hostPending(): List<String> = listOf("k")
        override fun asyncSubmit(key: String, payload: ByteArray, deadlineMs: Long, nowMs: Long): String {
            calls += "asyncSubmit:$key"
            return "$key:queued::duplicate=false:"
        }

        override fun asyncGet(key: String): String = "$key:finished:completed:duplicate=false:validated"
        override fun asyncCancel(key: String): Boolean = true
        override fun auditAppend(atMs: Long, actor: String, action: String, detail: String): Long = 7L
        override fun taskStart(agentId: String, goal: String, projectId: String, nowMs: Long): String =
            "task-1"

        override fun taskCount(): Long = 3L
        override fun inboxOffer(channelId: String, messageId: String, seatId: String): Boolean =
            messageId == "fresh"

        override fun inboxOfferMention(
            channelId: String,
            messageId: String,
            fromSeat: String,
            targets: List<String>,
            sentAtMs: Long,
            seatId: String,
        ): Boolean {
            calls += "mention:$seatId"
            return true
        }

        override fun handSubmit(
            atMs: Long,
            commandId: String,
            actor: String,
            label: String,
            packageName: String,
            dangerous: Boolean,
            userConfirmed: Boolean,
        ): String = when {
            label.startsWith("denied") -> "denied:EmergencyStop"
            dangerous && !userConfirmed -> "needs_confirmation"
            else -> "executed:validated:$label"
        }

        override fun handEmergencyStop(atMs: Long, actor: String): Boolean = true
        override fun handResetStop(atMs: Long, actor: String): Boolean = true
        override fun gatewayDecide(
            host: String,
            cnDirect: Boolean,
            foreignNode: Boolean,
            adBlock: Boolean,
            userRules: List<Pair<String, String>>,
        ): String = "direct"

        override fun gatewaySetSubscription(name: String, nodeNames: List<String>): Boolean {
            calls += "setSubscription:$name:${nodeNames.size}"
            return true
        }

        override fun gatewaySelect(failover: Boolean): Long = if (failover) 1L else 0L
        override fun gatewayMarkHealth(index: Int, success: Boolean): Boolean = success
        override fun tcpBind(addr: String, capacity: Int): String = "127.0.0.1:19001"
        override fun tcpRecv(timeoutMs: Long): ByteArray = "frame".encodeToByteArray()
        override fun tcpConnect(addr: String): String = addr
        override fun tcpSend(payload: ByteArray): Boolean = true
        override fun frameRoundtrip(payload: ByteArray): ByteArray = payload
    }

    @Test
    fun freshDuplicateAndFallback() {
        RustRuntimeRules.judgeOverride = FakeJudge()
        assertEquals(true, RustRuntimeRules.relayVerdict("c", "fresh", "s", 1L))
        assertEquals(false, RustRuntimeRules.relayVerdict("c", "dup", "s", 1L))
        assertNull(RustRuntimeRules.relayVerdict("c", "other", "s", 1L))
    }

    @Test
    fun invalidAndThrowingJudgeFallBack() {
        RustRuntimeRules.judgeOverride = FakeJudge()
        assertNull(RustRuntimeRules.relayVerdict("", "m", "s", 1L))
        assertNull(RustRuntimeRules.relayVerdict("c", "m", "s", -1L))
        RustRuntimeRules.judgeOverride = object : RustRuntimeJudge {
            override fun relayVerdict(
                channelId: String,
                messageId: String,
                consumerSeatId: String,
                nowMs: Long,
            ): Boolean? = throw IllegalStateException("boom")

            override fun hostSubmit(
                key: String,
                payload: ByteArray,
                deadlineMs: Long,
                nowMs: Long,
            ): String? = throw IllegalStateException("boom")
        }
        assertNull(RustRuntimeRules.relayVerdict("c", "m", "s", 1L))
        assertNull(RustRuntimeRules.hostSubmit("k", byteArrayOf(1), nowMs = 1L))
    }

    @Test
    fun uninitialisedFallsBackWithoutJudge() {
        RustRuntimeRules.judgeOverride = null
        RustRuntimeRules.close()
        assertNull(RustRuntimeRules.status())
        assertNull(RustRuntimeRules.hostSubmit("k", byteArrayOf(1), nowMs = 1L))
        assertNull(RustRuntimeRules.taskCount())
        assertNull(RustRuntimeRules.handSubmit(1L, "c1", "a", "screen_click", "p", false, true))
        assertNull(RustRuntimeRules.frameRoundtrip(byteArrayOf(1)))
        assertNull(RustRuntimeRules.tcpLoopbackShadow(byteArrayOf(1)))
    }

    @Test
    fun initInjectsFilesDirRootAndOpens() {
        val fake = FakeJudge()
        RustRuntimeRules.judgeOverride = fake
        val filesDir = File("/data/data/wherevercode.agent/files")
        assertEquals(true, RustRuntimeRules.init(filesDir))
        assertEquals(
            File(filesDir, "wc-runtime").absolutePath,
            fake.openedRoot,
        )
        assertTrue(RustRuntimeRules.isInitialised())
        assertEquals(true, RustRuntimeRules.close())
    }

    @Test
    fun allJudgeMethodsRoundTripThroughRules() {
        val fake = FakeJudge()
        RustRuntimeRules.judgeOverride = fake
        assertEquals("status-ok", RustRuntimeRules.status())
        assertTrue(RustRuntimeRules.hostSubmit("k", "ping".encodeToByteArray(), nowMs = 1L)!!
            .startsWith("k:queued"))
        assertTrue(RustRuntimeRules.hostRunNext(2L)!!.contains("completed"))
        assertEquals(true, RustRuntimeRules.hostCancel("k"))
        assertEquals(false, RustRuntimeRules.hostCancel("other"))
        assertEquals(listOf("k"), RustRuntimeRules.hostPending())
        assertTrue(RustRuntimeRules.asyncSubmit("a", "pong".encodeToByteArray(), nowMs = 1L)!!
            .startsWith("a:queued"))
        assertTrue(RustRuntimeRules.asyncGet("a")!!.contains("completed"))
        assertEquals(true, RustRuntimeRules.asyncCancel("a"))
        assertEquals(7L, RustRuntimeRules.auditAppend(1L, "actor", "act", "detail"))
        assertEquals("task-1", RustRuntimeRules.taskStart("agent", "goal", "proj", 1L))
        assertEquals(3L, RustRuntimeRules.taskCount())
        assertEquals(true, RustRuntimeRules.inboxOffer("c", "fresh", "s"))
        assertEquals(
            true,
            RustRuntimeRules.inboxOfferMention("c", "m", "from", listOf("s"), 1L, "s"),
        )
        assertEquals(
            "executed:validated:screen_click",
            RustRuntimeRules.handSubmit(1L, "c1", "a", "screen_click", "p", false, true),
        )
        assertEquals(
            "needs_confirmation",
            RustRuntimeRules.handSubmit(1L, "c2", "a", "screen_app_uninstall", "p", true, false),
        )
        assertTrue(
            RustRuntimeRules.handSubmit(1L, "c3", "a", "denied_x", "p", false, true)!!
                .startsWith("denied"),
        )
        assertEquals(true, RustRuntimeRules.handEmergencyStop(1L, "human"))
        assertEquals(true, RustRuntimeRules.handResetStop(2L, "human"))
        assertEquals(
            "direct",
            RustRuntimeRules.gatewayDecide("example.com", true, true, false, emptyList()),
        )
        assertEquals(true, RustRuntimeRules.gatewaySetSubscription("sub", listOf("n1", "n2")))
        assertEquals(0L, RustRuntimeRules.gatewaySelect(false))
        assertEquals(1L, RustRuntimeRules.gatewaySelect(true))
        assertEquals(true, RustRuntimeRules.gatewayMarkHealth(0, true))
        assertEquals(false, RustRuntimeRules.gatewayMarkHealth(1, false))
        assertEquals("127.0.0.1:19001", RustRuntimeRules.tcpBind("127.0.0.1:0"))
        assertArrayEquals(
            "frame".encodeToByteArray(),
            RustRuntimeRules.tcpRecv(10L),
        )
        assertEquals("127.0.0.1:19001", RustRuntimeRules.tcpConnect("127.0.0.1:19001"))
        assertEquals(true, RustRuntimeRules.tcpSend(byteArrayOf(1)))
        // Loopback shadow uses the bound address, never a peer.
        assertEquals(true, RustRuntimeRules.tcpLoopbackShadow(byteArrayOf(2)))
        assertArrayEquals(
            byteArrayOf(3, 4),
            RustRuntimeRules.frameRoundtrip(byteArrayOf(3, 4)),
        )
        assertTrue(fake.calls.contains("setSubscription:sub:2"))
    }

    @Test
    fun invalidInputsFallBackBeforeJudge() {
        RustRuntimeRules.judgeOverride = FakeJudge()
        assertNull(RustRuntimeRules.hostSubmit("", byteArrayOf(1), nowMs = 1L))
        assertNull(RustRuntimeRules.hostSubmit("k", ByteArray(0), nowMs = 1L))
        assertNull(RustRuntimeRules.asyncSubmit("k", ByteArray(65_537), nowMs = 1L))
        assertNull(RustRuntimeRules.auditAppend(-1L, "a", "act", "d"))
        assertNull(RustRuntimeRules.auditAppend(1L, "", "act", "d"))
        assertNull(RustRuntimeRules.taskStart("", "goal", "p", 1L))
        assertNull(RustRuntimeRules.inboxOfferMention("c", "m", "f", emptyList(), 1L, "s"))
        assertNull(RustRuntimeRules.handSubmit(1L, "", "a", "screen_click", "p", false, true))
        assertNull(RustRuntimeRules.gatewayDecide("", true, true, false, emptyList()))
        assertNull(RustRuntimeRules.gatewaySetSubscription("sub", emptyList()))
        assertNull(RustRuntimeRules.gatewayMarkHealth(-1, true))
        assertNull(RustRuntimeRules.tcpBind("", 256))
        assertNull(RustRuntimeRules.tcpSend(ByteArray(0)))
        assertNull(RustRuntimeRules.frameRoundtrip(ByteArray(0)))
    }
}
