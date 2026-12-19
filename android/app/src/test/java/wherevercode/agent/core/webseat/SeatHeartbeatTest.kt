package wherevercode.agent.core.webseat

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behaviour fixtures for seat heartbeat freshness + screen-off
 * keep-alive (2026-12-18): 15 s independent beats, pre-reply beat,
 * explicit failure diagnostics with bounded retry, and keep-alive
 * start/stop/release. Mirror of the iOS SeatHeartbeat tests.
 */
class SeatHeartbeatTest {

    @Test
    fun intervalIs15sInside45sFreshWindow() {
        assertEquals(15_000L, SeatHeartbeatPolicy.INTERVAL_MS)
        assertEquals(45_000L, SeatHeartbeatPolicy.FRESH_WINDOW_MS)
        assertTrue(SeatHeartbeatPolicy.isFresh(1_000, 1_000 + 45_000))
        assertFalse(SeatHeartbeatPolicy.isFresh(1_000, 1_000 + 45_001))
        assertFalse(SeatHeartbeatPolicy.isFresh(0, 1_000))
    }

    @Test
    fun failureRetryDelaysAreBoundedAndExplicit() {
        assertEquals(15_000L, SeatHeartbeatPolicy.nextDelayMs(0))
        assertEquals(3_000L, SeatHeartbeatPolicy.nextDelayMs(1))
        assertEquals(6_000L, SeatHeartbeatPolicy.nextDelayMs(2))
        assertEquals(12_000L, SeatHeartbeatPolicy.nextDelayMs(3))
        assertEquals(15_000L, SeatHeartbeatPolicy.nextDelayMs(4))
        assertEquals(15_000L, SeatHeartbeatPolicy.nextDelayMs(99))
    }

    @Test
    fun loopBeatsEvery15sIndependentOfPollWork() = runTest {
        val tracker = SeatHeartbeatTracker()
        var now = 0L
        val beatTimes = mutableListOf<Long>()
        val sleeps = mutableListOf<Long>()
        runSeatHeartbeatLoop(
            tracker = tracker,
            nowMs = { now },
            sleep = { ms -> sleeps += ms; now += ms },
            beat = { beatTimes += now },
            maxBeats = 4,
        )
        // Immediate first beat, then exactly every 15 s.
        assertEquals(listOf(0L, 15_000L, 30_000L, 45_000L), beatTimes)
        assertEquals(listOf(15_000L, 15_000L, 15_000L), sleeps)
        assertTrue(tracker.isFresh(now))
        assertEquals(0, tracker.consecutiveFailures)
    }

    @Test
    fun loopFailureIsDiagnosedAndRetriedSoonerNotSilent() = runTest {
        val tracker = SeatHeartbeatTracker()
        var now = 0L
        var attempts = 0
        val diagnostics = mutableListOf<String>()
        val sleeps = mutableListOf<Long>()
        runSeatHeartbeatLoop(
            tracker = tracker,
            nowMs = { now },
            sleep = { ms -> sleeps += ms; now += ms },
            beat = {
                attempts += 1
                if (attempts <= 2) throw RuntimeException("network down")
            },
            onDiagnostic = { diagnostics += it },
            maxBeats = 3,
        )
        assertEquals(2, diagnostics.size)
        assertTrue(diagnostics[0].contains("heartbeat failed (#1)"))
        assertTrue(diagnostics[0].contains("network down"))
        assertTrue(diagnostics[1].contains("heartbeat failed (#2)"))
        // Retry after 3 s then 6 s; success resets the failure count.
        assertEquals(listOf(3_000L, 6_000L), sleeps)
        assertEquals(0, tracker.consecutiveFailures)
        assertTrue(tracker.isFresh(now))
    }

    @Test
    fun preReplyBeatRetriesOnceThenReports() = runTest {
        val tracker = SeatHeartbeatTracker()
        var attempts = 0
        val diagnostics = mutableListOf<String>()
        val ok = heartbeatBeforeReply(
            tracker = tracker,
            nowMs = { 100_000L },
            sleep = { },
            beat = {
                attempts += 1
                if (attempts == 1) throw RuntimeException("timeout")
            },
            onDiagnostic = { diagnostics += it },
        )
        assertTrue(ok)
        assertEquals(2, attempts)
        assertEquals(1, diagnostics.size)
        assertTrue(diagnostics[0].startsWith("pre-reply heartbeat failed"))
        assertTrue(tracker.isFresh(100_000L))
    }

