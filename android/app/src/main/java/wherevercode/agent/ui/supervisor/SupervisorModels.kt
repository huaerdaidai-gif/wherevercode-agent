package wherevercode.agent.ui.supervisor

import org.json.JSONArray
import org.json.JSONObject

/**
 * 席位监督卡数据模型。字段口径与 iOS SwiftUI 版本一致；解析对旧服务端缺字段容错，
 * 未知状态保持 null，不伪造在线、不伪造任务进度。
 */
object SupervisorSpec {
    const val STALLED_AFTER_SECONDS = 300.0
    const val LEASE_EXPIRING_BEFORE_SECONDS = 600.0
}

data class SupervisorSeatIdRenameResult(
    val oldId: String,
    val newId: String,
    val aliasExpiresAt: String,
)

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
    val latestProgressText: String? = null,
    val round: Int? = null,
    val updatedMinutesAgo: Int? = null,
    val taskStalled: Boolean = false,
    val taskStalledMinutes: Int = 0,
) {
    /** 逐单行文案：状态/轮次/距今/停摆（服务端 tasks 口径）。 */
    fun supervisionLine(): String {
        val parts = mutableListOf(status.ifBlank { "unknown" })
        (assigneeName ?: assigneeId)?.takeIf { it.isNotBlank() }?.let { parts += it }
        round?.let { parts += "round $it" }
        updatedMinutesAgo?.let { parts += "${it} 分钟前更新" }
        if (taskStalled) parts += "停摆 $taskStalledMinutes 分钟"
        return parts.joinToString(" · ")
    }
    val isNeedsDecision: Boolean
        get() = status.equals("needs_decision", ignoreCase = true)

    val verifiedProgressPercent: Int?
        get() = stepsTotal?.takeIf { it > 0 }?.let { total ->
            stepsDone?.takeIf { it in 0..total }?.let { done -> kotlin.math.round(100.0 * done / total).toInt() }
        }
}

/** 服务端五类任务计数（与 iOS 同口径）：排队/待审/僵尸/在办/待决，互不串算。 */
data class SupervisorTaskCounts(
    val queuedWork: Int = 0,
    val pendingReview: Int = 0,
    val zombieSubtask: Int = 0,
    val inProgress: Int = 0,
    val needsDecision: Int = 0,
) {
    operator fun plus(o: SupervisorTaskCounts) = SupervisorTaskCounts(
        queuedWork + o.queuedWork, pendingReview + o.pendingReview,
        zombieSubtask + o.zombieSubtask, inProgress + o.inProgress,
        needsDecision + o.needsDecision)
}

/** 派单全流程时间线事件（服务端 task_events 原文，含 pack/review 子单）。 */
data class SupervisorTimelineEvent(
    val seq: Long,
    val taskId: String,
    val at: Double?,
    val who: String,
    val kind: String,
    val text: String,
)

/** 一张单的全流程：派单到审查结论，交单后不消失。 */
data class SupervisorTimelineTask(
    val id: String,
    val title: String,
    val state: String,
    val role: String,
    val updatedAt: Double?,
    val verdict: String? = null,
    val events: List<SupervisorTimelineEvent> = emptyList(),
    val eventsTruncated: Boolean = false,
)

