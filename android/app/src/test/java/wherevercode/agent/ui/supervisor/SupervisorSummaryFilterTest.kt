package wherevercode.agent.ui.supervisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SupervisorSummaryFilterTest {

    @Test
    fun `summary items map bidirectionally to filters and preserve four filter chips`() {
        assertEquals(
            listOf(
                SupervisorFilter.ALL,
                SupervisorFilter.ABNORMAL,
                SupervisorFilter.WORKING,
                SupervisorFilter.WAITING,
            ),
            SupervisorFilter.chipFilters,
        )

        assertEquals(SupervisorFilter.ALL, SupervisorSummaryItem.TOTAL_SEATS.targetFilter)
        assertEquals(SupervisorFilter.WORKING, SupervisorSummaryItem.WORKING.targetFilter)
        assertEquals(SupervisorFilter.REVIEWING, SupervisorSummaryItem.REVIEWING.targetFilter)
        assertEquals(SupervisorFilter.NEEDS_DECISION, SupervisorSummaryItem.NEEDS_DECISION.targetFilter)
        assertEquals(SupervisorFilter.WAITING, SupervisorSummaryItem.QUEUED.targetFilter)
        assertEquals(SupervisorFilter.ABNORMAL, SupervisorSummaryItem.STALLED.targetFilter)

        // Filter chip selection syncs summary row highlight.
        assertEquals(SupervisorSummaryItem.TOTAL_SEATS, SupervisorSummaryItem.forFilter(SupervisorFilter.ALL))
        assertEquals(SupervisorSummaryItem.STALLED, SupervisorSummaryItem.forFilter(SupervisorFilter.ABNORMAL))
        assertEquals(SupervisorSummaryItem.WORKING, SupervisorSummaryItem.forFilter(SupervisorFilter.WORKING))
        assertEquals(SupervisorSummaryItem.QUEUED, SupervisorSummaryItem.forFilter(SupervisorFilter.WAITING))
        assertEquals(SupervisorSummaryItem.REVIEWING, SupervisorSummaryItem.forFilter(SupervisorFilter.REVIEWING))
        assertEquals(SupervisorSummaryItem.NEEDS_DECISION, SupervisorSummaryItem.forFilter(SupervisorFilter.NEEDS_DECISION))

        SupervisorSummaryItem.values().forEach { item ->
            assertTrue(item.isSelected(item.targetFilter))
            SupervisorSummaryItem.values().filter { it != item }.forEach { other ->
                assertFalse(other.isSelected(item.targetFilter))
            }
        }
    }

    @Test
    fun `filters seats by summary mapping including reviewing and needs_decision`() {
        val now = 2_000.0
        val working = seat(id = "s-working", name = "Working", status = "claimed", lastProgressAt = 1_950.0, leaseExpiresAt = 3_000.0)
        val leaseExpiring = seat(id = "s-lease", name = "Lease", status = "claimed", lastProgressAt = 1_950.0, leaseExpiresAt = 2_200.0)
        val stalled = seat(id = "s-stalled", name = "Stalled", status = "claimed", lastProgressAt = 500.0, leaseExpiresAt = 3_000.0)
        val reviewing = seat(id = "s-review", name = "Review", status = "reviewing", lastProgressAt = 1_950.0, leaseExpiresAt = 3_000.0)
        val stalledReviewing = seat(id = "s-stalled-review", name = "StalledReview", status = "reviewing", lastProgressAt = 500.0, leaseExpiresAt = 3_000.0)
        val needsDecision = seat(id = "s-decision", name = "Decision", status = "needs_decision", lastProgressAt = 1_950.0, leaseExpiresAt = 3_000.0)
        val queued = seat(id = "s-queued", name = "Queued", status = null, queuedCount = 2)
        val idle = seat(id = "s-idle", name = "Idle", status = null, queuedCount = 0)
        val allSeats = listOf(working, leaseExpiring, stalled, reviewing, stalledReviewing, needsDecision, queued, idle)

        // 总席位 -> 全部
        assertEquals(8, filterSeatsForBoard(allSeats, SupervisorSummaryItem.TOTAL_SEATS.targetFilter, now).size)

        // 执行中 -> 执行中筛选（含租约将尽）
        assertEquals(
            setOf("s-working", "s-lease"),
            filterSeatsForBoard(allSeats, SupervisorSummaryItem.WORKING.targetFilter, now).map { it.id }.toSet(),
        )

        // 停摆 -> 异常筛选（停摆 + 租约将尽）
        assertEquals(
            setOf("s-stalled", "s-stalled-review", "s-lease"),
            filterSeatsForBoard(allSeats, SupervisorSummaryItem.STALLED.targetFilter, now).map { it.id }.toSet(),
        )

        // 排队 -> 等待筛选（待审 + 待决 + 排队）
        assertEquals(
            setOf("s-review", "s-decision", "s-queued"),
            filterSeatsForBoard(allSeats, SupervisorSummaryItem.QUEUED.targetFilter, now).map { it.id }.toSet(),
        )

        // 待审 -> 筛出当前持有待审状态任务的席位（含停摆中的待审席位）
        assertEquals(
            setOf("s-review", "s-stalled-review"),
            filterSeatsForBoard(allSeats, SupervisorSummaryItem.REVIEWING.targetFilter, now).map { it.id }.toSet(),
        )

        // 待决 -> 筛出当前持有待决状态任务的席位
        assertEquals(
            setOf("s-decision"),
            filterSeatsForBoard(allSeats, SupervisorSummaryItem.NEEDS_DECISION.targetFilter, now).map { it.id }.toSet(),
        )
    }

    @Test
    fun `zero count summary item still selects filter and produces empty list`() {
        val now = 2_000.0
        val seats = listOf(
            seat(id = "s1", name = "OnlyWorking", status = "claimed", lastProgressAt = 1_990.0, leaseExpiresAt = 3_500.0),
        )
        val summary = SupervisorSummary(
            totalSeats = 1,
            workingTasks = 1,
            reviewingTasks = 0,
            needsDecisionTasks = 0,
            queuedTasks = 0,
            stalledSeats = 0,
        )

        assertEquals(0, SupervisorSummaryItem.REVIEWING.count(summary))
        val activeFilter = SupervisorSummaryItem.REVIEWING.targetFilter
        assertTrue(SupervisorSummaryItem.REVIEWING.isSelected(activeFilter))
        assertTrue(filterSeatsForBoard(seats, activeFilter, now).isEmpty())

        assertEquals(0, SupervisorSummaryItem.STALLED.count(summary))
        val stalledFilter = SupervisorSummaryItem.STALLED.targetFilter
        assertTrue(SupervisorSummaryItem.STALLED.isSelected(stalledFilter))
        assertTrue(filterSeatsForBoard(seats, stalledFilter, now).isEmpty())
    }

    private fun seat(
        id: String,
        name: String,
        status: String?,
        lastProgressAt: Double? = null,
        leaseExpiresAt: Double? = null,
        queuedCount: Int = 0,
    ): SupervisorSeat {
        val task = status?.let {
            SupervisorCurrentTask(
                id = "t-$id",
                title = "Task $id",
                status = it,
                claimedAt = 1_000.0,
                leaseExpiresAt = leaseExpiresAt,
                lastProgressAt = lastProgressAt,
            )
        }
        return SupervisorSeat(
            id = id,
            name = name,
            presenceState = "online",
            lastActionAt = 1_990.0,
            currentTask = task,
            queuedCount = queuedCount,
        )
    }
}
