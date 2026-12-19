package wherevercode.agent.core.webseat

import kotlinx.coroutines.CancellationException

/**
 * Seat heartbeat freshness policy (mirror of iOS SeatHeartbeatPolicy).
 *
 * Root cause of the 2026-12-18 stale-duty incident: the heartbeat was
 * sent from inside the poll loop every 8 cycles. A cycle is nominally
 * 2 s, but it also polls every watched channel and handles messages
 * inline, so one answering round can stretch the gap far past the
 * platform's 45 s freshness line (observed age 54 s, fresh=false),
 * and failures were swallowed by runCatching. The heartbeat therefore
 * runs on its own 15 s loop, decoupled from polling/answering, beats
 * once more immediately before a reply is posted, and every failure
 * is recorded as an explicit diagnostic with a bounded retry delay
 * instead of silently expiring.
 */
// Dual-platform contract: Android SeatHeartbeatPolicy == iOS
// SeatHeartbeatPolicy (15 s interval, 45 s fresh window,
// 3/6/12/15 s failure retry, pre-reply beat, diagnostic
// cleared on recovery). Keep in sync.
object SeatHeartbeatPolicy {
    /** Steady-state heartbeat period: 15 s, well inside the 45 s line. */
    const val INTERVAL_MS = 15_000L

    /** Platform freshness window; age beyond this reads fresh=false. */
    const val FRESH_WINDOW_MS = 45_000L

    /** Delay before the single pre-reply heartbeat retry. */
    const val PRE_REPLY_RETRY_MS = 1_000L

    /**
     * Delay before the next beat. Success waits a full interval;
     * failures retry sooner (3 s / 6 s / 12 s) and then cap at the
     * interval, so a broken transport is retried explicitly and
     * often, never silently dropped for a whole cycle.
     */
    fun nextDelayMs(consecutiveFailures: Int): Long = when {
        consecutiveFailures <= 0 -> INTERVAL_MS
        consecutiveFailures == 1 -> 3_000L
        consecutiveFailures == 2 -> 6_000L
        consecutiveFailures == 3 -> 12_000L
        else -> INTERVAL_MS
    }

    fun isFresh(lastSuccessMs: Long, nowMs: Long): Boolean =
        lastSuccessMs > 0 && nowMs - lastSuccessMs <= FRESH_WINDOW_MS
}

/** Mutable per-seat heartbeat bookkeeping; diagnostics are explicit. */
class SeatHeartbeatTracker {
    var lastSuccessMs: Long = 0
        private set
    var consecutiveFailures: Int = 0
        private set
    var lastError: String? = null
        private set

    fun recordSuccess(nowMs: Long) {
        lastSuccessMs = nowMs
        consecutiveFailures = 0
        lastError = null
    }

    /** Records a failure and returns the diagnostic line to surface. */
    fun recordFailure(nowMs: Long, error: String?): String {
        consecutiveFailures += 1
        lastError = error?.takeIf { it.isNotBlank() } ?: "unknown error"
        val age = ageMs(nowMs)
        return "heartbeat failed (#$consecutiveFailures): $lastError; " +
            "last success age=${if (age < 0) "never" else "${age}ms"}; " +
            "retry in ${SeatHeartbeatPolicy.nextDelayMs(consecutiveFailures)}ms"
    }

    fun ageMs(nowMs: Long): Long =
        if (lastSuccessMs <= 0) -1 else nowMs - lastSuccessMs

    fun isFresh(nowMs: Long): Boolean =
        SeatHeartbeatPolicy.isFresh(lastSuccessMs, nowMs)
}

/**
 * Independent heartbeat loop: beats immediately, then every
 * [SeatHeartbeatPolicy.INTERVAL_MS] on success or after the bounded
 * failure-retry delay. Runs as its own coroutine so a long poll /
 * answer round can never starve it. Cancellation propagates.
 * [maxBeats] bounds the loop for tests; null means run until cancelled.
 */
