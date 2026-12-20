package wherevercode.agent.core.webseat

import kotlinx.coroutines.CancellationException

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
 * Pure policy, unit-tested without Android: while (and only
 * while) an ask is active, wake the existing WebView every
 * [INTERVAL_MS]. Ending the ask, cancelling it, or stopping
 * duty ends the periodic wake; the wake never creates a
 * WebView and never restarts duty/poll/heartbeat (fail-closed:
 * no ask, no periodic wake). This never lights the screen —
 * no wake-lock or keep-screen-on flag is involved here.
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

    /** Periodic wake is allowed only for a live ask on an
     *  already-created WebView, and never after duty stopped
     *  mid-ask. */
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
 */
class AskWindowHandle(
    val counts: Map<String, Int>,
    private val close: () -> Unit,
    private val renewAction: () -> Unit = {},
) : AutoCloseable {
    override fun close() = close.invoke()
    fun renew() = renewAction.invoke()
}
