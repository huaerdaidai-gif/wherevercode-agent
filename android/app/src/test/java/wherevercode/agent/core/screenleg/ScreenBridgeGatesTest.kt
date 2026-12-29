package wherevercode.agent.core.screenleg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class ScreenBridgeGatesTest {

    @Test
    fun stopDuringLongPollInvalidatesInFlightGeneration() {
        val gate = BridgeGenerationGate()
        val gen = gate.start()
        assertTrue(gen > 0)
        assertEquals(-1L, gate.start())
        val claimStarted = CountDownLatch(1)
        val claimReturned = CountDownLatch(1)
        var executed = false
        val worker = Thread {
            claimStarted.countDown()
            // Blocking long-poll claim; returns only after stop().
            claimReturned.await(5, TimeUnit.SECONDS)
            // Claim returned after stop(): decision must RELEASE
            // the claimed-but-unstarted command, never execute it.
            if (BridgeClaimDecision.afterClaim(gate.isCurrent(gen)) ==
                BridgeClaimDecision.Action.EXECUTE) executed = true
        }
        worker.start()
        assertTrue(claimStarted.await(5, TimeUnit.SECONDS))
        gate.stop()
        val gen2 = gate.start()
        assertTrue(gen2 > gen)
        claimReturned.countDown()
        worker.join(5000)
        assertFalse("stale generation must not execute", executed)
        assertFalse(gate.isCurrent(gen))
        assertTrue(gate.isCurrent(gen2))
        gate.stop()
        assertFalse(gate.isCurrent(gen2))
    }

    @Test
    fun coordinateUpperBoundRejectsOffScreen() {
        assertTrue(CoordinateGate.validTap(listOf(1079f, 2399f), 1080, 2400))
        assertFalse(CoordinateGate.validTap(listOf(1080f, 2400f), 1080, 2400))
        assertTrue(CoordinateGate.validTap(listOf(0f, 0f), 1080, 2400))
        assertFalse(CoordinateGate.validTap(listOf(1081f, 100f), 1080, 2400))
        assertFalse(CoordinateGate.validTap(listOf(100f, 2401f), 1080, 2400))
        assertFalse(CoordinateGate.validTap(listOf(Float.NaN, 1f), 1080, 2400))
        assertFalse(CoordinateGate.validTap(listOf(Float.POSITIVE_INFINITY, 1f), 1080, 2400))
        assertFalse(CoordinateGate.validTap(listOf(-1f, 1f), 1080, 2400))
        assertTrue(CoordinateGate.validSwipe(listOf(0f, 0f, 1079f, 2399f), 1080, 2400))
        assertFalse(CoordinateGate.validSwipe(listOf(0f, 0f, 1080f, 2400f), 1080, 2400))
        assertFalse(CoordinateGate.validSwipe(listOf(1080f, 2400f, 0f, 0f), 1080, 2400))
        assertFalse(CoordinateGate.validSwipe(listOf(0f, 0f, 2000f, 10f), 1080, 2400))
        assertFalse(CoordinateGate.validSwipe(listOf(0f, 0f, 10f, 9999f), 1080, 2400))
        assertTrue(CoordinateGate.validMultiSwipe(
            listOf(100f, 100f, 300f, 300f, 500f, 100f, 700f, 300f), 1080, 2400))
        assertFalse(CoordinateGate.validMultiSwipe(listOf(100f, 100f, 300f, 300f), 1080, 2400))
        assertFalse(CoordinateGate.validMultiSwipe(
            listOf(100f, 100f, 1080f, 300f, 500f, 100f, 700f, 300f), 1080, 2400))
        assertFalse(CoordinateGate.validMultiSwipe(
            listOf(100f, 100f, Float.NaN, 300f, 500f, 100f, 700f, 300f), 1080, 2400))
        val elevenPaths = List(11) { listOf(1f, 1f, 2f, 2f) }.flatten()
        assertFalse(CoordinateGate.validMultiSwipe(elevenPaths, 1080, 2400))
    }

    @Test
    fun claimDecisionReleasesStaleAndReportsExecuted() {
        assertEquals(BridgeClaimDecision.Action.EXECUTE,
            BridgeClaimDecision.afterClaim(true))
        assertEquals(BridgeClaimDecision.Action.RELEASE,
            BridgeClaimDecision.afterClaim(false))
        assertEquals(BridgeClaimDecision.Action.REPORT,
            BridgeClaimDecision.afterExecute())
    }

    @Test
    fun malformedCoordinateFieldsRejected() {
        assertEquals(listOf(10f, 20f), CoordinateParser.parse("10,20", 2))
        assertEquals(listOf(1f, 2f, 3f, 4f), CoordinateParser.parse("1,2,3,4", 4))
        // Bad field must not be dropped into a valid-looking tap.
        assertNull(CoordinateParser.parse("bad,10,20", 2))
        assertNull(CoordinateParser.parse("10,bad,20", 2))
        assertNull(CoordinateParser.parse("10,,20", 2))
        assertNull(CoordinateParser.parse("10,NaN", 2))
        assertNull(CoordinateParser.parse("10,Infinity", 2))
        assertNull(CoordinateParser.parse("10", 2))
        assertNull(CoordinateParser.parse("1,2,3", 4))
        assertNull(CoordinateParser.parse("1,2,3,4,5", 4))
        assertNull(CoordinateParser.parse("", 2))
    }

    @Test
    fun rawGestureGateFailsClosedForOtherApps() {
        val own = RawGlobalActionGate.OWN_PACKAGE
        // Own App measured in foreground: direct, same tier as own clicks.
        assertTrue(RawGlobalActionGate.gestureAllowed(own, own, false))
        // Other App without human approval: never injected.
        assertFalse(RawGlobalActionGate.gestureAllowed("com.termux", "com.termux", false))
        assertFalse(RawGlobalActionGate.gestureAllowed("com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme", false))
        // Other App with human approval armed: allowed.
        assertTrue(RawGlobalActionGate.gestureAllowed("com.termux", "com.termux", true))
        // Unknown foreground or mismatched target: fail-closed even armed.
        assertFalse(RawGlobalActionGate.gestureAllowed(null, "com.termux", true))
        assertFalse(RawGlobalActionGate.gestureAllowed("", "com.termux", true))
        assertFalse(RawGlobalActionGate.gestureAllowed("com.termux", null, true))
        assertFalse(RawGlobalActionGate.gestureAllowed("com.termux", own, true))
        assertFalse(RawGlobalActionGate.gestureAllowed(own, "com.termux", true))
    }

    @Test
    fun launchGateRequiresHumanApprovalForOtherApps() {
        val own = RawGlobalActionGate.OWN_PACKAGE
        assertTrue(RawGlobalActionGate.launchAllowed(own, false))
        assertFalse(RawGlobalActionGate.launchAllowed("com.termux", false))
        assertTrue(RawGlobalActionGate.launchAllowed("com.termux", true))
        assertFalse(RawGlobalActionGate.launchAllowed("", true))
        assertFalse(RawGlobalActionGate.launchAllowed("  ", true))
    }

    @Test
    fun elementApprovalDoesNotArmRawControl() {
        // Review 2d762558: only the dedicated human entry arms raw
        // control; a fresh state (element approval path) stays disarmed,
        // so third-party tap/swipe/launch are all refused.
        val arm = RawControlArmState()
        // The exact call approvePending makes on element approval:
        arm.onElementApproved()
        assertFalse(arm.isArmed(1_000))
        assertFalse(RawGlobalActionGate.gestureAllowed(
            "com.termux", "com.termux", arm.isArmed(1_000)))
        assertFalse(RawGlobalActionGate.launchAllowed(
            "com.termux", arm.isArmed(1_000)))
        arm.armByHuman(1_000, 60_000)
        assertTrue(arm.isArmed(2_000))
        assertTrue(RawGlobalActionGate.gestureAllowed(
            "com.termux", "com.termux", arm.isArmed(2_000)))
        // Armed still requires measured foreground == claimed target.
        assertFalse(RawGlobalActionGate.gestureAllowed(
            "com.other", "com.termux", arm.isArmed(2_000)))
        // Element approval must not extend/reset an armed window:
        arm.onElementApproved()
        assertTrue(arm.isArmed(60_999))
        assertFalse(arm.isArmed(61_000))
        arm.clear()
        assertFalse(arm.isArmed(2_000))
    }

    @Test
    fun displayGateRotateLockFailClosedForOtherApps() {
        val own = RawGlobalActionGate.OWN_PACKAGE
        assertTrue(ScreenDisplayGate.rotateAllowed(own, own, false))
        assertTrue(ScreenDisplayGate.lockAllowed(own, own, false))
        assertFalse(ScreenDisplayGate.rotateAllowed("com.termux", "com.termux", false))
        assertFalse(ScreenDisplayGate.lockAllowed("com.termux", "com.termux", false))
        assertTrue(ScreenDisplayGate.rotateAllowed("com.termux", "com.termux", true))
        assertTrue(ScreenDisplayGate.lockAllowed("com.termux", "com.termux", true))
        assertFalse(ScreenDisplayGate.rotateAllowed(null, "com.termux", true))
        assertFalse(ScreenDisplayGate.rotateAllowed("", "com.termux", true))
        assertFalse(ScreenDisplayGate.lockAllowed("com.termux", null, true))
        assertFalse(ScreenDisplayGate.lockAllowed("com.termux", own, true))
        assertFalse(ScreenDisplayGate.rotateAllowed(own, "com.termux", true))
    }

    @Test
    fun displayGateWakeNeedsOnlyConnectedService() {
        assertTrue(ScreenDisplayGate.wakeAllowed(true))
        assertFalse(ScreenDisplayGate.wakeAllowed(false))
    }

    @Test
    fun rotationParsingAcceptsKnownTokensOnly() {
        assertEquals(0, ScreenDisplayGate.parseRotation("portrait"))
        assertEquals(1, ScreenDisplayGate.parseRotation("landscape"))
        assertEquals(2, ScreenDisplayGate.parseRotation("reverse_portrait"))
        assertEquals(3, ScreenDisplayGate.parseRotation("reverse_landscape"))
        assertEquals(1, ScreenDisplayGate.parseRotation(" Landscape "))
        assertEquals(0, ScreenDisplayGate.parseRotation("0"))
        assertEquals(3, ScreenDisplayGate.parseRotation("reverse-landscape"))
        assertNull(ScreenDisplayGate.parseRotation(""))
        assertNull(ScreenDisplayGate.parseRotation("diagonal"))
        assertNull(ScreenDisplayGate.parseRotation("4"))
        assertNull(ScreenDisplayGate.parseRotation("landscape:extra"))
    }

    @Test
    fun elementApprovalDoesNotArmDisplayActions() {
        val arm = RawControlArmState()
        arm.onElementApproved()
        assertFalse(ScreenDisplayGate.rotateAllowed("com.termux", "com.termux", arm.isArmed(1_000)))
        assertFalse(ScreenDisplayGate.lockAllowed("com.termux", "com.termux", arm.isArmed(1_000)))
        arm.armByHuman(1_000, 60_000)
        assertTrue(ScreenDisplayGate.rotateAllowed("com.termux", "com.termux", arm.isArmed(2_000)))
        assertTrue(ScreenDisplayGate.lockAllowed("com.termux", "com.termux", arm.isArmed(2_000)))
    }

    @Test
    fun lifecycleClearDisarmsAlwaysArm() {
        val arm = RawControlArmState()
        arm.armByHuman(1_000, Long.MAX_VALUE / 2)
        assertTrue(arm.isArmed(999_999_999))
        RawControlLifecycle.onInterrupt(arm)
        assertFalse(arm.isArmed(2_000))
        assertFalse(RawGlobalActionGate.launchAllowed("com.termux", arm.isArmed(2_000)))
        assertFalse(RawGlobalActionGate.gestureAllowed("com.termux", "com.termux", arm.isArmed(2_000)))
        arm.armByHuman(3_000, Long.MAX_VALUE / 2)
        assertTrue(arm.isArmed(4_000))
        RawControlLifecycle.onEmergencyStop(arm)
        assertFalse(arm.isArmed(4_000))
        arm.armByHuman(5_000, Long.MAX_VALUE / 2)
        RawControlLifecycle.onDestroy(arm)
        assertFalse(arm.isArmed(6_000))
    }

    @Test
    fun stopVersusBeginRaceBothOrders() {
        // Order 1: stop wins before begin -> RELEASE, never execute.
        run {
            val gate = BridgeGenerationGate()
            val gen = gate.start()
            val claimReturned = CountDownLatch(1)
            var began: Boolean? = null
            val worker = Thread {
                claimReturned.await(5, TimeUnit.SECONDS)
                began = gate.tryBegin(gen)
            }
            worker.start()
            gate.stop()
            claimReturned.countDown()
            worker.join(5000)
            assertEquals(false, began)
            assertEquals(BridgeClaimDecision.Action.RELEASE,
                BridgeClaimDecision.afterClaim(began == true))
        }
        // Order 2: begin wins before stop -> started, execute+REPORT
        // even though stop lands while the action is in flight.
        run {
            val gate = BridgeGenerationGate()
            val gen = gate.start()
            val begun = CountDownLatch(1)
            val finish = CountDownLatch(1)
            var began: Boolean? = null
            var executed = false
            val worker = Thread {
                began = gate.tryBegin(gen)
                begun.countDown()
                finish.await(5, TimeUnit.SECONDS)
                if (began == true) executed = true
            }
            worker.start()
            assertTrue(begun.await(5, TimeUnit.SECONDS))
            gate.stop()
            finish.countDown()
            worker.join(5000)
            assertEquals(true, began)
            assertTrue("started command completes and reports", executed)
            assertEquals(BridgeClaimDecision.Action.REPORT,
                BridgeClaimDecision.afterExecute())
            // A second begin for the stopped generation is refused.
            assertFalse(gate.tryBegin(gen))
        }
    }

    @Test
    fun appManageGateFailClosed() {
        // Own package: never stop/uninstall, armed or not.
        assertFalse(AppManageGate.appMutateAllowed(
            RawGlobalActionGate.OWN_PACKAGE, true))
        // Other package: human arm required.
        assertFalse(AppManageGate.appMutateAllowed("com.termux", false))
        assertTrue(AppManageGate.appMutateAllowed("com.termux", true))
        // Malformed packages never pass, armed or not.
        for (bad in listOf("", "termux", "com..termux", "com.termux;rm",
                "com.termux/x", "-com.termux", "com.1termux")) {
            assertFalse(bad, AppManageGate.validPackage(bad))
            assertFalse(bad, AppManageGate.appMutateAllowed(bad, true))
        }
        assertTrue(AppManageGate.validPackage("com.example.app_2"))
        // Radios are device-global: arm required.
        assertFalse(AppManageGate.radioAllowed(false))
        assertTrue(AppManageGate.radioAllowed(true))
        // Toggle parsing: known tokens only.
        assertEquals(true, AppManageGate.parseToggle("on"))
        assertEquals(false, AppManageGate.parseToggle(" Off "))
        assertNull(AppManageGate.parseToggle(""))
        assertNull(AppManageGate.parseToggle("toggle"))
        assertNull(AppManageGate.parseToggle("on:off"))
    }

    @Test
    fun packageVisibilityApi30LauncherQueryScope() {
        // Review f321f6b2 round 3: Android 11+ (API 30+) filters
        // package queries. The manifest declares <queries> for
        // exactly MAIN/LAUNCHER; the runtime query must use the
        // same action/category (asserted against the platform
        // string values, not Intent constants, so a drift in
        // either place fails here or in the manifest test).
        assertEquals("android.intent.action.MAIN",
            AppManageGate.LAUNCHER_QUERY_ACTION)
        assertEquals("android.intent.category.LAUNCHER",
            AppManageGate.LAUNCHER_QUERY_CATEGORY)
        // List visibility: a third-party launcher app is found
        // through the declared query even when getPackageInfo
        // is filtered out -> counts as installed/visible.
        assertTrue(AppManageGate.packageVisible(
            directInfoFound = false, launcherQueryFound = true))
        // Target-package existence: direct hit counts too.
        assertTrue(AppManageGate.packageVisible(
            directInfoFound = true, launcherQueryFound = false))
        assertTrue(AppManageGate.packageVisible(
            directInfoFound = true, launcherQueryFound = true))
        // Neither signal: not installed / not visible, never
        // guessed true (stop/uninstall must reject, not act).
        assertFalse(AppManageGate.packageVisible(
            directInfoFound = false, launcherQueryFound = false))
    }

    @Test
    fun killBackgroundSemanticsNeverClaimsForceStop() {
        // Review f321f6b2 round 3: screen leg is kill_background
        // only; Hand app_force_stop is the force-stop path. The
        // names/outcome/semantics must keep that split explicit
        // so no caller can read one as the other.
        assertEquals("screen_app_kill_background",
            AppManageGate.KILL_BACKGROUND_ACTION)
        assertEquals("DONE_BACKGROUND_KILLED",
            AppManageGate.KILL_BACKGROUND_OUTCOME)
        assertEquals("kill_background_only_not_force_stop",
            AppManageGate.KILL_BACKGROUND_SEMANTICS)
        assertFalse(AppManageGate.KILL_BACKGROUND_ACTION
            .contains("force"))
        assertFalse(AppManageGate.KILL_BACKGROUND_OUTCOME
            .contains("FORCE"))
    }

    @Test
    fun radioToggleAcceptedButStateUnchangedIsPending() {
        // API returned true (request accepted) but the radio never
        // actually switched: must not report DONE.
        var now = 0L
        val outcome = RadioToggleVerifier.awaitState(
            target = true, timeoutMs = 1000, pollMs = 200,
            readState = { false },
            sleep = { now += it }, nowMs = { now })
        assertEquals(RadioToggleVerifier.PENDING, outcome)
    }

    @Test
    fun radioToggleDelayedStateChangeIsDone() {
        // State flips after a few polls: DONE only once read-back
        // equals the target.
        var now = 0L
        var reads = 0
        val outcome = RadioToggleVerifier.awaitState(
            target = true, timeoutMs = 5000, pollMs = 200,
            readState = { ++reads >= 4 },
            sleep = { now += it }, nowMs = { now })
        assertEquals(RadioToggleVerifier.DONE, outcome)
        assertEquals(4, reads)
    }

    @Test
    fun radioToggleTimeoutAndUnreadableStateIsPending() {
        // Unreadable state (null) until the deadline: PENDING, and
        // polling stops at the timeout instead of waiting forever.
        var now = 0L
        var reads = 0
        val outcome = RadioToggleVerifier.awaitState(
            target = false, timeoutMs = 600, pollMs = 200,
            readState = { reads++; null },
            sleep = { now += it }, nowMs = { now })
        assertEquals(RadioToggleVerifier.PENDING, outcome)
        assertEquals(600L, now)
        assertTrue(reads in 3..5)
    }

    // --- Always-on arm / emergency-stop hardening (20261229) ---

    private fun assertAllRawRejected(arm: RawControlArmState, nowMs: Long) {
        val armed = arm.isArmed(nowMs)
        assertFalse(armed)
        assertFalse(RawGlobalActionGate.gestureAllowed(
            "com.termux", "com.termux", armed))
        assertFalse(RawGlobalActionGate.launchAllowed("com.termux", armed))
        assertFalse(AppManageGate.appMutateAllowed("com.termux", armed))
        assertFalse(AppManageGate.radioAllowed(armed))
        assertFalse(ScreenDisplayGate.rotateAllowed(
            "com.termux", "com.termux", armed))
        assertFalse(ScreenDisplayGate.lockAllowed(
            "com.termux", "com.termux", armed))
    }

    @Test
    fun alwaysOnArmStaysArmedPastSixtySecondsUntilEmergencyStop() {
        val events = mutableListOf<Triple<String, String, String>>()
        val arm = RawControlArmState { a, d, o -> events.add(Triple(a, d, o)) }
        arm.armAlwaysOnByHuman(1_000)
        assertTrue(arm.isAlwaysOn())
        // Past the old 60s window, past a day: still armed.
        assertTrue(arm.isArmed(61_000))
        assertTrue(arm.isArmed(1_000 + 24 * 60 * 60 * 1000L))
        assertTrue(RawGlobalActionGate.gestureAllowed(
            "com.termux", "com.termux", arm.isArmed(61_000)))
        // Element approval neither clears nor re-audits the switch.
        arm.onElementApproved()
        assertTrue(arm.isArmed(62_000))
        assertEquals(1, events.size)
        // Emergency stop also disarms: every raw surface rejects.
        RawControlLifecycle.onEmergencyStop(arm)
        assertFalse(arm.isAlwaysOn())
        assertAllRawRejected(arm, 63_000)
        assertEquals(
            listOf(
                Triple("raw_control_arm", "human_always_on", "armed"),
                Triple("raw_control_disarm", "emergency_stop", "disarmed")),
            events)
    }

    @Test
    fun humanSwitchOffDisarmsImmediatelyWithAudit() {
        val events = mutableListOf<Triple<String, String, String>>()
        val arm = RawControlArmState { a, d, o -> events.add(Triple(a, d, o)) }
        arm.armAlwaysOnByHuman(1_000)
        assertTrue(arm.isAlwaysOn())
        // Element approval neither extends, clears, nor re-audits.
        arm.onElementApproved()
        assertTrue(arm.isArmed(2_000))
        assertEquals(1, events.size)
        // Switch OFF: direct clear, every raw surface rejects, and
        // the transition is audited exactly once.
        arm.disarmByHumanSwitch()
        assertFalse(arm.isAlwaysOn())
        assertAllRawRejected(arm, 3_000)
        assertEquals(
            listOf(
                Triple("raw_control_arm", "human_always_on", "armed"),
                Triple("raw_control_disarm", "human_switch_off",
                    "disarmed")),
            events)
        // OFF again while disarmed: no-op, no extra audit; element
        // approval cannot resurrect the arm.
        arm.disarmByHumanSwitch()
        arm.onElementApproved()
        assertAllRawRejected(arm, 4_000)
        assertEquals(2, events.size)
        // Re-ON after OFF works and emergency stop still disarms.
        arm.armAlwaysOnByHuman(5_000)
        assertTrue(arm.isArmed(6_000))
        RawControlLifecycle.onEmergencyStop(arm)
        assertAllRawRejected(arm, 7_000)
    }

    @Test
    fun finiteArmExpiresAutomaticallyWithSingleAudit() {
        val events = mutableListOf<Triple<String, String, String>>()
        val arm = RawControlArmState { a, d, o -> events.add(Triple(a, d, o)) }
        arm.armByHuman(1_000, 60_000)
        assertFalse(arm.isAlwaysOn())
        assertTrue(arm.isArmed(60_999))
        // Timeout: auto-disarm, all raw surfaces reject afterwards.
        assertAllRawRejected(arm, 61_000)
        // Repeated polls must not re-audit the expiry transition.
        assertFalse(arm.isArmed(62_000))
        assertFalse(arm.isArmed(63_000))
        assertEquals(
            listOf(
                Triple("raw_control_arm", "human", "armed_ttl_ms=60000"),
                Triple("raw_control_disarm", "expired", "disarmed")),
            events)
    }

    @Test
    fun freshStateAndServiceReconnectLeaveNoArmResidual() {
        // Process death / fresh instance: in-memory state starts
        // disarmed, element approval cannot resurrect an arm.
        val fresh = RawControlArmState()
        fresh.onElementApproved()
        assertAllRawRejected(fresh, 1_000)
        // Same-process service reconnect clears a live always-on arm.
        val events = mutableListOf<Triple<String, String, String>>()
        val arm = RawControlArmState { a, d, o -> events.add(Triple(a, d, o)) }
        arm.armAlwaysOnByHuman(1_000)
        assertTrue(arm.isArmed(2_000))
        RawControlLifecycle.onServiceConnected(arm)
        assertAllRawRejected(arm, 3_000)
        assertEquals(
            Triple("raw_control_disarm", "service_connected", "disarmed"),
            events.last())
        // Clearing an already-disarmed state audits nothing.
        val before = events.size
        RawControlLifecycle.onEmergencyStop(arm)
        RawControlLifecycle.onInterrupt(arm)
        RawControlLifecycle.onDestroy(arm)
        assertEquals(before, events.size)
    }

    @Test
    fun interruptAndDestroyDisarmWithAuditReason() {
        val events = mutableListOf<Triple<String, String, String>>()
        val arm = RawControlArmState { a, d, o -> events.add(Triple(a, d, o)) }
        arm.armAlwaysOnByHuman(1_000)
        RawControlLifecycle.onInterrupt(arm)
        assertAllRawRejected(arm, 2_000)
        arm.armByHuman(3_000, 60_000)
        RawControlLifecycle.onDestroy(arm)
        assertAllRawRejected(arm, 4_000)
        assertEquals(
            listOf("interrupt", "destroy"),
            events.filter { it.first == "raw_control_disarm" }
                .map { it.second })
    }

    // --- Service-entry wiring (review round 3): tests drive the
    // exact RawControlServiceEntry the service delegates to, with
    // a fake clock, not only the RawControlArmState helper. ---

    @Test
    fun serviceEntrySwitchOnStaysArmedPastSixtySecondsOffAuditsOnce() {
        var now = 1_000L
        val events = mutableListOf<Triple<String, String, String>>()
        val arm = RawControlArmState { a, d, o -> events.add(Triple(a, d, o)) }
        val entry = RawControlServiceEntry(arm) { now }
        // Switch ON (service armRawControlAlwaysOnByHuman path).
        entry.armAlwaysOnByHuman()
        assertTrue(entry.isAlwaysOn())
        assertTrue(entry.isArmed())
        // Past the old 60s window and past a day: still armed.
        now = 61_000L
        assertTrue(entry.isArmed())
        now = 1_000L + 24 * 60 * 60 * 1000L
        assertTrue(entry.isArmed())
        assertEquals(1, events.size)
        // Switch OFF (service disarm...ByHumanSwitch path):
        // immediate disarm, every raw surface rejects.
        entry.disarmByHumanSwitch()
        assertFalse(entry.isAlwaysOn())
        assertFalse(entry.isArmed())
        assertAllRawRejected(arm, now)
        assertEquals(
            listOf(
                Triple("raw_control_arm", "human_always_on", "armed"),
                Triple("raw_control_disarm", "human_switch_off",
                    "disarmed")),
            events)
        // OFF again while disarmed: no extra audit.
        entry.disarmByHumanSwitch()
        assertEquals(2, events.size)
    }

    @Test
    fun serviceEntryFiniteLegacyExpiresAndReconnectClearsAlwaysOn() {
        var now = 1_000L
        val events = mutableListOf<Triple<String, String, String>>()
        val arm = RawControlArmState { a, d, o -> events.add(Triple(a, d, o)) }
        val entry = RawControlServiceEntry(arm) { now }
        // Legacy finite entry keeps 60s TTL semantics, never
        // always-on: armed inside the window, expired at 60s.
        assertEquals(60_000L, RawControlServiceEntry.FINITE_ARM_TTL_MS)
        entry.armFiniteByHuman()
        assertFalse(entry.isAlwaysOn())
        now = 60_999L
        assertTrue(entry.isArmed())
        now = 61_000L
        assertFalse(entry.isArmed())
        assertAllRawRejected(arm, now)
        // Always-on, then the exact entry call the service
        // onServiceConnected override makes (same-process
        // reconnect): arm cleared, audited once, no residual.
        now = 62_000L
        entry.armAlwaysOnByHuman()
        assertTrue(entry.isArmed())
        entry.onServiceConnected()
        assertFalse(entry.isAlwaysOn())
        assertFalse(entry.isArmed())
        assertAllRawRejected(arm, now)
        assertEquals(
            Triple("raw_control_disarm", "service_connected", "disarmed"),
            events.last())
        val before = events.size
        entry.onServiceConnected()
        assertEquals(before, events.size)
    }
}
