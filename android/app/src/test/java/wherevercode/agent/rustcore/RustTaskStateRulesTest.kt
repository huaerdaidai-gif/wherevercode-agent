package wherevercode.agent.rustcore

import com.wherevercode.bindings.TaskKind
import com.wherevercode.bindings.TaskState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import wherevercode.agent.ui.TaskCenterFilter

/**
 * Pins the Android -> Rust task-state wiring mapping without loading
 * libwc_bindings.so: a fake judge stands in for CoreHandle with the
 * wc-task-core contract (canonical names, terminal set, claim row).
 * The real handle path is compile-checked by Android CI and covered
 * on the Rust side by wc-bindings tests; on-device loading is NOT_RUN.
 */
class RustTaskStateRulesTest {

    /** Faithful stand-in for the core contract, not production logic. */
    private class FakeCoreJudge : RustTaskJudge {
        override fun parse(name: String): TaskState? = when (name) {
            "queued" -> TaskState.QUEUED
            "claimed" -> TaskState.CLAIMED
            "reviewing" -> TaskState.REVIEWING
            "approved" -> TaskState.APPROVED
            "needs_decision" -> TaskState.NEEDS_DECISION
            "done" -> TaskState.DONE
            "cancelled" -> TaskState.CANCELLED
            else -> null
        }

        override fun isTerminal(state: TaskState): Boolean =
            state in setOf(TaskState.APPROVED, TaskState.DONE, TaskState.CANCELLED)

        override fun validate(kind: TaskKind, from: TaskState?, action: String): TaskState? =
            if (action == "claim_task" && from == TaskState.QUEUED) TaskState.CLAIMED else null
    }

    @After
    fun resetJudge() {
        RustTaskStateRules.judgeOverride = null
    }

    @Test
    fun coreStatesClassifyThroughRustVerdict() {
        RustTaskStateRules.judgeOverride = FakeCoreJudge()
        assertEquals(RustTaskBucket.QUEUE, RustTaskStateRules.classifyPlatform("queued"))
        assertEquals(RustTaskBucket.QUEUE, RustTaskStateRules.classifyPlatform("claimed"))
        assertEquals(
            RustTaskBucket.PENDING_APPROVAL,
            RustTaskStateRules.classifyPlatform("reviewing"),
        )
        assertEquals(
            RustTaskBucket.PENDING_APPROVAL,
            RustTaskStateRules.classifyPlatform("needs_decision"),
        )
        // approved is terminal in the core but pending-merge in the shell.
        assertEquals(
            RustTaskBucket.PENDING_APPROVAL,
            RustTaskStateRules.classifyPlatform("approved"),
        )
        assertEquals(RustTaskBucket.HISTORY, RustTaskStateRules.classifyPlatform("done"))
        assertEquals(RustTaskBucket.HISTORY, RustTaskStateRules.classifyPlatform("cancelled"))
        // The real task-center path consumes the Rust verdict.
        assertTrue(TaskCenterFilter.QUEUE.matchesPlatform("claimed"))
        assertFalse(TaskCenterFilter.QUEUE.matchesPlatform("approved"))
        assertTrue(TaskCenterFilter.PENDING_APPROVAL.matchesPlatform("approved"))
        assertTrue(TaskCenterFilter.HISTORY.matchesPlatform("done"))
        assertFalse(TaskCenterFilter.HISTORY.matchesPlatform("approved"))
    }

    @Test
    fun staleEligibilityComesFromCoreVerdict() {
        RustTaskStateRules.judgeOverride = FakeCoreJudge()
        assertEquals(true, RustTaskStateRules.staleEligible("queued"))
        assertEquals(true, RustTaskStateRules.staleEligible("reviewing"))
        assertEquals(true, RustTaskStateRules.staleEligible("needs_decision"))
        assertEquals(true, RustTaskStateRules.staleEligible("approved"))
        assertEquals(false, RustTaskStateRules.staleEligible("claimed"))
        assertEquals(false, RustTaskStateRules.staleEligible("done"))
        assertEquals(false, RustTaskStateRules.staleEligible("cancelled"))
        val now = 1_800_000_000L
        val old = now - 3 * 86400
        assertTrue(TaskCenterFilter.isStalePlatform("needs_decision", old, now))
        assertFalse(TaskCenterFilter.isStalePlatform("claimed", old, now))
    }

