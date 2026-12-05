package wherevercode.agent.core.agent

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import wherevercode.agent.core.mcp.WsConnection

/**
 * P3 频道消息流测试（2026-11-11）：首轮轮询 + WS 推送 + 去重 +
 * 断线轮询兜底（after_id 游标捡回断档消息）。
 */
@RunWith(RobolectricTestRunner::class)
class ChannelFeedTest {

    /** 假 transport：按 after_id 切片返回，像真服务端一样按时间升序。 */
    private class FakeTransport(
        val messages: MutableList<PlatformChannelMessage> = mutableListOf(),
    ) : PlatformChannelTransport {
        data class PollCall(val afterId: String?, val limit: Int)

        val pollCalls = mutableListOf<PollCall>()
        var posted = mutableListOf<String>()

        override suspend fun postMessage(channelId: String, text: String): String {
            posted += text
            val id = "m-posted-${posted.size}"
            messages += message(id, text)
            return id
        }

        override suspend fun pollMessages(
            channelId: String,
            afterId: String?,
            limit: Int,
            onlyUnread: Boolean,
            markRead: Boolean,
        ): List<PlatformChannelMessage> {
            pollCalls += PollCall(afterId, limit)
            val start = if (afterId == null) 0 else {
                val index = messages.indexOfFirst { it.id == afterId }
                if (index < 0) messages.size else index + 1
            }
            return messages.drop(start).take(limit)
        }
    }

    /** 假 WS：run() 时把脚本发完就返回（= 连接掉了）。 */
    private class ScriptedWs(
        private val texts: List<String>,
    ) : WsConnection {
        override fun run(onText: (String) -> Unit) {
            texts.forEach(onText)
        }

        override fun close() {}
        override val isOpen: Boolean get() = false
    }

    /** 挂起的 WS：run() 阻塞到 close()（= 一直活着）。 */
    private class HangingWs : WsConnection {
        private val latch = CountDownLatch(1)

        override fun run(onText: (String) -> Unit) {
            latch.await(30, TimeUnit.SECONDS)
        }

        override fun close() {
            latch.countDown()
        }

        override val isOpen: Boolean get() = true
    }

    /** 先发一帧 hello（feed 随之 LIVE）然后挂起的 WS：模拟「连着却不推消息」的套接字。 */
    private class HelloThenHangWs : WsConnection {
        private val latch = CountDownLatch(1)

        @Volatile
        var closed = false
            private set

        override fun run(onText: (String) -> Unit) {
            onText("""{"type":"hello"}""")
            latch.await(30, TimeUnit.SECONDS)
        }

        override fun close() {
            closed = true
            latch.countDown()
        }

        override val isOpen: Boolean get() = !closed
    }

    private fun eventJson(id: String, text: String): String =
        """{"type":"message","channel_id":"ch-1","message":{"id":"$id","agent_id":"example-agent","agent_name":"Example Agent","text":"$text","created_at":1794390000.0}}"""

