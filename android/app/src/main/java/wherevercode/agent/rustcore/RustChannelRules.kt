package wherevercode.agent.rustcore

import com.wherevercode.bindings.BindingException
import com.wherevercode.bindings.CoreHandle

/**
 * Real channel-path wiring from the Android shell into the Rust core
 * (`wc-channel` via `wc-bindings` / [CoreHandle.offerMention]).
 *
 * The channel agent relay asks this verdict before relaying one
 * channel message: `true` means the Rust dedup ledger saw this
 * (channel, message, consumer seat) triple for the first time,
 * `false` means it is a re-delivery that must be dropped instead of
 * double-firing the relay.
 *
 * New and old paths coexist: invalid ids, a missing/unloadable
 * native library, or a binding error all return `null` here and the
 * caller falls back to the pre-existing Kotlin relayed-id set.
 * Nothing is silently treated as a core verdict.
 */

/**
 * The slice of [CoreHandle] the channel relay needs. Implementations
 * return `null` for ids the core rejects and may throw
 * [LinkageError] when the native library cannot load;
 * [RustChannelRules] turns both into the legacy fallback.
 * Injectable so JVM unit tests can pin the mapping without loading
 * `libwc_bindings.so`.
 */
interface RustChannelJudge {
    fun offerMention(channelId: String, messageId: String, seatId: String): Boolean?

    /**
     * Encode one mention as a Rust signal frame at [seq] and
     * consume it back through the core sequence tracker + dedup
     * ledger: `true` fresh, `false` re-delivery, `null` no core
     * verdict (invalid fields, corrupt/replayed/out-of-order
     * frame, binding error). Default: no verdict, so existing
     * fakes keep the legacy fallback.
     */
    fun signalFrameVerdict(
        channelId: String,
        messageId: String,
        fromSeat: String,
        targets: List<String>,
        sentAtMs: Long,
        seq: Long,
        consumerSeatId: String,
    ): Boolean? = null
}

/** [RustChannelJudge] backed by one lazily created, reused [CoreHandle]. */
object CoreHandleChannelJudge : RustChannelJudge {
    private var handle: CoreHandle? = null

    @Synchronized
    private fun <T> withHandle(block: (CoreHandle) -> T): T {
        val current = handle ?: CoreHandle().also { handle = it }
        return try {
            block(current)
        } catch (e: RuntimeException) {
            // A closed/invalid handle must not poison later calls:
            // drop it so the next call recreates one, and surface this
            // call as "no core verdict" to the fallback. Note the
            // dedup ledger lives on the handle, so a recreated handle
            // starts fresh; the caller's legacy set still covers
            // messages relayed before the failure.
            runCatching { current.close() }
            handle = null
            throw e
        }
    }

    override fun offerMention(channelId: String, messageId: String, seatId: String): Boolean? =
        try {
            withHandle { it.offerMention(channelId, messageId, seatId) }
        } catch (_: RuntimeException) {
            null
        }

    override fun signalFrameVerdict(
        channelId: String,
        messageId: String,
        fromSeat: String,
        targets: List<String>,
        sentAtMs: Long,
        seq: Long,
        consumerSeatId: String,
    ): Boolean? = try {
        withHandle { handle ->
            val frame = handle.encodeSignalFrame(
                channelId,
                messageId,
                fromSeat,
                targets,
                sentAtMs.toULong(),
                seq.toULong(),
            )
            handle.consumeSignalFrame(frame, consumerSeatId).fresh
        }
    } catch (_: RuntimeException) {
        // Invalid fields, corrupt/replayed/out-of-order frame,
        // closed handle or any recoverable binding/runtime error:
        // no core verdict, caller falls back to the legacy set.
        // VM fatal Errors are not caught here.
        null
    }
}

object RustChannelRules {
    // Signal-frame wiring: see signalFrameVerdict below.

    /** Test seam: when set, replaces the native-backed judge. */
    @Volatile
    var judgeOverride: RustChannelJudge? = null

    private fun judge(): RustChannelJudge = judgeOverride ?: CoreHandleChannelJudge

