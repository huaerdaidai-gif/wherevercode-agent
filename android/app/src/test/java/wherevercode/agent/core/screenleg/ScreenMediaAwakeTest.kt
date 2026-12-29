package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenMediaAwakeTest {

    @Test fun parseMediaContract() {
        assertEquals(ScreenMediaAwake.MediaRequest.Status,
            ScreenMediaAwake.parseMedia(""))
        assertEquals(ScreenMediaAwake.MediaRequest.Status,
            ScreenMediaAwake.parseMedia(" Status "))
        val expected = mapOf(
            "play" to ScreenMediaAwake.KEY_MEDIA_PLAY,
            "pause" to ScreenMediaAwake.KEY_MEDIA_PAUSE,
            "play_pause" to ScreenMediaAwake.KEY_MEDIA_PLAY_PAUSE,
            "next" to ScreenMediaAwake.KEY_MEDIA_NEXT,
            "previous" to ScreenMediaAwake.KEY_MEDIA_PREVIOUS,
            "stop" to ScreenMediaAwake.KEY_MEDIA_STOP,
            "fast_forward" to
                ScreenMediaAwake.KEY_MEDIA_FAST_FORWARD,
            "rewind" to ScreenMediaAwake.KEY_MEDIA_REWIND,
        )
        for ((op, keyCode) in expected) {
            assertEquals(
                ScreenMediaAwake.MediaRequest.Control(op, keyCode),
                ScreenMediaAwake.parseMedia(op.uppercase()))
        }
        assertNull(ScreenMediaAwake.parseMedia("toggle"))
        assertNull(ScreenMediaAwake.parseMedia("play:pause"))
        assertNull(ScreenMediaAwake.parseMedia("volume_up"))
    }

    private class FakeMedia(
        var musicActive: Boolean? = false,
        var failOnDown: Boolean = false,
        var failOnUp: Boolean = false,
        var falseOnDown: Boolean = false,
        var falseUpCount: Int = 0,
        var flipOnDispatch: Boolean = false,
    ) : ScreenMediaAwake.MediaBackend {
        val dispatched = mutableListOf<Pair<Int, Boolean>>()
        override fun isMusicActive(): Boolean? = musicActive
        override fun dispatchKey(
            keyCode: Int, down: Boolean,
        ): Boolean {
            dispatched += keyCode to down
            if (down && failOnDown) {
                throw IllegalStateException("dispatch down failed")
            }
            if (!down && failOnUp) {
                throw IllegalStateException("dispatch up failed")
            }
            if (down && falseOnDown) return false
            if (!down && falseUpCount > 0) {
                falseUpCount--
                return false
            }
            if (!down && flipOnDispatch) {
                musicActive = musicActive != true
            }
            return true
        }
    }

    @Test fun mediaStatusNeedsNoArmAndDispatchesNothing() {
        val fake = FakeMedia(musicActive = true)
        val out = ScreenMediaAwake.executeMedia(
            ScreenMediaAwake.MediaRequest.Status,
            humanArmed = false, fake)
        assertEquals("DONE", out.outcome)
        assertEquals(true, out.musicActiveBefore)
        assertEquals(true, out.musicActiveAfter)
        assertNull(out.keyCode)
        assertTrue(fake.dispatched.isEmpty())
    }

    @Test fun mediaControlWithoutArmDispatchesNoKey() {
        val fake = FakeMedia()
        val out = ScreenMediaAwake.executeMedia(
            ScreenMediaAwake.parseMedia("play")!!,
            humanArmed = false, fake)
        assertEquals("REJECTED_CONFIRMATION_REQUIRED", out.outcome)
        assertTrue(fake.dispatched.isEmpty())
    }

    @Test fun mediaControlDispatchesDownUpPair() {
        val fake = FakeMedia(flipOnDispatch = true)
        val out = ScreenMediaAwake.executeMedia(
            ScreenMediaAwake.parseMedia("next")!!,
            humanArmed = true, fake)
        assertEquals("DONE", out.outcome)
        assertEquals(
            listOf(
                ScreenMediaAwake.KEY_MEDIA_NEXT to true,
                ScreenMediaAwake.KEY_MEDIA_NEXT to false),
            fake.dispatched)
        // Read-back is observed state, attached as-is.
        assertEquals(false, out.musicActiveBefore)
        assertEquals(true, out.musicActiveAfter)
    }

    @Test fun mediaDispatchFailureIsHonest() {
        val downFails = FakeMedia(failOnDown = true)
        val outDown = ScreenMediaAwake.executeMedia(
            ScreenMediaAwake.parseMedia("pause")!!,
            humanArmed = true, downFails)
        assertEquals("REJECTED_PERFORM_FAILED", outDown.outcome)
        // DOWN threw; a best-effort UP is still attempted so no
        // key state is left hanging.
        assertEquals(
            listOf(
                ScreenMediaAwake.KEY_MEDIA_PAUSE to true,
                ScreenMediaAwake.KEY_MEDIA_PAUSE to false),
            downFails.dispatched)

        val upFails = FakeMedia(failOnUp = true)
        val outUp = ScreenMediaAwake.executeMedia(
            ScreenMediaAwake.parseMedia("pause")!!,
            humanArmed = true, upFails)
        assertEquals("REJECTED_PERFORM_FAILED", outUp.outcome)
        // UP threw twice (initial + one retry): never DONE.
        assertEquals(
            listOf(
                ScreenMediaAwake.KEY_MEDIA_PAUSE to true,
                ScreenMediaAwake.KEY_MEDIA_PAUSE to false,
                ScreenMediaAwake.KEY_MEDIA_PAUSE to false),
            upFails.dispatched)
    }

    @Test fun mediaDispatchFalseReturnIsHonest() {
        // DOWN returns false: failure, with a cleanup UP attempt.
        val downFalse = FakeMedia(falseOnDown = true)
        val outDown = ScreenMediaAwake.executeMedia(
            ScreenMediaAwake.parseMedia("play")!!,
            humanArmed = true, downFalse)
        assertEquals("REJECTED_PERFORM_FAILED", outDown.outcome)
        assertEquals(
            listOf(
                ScreenMediaAwake.KEY_MEDIA_PLAY to true,
                ScreenMediaAwake.KEY_MEDIA_PLAY to false),
            downFalse.dispatched)

        // UP returns false twice: failure, never fake DONE, and
        // the UP was retried so the key is not left hanging
        // without an attempt.
        val upFalse = FakeMedia(falseUpCount = 2)
        val outUp = ScreenMediaAwake.executeMedia(
            ScreenMediaAwake.parseMedia("play")!!,
            humanArmed = true, upFalse)
        assertEquals("REJECTED_PERFORM_FAILED", outUp.outcome)
        assertEquals(
            listOf(
                ScreenMediaAwake.KEY_MEDIA_PLAY to true,
                ScreenMediaAwake.KEY_MEDIA_PLAY to false,
                ScreenMediaAwake.KEY_MEDIA_PLAY to false),
            upFalse.dispatched)

        // UP returns false once then succeeds on retry: DONE
        // only because the retry delivered the UP.
        val upRetry = FakeMedia(falseUpCount = 1)
        val outRetry = ScreenMediaAwake.executeMedia(
            ScreenMediaAwake.parseMedia("play")!!,
            humanArmed = true, upRetry)
        assertEquals("DONE", outRetry.outcome)
        assertEquals(3, upRetry.dispatched.size)
    }

    @Test fun mediaUnreadableStateIsNullNotInvented() {
        val fake = FakeMedia(musicActive = null)
        val out = ScreenMediaAwake.executeMedia(
            ScreenMediaAwake.MediaRequest.Status,
            humanArmed = false, fake)
        assertEquals("DONE", out.outcome)
        assertNull(out.musicActiveBefore)
        assertNull(out.musicActiveAfter)
    }

    @Test fun parseKeepAwakeContract() {
        assertEquals(ScreenMediaAwake.KeepAwakeRequest.Status,
            ScreenMediaAwake.parseKeepAwake("", null))
        assertEquals(ScreenMediaAwake.KeepAwakeRequest.Status,
            ScreenMediaAwake.parseKeepAwake("status", null))
        assertEquals(ScreenMediaAwake.KeepAwakeRequest.On(30),
            ScreenMediaAwake.parseKeepAwake("on", null))
        assertEquals(ScreenMediaAwake.KeepAwakeRequest.On(1),
            ScreenMediaAwake.parseKeepAwake("ON", 1))
        assertEquals(ScreenMediaAwake.KeepAwakeRequest.On(240),
            ScreenMediaAwake.parseKeepAwake("on", 240))
        assertEquals(ScreenMediaAwake.KeepAwakeRequest.Off,
            ScreenMediaAwake.parseKeepAwake("off", null))
        // Out of range: rejected, never clamped.
        assertNull(ScreenMediaAwake.parseKeepAwake("on", 0))
        assertNull(ScreenMediaAwake.parseKeepAwake("on", -5))
        assertNull(ScreenMediaAwake.parseKeepAwake("on", 241))
        // minutes only with op=on; never silently ignored.
        assertNull(ScreenMediaAwake.parseKeepAwake("off", 30))
        assertNull(ScreenMediaAwake.parseKeepAwake("status", 30))
        assertNull(ScreenMediaAwake.parseKeepAwake("toggle", null))
    }

    private class FakeWake(
        var held: Boolean = false,
        var acquireThrows: Boolean = false,
        var acquireNoop: Boolean = false,
        var releaseThrows: Boolean = false,
        var releaseNoop: Boolean = false,
    ) : ScreenMediaAwake.WakeBackend {
        var acquires = 0
        var releases = 0
        var lastTimeoutMs: Long? = null
        override fun isHeld(): Boolean = held
        override fun acquire(timeoutMs: Long) {
            acquires++
            lastTimeoutMs = timeoutMs
            if (acquireThrows) {
                throw IllegalStateException("acquire failed")
            }
            if (!acquireNoop) held = true
        }
        override fun release() {
            releases++
            if (releaseThrows) {
                throw IllegalStateException("release failed")
            }
            if (!releaseNoop) held = false
        }
    }

    private fun controller(
        fake: FakeWake,
        now: () -> Long = { 1_000_000L },
    ) = ScreenMediaAwake.KeepAwakeController(fake, now)

    @Test fun keepAwakeStatusNeedsNoArm() {
        val fake = FakeWake()
        val out = controller(fake).execute(
            ScreenMediaAwake.KeepAwakeRequest.Status,
            humanArmed = false)
        assertEquals("DONE", out.outcome)
        assertEquals(false, out.held)
        assertEquals(0L, out.remainingSeconds)
        assertEquals(0, fake.acquires)
    }

    @Test fun keepAwakeOnWithoutArmAcquiresNothing() {
        val fake = FakeWake()
        val out = controller(fake).execute(
            ScreenMediaAwake.KeepAwakeRequest.On(30),
            humanArmed = false)
        assertEquals("REJECTED_CONFIRMATION_REQUIRED", out.outcome)
        assertEquals(false, out.held)
        assertEquals(0, fake.acquires)
    }

    @Test fun keepAwakeOnAcquiresWithTimeoutAndReports() {
        val fake = FakeWake()
        val out = controller(fake).execute(
            ScreenMediaAwake.KeepAwakeRequest.On(45),
            humanArmed = true)
        assertEquals("DONE", out.outcome)
        assertEquals(true, out.held)
        assertEquals(45, out.minutes)
        assertFalse(out.refreshed)
        assertEquals(45 * 60_000L, fake.lastTimeoutMs)
        assertEquals(45 * 60L, out.remainingSeconds)
    }

    @Test fun keepAwakeRepeatOnRefreshesDeadline() {
        var now = 1_000_000L
        val fake = FakeWake()
        val ctl = controller(fake) { now }
        ctl.execute(ScreenMediaAwake.KeepAwakeRequest.On(30),
            humanArmed = true)
        now += 10 * 60_000L
        val status = ctl.execute(
            ScreenMediaAwake.KeepAwakeRequest.Status,
            humanArmed = false)
        assertEquals(20 * 60L, status.remainingSeconds)
        val refreshed = ctl.execute(
            ScreenMediaAwake.KeepAwakeRequest.On(60),
            humanArmed = true)
        assertEquals("DONE", refreshed.outcome)
        assertTrue(refreshed.refreshed)
        assertEquals(60 * 60L, refreshed.remainingSeconds)
        assertEquals(2, fake.acquires)
    }

    @Test fun keepAwakeOffReleasesAndReadsBack() {
        val fake = FakeWake()
        val ctl = controller(fake)
        ctl.execute(ScreenMediaAwake.KeepAwakeRequest.On(30),
            humanArmed = true)
        val out = ctl.execute(
            ScreenMediaAwake.KeepAwakeRequest.Off,
            humanArmed = true)
        assertEquals("DONE", out.outcome)
        assertEquals(false, out.held)
        assertEquals(0L, out.remainingSeconds)
        assertEquals(1, fake.releases)
    }

    @Test fun keepAwakeOffWhenAlreadyOff() {
        val fake = FakeWake()
        val out = controller(fake).execute(
            ScreenMediaAwake.KeepAwakeRequest.Off,
            humanArmed = true)
        assertEquals("DONE_ALREADY", out.outcome)
        assertEquals(0, fake.releases)
    }

    @Test fun keepAwakeOffWithoutArmKeepsLock() {
        val fake = FakeWake(held = true)
        val out = controller(fake).execute(
            ScreenMediaAwake.KeepAwakeRequest.Off,
            humanArmed = false)
        assertEquals("REJECTED_CONFIRMATION_REQUIRED", out.outcome)
        assertEquals(true, out.held)
        assertEquals(0, fake.releases)
        // Held outside this controller: remaining unknown, not
        // invented.
        assertNull(out.remainingSeconds)
    }

    @Test fun keepAwakeAcquireFailureIsHonest() {
        val throwing = FakeWake(acquireThrows = true)
        val outThrow = controller(throwing).execute(
            ScreenMediaAwake.KeepAwakeRequest.On(30),
            humanArmed = true)
        assertEquals("REJECTED_PERFORM_FAILED", outThrow.outcome)
        assertEquals(false, outThrow.held)

        val noop = FakeWake(acquireNoop = true)
        val outNoop = controller(noop).execute(
            ScreenMediaAwake.KeepAwakeRequest.On(30),
            humanArmed = true)
        assertEquals("REJECTED_PERFORM_FAILED", outNoop.outcome)
        assertEquals(false, outNoop.held)
    }

    @Test fun keepAwakeReleaseFailureIsHonest() {
        val fake = FakeWake()
        val ctl = controller(fake)
        ctl.execute(ScreenMediaAwake.KeepAwakeRequest.On(30),
            humanArmed = true)
        fake.releaseNoop = true
        val out = ctl.execute(
            ScreenMediaAwake.KeepAwakeRequest.Off,
            humanArmed = true)
        assertEquals("REJECTED_PERFORM_FAILED", out.outcome)
        assertEquals(true, out.held)
    }

    @Test fun keepAwakeExpiryAutoReleases() {
        var now = 1_000_000L
        val fake = FakeWake()
        val ctl = controller(fake) { now }
        ctl.execute(ScreenMediaAwake.KeepAwakeRequest.On(1),
            humanArmed = true)
        now += 61_000L
        val status = ctl.execute(
            ScreenMediaAwake.KeepAwakeRequest.Status,
            humanArmed = false)
        assertEquals("DONE", status.outcome)
        assertEquals(false, status.held)
        assertEquals(0L, status.remainingSeconds)
        assertEquals(1, fake.releases)
    }

    @Test fun keepAwakeEmergencyReleaseForScreenStop() {
        val fake = FakeWake()
        val ctl = controller(fake)
        assertFalse(ctl.emergencyRelease())
        ctl.execute(ScreenMediaAwake.KeepAwakeRequest.On(30),
            humanArmed = true)
        assertTrue(ctl.emergencyRelease())
        assertFalse(fake.held)
        val status = ctl.execute(
            ScreenMediaAwake.KeepAwakeRequest.Status,
            humanArmed = false)
        assertEquals(false, status.held)
        assertEquals(0L, status.remainingSeconds)
    }

    @Test fun mediaDoneDoesNotClaimPlayerResponded() {
        // Player ignores the key: state stays put, outcome is
        // still DONE (dispatched) with the honest read-back.
        val fake = FakeMedia(musicActive = false)
        val out = ScreenMediaAwake.executeMedia(
            ScreenMediaAwake.parseMedia("play")!!,
            humanArmed = true, fake)
        assertEquals("DONE", out.outcome)
        assertEquals(false, out.musicActiveBefore)
        assertEquals(false, out.musicActiveAfter)
    }
}