    @Test
    fun preReplyDoubleFailureIsDiagnosedNotSilent() = runTest {
        val tracker = SeatHeartbeatTracker()
        val diagnostics = mutableListOf<String>()
        val ok = heartbeatBeforeReply(
            tracker = tracker,
            nowMs = { 200_000L },
            sleep = { },
            beat = { throw RuntimeException("offline") },
            onDiagnostic = { diagnostics += it },
        )
        assertFalse(ok)
        assertEquals(2, diagnostics.size)
        assertEquals(2, tracker.consecutiveFailures)
        assertFalse(tracker.isFresh(200_000L))
    }

    @Test
    fun trackerDiagnosticClearsOnRecovery() {
        val tracker = SeatHeartbeatTracker()
        tracker.recordFailure(1_000, "network down")
        assertEquals(1, tracker.consecutiveFailures)
        assertEquals("network down", tracker.lastError)
        tracker.recordSuccess(4_000)
        assertEquals(0, tracker.consecutiveFailures)
        assertEquals(null, tracker.lastError)
        assertTrue(tracker.isFresh(4_000))
    }

    @Test
    fun keepAliveStartStopReleaseIsIdempotent() {
        var acquires = 0
        var releases = 0
        val guard = KeepAliveGuard(
            acquire = { acquires += 1 },
            release = { releases += 1 },
        )
        assertFalse(guard.held)
        assertTrue(guard.start())
        assertTrue(guard.held)
        // Repeated start (e.g. onStartCommand) must not re-acquire.
        assertFalse(guard.start())
        assertEquals(1, acquires)
        // Stopping duty releases exactly once; repeat stop is a no-op.
        assertTrue(guard.stop())
        assertFalse(guard.held)
        assertFalse(guard.stop())
        assertEquals(1, releases)
        // A later duty period can acquire again.
        assertTrue(guard.start())
        assertEquals(2, acquires)
        assertTrue(guard.stop())
        assertEquals(2, releases)
    }

    @Test
    fun keepAliveRenewReacquiresBoundedLock() {
        var acquires = 0
        var releases = 0
        val guard = KeepAliveGuard(
            acquire = { acquires += 1 },
            release = { releases += 1 },
        )
        assertTrue(guard.renew())
        assertEquals(1, acquires)
        assertTrue(guard.renew())
        assertEquals(1, releases)
        assertEquals(2, acquires)
        assertTrue(guard.held)
        assertTrue(guard.stop())
        assertEquals(2, releases)
    }

    @Test
    fun backgroundKeepsDutyHeartbeatAndPoll() {
        val lifecycle = SeatDutyLifecycle()
        lifecycle.onHostForeground()
        assertTrue(lifecycle.dutyActive)
        assertTrue(lifecycle.heartbeatShouldRun)
        assertTrue(lifecycle.pollShouldRun)
        // Screen off / Activity onPause: poll and heartbeat
        // both continue so mentions are really claimed.
        lifecycle.onHostBackground()
        assertTrue(lifecycle.dutyActive)
        assertFalse(lifecycle.hostForeground)
        assertTrue(lifecycle.heartbeatShouldRun)
        assertTrue(lifecycle.pollShouldRun)
        // Back to foreground: poll resumes, duty never restarted.
        lifecycle.onHostForeground()
        assertTrue(lifecycle.heartbeatShouldRun)
        assertTrue(lifecycle.pollShouldRun)
    }

    @Test
    fun backgroundBeforeDutyDoesNotStartHeartbeat() {
        val lifecycle = SeatDutyLifecycle()
        lifecycle.onHostBackground()
        assertFalse(lifecycle.dutyActive)
        assertFalse(lifecycle.heartbeatShouldRun)
        assertFalse(lifecycle.pollShouldRun)
    }

    @Test
    fun stopDutyStopsHeartbeatAndPollFromBackground() {
        val lifecycle = SeatDutyLifecycle()
        var acquires = 0
        var releases = 0
        val guard = KeepAliveGuard(
            acquire = { acquires += 1 },
            release = { releases += 1 },
        )
        lifecycle.onHostForeground()
        guard.start()
        lifecycle.onHostBackground()
        // Screen-off duty: poll+heartbeat running, lock held.
        assertTrue(lifecycle.pollShouldRun)
        assertTrue(lifecycle.heartbeatShouldRun)
        assertTrue(guard.held)
        // Stop duty / stop service: heartbeat loop cancelled and
        // wake lock released, exactly once.
        lifecycle.stopDuty()
        guard.stop()
        assertFalse(lifecycle.dutyActive)
        assertFalse(lifecycle.heartbeatShouldRun)
        assertFalse(lifecycle.pollShouldRun)
        assertFalse(guard.held)
        assertEquals(1, acquires)
        assertEquals(1, releases)
    }
}
