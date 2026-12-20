package wherevercode.agent.core.webseat

import java.io.File
import java.nio.file.Files
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WebSeat 诊断上报（350）行为夹具：阶段事件形状、脱敏出口、
 * screen_state UNKNOWN 不推断、持久队列、按席位分组批量上传
 * 与失败续传、回帖防重复判定。纯 JVM，不碰 Android。
 */
class WebSeatDiagTest {

    private fun tempDir(): File =
        Files.createTempDirectory("webseat-diag-test").toFile()

    private fun event(
        id: String,
        seatId: String = "claude-web-1",
        type: WebSeatDiagEventType = WebSeatDiagEventType.POLL_RESPONSE,
    ) = WebSeatDiagEvent(
        eventId = id,
        tsMs = 1_700_000_000_000L,
        type = type,
        seatId = seatId,
        providerId = "claude",
        driverId = "claude-web",
        outcome = "ok",
        screenState = WebSeatScreenState.OFF,
        counts = mapOf("messages" to 2),
    )

    @Test
    fun stageEventNamesCoverAllSevenStages() {
        // Claude poll 链路必备事件名逐字锁定，服务端按此名收。
        assertEquals(
            WebSeatDiagStage.POLL,
            WebSeatDiagEventType.valueOf("POLL_SCHEDULED").stage,
        )
        assertEquals(
            WebSeatDiagStage.POLL,
            WebSeatDiagEventType.valueOf("POLL_STARTED").stage,
        )
        assertEquals(
            WebSeatDiagStage.POLL,
            WebSeatDiagEventType.valueOf("POLL_RESPONSE").stage,
        )
        assertEquals(
            WebSeatDiagStage.CLAIM,
            WebSeatDiagEventType.valueOf("CLAIM_SUBMITTED").stage,
        )
        val stages = WebSeatDiagEventType.values().map { it.stage }.toSet()
        assertEquals(WebSeatDiagStage.values().toSet(), stages)
    }

    @Test
    fun sanitizeNeverLetsRawTextOrCookieOut() {
        val raw = "机主原文 secret cookie=abc123 这是一条消息正文"
        val json = WebSeatDiagEvent(
            eventId = "evt-1",
            tsMs = 1L,
            type = WebSeatDiagEventType.TYPE_RESULT,
            seatId = "claude-web-1",
            providerId = "claude",
            driverId = "claude-web",
            channelId = raw,
            messageId = raw,
            outcome = "ok $raw",
            claimState = raw,
            errorCode = raw,
            counts = mapOf("typed_chars" to 12, "bad key $raw" to 3),
        ).toJson()
        val wire = json.toString()
        assertFalse(wire.contains("secret"))
        assertFalse(wire.contains("cookie"))
        assertFalse(wire.contains("消息正文"))
        // 不像编号的值只剩哈希前缀，可关联不可读。
        assertTrue(json.getString("channel_id").startsWith("h:"))
        assertEquals("unknown", json.getString("outcome"))
        assertFalse(json.has("claim_state"))
        assertFalse(json.has("error_code"))
        assertEquals(12, json.getJSONObject("counts").getInt("typed_chars"))
        assertEquals(1, json.getJSONObject("counts").length())
    }

    @Test
    fun safeIdAndCodeShapes() {
        assertEquals("msg-123_abc:def", WebSeatDiagSanitize.safeId("msg-123_abc:def"))
        assertNull(WebSeatDiagSanitize.safeId(""))
        assertNull(WebSeatDiagSanitize.safeId(null))
        assertTrue(
            WebSeatDiagSanitize.safeId("hello world")!!.startsWith("h:"),
        )
        assertEquals("claimed", WebSeatDiagSanitize.safeCode("Claimed"))
        assertNull(WebSeatDiagSanitize.safeCode("not a code"))
        assertEquals(
            "ioexception",
            WebSeatDiagSanitize.errorCodeOf(java.io.IOException("原文消息")),
        )
    }

