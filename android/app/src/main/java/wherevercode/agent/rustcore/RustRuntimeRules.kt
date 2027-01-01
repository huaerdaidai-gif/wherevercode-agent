// whole-runtime Android wiring (all runtime blocks, shadow + gate)
package wherevercode.agent.rustcore

import android.content.Context
import com.wherevercode.bindings.CoreHandle
import com.wherevercode.bindings.GatewayAction
import com.wherevercode.bindings.GatewayUserRule
import com.wherevercode.bindings.RuntimeJobReceipt
import java.io.File

/**
 * Whole-runtime wiring from the Android shell into Rust
 * `wc-runtime` via [CoreHandle.runtimeOpen] and the `runtime_*`
 * methods: durable ExecutorHost ledger, AsyncExecutorHost pool,
 * TCP frame transport, PersistentAudit, PersistentTaskService,
 * ChannelInbox, PersistentHand and PersistentGateway.
 *
 * Scope, stated plainly (GPT round 3): this is NOT a whole
 * runtime takeover and NOT fail-closed overall. Exactly one
 * call site is an effective gate: the ScreenLegHost hand gate,
 * where `denied` / `needs_confirmation` never reach legacy
 * dispatch and dangerous actions fail closed on no/unknown
 * verdict or untrusted confirmation (args confirm booleans are
 * never trusted; only in-app human approval counts).
 * Every other production call site is shadow / dual-write only
 * and does NOT own scheduling, routing or execution:
 * AgentService (open/status/close), TaskScheduler and
 * LocalTaskRunner (host/async/task shadow), ControlPlane
 * (audit dual-write), ChannelAgentRelay (inbox/host/audit
 * shadow beside the legacy relay verdict), GatewayRules and
 * GatewaySubscription (decide/select/health/subscription
 * shadow; legacy gateway stays authoritative), NativeHandServer
 * (TCP bind/recv shadow), DirectTransport (frame/TCP loopback
 * shadow) and CoreHandleSmoke (self-check). Migration rule:
 * shadow results must never weaken or bypass the legacy safety
 * policy that remains authoritative at those sites.
 *
 * The session root is injected by [RustRuntimeRules.init] from
 * the app `filesDir` (`filesDir/wc-runtime`); there is no tmpdir
 * fallback. Before init (or after close) every call returns
 * `null` / `false` and the caller falls back to the legacy path.
 * VM fatal Errors are never swallowed.
 */
interface RustRuntimeJudge {
    fun open(rootPath: String): Boolean? = null
    fun status(): String? = null
    fun close(): Boolean? = null
    fun relayVerdict(
        channelId: String,
        messageId: String,
        consumerSeatId: String,
        nowMs: Long,
    ): Boolean? = null
    fun hostSubmit(key: String, payload: ByteArray, deadlineMs: Long, nowMs: Long): String? = null
    fun hostRunNext(nowMs: Long): String? = null
    fun hostCancel(key: String): Boolean? = null
    fun hostPending(): List<String>? = null
    fun asyncSubmit(key: String, payload: ByteArray, deadlineMs: Long, nowMs: Long): String? = null
    fun asyncGet(key: String): String? = null
    fun asyncCancel(key: String): Boolean? = null
    fun auditAppend(atMs: Long, actor: String, action: String, detail: String): Long? = null
    fun taskStart(agentId: String, goal: String, projectId: String, nowMs: Long): String? = null
    fun taskCount(): Long? = null
    fun inboxOffer(channelId: String, messageId: String, seatId: String): Boolean? = null
    fun inboxOfferMention(
        channelId: String,
        messageId: String,
        fromSeat: String,
        targets: List<String>,
        sentAtMs: Long,
        seatId: String,
    ): Boolean? = null
    fun handSubmit(
        atMs: Long,
        commandId: String,
        actor: String,
        label: String,
        packageName: String,
        dangerous: Boolean,
        userConfirmed: Boolean,
    ): String? = null
    fun handEmergencyStop(atMs: Long, actor: String): Boolean? = null
    fun handResetStop(atMs: Long, actor: String): Boolean? = null
    /** [userRules] are (suffix, DIRECT|NODE|REJECT) pairs. */
    fun gatewayDecide(
        host: String,
        cnDirect: Boolean,
        foreignNode: Boolean,
        adBlock: Boolean,
        userRules: List<Pair<String, String>>,
    ): String? = null
    fun gatewaySetSubscription(name: String, nodeNames: List<String>): Boolean? = null
    fun gatewaySelect(failover: Boolean): Long? = null
    fun gatewayMarkHealth(index: Int, success: Boolean): Boolean? = null
    fun tcpBind(addr: String, capacity: Int): String? = null
    fun tcpRecv(timeoutMs: Long): ByteArray? = null
    fun tcpConnect(addr: String): String? = null
    fun tcpSend(payload: ByteArray): Boolean? = null
    fun frameRoundtrip(payload: ByteArray): ByteArray? = null
}

