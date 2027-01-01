// whole-runtime Android wiring (persistent inbox, host, audit)
package wherevercode.agent.rustcore

import com.wherevercode.bindings.CoreHandle
import java.io.File

/**
 * Whole-runtime wiring from the Android shell into Rust
 * `wc-runtime` via [CoreHandle.runtimeOpen] and the `runtime_*`
 * methods: durable ExecutorHost ledger, AsyncExecutorHost pool,
 * TCP frame transport, PersistentAudit, PersistentTaskService,
 * ChannelInbox, PersistentHand and PersistentGateway.
 *
 * The channel relay production entry asks [relayVerdict] before
 * relaying: the delivery is offered to the persistent
 * ChannelInbox (duplicate survives process restart), recorded as
 * a hosted job + audit entry, and only then relayed. `false`
 * means duplicate re-delivery; `null` means no core verdict
 * (invalid ids, native library unavailable, recoverable
 * binding/runtime error) and the caller falls back to the legacy
 * relayed-id set. VM fatal Errors are never swallowed.
 */
interface RustRuntimeJudge {
    fun relayVerdict(
        channelId: String,
        messageId: String,
        consumerSeatId: String,
        nowMs: Long,
    ): Boolean?
}

object CoreHandleRuntimeJudge : RustRuntimeJudge {
    private var handle: CoreHandle? = null
    private var opened = false

    @Synchronized
    private fun <T> withRuntime(block: (CoreHandle) -> T): T {
        val current = handle ?: CoreHandle().also { handle = it }
        return try {
            if (!opened) {
                val root = File(
                    System.getProperty("java.io.tmpdir") ?: ".",
                    "wc-runtime",
                ).absolutePath
                current.runtimeOpen(root, 256u, 2u, System.currentTimeMillis().toULong())
                opened = true
            }
            block(current)
        } catch (e: RuntimeException) {
            runCatching { current.runtimeClose() }
            runCatching { current.close() }
            handle = null
            opened = false
            throw e
        }
    }

    override fun relayVerdict(
        channelId: String,
        messageId: String,
        consumerSeatId: String,
        nowMs: Long,
    ): Boolean? = try {
        withRuntime { h ->
            val fresh = h.runtimeInboxOffer(channelId, messageId, consumerSeatId)
            if (fresh) {
                val key = "relay:$channelId:$messageId:$consumerSeatId"
                h.runtimeHostSubmit(
                    key,
                    messageId.encodeToByteArray(),
                    -1L,
                    nowMs.toULong(),
                )
                h.runtimeHostRunNext(nowMs.toULong())
                h.runtimeAuditAppend(
                    nowMs.toULong(),
                    consumerSeatId,
                    "relay",
                    messageId,
                )
            }
            fresh
        }
    } catch (_: RuntimeException) {
        null
    }
}

object RustRuntimeRules {
    @Volatile
    var judgeOverride: RustRuntimeJudge? = null

    private fun judge(): RustRuntimeJudge = judgeOverride ?: CoreHandleRuntimeJudge

    fun relayVerdict(
        channelId: String,
        messageId: String,
        consumerSeatId: String,
        nowMs: Long,
    ): Boolean? {
        if (channelId.isBlank() || messageId.isBlank() ||
            consumerSeatId.isBlank() || nowMs < 0L
        ) {
            return null
        }
        return try {
            judge().relayVerdict(channelId, messageId, consumerSeatId, nowMs)
        } catch (_: LinkageError) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }
}
