package wherevercode.agent.core.localmodel

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalModelJudgeTest {

    @Test
    fun `parse valid chinese and english actions`() {
        val nudge = JudgeDecisionParser.parse(
            """前置废话 {"action":"催领","message":"请领单"} 后置""",
        )
        assertNotNull(nudge)
        assertEquals(JudgeAction.NUDGE, nudge!!.action)
        assertEquals("请领单", nudge.message)
        assertTrue(nudge.shouldSend)

        val escalate = JudgeDecisionParser.parse(
            """{"action":"escalate","message":"stuck \"quoted\""}""",
        )
        assertEquals(JudgeAction.ESCALATE, escalate!!.action)
        assertEquals("stuck \"quoted\"", escalate.message)
    }

    @Test
    fun `parse rejects invalid output`() {
        assertNull(JudgeDecisionParser.parse(null))
        assertNull(JudgeDecisionParser.parse("没有 JSON"))
        assertNull(JudgeDecisionParser.parse("""{"action":"删除","message":"x"}"""))
        // 非等待但无消息 = 不合格，不许发空消息
        assertNull(JudgeDecisionParser.parse("""{"action":"改派","message":"  "}"""))
        assertNull(JudgeDecisionParser.parse("""{"message":"无 action"}"""))
    }

    @Test
    fun `wait decision never sends and json shape is stable`() {
        val wait = JudgeDecisionParser.parse("""{"action":"等待","message":""}""")
        assertNotNull(wait)
        assertFalse(wait!!.shouldSend)
        assertEquals(
            """{"action":"等待","message":"","should_send":false,"reason":"model"}""",
            wait.toJson(),
        )
    }

    @Test
    fun `guarded judge waits on no model invalid and error`() {
        val noModel = GuardedJudge(generate = { null })
            .judge("state", "rules")
        assertEquals(JudgeAction.WAIT, noModel.action)
        assertFalse(noModel.shouldSend)
        assertEquals("no_model_or_runtime", noModel.reason)

        val invalid = GuardedJudge(generate = { "模型胡言乱语" })
            .judge("state", "rules")
        assertEquals("invalid_output", invalid.reason)
        assertFalse(invalid.shouldSend)

        val error = GuardedJudge(generate = { throw RuntimeException("boom") })
            .judge("state", "rules")
        assertEquals("runtime_error", error.reason)
        assertFalse(error.shouldSend)
    }

    @Test
    fun `guarded judge waits on timeout`() {
        val judge = GuardedJudge(
            generate = {
                Thread.sleep(2_000)
                """{"action":"催领","message":"晚了"}"""
            },
            timeoutMs = 50,
        )
        val decision = judge.judge("state", "rules")
        assertEquals(JudgeAction.WAIT, decision.action)
        assertEquals("timeout", decision.reason)
        assertFalse(decision.shouldSend)
    }

    @Test
    fun `anti spam suppresses duplicate and rate limits sends`() {
        var now = 1_000_000L
        var output = """{"action":"催领","message":"请领单"}"""
        val judge = GuardedJudge(
            generate = { output },
            nowMs = { now },
        )
        assertTrue(judge.judge("s", "r").shouldSend)

        now += 30_000 // 60 秒最小间隔内：同结论先命中重复冷却
        val dup = judge.judge("s", "r")
        assertEquals(JudgeAction.WAIT, dup.action)
        assertEquals("suppressed_duplicate", dup.reason)
        assertFalse(dup.shouldSend)

        output = """{"action":"升级","message":"已卡死"}"""
        val rateLimited = judge.judge("s", "r")
        assertEquals("suppressed_rate_limit", rateLimited.reason)

        now += 61_000 // 过最小间隔、未过同结论冷却：新结论可发
        assertTrue(judge.judge("s", "r").shouldSend)

        output = """{"action":"催领","message":"请领单"}"""
        now += 11 * 60_000 // 同结论冷却已过
        assertTrue(judge.judge("s", "r").shouldSend)
    }

    @Test
    fun `prompt carries rules and state with caps`() {
        val prompt = JudgePrompt.build(
            taskState = "x".repeat(10_000),
            rules = "规则甲",
        )
        assertTrue(prompt.contains("规则甲"))
        assertTrue(prompt.contains("\"action\""))
        assertTrue(prompt.length < 10_000)
    }

    @Test
    fun `model store resolves marker single ambiguous and traversal`() {
        val dir = Files.createTempDirectory("models").toFile()
        try {
            assertEquals(
                "no_model",
                LocalModelStore.resolveEnabledModel(dir).reason,
            )
            File(dir, "a.gguf").writeBytes(byteArrayOf(1))
            assertEquals(
                "a.gguf",
                LocalModelStore.resolveEnabledModel(dir).file!!.name,
            )
            File(dir, "b.gguf").writeBytes(byteArrayOf(1))
            assertEquals(
                "ambiguous",
                LocalModelStore.resolveEnabledModel(dir).reason,
            )
            File(dir, "enabled.txt").writeText("b.gguf\n")
            assertEquals(
                "b.gguf",
                LocalModelStore.resolveEnabledModel(dir).file!!.name,
            )
            File(dir, "enabled.txt").writeText("../a.gguf\n")
            assertEquals(
                "marker_invalid",
                LocalModelStore.resolveEnabledModel(dir).reason,
            )
            File(dir, "enabled.txt").writeText("missing.gguf\n")
            assertEquals(
                "marker_invalid",
                LocalModelStore.resolveEnabledModel(dir).reason,
            )
            assertEquals(
                "dir_missing",
                LocalModelStore.resolveEnabledModel(
                    File(dir, "nope"),
                ).reason,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `gguf header validation`() {
        val dir = Files.createTempDirectory("gguf").toFile()
        try {
            val good = File(dir, "good.gguf")
            val buf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("GGUF".toByteArray(Charsets.US_ASCII))
            buf.putInt(3)
            buf.putLong(100)
            buf.putLong(20)
            good.writeBytes(buf.array())
            val header = GgufHeader.parse(good)
            assertNotNull(header)
            assertEquals(3, header!!.version)
            assertEquals(100L, header.tensorCount)

            val bad = File(dir, "bad.gguf")
            bad.writeBytes("NOPE".toByteArray() + ByteArray(20))
            assertNull(GgufHeader.parse(bad))

            val short = File(dir, "short.gguf")
            short.writeBytes("GGUF".toByteArray())
            assertNull(GgufHeader.parse(short))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `native runtime reports unavailable when library missing`() {
        val dir = Files.createTempDirectory("runtime").toFile()
        try {
            val model = File(dir, "m.gguf")
            val buf = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            buf.put("GGUF".toByteArray(Charsets.US_ASCII))
            buf.putInt(3)
            buf.putLong(1)
            buf.putLong(1)
            model.writeBytes(buf.array())

            val runtime = NativeLlamaRuntime(
                loadLibrary = { throw UnsatisfiedLinkError("no lib") },
            )
            assertFalse(runtime.load(model))
            assertEquals(LlamaRuntimeState.UNAVAILABLE, runtime.state)
            assertTrue(runtime.lastError!!.contains("native_library_missing"))
            assertNull(runtime.generate("prompt"))
            runtime.close() // 可重复关，不抛
            runtime.close()

            val badModel = File(dir, "bad.gguf").apply {
                writeBytes(ByteArray(32))
            }
            val runtime2 = NativeLlamaRuntime(loadLibrary = { })
            assertFalse(runtime2.load(badModel))
            assertEquals(LlamaRuntimeState.LOAD_FAILED, runtime2.state)
        } finally {
            dir.deleteRecursively()
        }
    }
}
