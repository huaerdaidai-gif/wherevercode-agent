package wherevercode.agent.core.webseat

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Ask-phase screen-off keep-alive policy (339 device evidence,
 * 2026-12-20): the duty poll now claims screen-off within
 * seconds, but the ask itself (NAV/TYPE/SEND/EXTRACT) still
 * froze — poll running does not prove the WebView page JS
 * executes with the screen off. The visibility shim is a
 * defineProperty on the current document, so NAV to a new
 * document drops it, and nothing re-woke the renderer during
 * the long EXTRACT wait.
 *
 * Policy + lock-window orchestration, unit-tested with
 * fakes (the only Android touch is the default monotonic
 * clock): while (and only while) an ask is active, wake
 * the existing WebView every [INTERVAL_MS]. Ending the
 * ask, cancelling it, or stopping duty ends the periodic
 * wake; the wake never creates a WebView and never
 * restarts duty/poll/heartbeat (fail-closed: no ask, no
 * periodic wake). This never lights the screen — the 352
 * ask-window partial wake/wifi locks below hold CPU/radio
 * only, no keep-screen-on flag.
 */
object AskKeepAlivePolicy {
    /** Periodic wake cadence during an ask. Shorter than the
     *  3 s EXTRACT poll and the 10 s eval timeout so a frozen
     *  renderer is re-woken before an eval can time out. */
    const val INTERVAL_MS: Long = 2_000L

    /** 352 ask-window wake/wifi lock bound: covers the
     * whole ask (NAV..EXTRACT, extract alone may poll
     * 300 x 800 ms) and self-releases even if the ask
     * coroutine dies without running its finally. */
    const val ASK_WINDOW_LOCK_MS: Long = 300_000L

    /** Hard cap for ask-window lock renewal: renewals in
     * the 2 s keep-alive loop may extend past one window
     * but never past this total from acquire. */
    const val ASK_WINDOW_LOCK_MAX_MS: Long = 900_000L

    fun mayRenew(elapsedMs: Long): Boolean =
        elapsedMs in 0 until ASK_WINDOW_LOCK_MAX_MS

    /** Timeout for one renewal acquire, hard-capped so the
     *  last acquire can never run past the 900 s ceiling:
     *  at 899 s elapsed the timeout is 1 s, not 300 s.
     *  0 = ceiling reached, release instead of renewing.
     *  [elapsedMs] must come from a monotonic clock
     *  (SystemClock.elapsedRealtime), never wall time, so a
     *  wall-clock jump cannot stretch or shrink the cap. */
    fun renewTimeoutMs(elapsedMs: Long): Long =
        if (!mayRenew(elapsedMs)) {
            0L
        } else {
            minOf(
                ASK_WINDOW_LOCK_MS,
                ASK_WINDOW_LOCK_MAX_MS - elapsedMs,
            )
        }

    /** Periodic wake is allowed only for a live ask on an
     *  already-created WebView, and never after duty stopped
     *  mid-ask. */
    /** WifiLock has no timeout API, so it may only be held
     *  while the (timeout-bounded) wake lock is held: wake
     *  missing/expired/released early means release wifi
     *  now, never acquire it. Deep sleep cannot strand a
     *  wifi lock whose wake lock is gone (352 rework:
     *  Handler.postDelayed runs on uptimeMillis and stalls
     *  in deep sleep, so the expiry path must not depend
     *  on it alone). */
    enum class WifiLockAction { ACQUIRE, RELEASE, NONE }

    fun wifiLockAction(
        wakeHeld: Boolean,
        wifiHeld: Boolean,
    ): WifiLockAction = when {
        !wakeHeld && wifiHeld -> WifiLockAction.RELEASE
        wakeHeld && !wifiHeld -> WifiLockAction.ACQUIRE
        else -> WifiLockAction.NONE
    }

    /** ELAPSED_REALTIME trigger for the 900 s expiry alarm:
     *  elapsed-realtime keeps counting through deep sleep
     *  (unlike uptimeMillis/Handler delays). AlarmManager
     *  .set() is inexact and not AllowWhileIdle, so in Doze
     *  delivery may wait for a maintenance window: locks
     *  are released no later than the first deliverable
     *  moment at/after the ceiling, not guaranteed exactly
     *  at it. Whether to switch to setAndAllowWhileIdle
     *  awaits device evidence. */
    fun expiryTriggerElapsedMs(acquiredAtElapsedMs: Long): Long =
        acquiredAtElapsedMs + ASK_WINDOW_LOCK_MAX_MS

