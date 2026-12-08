package wherevercode.agent.ui.supervisor

import org.json.JSONArray
import org.json.JSONObject

/**
 * 席位监督卡数据模型。字段口径与 iOS SwiftUI 版本一致；解析对旧服务端缺字段容错，
 * 未知状态保持 null，不伪造在线、不伪造任务进度。
 */
object SupervisorSpec {
    const val STALLED_AFTER_SECONDS = 900.0
    const val LEASE_EXPIRING_BEFORE_SECONDS = 600.0
}

data class SupervisorCurrentTask(
    val id: String,
    val title: String,
    val status: String,
    val claimedAt: Double?,
    val leaseExpiresAt: Double?,
    val lastProgressAt: Double?,
    val turnState: String? = null,
    val stage: String? = null,
    val stepsTotal: Int? = null,
    val stepsDone: Int? = null,
    val currentStep: String? = null,
    val version: Int? = null,
    val decisionReason: String? = null,
    val updatedAt: Double? = null,
    val channelId: String? = null,
    val assigneeId: String? = null,
    val assigneeName: String? = null,
) {
    val isNeedsDecision: Boolean
        get() = status.equals("needs_decision", ignoreCase = true)

    val verifiedProgressPercent: Int?
        get() = stepsTotal?.takeIf { it > 0 }?.let { total ->
            stepsDone?.takeIf { it in 0..total }?.let { done -> kotlin.math.round(100.0 * done / total).toInt() }
        }
}

data class SupervisorSeat(
    val id: String,
    val name: String,
    val presenceState: String?,
    val lastActionAt: Double?,
    val currentTask: SupervisorCurrentTask?,
    val queuedCount: Int,
    val turnState: String? = null,
    val stage: String? = null,
    val deviceId: String? = null,
    val deviceName: String? = null,
    val lastReportAt: Double? = null,
    val stepsTotal: Int? = null,
    val stepsDone: Int? = null,
    val currentStep: String? = null,
    val progressMessage: String? = null,
    val turnLastActivityAt: Double? = null,
    val turnStale: Boolean = false,
    val turnPaused: Boolean = false,
    val turnOnline: Boolean? = null,
    val turnHealthy: Boolean? = null,
    val agentKind: String? = null,
    val turnTaskId: String? = null,
    val cardStalled: Boolean? = null,
    val cardLeaseExpiring: Boolean? = null,
) {
    val verifiedProgressPercent: Int?
        get() = stepsTotal?.takeIf { it > 0 }?.let { total ->
            stepsDone?.takeIf { it in 0..total }?.let { done -> kotlin.math.round(100.0 * done / total).toInt() }
        }

    val displayTurnState: String?
        get() = (if (turnStale) "stale" else null) ?: (if (turnPaused) "paused" else null)
            ?: turnState?.takeIf { it.isNotBlank() }
            ?: currentTask?.let { mapTaskStatusToTurnState(it, stepsDone, currentStep) }
            ?: if (currentTask == null) "idle" else null

    val displayStage: String?
        get() = stage?.takeIf { it.isNotBlank() }

    fun isStalled(now: Double): Boolean {
        cardStalled?.let { return it }
        val progressAt = currentTask?.lastProgressAt ?: return false
        return now - progressAt > SupervisorSpec.STALLED_AFTER_SECONDS
    }

    fun isLeaseExpiring(now: Double): Boolean {
        cardLeaseExpiring?.let { return it }
        val leaseExpiresAt = currentTask?.leaseExpiresAt ?: return false
        val remaining = leaseExpiresAt - now
        return remaining > 0 && remaining < SupervisorSpec.LEASE_EXPIRING_BEFORE_SECONDS
    }
}

object SupervisorTime {
    fun minutesAgo(seconds: Double?, now: Double): String {
        if (seconds == null || seconds <= 0.0) return "—"
        val elapsed = maxOf(0.0, now - seconds)
        val minutes = (elapsed / 60.0).toInt()
        return if (minutes < 1) "刚刚" else "$minutes 分钟前"
    }
}

object SupervisorSeatJson {
    fun parseSeats(root: JSONObject): List<SupervisorSeat> {
        val raw: JSONArray = root.optJSONArray("cards") ?: return emptyList()
        val result = mutableListOf<SupervisorSeat>()
        for (index in 0 until raw.length()) {
            val item = raw.optJSONObject(index) ?: continue
            parseSeat(item)?.let(result::add)
        }
        return result
    }

