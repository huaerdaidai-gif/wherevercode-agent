package wherevercode.agent.core.webseat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Behaviour fixtures for ask-phase screen-off keep-alive
 * (339: poll claims screen-off, ask froze, claim went
 * unknown_final). Negative cases are the point: no ask means
 * no periodic wake, ending/cancelling the ask stops it, and
 * stopDuty is never pulled back up by the wake loop.
 */
class AskKeepAlivePolicyTest {

    @Test
    fun intervalIs2sInsideEvalTimeoutAndExtractPoll() {
        assertEquals(2_000L, AskKeepAlivePolicy.INTERVAL_MS)
        assertTrue(AskKeepAlivePolicy.INTERVAL_MS < 3_000L)
        assertTrue(AskKeepAlivePolicy.INTERVAL_MS < 10_000L)
    }

    @Test
    fun wakeOnlyDuringLiveAskOnExistingWebView() {
        assertTrue(AskKeepAlivePolicy.shouldWake(
            askActive = true, dutyStopped = false,
            hasExistingWebView = true))
        // Non-ask: never periodic-wake (heartbeat/probe own
        // their wakes; this loop must not run idle).
        assertFalse(AskKeepAlivePolicy.shouldWake(
            askActive = false, dutyStopped = false,
            hasExistingWebView = true))
        // Duty stopped mid-ask: gate shut.
        assertFalse(AskKeepAlivePolicy.shouldWake(
            askActive = true, dutyStopped = true,
            hasExistingWebView = true))
        // No WebView yet: wake must not create one.
        assertFalse(AskKeepAlivePolicy.shouldWake(
            askActive = true, dutyStopped = false,
            hasExistingWebView = false))
    }

    @Test
    fun gateLifecycleBeginEndStopDuty() {
        val gate = AskKeepAliveGate()
        assertFalse(gate.shouldWake(hasExistingWebView = true))
        gate.beginAsk()
        assertTrue(gate.shouldWake(hasExistingWebView = true))
        assertFalse(gate.shouldWake(hasExistingWebView = false))
        gate.endAsk()
        assertFalse(gate.shouldWake(hasExistingWebView = true))
        // stopDuty mid-ask latches shut; endAsk after it does
        // not reopen, and nothing reopens until a new ask.
        gate.beginAsk()
        gate.stopDuty()
        assertFalse(gate.shouldWake(hasExistingWebView = true))
        gate.endAsk()
        assertFalse(gate.shouldWake(hasExistingWebView = true))
        // A later explicit ask reopens for that ask only.
        gate.beginAsk()
        assertTrue(gate.shouldWake(hasExistingWebView = true))
        gate.endAsk()
        assertFalse(gate.shouldWake(hasExistingWebView = true))
    }

    @Test
    fun loopWakesEvery2sOnlyWhileAskActive() = runTest {
        val gate = AskKeepAliveGate()
        gate.beginAsk()
        var wakes = 0
        val sleeps = mutableListOf<Long>()
        runAskKeepAliveLoop(
            shouldWake = { gate.shouldWake(hasExistingWebView = true) },
            wake = {
                wakes += 1
                if (wakes == 3) gate.endAsk()
            },
            sleep = { sleeps += it },
        )
        // Immediate wake + 2 s cadence; ask end stops the loop
        // with no wake after the gate closed.
        assertEquals(3, wakes)
        assertEquals(listOf(2_000L, 2_000L), sleeps)
    }

    @Test
    fun loopNeverWakesWhenNoAsk() = runTest {
        val gate = AskKeepAliveGate()
        var wakes = 0
        runAskKeepAliveLoop(
            shouldWake = { gate.shouldWake(hasExistingWebView = true) },
            wake = { wakes += 1 },
            sleep = { fail("must not sleep when gate is shut") },
        )
        assertEquals(0, wakes)
    }

    @Test
    fun stopDutyMidAskStopsLoopAndDoesNotRestartIt() = runTest {
        val gate = AskKeepAliveGate()
        gate.beginAsk()
        var wakes = 0
        runAskKeepAliveLoop(
            shouldWake = { gate.shouldWake(hasExistingWebView = true) },
            wake = {
                wakes += 1
                if (wakes == 2) gate.stopDuty()
            },
            sleep = { },
        )
        assertEquals(2, wakes)
        // Re-entering the loop after stopDuty wakes nothing:
        // the keep-alive cannot pull duty back up.
        runAskKeepAliveLoop(
            shouldWake = { gate.shouldWake(hasExistingWebView = true) },
            wake = { wakes += 1 },
            sleep = { },
        )
        assertEquals(2, wakes)
    }

    @Test
    fun wakeFailureIsDiagnosedInFullAndCadenceContinues() = runTest {
        val gate = AskKeepAliveGate()
        gate.beginAsk()
        var wakes = 0
        val diagnostics = mutableListOf<String>()
        runAskKeepAliveLoop(
            shouldWake = { gate.shouldWake(hasExistingWebView = true) },
            wake = {
                wakes += 1
                if (wakes == 1) throw RuntimeException("renderer gone")
                if (wakes == 2) gate.endAsk()
            },
            sleep = { },
            onDiagnostic = { diagnostics += it },
        )
        assertEquals(2, wakes)
        assertEquals(1, diagnostics.size)
        assertTrue(diagnostics[0].contains("ask keep-alive wake failed"))
        assertTrue(diagnostics[0].contains("renderer gone"))
    }

    @Test
    fun cancellationPropagatesOutOfLoop() = runTest {
        val gate = AskKeepAliveGate()
        gate.beginAsk()
        try {
            runAskKeepAliveLoop(
                shouldWake = { gate.shouldWake(hasExistingWebView = true) },
                wake = { throw CancellationException("ask cancelled") },
                sleep = { },
            )
            fail("cancellation must propagate, not be swallowed")
        } catch (e: CancellationException) {
            assertEquals("ask cancelled", e.message)
        }
    }
}
