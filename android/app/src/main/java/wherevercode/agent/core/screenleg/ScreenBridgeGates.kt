package wherevercode.agent.core.screenleg

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Generation gate for ScreenCommandBridge: stop() during a blocking
 * long-poll must invalidate the in-flight generation so its claim
 * result is never executed after stop/restart (review 86b2952c).
 */
internal class BridgeGenerationGate {
    private val running = AtomicBoolean(false)
    private val generation = AtomicLong(0)

    /** Returns the new generation, or -1 if already running. */
    fun start(): Long {
        if (!running.compareAndSet(false, true)) return -1L
        return generation.incrementAndGet()
    }

    fun stop() {
        generation.incrementAndGet()
        running.set(false)
    }

    fun isCurrent(gen: Long): Boolean = running.get() && generation.get() == gen
}

/**
 * What pollOnce must do with a claimed command. stop() semantics:
 * it prevents starting a not-yet-started command (RELEASE it back
 * to the queue); it does not interrupt an action already executing
 * in ScreenLegHost — that action completes and its result is still
 * reported (REPORT), so no executed command is silently dropped.
 * Emergency stop of an in-flight gesture is the screen leg's own
 * screen_stop, not bridge stop().
 */
internal object BridgeClaimDecision {
    enum class Action { EXECUTE, RELEASE, REPORT }
    fun afterClaim(generationCurrent: Boolean): Action =
        if (generationCurrent) Action.EXECUTE else Action.RELEASE
    fun afterExecute(): Action = Action.REPORT
}

/** Coordinate bounds: finite, non-negative, last valid pixel is (width-1, height-1). */
internal object CoordinateGate {
    fun validTap(parts: List<Float>, width: Int, height: Int): Boolean =
        parts.size == 2 && validPoint(parts[0], parts[1], width, height)

    fun validSwipe(parts: List<Float>, width: Int, height: Int): Boolean =
        parts.size == 4 &&
            validPoint(parts[0], parts[1], width, height) &&
            validPoint(parts[2], parts[3], width, height)

    private fun validPoint(x: Float, y: Float, width: Int, height: Int): Boolean =
        x.isFinite() && y.isFinite() && x >= 0f && y >= 0f &&
            width > 0 && height > 0 && x < width && y < height
}

/**
 * Strict coordinate field parsing: exact field count, every field
 * non-empty and parseable as a finite float. A malformed field is
 * rejected outright, never silently dropped (dropping could shrink
 * a bad input into a valid-looking 2/4 coordinates).
 */
internal object CoordinateParser {
    fun parse(raw: String, expectedFields: Int): List<Float>? {
        val fields = raw.split(",")
        if (fields.size != expectedFields) return null
        val values = ArrayList<Float>(expectedFields)
        for (field in fields) {
            val trimmed = field.trim()
            if (trimmed.isEmpty()) return null
            val value = trimmed.toFloatOrNull() ?: return null
            if (!value.isFinite()) return null
            values.add(value)
        }
        return values
    }
}

/**
 * Raw global-action gate (review 43e05589): coordinate tap/swipe and
 * launch:<package> bypass element identity, so they get the same
 * tiering as element clicks, fail-closed:
 * - measured foreground unknown/blank -> deny (never guess the target);
 * - own App measured in foreground -> direct (same tier as own clicks);
 * - any other App -> only while a human approval is armed
 *   (diagnostics-page approve), otherwise deny. The agent setting a
 *   target package is NOT authorization: measured foreground must also
 *   match the claimed target for gestures.
 */
internal object RawGlobalActionGate {
    const val OWN_PACKAGE = "wherevercode.agent"

    fun gestureAllowed(
        measuredForeground: String?,
        claimedTarget: String?,
        humanArmed: Boolean,
    ): Boolean {
        if (measuredForeground.isNullOrBlank()) return false
        if (claimedTarget.isNullOrBlank()) return false
        if (measuredForeground != claimedTarget) return false
        if (measuredForeground == OWN_PACKAGE) return true
        return humanArmed
    }

    fun launchAllowed(packageToLaunch: String, humanArmed: Boolean): Boolean {
        if (packageToLaunch.isBlank()) return false
        if (packageToLaunch == OWN_PACKAGE) return true
        return humanArmed
    }
}

/**
 * Human arm state for raw control. ONLY the dedicated diagnostics-page
 * human entry arms it; approving a single element confirmation must
 * never arm raw control (review 2d762558) -- there is deliberately no
 * arm call on the element-approval path.
 */
internal class RawControlArmState {
    @Volatile private var armedUntilMs: Long = 0
    fun armByHuman(nowMs: Long, ttlMs: Long) { armedUntilMs = nowMs + ttlMs }
    /** Called by approvePending (element approval path): deliberately
     *  does NOT arm raw control. Regression-tested directly. */
    fun onElementApproved() { /* no-op by design, review 2d762558 */ }
    fun isArmed(nowMs: Long): Boolean = nowMs < armedUntilMs
    fun clear() { armedUntilMs = 0 }
}