    @Test
    fun duplicateClaimIsAConflictNotASecondClaim() {
        RustTaskStateRules.judgeOverride = FakeCoreJudge()
        assertTrue(RustTaskStateRules.canClaim("queued"))
        // Already claimed: plain claim_task is illegal in the core table.
        assertFalse(RustTaskStateRules.canClaim("claimed"))
        assertFalse(RustTaskStateRules.canClaim("reviewing"))
        assertFalse(RustTaskStateRules.canClaim("done"))
        // The tri-state verdict the production claim paths consume:
        // true/false is a core verdict, null is no verdict (legacy
        // shell states fall back to the caller's legacy set).
        assertEquals(true, RustTaskStateRules.canClaimVerdict("queued"))
        assertEquals(false, RustTaskStateRules.canClaimVerdict("claimed"))
        assertEquals(false, RustTaskStateRules.canClaimVerdict("reviewing"))
        assertNull(RustTaskStateRules.canClaimVerdict("rework"))
        assertNull(RustTaskStateRules.canClaimVerdict("requeued"))
        assertNull(RustTaskStateRules.canClaimVerdict("bogus"))
    }

    @Test
    fun invalidAndLegacyStatusesFallBackToLegacySets() {
        RustTaskStateRules.judgeOverride = FakeCoreJudge()
        for (status in listOf("", "QUEUED", " queued", "working", "in_progress", "blocked", "completed", "failed", "bogus")) {
            assertNull("no core verdict for '$status'", RustTaskStateRules.classifyPlatform(status))
            assertNull(RustTaskStateRules.staleEligible(status))
            assertFalse(RustTaskStateRules.canClaim(status))
        }
        // Legacy path still decides those statuses exactly as before.
        assertTrue(TaskCenterFilter.QUEUE.matchesPlatform("in_progress"))
        assertTrue(TaskCenterFilter.PENDING_APPROVAL.matchesPlatform("blocked"))
        assertTrue(TaskCenterFilter.HISTORY.matchesPlatform("completed"))
        assertFalse(TaskCenterFilter.QUEUE.matchesPlatform("bogus"))
    }

    @Test
    fun nativeLoadFailureFallsBackInsteadOfCrashing() {
        RustTaskStateRules.judgeOverride = object : RustTaskJudge {
            override fun parse(name: String): TaskState? =
                throw UnsatisfiedLinkError("libwc_bindings.so not found")

            override fun isTerminal(state: TaskState): Boolean =
                throw UnsatisfiedLinkError("libwc_bindings.so not found")

            override fun validate(kind: TaskKind, from: TaskState?, action: String): TaskState? =
                throw UnsatisfiedLinkError("libwc_bindings.so not found")
        }
        assertNull(RustTaskStateRules.classifyPlatform("queued"))
        assertNull(RustTaskStateRules.staleEligible("queued"))
        assertFalse(RustTaskStateRules.canClaim("queued"))
        // No verdict, so production claim paths fall back to legacy.
        assertNull(RustTaskStateRules.canClaimVerdict("queued"))
        // Task center keeps working on the legacy sets.
        assertTrue(TaskCenterFilter.QUEUE.matchesPlatform("queued"))
        assertTrue(TaskCenterFilter.PENDING_APPROVAL.matchesPlatform("approved"))
    }

    @Test
    fun contradictoryTerminalFlagIsNoVerdict() {
        RustTaskStateRules.judgeOverride = object : RustTaskJudge {
            override fun parse(name: String): TaskState? = TaskState.DONE
            override fun isTerminal(state: TaskState): Boolean = false
            override fun validate(kind: TaskKind, from: TaskState?, action: String): TaskState? = null
        }
        assertNull(RustTaskStateRules.classifyPlatform("done"))
    }
}
