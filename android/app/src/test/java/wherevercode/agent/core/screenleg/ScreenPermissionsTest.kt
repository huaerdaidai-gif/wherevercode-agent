package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenPermissionsTest {

    private class Fake(
        var granted: Boolean? = false,
        var available: Boolean = true,
        var launch: Boolean = true,
    ) : ScreenPermissions.Backend {
        var launches = 0
        override fun available() = available
        override fun granted() = granted
        override fun launchGrantSettings(): Boolean {
            launches++; return launch
        }
    }

    private fun args(name: String, op: String = "status",
                     confirm: Boolean = false) =
        ScreenPermissions.Args(name, op, confirm)

    @Test fun namesCoverFivePermissions() {
        assertEquals(
            setOf("notification", "write_settings", "location",
                "hotspot", "nfc"),
            ScreenPermissions.NAMES)
    }

    @Test fun parseStrict() {
        val ok = ScreenPermissions.parseRawArgs(
            mapOf("name" to "write-settings", "op" to "request",
                "confirm" to true))
        assertTrue(ok is ScreenPermissions.RawParse.Valid)
        assertEquals("write_settings",
            (ok as ScreenPermissions.RawParse.Valid).args.name)
        for (bad in listOf(
            mapOf<String, Any?>(),
            mapOf("name" to "camera"),
            mapOf("name" to 1),
            mapOf("name" to "nfc", "op" to "grant"),
            mapOf("name" to "nfc", "confirm" to "true"),
            mapOf("name" to "nfc", "extra" to 1),
            mapOf("name" to "nfc", "op" to "status",
                "confirm" to true),
        )) {
            assertTrue(ScreenPermissions.parseRawArgs(bad)
                is ScreenPermissions.RawParse.Invalid)
        }
    }

    @Test fun statusReadsBackDeniedAndUnknown() {
        val denied = ScreenPermissions.execute(
            args("location"), false, Fake(granted = false))
        assertEquals("DONE", denied.outcome)
        assertEquals(false, denied.granted)
        val unknown = ScreenPermissions.execute(
            args("hotspot"), false, Fake(granted = null))
        assertEquals("DONE", unknown.outcome)
        assertNull(unknown.granted)
    }

    @Test fun requestNeedsArmAndConfirmFailClosed() {
        val fake = Fake()
        for ((armed, confirm) in listOf(
            false to true, true to false, false to false)) {
            val out = ScreenPermissions.execute(
                args("notification", "request", confirm),
                armed, fake)
            assertEquals("REJECTED_CONFIRMATION_REQUIRED",
                out.outcome)
            assertTrue(out.needsConfirmation)
        }
        assertEquals(0, fake.launches)
    }

    @Test fun requestLaunchesGuidanceNeverFakeGrant() {
        val fake = Fake(granted = false)
        val out = ScreenPermissions.execute(
            args("write_settings", "request", true), true, fake)
        assertEquals("PENDING_USER_CONFIRM", out.outcome)
        assertEquals(false, out.granted)
        assertTrue(out.guidanceLaunched)
        assertEquals(1, fake.launches)
    }

    @Test fun requestAlreadyGrantedAndLaunchFailure() {
        val already = ScreenPermissions.execute(
            args("nfc", "request", true), true,
            Fake(granted = true))
        assertEquals("DONE_ALREADY", already.outcome)
        val failed = ScreenPermissions.execute(
            args("location", "request", true), true,
            Fake(granted = false, launch = false))
        assertEquals("REJECTED_PERMISSION_REQUIRED",
            failed.outcome)
        assertEquals(false, failed.guidanceLaunched)
    }

    @Test fun noAdapterRejected() {
        val out = ScreenPermissions.execute(
            args("nfc"), false,
            Fake(granted = null, available = false))
        assertEquals("REJECTED_NO_ADAPTER", out.outcome)
    }
}