    private fun parseSeat(obj: JSONObject): SupervisorSeat? {
        val id = firstString(obj, listOf("seat_id", "agent_id", "id"))
        if (id.isBlank()) return null
        val presence = obj.optJSONObject("presence")
        val turn = obj.optJSONObject("turn") ?: JSONObject()
        // Only compute a percentage when both counts come from the same declared snapshot object.
        val stepSource = listOf(turn).firstOrNull {
            firstNullableInt(it, listOf("steps_total")) != null && firstNullableInt(it, listOf("steps_done")) != null
        }
        val stepsTotal = stepSource?.let { firstNullableInt(it, listOf("steps_total")) }
        val stepsDone = stepSource?.let { firstNullableInt(it, listOf("steps_done")) }
        val currentStep = firstString(turn, listOf("current_step")).ifBlank { null }
        val progressMessage = firstString(turn, listOf("message")).ifBlank { null }
        val task = obj.optJSONObject("current_task")?.let(::parseTask)
        val turnOnline = turn.optBoolean("online").takeIf { turn.has("online") && !turn.isNull("online") }
        return SupervisorSeat(
            id = id,
            name = firstString(obj, listOf("seat_name", "agent_name", "name")).ifBlank { id },
            presenceState = presence?.let { firstString(it, listOf("state", "status")) }
                .takeIf { !it.isNullOrBlank() } ?: turnOnline?.let { if (it) "online" else "offline" },
            lastActionAt = presence?.let { firstDouble(it, listOf("last_action_at", "last_seen", "last_action_at_epoch")) },
            currentTask = task,
            queuedCount = firstInt(obj, listOf("queued_count", "queued")),
            turnState = firstString(turn, listOf("state")).ifBlank { null },
            stage = firstString(turn, listOf("stage")).ifBlank { null },
            deviceId = firstString(turn, listOf("device_id")).ifBlank { null },
            deviceName = firstString(turn, listOf("device_name")).ifBlank { null },
            lastReportAt = firstDouble(turn, listOf("last_report_at")),
            stepsTotal = stepsTotal,
            stepsDone = stepsDone,
            currentStep = currentStep,
            progressMessage = progressMessage,
            turnLastActivityAt = firstDouble(turn, listOf("last_activity_at")),
            turnStale = turn.optBoolean("stale", false),
            turnPaused = turn.optBoolean("paused", false),
            turnOnline = turnOnline,
            turnHealthy = turn.optBoolean("healthy").takeIf { turn.has("healthy") && !turn.isNull("healthy") },
            agentKind = firstString(turn, listOf("agent_kind")).ifBlank { null },
            turnTaskId = firstString(turn, listOf("task_id")).ifBlank { null },
            cardStalled = obj.optBoolean("stalled").takeIf { obj.has("stalled") && !obj.isNull("stalled") },
            cardLeaseExpiring = obj.optBoolean("lease_expiring").takeIf { obj.has("lease_expiring") && !obj.isNull("lease_expiring") },
        )
    }

    fun parseDeviceGroups(root: JSONObject): List<SupervisorDeviceGroup> {
        val raw = root.optJSONArray("device_groups") ?: return emptyList()
        return (0 until raw.length()).mapNotNull { index ->
            val obj = raw.optJSONObject(index) ?: return@mapNotNull null
            val id = firstString(obj, listOf("device_id"))
            if (id.isBlank()) return@mapNotNull null
            SupervisorDeviceGroup(
                id = id,
                name = firstString(obj, listOf("device_name")).ifBlank { id },
                online = nullableBoolean(obj, "online"),
                healthy = nullableBoolean(obj, "healthy"),
                agentCount = firstInt(obj, listOf("agent_count")),
                activeAgentCount = firstInt(obj, listOf("active_agent_count")),
                lastReportAt = firstDouble(obj, listOf("last_report_at")),
                stale = obj.optBoolean("stale", false),
                agents = (0 until (obj.optJSONArray("agents")?.length() ?: 0)).mapNotNull { i ->
                    val agent = obj.optJSONArray("agents")?.optJSONObject(i) ?: return@mapNotNull null
                    val agentId = firstString(agent, listOf("agent_id", "id"))
                    if (agentId.isBlank()) return@mapNotNull null
                    SupervisorDeviceAgent(
                        agentId, firstString(agent, listOf("agent_name", "name")).ifBlank { agentId },
                        firstString(agent, listOf("state")).ifBlank { null }, firstString(agent, listOf("stage")).ifBlank { null },
                        firstString(agent, listOf("device_id")).ifBlank { null }, firstString(agent, listOf("device_name")).ifBlank { null },
                        firstNullableInt(agent, listOf("steps_total")), firstNullableInt(agent, listOf("steps_done")),
                        firstString(agent, listOf("current_step")).ifBlank { null },
                        firstString(agent, listOf("message")).ifBlank { null }, firstDouble(agent, listOf("last_report_at")),
                        firstDouble(agent, listOf("last_activity_at")), agent.optBoolean("stale", false), agent.optBoolean("paused", false),
                        nullableBoolean(agent, "online"), nullableBoolean(agent, "healthy"), firstString(agent, listOf("agent_kind")).ifBlank { null },
                        firstString(agent, listOf("task_id")).ifBlank { null })
                },
            )
        }
    }

    fun parseSummary(root: JSONObject): SupervisorSummary? {
        val obj = root.optJSONObject("summary") ?: return null
        return SupervisorSummary(
            totalSeats = firstInt(obj, listOf("total_seats")),
            workingTasks = firstInt(obj, listOf("working_tasks")),
            reviewingTasks = firstInt(obj, listOf("reviewing_tasks")),
            needsDecisionTasks = firstInt(obj, listOf("needs_decision_tasks")),
            queuedTasks = firstInt(obj, listOf("queued_tasks")),
            stalledSeats = firstInt(obj, listOf("stalled_seats")),
        )
    }

    fun parseSourceMode(root: JSONObject, fallbackLocal: Boolean = false): SupervisorSourceMode {
        val source = firstString(root, listOf("source", "source_mode", "sourceMode")).lowercase()
        return when {
            source == "local" -> SupervisorSourceMode.LOCAL
            source.isNotBlank() -> SupervisorSourceMode.PLATFORM
            fallbackLocal -> SupervisorSourceMode.LOCAL
            else -> SupervisorSourceMode.PLATFORM
        }
    }

    private fun nullableBoolean(obj: JSONObject, key: String): Boolean? =
        obj.optBoolean(key).takeIf { obj.has(key) && !obj.isNull(key) }

