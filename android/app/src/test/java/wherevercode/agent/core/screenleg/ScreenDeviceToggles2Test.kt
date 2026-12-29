package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenDeviceToggles2Test {

    @Test fun actionsBroadcast() {
        assertEquals(
            setOf("screen_location", "screen_hotspot", "screen_nfc",
                "screen_auto_rotate", "screen_screen_timeout",
                "screen_font_scale"),
            ScreenDeviceToggles2.ACTIONS)
    }

    @Test fun parseToggleContract() {
        assertEquals(ScreenPhoneToggles.ToggleRequest.Status,
            ScreenDeviceToggles2.parseToggle(""))
        assertEquals(ScreenPhoneToggles.ToggleRequest.Status,
            ScreenDeviceToggles2.parseToggle(" Status "))
        assertEquals(ScreenPhoneToggles.ToggleRequest.Set(true),
            ScreenDeviceToggles2.parseToggle("on"))
        assertEquals(ScreenPhoneToggles.ToggleRequest.Set(false),
            ScreenDeviceToggles2.parseToggle("OFF"))
        assertNull(ScreenDeviceToggles2.parseToggle("toggle"))
    }

    private class FakeToggle(
        var state: Boolean?,
        var writeResult: Boolean = true,
        var writeThrows: Exception? = null,
        var launchResult: Boolean = true,
        var present: Boolean = true,
        var applyWrite: Boolean = true,
    ) : ScreenDeviceToggles2.ToggleBackend {
        var writes = 0
        var launches = 0
        override fun available() = present
        override fun read() = state
        override fun write(on: Boolean): Boolean {
            writes++
            writeThrows?.let { throw it }
            if (writeResult && applyWrite) state = on
            return writeResult
        }
        override fun launchSettings(): Boolean {
            launches++
            return launchResult
        }
    }

    @Test fun statusNeedsNoArm() {
        val fake = FakeToggle(state = true)
        val out = ScreenDeviceToggles2.executeToggle(
            "screen_nfc", ScreenPhoneToggles.ToggleRequest.Status, false, false, fake)
        assertEquals("DONE", out.outcome)
        assertEquals(true, out.enabledAfter)
        assertEquals(0, fake.writes)
    }

    @Test fun hotspotStatusUnknownIsExplicitNull() {
        // System will not disclose tethering state: enabled
        // stays null, never invented.
        val fake = FakeToggle(state = null)
        val out = ScreenDeviceToggles2.executeToggle(
            "screen_hotspot", ScreenPhoneToggles.ToggleRequest.Status, false, false, fake)
        assertEquals("DONE", out.outcome)
        assertNull(out.enabledAfter)
    }

    @Test fun setNeedsArm() {
        val fake = FakeToggle(state = false)
        val out = ScreenDeviceToggles2.executeToggle(
            "screen_nfc", ScreenPhoneToggles.ToggleRequest.Set(true), false, false, fake)
        assertEquals("REJECTED_CONFIRMATION_REQUIRED", out.outcome)
        assertFalse(out.needsConfirmation)
        assertEquals(0, fake.writes)
    }

    @Test fun locationOnNeedsConfirm() {
        val fake = FakeToggle(state = false)
        val out = ScreenDeviceToggles2.executeToggle(
            "screen_location", ScreenPhoneToggles.ToggleRequest.Set(true),
            true, false, fake)
        assertEquals("REJECTED_CONFIRMATION_REQUIRED", out.outcome)
        assertTrue(out.needsConfirmation)
        assertEquals(0, fake.writes)
        // Turning location OFF is not confirm-gated.
        val off = FakeToggle(state = true)
        val outOff = ScreenDeviceToggles2.executeToggle(
            "screen_location", ScreenPhoneToggles.ToggleRequest.Set(false),
            true, false, off, verifyTimeoutMs = 0)
        assertEquals("DONE", outOff.outcome)
    }

    @Test fun hotspotOnNeedsConfirm() {
        val fake = FakeToggle(state = false)
        val out = ScreenDeviceToggles2.executeToggle(
            "screen_hotspot", ScreenPhoneToggles.ToggleRequest.Set(true),
            true, false, fake)
        assertEquals("REJECTED_CONFIRMATION_REQUIRED", out.outcome)
        assertTrue(out.needsConfirmation)
        assertEquals(0, fake.writes)
    }

    @Test fun alreadyInTargetState() {
        val fake = FakeToggle(state = true)
        val out = ScreenDeviceToggles2.executeToggle(
            "screen_nfc", ScreenPhoneToggles.ToggleRequest.Set(true), true, false, fake)
        assertEquals("DONE_ALREADY", out.outcome)
        assertEquals(0, fake.writes)
    }

    @Test fun writeRefusedOpensSettingsPending() {
        // Normal location/NFC/hotspot path: never fake DONE.
        val fake = FakeToggle(state = false, writeResult = false)
        val out = ScreenDeviceToggles2.executeToggle(
            "screen_location", ScreenPhoneToggles.ToggleRequest.Set(true),
            true, true, fake)
        assertEquals("PENDING_USER_CONFIRM", out.outcome)
        assertTrue(out.guidanceLaunched)
        assertEquals(1, fake.launches)
        assertEquals(false, out.enabledAfter)
    }

    @Test fun securityExceptionOpensSettingsPending() {
        val fake = FakeToggle(state = true,
            writeThrows = SecurityException("denied"))
        val out = ScreenDeviceToggles2.executeToggle(
            "screen_nfc", ScreenPhoneToggles.ToggleRequest.Set(false), true, false, fake)
        assertEquals("PENDING_USER_CONFIRM", out.outcome)
        assertEquals(true, out.enabledAfter)
    }

    @Test fun settingsLaunchFailureIsExplicit() {
        val fake = FakeToggle(state = false, writeResult = false,
            launchResult = false)
        val out = ScreenDeviceToggles2.executeToggle(
            "screen_hotspot", ScreenPhoneToggles.ToggleRequest.Set(true),
            true, true, fake)
        assertEquals("REJECTED_PERFORM_FAILED", out.outcome)
        assertFalse(out.guidanceLaunched)
    }

    @Test fun writeAcceptedAndVerified() {
        val fake = FakeToggle(state = false)
        val out = ScreenDeviceToggles2.executeToggle(
            "screen_location", ScreenPhoneToggles.ToggleRequest.Set(true),
            true, true, fake, verifyTimeoutMs = 0)
        assertEquals("DONE", out.outcome)
        assertEquals(true, out.enabledAfter)
    }

    @Test fun acceptedButStateNeverLands() {
        val fake = FakeToggle(state = false, applyWrite = false)
        val out = ScreenDeviceToggles2.executeToggle(
            "screen_nfc", ScreenPhoneToggles.ToggleRequest.Set(true), true, false,
            fake, verifyTimeoutMs = 0)
        assertEquals("PENDING_STATE_UNCONFIRMED", out.outcome)
    }

    @Test fun absentAdapterRejected() {
        val fake = FakeToggle(state = null, present = false)
        val status = ScreenDeviceToggles2.executeToggle(
            "screen_nfc", ScreenPhoneToggles.ToggleRequest.Status, false, false, fake)
        assertEquals("REJECTED_NO_ADAPTER", status.outcome)
        val set = ScreenDeviceToggles2.executeToggle(
            "screen_nfc", ScreenPhoneToggles.ToggleRequest.Set(true), true, false, fake)
        assertEquals("REJECTED_NO_ADAPTER", set.outcome)
        assertEquals(0, fake.writes)
    }

    private class FakeWriteSettingsToggle(
        var state: Boolean?,
        var canWrite: Boolean = true,
    ) : ScreenDeviceToggles2.WriteSettingsToggleBackend {
        var writes = 0
        var guidance = 0
        override fun read() = state
        override fun write(on: Boolean): Boolean {
            writes++
            state = on
            return true
        }
        override fun launchSettings() = true
        override fun canWriteSettings() = canWrite
        override fun launchWriteSettingsGuidance(): Boolean {
            guidance++
            return true
        }
    }

    @Test fun autoRotateWithoutWriteSettingsGuides() {
        val fake = FakeWriteSettingsToggle(state = false,
            canWrite = false)
        val out = ScreenDeviceToggles2.executeWriteSettingsToggle(
            "screen_auto_rotate", ScreenPhoneToggles.ToggleRequest.Set(true),
            true, false, fake)
        assertEquals("REJECTED_PERMISSION_REQUIRED", out.outcome)
        assertTrue(out.guidanceLaunched)
        assertEquals(1, fake.guidance)
        assertEquals(0, fake.writes)
    }

    @Test fun autoRotateStatusAndSet() {
        val fake = FakeWriteSettingsToggle(state = false,
            canWrite = false)
        val status = ScreenDeviceToggles2.executeWriteSettingsToggle(
            "screen_auto_rotate", ScreenPhoneToggles.ToggleRequest.Status,
            false, false, fake)
        assertEquals("DONE", status.outcome)
        assertEquals(0, fake.guidance)
        fake.canWrite = true
        val set = ScreenDeviceToggles2.executeWriteSettingsToggle(
            "screen_auto_rotate", ScreenPhoneToggles.ToggleRequest.Set(true),
            true, false, fake, verifyTimeoutMs = 0)
        assertEquals("DONE", set.outcome)
        assertEquals(true, set.enabledAfter)
    }

    // ---- screen timeout ---------------------------------------

    @Test fun parseTimeoutContractAndClamp() {
        assertEquals(ScreenDeviceToggles2.TimeoutRequest.Get,
            ScreenDeviceToggles2.parseTimeout("get", null))
        assertEquals(ScreenDeviceToggles2.TimeoutRequest.Get,
            ScreenDeviceToggles2.parseTimeout("", null))
        assertNull(ScreenDeviceToggles2.parseTimeout("get", 60))
        assertNull(ScreenDeviceToggles2.parseTimeout("set", null))
        assertNull(ScreenDeviceToggles2.parseTimeout("set", 0))
        assertNull(ScreenDeviceToggles2.parseTimeout("set", 86401))
        assertNull(ScreenDeviceToggles2.parseTimeout("toggle", 60))
        val low = ScreenDeviceToggles2.parseTimeout("set", 5)
            as ScreenDeviceToggles2.TimeoutRequest.Set
        assertEquals(15, low.appliedSeconds)
        val high = ScreenDeviceToggles2.parseTimeout("set", 7200)
            as ScreenDeviceToggles2.TimeoutRequest.Set
        assertEquals(1800, high.appliedSeconds)
        val mid = ScreenDeviceToggles2.parseTimeout("set", 120)
            as ScreenDeviceToggles2.TimeoutRequest.Set
        assertEquals(120, mid.appliedSeconds)
    }

    private class FakeTimeout(
        var ms: Long?,
        var canWrite: Boolean = true,
        var writeResult: Boolean = true,
        var writeThrows: Exception? = null,
        var applyWrite: Boolean = true,
    ) : ScreenDeviceToggles2.TimeoutBackend {
        var writes = 0
        var guidance = 0
        override fun canWriteSettings() = canWrite
        override fun readTimeoutMs() = ms
        override fun writeTimeoutMs(ms: Long): Boolean {
            writes++
            writeThrows?.let { throw it }
            if (writeResult && applyWrite) this.ms = ms
            return writeResult
        }
        override fun launchWriteSettingsGuidance(): Boolean {
            guidance++
            return true
        }
    }

    @Test fun timeoutGetNeedsNoArm() {
        val fake = FakeTimeout(ms = 60_000)
        val out = ScreenDeviceToggles2.executeTimeout(
            ScreenDeviceToggles2.TimeoutRequest.Get, false, fake)
        assertEquals("DONE", out.outcome)
        assertEquals(60L, out.currentSeconds)
    }

    @Test fun timeoutSetNeedsArmAndPermission() {
        val fake = FakeTimeout(ms = 60_000, canWrite = false)
        val req = ScreenDeviceToggles2.parseTimeout("set", 120)!!
        val unarmed = ScreenDeviceToggles2.executeTimeout(
            req, false, fake)
        assertEquals("REJECTED_CONFIRMATION_REQUIRED",
            unarmed.outcome)
        assertEquals(0, fake.writes)
        val noPerm = ScreenDeviceToggles2.executeTimeout(
            req, true, fake)
        assertEquals("REJECTED_PERMISSION_REQUIRED", noPerm.outcome)
        assertTrue(noPerm.guidanceLaunched)
        assertEquals(0, fake.writes)
    }

    @Test fun timeoutSetClampsAndVerifiesReadback() {
        val fake = FakeTimeout(ms = 60_000)
        val req = ScreenDeviceToggles2.parseTimeout("set", 5)!!
        val out = ScreenDeviceToggles2.executeTimeout(req, true, fake)
        assertEquals("DONE", out.outcome)
        assertEquals(5, out.requestedSeconds)
        assertEquals(15, out.appliedSeconds)
        assertEquals(15_000L, fake.ms)
        assertEquals(15L, out.currentSeconds)
    }

    @Test fun timeoutSilentNoOpIsNotDone() {
        val fake = FakeTimeout(ms = 60_000, applyWrite = false)
        val req = ScreenDeviceToggles2.parseTimeout("set", 120)!!
        val out = ScreenDeviceToggles2.executeTimeout(req, true, fake)
        assertEquals("REJECTED_WRITE_FAILED", out.outcome)
    }

    @Test fun timeoutSecurityExceptionIsPermissionRequired() {
        val fake = FakeTimeout(ms = 60_000,
            writeThrows = SecurityException("denied"))
        val req = ScreenDeviceToggles2.parseTimeout("set", 120)!!
        val out = ScreenDeviceToggles2.executeTimeout(req, true, fake)
        assertEquals("REJECTED_PERMISSION_REQUIRED", out.outcome)
        assertTrue(out.guidanceLaunched)
    }

    // ---- font scale -------------------------------------------

    @Test fun parseFontScaleContractAndClamp() {
        assertEquals(ScreenDeviceToggles2.FontScaleRequest.Get,
            ScreenDeviceToggles2.parseFontScale("get", null))
        assertNull(ScreenDeviceToggles2.parseFontScale("get", 1.0))
        assertNull(ScreenDeviceToggles2.parseFontScale("set", null))
        assertNull(ScreenDeviceToggles2.parseFontScale("set", 0.4))
        assertNull(ScreenDeviceToggles2.parseFontScale("set", 2.1))
        assertNull(ScreenDeviceToggles2.parseFontScale(
            "set", Double.NaN))
        assertNull(ScreenDeviceToggles2.parseFontScale("toggle", 1.0))
        val low = ScreenDeviceToggles2.parseFontScale("set", 0.5)
            as ScreenDeviceToggles2.FontScaleRequest.Set
        assertEquals(0.85f, low.appliedScale)
        val high = ScreenDeviceToggles2.parseFontScale("set", 2.0)
            as ScreenDeviceToggles2.FontScaleRequest.Set
        assertEquals(1.30f, high.appliedScale)
        val mid = ScreenDeviceToggles2.parseFontScale("set", 1.15)
            as ScreenDeviceToggles2.FontScaleRequest.Set
        assertEquals(1.15f, mid.appliedScale)
    }

    private class FakeFontScale(
        var scale: Float?,
        var canWrite: Boolean = true,
        var writeResult: Boolean = true,
        var applyWrite: Boolean = true,
    ) : ScreenDeviceToggles2.FontScaleBackend {
        var writes = 0
        var guidance = 0
        override fun canWriteSettings() = canWrite
        override fun readScale() = scale
        override fun writeScale(scale: Float): Boolean {
            writes++
            if (writeResult && applyWrite) this.scale = scale
            return writeResult
        }
        override fun launchWriteSettingsGuidance(): Boolean {
            guidance++
            return true
        }
    }

    @Test fun fontScaleGetSetAndGates() {
        val fake = FakeFontScale(scale = 1.0f, canWrite = false)
        val get = ScreenDeviceToggles2.executeFontScale(
            ScreenDeviceToggles2.FontScaleRequest.Get, false, fake)
        assertEquals("DONE", get.outcome)
        assertEquals(1.0f, get.currentScale)
        val req = ScreenDeviceToggles2.parseFontScale("set", 1.15)!!
        val unarmed = ScreenDeviceToggles2.executeFontScale(
            req, false, fake)
        assertEquals("REJECTED_CONFIRMATION_REQUIRED",
            unarmed.outcome)
        val noPerm = ScreenDeviceToggles2.executeFontScale(
            req, true, fake)
        assertEquals("REJECTED_PERMISSION_REQUIRED", noPerm.outcome)
        assertTrue(noPerm.guidanceLaunched)
        assertEquals(0, fake.writes)
        fake.canWrite = true
        val done = ScreenDeviceToggles2.executeFontScale(
            req, true, fake)
        assertEquals("DONE", done.outcome)
        assertEquals(1.15f, done.currentScale)
    }

    @Test fun fontScaleSilentNoOpIsNotDone() {
        val fake = FakeFontScale(scale = 1.0f, applyWrite = false)
        val req = ScreenDeviceToggles2.parseFontScale("set", 1.3)!!
        val out = ScreenDeviceToggles2.executeFontScale(
            req, true, fake)
        assertEquals("REJECTED_WRITE_FAILED", out.outcome)
    }

    // ---- strict raw-JSON dispatch parsing (review round) ----
    // Illegal JSON types must be rejected, never coerced:
    // strings posing as numbers/booleans, non-string state/op,
    // JSON null, unknown keys, get-with-value.

    private fun invalidField(action: String, raw: Map<String, Any?>): String {
        val parsed = ScreenDeviceToggles2.parseRawArgs(action, raw)
        assertTrue("$action $raw -> $parsed",
            parsed is ScreenDeviceToggles2.RawParse.Invalid)
        return (parsed as ScreenDeviceToggles2.RawParse.Invalid).field
    }

    @Test fun rawArgsValidTyped() {
        assertEquals(
            ScreenDeviceToggles2.RawParse.Valid(
                ScreenDeviceToggles2.RawArgs.Toggle("on", true)),
            ScreenDeviceToggles2.parseRawArgs("screen_location",
                mapOf("state" to "on", "confirm" to true)))
        assertEquals(
            ScreenDeviceToggles2.RawParse.Valid(
                ScreenDeviceToggles2.RawArgs.Toggle("", false)),
            ScreenDeviceToggles2.parseRawArgs("screen_nfc", emptyMap()))
        assertEquals(
            ScreenDeviceToggles2.RawParse.Valid(
                ScreenDeviceToggles2.RawArgs.Timeout("set", 60)),
            ScreenDeviceToggles2.parseRawArgs("screen_screen_timeout",
                mapOf("op" to "set", "seconds" to 60)))
        assertEquals(
            ScreenDeviceToggles2.RawParse.Valid(
                ScreenDeviceToggles2.RawArgs.Timeout("set", 60)),
            ScreenDeviceToggles2.parseRawArgs("screen_screen_timeout",
                mapOf("op" to "set", "seconds" to 60L)))
        assertEquals(
            ScreenDeviceToggles2.RawParse.Valid(
                ScreenDeviceToggles2.RawArgs.FontScale("set", 1.15)),
            ScreenDeviceToggles2.parseRawArgs("screen_font_scale",
                mapOf("op" to "set", "scale" to 1.15)))
        assertEquals(
            ScreenDeviceToggles2.RawParse.Valid(
                ScreenDeviceToggles2.RawArgs.FontScale("get", null)),
            ScreenDeviceToggles2.parseRawArgs("screen_font_scale",
                mapOf("op" to "get")))
    }

    @Test fun rawArgsRejectStringNumbersAndBooleans() {
        assertEquals("seconds", invalidField("screen_screen_timeout",
            mapOf("op" to "set", "seconds" to "60")))
        assertEquals("scale", invalidField("screen_font_scale",
            mapOf("op" to "set", "scale" to "1.15")))
        assertEquals("confirm", invalidField("screen_location",
            mapOf("state" to "on", "confirm" to "true")))
        assertEquals("confirm", invalidField("screen_hotspot",
            mapOf("state" to "on", "confirm" to 1)))
        assertEquals("seconds", invalidField("screen_screen_timeout",
            mapOf("op" to "set", "seconds" to true)))
        assertEquals("seconds", invalidField("screen_screen_timeout",
            mapOf("op" to "set", "seconds" to 60.0)))
        assertEquals("scale", invalidField("screen_font_scale",
            mapOf("op" to "set", "scale" to true)))
    }

    @Test fun rawArgsRejectNonStringStateOpAndNull() {
        assertEquals("state", invalidField("screen_nfc",
            mapOf("state" to 1)))
        assertEquals("state", invalidField("screen_location",
            mapOf("state" to true, "confirm" to true)))
        assertEquals("state", invalidField("screen_auto_rotate",
            mapOf<String, Any?>("state" to null)))
        assertEquals("op", invalidField("screen_screen_timeout",
            mapOf("op" to 1, "seconds" to 60)))
        assertEquals("op", invalidField("screen_font_scale",
            mapOf<String, Any?>("op" to null, "scale" to 1.0)))
        assertEquals("confirm", invalidField("screen_location",
            mapOf<String, Any?>("state" to "on", "confirm" to null)))
        assertEquals("seconds", invalidField("screen_screen_timeout",
            mapOf<String, Any?>("op" to "set", "seconds" to null)))
    }

    @Test fun rawArgsRejectUnknownKeysAndGetWithValue() {
        assertEquals("confirm", invalidField("screen_nfc",
            mapOf("state" to "on", "confirm" to true)))
        assertEquals("extra", invalidField("screen_screen_timeout",
            mapOf("op" to "set", "seconds" to 60, "extra" to 1)))
        assertEquals("seconds", invalidField("screen_screen_timeout",
            mapOf("op" to "get", "seconds" to 60)))
        assertEquals("scale", invalidField("screen_font_scale",
            mapOf("op" to "get", "scale" to 1.0)))
        assertEquals("seconds", invalidField("screen_screen_timeout",
            mapOf("op" to "set")))
        assertEquals("action", invalidField("screen_wifi",
            mapOf("state" to "on")))
    }
}