    @Test
    fun screenStateUnknownIsNeverInferred() {
        assertEquals(
            WebSeatScreenState.UNKNOWN,
            WebSeatScreenState.fromWire(null),
        )
        assertEquals(
            WebSeatScreenState.UNKNOWN,
            WebSeatScreenState.fromWire("foreground"),
        )
        assertEquals(WebSeatScreenState.OFF, WebSeatScreenState.fromWire("off"))

        val dir = tempDir()
        val queue = WebSeatDiagQueue(dir)
        // 默认无探测：UNKNOWN，不按任何信号猜亮/熄。
        val reporter = WebSeatDiagReporter(
            queue = queue,
            endpointProvider = { "" },
            bearerProvider = { null },
            sender = { _, _, _ -> "{}" },
        )
        reporter.record(
            WebSeatDiagEventType.POLL_STARTED,
            seatId = "claude-web-1", providerId = "claude",
            driverId = "claude-web", outcome = "started",
        )
        // 探测抛错：同样 UNKNOWN。
        val throwing = WebSeatDiagReporter(
            queue = queue,
            endpointProvider = { "" },
            bearerProvider = { null },
            sender = { _, _, _ -> "{}" },
            screenStateProvider = { throw IllegalStateException("no probe") },
        )
        throwing.record(
            WebSeatDiagEventType.POLL_RESPONSE,
            seatId = "claude-web-1", providerId = "claude",
            driverId = "claude-web", outcome = "ok",
        )
        val events = queue.peek(10)
        assertEquals(2, events.size)
        assertTrue(events.all { it.screenState == WebSeatScreenState.UNKNOWN })
        assertTrue(
            events.all {
                it.toJson().getString("screen_state") == "unknown"
            },
        )
    }

    @Test
    fun queuePersistsAcrossInstancesAndAckIsPartial() {
        val dir = tempDir()
        val first = WebSeatDiagQueue(dir)
        first.append(event("e1"))
        first.append(event("e2"))
        first.append(event("e3"))
        // 新实例（模拟进程重启）原样读回，续传不丢。
        val reopened = WebSeatDiagQueue(dir)
        assertEquals(
            listOf("e1", "e2", "e3"),
            reopened.peek(10).map { it.eventId },
        )
        reopened.ack(setOf("e1", "e3"))
        assertEquals(listOf("e2"), WebSeatDiagQueue(dir).peek(10).map { it.eventId })
        assertEquals(1, reopened.size())
    }

    @Test
    fun queueSkipsCorruptLinesAndTrimsOldestWithDroppedCount() {
        val dir = tempDir()
        val queue = WebSeatDiagQueue(dir, maxEvents = 3)
        queue.append(event("e1"))
        File(dir, WebSeatDiagQueue.QUEUE_FILE_NAME)
            .appendText("not-json{{{\n", Charsets.UTF_8)
        queue.append(event("e2"))
        queue.append(event("e3"))
        queue.append(event("e4"))
        // 上限 3：最旧 e1 被丢，损坏行不计数也不卡队列。
        assertEquals(
            listOf("e2", "e3", "e4"),
            queue.peek(10).map { it.eventId },
        )
        assertEquals(1L, queue.droppedCount())
        assertEquals(1L, WebSeatDiagQueue(dir).droppedCount())
    }

    @Test
    fun diagEndpointDerivation() {
        assertEquals(
            "https://platform.example.com/api/open/v1/webseat-diag",
            WebSeatDiagReporter.diagEndpoint(
                "https://platform.example.com/api/open/v1/mcp"),
        )
        assertEquals(
            "http://192.168.1.4:8765/api/open/v1/webseat-diag",
            WebSeatDiagReporter.diagEndpoint(
                "http://192.168.1.4:8765/api/open/v1/mcp"),
        )
        assertNull(WebSeatDiagReporter.diagEndpoint(""))
        assertNull(WebSeatDiagReporter.diagEndpoint(null))
        assertNull(WebSeatDiagReporter.diagEndpoint("not a url"))
        // 凭证进 URL 的形状拒绝，绝不把令牌拼进地址。
        assertNull(
            WebSeatDiagReporter.diagEndpoint(
                "https://user:pass@platform.example.com/api/open/v1/mcp"),
        )
    }