    internal fun parseTask(obj: JSONObject): SupervisorCurrentTask? {
        val id = firstString(obj, listOf("task_id", "id"))
        if (id.isBlank()) return null
        return SupervisorCurrentTask(
            id = id,
            title = firstString(obj, listOf("title")),
            status = firstString(obj, listOf("status", "state", "state_label")),
            claimedAt = firstDouble(obj, listOf("claimed_at", "claimed_at_epoch")),
            leaseExpiresAt = firstDouble(obj, listOf("lease_expires_at", "lease_until", "lease_expires_at_epoch")),
            lastProgressAt = firstDouble(obj, listOf("last_progress_at", "progress_at", "last_progress_at_epoch")),
            turnState = null,
            stage = null,
            stepsTotal = null,
            stepsDone = null,
            currentStep = null,
            version = firstNullableInt(obj, listOf("version")),
            decisionReason = firstString(obj, listOf("decision_reason")).ifBlank { null },
            updatedAt = firstDouble(obj, listOf("updated_at")),
            channelId = firstString(obj, listOf("channel_id")).ifBlank { null },
            assigneeId = firstString(obj, listOf("assignee_id")).ifBlank { null },
            assigneeName = firstString(obj, listOf("assignee_name")).ifBlank { null },
        )
    }

    private fun firstString(obj: JSONObject, keys: List<String>): String {
        for (key in keys) {
            if (obj.has(key) && !obj.isNull(key)) {
                val value = obj.optString(key, "")
                if (value.isNotBlank()) return value
            }
        }
        return ""
    }

    private fun firstInt(obj: JSONObject, keys: List<String>): Int {
        for (key in keys) {
            if (obj.has(key) && !obj.isNull(key)) return obj.optInt(key, 0)
        }
        return 0
    }

    private fun firstNullableInt(obj: JSONObject, keys: List<String>): Int? {
        for (key in keys) {
            if (obj.has(key) && !obj.isNull(key)) return obj.optInt(key, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
        }
        return null
    }

    private fun firstDouble(obj: JSONObject, keys: List<String>): Double? {
        for (key in keys) {
            if (obj.has(key) && !obj.isNull(key)) {
                val value = obj.optDouble(key, 0.0)
                if (value > 0.0) return value
            }
        }
        return null
    }
}

data class SupervisorDeviceGroup(
    val id: String,
    val name: String,
    val online: Boolean?,
    val healthy: Boolean?,
    val agentCount: Int,
    val activeAgentCount: Int,
    val lastReportAt: Double?,
    val stale: Boolean,
    val agents: List<SupervisorDeviceAgent> = emptyList(),
)

data class SupervisorDeviceAgent(
    val id: String, val name: String, val state: String?, val stage: String?, val deviceId: String?,
    val deviceName: String?, val stepsTotal: Int?, val stepsDone: Int?, val currentStep: String?,
    val message: String?, val lastReportAt: Double?, val lastActivityAt: Double?,
    val stale: Boolean, val paused: Boolean, val online: Boolean?, val healthy: Boolean?,
    val agentKind: String?, val taskId: String?,
) {
    val percent: Int? get() = stepsTotal?.takeIf { it > 0 }?.let { total ->
        stepsDone?.takeIf { it in 0..total }?.let { kotlin.math.round(100.0 * it / total).toInt() }
    }
}

/** V5 与本地 TaskStates 到监督轮次的只读展示映射。 */
private fun mapTaskStatusToTurnState(task: SupervisorCurrentTask, stepsDone: Int?, currentStep: String?): String? = when (task.status.lowercase()) {
    // A queued task is not known to be dispatched to this seat. Reserve
    // "dispatched" for explicit assignment/requeue evidence.
    "queued" -> "idle"
    "claimed" -> if ((stepsDone ?: task.stepsDone ?: 0) > 0 || !currentStep.isNullOrBlank() || !task.currentStep.isNullOrBlank()) "running" else "accepted"
    "submitted" -> "review_ready"
    "reviewing", "review" -> "reviewing"
    "approved" -> "approved"
    "needs_decision", "rework" -> "review_ready"
    "done", "completed" -> "completed"
    "cancelled" -> "cancelled"
    "failed" -> "failed"
    "assigned", "requeued" -> "dispatched"
    "working" -> "running"
    "blocked" -> "waiting_blocked"
    else -> null
}

fun SupervisorSeat.turnStateLabel(): String? = when (displayTurnState?.lowercase()) {
    "idle" -> "空闲"
    "dispatched" -> "已派发"
    "accepted" -> "已认领"
    "preparing" -> "准备中"
    "running" -> "执行中"
    "waiting_blocked" -> "阻塞等待"
    "review_ready" -> "待审核/决策"
    "reviewing" -> "审核中"
    "approved" -> "审核通过"
    "completed" -> "已完成"
    "failed" -> "失败"
    "cancelled" -> "已取消"
    "paused" -> "已暂停"
    "stale" -> "报告滞后"
    else -> displayTurnState
}

// MARK: - 派生态与汇总（与 iOS 同口径：GPT 信息架构 + 图形化卡面）

/** 席位展示态。优先级：停摆 > 租约将尽 > 待决 > 待审 > 执行中 > 排队 > 闲置。 */
enum class SupervisorSeatState(val label: String, val sortPriority: Int) {
    STALLED("停摆", 0),
    LEASE_EXPIRING("租约将尽", 1),
    NEEDS_DECISION("待决", 2),
    REVIEWING("待审", 3),
    WORKING("执行中", 4),
    QUEUED("排队", 5),
    IDLE("闲置", 6);

