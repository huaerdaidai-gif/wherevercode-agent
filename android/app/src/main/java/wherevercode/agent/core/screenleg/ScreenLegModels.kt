package wherevercode.agent.core.screenleg

import java.security.MessageDigest

/**
 * Screen-leg feasibility (2026-12-16): pure models + action queue.
 * No Android types here so the safety logic is unit-testable on the JVM.
 * Design: workspace screen-leg plan + P0 safety gate v2 (GPT conditional pass).
 */

/** Identity of one accessibility node. Clicks bind to this, never to coordinates. */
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
) {
    /** Stable short fingerprint used in plans and audit logs. */
    fun fingerprint(): String {
        val raw = listOf(
            packageName, windowId.toString(), className, text, contentDescription,
            viewIdResourceName, clickable.toString(), enabled.toString(),
            checked.toString(), selected.toString(), bounds,
        ).joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }
}

data class NumberedElement(
    val number: Int,
    val identity: NodeIdentity,
    val label: String,
    val password: Boolean,
)

/** One observation of the target window. [version] increments on every a11y event. */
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
}

data class ClickRequest(
    val id: Long,
    val elementNumber: Int,
    val expectedFingerprint: String,
    val observationVersion: Long,
)

enum class ActionState { QUEUED, RUNNING, DONE, CANCELLED, UNKNOWN }

/**
 * Execution queue with emergency stop (R3).
 * - emergencyStop() cancels every QUEUED action for real (they never run).
 * - A RUNNING action cannot be un-injected; if its result is unknown the
 *   queue freezes: nothing further runs until a human unfreezes it.
 */
class ScreenLegActionQueue {
    private val lock = Any()
    private val queue = ArrayDeque<ClickRequest>()
    private var running: ClickRequest? = null
    private var frozen = false
    private var stopped = false
    private var nextId = 1L
    private val states = mutableMapOf<Long, ActionState>()

    fun enqueue(elementNumber: Int, expectedFingerprint: String, observationVersion: Long): ClickRequest? =
        synchronized(lock) {
            if (stopped || frozen) return null
            val req = ClickRequest(nextId++, elementNumber, expectedFingerprint, observationVersion)
            queue.addLast(req)
            states[req.id] = ActionState.QUEUED
            req
        }

    /** Takes the next queued action as RUNNING, or null if none / stopped / frozen. */
    fun takeNext(): ClickRequest? = synchronized(lock) {
        if (stopped || frozen || running != null) return null
        val req = queue.removeFirstOrNull() ?: return null
        running = req
        states[req.id] = ActionState.RUNNING
        req
    }

    fun complete(id: Long, outcome: ClickOutcome) {
        synchronized(lock) {
            if (running?.id == id) running = null
            states[id] = ActionState.DONE
            if (outcome == ClickOutcome.REJECTED_PERFORM_FAILED) {
                // Result unknown: freeze, never auto-retry (P0-5).
                states[id] = ActionState.UNKNOWN
                frozen = true
            }
        }
    }

    /** Cancels all queued actions; returns how many were cancelled. Running one is marked UNKNOWN + freeze. */
    fun emergencyStop(): Int = synchronized(lock) {
        stopped = true
        var cancelled = 0
        while (true) {
            val req = queue.removeFirstOrNull() ?: break
            states[req.id] = ActionState.CANCELLED
            cancelled++
        }
        running?.let {
            states[it.id] = ActionState.UNKNOWN
            frozen = true
        }
        cancelled
    }

    /** Human-only recovery: clears stop/freeze. Queued actions were already cancelled, never resumed. */
    fun resetByHuman() {
        synchronized(lock) {
            stopped = false
            frozen = false
            running = null
            queue.clear()
        }
    }

    fun stateOf(id: Long): ActionState? = synchronized(lock) { states[id] }
    fun isFrozen(): Boolean = synchronized(lock) { frozen }
    fun isStopped(): Boolean = synchronized(lock) { stopped }
    fun queuedCount(): Int = synchronized(lock) { queue.size }
}
