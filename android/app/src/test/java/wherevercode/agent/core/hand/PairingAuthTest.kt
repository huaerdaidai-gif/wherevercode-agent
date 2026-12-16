package wherevercode.agent.core.hand

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingAuthTest {
    private class MemoryStore : PairingRateLimiter.Store {
        var value: String? = null
        override fun load(): String? = value
        override fun save(value: String) {
            this.value = value
        }
    }

    @Test
    fun codeIsSixDigitsAndWellFormedCheck() {
        repeat(50) {
            val code = PairingAuth.generateCode()
            assertEquals(6, code.length)
            assertTrue(PairingAuth.isWellFormed(code))
        }
        assertTrue(!PairingAuth.isWellFormed("12345"))
        assertTrue(!PairingAuth.isWellFormed("12345a"))
    }

    @Test
    fun creationLimitedToTenPerHourPerOwner() {
        var now = 1_000_000L
        val limiter = PairingRateLimiter(MemoryStore()) { now }
        repeat(PairingAuth.MAX_CHALLENGES_PER_HOUR) {
            assertTrue(limiter.tryCreateChallenge("owner").allowed)
        }
        val denied = limiter.tryCreateChallenge("owner")
        assertTrue(!denied.allowed)
        assertTrue(denied.retryAfterMs > 0)
        // A different owner has its own quota.
        assertTrue(limiter.tryCreateChallenge("other").allowed)
        // After the window slides past, creation is allowed again.
        now += 60 * 60 * 1000L + 1
        assertTrue(limiter.tryCreateChallenge("owner").allowed)
    }

    @Test
    fun fiveFailuresVoidChallengeAndStartCooldownPersistedAcrossRestart() {
        var now = 2_000_000L
        val store = MemoryStore()
        val manager = PairingChallengeManager(PairingRateLimiter(store) { now }, { now })
        val issued = manager.issue("owner") as PairingIssueResult.Issued
        val wrong = if (issued.challenge.code == "000000") "111111" else "000000"
        repeat(PairingAuth.MAX_FAILURES_PER_CHALLENGE - 1) {
            val result = manager.verify("owner", wrong, "device-1", "10.0.0.1")
            assertTrue(result is PairingVerifyResult.Rejected)
            assertEquals("code_wrong", (result as PairingVerifyResult.Rejected).reason)
        }
        val fifth = manager.verify("owner", wrong, "device-1", "10.0.0.1")
        assertTrue(fifth is PairingVerifyResult.Rejected)
        assertEquals("challenge_voided", (fifth as PairingVerifyResult.Rejected).reason)

        // Even the correct code is refused during cooldown, and a fresh
        // challenge does not reset the cooldown.
        val reissued = manager.issue("owner") as PairingIssueResult.Issued
        val duringCooldown = manager.verify("owner", reissued.challenge.code, "device-1", "10.0.0.1")
        assertTrue(duringCooldown is PairingVerifyResult.Rejected)
        assertEquals("pairing_cooldown", (duringCooldown as PairingVerifyResult.Rejected).reason)

        // Cooldown survives a restart (state restored from the store).
        val restarted = PairingRateLimiter(store) { now }
        assertTrue(!restarted.cooldownDecision("device-1", "10.0.0.1").allowed)
        // A different device+address pair is not cooled down.
        assertTrue(restarted.cooldownDecision("device-2", "10.0.0.1").allowed)

        now += PairingAuth.COOLDOWN_MS + 1
        assertTrue(restarted.cooldownDecision("device-1", "10.0.0.1").allowed)
    }

    @Test
    fun correctCodeApprovesOnceAndExpiredCodeRejected() {
        var now = 3_000_000L
        val manager = PairingChallengeManager(PairingRateLimiter(MemoryStore()) { now }, { now })
        val issued = manager.issue("owner") as PairingIssueResult.Issued
        assertEquals(
            PairingVerifyResult.Approved,
            manager.verify("owner", issued.challenge.code, "device-1", "10.0.0.1"),
        )
        // One-time: the same code cannot be used again.
        val again = manager.verify("owner", issued.challenge.code, "device-1", "10.0.0.1")
        assertTrue(again is PairingVerifyResult.Rejected)

        val second = manager.issue("owner") as PairingIssueResult.Issued
        now += PairingAuth.CODE_TTL_MS + 1
        val expired = manager.verify("owner", second.challenge.code, "device-1", "10.0.0.1")
        assertTrue(expired is PairingVerifyResult.Rejected)
        assertEquals("challenge_expired", (expired as PairingVerifyResult.Rejected).reason)
    }

    @Test
    fun newChallengeReplacesOldCode() {
        var now = 4_000_000L
        val manager = PairingChallengeManager(PairingRateLimiter(MemoryStore()) { now }, { now })
        val first = manager.issue("owner") as PairingIssueResult.Issued
        var second = manager.issue("owner") as PairingIssueResult.Issued
        // Regenerate until codes differ (collision chance is tiny but real).
        var guard = 0
        while (second.challenge.code == first.challenge.code && guard++ < 20) {
            second = manager.issue("owner") as PairingIssueResult.Issued
        }
        val oldCode = manager.verify("owner", first.challenge.code, "device-1", "10.0.0.1")
        assertTrue(oldCode is PairingVerifyResult.Rejected)
        assertEquals(
            PairingVerifyResult.Approved,
            manager.verify("owner", second.challenge.code, "device-1", "10.0.0.1"),
        )
    }
}