    val isAbnormal: Boolean get() = this == STALLED || this == LEASE_EXPIRING
}

fun SupervisorSeat.displayState(now: Double): SupervisorSeatState {
    if (isStalled(now)) return SupervisorSeatState.STALLED
    if (isLeaseExpiring(now)) return SupervisorSeatState.LEASE_EXPIRING
    val task = currentTask ?: return if (queuedCount > 0) SupervisorSeatState.QUEUED else SupervisorSeatState.IDLE
    return when (task.status) {
        "reviewing" -> SupervisorSeatState.REVIEWING
        "needs_decision" -> SupervisorSeatState.NEEDS_DECISION
        "queued" -> SupervisorSeatState.QUEUED
        else -> SupervisorSeatState.WORKING
    }
}

/** 进度新鲜度 0..1：最后进度距今越久越低，900 秒归零。不是完成百分比。 */
fun SupervisorSeat.progressFreshness(now: Double): Double? {
    val progressAt = currentTask?.lastProgressAt ?: return null
    val age = now - progressAt
    if (age <= 0) return 1.0
    return maxOf(0.0, 1.0 - age / SupervisorSpec.STALLED_AFTER_SECONDS)
}

/** 租约剩余占整个租约窗口（领取→到期）的比例；缺领取时间返回 null。 */
fun SupervisorSeat.leaseFraction(): Double? {
    val task = currentTask ?: return null
    val claimedAt = task.claimedAt ?: return null
    val leaseExpiresAt = task.leaseExpiresAt ?: return null
    val window = leaseExpiresAt - claimedAt
    if (window <= 0) return null
    val remaining = leaseExpiresAt - (System.currentTimeMillis() / 1000.0)
    return (remaining / window).coerceIn(0.0, 1.0)
}

fun sortedForBoard(seats: List<SupervisorSeat>, now: Double): List<SupervisorSeat> =
    seats.sortedWith(compareBy({ it.displayState(now).sortPriority }, { it.name }))

/** 看板筛选：全部 / 异常（停摆+租约将尽）/ 执行中 / 等待（待审+待决+排队）/ 待审 / 待决。 */
enum class SupervisorFilter(val label: String) {
    ALL("全部"),
    ABNORMAL("异常"),
    WORKING("执行中"),
    WAITING("等待"),
    REVIEWING("待审"),
    NEEDS_DECISION("待决");

    fun includes(state: SupervisorSeatState): Boolean = when (this) {
        ALL -> true
        ABNORMAL -> state.isAbnormal
        WORKING -> state == SupervisorSeatState.WORKING || state == SupervisorSeatState.LEASE_EXPIRING
        WAITING -> state == SupervisorSeatState.REVIEWING ||
            state == SupervisorSeatState.NEEDS_DECISION ||
            state == SupervisorSeatState.QUEUED
        REVIEWING -> state == SupervisorSeatState.REVIEWING
        NEEDS_DECISION -> state == SupervisorSeatState.NEEDS_DECISION
    }

    fun includes(seat: SupervisorSeat, now: Double): Boolean = when (this) {
        REVIEWING -> {
            val status = seat.currentTask?.status?.lowercase()
            status == "reviewing" || status == "review" || seat.displayTurnState?.lowercase() == "reviewing"
        }
        NEEDS_DECISION -> seat.currentTask?.status?.equals("needs_decision", ignoreCase = true) == true
        else -> includes(seat.displayState(now))
    }

    companion object {
        /** 下方筛选片固定展示的 4 个选项，不改页面布局结构。 */
        val chipFilters: List<SupervisorFilter> = listOf(ALL, ABNORMAL, WORKING, WAITING)
    }
}

/** 顶部汇总行可点项与看板筛选的双向映射口径。 */
enum class SupervisorSummaryItem(
    val label: String,
    val targetFilter: SupervisorFilter,
) {
    TOTAL_SEATS("总席位", SupervisorFilter.ALL),
    WORKING("执行中", SupervisorFilter.WORKING),
    REVIEWING("待审", SupervisorFilter.REVIEWING),
    NEEDS_DECISION("待决", SupervisorFilter.NEEDS_DECISION),
    QUEUED("排队", SupervisorFilter.WAITING),
    STALLED("停摆", SupervisorFilter.ABNORMAL);

    fun count(summary: SupervisorSummary): Int = when (this) {
        TOTAL_SEATS -> summary.totalSeats
        WORKING -> summary.workingTasks
        REVIEWING -> summary.reviewingTasks
        NEEDS_DECISION -> summary.needsDecisionTasks
        QUEUED -> summary.queuedTasks
        STALLED -> summary.stalledSeats
    }

    fun isSelected(activeFilter: SupervisorFilter): Boolean = activeFilter == targetFilter

    companion object {
        fun forFilter(filter: SupervisorFilter): SupervisorSummaryItem = when (filter) {
            SupervisorFilter.ALL -> TOTAL_SEATS
            SupervisorFilter.WORKING -> WORKING
            SupervisorFilter.REVIEWING -> REVIEWING
            SupervisorFilter.NEEDS_DECISION -> NEEDS_DECISION
            SupervisorFilter.WAITING -> QUEUED
            SupervisorFilter.ABNORMAL -> STALLED
        }
    }
}

fun filterSeatsForBoard(
    seats: List<SupervisorSeat>,
    filter: SupervisorFilter,
    now: Double,
): List<SupervisorSeat> = sortedForBoard(seats.filter { filter.includes(it, now) }, now)

/** 看板汇总：席位总数 + 按任务状态计的任务数 + 停摆席位数。 */
data class SupervisorSummary(
    val totalSeats: Int = 0,
    val workingTasks: Int = 0,
    val reviewingTasks: Int = 0,
    val needsDecisionTasks: Int = 0,
    val queuedTasks: Int = 0,
    val stalledSeats: Int = 0,
)

/** 监督数据源模式：如实区分平台连接（云端/自托管/局域网平台）与纯本地模式。 */
enum class SupervisorSourceMode(val label: String) {
    PLATFORM("平台连接"),
    LOCAL("本地模式 · 仅本机任务库（未连平台）"),
}

data class SupervisorSnapshot(
    val seats: List<SupervisorSeat>,
    val summary: SupervisorSummary,
    val deviceGroups: List<SupervisorDeviceGroup> = emptyList(),
    val pendingDecisions: List<SupervisorDecisionTask> = emptyList(),
    val sourceMode: SupervisorSourceMode = SupervisorSourceMode.PLATFORM,
)

/** 机主对 needs_decision 云端任务的裁定动作（与平台 decide_task action 字段一致）。 */
enum class SupervisorDecisionAction(val wireValue: String, val label: String) {
    DONE("done", "确认完成"),
    CANCEL("cancel", "取消任务"),
}

/** 监督面待决/裁定云端任务模型（字段口径与平台 owner_view / iOS 端一致）。 */
data class SupervisorDecisionTask(
    val id: String,
    val title: String,
    val state: String,
    val stateLabel: String? = null,
    val goal: String? = null,
    val assigneeId: String? = null,
    val assigneeName: String? = null,
    val reviewerName: String? = null,
    val round: Int? = null,
    val maxRounds: Int? = null,
    val decisionReason: String? = null,
    val summary: String? = null,
    val branch: String? = null,
    val commit: String? = null,
    val version: Int? = null,
    val updatedAt: Double? = null,
) {
    val isNeedsDecision: Boolean
        get() = state.equals("needs_decision", ignoreCase = true)

    val displayStateLabel: String
        get() = when (state.lowercase()) {
            "needs_decision" -> "待决"
            "done" -> "已完成"
            "cancelled" -> "已取消"
            "claimed" -> "执行中"
            "reviewing" -> "待审"
            "approved" -> "已通过"
            "queued" -> "排队"
            "submitted" -> "已提交"
            else -> stateLabel?.takeIf { it.isNotBlank() } ?: state.ifBlank { "未知" }
        }

    val displayDecisionReason: String?
        get() = when (decisionReason?.trim()?.lowercase()) {
            null, "" -> null
            "no_reviewer" -> "未指定审查者，等待机主决定"
            "rounds_exceeded" -> "已达最大返工轮次，等待机主决定"
            "released" -> "执行者已释放任务，等待机主决定"
            else -> decisionReason.trim()
        }
}

/** 平台 decide_task 调用结果。 */
data class SupervisorDecisionResult(
    val taskId: String,
    val state: String,
    val task: SupervisorDecisionTask? = null,
)

/** 裁定参数校验与严格白名单构造（与平台 decide_task schema 对齐）。 */
object SupervisorDecisionInput {
    const val MAX_REASON_CHARS = 2000