object CoreHandleRuntimeJudge : RustRuntimeJudge {
    private var handle: CoreHandle? = null
    private var opened = false
    private var rootPath: String? = null

    @Synchronized
    private fun <T> withRuntime(block: (CoreHandle) -> T): T {
        val root = rootPath ?: throw IllegalStateException("runtime not initialised")
        val current = handle ?: CoreHandle().also { handle = it }
        return try {
            if (!opened) {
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

    private fun receiptSummary(r: RuntimeJobReceipt): String {
        val output = r.output.decodeToString().take(200)
        return "${r.key}:${r.state}:${r.outcome}:duplicate=${r.duplicate}:$output"
    }

    override fun open(rootPath: String): Boolean? = try {
        synchronized(this) { this.rootPath = rootPath }
        withRuntime { it.runtimeStatus() }
        true
    } catch (_: RuntimeException) {
        null
    }

    override fun status(): String? = try {
        withRuntime { h ->
            val s = h.runtimeStatus()
            "hostPending=${s.hostPending} asyncPending=${s.asyncPending} " +
                "audit=${s.auditEntries} tasks=${s.taskCount} inbox=${s.inboxLen} " +
                "handStopped=${s.handStopped} gatewayRules=${s.gatewayRules} " +
                "gatewayNodes=${s.gatewayNodes} tcp=${s.tcpServerAddr}/${s.tcpConnections}"
        }
    } catch (_: RuntimeException) {
        null
    }

    override fun close(): Boolean? = try {
        synchronized(this) {
            val current = handle
            handle = null
            opened = false
            rootPath = null
            if (current != null) {
                runCatching { current.runtimeClose() }
                runCatching { current.close() }
            }
        }
        true
    } catch (_: RuntimeException) {
        null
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
                h.runtimeHostSubmit(key, messageId.encodeToByteArray(), -1L, nowMs.toULong())
                h.runtimeHostRunNext(nowMs.toULong())
                h.runtimeAuditAppend(nowMs.toULong(), consumerSeatId, "relay", messageId)
            }
            fresh
        }
    } catch (_: RuntimeException) {
        null
    }

    override fun hostSubmit(key: String, payload: ByteArray, deadlineMs: Long, nowMs: Long): String? =
        try {
            withRuntime { receiptSummary(it.runtimeHostSubmit(key, payload, deadlineMs, nowMs.toULong())) }
        } catch (_: RuntimeException) {
            null
        }

    override fun hostRunNext(nowMs: Long): String? = try {
        withRuntime { h -> h.runtimeHostRunNext(nowMs.toULong())?.let { receiptSummary(it) } }
    } catch (_: RuntimeException) {
        null
    }

    override fun hostCancel(key: String): Boolean? = try {
        withRuntime { it.runtimeHostCancel(key) }
    } catch (_: RuntimeException) {
        null
    }

    override fun hostPending(): List<String>? = try {
        withRuntime { it.runtimeHostPendingKeys() }
    } catch (_: RuntimeException) {
        null
    }

    override fun asyncSubmit(key: String, payload: ByteArray, deadlineMs: Long, nowMs: Long): String? =
        try {
            withRuntime { receiptSummary(it.runtimeAsyncSubmit(key, payload, deadlineMs, nowMs.toULong())) }
        } catch (_: RuntimeException) {
            null
        }

    override fun asyncGet(key: String): String? = try {
        withRuntime { h -> h.runtimeAsyncGet(key)?.let { receiptSummary(it) } }
    } catch (_: RuntimeException) {
        null
    }

    override fun asyncCancel(key: String): Boolean? = try {
        withRuntime { it.runtimeAsyncCancel(key) }
    } catch (_: RuntimeException) {
        null
    }

    override fun auditAppend(atMs: Long, actor: String, action: String, detail: String): Long? = try {
        withRuntime { it.runtimeAuditAppend(atMs.toULong(), actor, action, detail).toLong() }
    } catch (_: RuntimeException) {
        null
    }

    override fun taskStart(agentId: String, goal: String, projectId: String, nowMs: Long): String? =
        try {
            withRuntime { it.runtimeTaskStart(agentId, goal, projectId, nowMs.toULong()) }
        } catch (_: RuntimeException) {
            null
        }

    override fun taskCount(): Long? = try {
        withRuntime { it.runtimeTaskCount().toLong() }
    } catch (_: RuntimeException) {
        null
    }

    override fun inboxOffer(channelId: String, messageId: String, seatId: String): Boolean? = try {
        withRuntime { it.runtimeInboxOffer(channelId, messageId, seatId) }
    } catch (_: RuntimeException) {
        null
    }

    override fun inboxOfferMention(
        channelId: String,
        messageId: String,
        fromSeat: String,
        targets: List<String>,
        sentAtMs: Long,
        seatId: String,
    ): Boolean? = try {
        withRuntime {
            it.runtimeInboxOfferMention(channelId, messageId, fromSeat, targets, sentAtMs.toULong(), seatId)
        }
    } catch (_: RuntimeException) {
        null
    }

    override fun handSubmit(
        atMs: Long,
        commandId: String,
        actor: String,
        label: String,
        packageName: String,
        dangerous: Boolean,
        userConfirmed: Boolean,
    ): String? = try {
        withRuntime {
            it.runtimeHandSubmit(atMs, commandId, actor, label, packageName, dangerous, userConfirmed)
        }
    } catch (_: RuntimeException) {
        null
    }

    override fun handEmergencyStop(atMs: Long, actor: String): Boolean? = try {
        withRuntime { it.runtimeHandEmergencyStop(atMs, actor); true }
    } catch (_: RuntimeException) {
        null
    }

    override fun handResetStop(atMs: Long, actor: String): Boolean? = try {
        withRuntime { it.runtimeHandResetStop(atMs, actor); true }
    } catch (_: RuntimeException) {
        null
    }

    override fun gatewayDecide(
        host: String,
        cnDirect: Boolean,
        foreignNode: Boolean,
        adBlock: Boolean,
        userRules: List<Pair<String, String>>,
    ): String? = try {
        val rules = userRules.map { (suffix, action) ->
            GatewayUserRule(
                suffix = suffix,
                action = when (action) {
                    "DIRECT" -> GatewayAction.DIRECT
                    "REJECT" -> GatewayAction.REJECT
                    else -> GatewayAction.NODE
                },
            )
        }
        withRuntime { it.runtimeGatewayDecide(host, cnDirect, foreignNode, adBlock, rules) }
    } catch (_: RuntimeException) {
        null
    }

    override fun gatewaySetSubscription(name: String, nodeNames: List<String>): Boolean? = try {
        withRuntime { it.runtimeGatewaySetSubscription(name, nodeNames); true }
    } catch (_: RuntimeException) {
        null
    }

    override fun gatewaySelect(failover: Boolean): Long? = try {
        withRuntime { it.runtimeGatewaySelect(failover) }
    } catch (_: RuntimeException) {
        null
    }

    override fun gatewayMarkHealth(index: Int, success: Boolean): Boolean? = try {
        withRuntime { it.runtimeGatewayMarkHealth(index.toUInt(), success) }
    } catch (_: RuntimeException) {
        null
    }

    override fun tcpBind(addr: String, capacity: Int): String? = try {
        withRuntime { it.runtimeTcpBind(addr, capacity.toUInt()) }
    } catch (_: RuntimeException) {
        null
    }

    override fun tcpRecv(timeoutMs: Long): ByteArray? = try {
        withRuntime { it.runtimeTcpRecv(timeoutMs.toULong()) }
    } catch (_: RuntimeException) {
        null
    }

    override fun tcpConnect(addr: String): String? = try {
        withRuntime { it.runtimeTcpConnect(addr) }
    } catch (_: RuntimeException) {
        null
    }

    override fun tcpSend(payload: ByteArray): Boolean? = try {
        withRuntime { it.runtimeTcpSend(payload); true }
    } catch (_: RuntimeException) {
        null
    }

    override fun frameRoundtrip(payload: ByteArray): ByteArray? = try {
        withRuntime { it.runtimeFrameRoundtrip(payload) }
    } catch (_: RuntimeException) {
        null
    }
}

object RustRuntimeRules {
    @Volatile
    var judgeOverride: RustRuntimeJudge? = null

