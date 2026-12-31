package wherevercode.agent.rustcore

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Pins the Android -> Rust channel dedup wiring mapping without
 * loading libwc_bindings.so: a fake judge stands in for CoreHandle
 * with the wc-channel dedup contract (first delivery fresh,
 * re-delivery duplicate, invalid ids rejected). The real handle
 * path is compile-checked by Android CI and covered on the Rust
 * side by wc-bindings tests; on-device loading is NOT_RUN.
 */
class RustChannelRulesTest {

    /** Faithful stand-in for the core contract, not production logic. */
    private class FakeChannelJudge : RustChannelJudge {
        private val seen = mutableSetOf<Triple<String, String, String>>()

        override fun offerMention(channelId: String, messageId: String, seatId: String): Boolean? {
            if (channelId.isBlank() || messageId.isBlank() || seatId.isBlank()) return null
            if (channelId.length > 128 || messageId.length > 128 || seatId.length > 128) return null
            return seen.add(Triple(channelId, messageId, seatId))
        }

        private val lastSeqByChannel = mutableMapOf<String, Long>()

        override fun signalFrameVerdict(
            channelId: String,
            messageId: String,
            fromSeat: String,
            targets: List<String>,
            sentAtMs: Long,
            seq: Long,
            consumerSeatId: String,
        ): Boolean? {
            // Faithful stand-in for the core contract: strict
            // per-channel sequence (duplicate/backwards rejected,
            // gaps allowed), then dedup by delivery triple.
            if (seq <= 0L || targets.isEmpty()) return null
            val last = lastSeqByChannel[channelId]
            if (last != null && seq <= last) return null
            lastSeqByChannel[channelId] = seq
            return seen.add(Triple(channelId, messageId, consumerSeatId))
        }
    }

    @Before
    fun resetSequenceState() {
        RustChannelRules.resetSignalSequenceStateForTest()
    }

    @After
    fun resetJudge() {
        RustChannelRules.judgeOverride = null
        RustChannelRules.resetSignalSequenceStateForTest()
    }

    @Test
    fun firstDeliveryFreshRedeliveryDuplicate() {
        RustChannelRules.judgeOverride = FakeChannelJudge()
        assertEquals(
            true,
            RustChannelRules.offerMentionVerdict("chan-1", "msg-1", "android-channel-relay"),
        )
        assertEquals(
            false,
            RustChannelRules.offerMentionVerdict("chan-1", "msg-1", "android-channel-relay"),
        )
        // A different message, channel, or consumer seat is a
        // different ledger triple and stays fresh.
        assertEquals(
            true,
            RustChannelRules.offerMentionVerdict("chan-1", "msg-2", "android-channel-relay"),
        )
        assertEquals(
            true,
            RustChannelRules.offerMentionVerdict("chan-2", "msg-1", "android-channel-relay"),
        )
        assertEquals(
            true,
            RustChannelRules.offerMentionVerdict("chan-1", "msg-1", "other-seat"),
        )
    }

    @Test
    fun invalidIdsAreNoVerdictAndFallBack() {
        RustChannelRules.judgeOverride = FakeChannelJudge()
        assertNull(RustChannelRules.offerMentionVerdict("", "msg-1", "seat"))
        assertNull(RustChannelRules.offerMentionVerdict("chan-1", "", "seat"))
        assertNull(RustChannelRules.offerMentionVerdict("chan-1", "msg-1", ""))
        assertNull(RustChannelRules.offerMentionVerdict("chan-1", "m".repeat(129), "seat"))
    }

    @Test
    fun nativeLoadFailureIsNoVerdictAndFallsBack() {
        RustChannelRules.judgeOverride = object : RustChannelJudge {
            override fun offerMention(
                channelId: String,
                messageId: String,
                seatId: String,
            ): Boolean? = throw UnsatisfiedLinkError("libwc_bindings.so not found")
        }
        assertNull(
            RustChannelRules.offerMentionVerdict("chan-1", "msg-1", "android-channel-relay"),
        )
    }