    /**
     * One ask-window renewal, injectable for sequence tests
     * (GPT B1): read the real wake-held state FIRST. If the
     * wake lock is already gone (missing/expired/released
     * early), release a held wifi lock and re-acquire
     * NEITHER lock — renewing wake first would mask the
     * loss and strand the timeout-less wifi lock. Only a
     * still-held wake lock is renewed; wifi then follows
     * [wifiLockAction] on the post-renew held state.
     */
    fun renewAskWindowLocks(
        timeoutMs: Long,
        wakeHeld: () -> Boolean,
        acquireWake: (Long) -> Unit,
        wifiHeld: () -> Boolean,
        acquireWifi: () -> Unit,
        releaseWifi: () -> Unit,
    ) {
        if (!wakeHeld()) {
            if (wifiHeld()) releaseWifi()
            return
        }
        acquireWake(timeoutMs)
        when (wifiLockAction(wakeHeld(), wifiHeld())) {
            WifiLockAction.RELEASE -> releaseWifi()
            WifiLockAction.ACQUIRE -> acquireWifi()
            WifiLockAction.NONE -> Unit
        }
    }

    fun shouldWake(
        askActive: Boolean,
        dutyStopped: Boolean,
        hasExistingWebView: Boolean,
    ): Boolean = askActive && !dutyStopped && hasExistingWebView
}

/**
 * Ask keep-alive state for one seat session. [beginAsk] opens
 * the gate for exactly one ask (the session ask mutex already
 * serialises asks); [endAsk] closes it on success, failure
 * and cancellation alike; [stopDuty] latches it shut so a
 * duty stop mid-ask ends periodic waking and nothing here
 * can pull duty back up. A later explicit ask (e.g. a user
 * single-chat ask after duty stopped) reopens via [beginAsk].
 */
class AskKeepAliveGate {
    @Volatile
    var askActive: Boolean = false
        private set

    @Volatile
    var dutyStopped: Boolean = false
        private set

    fun beginAsk() {
        dutyStopped = false
        askActive = true
    }

    fun endAsk() {
        askActive = false
    }

    fun stopDuty() {
        dutyStopped = true
        askActive = false
    }

    fun shouldWake(hasExistingWebView: Boolean): Boolean =
        AskKeepAlivePolicy.shouldWake(askActive, dutyStopped, hasExistingWebView)
}

/**
 * Periodic wake loop for one ask. Wakes immediately, then
 * every [AskKeepAlivePolicy.INTERVAL_MS], and returns as soon
 * as [shouldWake] reads false (ask ended/cancelled, duty
 * stopped, or no existing WebView) — checked before every
 * wake and after every sleep, so no wake fires after the
 * gate closes. A failing wake is reported via [onDiagnostic]
 * in full and the loop keeps its cadence (the ask's own eval
 * timeouts remain the failure judge); cancellation always
 * propagates.
 */
suspend fun runAskKeepAliveLoop(
    shouldWake: () -> Boolean,
    wake: suspend () -> Unit,
    sleep: suspend (Long) -> Unit,
    onDiagnostic: (String) -> Unit = {},
) {
    while (shouldWake()) {
        try {
            wake()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onDiagnostic(
                "ask keep-alive wake failed: " +
                    "${e.javaClass.simpleName}: ${e.message}",
            )
        }
        if (!shouldWake()) break
        sleep(AskKeepAlivePolicy.INTERVAL_MS)
    }
}

/**
 * 352 duty power state shared between AgentService (writer)
 * and the ask power snapshot (reader) without a package
 * cycle. Flags only; the locks themselves stay owned by
 * the service / the ask window.
 */
object DutyPowerState {
    @Volatile
    var fgsRunning: Boolean = false

    @Volatile
    var dutyWakeLockHeld: Boolean = false
}

