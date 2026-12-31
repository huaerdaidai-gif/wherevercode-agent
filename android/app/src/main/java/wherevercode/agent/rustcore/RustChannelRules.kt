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
}

/** [RustChannelJudge] backed by one lazily created, reused [CoreHandle]. */
object CoreHandleChannelJudge : RustChannelJudge {
    private var handle: CoreHandle? = null

    @Synchronized
    private fun <T> withHandle(block: (CoreHandle) -> T): T {
        val current = handle ?: CoreHandle().also { handle = it }
        return try {
            block(current)
        } catch (e: BindingException) {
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
        } catch (e: BindingException) {
            null
        }
}

object RustChannelRules {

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
        } catch (_: BindingException) {
            null
        }
    }
}