    fun validateReason(rawReason: String): String {
        val trimmed = rawReason.trim()
        require(trimmed.isNotEmpty()) { "请填写裁定理由" }
        require(trimmed.length <= MAX_REASON_CHARS) { "裁定理由不能超过 $MAX_REASON_CHARS 字" }
        return trimmed
    }

    fun buildArguments(
        taskId: String,
        action: SupervisorDecisionAction,
        rawReason: String,
        expectedVersion: Int? = null,
    ): JSONObject {
        val cleanTaskId = taskId.trim()
        require(cleanTaskId.isNotEmpty()) { "任务编号不能为空" }
        val cleanReason = validateReason(rawReason)
        val args = JSONObject()
            .put("task_id", cleanTaskId)
            .put("action", action.wireValue)
            .put("reason", cleanReason)
        if (expectedVersion != null && expectedVersion > 0) {
            args.put("expected_version", expectedVersion)
        }
        return args
    }
}

/** 待决云端任务与裁定响应的容错 JSON 解析。 */
object SupervisorDecisionJson {
    fun parseTask(obj: JSONObject): SupervisorDecisionTask? {
        val id = firstString(obj, listOf("task_id", "id"))
        if (id.isBlank()) return null
        return SupervisorDecisionTask(
            id = id,
            title = firstString(obj, listOf("title")).ifBlank { id },
            state = firstString(obj, listOf("state", "status")),
            stateLabel = firstString(obj, listOf("state_label")).ifBlank { null },
            goal = firstString(obj, listOf("goal")).ifBlank { null },
            assigneeId = firstString(obj, listOf("assignee_id", "claimed_by_id")).ifBlank { null },
            assigneeName = firstString(obj, listOf("assignee_name", "claimed_by_name")).ifBlank { null },
            reviewerName = firstString(obj, listOf("reviewer_name", "reviewer_id")).ifBlank { null },
            round = firstNullableInt(obj, listOf("round")),
            maxRounds = firstNullableInt(obj, listOf("max_rounds")),
            decisionReason = firstString(obj, listOf("decision_reason")).ifBlank { null },
            summary = firstString(obj, listOf("summary")).ifBlank { null },
            branch = firstString(obj, listOf("branch")).ifBlank { null },
            commit = firstString(obj, listOf("commit", "commit_sha")).ifBlank { null },
            version = firstNullableInt(obj, listOf("version")),
            updatedAt = firstDouble(obj, listOf("updated_at", "created_at")),
        )
    }

    fun parseList(root: JSONObject): List<SupervisorDecisionTask> {
        val raw = root.optJSONArray("tasks") ?: return emptyList()
        val result = mutableListOf<SupervisorDecisionTask>()
        for (i in 0 until raw.length()) {
            val item = raw.optJSONObject(i) ?: continue
            parseTask(item)?.let(result::add)
        }
        return result
    }

    fun parseDecisionResult(fallbackTaskId: String, root: JSONObject): SupervisorDecisionResult {
        if (root.has("ok") && !root.isNull("ok") && !root.optBoolean("ok", true)) {
            val detail = firstString(root, listOf("error", "message", "detail")).ifBlank { "平台拒绝了本次裁定" }
            throw IllegalStateException(detail)
        }
        val task = root.optJSONObject("task")?.let(::parseTask)
        val state = firstString(root, listOf("state")).ifBlank { task?.state.orEmpty() }
        if (state.isBlank()) {
            throw IllegalStateException("平台未返回裁定后的任务状态")
        }
        return SupervisorDecisionResult(
            taskId = task?.id ?: fallbackTaskId,
            state = state,
            task = task,
        )
    }