    /**
     * Tri-state dedup verdict for one mention delivery to
     * [consumerSeatId]: `true` fresh, `false` duplicate, `null` no
     * core verdict (invalid id, native load failure, binding error)
     * and the caller must use its legacy dedup set.
     */
    fun offerMentionVerdict(
        channelId: String,
        messageId: String,
        consumerSeatId: String,
    ): Boolean? {
        if (channelId.isBlank() || messageId.isBlank() || consumerSeatId.isBlank()) return null
        return try {
            judge().offerMention(channelId, messageId, consumerSeatId)
        } catch (_: LinkageError) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    /**
     * Maximum distinct channels whose signal sequence this
     * shell session tracks, matching the Rust core's per-handle
     * sequence-channel cap. A new channel beyond the cap fails
     * closed (no core verdict, legacy fallback) and is not
     * retained in [seqByChannel], so minting arbitrary channel
     * ids cannot grow the map without bound; channels already
     * tracked keep working.
     */
    internal const val MAX_SIGNAL_CHANNELS: Int = 256

    /**
     * Per-channel signal sequence assigned by this shell session.
     * The platform feed carries no wire sequence yet, so the
     * producer side of the frame is this monotonic counter; the
     * Rust core still strictly decodes the frame, enforces
     * per-channel order/replay rules in its sequence tracker, and
     * dedups the delivery. A recreated handle restarts its
     * tracker, and this counter keeps increasing, so frames stay
     * in order across handle recreation. Bounded by
     * [MAX_SIGNAL_CHANNELS]; guarded by [signalLock].
     */
    private val seqByChannel = mutableMapOf<String, Long>()

    /**
     * Serializes sequence allocation together with the judge
     * call that encodes/consumes the frame. Allocating under a
     * lock but calling the judge outside it would let concurrent
     * callers enter the Rust sequence tracker out of allocation
     * order (seq 2 consumed before seq 1, which is then rejected
     * as out-of-order); holding one lock across both makes the
     * judge observe strictly increasing sequences per channel.
     */
    private val signalLock = Any()

    /**
     * Next sequence for [channelId], or `null` when it is a new
     * channel beyond [MAX_SIGNAL_CHANNELS] (fail closed, nothing
     * retained). Caller must hold [signalLock].
     */
    private fun nextSeqLocked(channelId: String): Long? {
        val current = seqByChannel[channelId]
        if (current == null && seqByChannel.size >= MAX_SIGNAL_CHANNELS) return null
        val next = (current ?: 0L) + 1L
        seqByChannel[channelId] = next
        return next
    }

    /** Test seam: forget all tracked signal channels. */
    internal fun resetSignalSequenceStateForTest() {
        synchronized(signalLock) { seqByChannel.clear() }
    }

    /** Test seam: how many signal channels are currently tracked. */
    internal fun signalChannelCountForTest(): Int =
        synchronized(signalLock) { seqByChannel.size }

    /**
     * Signal-frame verdict for one real channel message delivery:
     * encodes (channel, message, sender, targets, sent-at, seq)
     * as a Rust `wc-runtime` signal frame and consumes it through
     * the core sequence tracker + dedup ledger. `true` fresh,
     * `false` re-delivery to drop, `null` no core verdict
     * (invalid fields, native load failure, recoverable
     * binding/runtime exception) and the caller must use its
     * legacy dedup set. VM fatal Errors are not swallowed.
     */
    fun signalFrameVerdict(
        channelId: String,
        messageId: String,
        fromSeat: String,
        targets: List<String>,
        sentAtMs: Long,
        consumerSeatId: String,
    ): Boolean? {
        if (channelId.isBlank() || messageId.isBlank() || fromSeat.isBlank() ||
            consumerSeatId.isBlank() || sentAtMs < 0L ||
            channelId.length > 128
        ) {
            // Over-long channel ids are rejected by the core
            // anyway; refusing them here keeps junk ids from
            // occupying bounded sequence slots.
            return null
        }
        val cleanTargets = targets.filter { it.isNotBlank() }.distinct()
            .ifEmpty { listOf(consumerSeatId) }
        // Allocation and the encode/consume judge call are one
        // serialized step (see signalLock): concurrent callers
        // can never consume a later sequence before an earlier
        // one on the same channel.
        return synchronized(signalLock) {
            val seq = nextSeqLocked(channelId) ?: return@synchronized null
            try {
                judge().signalFrameVerdict(
                    channelId,
                    messageId,
                    fromSeat,
                    cleanTargets,
                    sentAtMs,
                    seq,
                    consumerSeatId,
                )
            } catch (_: LinkageError) {
                null
            } catch (_: RuntimeException) {
                null
            }
        }
    }
}
