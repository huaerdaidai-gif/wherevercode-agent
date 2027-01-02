package wherevercode.agent.core.screenleg

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Integration tests for the ScreenLegHost Rust hand gate state
 * machine: a blocked verdict must never invoke legacy dispatch
 * (counted here), dangerous actions fail closed without a
 * trusted in-app human confirmation, and caller args booleans
 * are never confirmation.
 */
class ScreenLegHandGateTest {
    private var legacyCalls = 0
    private val legacy: () -> JSONObject = {
        legacyCalls++
        JSONObject().put("outcome", "LEGACY_RAN")
    }

    @Before
    fun setUp() {
        legacyCalls = 0
        ScreenHandConfirmation.clear()
    }

    @After
    fun tearDown() {
        ScreenHandConfirmation.clear()
    }

    @Test
    fun needsConfirmationNeverReachesLegacy() {
        var seenTrusted: Boolean? = null
        val out = ScreenLegHost.gatedHandle(
            action = "screen_app_uninstall",
            packageName = "com.example.app",
            nowMs = 1_000L,
            verdictProvider = { trusted ->
                seenTrusted = trusted
                "needs_confirmation"
            },
            legacy = legacy,
        )
        assertEquals("screen_hand_needs_confirmation",
            out.optString("error"))
        assertTrue(out.optBoolean("needs_confirmation"))
        assertTrue(out.optLong("confirmation_id") > 0L)
        // No trusted approval existed, so the judge was told
        // userConfirmed=false regardless of any args boolean.
        assertEquals(false, seenTrusted)
        assertEquals(0, legacyCalls)
    }

    @Test
    fun uninitialisedAndThrowingJudgeFailClosedForDangerous() {
        val nullOut = ScreenLegHost.gatedHandle(
            "screen_app_uninstall", "com.example.app", 1_000L,
            verdictProvider = { null }, legacy = legacy)
        assertEquals("screen_hand_gate_unavailable",
            nullOut.optString("error"))
        val throwOut = ScreenLegHost.gatedHandle(
            "screen_app_clear_cache", "com.example.app", 1_000L,
            verdictProvider = { throw IllegalStateException("boom") },
            legacy = legacy)
        assertEquals("screen_hand_gate_unavailable",
            throwOut.optString("error"))
        val unknownOut = ScreenLegHost.gatedHandle(
            "screen_app_uninstall", "com.example.app", 1_000L,
            verdictProvider = { "surprise" }, legacy = legacy)
        assertEquals("screen_hand_gate_unavailable",
            unknownOut.optString("error"))
        assertEquals(0, legacyCalls)
        // Non-dangerous compat fallback still runs legacy.
        val okOut = ScreenLegHost.gatedHandle(
            "screen_click", "com.example.app", 1_000L,
            verdictProvider = { null }, legacy = legacy)
        assertEquals("LEGACY_RAN", okOut.optString("outcome"))
        assertEquals(1, legacyCalls)
    }

    @Test
    fun emergencyStopDeniedBlocksAndResetAllowsRetry() {
        var verdict = "denied:EmergencyStop"
        val blocked = ScreenLegHost.gatedHandle(
            "screen_app_uninstall", "com.example.app", 1_000L,
            verdictProvider = { verdict }, legacy = legacy)
        assertEquals("screen_hand_denied", blocked.optString("error"))
        assertEquals(0, legacyCalls)
        // Reset clears confirmations; a fresh confirmation cycle
        // is required before the dangerous retry may run.
        ScreenHandConfirmation.clear()
        verdict = "needs_confirmation"
        val pending = ScreenLegHost.gatedHandle(
            "screen_app_uninstall", "com.example.app", 2_000L,
            verdictProvider = { verdict }, legacy = legacy)
        assertEquals("screen_hand_needs_confirmation",
            pending.optString("error"))
        assertEquals(0, legacyCalls)
    }

    @Test
    fun trustedConfirmationRetryRunsLegacyExactlyOnce() {
        var verdict = "needs_confirmation"
        val first = ScreenLegHost.gatedHandle(
            "screen_app_uninstall", "com.example.app", 1_000L,
            verdictProvider = { trusted ->
                if (trusted) "executed:validated" else verdict
            },
            legacy = legacy)
        val id = first.optLong("confirmation_id")
        assertEquals(0, legacyCalls)
        // Wrong id cannot approve; exact id approved in-app can.
        assertFalse(ScreenHandConfirmation.approve(id + 99, 1_500L))
        assertTrue(ScreenHandConfirmation.approve(id, 1_500L))
        val retry = ScreenLegHost.gatedHandle(
            "screen_app_uninstall", "com.example.app", 2_000L,
            verdictProvider = { trusted ->
                if (trusted) "executed:validated" else verdict
            },
            legacy = legacy)
        assertEquals("LEGACY_RAN", retry.optString("outcome"))
        assertEquals(1, legacyCalls)
        // Approval is one-time: the next attempt blocks again.
        val again = ScreenLegHost.gatedHandle(
            "screen_app_uninstall", "com.example.app", 3_000L,
            verdictProvider = { trusted ->
                if (trusted) "executed:validated" else verdict
            },
            legacy = legacy)
        assertEquals("screen_hand_needs_confirmation",
            again.optString("error"))
        assertEquals(1, legacyCalls)
    }