    fun mergePendingDecisions(
        listed: List<SupervisorDecisionTask>,
        seats: List<SupervisorSeat>,
    ): List<SupervisorDecisionTask> {
        val merged = linkedMapOf<String, SupervisorDecisionTask>()
        listed.filter { it.isNeedsDecision }.forEach { merged[it.id] = it }
        seats.forEach { seat ->
            val task = seat.currentTask ?: return@forEach
            if (task.isNeedsDecision && !merged.containsKey(task.id)) {
                merged[task.id] = SupervisorDecisionTask(
                    id = task.id,
                    title = task.title.ifBlank { task.id },
                    state = task.status,
                    assigneeId = seat.id,
                    assigneeName = seat.name,
                    decisionReason = task.decisionReason,
                    version = task.version,
                    updatedAt = task.lastProgressAt ?: task.claimedAt,
                )
            }
        }
        return merged.values.toList()
    }

    private fun firstString(obj: JSONObject, keys: List<String>): String {
        for (key in keys) {
            if (obj.has(key) && !obj.isNull(key)) {
                val value = obj.optString(key, "")
                if (value.isNotBlank()) return value
            }
        }
        return ""
    }

    private fun firstNullableInt(obj: JSONObject, keys: List<String>): Int? {
        for (key in keys) {
            if (obj.has(key) && !obj.isNull(key)) {
                val value = obj.optInt(key, Int.MIN_VALUE)
                if (value != Int.MIN_VALUE) return value
            }
        }
        return null
    }

    private fun firstDouble(obj: JSONObject, keys: List<String>): Double? {
        for (key in keys) {
            if (obj.has(key) && !obj.isNull(key)) {
                val value = obj.optDouble(key, 0.0)
                if (value > 0.0) return value
            }
        }
        return null
    }
}

/** 席位详情页的任务轨迹点；合成点（无事件流时由任务字段生成）会标明。 */
data class SupervisorTaskEvent(
    val id: String,
    val label: String,
    val at: Double?,
    val isAlert: Boolean = false,
    val synthesized: Boolean = false,
)

/** 倒计时文案：65 秒 -> "01:05"，3661 秒 -> "1:01:01"，过期 -> "已过期"。 */
fun supervisorCountdown(intervalSeconds: Double): String {
    if (intervalSeconds <= 0) return "已过期"
    val total = intervalSeconds.toInt()
    val hours = total / 3600
    val minutes = (total % 3600) / 60
    val seconds = total % 60
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds)
    else "%02d:%02d".format(minutes, seconds)
}

/** 完整时间文案（详情页轨迹用）：MM-dd HH:mm。 */
fun supervisorDateTime(seconds: Double?): String {
    if (seconds == null || seconds <= 0.0) return "—"
    return java.time.Instant.ofEpochSecond(seconds.toLong())
        .atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm"))
}

// MARK: - 监督页执行动作（重排 / 转派 / 取消；严格对齐平台既有协调工具）

/** 频道成员候选（用于 reassign_task 改派选单，来自平台频道成员名单）。 */
data class SupervisorChannelMember(
    val id: String,
    val name: String,
    val role: String? = null,
)

/** 监督页对任务可执行的平台协调动作。 */
enum class SupervisorTaskExecutionAction(
    val toolName: String,
    val label: String,
    val isDangerous: Boolean = false,
) {
    REQUEUE("requeue_task", "重排入队", isDangerous = false),
    REASSIGN("reassign_task", "转派席位", isDangerous = false),
    CANCEL("cancel_task", "取消任务", isDangerous = true),
}

/** 详情页合并返回的最新任务字段与轨迹事件。 */
data class SupervisorTaskDetail(
    val task: SupervisorCurrentTask,
    val events: List<SupervisorTaskEvent>,
)

/** 执行动作回显结果；成功与否均以平台真实返回为准。 */
data class SupervisorTaskActionResult(
    val ok: Boolean,
    val action: SupervisorTaskExecutionAction,
    val message: String,
    val newState: String? = null,
)

/**
 * 动作可用性矩阵（按任务状态与租约/裁定原因显隐，与 server/v5 coordinator_* 规则同口径）。
 * 1) requeue_task：claimed 且租约已过期；或 dispatched 满 1 小时；或 needs_decision 且 decision_reason=released（须有 version）。
 * 2) reassign_task：queued / dispatched / needs_decision。
 * 3) cancel_task：queued / dispatched / claimed / needs_decision（危险动作，须二次确认）。
 */
object SupervisorTaskActionMatrix {
    const val DISPATCHED_REQUEUE_MIN_AGE_SECONDS = 3600.0

    fun canRequeue(task: SupervisorCurrentTask, now: Double): Boolean {
        return when (task.status.trim().lowercase()) {
            "claimed" -> {
                val leaseExpiresAt = task.leaseExpiresAt ?: return false
                leaseExpiresAt <= now
            }
            "dispatched" -> {
                val updatedAt = task.updatedAt ?: return false
                now - updatedAt >= DISPATCHED_REQUEUE_MIN_AGE_SECONDS
            }
            "needs_decision" -> {
                task.decisionReason?.trim()?.lowercase() == "released" && task.version != null
            }
            else -> false
        }
    }

    fun canReassign(task: SupervisorCurrentTask): Boolean =
        when (task.status.trim().lowercase()) {
            "queued", "dispatched", "needs_decision" -> true
            else -> false
        }

    fun canCancel(task: SupervisorCurrentTask): Boolean =
        when (task.status.trim().lowercase()) {
            "queued", "dispatched", "claimed", "needs_decision" -> true
            else -> false
        }