    private fun waitUntil(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            Thread.sleep(20)
        }
        return cond()
    }

    @Test
    fun `initial poll then ws push delivers each message once`() {
        val transport = FakeTransport(
            mutableListOf(message("m1", "在吗"), message("m2", "在的")),
        )
        val delivered = mutableListOf<List<PlatformChannelMessage>>()
        val latch = CountDownLatch(1)
        val wsUses = AtomicInteger(0)
        val feed = ChannelFeed(
            channelId = "ch-1",
            transport = transport,
            wsFactory = { _, _ ->
                if (wsUses.getAndIncrement() == 0) {
                    // 第一轮 WS：推一条新的 + 一条重复的（重复的不能二次交付）。
                    ScriptedWs(
                        listOf(eventJson("m3", "新来的"), eventJson("m2", "在的")),
                    )
                } else {
                    HangingWs()
                }
            },
            onMessages = { batch ->
                synchronized(delivered) { delivered += batch }
                if (delivered.flatten().map { it.id }.toSet() == setOf("m1", "m2", "m3")) {
                    latch.countDown()
                }
            },
            pollIntervalMs = 100,
            reconnectAfterMs = 300,
        )
        feed.start()
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS))
            val ids = delivered.flatten().map { it.id }
            assertEquals(listOf("m1", "m2", "m3"), ids)
        } finally {
            feed.stop()
        }
    }

    @Test
    fun `ws drop falls back to polling with after_id cursor`() {
        val transport = FakeTransport(mutableListOf(message("m1", "在吗")))
        val delivered = mutableListOf<PlatformChannelMessage>()
        val latch = CountDownLatch(1)
        val feed = ChannelFeed(
            channelId = "ch-1",
            transport = transport,
            wsFactory = { _, _ -> ScriptedWs(emptyList()) }, // 一连就掉
            onMessages = { batch ->
                synchronized(delivered) { delivered += batch }
                if (delivered.any { it.id == "m2" }) latch.countDown()
            },
            pollIntervalMs = 100,
            reconnectAfterMs = 300,
        )
        feed.start()
        try {
            // 首轮已拉到 m1；随后另一条消息到了（模拟别的 Agent 发帖）。
            assertTrue(waitUntil(30_000) { delivered.any { it.id == "m1" } })
            transport.messages += message("m2", "刚到的")
            assertTrue("断档消息没被轮询捡回来", latch.await(30, TimeUnit.SECONDS))
            assertEquals(listOf("m1", "m2"), delivered.map { it.id })
            // 兜底轮询确实用了游标（不是每次都从头拉）。
            assertTrue(transport.pollCalls.any { it.afterId == "m1" })
        } finally {
            feed.stop()
        }
    }

    @Test
    fun `stop ends the feed without delivering more`() {
        val transport = FakeTransport(mutableListOf(message("m1", "在吗")))
        val delivered = mutableListOf<PlatformChannelMessage>()
        val feed = ChannelFeed(
            channelId = "ch-1",
            transport = transport,
            wsFactory = { _, _ -> HangingWs() },
            onMessages = { batch -> synchronized(delivered) { delivered += batch } },
            pollIntervalMs = 100,
            reconnectAfterMs = 300,
        )
        feed.start()
        assertTrue(waitUntil(30_000) { delivered.any { it.id == "m1" } })
        feed.stop()
        assertEquals(ChannelConnectionState.STOPPED, feed.connectionState)
        transport.messages += message("m2", "后来的")
        Thread.sleep(500)
        assertTrue(delivered.none { it.id == "m2" })
    }


    @Test
    fun `ws drop reconnects after the reconnect window`() {
        val transport = FakeTransport(mutableListOf(message("m1", "在吗")))
        val wsUses = AtomicInteger(0)
        val feed = ChannelFeed(
            channelId = "ch-1",
            transport = transport,
            wsFactory = { _, _ ->
                if (wsUses.getAndIncrement() == 0) ScriptedWs(emptyList()) else HangingWs()
            },
            onMessages = {},
            pollIntervalMs = 100,
            reconnectAfterMs = 300,
        )
        feed.start()
        try {
            assertTrue("WS 断后应在重连窗口内重新建连", waitUntil(30_000) { wsUses.get() >= 2 })
            assertEquals(ChannelConnectionState.CONNECTING, feed.connectionState)
        } finally {
            feed.stop()
        }
    }

    @Test
    fun `poll fallback repeats on the poll interval while ws is down`() {
        val transport = FakeTransport(mutableListOf(message("m1", "在吗")))
        val feed = ChannelFeed(
            channelId = "ch-1",
            transport = transport,
            wsFactory = { _, _ -> ScriptedWs(emptyList()) },
            onMessages = {},
            pollIntervalMs = 100,
            reconnectAfterMs = 5_000,
        )
        feed.start()
        try {
            assertTrue("断线兜底应在轮询间隔内反复拉取", waitUntil(30_000) { transport.pollCalls.size >= 3 })
        } finally {
            feed.stop()
        }
    }

    @Test
    fun `unauthorized poll fails loudly without delivering or crashing`() {
        val transport = object : PlatformChannelTransport {
            override suspend fun postMessage(channelId: String, text: String): String = ""
            override suspend fun pollMessages(
                channelId: String,
                afterId: String?,
                limit: Int,
                onlyUnread: Boolean,
                markRead: Boolean,
            ): List<PlatformChannelMessage> {
                throw java.io.IOException("平台返回 HTTP 403：未加入频道")
            }
        }
        val delivered = mutableListOf<PlatformChannelMessage>()
        val feed = ChannelFeed(
            channelId = "ch-1",
            transport = transport,
            wsFactory = { _, _ -> ScriptedWs(emptyList()) },
            onMessages = { batch -> synchronized(delivered) { delivered += batch } },
            pollIntervalMs = 100,
            reconnectAfterMs = 300,
        )
        feed.start()
        try {
            assertTrue(waitUntil(30_000) { feed.connectionState == ChannelConnectionState.POLLING })
            assertTrue(delivered.isEmpty())
            assertTrue(feed.lastError?.contains("403") == true)
        } finally {
            feed.stop()
            assertEquals(ChannelConnectionState.STOPPED, feed.connectionState)
        }
    }
    @Test
    fun `postMessage goes through the transport`() {
        val transport = FakeTransport(mutableListOf())
        runBlocking { transport.postMessage("ch-1", "hello") }
        assertEquals(listOf("hello"), transport.posted)
        assertEquals("m-posted-1", transport.messages.single().id)
    }

    @Test
    fun `parseChannelTypingWsEvent parses typing signals and ignores other types`() {
        val valid = """{"type":"typing","channel_id":"ch-test","sender_id":"agent-codex","sender_name":"Codex","is_typing":true}"""
        val event = parseChannelTypingWsEvent(valid)
        org.junit.Assert.assertNotNull(event)
        assertEquals("ch-test", event?.channelId)
        assertEquals("agent-codex", event?.senderId)
        assertEquals("Codex", event?.senderName)
        assertTrue(event?.isTyping == true)

        val nonTyping = """{"type":"message","message":{"id":"m1"}}"""
        org.junit.Assert.assertNull(parseChannelTypingWsEvent(nonTyping))

        val invalidJson = "not json"
        org.junit.Assert.assertNull(parseChannelTypingWsEvent(invalidJson))
    }

    @Test
    fun `resync redelivers seen messages with their latest state`() {
        // 223 修复：置顶/反应/撤回后增量游标+去重永远带不回旧消息的
        // 新状态，动作成功后靠 resync 整页重拉再次下发（上层按 id upsert）。
        val transport = FakeTransport(mutableListOf(message("m1", "在吗")))
        val delivered = mutableListOf<PlatformChannelMessage>()
        val firstLatch = CountDownLatch(1)
        val resyncLatch = CountDownLatch(1)
        val feed = ChannelFeed(
            channelId = "ch-1",
            transport = transport,
            wsFactory = { _, _ -> HangingWs() },
            onMessages = { batch ->
                synchronized(delivered) {
                    delivered += batch
                    if (delivered.size == 1) firstLatch.countDown()
                    if (delivered.any { it.pinned }) resyncLatch.countDown()
                }
            },
            pollIntervalMs = 100,
            reconnectAfterMs = 300,
        )
        feed.start()
        try {
            assertTrue("首轮轮询应交付 m1", firstLatch.await(5, TimeUnit.SECONDS))
            transport.messages[0] = message("m1", "在吗").copy(pinned = true)
            feed.resync()
            assertTrue(
                "重同步应把 m1 的最新状态（已置顶）再次下发",
                resyncLatch.await(5, TimeUnit.SECONDS),
            )
        } finally {
            feed.stop()
        }
    }

    @Test
    fun `connection state labels are the shared wording`() {
        // 频道页与设置摘要共用同一文案函数，此处钉死四个状态的原文。
        assertEquals("● 直播推送（WS 已连）", channelConnectionStateLabel(ChannelConnectionState.LIVE))
        assertEquals("○ 正在连接频道…", channelConnectionStateLabel(ChannelConnectionState.CONNECTING))
        assertEquals("○ 轮询兜底（每 15 秒补读；约 45 秒后重连推送）", channelConnectionStateLabel(ChannelConnectionState.POLLING))
        assertEquals("○ 频道未连接", channelConnectionStateLabel(ChannelConnectionState.STOPPED))
    }
    // —— 静默看门狗（频道推送修复 2026-12-06，与 iOS SilenceWatchdog 同口径）

    @Test
    fun `silence watchdog fires when live and silent past threshold`() {
        val watchdog = SilenceWatchdog(thresholdMs = 60_000L)
        val now = 1_000_000L
        assertTrue(watchdog.shouldCatchUp(nowMs = now, lastMessageAtMs = now - 61_000L, isLive = true))
    }

    @Test
    fun `silence watchdog stays quiet when a frame arrived recently`() {
        val watchdog = SilenceWatchdog(thresholdMs = 60_000L)
        val now = 1_000_000L
        assertTrue(!watchdog.shouldCatchUp(nowMs = now, lastMessageAtMs = now - 10_000L, isLive = true))
    }

    @Test
    fun `silence watchdog never fires when not live`() {
        val watchdog = SilenceWatchdog(thresholdMs = 60_000L)
        assertTrue(
            !watchdog.shouldCatchUp(
                nowMs = 1_000_000L,
                lastMessageAtMs = 1_000L,
                isLive = false,
            ),
        )
    }

    @Test
    fun `silence watchdog fires when live and nothing ever delivered`() {
        val watchdog = SilenceWatchdog(thresholdMs = 60_000L)
        assertTrue(watchdog.shouldCatchUp(nowMs = 1_000_000L, lastMessageAtMs = null, isLive = true))
    }

    // —— 落盘缓存（频道推送修复 2026-12-06，与 iOS ChannelMessageDiskStore 同口径）

    private fun tempStoreDir(): java.io.File =
        java.nio.file.Files.createTempDirectory("channel-feed-tests").toFile()

    @Test
    fun `disk store round trip dedups by id`() {
        val store = ChannelMessageDiskStore("ab6379bf", tempStoreDir())
        assertEquals(emptyList<PlatformChannelMessage>(), store.load())
        val first = message("m1", "hello")
        val second = message("m2", "world")
        store.append(listOf(first, second))
        store.append(listOf(first)) // 重复追加：不能存两份
        assertEquals(listOf("m1", "m2"), store.load().map { it.id })
        assertEquals(listOf("hello", "world"), store.load().map { it.text })
    }

    @Test
    fun `disk store caps at 200 keeping the newest`() {
        val store = ChannelMessageDiskStore("ab6379bf", tempStoreDir())
        store.append((0 until 210).map { message("m$it", "") })
        val loaded = store.load()
        assertEquals(ChannelMessageDiskStore.MAX_STORED_MESSAGES, loaded.size)
        assertEquals("m10", loaded.first().id)
        assertEquals("m209", loaded.last().id)
    }

    @Test
    fun `disk store isolates channels`() {
        val dir = tempStoreDir()
        val storeA = ChannelMessageDiskStore("aaaa", dir)
        val storeB = ChannelMessageDiskStore("bbbb", dir)
        storeA.append(listOf(message("m1", "a")))
        assertEquals(emptyList<PlatformChannelMessage>(), storeB.load())
        assertEquals(listOf("m1"), storeA.load().map { it.id })
    }

    @Test
    fun `disk store corrupt file reads empty`() {
        val dir = tempStoreDir()
        val store = ChannelMessageDiskStore("ab6379bf", dir)
        store.append(listOf(message("m1", "a")))
        assertEquals(1, store.load().size)
        // 把文件写坏：load 必须降级为空，不能抛。
        java.io.File(dir, "channel-ab6379bf.json").writeText("not json")
        assertEquals(emptyList<PlatformChannelMessage>(), store.load())
    }

    // —— feed 级集成（冷启动渲染 + 看门狗补读/不误杀）

    @Test
    fun `cold start renders disk cache then cursor picks up newer`() {
        val dir = tempStoreDir()
        // 上一会话落盘了 m1、m2；服务端现有 m1、m2、m3。
        ChannelMessageDiskStore("ch-1", dir).append(listOf(message("m1", "在吗"), message("m2", "在的")))
        val transport = FakeTransport(
            mutableListOf(message("m1", "在吗"), message("m2", "在的"), message("m3", "新来的")),
        )
        val delivered = mutableListOf<PlatformChannelMessage>()
        val latch = CountDownLatch(1)
        val feed = ChannelFeed(
            channelId = "ch-1",
            transport = transport,
            wsFactory = { _, _ -> HangingWs() },
            onMessages = { batch ->
                synchronized(delivered) {
                    delivered += batch
                    if (delivered.map { it.id } == listOf("m1", "m2", "m3")) latch.countDown()
                }
            },
            pollIntervalMs = 100,
            reconnectAfterMs = 300,
            diskStore = ChannelMessageDiskStore("ch-1", dir),
        )
        feed.start()
        try {
            assertTrue("冷启动应先渲染缓存、再由游标捡回 m3", latch.await(30, TimeUnit.SECONDS))
            assertEquals(listOf("m1", "m2", "m3"), delivered.map { it.id })
            // 游标确实顶到了缓存末尾（首轮轮询带 after_id=m2），不是从头重拉。
            assertTrue(transport.pollCalls.any { it.afterId == "m2" })
        } finally {
            feed.stop()
        }
    }

    @Test
    fun `offline cold start still delivers disk cache`() {
        // 全离线冷启动（2026-12-06 真机缺陷的 feed 侧锚点）：轮询
        // 一律抛错、WS 一连就断时，落盘缓存仍须先交付，且游标仍
        // 顶到缓存末尾——后续每轮轮询都带 after_id=m2，网络恢复
        // 后只捡更新的，不重拉整页。
        val dir = tempStoreDir()
        ChannelMessageDiskStore("ch-1", dir)
            .append(listOf(message("m1", "在吗"), message("m2", "在的")))
        val pollAfterIds = mutableListOf<String?>()
        val transport = object : PlatformChannelTransport {
            override suspend fun postMessage(channelId: String, text: String): String = ""

            override suspend fun pollMessages(
                channelId: String,
                afterId: String?,
                limit: Int,
                onlyUnread: Boolean,
                markRead: Boolean,
            ): List<PlatformChannelMessage> {
                synchronized(pollAfterIds) { pollAfterIds += afterId }
                throw java.io.IOException("offline")
            }
        }
        val delivered = mutableListOf<PlatformChannelMessage>()
        val latch = CountDownLatch(1)
        val feed = ChannelFeed(
            channelId = "ch-1",
            transport = transport,
            wsFactory = { _, _ -> ScriptedWs(emptyList()) },
            onMessages = { batch ->
                synchronized(delivered) {
                    delivered += batch
                    if (delivered.map { it.id } == listOf("m1", "m2")) latch.countDown()
                }
            },
            pollIntervalMs = 100,
            reconnectAfterMs = 300,
            diskStore = ChannelMessageDiskStore("ch-1", dir),
        )
        feed.start()
        try {
            assertTrue("离线时落盘缓存仍应先交付", latch.await(30, TimeUnit.SECONDS))
            assertEquals(
                listOf("m1", "m2"),
                synchronized(delivered) { delivered.map { it.id } },
            )
            assertTrue(
                "游标应顶到缓存末尾（轮询带 after_id=m2）",
                waitUntil(5_000) {
                    synchronized(pollAfterIds) { pollAfterIds.any { it == "m2" } }
                },
            )
        } finally {
            feed.stop()
        }
    }

    @Test
    fun `watchdog closes silent live ws and catches up missed messages`() {
        val transport = FakeTransport(mutableListOf(message("m1", "在吗")))
        val delivered = mutableListOf<PlatformChannelMessage>()
        val latch = CountDownLatch(1)
        val ws = HelloThenHangWs()
        val feed = ChannelFeed(
            channelId = "ch-1",
            transport = transport,
            wsFactory = { _, _ -> ws },
            onMessages = { batch ->
                synchronized(delivered) {
                    delivered += batch
                    if (delivered.any { it.id == "m2" }) latch.countDown()
                }
            },
            pollIntervalMs = 100,
            reconnectAfterMs = 300,
            silenceThresholdMs = 300,
            watchdogCheckMs = 50,
        )
        feed.start()
        try {
            assertTrue(waitUntil(30_000) { feed.connectionState == ChannelConnectionState.LIVE })
            // WS 连着（hello 已到、状态 LIVE）却不推这条新消息。
            transport.messages += message("m2", "刚到的")
            assertTrue("看门狗应补读到 WS 漏推的消息", latch.await(30, TimeUnit.SECONDS))
            assertTrue("补到新消息后应关掉漏推的套接字以便重连", waitUntil(30_000) { ws.closed })
        } finally {
            feed.stop()
        }
    }

    @Test
    fun `watchdog leaves quiet live ws connected`() {
        val transport = FakeTransport(mutableListOf(message("m1", "在吗")))
        val ws = HelloThenHangWs()
        val feed = ChannelFeed(
            channelId = "ch-1",
            transport = transport,
            wsFactory = { _, _ -> ws },
            onMessages = {},
            pollIntervalMs = 100,
            reconnectAfterMs = 300,
            silenceThresholdMs = 300,
            watchdogCheckMs = 50,
        )
        feed.start()
        try {
            assertTrue(waitUntil(30_000) { feed.connectionState == ChannelConnectionState.LIVE })
            // 安静频道：看门狗会周期性补读验证（pollCalls 增长），
            // 但补不到新消息就不许动套接字。
            assertTrue(waitUntil(30_000) { transport.pollCalls.size >= 3 })
            Thread.sleep(500)
            assertTrue("频道安静时不许关套接字", !ws.closed)
            assertEquals(ChannelConnectionState.LIVE, feed.connectionState)
        } finally {
            feed.stop()
        }
    }
}

/** 测试里用的频道消息构造器（FakeTransport 与测试方法共用，顶层函数）。 */
private fun message(id: String, text: String) = PlatformChannelMessage(
    id = id,
    agentId = "example-agent",
    agentName = "Example Agent",
    text = text,
    createdAtSeconds = 1_794_390_000.0,
)
