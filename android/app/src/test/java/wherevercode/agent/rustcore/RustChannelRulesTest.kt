package wherevercode.agent.rustcore

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
    }

    @After
    fun resetJudge() {
        RustChannelRules.judgeOverride = null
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
}