    fun availableActions(task: SupervisorCurrentTask, now: Double): List<SupervisorTaskExecutionAction> {
        val actions = mutableListOf<SupervisorTaskExecutionAction>()
        if (canRequeue(task, now)) actions.add(SupervisorTaskExecutionAction.REQUEUE)
        if (canReassign(task)) actions.add(SupervisorTaskExecutionAction.REASSIGN)
        if (canCancel(task)) actions.add(SupervisorTaskExecutionAction.CANCEL)
        return actions
    }
}

/** 构造严格符合平台 schema 的协调工具参数（不带未声明字段）。 */
object SupervisorTaskActionPayload {
    fun buildRequeueArgs(taskId: String, reason: String, expectedVersion: Int? = null): JSONObject {
        val cleanTaskId = taskId.trim()
        val cleanReason = reason.trim()
        require(cleanTaskId.isNotEmpty()) { "task_id 不能为空" }
        require(cleanReason.isNotEmpty()) { "重排理由不能为空" }
        return JSONObject().apply {
            put("task_id", cleanTaskId)
            put("reason", cleanReason)
            if (expectedVersion != null) put("expected_version", expectedVersion)
        }
    }

    fun buildCancelArgs(taskId: String, reason: String, expectedVersion: Int? = null): JSONObject {
        val cleanTaskId = taskId.trim()
        val cleanReason = reason.trim()
        require(cleanTaskId.isNotEmpty()) { "task_id 不能为空" }
        require(cleanReason.isNotEmpty()) { "取消理由不能为空" }
        return JSONObject().apply {
            put("task_id", cleanTaskId)
            put("reason", cleanReason)
            if (expectedVersion != null) put("expected_version", expectedVersion)
        }
    }

    fun buildReassignArgs(
        taskId: String,
        agentId: String,
        reason: String,
        expectedVersion: Int? = null,
    ): JSONObject {
        val cleanTaskId = taskId.trim()
        val cleanAgentId = agentId.trim()
        val cleanReason = reason.trim()
        require(cleanTaskId.isNotEmpty()) { "task_id 不能为空" }
        require(cleanAgentId.isNotEmpty()) { "新执行者不能为空" }
        require(cleanReason.isNotEmpty()) { "转交理由不能为空" }
        return JSONObject().apply {
            put("task_id", cleanTaskId)
            put("agent", cleanAgentId)
            put("reason", cleanReason)
            if (expectedVersion != null) put("expected_version", expectedVersion)
        }
    }
}

// =========================================================================
// 手机端 Diff 审查最小版模型（与 iOS 端 SupervisorModels.swift 及平台 get_task_diff 对齐）
// =========================================================================

enum class SupervisorDiffSource(val wireValue: String, val displayLabel: String) {
    GITHUB_COMPARE("github_compare", "GitHub Compare"),
    PLATFORM_PATCH("platform_patch", "平台本地 Patch 兜底"),
    UNAVAILABLE("unavailable", "暂无可用 Diff"),
    ;

    companion object {
        fun from(raw: String?): SupervisorDiffSource {
            val normalized = raw?.trim()?.lowercase().orEmpty()
            return values().firstOrNull { it.wireValue == normalized } ?: UNAVAILABLE
        }
    }
}

enum class SupervisorDiffLineKind {
    ADDED,
    REMOVED,
    HUNK,
    CONTEXT,
}

data class SupervisorDiffLine(
    val index: Int,
    val text: String,
    val kind: SupervisorDiffLineKind,
) {
    companion object {
        fun parse(patch: String): List<SupervisorDiffLine> {
            if (patch.isEmpty()) return emptyList()
            return patch.split("\n").mapIndexed { idx, line ->
                val kind = when {
                    line.startsWith("@@") -> SupervisorDiffLineKind.HUNK
                    line.startsWith("+") && !line.startsWith("+++") -> SupervisorDiffLineKind.ADDED
                    line.startsWith("-") && !line.startsWith("---") -> SupervisorDiffLineKind.REMOVED
                    else -> SupervisorDiffLineKind.CONTEXT
                }
                SupervisorDiffLine(index = idx, text = line, kind = kind)
            }
        }
    }
}

data class SupervisorDiffFile(
    val filename: String,
    val status: String = "modified",
    val previousFilename: String? = null,
    val additions: Int = 0,
    val deletions: Int = 0,
    val changes: Int = 0,
    val patch: String = "",
    val patchTruncated: Boolean = false,
    val patchTotalChars: Int = 0,
    val patchReturnedChars: Int = 0,
    val binaryOrOmitted: Boolean = false,
) {
    val statusBadge: String
        get() = when (status.lowercase()) {
            "added" -> "A"
            "removed" -> "D"
            "renamed" -> "R"
            else -> "M"
        }

    val parsedLines: List<SupervisorDiffLine>
        get() = SupervisorDiffLine.parse(patch)
}

data class SupervisorTaskDiff(
    val taskId: String,
    val reviewTaskId: String? = null,
    val reviewState: String? = null,
    val taskKind: String = "work",
    val taskState: String = "",
    val taskVersion: Int? = null,
    val repo: String? = null,
    val base: String = "main",
    val head: String? = null,
    val branch: String? = null,
    val commitSha: String? = null,
    val prUrl: String? = null,
    val source: SupervisorDiffSource = SupervisorDiffSource.UNAVAILABLE,
    val sourceLabel: String = source.displayLabel,
    val fallbackReason: String? = null,
    val canSubmitVerdict: Boolean = false,
    val canDecide: Boolean = false,
    val totalFiles: Int = 0,
    val returnedFiles: Int = 0,
    val filesTruncated: Boolean = false,
    val totalAdditions: Int = 0,
    val totalDeletions: Int = 0,
    val truncated: Boolean = false,
    val truncationReason: String? = null,
    val files: List<SupervisorDiffFile> = emptyList(),
)