    @Test
    fun executedWithoutTrustedConfirmationStillBlocks() {
        val out = ScreenLegHost.gatedHandle(
            "screen_app_uninstall", "com.example.app", 1_000L,
            verdictProvider = { "executed:validated" },
            legacy = legacy)
        assertEquals("screen_hand_needs_confirmation",
            out.optString("error"))
        assertEquals(0, legacyCalls)
    }

    @Test
    fun expiredConfirmationDoesNotApprove() {
        val first = ScreenLegHost.gatedHandle(
            "screen_app_uninstall", "com.example.app", 1_000L,
            verdictProvider = { "needs_confirmation" },
            legacy = legacy)
        val id = first.optLong("confirmation_id")
        // Pending TTL is 60s; approving after expiry fails.
        assertFalse(ScreenHandConfirmation.approve(id, 1_000L + 60_001L))
        assertEquals(0, legacyCalls)
    }

    @Test
    fun concurrentRetryClaimsApprovalExactlyOnce() {
        val first = ScreenLegHost.gatedHandle(
            "screen_app_uninstall", "com.example.app", 1_000L,
            verdictProvider = { "needs_confirmation" },
            legacy = legacy)
        val id = first.optLong("confirmation_id")
        assertTrue(ScreenHandConfirmation.approve(id, 1_500L))
        // Two threads race the same one-time approval: the
        // atomic claim lets at most one reach legacy; the
        // loser must block as needs_confirmation.
        val legacyCount = AtomicInteger(0)
        val outcomes = ConcurrentLinkedQueue<String>()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        repeat(2) {
            pool.submit {
                start.await()
                val out = ScreenLegHost.gatedHandle(
                    "screen_app_uninstall", "com.example.app",
                    2_000L,
                    verdictProvider = { trusted ->
                        if (trusted) "executed:validated"
                        else "needs_confirmation"
                    },
                    legacy = {
                        legacyCount.incrementAndGet()
                        JSONObject().put("outcome", "LEGACY_RAN")
                    })
                outcomes.add(
                    out.optString("outcome").ifBlank {
                        out.optString("error") })
            }
        }
        start.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS))
        assertEquals(1, legacyCount.get())
        assertEquals(
            listOf("LEGACY_RAN", "screen_hand_needs_confirmation"),
            outcomes.sorted())
    }

    @Test
    fun deniedVerdictSpendsClaimedApproval() {
        val first = ScreenLegHost.gatedHandle(
            "screen_app_uninstall", "com.example.app", 1_000L,
            verdictProvider = { "needs_confirmation" },
            legacy = legacy)
        val id = first.optLong("confirmation_id")
        assertTrue(ScreenHandConfirmation.approve(id, 1_500L))
        val denied = ScreenLegHost.gatedHandle(
            "screen_app_uninstall", "com.example.app", 2_000L,
            verdictProvider = { "denied:EmergencyStop" },
            legacy = legacy)
        assertEquals("screen_hand_denied",
            denied.optString("error"))
        // Claim was consumed before the verdict: no replay.
        val retry = ScreenLegHost.gatedHandle(
            "screen_app_uninstall", "com.example.app", 3_000L,
            verdictProvider = { trusted ->
                if (trusted) "executed:validated"
                else "needs_confirmation"
            },
            legacy = legacy)
        assertEquals("screen_hand_needs_confirmation",
            retry.optString("error"))
        assertEquals(0, legacyCalls)
    }

    @Test
    fun exemptStopAndStatusBypassGate() {
        var providerCalls = 0
        for (action in listOf("screen_stop", "screen_reset",
            "screen_status")) {
            val out = ScreenLegHost.gatedHandle(
                action, "wherevercode.agent", 1_000L,
                verdictProvider = {
                    providerCalls++
                    "denied:EmergencyStop"
                },
                legacy = legacy)
            assertEquals("LEGACY_RAN", out.optString("outcome"))
        }
        assertEquals(0, providerCalls)
        assertEquals(3, legacyCalls)
    }
}
