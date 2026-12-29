package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenDeviceToolsTest {
    @Test fun torchParsesOnOffOnly() {
        assertEquals(true, ScreenDeviceTools.parseTorch("on"))
        assertEquals(false, ScreenDeviceTools.parseTorch(" OFF "))
        assertNull(ScreenDeviceTools.parseTorch("toggle"))
        assertNull(ScreenDeviceTools.parseTorch(""))
        // Contract is on/off only (review 1d3ef13c item 3).
        for (bad in listOf("true", "false", "1", "0", "TRUE", " 1 ")) {
            assertNull(bad, ScreenDeviceTools.parseTorch(bad))
        }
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
    @Test fun torchAuditsEveryPath() {
        val audits = mutableListOf<Triple<String, String, String>>()
        val audit: (String, String, String) -> Unit =
            { a, d, o -> audits.add(Triple(a, d, o)) }
        var setCalls = 0
        assertEquals("REJECTED_BAD_ARGS", ScreenDeviceTools.executeTorch(
            "toggle", audit, { "0" }, { _, _ -> setCalls++ }).outcome)
        assertEquals("REJECTED_NO_FLASH_UNIT", ScreenDeviceTools.executeTorch(
            "on", audit, { null }, { _, _ -> setCalls++ }).outcome)
        assertEquals("REJECTED_NO_FLASH_UNIT", ScreenDeviceTools.executeTorch(
            "on", audit, { throw RuntimeException("cam") },
            { _, _ -> setCalls++ }).outcome)
        assertEquals("REJECTED_IllegalStateException",
            ScreenDeviceTools.executeTorch("on", audit, { "0" },
                { _, _ -> throw IllegalStateException("busy") }).outcome)
        val ok = ScreenDeviceTools.executeTorch("off", audit, { "1" },
            { _, on -> setCalls++; assertEquals(false, on) })
        assertEquals("DONE", ok.outcome); assertEquals("1", ok.cameraId)
        assertEquals(1, setCalls)
        assertEquals(5, audits.size)
        assertTrue(audits.all { it.first == "torch" })
        assertEquals(listOf("REJECTED_BAD_ARGS", "REJECTED_NO_FLASH_UNIT",
            "REJECTED_NO_FLASH_UNIT", "REJECTED_IllegalStateException", "DONE"),
            audits.map { it.third })
    }
    @Test fun vibrateAuditsEveryPath() {
        val audits = mutableListOf<Triple<String, String, String>>()
        val audit: (String, String, String) -> Unit =
            { a, d, o -> audits.add(Triple(a, d, o)) }
        var vibCalls = 0
        assertEquals("REJECTED_BAD_ARGS", ScreenDeviceTools.executeVibrate(
            0, audit, { true }, { vibCalls++ }).outcome)
        assertEquals("REJECTED_NO_VIBRATOR", ScreenDeviceTools.executeVibrate(
            100, audit, { false }, { vibCalls++ }).outcome)
        assertEquals("REJECTED_NO_VIBRATOR", ScreenDeviceTools.executeVibrate(
            100, audit, { throw RuntimeException("svc") },
            { vibCalls++ }).outcome)
        assertEquals("REJECTED_IllegalStateException",
            ScreenDeviceTools.executeVibrate(100, audit, { true },
                { throw IllegalStateException("denied") }).outcome)
        val ok = ScreenDeviceTools.executeVibrate(null, audit, { true },
            { ms -> vibCalls++; assertEquals(200L, ms) })
        assertEquals("DONE", ok.outcome); assertEquals(200L, ok.durationMs)
        assertEquals(1, vibCalls)
        assertEquals(5, audits.size)
        assertTrue(audits.all { it.first == "vibrate" })
    }
    @Test fun statusSectionFailureIsolated() {
        val bad = ScreenDeviceTools.readSection<Int> {
            throw RuntimeException("battery") }
        val good = ScreenDeviceTools.readSection { 42 }
        assertTrue(bad.isFailure); assertEquals(42, good.getOrNull())
    }
    @Test fun statusAllSectionsFailNeverDone() {
        val names = listOf("battery", "network", "storage", "brightness")
        val status = ScreenDeviceTools.collectStatus(names.map { name ->
            name to { throw RuntimeException(name) }
        })
        assertEquals("REJECTED_ALL_SECTIONS_FAILED", status.outcome)
        assertEquals(names, status.sections.keys.toList())
        assertTrue(status.sections.values.all { it.isFailure })
    }
    @Test fun statusPartialAndFullOutcomes() {
        val partial = ScreenDeviceTools.collectStatus(listOf(
            "battery" to { 87 },
            "network" to { throw RuntimeException("net") },
            "storage" to { "12.0 GB" },
            "brightness" to { throw IllegalStateException("settings") },
        ))
        assertEquals("DONE_PARTIAL", partial.outcome)
        assertEquals(87, partial.sections.getValue("battery").getOrNull())
        assertTrue(partial.sections.getValue("network").isFailure)
        assertEquals("12.0 GB",
            partial.sections.getValue("storage").getOrNull())
        assertTrue(partial.sections.getValue("brightness").isFailure)
        val full = ScreenDeviceTools.collectStatus(listOf(
            "battery" to { 87 }, "network" to { "wifi" },
            "storage" to { "12.0 GB" }, "brightness" to { 50 },
        ))
        assertEquals("DONE", full.outcome)
        assertTrue(full.sections.values.all { it.isSuccess })
    }
    @Test fun statusBatteryUnreadableNeverDone() {
        // Review 2ff02d8d: null battery intent (null level/scale) or
        // invalid level/scale must fail the battery section with a
        // named error; with the other three sections readable the
        // aggregate is DONE_PARTIAL at most, never DONE.
        val unreadable: List<Pair<Int?, Int?>> = listOf(
            null to null, -1 to 100, 50 to 0, 50 to -1)
        for ((level, scale) in unreadable) {
            val status = ScreenDeviceTools.collectStatus(listOf(
                "battery" to {
                    ScreenDeviceTools.requireBatteryPercent(level, scale) },
                "network" to { "wifi" },
                "storage" to { "12.0 GB" },
                "brightness" to { 50 },
            ))
            assertEquals("level=$level scale=$scale",
                "DONE_PARTIAL", status.outcome)
            val battery = status.sections.getValue("battery")
            assertTrue(battery.isFailure)
            val error = battery.exceptionOrNull()
            assertTrue(error is
                ScreenDeviceTools.BatteryUnreadableException)
            assertTrue(ScreenDeviceTools.statusSectionError(error!!)
                .contains("battery_unreadable"))
            assertTrue(status.sections.getValue("network").isSuccess)
            assertTrue(status.sections.getValue("storage").isSuccess)
            assertTrue(status.sections.getValue("brightness").isSuccess)
        }
        assertEquals(87, ScreenDeviceTools.requireBatteryPercent(87, 100))
    }
    @Test fun statusSectionsStrictContract() {
        // Default excludes the sensitive location section.
        assertEquals(ScreenDeviceTools.DEFAULT_STATUS_SECTIONS,
            ScreenDeviceTools.parseStatusSections(null))
        assertTrue("location" !in
            ScreenDeviceTools.DEFAULT_STATUS_SECTIONS)
        assertTrue("memory" in
            ScreenDeviceTools.DEFAULT_STATUS_SECTIONS)
        assertTrue("cpu" in
            ScreenDeviceTools.DEFAULT_STATUS_SECTIONS)
        assertTrue("screen" in
            ScreenDeviceTools.DEFAULT_STATUS_SECTIONS)
        assertTrue("foreground" in
            ScreenDeviceTools.DEFAULT_STATUS_SECTIONS)
        assertTrue("radios" in
            ScreenDeviceTools.DEFAULT_STATUS_SECTIONS)
        // Canonical order regardless of request order.
        assertEquals(listOf("battery", "memory", "location"),
            ScreenDeviceTools.parseStatusSections(
                listOf("location", " Memory ", "battery")))
        // Empty/unknown/duplicate/non-string/blank all reject.
        assertNull(ScreenDeviceTools.parseStatusSections(
            emptyList<Any?>()))
        assertNull(ScreenDeviceTools.parseStatusSections(
            listOf("battery", "gps")))
        assertNull(ScreenDeviceTools.parseStatusSections(
            listOf("battery", "BATTERY")))
        assertNull(ScreenDeviceTools.parseStatusSections(
            listOf("battery", 3)))
        assertNull(ScreenDeviceTools.parseStatusSections(
            listOf("battery", null)))
        assertNull(ScreenDeviceTools.parseStatusSections(
            listOf("")))
    }
    @Test fun statusUsedPercentAndNames() {
        assertEquals(75, ScreenDeviceTools.usedPercent(100, 25))
        assertEquals(0, ScreenDeviceTools.usedPercent(100, 100))
        assertEquals(100, ScreenDeviceTools.usedPercent(100, 0))
        assertNull(ScreenDeviceTools.usedPercent(0, 0))
        assertNull(ScreenDeviceTools.usedPercent(100, 101))
        assertNull(ScreenDeviceTools.usedPercent(100, -1))
        assertEquals("all", ScreenDeviceTools.dndFilterName(1))
        assertEquals("priority", ScreenDeviceTools.dndFilterName(2))
        assertEquals("none", ScreenDeviceTools.dndFilterName(3))
        assertEquals("alarms", ScreenDeviceTools.dndFilterName(4))
        assertEquals("unknown", ScreenDeviceTools.dndFilterName(0))
        assertEquals("portrait",
            ScreenDeviceTools.orientationName(1))
        assertEquals("landscape",
            ScreenDeviceTools.orientationName(2))
        assertEquals("undefined",
            ScreenDeviceTools.orientationName(0))
    }
    @Test fun statusLocationPermissionGateExplicit() {
        // No grant: explicit named failure, aggregate at most
        // DONE_PARTIAL, never a coordinate-null success.
        val status = ScreenDeviceTools.collectStatus(listOf(
            "battery" to { 87 },
            "location" to {
                ScreenDeviceTools.requireLocationPermission(false)
                "coords" },
        ))
        assertEquals("DONE_PARTIAL", status.outcome)
        val error = status.sections.getValue("location")
            .exceptionOrNull()
        assertTrue(error is
            ScreenDeviceTools.PermissionRequiredException)
        assertTrue(ScreenDeviceTools.statusSectionError(error!!)
            .contains("REJECTED_PERMISSION_REQUIRED"))
        // With a grant the gate passes (coordinates still redacted
        // by the service surface, not returned here).
        ScreenDeviceTools.requireLocationPermission(true)
    }
    @Test fun formatBytesUnits() {
        assertEquals("512 B", ScreenDeviceTools.formatBytes(512))
        assertEquals("1.0 KB", ScreenDeviceTools.formatBytes(1024))
        assertEquals("1.5 MB", ScreenDeviceTools.formatBytes(1536 * 1024))
        assertEquals("unknown", ScreenDeviceTools.formatBytes(-1))
    }
}
