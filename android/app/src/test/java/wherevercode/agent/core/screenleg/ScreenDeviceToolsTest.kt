package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScreenDeviceToolsTest {
    @Test fun torchParsesOnOffOnly() {
        assertEquals(true, ScreenDeviceTools.parseTorch("on"))
        assertEquals(false, ScreenDeviceTools.parseTorch(" OFF "))
        assertNull(ScreenDeviceTools.parseTorch("toggle"))
        assertNull(ScreenDeviceTools.parseTorch(""))
    }
    @Test fun vibrateBounds() {
        assertEquals(200L, ScreenDeviceTools.parseVibrateMs(null))
        assertEquals(1L, ScreenDeviceTools.parseVibrateMs(1))
        assertEquals(10_000L, ScreenDeviceTools.parseVibrateMs(10_000))
        assertNull(ScreenDeviceTools.parseVibrateMs(0))
        assertNull(ScreenDeviceTools.parseVibrateMs(10_001))
        assertNull(ScreenDeviceTools.parseVibrateMs(-5))
    }
    @Test fun batteryPercentGuards() {
        assertEquals(50, ScreenDeviceTools.batteryPercent(50, 100))
        assertEquals(100, ScreenDeviceTools.batteryPercent(120, 100))
        assertNull(ScreenDeviceTools.batteryPercent(-1, 100))
        assertNull(ScreenDeviceTools.batteryPercent(50, 0))
    }
    @Test fun formatBytesUnits() {
        assertEquals("512 B", ScreenDeviceTools.formatBytes(512))
        assertEquals("1.0 KB", ScreenDeviceTools.formatBytes(1024))
        assertEquals("1.5 MB", ScreenDeviceTools.formatBytes(1536 * 1024))
        assertEquals("unknown", ScreenDeviceTools.formatBytes(-1))
    }
}
