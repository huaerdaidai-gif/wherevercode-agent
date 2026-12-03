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
) {
    val isNeedsDecision: Boolean
        get() = status.equals("needs_decision", ignoreCase = true)

    val isReviewing: Boolean
        get() = status.equals("reviewing", ignoreCase = true)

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

    private fun nullableBoolean(obj: JSONObject, key: String): Boolean? =
        obj.optBoolean(key).takeIf { obj.has(key) && !obj.isNull(key) }

    private fun parseTask(obj: JSONObject): SupervisorCurrentTask? {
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

/** 看板汇总：席位总数 + 按任务状态计的任务数 + 停摆席位数。 */
data class SupervisorSummary(
    val totalSeats: Int = 0,
    val workingTasks: Int = 0,
    val reviewingTasks: Int = 0,
    val needsDecisionTasks: Int = 0,
    val queuedTasks: Int = 0,
    val stalledSeats: Int = 0,
)

data class SupervisorSnapshot(
    val seats: List<SupervisorSeat>,
    val summary: SupervisorSummary,
    val deviceGroups: List<SupervisorDeviceGroup> = emptyList(),
    val pendingDecisions: List<SupervisorDecisionTask> = emptyList(),
    val pendingReviews: List<SupervisorDecisionTask> = emptyList(),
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

    val isReviewing: Boolean
        get() = state.equals("reviewing", ignoreCase = true)

    val isActionable: Boolean
        get() = isNeedsDecision || isReviewing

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

    fun mergePendingReviews(
        listed: List<SupervisorDecisionTask>,
        seats: List<SupervisorSeat>,
    ): List<SupervisorDecisionTask> {
        val merged = linkedMapOf<String, SupervisorDecisionTask>()
        listed.filter { it.isReviewing }.forEach { merged[it.id] = it }
        seats.forEach { seat ->
            val task = seat.currentTask ?: return@forEach
            if (task.isReviewing && !merged.containsKey(task.id)) {
                merged[task.id] = SupervisorDecisionTask(
                    id = task.id,
                    title = task.title.ifBlank { task.id },
                    state = task.status,
                    assigneeId = seat.id,
                    assigneeName = seat.name,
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

/** 机主对 reviewing 云端任务的代审结论（与平台 submit_result verdict 字段一致）。 */
enum class SupervisorReviewVerdict(val wireValue: String, val label: String) {
    APPROVE("approve", "审查通过"),
    CHANGES_REQUESTED("changes_requested", "要求修改"),
}

/** 平台审查子单（kind=review）快照。 */
data class SupervisorReviewSubtask(
    val id: String,
    val parentId: String? = null,
    val kind: String = "review",
    val state: String = "",
    val assigneeId: String? = null,
    val assigneeName: String? = null,
    val round: Int? = null,
    val version: Int? = null,
    val commit: String? = null,
) {
    val isQueued: Boolean
        get() = state.equals("queued", ignoreCase = true)

    val isClaimed: Boolean
        get() = state.equals("claimed", ignoreCase = true)

    val isActiveForReview: Boolean
        get() = (kind.isBlank() || kind.equals("review", ignoreCase = true)) && (isQueued || isClaimed)
}

/** 领取审查子单后获得的绑定凭证。 */
data class SupervisorReviewClaim(
    val reviewTaskId: String,
    val executionGeneration: Int,
    val executionNonce: String,
    val version: Int? = null,
)

/** 经审查子单提交审查结论的结果。 */
data class SupervisorReviewResult(
    val workTaskId: String,
    val reviewTaskId: String,
    val verdict: SupervisorReviewVerdict,
    val state: String,
    val note: String? = null,
    val executionGeneration: Int? = null,
)

/** 审查参数校验与严格白名单构造（与平台 list_tasks / claim_task / submit_result schema 对齐）。 */
object SupervisorReviewInput {
    const val MAX_FEEDBACK_CHARS = 8000

    fun validateFeedback(rawFeedback: String): String {
        val trimmed = rawFeedback.trim()
        require(trimmed.isNotEmpty()) { "请填写审查意见" }
        require(trimmed.length <= MAX_FEEDBACK_CHARS) { "审查意见不能超过 $MAX_FEEDBACK_CHARS 字" }
        return trimmed
    }

    fun buildListReviewSubtasksArguments(workTaskId: String): JSONObject {
        val cleanId = workTaskId.trim()
        require(cleanId.isNotEmpty()) { "任务编号不能为空" }
        return JSONObject()
            .put("kind", "review")
            .put("parent_task_id", cleanId)
            .put("limit", 20)
    }

    fun buildClaimReviewArguments(
        reviewTaskId: String,
        expectedVersion: Int? = null,
    ): JSONObject {
        val cleanId = reviewTaskId.trim()
        require(cleanId.isNotEmpty()) { "审查子单编号不能为空" }
        val args = JSONObject().put("task_id", cleanId)
        if (expectedVersion != null && expectedVersion > 0) {
            args.put("expected_version", expectedVersion)
        }
        return args
    }

    fun buildSubmitVerdictArguments(
        reviewTaskId: String,
        verdict: SupervisorReviewVerdict,
        rawFeedback: String,
        executionGeneration: Int,
        executionNonce: String,
        expectedVersion: Int? = null,
    ): JSONObject {
        val cleanId = reviewTaskId.trim()
        require(cleanId.isNotEmpty()) { "审查子单编号不能为空" }
        val cleanFeedback = validateFeedback(rawFeedback)
        require(executionGeneration > 0) { "缺少有效的审查子单执行代次（execution_generation）" }
        val cleanNonce = executionNonce.trim()
        require(cleanNonce.isNotEmpty()) { "缺少有效的审查子单执行凭证（execution_nonce）" }
        val args = JSONObject()
            .put("task_id", cleanId)
            .put("verdict", verdict.wireValue)
            .put("summary", cleanFeedback)
            .put("execution_generation", executionGeneration)
            .put("execution_nonce", cleanNonce)
        if (expectedVersion != null && expectedVersion > 0) {
            args.put("expected_version", expectedVersion)
        }
        return args
    }
}

/** 审查子单列表、领取凭证与提交结论的容错 JSON 解析。 */
object SupervisorReviewJson {
    fun parseSubtask(obj: JSONObject): SupervisorReviewSubtask? {
        val id = firstString(obj, listOf("task_id", "id"))
        if (id.isBlank()) return null
        return SupervisorReviewSubtask(
            id = id,
            parentId = firstString(obj, listOf("parent_id", "parent_task_id")).ifBlank { null },
            kind = firstString(obj, listOf("kind")).ifBlank { "review" },
            state = firstString(obj, listOf("state", "status")),
            assigneeId = firstString(obj, listOf("assignee_id", "reviewer_id")).ifBlank { null },
            assigneeName = firstString(obj, listOf("assignee_name", "reviewer_name")).ifBlank { null },
            round = firstNullableInt(obj, listOf("round")),
            version = firstNullableInt(obj, listOf("version")),
            commit = firstString(obj, listOf("commit", "commit_sha")).ifBlank { null },
        )
    }

    fun parseSubtasks(root: JSONObject): List<SupervisorReviewSubtask> {
        val raw = root.optJSONArray("tasks") ?: return emptyList()
        val result = mutableListOf<SupervisorReviewSubtask>()
        for (i in 0 until raw.length()) {
            val item = raw.optJSONObject(i) ?: continue
            parseSubtask(item)?.let(result::add)
        }
        return result
    }

    /** 挑选当前活跃的审查子单：优先 queued，其次 claimed；同状态取轮次最新。 */
    fun pickActiveReviewSubtask(subtasks: List<SupervisorReviewSubtask>): SupervisorReviewSubtask {
        val active = subtasks.filter { it.isActiveForReview }
        val picked = active
            .filter { it.isQueued }
            .maxByOrNull { it.round ?: 0 }
            ?: active.filter { it.isClaimed }.maxByOrNull { it.round ?: 0 }
        return picked ?: throw IllegalStateException("未找到该任务的待审审查子单（可能已完成审查或已作废）")
    }

    fun parseClaim(fallbackReviewTaskId: String, root: JSONObject): SupervisorReviewClaim {
        if (root.has("ok") && !root.isNull("ok") && !root.optBoolean("ok", true)) {
            val detail = firstString(root, listOf("error", "message", "detail")).ifBlank { "领取审查子单失败" }
            throw IllegalStateException(detail)
        }
        val taskObj = root.optJSONObject("task")
        val reviewId = taskObj?.let { firstString(it, listOf("task_id", "id")) }?.ifBlank { null }
            ?: fallbackReviewTaskId
        val generation = firstNullableInt(root, listOf("execution_generation"))
            ?: taskObj?.let { firstNullableInt(it, listOf("execution_generation", "attempt")) }
            ?: 0
        val nonce = firstString(root, listOf("execution_nonce"))
        if (generation <= 0 || nonce.isBlank()) {
            throw IllegalStateException(
                "平台未签发本次审查子单的执行凭证（execution_generation/execution_nonce），可能该审查子单已被其他会话领取；请等待租约过期或使用原会话提交",
            )
        }
        val version = taskObj?.let { firstNullableInt(it, listOf("version")) }
            ?: firstNullableInt(root, listOf("version"))
        return SupervisorReviewClaim(
            reviewTaskId = reviewId,
            executionGeneration = generation,
            executionNonce = nonce,
            version = version,
        )
    }

    fun parseSubmitResult(
        workTaskId: String,
        reviewTaskId: String,
        verdict: SupervisorReviewVerdict,
        executionGeneration: Int,
        root: JSONObject,
    ): SupervisorReviewResult {
        if (root.has("ok") && !root.isNull("ok") && !root.optBoolean("ok", true)) {
            val detail = firstString(root, listOf("error", "message", "detail")).ifBlank { "平台拒绝了本次审查结论" }
            throw IllegalStateException(detail)
        }
        val state = firstString(root, listOf("state")).ifBlank { "done" }
        val note = firstString(root, listOf("note")).ifBlank { null }
        return SupervisorReviewResult(
            workTaskId = workTaskId,
            reviewTaskId = reviewTaskId,
            verdict = verdict,
            state = state,
            note = note,
            executionGeneration = executionGeneration,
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

    private fun firstNullableInt(obj: JSONObject, keys: List<String>): Int? {
        for (key in keys) {
            if (obj.has(key) && !obj.isNull(key)) {
                val value = obj.optInt(key, Int.MIN_VALUE)
                if (value != Int.MIN_VALUE) return value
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