    @Test
    fun flushGroupsBySeatWithOwnBearerAndAcksOnlyOnSuccess() {
        val dir = tempDir()
        val queue = WebSeatDiagQueue(dir)
        queue.append(event("a1", seatId = "claude-web-1"))
        queue.append(event("b1", seatId = "gpt-web-1"))
        queue.append(event("a2", seatId = "claude-web-1"))
        val sent = mutableListOf<Triple<String, String, JSONObject>>()
        val reporter = WebSeatDiagReporter(
            queue = queue,
            endpointProvider = { "https://h.example/api/open/v1/mcp" },
            bearerProvider = { seatId -> "bearer-for-$seatId" },
            sender = { url, bearer, body ->
                sent.add(Triple(url, bearer, JSONObject(body)))
                """{"ok":true}"""
            },
            nowMs = { 5_000L },
        )
        assertEquals(3, reporter.flush())
        assertEquals(0, queue.size())
        assertEquals(2, sent.size)
        assertTrue(sent.all {
            it.first == "https://h.example/api/open/v1/webseat-diag"
        })
        val claudeBatch = sent.first { it.second == "bearer-for-claude-web-1" }
        assertEquals(1, claudeBatch.third.getInt("schema_version"))
        assertEquals(
            listOf("a1", "a2"),
            (0 until claudeBatch.third.getJSONArray("events").length()).map {
                claudeBatch.third.getJSONArray("events")
                    .getJSONObject(it).getString("event_id")
            },
        )
        // 令牌只进请求头参数，请求体里没有令牌。
        assertFalse(claudeBatch.third.toString().contains("bearer-for"))
    }

    @Test
    fun flushFailureRetainsQueueAndRetriesAfterBackoff() {
        val dir = tempDir()
        val queue = WebSeatDiagQueue(dir)
        queue.append(event("e1"))
        var now = 0L
        var attempts = 0
        val reporter = WebSeatDiagReporter(
            queue = queue,
            endpointProvider = { "https://h.example/api/open/v1/mcp" },
            bearerProvider = { "bearer-x" },
            sender = { _, _, _ ->
                attempts += 1
                if (attempts < 3) throw java.io.IOException("HTTP 404")
                """{"ok":true}"""
            },
            nowMs = { now },
        )
        // 服务端未上线 404：整批保留，不删。
        assertEquals(0, reporter.flushIfDue())
        assertEquals(1, queue.size())
        // 退避期内不重试（积压未达批大小）。
        now = 10_000L
        assertEquals(0, reporter.flushIfDue())
        assertEquals(1, attempts)
        // 退避到期续传；再失败退避翻倍。
        now = 30_000L
        assertEquals(0, reporter.flushIfDue())
        assertEquals(2, attempts)
        assertEquals(1, queue.size())
        now = 30_000L + 59_000L
        assertEquals(0, reporter.flushIfDue())
        assertEquals(2, attempts)
        now = 30_000L + 60_000L
        assertEquals(1, reporter.flushIfDue())
        assertEquals(3, attempts)
        assertEquals(0, queue.size())
    }

