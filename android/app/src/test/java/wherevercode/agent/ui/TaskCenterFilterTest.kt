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
        assertTrue(TaskCenterFilter.ALL.matchesPlatform("queued"))
        assertTrue(TaskCenterFilter.QUEUE.matchesPlatform("claimed"))
        assertTrue(TaskCenterFilter.QUEUE.matchesPlatform("in_progress"))
        assertFalse(TaskCenterFilter.QUEUE.matchesPlatform("approved"))
        assertFalse(TaskCenterFilter.HISTORY.matchesPlatform("approved"))
        assertTrue(TaskCenterFilter.PENDING_APPROVAL.matchesPlatform("approved"))
        assertTrue(TaskCenterFilter.HISTORY.matchesPlatform("done"))
        assertTrue(TaskCenterFilter.PENDING_APPROVAL.matchesPlatform("needs_decision"))
        assertTrue(TaskCenterFilter.PENDING_APPROVAL.matchesPlatform("reviewing"))
        assertFalse(TaskCenterFilter.PENDING_APPROVAL.matchesPlatform("queued"))
    }

    @Test
    fun staleLabelMarksOldQueuedReviewingApprovedOnly() {
        val now = 1_800_000_000L
        val old = now - 3 * 86400
        assertTrue(TaskCenterFilter.isStalePlatform("queued", old, now))
        assertTrue(TaskCenterFilter.isStalePlatform("reviewing", old, now))
        assertTrue(TaskCenterFilter.isStalePlatform("approved", old, now))
        assertFalse(TaskCenterFilter.isStalePlatform("claimed", old, now))
        assertFalse(TaskCenterFilter.isStalePlatform("queued", now - 3600, now))
        assertFalse(TaskCenterFilter.isStalePlatform("queued", 0, now))
        org.junit.Assert.assertEquals("陈旧 3天", TaskCenterFilter.staleLabel("queued", old, now))
        org.junit.Assert.assertEquals("待合 · 陈旧 3天", TaskCenterFilter.staleLabel("approved", old, now))
        // approved 待合始终可见：新近、无时间戳也标待合，不等超 24h。
        org.junit.Assert.assertEquals("待合", TaskCenterFilter.staleLabel("approved", now - 3600, now))
        org.junit.Assert.assertEquals("待合", TaskCenterFilter.staleLabel("approved", 0, now))
        org.junit.Assert.assertNull(TaskCenterFilter.staleLabel("queued", now - 3600, now))
        org.junit.Assert.assertNull(TaskCenterFilter.staleLabel("completed", old, now))
    }
}
