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

    @Test fun recordingName() {
        assertTrue(ScreenCaptureLogic.recordingFileName(0L)
            .matches(Regex("screen-\\d{8}-\\d{6}\\.mp4")))
    }
}
