package wherevercode.agent.rustcore

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RustRuntimeRulesTest {
    @After
    fun tearDown() {
        RustRuntimeRules.judgeOverride = null
    }

    @Test
    fun freshDuplicateAndFallback() {
        RustRuntimeRules.judgeOverride = object : RustRuntimeJudge {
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
        }
        assertEquals(true, RustRuntimeRules.relayVerdict("c", "fresh", "s", 1L))
        assertEquals(false, RustRuntimeRules.relayVerdict("c", "dup", "s", 1L))
        assertNull(RustRuntimeRules.relayVerdict("c", "other", "s", 1L))
    }

    @Test
    fun invalidAndThrowingJudgeFallBack() {
        assertNull(RustRuntimeRules.relayVerdict("", "m", "s", 1L))
        assertNull(RustRuntimeRules.relayVerdict("c", "m", "s", -1L))
        RustRuntimeRules.judgeOverride = object : RustRuntimeJudge {
            override fun relayVerdict(
                channelId: String,
                messageId: String,
                consumerSeatId: String,
                nowMs: Long,
            ): Boolean? = throw IllegalStateException("boom")
        }
        assertNull(RustRuntimeRules.relayVerdict("c", "m", "s", 1L))
    }
}
