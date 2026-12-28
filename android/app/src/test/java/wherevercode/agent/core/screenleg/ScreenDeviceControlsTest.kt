package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenDeviceControlsTest {

    @Test fun volumeDefaultsToMusicGet() {
        assertEquals(
            ScreenDeviceControls.VolumeRequest.Get("music"),
            ScreenDeviceControls.parseVolume("", "", null, null))
    }

    @Test fun volumeSetValidatesPercentAndStream() {
        assertEquals(
            ScreenDeviceControls.VolumeRequest.SetPercent("ring", 40),
            ScreenDeviceControls.parseVolume("set", "RING", 40, null))
        assertNull(ScreenDeviceControls.parseVolume("set", "music", 101, null))
        assertNull(ScreenDeviceControls.parseVolume("set", "music", -1, null))
        assertNull(ScreenDeviceControls.parseVolume("set", "music", null, null))
        assertNull(ScreenDeviceControls.parseVolume("set", "bluetooth", 40, null))
        assertNull(ScreenDeviceControls.parseVolume("explode", "music", null, null))
    }

    @Test fun volumeStepsBounded() {
        assertEquals(
            ScreenDeviceControls.VolumeRequest.Step("music", true, 1),
            ScreenDeviceControls.parseVolume("up", "music", null, null))
        assertEquals(
            ScreenDeviceControls.VolumeRequest.Step("alarm", false, 3),
            ScreenDeviceControls.parseVolume("down", "alarm", null, 3))
        assertNull(ScreenDeviceControls.parseVolume("up", "music", null, 0))
        assertNull(ScreenDeviceControls.parseVolume("up", "music", null, 21))
    }

    @Test fun volumeMute() {
        assertEquals(
            ScreenDeviceControls.VolumeRequest.SetMuted("music", true),
            ScreenDeviceControls.parseVolume("mute", "music", null, null))
        assertEquals(
            ScreenDeviceControls.VolumeRequest.SetMuted("music", false),
            ScreenDeviceControls.parseVolume("unmute", "music", null, null))
    }

    @Test fun brightnessContract() {
        assertEquals(ScreenDeviceControls.BrightnessRequest.Get,
            ScreenDeviceControls.parseBrightness("get", null))
        assertEquals(ScreenDeviceControls.BrightnessRequest.SetPercent(70),
            ScreenDeviceControls.parseBrightness("set", 70))
        assertNull(ScreenDeviceControls.parseBrightness("set", 1000))
        assertEquals(ScreenDeviceControls.BrightnessRequest.SetAuto(true),
            ScreenDeviceControls.parseBrightness("auto_on", null))
        assertNull(ScreenDeviceControls.parseBrightness("dim", null))
    }

    @Test fun percentConversionRoundTrips() {
        assertEquals(0, ScreenDeviceControls.percentToIndex(0, 15))
        assertEquals(15, ScreenDeviceControls.percentToIndex(100, 15))
        assertEquals(8, ScreenDeviceControls.percentToIndex(50, 15))
        assertEquals(53, ScreenDeviceControls.indexToPercent(8, 15))
        assertEquals(0, ScreenDeviceControls.percentToIndex(50, 0))
        assertEquals(255, ScreenDeviceControls.percentToBrightness(100))
        assertEquals(100, ScreenDeviceControls.brightnessToPercent(255))
        assertEquals(0, ScreenDeviceControls.brightnessToPercent(0))
    }

    @Test fun shadeActions() {
        assertTrue(ScreenDeviceControls.isShadeAction("notifications"))
        assertTrue(ScreenDeviceControls.isShadeAction(" Quick_Settings "))
        assertTrue(ScreenDeviceControls.isShadeAction("dismiss_shade"))
        assertFalse(ScreenDeviceControls.isShadeAction("back"))
    }
}