suspend fun runSeatHeartbeatLoop(
    tracker: SeatHeartbeatTracker,
    nowMs: () -> Long,
    sleep: suspend (Long) -> Unit,
    beat: suspend () -> Unit,
    onDiagnostic: (String) -> Unit = {},
    maxBeats: Int? = null,
) {
    var beats = 0
    while (maxBeats == null || beats < maxBeats) {
        beats += 1
        try {
            beat()
            tracker.recordSuccess(nowMs())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onDiagnostic(tracker.recordFailure(nowMs(), e.message))
        }
        if (maxBeats != null && beats >= maxBeats) break
        sleep(SeatHeartbeatPolicy.nextDelayMs(tracker.consecutiveFailures))
    }
}

/**
 * Pre-reply heartbeat: one beat immediately before posting a reply,
 * with exactly one explicit retry on failure. Returns whether a beat
 * landed; a double failure is diagnosed, not silent, and the caller
 * still posts (the periodic loop keeps retrying freshness).
 */
suspend fun heartbeatBeforeReply(
    tracker: SeatHeartbeatTracker,
    nowMs: () -> Long,
    sleep: suspend (Long) -> Unit,
    beat: suspend () -> Unit,
    onDiagnostic: (String) -> Unit = {},
): Boolean {
    repeat(2) { attempt ->
        try {
            beat()
            tracker.recordSuccess(nowMs())
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onDiagnostic(
                "pre-reply " + tracker.recordFailure(nowMs(), e.message))
            if (attempt == 0) sleep(SeatHeartbeatPolicy.PRE_REPLY_RETRY_MS)
        }
    }
    return false
}

/**
 * Idempotent keep-alive guard (foreground-service wake lock):
 * start acquires once, stop releases once, repeated calls are no-ops.
 * Stopping duty / destroying the service must call [stop] so the
 * lock is never leaked; [held] is the honest current state.
 */
class KeepAliveGuard(
    private val acquire: () -> Unit,
    private val release: () -> Unit,
) {
    var held: Boolean = false
        private set

    fun start(): Boolean {
        if (held) return false
        acquire()
        held = true
        return true
    }

    /** Re-acquire a bounded lock before its timeout expires. */
    fun renew(): Boolean {
        if (!held) return start()
        release()
        acquire()
        held = true
        return true
    }

    fun stop(): Boolean {
        if (!held) return false
        held = false
        release()
        return true
    }
}

/**
 * Duty heartbeat lifecycle, split from the host Activity lifecycle.
 *
 * The poll/answer loop needs the Activity's WebView host, so it must
 * pause when the Activity goes to background (screen off). The duty
 * heartbeat is plain HTTP transport with no WebView/main-thread host
 * dependency, and the foreground service + wake lock keep the process
 * and CPU alive, so it must keep beating while the seat is on duty.
 * Conflating the two (Activity onPause cancelling the heartbeat and
 * reporting background/healthy=false) made screen-off duty go
 * offline despite the wake lock: a wake lock cannot revive a
 * cancelled coroutine.
 *
 * Transitions:
 * - [onHostForeground]: duty starts/resumes, poll may run.
 * - [onHostBackground]: poll pauses, duty heartbeat continues.
 * - [stopDuty]: duty ends; heartbeat and poll both stop, the caller
 *   reports resting and releases the wake lock.
 */
class SeatDutyLifecycle {
    var dutyActive: Boolean = false
        private set
    var hostForeground: Boolean = false
        private set

    /** Heartbeat runs whenever the seat is on duty, foreground or not. */
    val heartbeatShouldRun: Boolean get() = dutyActive

    /** Poll/answer needs the foreground WebView host. */
    val pollShouldRun: Boolean get() = dutyActive && hostForeground

    fun onHostForeground() {
        dutyActive = true
        hostForeground = true
    }

    fun onHostBackground() {
        // Duty is untouched: backgrounding the host (screen off) must
        // not cancel the heartbeat or report the seat resting.
        hostForeground = false
    }

    fun stopDuty() {
        dutyActive = false
        hostForeground = false
    }
}
