package wherevercode.agent.core.webseat

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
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

    // ---- 352 ask-window lock: monotonic cap, race, expiry ----

    @Test
    fun renewTimeoutNeverCrosses900sCeiling() {
        assertEquals(300_000L, AskKeepAlivePolicy.renewTimeoutMs(0))
        assertEquals(
            300_000L, AskKeepAlivePolicy.renewTimeoutMs(600_000))
        // Last acquire is capped at the remaining time.
        assertEquals(
            1_000L, AskKeepAlivePolicy.renewTimeoutMs(899_000))
        assertEquals(1L, AskKeepAlivePolicy.renewTimeoutMs(899_999))
        assertEquals(0L, AskKeepAlivePolicy.renewTimeoutMs(900_000))
        assertEquals(0L, AskKeepAlivePolicy.renewTimeoutMs(-1))
    }

    @Test
    fun wallClockJumpsDoNotMoveAskWindowDeadline() {
        // The handle reads only the injected monotonic clock;
        // wall time jumping either way cannot stretch or
        // shrink the 900 s ceiling.
        var monotonicMs = 1_000_000L
        var wallMs = 1_700_000_000_000L
        var held = true
        var closes = 0
        val timeouts = mutableListOf<Long>()
        val handle = AskWindowHandle(
            countsProvider = {
                mapOf("held" to if (held) 1 else 0)
            },
            closeAction = { closes += 1; held = false },
            renewAction = { timeouts += it },
            clockMs = { monotonicMs },
            acquiredAtMs = monotonicMs,
        )
        // Wall jumps forward 10 days, monotonic barely moves:
        // renewal still allowed with a full window.
        wallMs += 10L * 24 * 3600 * 1000
        monotonicMs += 2_000L
        handle.renew()
        assertEquals(listOf(300_000L), timeouts)
        assertEquals(0, closes)
        // Wall jumps back 20 days; monotonic reaches 899 s:
        // only the remaining 1 s may be acquired.
        wallMs -= 20L * 24 * 3600 * 1000
        monotonicMs = 1_000_000L + 899_000L
        handle.renew()
        assertEquals(listOf(300_000L, 1_000L), timeouts)
        // Monotonic ceiling: renew proactively releases
        // instead of acquiring past the cap, whatever the
        // wall clock says.
        monotonicMs = 1_000_000L + 900_000L
        handle.renew()
        assertEquals(1, closes)
        assertFalse(held)
        assertEquals(2, timeouts.size)
        // After expiry close, renew is a no-op and close is
        // idempotent.
        handle.renew()
        handle.close()
        assertEquals(1, closes)
        assertEquals(2, timeouts.size)
        assertTrue(wallMs != 1_700_000_000_000L)
    }

    @Test
    fun closeThenRenewIsNoOpAndCountsAreLive() {
        var held = true
        var closes = 0
        var renews = 0
        val handle = AskWindowHandle(
            countsProvider = {
                mapOf("held" to if (held) 1 else 0)
            },
            closeAction = { closes += 1; held = false },
            renewAction = { renews += 1 },
            clockMs = { 0L },
            acquiredAtMs = 0L,
        )
        // counts() reads live state, not an acquire snapshot.
        assertEquals(1, handle.counts()["held"])
        held = false
        assertEquals(0, handle.counts()["held"])
        held = true
        handle.close()
        handle.close()
        handle.renew()
        assertEquals(1, closes)
        assertEquals(0, renews)
        assertEquals(0, handle.counts()["held"])
        assertTrue(handle.isClosed)
    }

    @Test
    fun concurrentCloseAndRenewNeverReacquireAfterClose() {
        var closedFlag = false
        var closes = 0
        var renewAfterClose = 0
        val handle = AskWindowHandle(
            countsProvider = { emptyMap() },
            closeAction = {
                synchronized(this) {
                    closes += 1
                    closedFlag = true
                }
            },
            renewAction = {
                synchronized(this) {
                    if (closedFlag) renewAfterClose += 1
                }
            },
            clockMs = { 0L },
            acquiredAtMs = 0L,
        )
        val threads = (1..8).map { i ->
            Thread {
                repeat(200) {
                    if (i % 2 == 0) handle.renew()
                    else handle.close()
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals(1, closes)
        assertEquals(0, renewAfterClose)
    }

    // ---- 352 ask window orchestration: three exit paths ----

    private class FakeWindowLock {
        var held = true
        var closes = 0
        var renews = 0
        val events = mutableListOf<String>()
        val handle = AskWindowHandle(
            countsProvider = {
                mapOf("held" to if (held) 1 else 0)
            },
            closeAction = {
                closes += 1
                held = false
                events += "close"
            },
            renewAction = {
                renews += 1
                events += "renew"
            },
            clockMs = { 0L },
            acquiredAtMs = 0L,
        )
    }

    @Test
    fun askWindowClosesOnSuccess() = runTest {
        val fake = FakeWindowLock()
        var terminalHeld: Int? = null
        val result = runAskKeepAliveWindow(
            gate = AskKeepAliveGate(),
            acquireLock = { fake.handle },
            hasExistingWebView = { true },
            wake = { },
            onTerminal = { lock ->
                fake.events += "terminal"
                terminalHeld = lock?.counts()?.get("held")
            },
            block = { "done" },
        )
        assertEquals("done", result)
        assertEquals(1, fake.closes)
        // Terminal sample runs before close, live counts.
        assertEquals(1, terminalHeld)
        assertEquals(
            listOf("terminal", "close"),
            fake.events.takeLast(2))
    }

    @Test
    fun askWindowClosesOnFailure() = runTest {
        val fake = FakeWindowLock()
        try {
            runAskKeepAliveWindow<String>(
                gate = AskKeepAliveGate(),
                acquireLock = { fake.handle },
                hasExistingWebView = { true },
                wake = { },
                block = { throw RuntimeException("ask failed") },
            )
            fail("failure must propagate")
        } catch (e: RuntimeException) {
            assertEquals("ask failed", e.message)
        }
        assertEquals(1, fake.closes)
        assertFalse(fake.held)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun askWindowClosesOnCancellationAndStopsRenewing() =
        runTest {
            val fake = FakeWindowLock()
            val job = async {
                runAskKeepAliveWindow(
                    gate = AskKeepAliveGate(),
                    acquireLock = { fake.handle },
                    hasExistingWebView = { true },
                    wake = { },
                    sleep = { delay(it) },
                    block = {
                        delay(60_000)
                        "never"
                    },
                )
            }
            advanceTimeBy(4_001)
            runCurrent()
            val renewsBeforeCancel = fake.renews
            assertTrue(renewsBeforeCancel >= 2)
            job.cancel()
            job.join()
            assertEquals(1, fake.closes)
            assertFalse(fake.held)
            // cancelAndJoin: no renew lands after close.
            val closeIndex = fake.events.indexOf("close")
            assertTrue(closeIndex >= 0)
            assertFalse(
                fake.events.drop(closeIndex + 1)
                    .contains("renew"))
        }

    @Test
    fun askWindowAcquireFailureIsLockFreeNotFatal() = runTest {
        val diagnostics = mutableListOf<String>()
        val result = runAskKeepAliveWindow(
            gate = AskKeepAliveGate(),
            acquireLock = {
                throw RuntimeException("no power service")
            },
            hasExistingWebView = { true },
            wake = { },
            onDiagnostic = { diagnostics += it },
            block = { "done" },
        )
        assertEquals("done", result)
        assertEquals(1, diagnostics.size)
        assertTrue(diagnostics[0].contains("no power service"))
    }

    @Test
    fun wifiLockOnlyHeldWhileWakeLockHeld() {
        // Wake missing/expired/released early + wifi held:
        // release now (deep sleep must not strand the
        // timeout-less wifi lock past the 900 s ceiling).
        assertEquals(
            AskKeepAlivePolicy.WifiLockAction.RELEASE,
            AskKeepAlivePolicy.wifiLockAction(
                wakeHeld = false, wifiHeld = true))
        // Wake missing + wifi not held: never acquire wifi.
        assertEquals(
            AskKeepAlivePolicy.WifiLockAction.NONE,
            AskKeepAlivePolicy.wifiLockAction(
                wakeHeld = false, wifiHeld = false))
        // Wake held + wifi dropped: re-acquire.
        assertEquals(
            AskKeepAlivePolicy.WifiLockAction.ACQUIRE,
            AskKeepAlivePolicy.wifiLockAction(
                wakeHeld = true, wifiHeld = false))
        assertEquals(
            AskKeepAlivePolicy.WifiLockAction.NONE,
            AskKeepAlivePolicy.wifiLockAction(
                wakeHeld = true, wifiHeld = true))
        // Expiry alarm trigger is elapsed-realtime based:
        // acquiredAt + 900 s, counting through deep sleep.
        assertEquals(
            1_900_000L,
            AskKeepAlivePolicy.expiryTriggerElapsedMs(
                1_000_000L))
    }

    @Test
    fun renewLostWakeReleasesWifiAndReacquiresNeither() {
        // GPT B1 sequence: wake already lost at renew entry
        // -> release wifi, acquire neither lock. Renewing
        // wake first would mask the loss.
        val events = mutableListOf<String>()
        AskKeepAlivePolicy.renewAskWindowLocks(
            timeoutMs = 300_000L,
            wakeHeld = { events += "wakeHeld"; false },
            acquireWake = { events += "acquireWake" },
            wifiHeld = { events += "wifiHeld"; true },
            acquireWifi = { events += "acquireWifi" },
            releaseWifi = { events += "releaseWifi" },
        )
        assertEquals(
            listOf("wakeHeld", "wifiHeld", "releaseWifi"),
            events)
        // Wake lost + wifi not held: no acquire at all.
        events.clear()
        AskKeepAlivePolicy.renewAskWindowLocks(
            timeoutMs = 300_000L,
            wakeHeld = { false },
            acquireWake = { events += "acquireWake" },
            wifiHeld = { false },
            acquireWifi = { events += "acquireWifi" },
            releaseWifi = { events += "releaseWifi" },
        )
        assertEquals(emptyList<String>(), events)
        // Wake still held: renew wake, wifi dropped ->
        // re-acquire wifi; wifi held -> leave both.
        events.clear()
        var wifi = false
        AskKeepAlivePolicy.renewAskWindowLocks(
            timeoutMs = 123_000L,
            wakeHeld = { true },
            acquireWake = { events += "acquireWake:$it" },
            wifiHeld = { wifi },
            acquireWifi = { events += "acquireWifi"; wifi = true },
            releaseWifi = { events += "releaseWifi" },
        )
        assertEquals(
            listOf("acquireWake:123000", "acquireWifi"),
            events)
        events.clear()
        AskKeepAlivePolicy.renewAskWindowLocks(
            timeoutMs = 60_000L,
            wakeHeld = { true },
            acquireWake = { events += "acquireWake:$it" },
            wifiHeld = { true },
            acquireWifi = { events += "acquireWifi" },
            releaseWifi = { events += "releaseWifi" },
        )
        assertEquals(listOf("acquireWake:60000"), events)
    }
}
