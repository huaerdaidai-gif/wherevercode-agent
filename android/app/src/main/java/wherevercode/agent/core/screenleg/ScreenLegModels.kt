package wherevercode.agent.core.screenleg

import java.io.File
import java.security.MessageDigest

/**
 * Screen-leg safety core (2026-12-16, GPT review round 2 fixes).
 * Pure JVM logic, no Android types, so every gate is unit-testable.
 *
 * Linearization boundary, stated honestly: Android accessibility has no
 * atomic check-and-inject. The inject gate below makes emergencyStop and
 * entering INJECTING mutually exclusive in-process: either stop wins and
 * performAction is never called, or injection wins, the click is submitted
 * to the system and cannot be withdrawn, and its result is UNKNOWN until
 * verified. Nothing stronger is claimed.
 */

data class NodeIdentity(
    val packageName: String,
    val windowId: Int,
    val className: String,
    val text: String,
    val contentDescription: String,
    val viewIdResourceName: String,
    val clickable: Boolean,
    val enabled: Boolean,
    val checked: Boolean,
    val selected: Boolean,
    val bounds: String,
    val password: Boolean = false,
) {
    /** Full SHA-256 fingerprint (round-1 truncated to 8 bytes; fixed). */
    fun fingerprint(): String {
        val raw = listOf(
            packageName, windowId.toString(), className, text, contentDescription,
            viewIdResourceName, clickable.toString(), enabled.toString(),
            checked.toString(), selected.toString(), bounds, password.toString(),
        ).joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}

data class NumberedElement(
    val number: Int,
    val identity: NodeIdentity,
    val label: String,
    val password: Boolean,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
)

data class Observation(
    val targetPackage: String,
    val foregroundPackage: String,
    val windowId: Int,
    val version: Long,
    val elements: List<NumberedElement>,
) {
    fun byNumber(number: Int): NumberedElement? = elements.firstOrNull { it.number == number }
}

enum class ClickOutcome {
    CLICKED,
    REJECTED_NOT_CONNECTED,
    REJECTED_WRONG_PACKAGE,
    REJECTED_IDENTITY_CHANGED,
    REJECTED_NOT_CLICKABLE,
    REJECTED_PERFORM_FAILED,
    REJECTED_FROZEN,
    REJECTED_STOPPED,
    REJECTED_STALE_OBSERVATION,
    REJECTED_IRREVERSIBLE,
    REJECTED_AMBIGUOUS,
}

data class ClickRequest(
    val id: Long,
    val elementNumber: Int,
    val expectedFingerprint: String,
    val observationVersion: Long,
    val windowId: Int,
    val targetPackage: String,
    val label: String,
)

enum class ActionState { QUEUED, RUNNING, INJECTING, DONE, CANCELLED, UNKNOWN, REJECTED }

/**
 * Irreversible / high-consequence labels: default-deny. A click whose label
 * matches needs a one-time human confirmation outside this queue; the queue
 * itself never injects it. Keyword list is a floor, not a guarantee.
 */
/**
 * Default-deny (GPT round 3): only labels explicitly in the low-risk
 * allowlist may be injected by the queue. Everything else, including
 * unlabelled icon buttons, needs the separate human-confirmation channel
 * bound to package+window+identity+action+expiry (not yet built; until
 * then it is simply refused).
 */
object LowRiskAllowlist {
    private val allowed = setOf(
        "确定", "取消", "返回", "关闭", "知道了", "下一步", "上一步", "完成",
        "ok", "cancel", "back", "close", "next", "done",
    )
    fun isAllowed(label: String): Boolean = label.trim().lowercase() in allowed
}

object IrreversibleClassifier {
    private val keywords = listOf(
        "付款", "支付", "转账", "删除", "发送", "授权", "提交订单", "下单",
        "确认购买", "注销", "解绑", "改密码", "修改密码", "同意并继续",
        "pay", "delete", "send", "authorize", "place order", "buy now",
    )

    fun isIrreversible(label: String): Boolean {
        val lower = label.lowercase()
        return keywords.any { lower.contains(it.lowercase()) }
    }
}

/**
 * Crash journal (R5): every state transition that matters is appended and
 * fsynced before the action it describes. On restart, a request last seen
 * INJECTING/RUNNING with no DONE is UNKNOWN: frozen, human-verified, never
 * blindly replayed.
 */
class ScreenLegJournal(private val file: File, private val sessionId: String = java.util.UUID.randomUUID().toString()) {
    @Synchronized
    fun record(id: Long, state: ActionState) {
        file.parentFile?.mkdirs()
        if (file.exists() && file.length() > MAX_JOURNAL_BYTES) {
            val keep = file.readLines().takeLast(200)
            file.writeText(keep.joinToString("\n") + "\n")
        }
        file.appendText("$sessionId $id ${state.name} ${System.currentTimeMillis()}\n")
        java.io.FileOutputStream(file, true).use { it.fd.sync() }
    }

    /** Last recorded state per id, or empty if no journal. */
    fun lastStates(): Map<Long, ActionState> {
        if (!file.exists()) return emptyMap()
        val result = mutableMapOf<Long, ActionState>()
        file.readLines().forEach { line ->
            val parts = line.trim().split(" ")
            // Format: sessionId id STATE ts. Corrupt/truncated lines skipped.
            if (parts.size >= 3) {
                val id = parts[1].toLongOrNull() ?: return@forEach
                val state = runCatching { ActionState.valueOf(parts[2]) }.getOrNull() ?: return@forEach
                result[id] = state
            }
        }
        return result
    }

    companion object { const val MAX_JOURNAL_BYTES = 256 * 1024L }

    /** Ids that were mid-flight at crash: must freeze for human verification. */
    fun crashedInFlight(): List<Long> =
        lastStates().filterValues { it == ActionState.RUNNING || it == ActionState.INJECTING }.keys.toList()

    /** Highest id ever journaled, any session: nextId seeds above it, no reuse. */
    fun maxId(): Long = lastStates().keys.maxOrNull() ?: 0L
}

class ScreenLegActionQueue(private val journal: ScreenLegJournal? = null) {
    private val lock = Any()
    private val queue = ArrayDeque<ClickRequest>()
    private var running: ClickRequest? = null
    private var injecting = false
    private var frozen = false
    private var stopped = false
    private var nextId = 1L
    private val states = LinkedHashMap<Long, ActionState>()

    init {
        nextId = (journal?.maxId() ?: 0L) + 1
        // R5: a previous process died mid-flight -> freeze, never replay.
        val crashed = journal?.crashedInFlight().orEmpty()
        if (crashed.isNotEmpty()) {
            frozen = true
            crashed.forEach { states[it] = ActionState.UNKNOWN }
        }
    }

    private fun setState(id: Long, state: ActionState) {
        states[id] = state
        // Bound memory: keep only the newest MAX_STATES entries.
        while (states.size > MAX_STATES) {
            val eldest = states.keys.first()
            if (eldest == running?.id) break
            states.remove(eldest)
        }
        journal?.record(id, state)
    }

    fun enqueue(
        elementNumber: Int,
        expectedFingerprint: String,
        observationVersion: Long,
        windowId: Int,
        targetPackage: String,
        label: String,
    ): ClickRequest? = synchronized(lock) {
        if (stopped || frozen) return null
        if (queue.size >= MAX_QUEUE) return null
        val req = ClickRequest(
            nextId++, elementNumber, expectedFingerprint,
            observationVersion, windowId, targetPackage, label,
        )
        queue.addLast(req)
        setState(req.id, ActionState.QUEUED)
        req
    }

    fun takeNext(): ClickRequest? = synchronized(lock) {
        if (stopped || frozen || running != null) return null
        val req = queue.removeFirstOrNull() ?: return null
        running = req
        setState(req.id, ActionState.RUNNING)
        req
    }

    /**
     * The inject gate (R3): atomically checks stop/freeze and marks
     * INJECTING. Returns true only if the caller may call performAction.
     * emergencyStop under the same lock either runs before this (gate
     * refuses) or after (click already submitted, result UNKNOWN).
     */
    fun tryEnterInjecting(id: Long): Boolean = synchronized(lock) {
        if (stopped || frozen) return false
        if (running?.id != id) return false
        injecting = true
        setState(id, ActionState.INJECTING)
        true
    }

    fun complete(id: Long, outcome: ClickOutcome) {
        synchronized(lock) {
            // Only the current running id may complete; others cannot pollute state.
            if (running?.id != id) return
            if (states[id] == ActionState.UNKNOWN) { running = null; injecting = false; return }
            running = null
            injecting = false
            when (outcome) {
                ClickOutcome.CLICKED -> setState(id, ActionState.DONE)
                ClickOutcome.REJECTED_PERFORM_FAILED -> {
                    setState(id, ActionState.UNKNOWN)
                    frozen = true
                }
                else -> setState(id, ActionState.REJECTED)
            }
        }
    }

    fun emergencyStop(): Int = synchronized(lock) {
        stopped = true
        var cancelled = 0
        while (true) {
            val req = queue.removeFirstOrNull() ?: break
            setState(req.id, ActionState.CANCELLED)
            cancelled++
        }
        running?.let {
            setState(it.id, ActionState.UNKNOWN)
            frozen = true
        }
        cancelled
    }

    /**
     * Human-only recovery. Refuses while an injection is in flight, so the
     * old executor thread can never overlap a new task (round-1 bug).
     * Returns false if refused.
     */
    fun resetByHuman(): Boolean = synchronized(lock) {
        if (injecting) return false
        stopped = false
        frozen = false
        running = null
        queue.clear()
        true
    }

    /** Target-package switch fence (P0-8): cancel everything, drop old observations. */
    fun retarget(): Int = synchronized(lock) {
        var cancelled = 0
        while (true) {
            val req = queue.removeFirstOrNull() ?: break
            setState(req.id, ActionState.CANCELLED)
            cancelled++
        }
        running?.let {
            setState(it.id, ActionState.UNKNOWN)
            frozen = true
        }
        cancelled
    }

    fun stateOf(id: Long): ActionState? = synchronized(lock) { states[id] }
    fun isFrozen(): Boolean = synchronized(lock) { frozen }
    fun isStopped(): Boolean = synchronized(lock) { stopped }
    fun queuedCount(): Int = synchronized(lock) { queue.size }

    companion object {
        const val MAX_STATES = 512
        const val MAX_QUEUE = 32
    }
}


/** One-time human confirmation bound to a concrete element identity. */
data class PendingConfirmation(
    val id: Long,
    val elementNumber: Int,
    val fingerprint: String,
    val observationVersion: Long,
    val windowId: Int,
    val targetPackage: String,
    val label: String,
    val expiresAtMs: Long,
)

class ConfirmationGate {
    private var pending: PendingConfirmation? = null
    private var nextId = 1L
    @Synchronized
    fun request(element: NumberedElement, observation: Observation, nowMs: Long, ttlMs: Long = 60_000): PendingConfirmation? {
        val cur = pending
        if (cur != null && cur.expiresAtMs > nowMs) return null
        val p = PendingConfirmation(nextId++, element.number, element.identity.fingerprint(),
            observation.version, observation.windowId, observation.targetPackage, element.label, nowMs + ttlMs)
        pending = p
        return p
    }
    @Synchronized fun current(nowMs: Long): PendingConfirmation? =
        pending?.takeIf { it.expiresAtMs > nowMs }.also { if (it == null) pending = null }
    /** Approve consumes the confirmation exactly once; expired approves nothing. */
    @Synchronized fun approve(id: Long, nowMs: Long): PendingConfirmation? {
        val p = current(nowMs) ?: return null
        if (p.id != id) return null
        pending = null
        return p
    }
    @Synchronized fun reject(id: Long): Boolean {
        if (pending?.id != id) return false
        pending = null
        return true
    }
    @Synchronized fun clear() { pending = null }
}

data class ScreenAuditEntry(val tsMs: Long, val action: String, val detail: String, val outcome: String)

class ScreenAuditLog(private val max: Int = 200) {
    private val entries = ArrayDeque<ScreenAuditEntry>()
    @Synchronized fun add(action: String, detail: String, outcome: String, nowMs: Long = System.currentTimeMillis()) {
        entries.addLast(ScreenAuditEntry(nowMs, action, detail, outcome))
        while (entries.size > max) entries.removeFirst()
    }
    @Synchronized fun tail(n: Int = 20): List<ScreenAuditEntry> = entries.takeLast(n)
}
