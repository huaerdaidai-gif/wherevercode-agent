package wherevercode.agent.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskCenterFilterTest {
    @Test
    fun localFiltersMatchIosContract() {
        assertTrue(TaskCenterFilter.QUEUE.matchesLocal("queued"))
        assertTrue(TaskCenterFilter.QUEUE.matchesLocal("working"))
        assertFalse(TaskCenterFilter.QUEUE.matchesLocal("completed"))
        assertTrue(TaskCenterFilter.PENDING_APPROVAL.matchesLocal("review"))
        assertTrue(TaskCenterFilter.PENDING_APPROVAL.matchesLocal("blocked"))
        assertTrue(TaskCenterFilter.HISTORY.matchesLocal("completed"))
        assertTrue(TaskCenterFilter.HISTORY.matchesLocal("cancelled"))
    }

    @Test
    fun platformFiltersMatchIosContract() {
        assertTrue(TaskCenterFilter.QUEUE.matchesPlatform("claimed"))
        assertTrue(TaskCenterFilter.HISTORY.matchesPlatform("approved"))
        assertTrue(TaskCenterFilter.PENDING_APPROVAL.matchesPlatform("needs_decision"))
        assertTrue(TaskCenterFilter.PENDING_APPROVAL.matchesPlatform("reviewing"))
        assertFalse(TaskCenterFilter.PENDING_APPROVAL.matchesPlatform("queued"))
        assertFalse(TaskCenterFilter.PENDING_APPROVAL.matchesPlatform("approved"))
    }
}
