package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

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

    @Test fun brightnessStepContract() {
        // Default delta is 10 percent points; explicit delta 1..100.
        assertEquals(ScreenDeviceControls.BrightnessRequest.Step(true, 10),
            ScreenDeviceControls.parseBrightness("up", null))
        assertEquals(ScreenDeviceControls.BrightnessRequest.Step(false, 25),
            ScreenDeviceControls.parseBrightness("down", null, 25))
        assertNull(ScreenDeviceControls.parseBrightness("up", null, 0))
        assertNull(ScreenDeviceControls.parseBrightness("down", null, 101))
        assertNull(ScreenDeviceControls.parseBrightness("up", null, -5))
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

    // ---- execution layer (substitutable backends, no device) ----

    private class FakeVolume(
        var index: Int = 5, val max: Int = 15, var muted: Boolean = false,
        var denyWrites: Boolean = false, var applyWrites: Boolean = true,
        var failReadback: Boolean = false,
    ) : ScreenDeviceControls.VolumeBackend {
        var writes = 0
        override fun maxIndex(stream: String) = max
        override fun index(stream: String): Int {
            if (failReadback && writes > 0) throw IllegalStateException("readback")
            return index
        }
        override fun setIndex(stream: String, index: Int) {
            if (denyWrites) throw SecurityException("MODIFY_AUDIO_SETTINGS")
            writes++; if (applyWrites) this.index = index
        }
        override fun setMuted(stream: String, muted: Boolean) {
            if (denyWrites) throw SecurityException("MODIFY_AUDIO_SETTINGS")
            writes++; if (applyWrites) this.muted = muted
        }
        override fun isMuted(stream: String): Boolean {
            if (failReadback && writes > 0) throw IllegalStateException("readback")
            return muted
        }
    }

    @Test fun volumeExecutionSetStepMuteReadback() {
        val fake = FakeVolume()
        val set = ScreenDeviceControls.executeVolume(
            ScreenDeviceControls.VolumeRequest.SetPercent("music", 100), fake)
        assertEquals("DONE", set.outcome); assertEquals(15, set.index)
        assertEquals(100, set.percent)
        val down = ScreenDeviceControls.executeVolume(
            ScreenDeviceControls.VolumeRequest.Step("music", false, 20), fake)
        assertEquals("DONE", down.outcome); assertEquals(0, down.index)
        val mute = ScreenDeviceControls.executeVolume(
            ScreenDeviceControls.VolumeRequest.SetMuted("music", true), fake)
        assertEquals("DONE", mute.outcome); assertTrue(mute.muted)
    }

    @Test fun volumeSilentNoOpIsWriteFailureNotDone() {
        // Setter returns normally but state never moves (system
        // refusal): set/step/mute must all read back and refuse.
        val set = ScreenDeviceControls.executeVolume(
            ScreenDeviceControls.VolumeRequest.SetPercent("music", 100),
            FakeVolume(applyWrites = false))
        assertEquals("REJECTED_WRITE_FAILED", set.outcome)
        assertEquals(5, set.index)
        val step = ScreenDeviceControls.executeVolume(
            ScreenDeviceControls.VolumeRequest.Step("music", true, 3),
            FakeVolume(applyWrites = false))
        assertEquals("REJECTED_WRITE_FAILED", step.outcome)
        assertEquals(5, step.index)
        val mute = ScreenDeviceControls.executeVolume(
            ScreenDeviceControls.VolumeRequest.SetMuted("music", true),
            FakeVolume(applyWrites = false))
        assertEquals("REJECTED_WRITE_FAILED", mute.outcome)
        assertFalse(mute.muted)
    }

    @Test fun volumeReadbackExceptionIsWriteFailureNotDone() {
        val set = ScreenDeviceControls.executeVolume(
            ScreenDeviceControls.VolumeRequest.SetPercent("music", 100),
            FakeVolume(failReadback = true))
        assertEquals("REJECTED_WRITE_FAILED", set.outcome)
        assertEquals(-1, set.index) // unreadable, not a default
        val mute = ScreenDeviceControls.executeVolume(
            ScreenDeviceControls.VolumeRequest.SetMuted("music", true),
            FakeVolume(failReadback = true))
        assertEquals("REJECTED_WRITE_FAILED", mute.outcome)
    }

    @Test fun volumeExecutionSecurityExceptionIsExplicitRefusal() {
        val fake = FakeVolume(denyWrites = true)
        val out = ScreenDeviceControls.executeVolume(
            ScreenDeviceControls.VolumeRequest.SetPercent("music", 50), fake)
        assertEquals("REJECTED_PERMISSION_REQUIRED", out.outcome)
        assertEquals(5, out.index) // unchanged, not a fake success
    }

    private class FakeBrightness(
        var canWrite: Boolean = true, var value: Int = 128,
        var auto: Boolean = true, var putOk: Boolean = true,
        var applyPuts: Boolean = true,
    ) : ScreenDeviceControls.BrightnessBackend {
        var guidanceLaunches = 0; var puts = 0
        override fun canWriteSettings() = canWrite
        override fun brightnessValue() = value
        override fun autoMode() = auto
        override fun putBrightness(value: Int): Boolean {
            puts++; if (putOk && applyPuts) this.value = value; return putOk
        }
        override fun putAutoMode(auto: Boolean): Boolean {
            puts++; if (putOk && applyPuts) this.auto = auto; return putOk
        }
        override fun launchWriteSettingsGuidance(): Boolean {
            guidanceLaunches++; return true
        }
    }

    @Test fun brightnessDeniedLaunchesGuidanceAndWritesNothing() {
        val fake = FakeBrightness(canWrite = false)
        val out = ScreenDeviceControls.executeBrightness(
            ScreenDeviceControls.BrightnessRequest.SetPercent(70), fake)
        assertEquals("REJECTED_PERMISSION_REQUIRED", out.outcome)
        assertTrue(out.guidanceLaunched); assertEquals(1, fake.guidanceLaunches)
        assertEquals(0, fake.puts); assertEquals(128, out.value)
        assertEquals("android.settings.action.MANAGE_WRITE_SETTINGS",
            ScreenDeviceControls.WRITE_SETTINGS_ACTION)
    }

    @Test fun brightnessGrantedSetAndAutoVerifyReadback() {
        val fake = FakeBrightness()
        val set = ScreenDeviceControls.executeBrightness(
            ScreenDeviceControls.BrightnessRequest.SetPercent(100), fake)
        assertEquals("DONE", set.outcome); assertEquals(255, set.value)
        assertEquals(100, set.percent); assertFalse(set.auto)
        val auto = ScreenDeviceControls.executeBrightness(
            ScreenDeviceControls.BrightnessRequest.SetAuto(true), fake)
        assertEquals("DONE", auto.outcome); assertTrue(auto.auto)
    }

    @Test fun brightnessStepClampsAtBoundariesAndReadsBack() {
        // Near-max up-step clamps to 255 / 100%, switches to manual.
        val hi = FakeBrightness(value = 250, auto = true)
        val up = ScreenDeviceControls.executeBrightness(
            ScreenDeviceControls.BrightnessRequest.Step(true, 10), hi)
        assertEquals("DONE", up.outcome); assertEquals(255, up.value)
        assertEquals(100, up.percent); assertFalse(up.auto)
        // Near-min down-step clamps to 0 / 0%.
        val lo = FakeBrightness(value = 5, auto = false)
        val down = ScreenDeviceControls.executeBrightness(
            ScreenDeviceControls.BrightnessRequest.Step(false, 10), lo)
        assertEquals("DONE", down.outcome); assertEquals(0, down.value)
        assertEquals(0, down.percent)
        // Mid-range step moves by the delta in percent points:
        // 128/255 = 50%, +10 -> 60% -> 153/255.
        val mid = FakeBrightness(value = 128, auto = false)
        val stepped = ScreenDeviceControls.executeBrightness(
            ScreenDeviceControls.BrightnessRequest.Step(true, 10), mid)
        assertEquals("DONE", stepped.outcome); assertEquals(153, stepped.value)
        assertEquals(60, stepped.percent)
    }

    @Test fun brightnessStepDeniedAndNoOpAreRefusals() {
        val denied = FakeBrightness(canWrite = false)
        val out = ScreenDeviceControls.executeBrightness(
            ScreenDeviceControls.BrightnessRequest.Step(true, 10), denied)
        assertEquals("REJECTED_PERMISSION_REQUIRED", out.outcome)
        assertTrue(out.guidanceLaunched); assertEquals(0, denied.puts)
        val noOp = ScreenDeviceControls.executeBrightness(
            ScreenDeviceControls.BrightnessRequest.Step(true, 10),
            FakeBrightness(applyPuts = false))
        assertEquals("REJECTED_WRITE_FAILED", noOp.outcome)
        // Unreadable current value: explicit failure, no invented base.
        val unreadable = ScreenDeviceControls.executeBrightness(
            ScreenDeviceControls.BrightnessRequest.Step(false, 10),
            FakeBrightness(value = -1))
        assertEquals("REJECTED_WRITE_FAILED", unreadable.outcome)
    }

    @Test fun brightnessWriteFailureAndSilentNoOpAreRefusals() {
        val refused = ScreenDeviceControls.executeBrightness(
            ScreenDeviceControls.BrightnessRequest.SetPercent(10),
            FakeBrightness(putOk = false))
        assertEquals("REJECTED_WRITE_FAILED", refused.outcome)
        val noOp = ScreenDeviceControls.executeBrightness(
            ScreenDeviceControls.BrightnessRequest.SetPercent(10),
            FakeBrightness(applyPuts = false))
        assertEquals("REJECTED_WRITE_FAILED", noOp.outcome)
    }

    @Test fun manifestDeclaresAudioAndWriteSettingsPermissions() {
        // Unit-test working dir is the app module (or repo root in some
        // runners); walk up checking both layouts.
        var dir: File? = File("").absoluteFile
        var manifest: File? = null
        repeat(7) {
            if (manifest == null && dir != null) {
                manifest = listOf(
                    File(dir, "src/main/AndroidManifest.xml"),
                    File(dir, "android/app/src/main/AndroidManifest.xml"),
                ).firstOrNull { it.isFile }
                dir = dir?.parentFile
            }
        }
        val text = requireNotNull(manifest) { "AndroidManifest.xml not found" }
            .readText()
        assertTrue(text.contains(
            "android.permission.MODIFY_AUDIO_SETTINGS"))
        assertTrue(text.contains("android.permission.WRITE_SETTINGS"))
    }
}