object SupervisorTaskDiffJson {
    fun parse(fallbackTaskId: String, root: JSONObject): SupervisorTaskDiff {
        if (root.has("ok") && !root.optBoolean("ok", true)) {
            val detail = listOf("error", "message", "detail")
                .firstNotNullOfOrNull { k ->
                    if (root.isNull(k)) null else root.optString(k, "").trim().takeIf { it.isNotEmpty() }
                } ?: "获取任务 Diff 失败"
            throw IllegalStateException(detail)
        }
        val filesArr = root.optJSONArray("files")
        val files = buildList {
            if (filesArr != null) {
                for (i in 0 until filesArr.length()) {
                    val item = filesArr.optJSONObject(i) ?: continue
                    val filename = optNonBlank(item, "filename") ?: continue
                    val additions = item.optInt("additions", 0)
                    val deletions = item.optInt("deletions", 0)
                    val patch = if (item.isNull("patch")) "" else item.optString("patch", "")
                    add(
                        SupervisorDiffFile(
                            filename = filename,
                            status = optNonBlank(item, "status") ?: "modified",
                            previousFilename = optNonBlank(item, "previous_filename"),
                            additions = additions,
                            deletions = deletions,
                            changes = if (item.has("changes") && !item.isNull("changes")) {
                                item.optInt("changes", additions + deletions)
                            } else {
                                additions + deletions
                            },
                            patch = patch,
                            patchTruncated = item.optBoolean("patch_truncated", false),
                            patchTotalChars = item.optInt("patch_total_chars", patch.length),
                            patchReturnedChars = item.optInt("patch_returned_chars", patch.length),
                            binaryOrOmitted = item.optBoolean("binary_or_omitted", false),
                        ),
                    )
                }
            }
        }
        val source = SupervisorDiffSource.from(optNonBlank(root, "source"))
        val sourceLabel = optNonBlank(root, "source_label") ?: source.displayLabel
        return SupervisorTaskDiff(
            taskId = optNonBlank(root, "task_id") ?: fallbackTaskId,
            reviewTaskId = optNonBlank(root, "review_task_id"),
            reviewState = optNonBlank(root, "review_state"),
            taskKind = optNonBlank(root, "task_kind") ?: "work",
            taskState = optNonBlank(root, "task_state") ?: "",
            taskVersion = if (root.has("task_version") && !root.isNull("task_version")) root.optInt("task_version") else null,
            repo = optNonBlank(root, "repo"),
            base = optNonBlank(root, "base") ?: "main",
            head = optNonBlank(root, "head"),
            branch = optNonBlank(root, "branch"),
            commitSha = optNonBlank(root, "commit_sha"),
            prUrl = optNonBlank(root, "pr_url"),
            source = source,
            sourceLabel = sourceLabel,
            fallbackReason = optNonBlank(root, "fallback_reason"),
            canSubmitVerdict = root.optBoolean("can_submit_verdict", false),
            canDecide = root.optBoolean("can_decide", false),
            totalFiles = root.optInt("total_files", files.size),
            returnedFiles = root.optInt("returned_files", files.size),
            filesTruncated = root.optBoolean("files_truncated", false),
            totalAdditions = root.optInt("total_additions", 0),
            totalDeletions = root.optInt("total_deletions", 0),
            truncated = root.optBoolean("truncated", false),
            truncationReason = optNonBlank(root, "truncation_reason"),
            files = files,
        )
    }

    private fun optNonBlank(obj: JSONObject, key: String): String? {
        if (!obj.has(key) || obj.isNull(key)) return null
        return obj.optString(key, "").trim().takeIf { it.isNotEmpty() }
    }
}

enum class SupervisorReviewVerdict(val wireValue: String, val label: String) {
    APPROVE("approve", "整单批准"),
    CHANGES_REQUESTED("changes_requested", "打回返工"),
}

data class SupervisorReviewVerdictResult(
    val reviewTaskId: String,
    val verdict: SupervisorReviewVerdict,
    val note: String,
)

object SupervisorReviewVerdictInput {
    const val MAX_SUMMARY_CHARS = 2000

    fun validateSummary(rawSummary: String): String {
        val trimmed = rawSummary.trim()
        require(trimmed.isNotEmpty()) { "请填写审查总评" }
        require(trimmed.length <= MAX_SUMMARY_CHARS) { "审查总评不能超过 $MAX_SUMMARY_CHARS 字" }
        return trimmed
    }

    fun buildSubmitVerdictArgs(
        reviewTaskId: String,
        verdict: SupervisorReviewVerdict,
        rawSummary: String,
        executionGeneration: Int? = null,
        executionNonce: String? = null,
    ): JSONObject {
        val cleanTaskId = reviewTaskId.trim()
        require(cleanTaskId.isNotEmpty()) { "审查任务编号不能为空" }
        val cleanSummary = validateSummary(rawSummary)
        return JSONObject().apply {
            put("task_id", cleanTaskId)
            put("verdict", verdict.wireValue)
            put("summary", cleanSummary)
            if (executionGeneration != null) put("execution_generation", executionGeneration)
            if (!executionNonce.isNullOrBlank()) put("execution_nonce", executionNonce)
        }
    }

    fun buildRequestReworkArgs(
        taskId: String,
        rawReason: String,
        expectedVersion: Int? = null,
    ): JSONObject {
        val cleanTaskId = taskId.trim()
        require(cleanTaskId.isNotEmpty()) { "任务编号不能为空" }
        val cleanReason = validateSummary(rawReason)
        return JSONObject().apply {
            put("task_id", cleanTaskId)
            put("reason", cleanReason)
            if (expectedVersion != null && expectedVersion > 0) put("expected_version", expectedVersion)
        }
    }
}