/**
 * One ask-window lock handle (352): partial wake lock +
 * wifi lock held for exactly one ask, released by [close]
 * on completion, failure and cancellation alike. [counts]
 * is the diag evidence (held or not), never lock internals.
 *
 * Race/expiry discipline (352 rework): [closed] is atomic
 * and close/renew are mutually exclusive, so a renew racing
 * close can never re-acquire after the release (the wifi
 * lock has no timeout API and would leak). Renewal reads
 * the injected monotonic [clockMs] (default
 * SystemClock.elapsedRealtime; wall-clock jumps do not move
 * the deadline), acquires only for the time remaining to
 * the 900 s ceiling, and at/after the ceiling proactively
 * closes (releasing both locks) instead of merely refusing
 * to renew. [counts] reads live held state on every call,
 * never an acquire-time snapshot, so the terminal diag
 * shows the locks as they are at ask end (including an
 * expiry release mid-ask).
 */
class AskWindowHandle(
    private val countsProvider: () -> Map<String, Int>,
    private val closeAction: () -> Unit,
    private val renewAction: (timeoutMs: Long) -> Unit = {},
    private val clockMs: () -> Long =
        { SystemClock.elapsedRealtime() },
    acquiredAtMs: Long? = null,
) : AutoCloseable {
    private val acquiredAtMs: Long = acquiredAtMs ?: clockMs()
    private val closed = AtomicBoolean(false)
    private val lock = Any()

    val isClosed: Boolean get() = closed.get()

    /** Live held counts, read at call time. */
    fun counts(): Map<String, Int> = countsProvider()

    override fun close() {
        synchronized(lock) {
            if (closed.compareAndSet(false, true)) {
                closeAction.invoke()
            }
        }
    }

    fun renew() {
        synchronized(lock) {
            if (closed.get()) return
            val timeoutMs = AskKeepAlivePolicy.renewTimeoutMs(
                clockMs() - acquiredAtMs)
            if (timeoutMs <= 0L) {
                // 900 s ceiling: actively release both locks
                // now; do not leave the wifi lock held until
                // the ask finally happens to run.
                if (closed.compareAndSet(false, true)) {
                    closeAction.invoke()
                }
                return
            }
            renewAction.invoke(timeoutMs)
        }
    }
}

/**
 * One ask under the keep-alive gate + ask-window lock
 * (352): opens the gate, acquires the window lock via the
 * injected [acquireLock] (null/failure = lock-free ask,
 * reported via [onDiagnostic], never thrown into the ask),
 * runs the 2 s wake loop (renewing the window lock each
 * wake) beside [block], and in finally — success, failure
 * and cancellation alike — closes the gate, cancelAndJoins
 * the wake loop so no renew can race past the release,
 * samples [onTerminal] with the lock still in its live
 * state, then closes the lock exactly once. Extracted from
 * the engine session so the three exit paths are unit
 * tested with a fake handle; the engine supplies the real
 * WebView wake and diag sinks.
 */
suspend fun <T> runAskKeepAliveWindow(
    gate: AskKeepAliveGate,
    acquireLock: () -> AskWindowHandle?,
    hasExistingWebView: () -> Boolean,
    wake: suspend () -> Unit,
    onLockAcquired: suspend (AskWindowHandle?) -> Unit = {},
    onTerminal: (AskWindowHandle?) -> Unit = {},
    sleep: suspend (Long) -> Unit = { delay(it) },
    onDiagnostic: (String) -> Unit = {},
    block: suspend () -> T,
): T = coroutineScope {
    gate.beginAsk()
    var windowLock: AskWindowHandle? = null
    var keepAlive: kotlinx.coroutines.Job? = null
    try {
        windowLock = try {
            acquireLock()
        } catch (e: Exception) {
            onDiagnostic(
                "ask window lock failed: " +
                    "${e.javaClass.simpleName}: ${e.message}",
            )
            null
        }
        onLockAcquired(windowLock)
        keepAlive = launch {
            runAskKeepAliveLoop(
                shouldWake = {
                    gate.shouldWake(
                        hasExistingWebView = hasExistingWebView())
                },
                wake = { windowLock?.renew(); wake() },
                sleep = sleep,
                onDiagnostic = onDiagnostic,
            )
        }
        block()
    } finally {
        gate.endAsk()
        // Wait for the wake loop to actually finish before
        // the terminal sample + release: a bare cancel()
        // lets a renew already in flight land after close.
        // NonCancellable so a cancelled ask still joins and
        // still releases (join in a cancelled scope would
        // throw and skip the release below).
        withContext(NonCancellable) {
            keepAlive?.cancelAndJoin()
        }
        try {
            onTerminal(windowLock)
        } finally {
            windowLock?.close()
        }
    }
}