    @Volatile
    private var rootPath: String? = null

    @Volatile
    private var boundTcpAddr: String? = null

    private fun judge(): RustRuntimeJudge = judgeOverride ?: CoreHandleRuntimeJudge

    /** Inject the app sandbox root and open the session eagerly. */
    fun init(context: Context): Boolean? = init(context.filesDir)

    /** Inject `filesDir/wc-runtime` as root and open eagerly. */
    fun init(filesDir: File): Boolean? {
        val root = File(filesDir, "wc-runtime").absolutePath
        rootPath = root
        return try {
            judge().open(root)
        } catch (_: LinkageError) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    fun isInitialised(): Boolean = rootPath != null || judgeOverride != null

    private inline fun <T> guarded(block: () -> T?): T? {
        if (judgeOverride == null && rootPath == null) return null
        return try {
            block()
        } catch (_: LinkageError) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    fun status(): String? = guarded { judge().status() }

    fun close(): Boolean? {
        val result = guarded { judge().close() }
        rootPath = null
        boundTcpAddr = null
        return result
    }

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
        return guarded { judge().relayVerdict(channelId, messageId, consumerSeatId, nowMs) }
    }

    fun hostSubmit(key: String, payload: ByteArray, deadlineMs: Long = -1L, nowMs: Long): String? {
        if (key.isBlank() || payload.isEmpty() || payload.size > MAX_HOST_PAYLOAD || nowMs < 0L) {
            return null
        }
        return guarded { judge().hostSubmit(key, payload, deadlineMs, nowMs) }
    }

    fun hostRunNext(nowMs: Long): String? {
        if (nowMs < 0L) return null
        return guarded { judge().hostRunNext(nowMs) }
    }

    fun hostCancel(key: String): Boolean? {
        if (key.isBlank()) return null
        return guarded { judge().hostCancel(key) }
    }

    fun hostPending(): List<String>? = guarded { judge().hostPending() }

    fun asyncSubmit(key: String, payload: ByteArray, deadlineMs: Long = -1L, nowMs: Long): String? {
        if (key.isBlank() || payload.isEmpty() || payload.size > MAX_HOST_PAYLOAD || nowMs < 0L) {
            return null
        }
        return guarded { judge().asyncSubmit(key, payload, deadlineMs, nowMs) }
    }

    fun asyncGet(key: String): String? {
        if (key.isBlank()) return null
        return guarded { judge().asyncGet(key) }
    }

    fun asyncCancel(key: String): Boolean? {
        if (key.isBlank()) return null
        return guarded { judge().asyncCancel(key) }
    }

    fun auditAppend(atMs: Long, actor: String, action: String, detail: String): Long? {
        if (atMs < 0L || actor.isBlank() || action.isBlank()) return null
        return guarded { judge().auditAppend(atMs, actor, action, detail.take(2000)) }
    }

    fun taskStart(agentId: String, goal: String, projectId: String, nowMs: Long): String? {
        if (agentId.isBlank() || goal.isBlank() || nowMs < 0L) return null
        return guarded {
            judge().taskStart(agentId, goal.take(500), projectId.ifBlank { "android" }, nowMs)
        }
    }

    fun taskCount(): Long? = guarded { judge().taskCount() }

    fun inboxOffer(channelId: String, messageId: String, seatId: String): Boolean? {
        if (channelId.isBlank() || messageId.isBlank() || seatId.isBlank()) return null
        return guarded { judge().inboxOffer(channelId, messageId, seatId) }
    }

    fun inboxOfferMention(
        channelId: String,
        messageId: String,
        fromSeat: String,
        targets: List<String>,
        sentAtMs: Long,
        seatId: String,
    ): Boolean? {
        if (channelId.isBlank() || messageId.isBlank() || fromSeat.isBlank() ||
            targets.isEmpty() || targets.any { it.isBlank() } || sentAtMs < 0L ||
            seatId.isBlank()
        ) {
            return null
        }
        return guarded {
            judge().inboxOfferMention(channelId, messageId, fromSeat, targets, sentAtMs, seatId)
        }
    }

    fun handSubmit(
        atMs: Long,
        commandId: String,
        actor: String,
        label: String,
        packageName: String,
        dangerous: Boolean,
        userConfirmed: Boolean,
    ): String? {
        if (commandId.isBlank() || actor.isBlank() || label.isBlank() || packageName.isBlank()) {
            return null
        }
        return guarded {
            judge().handSubmit(atMs, commandId, actor, label, packageName, dangerous, userConfirmed)
        }
    }

    fun handEmergencyStop(atMs: Long, actor: String): Boolean? {
        if (actor.isBlank()) return null
        return guarded { judge().handEmergencyStop(atMs, actor) }
    }

    fun handResetStop(atMs: Long, actor: String): Boolean? {
        if (actor.isBlank()) return null
        return guarded { judge().handResetStop(atMs, actor) }
    }

    fun gatewayDecide(
        host: String,
        cnDirect: Boolean,
        foreignNode: Boolean,
        adBlock: Boolean,
        userRules: List<Pair<String, String>>,
    ): String? {
        if (host.isBlank()) return null
        return guarded { judge().gatewayDecide(host, cnDirect, foreignNode, adBlock, userRules) }
    }

    /** Node names only: no subscription URL or node credentials. */
    fun gatewaySetSubscription(name: String, nodeNames: List<String>): Boolean? {
        if (name.isBlank() || nodeNames.isEmpty() || nodeNames.any { it.isBlank() }) return null
        return guarded { judge().gatewaySetSubscription(name, nodeNames) }
    }

    fun gatewaySelect(failover: Boolean): Long? = guarded { judge().gatewaySelect(failover) }

    fun gatewayMarkHealth(index: Int, success: Boolean): Boolean? {
        if (index < 0) return null
        return guarded { judge().gatewayMarkHealth(index, success) }
    }

    fun tcpBind(addr: String, capacity: Int = 256): String? {
        if (addr.isBlank() || capacity <= 0) return null
        val bound = guarded { judge().tcpBind(addr, capacity) }
        if (bound != null) boundTcpAddr = bound
        return bound
    }

    fun tcpRecv(timeoutMs: Long): ByteArray? {
        if (timeoutMs < 0L) return null
        return guarded { judge().tcpRecv(timeoutMs) }
    }

    fun tcpConnect(addr: String): String? {
        if (addr.isBlank()) return null
        return guarded { judge().tcpConnect(addr) }
    }

    fun tcpSend(payload: ByteArray): Boolean? {
        if (payload.isEmpty() || payload.size > MAX_FRAME_PAYLOAD) return null
        return guarded { judge().tcpSend(payload) }
    }

    /**
     * Shadow loopback connect+send against the frame server bound
     * by [tcpBind] (NativeHandServer start). Never connects to a
     * real peer: without a bound loopback listener this is a no-op
     * `null`, so DirectTransport shadow traffic cannot confuse a
     * remote Hand server.
     */
    fun tcpLoopbackShadow(payload: ByteArray): Boolean? {
        val addr = boundTcpAddr ?: return null
        if (payload.isEmpty() || payload.size > MAX_FRAME_PAYLOAD) return null
        tcpConnect(addr) ?: return null
        return tcpSend(payload)
    }

    fun frameRoundtrip(payload: ByteArray): ByteArray? {
        if (payload.isEmpty() || payload.size > MAX_FRAME_PAYLOAD) return null
        return guarded { judge().frameRoundtrip(payload) }
    }

    private const val MAX_HOST_PAYLOAD = 65_536
    private const val MAX_FRAME_PAYLOAD = 1_048_576
}