    @Test
    fun signalFrameFreshRedeliveryDuplicateAndInvalidFallback() {
        RustChannelRules.judgeOverride = FakeChannelJudge()
        assertEquals(
            true,
            RustChannelRules.signalFrameVerdict(
                "chan-1", "msg-1", "muse", listOf("codex"), 1_700_000_000_000L,
                "android-channel-relay",
            ),
        )
        // Same message re-delivered at the next sequence position:
        // dedup verdict is duplicate, relay must drop it.
        assertEquals(
            false,
            RustChannelRules.signalFrameVerdict(
                "chan-1", "msg-1", "muse", listOf("codex"), 1_700_000_000_000L,
                "android-channel-relay",
            ),
        )
        // A different message stays fresh; empty targets fall back
        // to the consumer seat instead of failing validation.
        assertEquals(
            true,
            RustChannelRules.signalFrameVerdict(
                "chan-1", "msg-2", "muse", emptyList(), 1_700_000_000_001L,
                "android-channel-relay",
            ),
        )
        // Invalid fields are no verdict: caller uses legacy set.
        assertNull(
            RustChannelRules.signalFrameVerdict(
                "", "msg-3", "muse", listOf("codex"), 1L, "android-channel-relay",
            ),
        )
        assertNull(
            RustChannelRules.signalFrameVerdict(
                "chan-1", "msg-3", "", listOf("codex"), 1L, "android-channel-relay",
            ),
        )
        assertNull(
            RustChannelRules.signalFrameVerdict(
                "chan-1", "msg-3", "muse", listOf("codex"), -1L, "android-channel-relay",
            ),
        )
    }

    @Test
    fun signalFrameRuntimeExceptionIsNoVerdictAndFallsBack() {
        RustChannelRules.judgeOverride = object : RustChannelJudge {
            override fun offerMention(
                channelId: String,
                messageId: String,
                seatId: String,
            ): Boolean? = throw IllegalStateException("binding exploded")

            override fun signalFrameVerdict(
                channelId: String,
                messageId: String,
                fromSeat: String,
                targets: List<String>,
                sentAtMs: Long,
                seq: Long,
                consumerSeatId: String,
            ): Boolean? = throw IllegalStateException("binding exploded")
        }
        assertNull(
            RustChannelRules.signalFrameVerdict(
                "chan-1", "msg-1", "muse", listOf("codex"), 1L, "android-channel-relay",
            ),
        )
        assertNull(
            RustChannelRules.offerMentionVerdict("chan-1", "msg-1", "android-channel-relay"),
        )
    }

    @Test
    fun signalFrameConcurrentCallersConsumeInAllocationOrder() {
        // Records the order sequences actually enter the judge,
        // with a yield that would let a later allocation overtake
        // an earlier one if allocation and the judge call were
        // not serialized together.
        val enteredSeqs = ConcurrentLinkedQueue<Long>()
        RustChannelRules.judgeOverride = object : RustChannelJudge {
            override fun offerMention(
                channelId: String,
                messageId: String,
                seatId: String,
            ): Boolean? = true

            override fun signalFrameVerdict(
                channelId: String,
                messageId: String,
                fromSeat: String,
                targets: List<String>,
                sentAtMs: Long,
                seq: Long,
                consumerSeatId: String,
            ): Boolean? {
                Thread.yield()
                enteredSeqs.add(seq)
                return true
            }
        }
        val callers = 32
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        try {
            val futures = (1..callers).map { i ->
                pool.submit<Boolean?> {
                    start.await()
                    RustChannelRules.signalFrameVerdict(
                        "chan-concurrent", "msg-$i", "muse", listOf("codex"),
                        1_700_000_000_000L + i, "android-channel-relay",
                    )
                }
            }
            start.countDown()
            futures.forEach { assertEquals(true, it.get(30, TimeUnit.SECONDS)) }
        } finally {
            pool.shutdownNow()
        }
        // Every allocated sequence was consumed exactly once, in
        // allocation order: no caller was rejected out-of-order.
        assertEquals((1L..callers.toLong()).toList(), enteredSeqs.toList())
    }

    @Test
    fun signalFrameChannelCapFailsClosedWithoutRetainingRejectedChannel() {
        RustChannelRules.judgeOverride = FakeChannelJudge()
        val cap = RustChannelRules.MAX_SIGNAL_CHANNELS
        for (i in 0 until cap) {
            assertEquals(
                true,
                RustChannelRules.signalFrameVerdict(
                    "chan-cap-$i", "msg-1", "muse", listOf("codex"), 1L,
                    "android-channel-relay",
                ),
            )
        }
        assertEquals(cap, RustChannelRules.signalChannelCountForTest())
        // A new channel beyond the cap fails closed (legacy
        // fallback) and is not retained, however often retried.
        repeat(2) {
            assertNull(
                RustChannelRules.signalFrameVerdict(
                    "chan-overflow", "msg-1", "muse", listOf("codex"), 1L,
                    "android-channel-relay",
                ),
            )
        }
        assertEquals(cap, RustChannelRules.signalChannelCountForTest())
        // Already-tracked channels keep working at the cap.
        assertEquals(
            true,
            RustChannelRules.signalFrameVerdict(
                "chan-cap-0", "msg-2", "muse", listOf("codex"), 2L,
                "android-channel-relay",
            ),
        )
        assertTrue(RustChannelRules.signalChannelCountForTest() <= cap)
    }
}
