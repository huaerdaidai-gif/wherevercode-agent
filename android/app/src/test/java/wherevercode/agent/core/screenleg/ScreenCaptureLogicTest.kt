package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenCaptureLogicTest {
    @Test fun clamps() {
        assertEquals(1280, ScreenCaptureLogic.clampMaxDimension(0))
        assertEquals(320, ScreenCaptureLogic.clampMaxDimension(10))
        assertEquals(2560, ScreenCaptureLogic.clampMaxDimension(9999))
        assertEquals(15, ScreenCaptureLogic.clampFps(0))
        assertEquals(5, ScreenCaptureLogic.clampFps(1))
        assertEquals(30, ScreenCaptureLogic.clampFps(60))
        assertEquals(30_000L, ScreenCaptureLogic.clampDurationMs(0))
        assertEquals(1_000L, ScreenCaptureLogic.clampDurationMs(10))
        assertEquals(120_000L, ScreenCaptureLogic.clampDurationMs(999_999))
    }

    @Test fun scaledSizeKeepsAspectAndEven() {
        assertEquals(720 to 1280, ScreenCaptureLogic.scaledSize(1080, 1920, 1280))
        assertEquals(1080 to 1920, ScreenCaptureLogic.scaledSize(1080, 1920, 2560))
        val (w, h) = ScreenCaptureLogic.scaledSize(1079, 1919, 1280)
        assertEquals(0, w % 2)
        assertEquals(0, h % 2)
    }

    @Test fun base64Cap() {
        assertTrue(ScreenCaptureLogic.shouldIncludeBase64(true, 1024))
        assertFalse(ScreenCaptureLogic.shouldIncludeBase64(false, 1024))
        assertFalse(ScreenCaptureLogic.shouldIncludeBase64(true, 0))
        assertFalse(ScreenCaptureLogic.shouldIncludeBase64(
            true, ScreenCaptureLogic.MAX_BASE64_BYTES + 1L))
    }

    @Test fun base64CapCountsEncodedBytes() {
        // NO_WRAP encoding: 4 chars per 3 raw bytes, padding included.
        assertEquals(0L, ScreenCaptureLogic.base64EncodedBytes(0))
        assertEquals(4L, ScreenCaptureLogic.base64EncodedBytes(1))
        assertEquals(4L, ScreenCaptureLogic.base64EncodedBytes(3))
        assertEquals(8L, ScreenCaptureLogic.base64EncodedBytes(4))
        // Largest raw size whose encoding still fits the 8 MiB cap:
        // 6_291_456 raw -> exactly 8_388_608 encoded.
        val maxRaw = ScreenCaptureLogic.MAX_BASE64_BYTES / 4L * 3L
        assertEquals(ScreenCaptureLogic.MAX_BASE64_BYTES.toLong(),
            ScreenCaptureLogic.base64EncodedBytes(maxRaw))
        assertTrue(ScreenCaptureLogic.shouldIncludeBase64(true, maxRaw))
        // One more raw byte pushes the encoding past the cap.
        assertTrue(ScreenCaptureLogic.base64EncodedBytes(maxRaw + 1) >
            ScreenCaptureLogic.MAX_BASE64_BYTES)
        assertFalse(ScreenCaptureLogic.shouldIncludeBase64(true, maxRaw + 1))
        // Regression: raw size equal to the cap encodes to ~10.7 MiB.
        assertFalse(ScreenCaptureLogic.shouldIncludeBase64(
            true, ScreenCaptureLogic.MAX_BASE64_BYTES.toLong()))
    }

    @Test fun base64EncodedBytesOverflowSafe() {
        assertEquals(0L, ScreenCaptureLogic.base64EncodedBytes(-1L))
        assertEquals(0L, ScreenCaptureLogic.base64EncodedBytes(Long.MIN_VALUE))
        assertFalse(ScreenCaptureLogic.shouldIncludeBase64(true, -1L))
        assertEquals(Long.MAX_VALUE,
            ScreenCaptureLogic.base64EncodedBytes(Long.MAX_VALUE))
        assertEquals(Long.MAX_VALUE,
            ScreenCaptureLogic.base64EncodedBytes(Long.MAX_VALUE - 1L))
        assertEquals(Long.MAX_VALUE,
            ScreenCaptureLogic.base64EncodedBytes(Long.MAX_VALUE - 2L))
        assertFalse(ScreenCaptureLogic.shouldIncludeBase64(true, Long.MAX_VALUE))
        assertFalse(ScreenCaptureLogic.shouldIncludeBase64(
            true, Long.MAX_VALUE - 2L))
        val boundary = (Long.MAX_VALUE / 4L) * 3L
        assertTrue(ScreenCaptureLogic.base64EncodedBytes(boundary) > 0L)
        assertFalse(ScreenCaptureLogic.shouldIncludeBase64(true, boundary))
    }

    @Test fun recordingName() {
        assertTrue(ScreenCaptureLogic.recordingFileName(0L)
            .matches(Regex("screen-\\d{8}-\\d{6}-\\d{3}\\.mp4")))
        // Same instant, different suffix: never the same file.
        val a = ScreenCaptureLogic.recordingFileName(1_000L, "1-aa")
        val b = ScreenCaptureLogic.recordingFileName(1_000L, "2-bb")
        assertTrue(a != b)
        assertTrue(a.endsWith("-1-aa.mp4"))
    }

    @Test fun screenshotCapAndBoundedDownsample() {
        assertTrue(ScreenCaptureLogic.screenshotFitsCap(
            ScreenCaptureLogic.MAX_SCREENSHOT_PNG_BYTES))
        assertFalse(ScreenCaptureLogic.screenshotFitsCap(
            ScreenCaptureLogic.MAX_SCREENSHOT_PNG_BYTES + 1))
        assertFalse(ScreenCaptureLogic.screenshotFitsCap(0))
        val over = ScreenCaptureLogic.MAX_SCREENSHOT_PNG_BYTES + 1
        assertTrue(ScreenCaptureLogic.shouldDownsampleScreenshot(over, 0))
        assertTrue(ScreenCaptureLogic.shouldDownsampleScreenshot(
            over, ScreenCaptureLogic.MAX_SCREENSHOT_DOWNSAMPLES - 1))
        assertFalse(ScreenCaptureLogic.shouldDownsampleScreenshot(
            over, ScreenCaptureLogic.MAX_SCREENSHOT_DOWNSAMPLES))
        assertFalse(ScreenCaptureLogic.shouldDownsampleScreenshot(1024, 0))
        val (w, h) = ScreenCaptureLogic.downsampledSize(1000, 2000)
        assertTrue(w < 1000 && h < 2000 && w % 2 == 0 && h % 2 == 0)
    }

    @Test fun virtualDisplayReusedAcrossCaptureSequences() {
        val slot = VirtualDisplaySlot()
        // screenshot -> screenshot
        assertEquals(VirtualDisplaySlot.Action.CREATE, slot.action())
        slot.markCreated()
        assertEquals(VirtualDisplaySlot.Action.REUSE, slot.action())
        // screenshot -> record -> stop -> screenshot: still reuse.
        assertEquals(VirtualDisplaySlot.Action.REUSE, slot.action())
        assertEquals(VirtualDisplaySlot.Action.REUSE, slot.action())
        // System stop/release resets: next projection creates anew.
        assertTrue(slot.reset())
        assertEquals(VirtualDisplaySlot.Action.CREATE, slot.action())
        assertFalse(slot.reset())
    }

    @Test fun serviceReadyGate() {
        val gate = ServiceReadyGate()
        val token = gate.begin()
        assertTrue(gate.isWaiting())
        // Ready success allows projection creation exactly once.
        assertTrue(gate.onServiceReady(token, true))
        assertFalse(gate.onServiceReady(token, true))
        // Failure never allows creation.
        val failed = gate.begin()
        assertFalse(gate.onServiceReady(failed, false))
        // Timeout never allows creation; late ready is ignored.
        val timedOut = gate.begin()
        assertTrue(gate.onTimeout(timedOut))
        assertFalse(gate.onServiceReady(timedOut, true))
        // Stale token from an earlier consent is ignored.
        val current = gate.begin()
        assertFalse(gate.onServiceReady(token, true))
        assertTrue(gate.onServiceReady(current, true))
    }

    @Test fun recordingElapsedAndRemaining() {
        assertEquals(0L, ScreenCaptureLogic.recordingElapsedMs(0L, 5_000L))
        assertEquals(0L, ScreenCaptureLogic.recordingElapsedMs(5_000L, 4_000L))
        assertEquals(3_000L,
            ScreenCaptureLogic.recordingElapsedMs(2_000L, 5_000L))
        assertEquals(27_000L, ScreenCaptureLogic
            .recordingRemainingMs(2_000L, 30_000L, 5_000L))
        // Past the auto-stop cap: remaining floors at 0, never negative.
        assertEquals(0L, ScreenCaptureLogic
            .recordingRemainingMs(2_000L, 30_000L, 99_000L))
        assertEquals(0L, ScreenCaptureLogic
            .recordingRemainingMs(2_000L, 0L, 5_000L))
    }

    @Test fun recordingRemainingAtExactCap() {
        assertEquals(0L, ScreenCaptureLogic
            .recordingRemainingMs(1_000L, 30_000L, 31_000L))
        assertEquals(1L, ScreenCaptureLogic
            .recordingRemainingMs(1_000L, 30_000L, 30_999L))
    }

    @Test fun systemStopCleanupPlan() {
        val recording = CaptureCleanupLogic.onSystemStop(
            recording = true, displayCreated = true)
        assertTrue(recording.stopRecorder)
        assertTrue(recording.releaseDisplay)
        assertTrue(recording.clearProjection)
        assertTrue(recording.stopService)
        val idle = CaptureCleanupLogic.onSystemStop(
            recording = false, displayCreated = false)
        assertFalse(idle.stopRecorder)
        assertFalse(idle.releaseDisplay)
        assertTrue(idle.clearProjection)
        assertTrue(idle.stopService)
    }
}