    @Test
    fun flushHonoursRetryAfterAndMissingBearerRetainsOnlyThatSeat() {
        val dir = tempDir()
        val queue = WebSeatDiagQueue(dir)
        queue.append(event("a1", seatId = "claude-web-1"))
        queue.append(event("b1", seatId = "gpt-web-1"))
        var now = 0L
        val reporter = WebSeatDiagReporter(
            queue = queue,
            endpointProvider = { "https://h.example/api/open/v1/mcp" },
            bearerProvider = { seatId ->
                if (seatId == "claude-web-1") "bearer-a" else null
            },
            sender = { _, _, _ -> """{"ok":true}""" },
            nowMs = { now },
        )
        assertEquals(1, reporter.flush())
        // 无令牌席位的事件保留，等令牌可用再传。
        assertEquals(listOf("b1"), queue.peek(10).map { it.eventId })

        assertEquals(30_000L, WebSeatDiagReporter.backoffMs(1))
        assertEquals(60_000L, WebSeatDiagReporter.backoffMs(2))
        assertEquals(
            WebSeatDiagReporter.MAX_BACKOFF_MS,
            WebSeatDiagReporter.backoffMs(99),
        )

        val dir2 = tempDir()
        val queue2 = WebSeatDiagQueue(dir2)
        queue2.append(event("e1"))
        var attempts = 0
        val limited = WebSeatDiagReporter(
            queue = queue2,
            endpointProvider = { "https://h.example/api/open/v1/mcp" },
            bearerProvider = { "bearer-x" },
            sender = { _, _, _ ->
                attempts += 1
                throw IllegalStateException("HTTP 429")
            },
            nowMs = { now },
            retryAfterMsOf = { 120_000L },
        )
        now = 0L
        assertEquals(0, limited.flushIfDue())
        now = 60_000L
        assertEquals(0, limited.flushIfDue())
        assertEquals(1, attempts)
        now = 120_000L
        limited.flushIfDue()
        assertEquals(2, attempts)
        assertEquals(1, queue2.size())
    }

    @Test
    fun backlogDoesNotBypassFailureBackoff() {
        val dir = tempDir()
        val queue = WebSeatDiagQueue(dir)
        queue.append(event("e1"))
        queue.append(event("e2"))
        var now = 0L
        var attempts = 0
        val reporter = WebSeatDiagReporter(
            queue = queue,
            endpointProvider = { "https://h.example/api/open/v1/mcp" },
            bearerProvider = { "bearer-x" },
            sender = { _, _, _ ->
                attempts += 1
                throw java.io.IOException("HTTP 503")
            },
            nowMs = { now },
            batchSize = 2,
        )
        assertEquals(0, reporter.flushIfDue())
        assertEquals(1, attempts)
        // 积压已达批大小，但失败退避期内不许重试锤服务端。
        now = 3_000L
        assertEquals(0, reporter.flushIfDue())
        assertEquals(1, attempts)
        now = 30_000L
        reporter.flushIfDue()
        assertEquals(2, attempts)
        assertEquals(2, queue.size())
    }

    @Test
    fun blankEndpointRetainsQueue() {
        val dir = tempDir()
        val queue = WebSeatDiagQueue(dir)
        queue.append(event("e1"))
        val reporter = WebSeatDiagReporter(
            queue = queue,
            endpointProvider = { "" },
            bearerProvider = { "bearer-x" },
            sender = { _, _, _ -> throw AssertionError("must not send") },
        )
        assertEquals(0, reporter.flush())
        assertEquals(1, queue.size())
    }

    @Test
    fun replyDedupNeedsAllChunksFromSelfUnrecalled() {
        val self = setOf("claude", "claude-web-1")
        val refs = listOf(
            WebSeatReplyRef("trigger-1", "claude"),
            WebSeatReplyRef("trigger-1", "claude"),
            WebSeatReplyRef("trigger-1", "chatgpt"),
            WebSeatReplyRef("other", "claude"),
            WebSeatReplyRef("trigger-1", "claude", recalled = true),
            WebSeatReplyRef(null, "claude"),
        )
        assertEquals(
            2,
            WebSeatReplyDedup.existingReplyCount(refs, "trigger-1", self),
        )
        // 分片齐（2/2）跳过重发；分片不全（2/3）不跳，靠
        // effectKey 补齐缺片。
        assertTrue(
            WebSeatReplyDedup.alreadyReplied(refs, "trigger-1", self, 2),
        )
        assertFalse(
            WebSeatReplyDedup.alreadyReplied(refs, "trigger-1", self, 3),
        )
        assertFalse(
            WebSeatReplyDedup.alreadyReplied(emptyList(), "trigger-1", self, 1),
        )
        assertFalse(
            WebSeatReplyDedup.alreadyReplied(refs, "trigger-1", self, 0),
        )
    }

