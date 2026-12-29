package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenGlobalAppTest {

    @Test fun parseGlobalNameContract() {
        for (name in listOf("power_menu", "split_screen",
                "take_screenshot", "accessibility_button")) {
            assertEquals(name, ScreenGlobalApp.parseGlobalName(name))
            assertEquals(name,
                ScreenGlobalApp.parseGlobalName(" ${name.uppercase()} "))
        }
        assertNull(ScreenGlobalApp.parseGlobalName("back"))
        assertNull(ScreenGlobalApp.parseGlobalName("power"))
        assertNull(ScreenGlobalApp.parseGlobalName(""))
        assertNull(ScreenGlobalApp.parseGlobalName("screenshot"))
    }

    @Test fun globalConstantsAndMinSdk() {
        assertEquals(6,
            ScreenGlobalApp.globalActionConstant("power_menu"))
        assertEquals(7,
            ScreenGlobalApp.globalActionConstant("split_screen"))
        assertEquals(9,
            ScreenGlobalApp.globalActionConstant("take_screenshot"))
        assertEquals(10, ScreenGlobalApp
            .globalActionConstant("accessibility_button"))
        assertNull(ScreenGlobalApp.globalActionConstant("home"))
        assertEquals(21, ScreenGlobalApp.globalActionMinSdk("power_menu"))
        assertEquals(24,
            ScreenGlobalApp.globalActionMinSdk("split_screen"))
        assertEquals(28,
            ScreenGlobalApp.globalActionMinSdk("take_screenshot"))
        assertEquals(28, ScreenGlobalApp
            .globalActionMinSdk("accessibility_button"))
    }

    @Test fun deviceGlobalGateTiering() {
        val own = RawGlobalActionGate.OWN_PACKAGE
        // Own App measured in foreground: direct.
        assertTrue(ScreenGlobalApp.deviceGlobalAllowed(own, own, false))
        // Other App / launcher / unknown: human arm required.
        assertFalse(ScreenGlobalApp.deviceGlobalAllowed(
            "com.termux", own, false))
        assertFalse(ScreenGlobalApp.deviceGlobalAllowed(null, own, false))
        assertTrue(ScreenGlobalApp.deviceGlobalAllowed(
            "com.termux", own, true))
        assertTrue(ScreenGlobalApp.deviceGlobalAllowed(null, own, true))
    }

    private class FakeGlobal(
        override val sdkInt: Int = 34,
        var performResult: Boolean = true,
        var performThrows: Boolean = false,
    ) : ScreenGlobalApp.GlobalBackend {
        var performed = mutableListOf<Int>()
        override fun perform(actionConstant: Int): Boolean {
            performed += actionConstant
            if (performThrows) throw RuntimeException("oem refusal")
            return performResult
        }
    }

    @Test fun executeGlobalDoneAndConstant() {
        val backend = FakeGlobal()
        val out = ScreenGlobalApp.executeGlobal(
            "power_menu", allowed = true, backend)
        assertEquals("DONE", out.outcome)
        assertEquals(listOf(6), backend.performed)
    }

    @Test fun executeGlobalUnarmedNeverPerforms() {
        val backend = FakeGlobal()
        val out = ScreenGlobalApp.executeGlobal(
            "take_screenshot", allowed = false, backend)
        assertEquals("REJECTED_CONFIRMATION_REQUIRED", out.outcome)
        assertTrue(backend.performed.isEmpty())
    }

    @Test fun executeGlobalUnsupportedApiExplicit() {
        val backend = FakeGlobal(sdkInt = 27)
        val out = ScreenGlobalApp.executeGlobal(
            "accessibility_button", allowed = true, backend)
        assertEquals("REJECTED_UNSUPPORTED_API", out.outcome)
        assertTrue(backend.performed.isEmpty())
        // power_menu exists since API 21: same device performs it.
        assertEquals("DONE", ScreenGlobalApp.executeGlobal(
            "power_menu", allowed = true, backend).outcome)
    }

    @Test fun executeGlobalSystemRefusalExplicitNeverDone() {
        // Split-screen unsupported / no accessibility button: the
        // system returns false and that is reported as such.
        val refused = FakeGlobal(performResult = false)
        assertEquals("REJECTED_UNSUPPORTED_SYSTEM",
            ScreenGlobalApp.executeGlobal(
                "split_screen", allowed = true, refused).outcome)
        val throwing = FakeGlobal(performThrows = true)
        assertEquals("REJECTED_UNSUPPORTED_SYSTEM",
            ScreenGlobalApp.executeGlobal(
                "accessibility_button", allowed = true,
                throwing).outcome)
    }

    @Test fun executeGlobalBadName() {
        assertEquals("REJECTED_BAD_ACTION",
            ScreenGlobalApp.executeGlobal(
                "home", allowed = true, FakeGlobal()).outcome)
    }

    @Test fun permissionSummaryCountsAndCaps() {
        val summary = ScreenGlobalApp.summarizePermissions(
            listOf("android.permission.CAMERA",
                "android.permission.INTERNET",
                "android.permission.CAMERA",
                "android.permission.RECORD_AUDIO"),
            listOf(true, true, false, false))
        assertEquals(3, summary.requestedCount)
        assertEquals(2, summary.grantedCount)
        assertEquals(listOf("android.permission.CAMERA",
            "android.permission.INTERNET"), summary.granted)
        assertFalse(summary.grantedTruncated)
        // Missing flags count as not granted, never guessed.
        val short = ScreenGlobalApp.summarizePermissions(
            listOf("a.b.C", "a.b.D"), listOf(true))
        assertEquals(1, short.grantedCount)
        // Cap: granted list truncated with the flag set.
        val many = (1..150).map { "perm.$it" }
        val capped = ScreenGlobalApp.summarizePermissions(
            many, many.map { true })
        assertEquals(150, capped.grantedCount)
        assertEquals(ScreenGlobalApp.MAX_GRANTED_PERMISSIONS_LISTED,
            capped.granted.size)
        assertTrue(capped.grantedTruncated)
        val empty = ScreenGlobalApp.summarizePermissions(
            emptyList(), emptyList())
        assertEquals(0, empty.requestedCount)
        assertEquals(0, empty.grantedCount)
    }

    @Test fun parseClearModeContract() {
        assertEquals("cache", ScreenGlobalApp.parseClearMode(""))
        assertEquals("cache", ScreenGlobalApp.parseClearMode(" Cache "))
        assertEquals("data", ScreenGlobalApp.parseClearMode("data"))
        assertEquals("data", ScreenGlobalApp.parseClearMode("storage"))
        assertNull(ScreenGlobalApp.parseClearMode("everything"))
        assertEquals(ScreenGlobalApp.CLEAR_CACHE_SEMANTICS,
            ScreenGlobalApp.clearSemantics("cache"))
        assertEquals(ScreenGlobalApp.CLEAR_DATA_SEMANTICS,
            ScreenGlobalApp.clearSemantics("data"))
    }

    private class FakeSettings(
        var installed: Boolean = true,
        var launchResult: Boolean = true,
    ) : ScreenGlobalApp.AppSettingsBackend {
        var opened = mutableListOf<String>()
        override fun isInstalled(pkg: String) = installed
        override fun openAppDetailsSettings(pkg: String): Boolean {
            opened += pkg
            return launchResult
        }
    }

    private val own = RawGlobalActionGate.OWN_PACKAGE

    @Test fun clearCachePendingNeverDone() {
        val backend = FakeSettings()
        val out = ScreenGlobalApp.executeClearCache(
            "com.termux", "cache", confirm = true, humanArmed = true,
            own, backend)
        // Settings redirect only: user taps Clear cache themselves.
        assertEquals("PENDING_USER_CONFIRM", out.outcome)
        assertEquals(ScreenGlobalApp.CLEAR_CACHE_SEMANTICS,
            out.semantics)
        assertEquals(listOf("com.termux"), backend.opened)
        val data = ScreenGlobalApp.executeClearCache(
            "com.termux", "data", confirm = true, humanArmed = true,
            own, FakeSettings())
        assertEquals("PENDING_USER_CONFIRM", data.outcome)
        assertEquals(ScreenGlobalApp.CLEAR_DATA_SEMANTICS, data.semantics)
    }

    @Test fun clearCacheGatesFailClosed() {
        val backend = FakeSettings()
        // No confirm: refused before anything opens.
        assertEquals("REJECTED_CONFIRMATION_REQUIRED",
            ScreenGlobalApp.executeClearCache(
                "com.termux", "cache", confirm = false,
                humanArmed = true, own, backend).outcome)
        // Confirm without human arm: still refused.
        assertEquals("REJECTED_CONFIRMATION_REQUIRED",
            ScreenGlobalApp.executeClearCache(
                "com.termux", "cache", confirm = true,
                humanArmed = false, own, backend).outcome)
        // Own package refused even with confirm + arm.
        assertEquals("REJECTED_OWN_PACKAGE",
            ScreenGlobalApp.executeClearCache(
                own, "cache", confirm = true, humanArmed = true,
                own, backend).outcome)
        // Bad package / not installed / launch failure.
        assertEquals("REJECTED_BAD_ACTION",
            ScreenGlobalApp.executeClearCache(
                "termux", "cache", confirm = true, humanArmed = true,
                own, backend).outcome)
        assertEquals("REJECTED_NOT_INSTALLED",
            ScreenGlobalApp.executeClearCache(
                "com.termux", "cache", confirm = true,
                humanArmed = true, own,
                FakeSettings(installed = false)).outcome)
        assertEquals("REJECTED_PERFORM_FAILED",
            ScreenGlobalApp.executeClearCache(
                "com.termux", "cache", confirm = true,
                humanArmed = true, own,
                FakeSettings(launchResult = false)).outcome)
        assertTrue(backend.opened.isEmpty())
    }

    @Test fun openSettingsGates() {
        val backend = FakeSettings()
        assertEquals("DONE", ScreenGlobalApp.executeOpenSettings(
            "com.termux", "com.termux", humanArmed = true, own,
            backend).outcome)
        assertEquals(listOf("com.termux"), backend.opened)
        // Other App without arm: refused, nothing opens.
        val unarmed = FakeSettings()
        assertEquals("REJECTED_CONFIRMATION_REQUIRED",
            ScreenGlobalApp.executeOpenSettings(
                "com.termux", "com.termux", humanArmed = false, own,
                unarmed).outcome)
        assertTrue(unarmed.opened.isEmpty())
        // Own package direct without arm.
        assertEquals("DONE", ScreenGlobalApp.executeOpenSettings(
            own, "com.termux", humanArmed = false, own,
            FakeSettings()).outcome)
        // Own App foreground: other package direct (same tiering).
        assertEquals("DONE", ScreenGlobalApp.executeOpenSettings(
            "com.termux", own, humanArmed = false, own,
            FakeSettings()).outcome)
        assertEquals("REJECTED_BAD_ACTION",
            ScreenGlobalApp.executeOpenSettings(
                "termux", own, humanArmed = true, own,
                FakeSettings()).outcome)
        assertEquals("REJECTED_NOT_INSTALLED",
            ScreenGlobalApp.executeOpenSettings(
                "com.termux", own, humanArmed = true, own,
                FakeSettings(installed = false)).outcome)
        assertEquals("REJECTED_PERFORM_FAILED",
            ScreenGlobalApp.executeOpenSettings(
                "com.termux", own, humanArmed = true, own,
                FakeSettings(launchResult = false)).outcome)
    }

    @Test fun deviceArgKeysRejectExtraFields() {
        assertTrue(ScreenGlobalApp.argKeysValid(
            "screen_global", setOf("name")))
        assertTrue(!ScreenGlobalApp.argKeysValid(
            "screen_global", setOf("name", "evil")))
        assertTrue(!ScreenGlobalApp.argKeysValid(
            "screen_global", setOf("name", "action")))
        assertTrue(ScreenGlobalApp.argKeysValid(
            "screen_app_clear_cache",
            setOf("package", "mode", "confirm")))
        assertTrue(!ScreenGlobalApp.argKeysValid(
            "screen_app_info", setOf("package", "confirm")))
    }
}
