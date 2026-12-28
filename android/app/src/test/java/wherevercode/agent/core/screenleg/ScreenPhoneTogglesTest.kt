package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenPhoneTogglesTest {

    @Test fun parseToggleContract() {
        assertEquals(ScreenPhoneToggles.ToggleRequest.Status,
            ScreenPhoneToggles.parseToggle(""))
        assertEquals(ScreenPhoneToggles.ToggleRequest.Status,
            ScreenPhoneToggles.parseToggle(" Status "))
        assertEquals(ScreenPhoneToggles.ToggleRequest.Set(true),
            ScreenPhoneToggles.parseToggle("on"))
        assertEquals(ScreenPhoneToggles.ToggleRequest.Set(false),
            ScreenPhoneToggles.parseToggle("OFF"))
        assertNull(ScreenPhoneToggles.parseToggle("toggle"))
        assertNull(ScreenPhoneToggles.parseToggle("on:off"))
    }

    @Test fun parseDndContract() {
        assertEquals(ScreenPhoneToggles.DndRequest.Status,
            ScreenPhoneToggles.parseDnd("status", ""))
        assertEquals(ScreenPhoneToggles.DndRequest.Set(
            ScreenPhoneToggles.FILTER_PRIORITY),
            ScreenPhoneToggles.parseDnd("on", ""))
        assertEquals(ScreenPhoneToggles.DndRequest.Set(
            ScreenPhoneToggles.FILTER_NONE),
            ScreenPhoneToggles.parseDnd("on", "none"))
        assertEquals(ScreenPhoneToggles.DndRequest.Set(
            ScreenPhoneToggles.FILTER_ALARMS),
            ScreenPhoneToggles.parseDnd("on", "alarms"))
        assertEquals(ScreenPhoneToggles.DndRequest.Set(
            ScreenPhoneToggles.FILTER_ALL),
            ScreenPhoneToggles.parseDnd("off", ""))
        // Mode only makes sense turning DND on; never ignored.
        assertNull(ScreenPhoneToggles.parseDnd("off", "none"))
        assertNull(ScreenPhoneToggles.parseDnd("status", "none"))
        assertNull(ScreenPhoneToggles.parseDnd("on", "loud"))
        assertNull(ScreenPhoneToggles.parseDnd("toggle", ""))
    }

    @Test fun dndEnabledMapping() {
        assertEquals(false, ScreenPhoneToggles.dndEnabled(
            ScreenPhoneToggles.FILTER_ALL))
        assertEquals(true, ScreenPhoneToggles.dndEnabled(
            ScreenPhoneToggles.FILTER_PRIORITY))
        assertEquals(true, ScreenPhoneToggles.dndEnabled(
            ScreenPhoneToggles.FILTER_NONE))
        assertEquals(true, ScreenPhoneToggles.dndEnabled(
            ScreenPhoneToggles.FILTER_ALARMS))
        assertNull(ScreenPhoneToggles.dndEnabled(
            ScreenPhoneToggles.FILTER_UNKNOWN))
        assertEquals("priority", ScreenPhoneToggles.dndModeName(
            ScreenPhoneToggles.FILTER_PRIORITY))
        assertEquals("unknown", ScreenPhoneToggles.dndModeName(99))
    }

    private class FakeAirplane(
        var state: Boolean?,
        var writeResult: Boolean = true,
        var writeThrows: Exception? = null,
        var launchResult: Boolean = true,
    ) : ScreenPhoneToggles.AirplaneBackend {
        var writes = 0
        var launches = 0
        override fun read() = state
        override fun write(on: Boolean): Boolean {
            writes++
            writeThrows?.let { throw it }
            if (writeResult) state = on
            return writeResult
        }
        override fun launchSettings(): Boolean {
            launches++
            return launchResult
        }
    }

    @Test fun airplaneStatusNeedsNoArm() {
        val fake = FakeAirplane(state = true)
        val out = ScreenPhoneToggles.executeAirplane(
            ScreenPhoneToggles.ToggleRequest.Status, false, fake)
        assertEquals("DONE", out.outcome)
        assertEquals(true, out.enabledAfter)
        assertEquals(0, fake.writes)
    }

    @Test fun airplaneSetNeedsArm() {
        val fake = FakeAirplane(state = false)
        val out = ScreenPhoneToggles.executeAirplane(
            ScreenPhoneToggles.ToggleRequest.Set(true), false, fake)
        assertEquals("REJECTED_CONFIRMATION_REQUIRED", out.outcome)
        assertEquals(0, fake.writes)
        assertEquals(false, fake.state)
    }

    @Test fun airplaneAlreadyOn() {
        val fake = FakeAirplane(state = true)
        val out = ScreenPhoneToggles.executeAirplane(
            ScreenPhoneToggles.ToggleRequest.Set(true), true, fake)
        assertEquals("DONE_ALREADY", out.outcome)
        assertEquals(0, fake.writes)
    }

    @Test fun airplaneWriteAcceptedAndVerified() {
        val fake = FakeAirplane(state = false)
        val out = ScreenPhoneToggles.executeAirplane(
            ScreenPhoneToggles.ToggleRequest.Set(true), true, fake,
            verifyTimeoutMs = 0)
        assertEquals("DONE", out.outcome)
        assertEquals(false, out.enabledBefore)
        assertEquals(true, out.enabledAfter)
    }

    @Test fun airplaneWriteRefusedOpensSettings() {
        // Normal non-system path: never fake DONE.
        val fake = FakeAirplane(state = false, writeResult = false)
        val out = ScreenPhoneToggles.executeAirplane(
            ScreenPhoneToggles.ToggleRequest.Set(true), true, fake)
        assertEquals("PENDING_USER_CONFIRM", out.outcome)
        assertTrue(out.guidanceLaunched)
        assertEquals(1, fake.launches)
        assertEquals(false, out.enabledAfter)
    }

    @Test fun airplaneSecurityExceptionOpensSettings() {
        val fake = FakeAirplane(state = true,
            writeThrows = SecurityException("denied"))
        val out = ScreenPhoneToggles.executeAirplane(
            ScreenPhoneToggles.ToggleRequest.Set(false), true, fake)
        assertEquals("PENDING_USER_CONFIRM", out.outcome)
        assertEquals(true, out.enabledAfter)
    }

    @Test fun airplaneSettingsLaunchFailureIsExplicit() {
        val fake = FakeAirplane(state = false, writeResult = false,
            launchResult = false)
        val out = ScreenPhoneToggles.executeAirplane(
            ScreenPhoneToggles.ToggleRequest.Set(true), true, fake)
        assertEquals("REJECTED_PERFORM_FAILED", out.outcome)
        assertFalse(out.guidanceLaunched)
    }

    @Test fun airplaneAcceptedButStateNeverLands() {
        val fake = object : ScreenPhoneToggles.AirplaneBackend {
            override fun read() = false
            override fun write(on: Boolean) = true
            override fun launchSettings() = true
        }
        val out = ScreenPhoneToggles.executeAirplane(
            ScreenPhoneToggles.ToggleRequest.Set(true), true, fake,
            verifyTimeoutMs = 0)
        assertEquals("PENDING_STATE_UNCONFIRMED", out.outcome)
    }

    private class FakeDnd(
        var filter: Int,
        var access: Boolean = true,
        var setThrows: Exception? = null,
        var launchResult: Boolean = true,
        var applySet: Boolean = true,
    ) : ScreenPhoneToggles.DndBackend {
        var sets = 0
        var launches = 0
        override fun policyAccessGranted() = access
        override fun filter() = filter
        override fun setFilter(filter: Int) {
            sets++
            setThrows?.let { throw it }
            if (applySet) this.filter = filter
        }
        override fun launchPolicySettings(): Boolean {
            launches++
            return launchResult
        }
    }

    @Test fun dndStatusNeedsNoArm() {
        val fake = FakeDnd(ScreenPhoneToggles.FILTER_PRIORITY)
        val out = ScreenPhoneToggles.executeDnd(
            ScreenPhoneToggles.DndRequest.Status, false, fake)
        assertEquals("DONE", out.outcome)
        assertEquals(ScreenPhoneToggles.FILTER_PRIORITY,
            out.filterAfter)
        assertEquals(0, fake.sets)
    }

    @Test fun dndSetNeedsArm() {
        val fake = FakeDnd(ScreenPhoneToggles.FILTER_ALL)
        val out = ScreenPhoneToggles.executeDnd(
            ScreenPhoneToggles.DndRequest.Set(
                ScreenPhoneToggles.FILTER_PRIORITY), false, fake)
        assertEquals("REJECTED_CONFIRMATION_REQUIRED", out.outcome)
        assertEquals(0, fake.sets)
    }

    @Test fun dndWithoutPolicyAccessGuidesToSettings() {
        val fake = FakeDnd(ScreenPhoneToggles.FILTER_ALL,
            access = false)
        val out = ScreenPhoneToggles.executeDnd(
            ScreenPhoneToggles.DndRequest.Set(
                ScreenPhoneToggles.FILTER_NONE), true, fake)
        assertEquals("REJECTED_PERMISSION_REQUIRED", out.outcome)
        assertTrue(out.guidanceLaunched)
        assertEquals(1, fake.launches)
        assertEquals(0, fake.sets)
        assertEquals(ScreenPhoneToggles.FILTER_ALL, out.filterAfter)
    }

    @Test fun dndSetVerifiedByReadback() {
        val fake = FakeDnd(ScreenPhoneToggles.FILTER_ALL)
        val out = ScreenPhoneToggles.executeDnd(
            ScreenPhoneToggles.DndRequest.Set(
                ScreenPhoneToggles.FILTER_ALARMS), true, fake,
            verifyTimeoutMs = 0)
        assertEquals("DONE", out.outcome)
        assertEquals(ScreenPhoneToggles.FILTER_ALARMS, out.filterAfter)
    }

    @Test fun dndOffRestoresAll() {
        val fake = FakeDnd(ScreenPhoneToggles.FILTER_NONE)
        val req = ScreenPhoneToggles.parseDnd("off", "")!!
        val out = ScreenPhoneToggles.executeDnd(req, true, fake,
            verifyTimeoutMs = 0)
        assertEquals("DONE", out.outcome)
        assertEquals(ScreenPhoneToggles.FILTER_ALL, fake.filter)
    }

    @Test fun dndAlreadyInTargetFilter() {
        val fake = FakeDnd(ScreenPhoneToggles.FILTER_PRIORITY)
        val out = ScreenPhoneToggles.executeDnd(
            ScreenPhoneToggles.DndRequest.Set(
                ScreenPhoneToggles.FILTER_PRIORITY), true, fake)
        assertEquals("DONE_ALREADY", out.outcome)
        assertEquals(0, fake.sets)
    }

    @Test fun dndSilentNoOpIsNotDone() {
        val fake = FakeDnd(ScreenPhoneToggles.FILTER_ALL,
            applySet = false)
        val out = ScreenPhoneToggles.executeDnd(
            ScreenPhoneToggles.DndRequest.Set(
                ScreenPhoneToggles.FILTER_PRIORITY), true, fake,
            verifyTimeoutMs = 0)
        assertEquals("PENDING_STATE_UNCONFIRMED", out.outcome)
    }

    @Test fun dndSecurityExceptionIsPermissionRequired() {
        val fake = FakeDnd(ScreenPhoneToggles.FILTER_ALL,
            setThrows = SecurityException("denied"))
        val out = ScreenPhoneToggles.executeDnd(
            ScreenPhoneToggles.DndRequest.Set(
                ScreenPhoneToggles.FILTER_PRIORITY), true, fake)
        assertEquals("REJECTED_PERMISSION_REQUIRED", out.outcome)
        assertEquals(1, fake.launches)
    }
}