    @Test
    fun replyDedupIgnoresClaimNoticeButCountsRealReply() {
        val self = setOf("claude", "claude-web")
        // Only a server timeout notice (source=claim_notice,
        // reply_to the trigger, authored as this seat): the late
        // real reply must NOT be skipped.
        val noticeOnly = listOf(
            WebSeatReplyRef(
                "trigger-1", "claude", source = "claim_notice"),
        )
        assertFalse(
            WebSeatReplyDedup.alreadyReplied(
                noticeOnly, "trigger-1", self, 1),
        )
        assertEquals(
            0,
            WebSeatReplyDedup.existingReplyCount(
                noticeOnly, "trigger-1", self),
        )
        // Notice plus a real reply: already replied, skip.
        val noticeAndReal = noticeOnly + WebSeatReplyRef(
            "trigger-1", "claude-web")
        assertTrue(
            WebSeatReplyDedup.alreadyReplied(
                noticeAndReal, "trigger-1", self, 1),
        )
        // Any *_notice system source is excluded the same way.
        assertTrue(WebSeatReplyDedup.isSystemNotice("claim_notice"))
        assertTrue(WebSeatReplyDedup.isSystemNotice("system_notice"))
        assertFalse(WebSeatReplyDedup.isSystemNotice(null))
        assertFalse(WebSeatReplyDedup.isSystemNotice("webseat"))
    }

    @Test
    fun duplicateReplyErrorRecognisedFor409Closeout() {
        assertTrue(
            WebSeatReplyDedup.isDuplicateReplyError(
                "409 duplicate_reply: already replied"),
        )
        assertTrue(
            WebSeatReplyDedup.isDuplicateReplyError(
                "这条消息已被本席位回复（duplicate）"),
        )
        assertFalse(
            WebSeatReplyDedup.isDuplicateReplyError("claim_stale"),
        )
        assertFalse(WebSeatReplyDedup.isDuplicateReplyError(null))
    }

    @Test
    fun sensitiveCodesDroppedAndDurationClampedToServerCap() {
        // 含敏感词的码服务端整条拒，客户端先丢码保事件。
        assertNull(WebSeatDiagSanitize.safeCode("token_expired"))
        assertNull(WebSeatDiagSanitize.safeCode("cookie_missing"))
        assertEquals("ioexception", WebSeatDiagSanitize.safeCode("ioexception"))
        val json = event("e1").copy(durationMs = 99_000_000L).toJson()
        assertEquals(3_600_000L, json.getLong("duration_ms"))
    }

    @Test
    fun rejectedCountSurfacedButBatchStillAcked() {
        val dir = tempDir()
        val queue = WebSeatDiagQueue(dir)
        queue.append(event("e1"))
        val reporter = WebSeatDiagReporter(
            queue = queue,
            endpointProvider = { "https://h.example/api/open/v1/mcp" },
            bearerProvider = { "bearer-x" },
            sender = { _, _, _ ->
                """{"accepted":0,"duplicates":0,""" +
                    """"rejected":[{"event_id":"e1","error":"x"}]}"""
            },
        )
        assertEquals(1, reporter.flush())
        assertEquals(1, reporter.lastRejectedCount)
        // 毒事件不阻塞 ack、不无限续传。
        assertEquals(0, queue.size())
    }

    @Test
    fun eventJsonRoundTripsThroughQueueShape() {
        val original = event("e9").copy(
            channelId = "chan-1",
            messageId = "msg-1",
            claimState = "claimed",
            durationMs = 42L,
        )
        val parsed = WebSeatDiagEvent.fromJson(original.toJson())
        assertEquals(original, parsed)
        assertNull(WebSeatDiagEvent.fromJson(JSONObject("""{"event":"NOPE"}""")))
    }
}
