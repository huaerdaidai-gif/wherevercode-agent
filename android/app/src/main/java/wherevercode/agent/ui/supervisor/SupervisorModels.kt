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
) {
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
) {
    val verifiedProgressPercent: Int?
        get() = currentTask?.verifiedProgressPercent ?: stepsTotal?.takeIf { it > 0 }?.let { total ->
            stepsDone?.takeIf { it in 0..total }?.let { done -> kotlin.math.round(100.0 * done / total).toInt() }
        }

    val displayTurnState: String?
        get() = turnState?.takeIf { it.isNotBlank() } ?: currentTask?.turnState?.takeIf { it.isNotBlank() }
            ?: currentTask?.let(::mapTaskStatusToTurnState) ?: if (currentTask == null) "idle" else null

    val displayStage: String?
        get() = stage?.takeIf { it.isNotBlank() } ?: currentTask?.stage?.takeIf { it.isNotBlank() }

    fun isStalled(now: Double): Boolean {
        val progressAt = currentTask?.lastProgressAt ?: return false
        return now - progressAt > SupervisorSpec.STALLED_AFTER_SECONDS
    }

    fun isLeaseExpiring(now: Double): Boolean {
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
        val raw: JSONArray = root.optJSONArray("seats") ?: return emptyList()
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
        val task = obj.optJSONObject("current_task")?.let(::parseTask)
        return SupervisorSeat(
            id = id,
            name = firstString(obj, listOf("seat_name", "agent_name", "name")).ifBlank { id },
            presenceState = presence?.let { firstString(it, listOf("state", "status")) }.takeIf { !it.isNullOrBlank() },
            lastActionAt = presence?.let { firstDouble(it, listOf("last_action_at", "last_seen", "last_action_at_epoch")) },
            currentTask = task,
            queuedCount = firstInt(obj, listOf("queued_count", "queued")),
            turnState = firstString(obj, listOf("turn_state")).ifBlank { null },
            stage = firstString(obj, listOf("stage")).ifBlank { null },
            deviceId = firstString(obj, listOf("device_id")).ifBlank { null },
            deviceName = firstString(obj, listOf("device_name")).ifBlank { null },
            lastReportAt = firstDouble(obj, listOf("last_report_at")),
            stepsTotal = firstNullableInt(obj, listOf("steps_total")),
            stepsDone = firstNullableInt(obj, listOf("steps_done")),
        )
    }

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
            turnState = firstString(obj, listOf("turn_state")).ifBlank { null },
            stage = firstString(obj, listOf("stage")).ifBlank { null },
            stepsTotal = firstNullableInt(obj, listOf("steps_total")),
            stepsDone = firstNullableInt(obj, listOf("steps_done")),
            currentStep = firstString(obj, listOf("current_step")).ifBlank { null },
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

/** V5 与本地 TaskStates 到监督轮次的只读展示映射。 */
private fun mapTaskStatusToTurnState(task: SupervisorCurrentTask): String? = when (task.status.lowercase()) {
    // A queued task is not known to be dispatched to this seat. Reserve
    // "dispatched" for explicit assignment/requeue evidence.
    "queued" -> "idle"
    "claimed" -> if ((task.stepsDone ?: 0) > 0 || !task.currentStep.isNullOrBlank()) "running" else "accepted"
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
)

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
