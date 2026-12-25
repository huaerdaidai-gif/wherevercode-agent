// 五类监督面分类：排队/待审/僵尸/在办/待决（与 iOS 同口径）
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
        assertEquals(SupervisorFilter.QUEUED, SupervisorSummaryItem.QUEUED.targetFilter)
        assertEquals(SupervisorFilter.STALLED, SupervisorSummaryItem.STALLED.targetFilter)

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
        val reviewing = seat(id = "s-review", name = "Review", status = "reviewing", lastProgressAt = 1_950.0, leaseExpiresAt = 3_000.0,
            taskCounts = SupervisorTaskCounts(pendingReview = 1))
        val stalledReviewing = seat(id = "s-stalled-review", name = "StalledReview", status = "reviewing", lastProgressAt = 500.0, leaseExpiresAt = 3_000.0,
            taskCounts = SupervisorTaskCounts(pendingReview = 2))
        val needsDecision = seat(id = "s-decision", name = "Decision", status = "needs_decision", lastProgressAt = 1_950.0, leaseExpiresAt = 3_000.0,
            taskCounts = SupervisorTaskCounts(needsDecision = 1))
        val queued = seat(id = "s-queued", name = "Queued", status = null, queuedCount = 2,
            taskCounts = SupervisorTaskCounts(queuedWork = 2))
        val idle = seat(id = "s-idle", name = "Idle", status = null, queuedCount = 0)
        val allSeats = listOf(working, leaseExpiring, stalled, reviewing, stalledReviewing, needsDecision, queued, idle)

        // 总席位 -> 全部
        assertEquals(8, filterSeatsForBoard(allSeats, SupervisorSummaryItem.TOTAL_SEATS.targetFilter, now).size)

        // 执行中 -> 执行中筛选（含租约将尽）
        assertEquals(
            setOf("s-working", "s-lease"),
            filterSeatsForBoard(allSeats, SupervisorSummaryItem.WORKING.targetFilter, now).map { it.id }.toSet(),
        )

        // 停摆 -> 精确停摆筛选
        assertEquals(
            setOf("s-stalled", "s-stalled-review"),
            filterSeatsForBoard(allSeats, SupervisorSummaryItem.STALLED.targetFilter, now).map { it.id }.toSet(),
        )

        // 排队 -> 精确排队筛选
        assertEquals(
            setOf("s-queued"),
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

        // 多任务：当前任务 claimed，但 task_counts 有待审/待决，必须筛入；
        // 当前任务 reviewing/needs_decision 但计数为 0，不得靠 currentTask 误筛入。
        val mismatch = seat(id = "s-mismatch", name = "Mismatch", status = "claimed",
            lastProgressAt = 1_950.0, leaseExpiresAt = 3_000.0,
            taskCounts = SupervisorTaskCounts(pendingReview = 2, needsDecision = 1, inProgress = 1))
        val zeroCounts = seat(id = "s-zero", name = "Zero", status = "reviewing",
            lastProgressAt = 1_950.0, leaseExpiresAt = 3_000.0)
        assertTrue(SupervisorFilter.REVIEWING.includes(mismatch, now))
        assertTrue(SupervisorFilter.NEEDS_DECISION.includes(mismatch, now))
        assertTrue(SupervisorFilter.WAITING.includes(mismatch, now))
        assertFalse(SupervisorFilter.REVIEWING.includes(zeroCounts, now))
        assertFalse(SupervisorFilter.NEEDS_DECISION.includes(
            zeroCounts.copy(currentTask = zeroCounts.currentTask?.copy(status = "needs_decision")), now))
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


    @Test
    fun `task counts five categories parse fallbacks and summary`() {
        val root = org.json.JSONObject(
            """{"seat_count":2,"stalled_count":1,
            "task_counts":{"queued_work":2,"pending_review":3,"zombie_subtask":1,"in_progress":4,"needs_decision":5},"blocked_count":2,"lease_expiring_count":1,"anomaly_count":3,
            "cards":[
              {"agent_id":"a","name":"A","queued_count":99,"reviewing_count":99,"blocked_count":2,"quota":{"quota_text":"43%"},"wake_method":"instance","latest_delivery":{"title":"T1","verdict":"approve"},"anomaly_count":1,"anomalies":[{"type":"blocked","reason":"r"}],"reviewing_tasks":[{"task_id":"rt","title":"R","state":"reviewing","reviewer_id":"chatgpt","review_consistent":true}],
               "task_counts":{"queued_work":1,"pending_review":2,"zombie_subtask":1,"in_progress":1,"needs_decision":1}},
              {"agent_id":"b","name":"B","queued_work_count":1,"pending_review_count":1,
               "zombie_subtask_count":0,"in_progress_count":3,"needs_decision_count":4},
              {"agent_id":"c","name":"C","queued_count":7,"reviewing_count":2,
               "current_task":{"task_id":"t","title":"T","state":"claimed"}},
              {"agent_id":"d","name":"D","task_counts":{"queued_work":"x","pending_review":-2}},
              {"agent_id":"e","name":"E","turn":{"state":"running"}},
              {"agent_id":"f","name":"F","turn":{"state":"reviewing"}},
              {"agent_id":"g","name":"G","turn":{"state":"running","stale":true}}
            ]}""")
        val seats = SupervisorSeatJson.parseSeats(root)
        assertEquals(SupervisorTaskCounts(1, 2, 1, 1, 1), seats[0].taskCounts)
        assertEquals(1, seats[0].queuedCount); assertEquals(2, seats[0].reviewingCount)
        assertEquals(SupervisorTaskCounts(1, 1, 0, 3, 4), seats[1].taskCounts)
        assertEquals(SupervisorTaskCounts(7, 2, 0, 1, 0), seats[2].taskCounts)
        assertEquals(SupervisorTaskCounts(0, 0, 0, 0, 0), seats[3].taskCounts)
        // 旧字段回退：仅 turn.state、无 task_counts/current_task 不得漏计。
        assertEquals(SupervisorTaskCounts(0, 0, 0, 1, 0), seats[4].taskCounts)
        assertEquals(SupervisorTaskCounts(0, 1, 0, 0, 0), seats[5].taskCounts)
        assertEquals(SupervisorTaskCounts(0, 0, 0, 0, 0), seats[6].taskCounts)
        val summary = SupervisorSeatJson.parseSummary(root)!!
        assertEquals(2, summary.queuedTasks); assertEquals(3, summary.reviewingTasks)
        assertEquals(1, summary.zombieTasks); assertEquals(4, summary.workingTasks)
        assertEquals(5, summary.needsDecisionTasks); assertTrue(summary.hasTaskCounts)
        assertEquals(emptyList<String>(), summary.missingTaskCountFields)
        assertEquals(null, summary.missingTaskCountsText)
        assertEquals("在办", SupervisorSummaryItem.WORKING.label)
        assertEquals(1, SupervisorSummaryItem.ZOMBIE.count(summary))
        assertEquals("在办", seats[2].copy(turnState = "RUNNING").turnStateLabel())
        assertEquals(12, SupervisorSummaryItem.values().size)
        assertEquals(2, summary.blockedTasks); assertEquals(1, summary.leaseExpiringSeats)
        assertEquals(3, summary.anomalyTasks); assertEquals(1, summary.quotaSeats)
        assertEquals(1, summary.wakeSeats)
        assertEquals(2, seats[0].blockedCount); assertEquals("43%", seats[0].quotaText)
        assertEquals("instance", seats[0].wakeMethod); assertEquals("chatgpt", seats[0].reviewerText)
        assertTrue(seats[0].latestDeliveryText!!.contains("approve"))
        assertTrue(SupervisorFilter.BLOCKED.includes(seats[0], 0.0))
        assertTrue(SupervisorFilter.QUOTA.includes(seats[0], 0.0))
        assertFalse(SupervisorFilter.ANOMALY.includes(seats[1], 0.0))
        val flatTop = SupervisorSeatJson.parseSummary(org.json.JSONObject(
            """{"seat_count":2,"queued_work_count":2,"pending_review_count":3,
               "zombie_subtask_count":1,"in_progress_count":4,"needs_decision_count":5}"""))!!
        assertEquals(2, flatTop.queuedTasks); assertEquals(3, flatTop.reviewingTasks)
        assertEquals(1, flatTop.zombieTasks); assertEquals(4, flatTop.workingTasks)
        assertEquals(5, flatTop.needsDecisionTasks); assertTrue(flatTop.hasTaskCounts)
        val flatSummary = SupervisorSeatJson.parseSummary(org.json.JSONObject(
            """{"summary":{"total_seats":2,"zombie_subtask_count":1,
               "in_progress_count":4,"needs_decision_count":5}}"""))!!
        assertEquals(1, flatSummary.zombieTasks); assertEquals(4, flatSummary.workingTasks)
        assertEquals(5, flatSummary.needsDecisionTasks); assertTrue(flatSummary.hasTaskCounts)
        assertEquals(listOf("queued_work", "pending_review"), flatSummary.missingTaskCountFields)
        assertTrue(flatSummary.missingTaskCountsText!!.contains("queued_work"))
        val noCounts = SupervisorSeatJson.parseSummary(org.json.JSONObject(
            """{"summary":{"total_seats":2,"working_tasks":1}}"""))!!
        assertFalse(noCounts.hasTaskCounts)
        assertEquals(SupervisorSummary.ALL_TASK_COUNT_FIELDS, noCounts.missingTaskCountFields)
        val invalid = SupervisorSeatJson.parseSummary(org.json.JSONObject(
            """{"seat_count":1,"task_counts":{"queued_work":"x","pending_review":-2}}"""))!!
        assertEquals(SupervisorSummary.ALL_TASK_COUNT_FIELDS, invalid.missingTaskCountFields)
    }

    private fun seat(
        id: String,
        name: String,
        status: String?,
        lastProgressAt: Double? = null,
        leaseExpiresAt: Double? = null,
        queuedCount: Int = 0,
        taskCounts: SupervisorTaskCounts = SupervisorTaskCounts(),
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
            taskCounts = taskCounts,
        )
    }
}
// iOS CI 排队取消后同SHA双端重跑
// SPM排队取消后双端重跑
// WebSeat偶发失败/SPM取消后重跑
// Xcode排队取消后重跑
// Xcode再次排队取消后重跑
// flat five-category summary regression (dual CI)
// twelve-grid dual-platform CI trigger
// twelve-grid b598 dual CI
// twelve-grid b598 dual CI r2
// b598 twelve-grid dual CI final