data class SupervisorSeat(
    val id: String,
    val name: String,
    val presenceState: String?,
    val lastActionAt: Double?,
    val currentTask: SupervisorCurrentTask?,
    val queuedCount: Int,
    val reviewingCount: Int = 0,
    val reviewingTasks: List<SupervisorCurrentTask> = emptyList(),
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
    val stalledMinutes: Int = 0,
    val cardLeaseExpiring: Boolean? = null,
    val lastToolName: String? = null,
    val activitySummary: String? = null,
    val reportStatus: String? = null,
    val taskCounts: SupervisorTaskCounts = SupervisorTaskCounts(
        queuedWork = queuedCount, pendingReview = reviewingCount),
    val blockedCount: Int = 0,
    val quotaText: String? = null,
    val wakeMethod: String? = null,
    val latestDeliveryText: String? = null,
    val anomalyCount: Int = 0,
    val anomalyText: String? = null,
    val reviewerText: String? = null,
    val taskTimeline: List<SupervisorTimelineTask> = emptyList(),
    val tasks: List<SupervisorCurrentTask> = emptyList(),
) {
    /** 实时展示该席位当前在干什么；无任何汇报时返回 null（绝不编造）。 */
    fun liveDoingText(liveItem: SupervisionLiveFeedItem? = null): String? {
        liveItem?.displayText?.takeIf { it.isNotBlank() }?.let { return it }
        currentStep?.takeIf { it.isNotBlank() }?.let { return it }
        progressMessage?.takeIf { it.isNotBlank() }?.let { return it }
        currentTask?.latestProgressText?.takeIf { it.isNotBlank() }?.let { return it }
        activitySummary?.takeIf { it.isNotBlank() }?.let { return it }
        lastToolName?.takeIf { it.isNotBlank() }?.let { return "调用工具 $it" }
        return null
    }

    /** 云席或静默席位未上报进度/工具/轮次时，如实标注无汇报。 */
    fun isUnreported(liveItem: SupervisionLiveFeedItem? = null): Boolean {
        if (liveDoingText(liveItem) != null) return false
        if (reportStatus.equals("no_report", ignoreCase = true)) return true
        return currentTask != null
    }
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

    /** 服务端 stalled_minutes 优先；旧服务端缺字段时按最后进度本地推导。 */
    fun stalledText(now: Double): String? {
        if (!isStalled(now)) return null
        val minutes = stalledMinutes.takeIf { it > 0 }
            ?: currentTask?.lastProgressAt?.let { ((now - it) / 60.0).toInt() }
            ?: 0
        return "停摆 $minutes 分钟"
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
            queuedCount = parseTaskCounts(obj, task).queuedWork,
            reviewingCount = parseTaskCounts(obj, task).pendingReview,
            taskCounts = parseTaskCounts(obj, task),
            reviewingTasks = obj.optJSONArray("reviewing_tasks")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::parseTask) }
            } ?: emptyList(),
            tasks = parseSupervisionTasks(obj, task),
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
            stalledMinutes = maxOf(0, firstNullableInt(obj, listOf("stalled_minutes")) ?: 0),
            cardLeaseExpiring = obj.optBoolean("lease_expiring").takeIf { obj.has("lease_expiring") && !obj.isNull("lease_expiring") },
            lastToolName = presence?.let { firstString(it, listOf("last_tool", "tool_name")) }?.ifBlank { null },
            activitySummary = firstString(obj, listOf("activity_summary")).ifBlank { null },
            reportStatus = firstString(obj, listOf("report_status")).ifBlank { null },
            blockedCount = maxOf(0, firstNullableInt(obj, listOf("blocked_count"))
                ?: obj.optJSONArray("blocked_tasks")?.length() ?: 0),
            quotaText = obj.optJSONObject("quota")?.let {
                firstString(it, listOf("quota_text")).ifBlank { null } },
            wakeMethod = firstString(obj, listOf("wake_method")).ifBlank { null },
            latestDeliveryText = obj.optJSONObject("latest_delivery")?.let { d ->
                listOf(firstString(d, listOf("title")), firstString(d, listOf("verdict", "state")))
                    .filter { it.isNotBlank() }.joinToString(" · ").ifBlank { null } },
            anomalyCount = maxOf(0, firstNullableInt(obj, listOf("anomaly_count"))
                ?: obj.optJSONArray("anomalies")?.length() ?: 0),
            anomalyText = obj.optJSONArray("anomalies")?.optJSONObject(0)?.let { a ->
                listOf(firstString(a, listOf("type")), firstString(a, listOf("reason")))
                    .filter { it.isNotBlank() }.joinToString(" · ").ifBlank { null } },
            reviewerText = obj.optJSONArray("reviewing_tasks")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    .firstNotNullOfOrNull { t ->
                        firstString(t, listOf("reviewer_id")).ifBlank { null }?.let { r ->
                            if (t.optBoolean("review_consistent", true)) r else "$r（不一致）" } } },
            taskTimeline = parseTaskTimeline(obj),
        )
    }


    /** 逐单列表：服务端 tasks 优先去重；旧服务端回落 current+reviewing。 */
    internal fun parseSupervisionTasks(
        obj: JSONObject, current: SupervisorCurrentTask?,
    ): List<SupervisorCurrentTask> {
        val parsed = obj.optJSONArray("tasks")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::parseTask) }
        } ?: emptyList()
        val source = parsed.ifEmpty {
            listOfNotNull(current) + (obj.optJSONArray("reviewing_tasks")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::parseTask) }
            } ?: emptyList())
        }
        return source.distinctBy { it.id }
    }

    /** task_timeline 解析：旧服务端缺字段时空表，不伪造流程。 */
    internal fun parseTaskTimeline(obj: JSONObject): List<SupervisorTimelineTask> {
        val arr = obj.optJSONArray("task_timeline") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val t = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = firstString(t, listOf("task_id", "id"))
            if (id.isBlank()) return@mapNotNull null
            val eventsArr = t.optJSONArray("events")
            val events = if (eventsArr == null) emptyList() else
                (0 until eventsArr.length()).mapNotNull { j ->
                    val e = eventsArr.optJSONObject(j) ?: return@mapNotNull null
                    SupervisorTimelineEvent(
                        seq = e.optLong("seq"),
                        taskId = firstString(e, listOf("task_id")),
                        at = firstDouble(e, listOf("at")),
                        who = firstString(e, listOf("who")),
                        kind = firstString(e, listOf("kind")),
                        text = firstString(e, listOf("text")),
                    )
                }
            SupervisorTimelineTask(
                id = id,
                title = firstString(t, listOf("title")),
                state = firstString(t, listOf("state", "status")),
                role = firstString(t, listOf("role")),
                updatedAt = firstDouble(t, listOf("updated_at")),
                verdict = firstString(t, listOf("verdict")).ifBlank { null },
                events = events,
                eventsTruncated = t.optBoolean("events_truncated", false),
            )
        }
    }

    /** task_counts 优先，平铺 *_count 次之，旧字段最后；异常/负数 fail-safe。 */
    internal fun parseTaskCounts(obj: JSONObject, task: SupervisorCurrentTask? = null): SupervisorTaskCounts {
        val counts = obj.optJSONObject("task_counts")
        // 旧服务端可能只有 turn.state（无 task_counts/current_task）：running 计在办、
        // reviewing 计待审；stale/paused 时 displayTurnState 已覆盖，不再计入。
        val turn = obj.optJSONObject("turn")
        val turnState = if (turn?.optBoolean("stale", false) == true ||
            turn?.optBoolean("paused", false) == true) null
            else (turn?.let { firstString(it, listOf("state")) }?.ifBlank { null }
                ?: task?.turnState)?.lowercase()
        fun pick(key: String, flat: String, legacy: () -> Int): Int {
            val raw = counts?.let { firstNullableInt(it, listOf(key)) }
                ?: firstNullableInt(obj, listOf(flat))
            return maxOf(0, raw ?: legacy())
        }
        return SupervisorTaskCounts(
            queuedWork = pick("queued_work", "queued_work_count") {
                firstInt(obj, listOf("queued_count", "queued")) },
            pendingReview = pick("pending_review", "pending_review_count") {
                maxOf(firstInt(obj, listOf("reviewing_count")),
                    obj.optJSONArray("reviewing_tasks")?.length() ?: 0,
                    if (task?.status.equals("reviewing", ignoreCase = true) ||
                        turnState == "reviewing") 1 else 0) },
            zombieSubtask = pick("zombie_subtask", "zombie_subtask_count") { 0 },
            inProgress = pick("in_progress", "in_progress_count") {
                if (task?.status.equals("claimed", ignoreCase = true) ||
                    turnState == "running") 1 else 0 },
            needsDecision = pick("needs_decision", "needs_decision_count") {
                if (task?.isNeedsDecision == true) 1 else 0 },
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
        val obj = root.optJSONObject("summary")
        val hasCounts = root.optJSONObject("task_counts") != null ||
            obj?.optJSONObject("task_counts") != null ||
            listOf("queued_work_count", "pending_review_count", "zombie_subtask_count",
                "in_progress_count", "needs_decision_count").any {
                root.has(it) || obj?.has(it) == true }
        if (obj == null && !hasCounts && !root.has("seat_count")) return null
        // 顶层 task_counts（服务端 supervision_card）优先于 summary 内嵌。
        val flatKeys = listOf("queued_work_count", "pending_review_count", "zombie_subtask_count",
            "in_progress_count", "needs_decision_count")
        val counts = when {
            root.optJSONObject("task_counts") != null || flatKeys.any { root.has(it) } ->
                parseTaskCounts(root)
            obj != null && (obj.optJSONObject("task_counts") != null ||
                flatKeys.any { obj.has(it) }) ->
                parseTaskCounts(obj)
            else -> null
        }
        val s = obj ?: root
        val countsSource = when {
            root.optJSONObject("task_counts") != null || flatKeys.any { root.has(it) } -> root
            obj != null && (obj.optJSONObject("task_counts") != null ||
                flatKeys.any { obj.has(it) }) -> obj
            else -> null
        }
        val missingFields = SupervisorSummary.ALL_TASK_COUNT_FIELDS.filter { key ->
            val nested = countsSource?.optJSONObject("task_counts")
                ?.let { firstNullableInt(it, listOf(key)) }
            val flat = countsSource?.let { firstNullableInt(it, listOf(key + "_count")) }
            (nested ?: flat)?.let { it < 0 } ?: true
        }
        return SupervisorSummary(
            totalSeats = firstInt(s, listOf("total_seats", "seat_count")),
            workingTasks = counts?.inProgress ?: firstInt(s, listOf("working_tasks")),
            reviewingTasks = counts?.pendingReview ?: firstInt(s, listOf("reviewing_tasks")),
            needsDecisionTasks = counts?.needsDecision
                ?: firstInt(s, listOf("needs_decision_tasks")),
            queuedTasks = counts?.queuedWork ?: firstInt(s, listOf("queued_tasks")),
            zombieTasks = counts?.zombieSubtask ?: 0,
            stalledSeats = firstInt(s, listOf("stalled_seats", "stalled_count")),
            blockedTasks = maxOf(0, firstNullableInt(root, listOf("blocked_count"))
                ?: firstNullableInt(s, listOf("blocked_count")) ?: 0),
            leaseExpiringSeats = maxOf(0, firstNullableInt(root, listOf("lease_expiring_count"))
                ?: firstNullableInt(s, listOf("lease_expiring_count")) ?: 0),
            quotaSeats = root.optJSONArray("cards")?.let { arr ->
                (0 until arr.length()).count { i ->
                    arr.optJSONObject(i)?.optJSONObject("quota")
                        ?.let { firstString(it, listOf("quota_text")).isNotBlank() } == true } } ?: 0,
            wakeSeats = root.optJSONArray("cards")?.let { arr ->
                (0 until arr.length()).count { i ->
                    arr.optJSONObject(i)?.let {
                        firstString(it, listOf("wake_method")).isNotBlank() } == true } } ?: 0,
            anomalyTasks = maxOf(0, firstNullableInt(root, listOf("anomaly_count"))
                ?: firstNullableInt(s, listOf("anomaly_count")) ?: 0),
            hasTaskCounts = counts != null,
            missingTaskCountFields = missingFields,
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
            assigneeId = firstString(obj, listOf("display_assignee_id", "assignee_id")).ifBlank { null },
            assigneeName = firstString(obj, listOf("assignee", "display_assignee_name", "assignee_name")).ifBlank { null },
            latestProgressText = firstString(obj, listOf("latest_progress_text")).ifBlank { null },
            round = firstNullableInt(obj, listOf("round")),
            updatedMinutesAgo = firstNullableInt(obj, listOf("updated_minutes_ago")),
            taskStalled = obj.optBoolean("stalled", false),
            taskStalledMinutes = maxOf(0, firstNullableInt(obj, listOf("stalled_minutes")) ?: 0),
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

/** WhereverCode 与本地 TaskStates 到监督轮次的只读展示映射。 */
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
    "running" -> "在办"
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
    WORKING("在办", 4),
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

/** 进度新鲜度 0..1：最后进度距今越久越低，300 秒归零。不是完成百分比。 */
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
    WORKING("在办"),
    WAITING("等待"),
    REVIEWING("待审"),
    ZOMBIE("僵尸"),
    NEEDS_DECISION("待决"),
    QUEUED("排队"),
    STALLED("停摆"),
    BLOCKED("阻塞"),
    LEASE("租约"),
    QUOTA("额度"),
    WAKE("唤醒"),
    ANOMALY("异常");

    fun includes(state: SupervisorSeatState): Boolean = when (this) {
        ALL -> true
        ABNORMAL -> state.isAbnormal
        WORKING -> state == SupervisorSeatState.WORKING || state == SupervisorSeatState.LEASE_EXPIRING
        WAITING -> state == SupervisorSeatState.REVIEWING ||
            state == SupervisorSeatState.NEEDS_DECISION ||
            state == SupervisorSeatState.QUEUED
        REVIEWING -> state == SupervisorSeatState.REVIEWING
        ZOMBIE -> false
        NEEDS_DECISION -> state == SupervisorSeatState.NEEDS_DECISION
        QUEUED -> state == SupervisorSeatState.QUEUED
        STALLED -> state == SupervisorSeatState.STALLED
        BLOCKED, LEASE, QUOTA, WAKE, ANOMALY -> false
    }

    fun includes(seat: SupervisorSeat, now: Double): Boolean = when (this) {
        // 五类筛选以 task_counts 为准：当前任务不一定是待审/待决任务，多任务不得漏筛。
        REVIEWING -> seat.taskCounts.pendingReview > 0
        ZOMBIE -> seat.taskCounts.zombieSubtask > 0
        NEEDS_DECISION -> seat.taskCounts.needsDecision > 0
        WAITING -> seat.taskCounts.pendingReview > 0 ||
            seat.taskCounts.needsDecision > 0 || seat.taskCounts.queuedWork > 0
        QUEUED -> seat.taskCounts.queuedWork > 0
        STALLED -> seat.isStalled(now)
        BLOCKED -> seat.blockedCount > 0
        LEASE -> seat.isLeaseExpiring(now)
        QUOTA -> seat.quotaText != null
        WAKE -> seat.wakeMethod != null
        ANOMALY -> seat.anomalyCount > 0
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
    WORKING("在办", SupervisorFilter.WORKING),
    REVIEWING("待审", SupervisorFilter.REVIEWING),
    NEEDS_DECISION("待决", SupervisorFilter.NEEDS_DECISION),
    QUEUED("排队", SupervisorFilter.QUEUED),
    STALLED("停摆", SupervisorFilter.STALLED),
    BLOCKED("阻塞", SupervisorFilter.BLOCKED),
    ZOMBIE("僵尸", SupervisorFilter.ZOMBIE),
    LEASE("租约", SupervisorFilter.LEASE),
    QUOTA("额度", SupervisorFilter.QUOTA),
    WAKE("唤醒", SupervisorFilter.WAKE),
    ANOMALY("异常", SupervisorFilter.ANOMALY);

    fun count(summary: SupervisorSummary): Int = when (this) {
        TOTAL_SEATS -> summary.totalSeats
        WORKING -> summary.workingTasks
        REVIEWING -> summary.reviewingTasks
        NEEDS_DECISION -> summary.needsDecisionTasks
        QUEUED -> summary.queuedTasks
        ZOMBIE -> summary.zombieTasks
        STALLED -> summary.stalledSeats
        BLOCKED -> summary.blockedTasks
        LEASE -> summary.leaseExpiringSeats
        QUOTA -> summary.quotaSeats
        WAKE -> summary.wakeSeats
        ANOMALY -> summary.anomalyTasks
    }

    fun isSelected(activeFilter: SupervisorFilter): Boolean = activeFilter == targetFilter

    companion object {
        fun forFilter(filter: SupervisorFilter): SupervisorSummaryItem = when (filter) {
            SupervisorFilter.ALL -> TOTAL_SEATS
            SupervisorFilter.WORKING -> WORKING
            SupervisorFilter.REVIEWING -> REVIEWING
            SupervisorFilter.ZOMBIE -> ZOMBIE
            SupervisorFilter.NEEDS_DECISION -> NEEDS_DECISION
            SupervisorFilter.WAITING -> QUEUED
            SupervisorFilter.ABNORMAL -> STALLED
            SupervisorFilter.QUEUED -> QUEUED
            SupervisorFilter.STALLED -> STALLED
            SupervisorFilter.BLOCKED -> BLOCKED
            SupervisorFilter.LEASE -> LEASE
            SupervisorFilter.QUOTA -> QUOTA
            SupervisorFilter.WAKE -> WAKE
            SupervisorFilter.ANOMALY -> ANOMALY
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
    val zombieTasks: Int = 0,
    val stalledSeats: Int = 0,
    val blockedTasks: Int = 0,
    val leaseExpiringSeats: Int = 0,
    val quotaSeats: Int = 0,
    val wakeSeats: Int = 0,
    val anomalyTasks: Int = 0,
    val hasTaskCounts: Boolean = false,
    /** 服务端五类计数中缺失/无效的字段；非空时对应格为未知，不得当完整计数。 */
    val missingTaskCountFields: List<String> = ALL_TASK_COUNT_FIELDS,
) {
    val taskCounts: SupervisorTaskCounts get() = SupervisorTaskCounts(
        queuedTasks, reviewingTasks, zombieTasks, workingTasks, needsDecisionTasks)
    val missingTaskCountsText: String? get() = missingTaskCountFields
        .takeIf { it.isNotEmpty() }
        ?.joinToString("、", prefix = "服务端计数未知：", postfix = "（回退值不作完整计数）")

    companion object {
        val ALL_TASK_COUNT_FIELDS: List<String> = listOf(
            "queued_work", "pending_review", "zombie_subtask", "in_progress", "needs_decision")
    }
}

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
            "cancelled" -> "已停止"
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
 * 动作可用性矩阵（按任务状态与租约/裁定原因显隐，与 server/wherevercode coordinator_* 规则同口径）。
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

// Whole-task diff review MVP contract.
enum class SupervisorDiffSource(val wireValue: String, val displayLabel: String) {
    GITHUB_COMPARE("github_compare", "GitHub Compare"),
    PLATFORM_PATCH("platform_patch", "平台本地 Patch 兜底"),
    UNAVAILABLE("unavailable", "暂无可用 Diff");
    companion object { fun from(raw: String?): SupervisorDiffSource = values().firstOrNull { it.wireValue == raw?.trim()?.lowercase() } ?: UNAVAILABLE }
}

enum class SupervisorDiffLineKind { ADDED, REMOVED, HUNK, CONTEXT }

data class SupervisorDiffLine(val index: Int, val text: String, val kind: SupervisorDiffLineKind) {
    companion object {
        fun parse(patch: String): List<SupervisorDiffLine> = if (patch.isEmpty()) emptyList() else patch.split("\\n").mapIndexed { index, text ->
            val kind = when { text.startsWith("@@") -> SupervisorDiffLineKind.HUNK; text.startsWith("+") && !text.startsWith("+++") -> SupervisorDiffLineKind.ADDED; text.startsWith("-") && !text.startsWith("---") -> SupervisorDiffLineKind.REMOVED; else -> SupervisorDiffLineKind.CONTEXT }
            SupervisorDiffLine(index, text, kind)
        }
    }
}

data class SupervisorDiffFile(
    val filename: String, val status: String = "modified", val previousFilename: String? = null,
    val additions: Int = 0, val deletions: Int = 0, val changes: Int = additions + deletions,
    val patch: String = "", val patchTruncated: Boolean = false, val patchTotalChars: Int = patch.length,
    val patchReturnedChars: Int = patch.length, val binaryOrOmitted: Boolean = false
) { val statusBadge get() = when (status.lowercase()) { "added" -> "A"; "removed" -> "D"; "renamed" -> "R"; else -> "M" }; val parsedLines get() = SupervisorDiffLine.parse(patch) }

data class SupervisorTaskDiff(
    val taskId: String, val reviewTaskId: String? = null, val reviewState: String? = null,
    val taskKind: String = "work", val taskState: String = "", val taskVersion: Int? = null,
    val repo: String? = null, val base: String = "main", val head: String? = null, val branch: String? = null,
    val commitSha: String? = null, val prUrl: String? = null, val source: SupervisorDiffSource = SupervisorDiffSource.UNAVAILABLE,
    val sourceLabel: String = source.displayLabel, val fallbackReason: String? = null,
    val canSubmitVerdict: Boolean = false, val canDecide: Boolean = false, val totalFiles: Int = 0,
    val returnedFiles: Int = 0, val filesTruncated: Boolean = false, val totalAdditions: Int = 0,
    val totalDeletions: Int = 0, val truncated: Boolean = false, val truncationReason: String? = null,
    val files: List<SupervisorDiffFile> = emptyList()
)

object SupervisorTaskDiffJson {
    fun parse(fallbackTaskId: String, root: JSONObject): SupervisorTaskDiff {
        if (root.has("ok") && !root.optBoolean("ok", true)) throw IllegalStateException(root.optString("error").ifBlank { root.optString("message", "获取任务 Diff 失败") })
        val files = buildList { root.optJSONArray("files")?.let { array -> for (i in 0 until array.length()) { val item = array.optJSONObject(i) ?: continue; val name = item.optString("filename").trim(); if (name.isEmpty()) continue; val add = item.optInt("additions", 0); val del = item.optInt("deletions", 0); val patch = if (item.isNull("patch")) "" else item.optString("patch"); add(SupervisorDiffFile(name, item.optString("status", "modified"), item.optString("previous_filename").ifBlank { null }, add, del, item.optInt("changes", add + del), patch, item.optBoolean("patch_truncated"), item.optInt("patch_total_chars", patch.length), item.optInt("patch_returned_chars", patch.length), item.optBoolean("binary_or_omitted"))) } } }
        return SupervisorTaskDiff(taskId = root.optString("task_id", fallbackTaskId), reviewTaskId = root.optString("review_task_id").ifBlank { null }, reviewState = root.optString("review_state").ifBlank { null }, taskKind = root.optString("task_kind", "work"), taskState = root.optString("task_state"), taskVersion = if (root.has("task_version") && !root.isNull("task_version")) root.optInt("task_version") else null, repo = root.optString("repo").ifBlank { null }, base = root.optString("base", "main"), head = root.optString("head").ifBlank { null }, branch = root.optString("branch").ifBlank { null }, commitSha = root.optString("commit_sha").ifBlank { null }, prUrl = root.optString("pr_url").ifBlank { null }, source = SupervisorDiffSource.from(root.optString("source")), sourceLabel = root.optString("source_label").ifBlank { SupervisorDiffSource.from(root.optString("source")).displayLabel }, fallbackReason = root.optString("fallback_reason").ifBlank { null }, canSubmitVerdict = root.optBoolean("can_submit_verdict"), canDecide = root.optBoolean("can_decide"), totalFiles = root.optInt("total_files", files.size), returnedFiles = root.optInt("returned_files", files.size), filesTruncated = root.optBoolean("files_truncated"), totalAdditions = root.optInt("total_additions"), totalDeletions = root.optInt("total_deletions"), truncated = root.optBoolean("truncated"), truncationReason = root.optString("truncation_reason").ifBlank { null }, files = files)
    }
}

enum class SupervisorReviewVerdict(val wireValue: String, val label: String) { APPROVE("approve", "整单批准"), CHANGES_REQUESTED("changes_requested", "打回返工") }

data class SupervisorReviewVerdictResult(val reviewTaskId: String, val verdict: SupervisorReviewVerdict, val note: String)

object SupervisorReviewVerdictInput {
    const val MAX_SUMMARY_CHARS = 2000
    fun validateSummary(raw: String): String = raw.trim().also { require(it.isNotEmpty()) { "请填写审查总评" }; require(it.length <= MAX_SUMMARY_CHARS) { "审查总评不能超过 $MAX_SUMMARY_CHARS 字" } }
    fun buildSubmitVerdictArgs(reviewTaskId: String, verdict: SupervisorReviewVerdict, rawSummary: String, executionGeneration: Int? = null, executionNonce: String? = null) = JSONObject().apply { put("task_id", reviewTaskId.trim().also { require(it.isNotEmpty()) { "审查任务编号不能为空" } }); put("verdict", verdict.wireValue); put("summary", validateSummary(rawSummary)); if (executionGeneration != null) put("execution_generation", executionGeneration); if (!executionNonce.isNullOrBlank()) put("execution_nonce", executionNonce) }
    fun buildRequestReworkArgs(taskId: String, rawReason: String, expectedVersion: Int? = null) = JSONObject().apply { put("task_id", taskId.trim().also { require(it.isNotEmpty()) { "任务编号不能为空" } }); put("reason", validateSummary(rawReason)); if (expectedVersion != null && expectedVersion > 0) put("expected_version", expectedVersion) }
}
