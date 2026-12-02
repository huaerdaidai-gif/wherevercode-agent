package wherevercode.agent.ui.supervisor

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import wherevercode.agent.core.agent.PlatformChannelMcpTransport

/**
 * 平台组合取数（与 iOS 同口径）：频道名册（在场）+ list_tasks
 * （当前任务/排队/状态汇总）。传输层本地优先：远程未配全时回落本地平台。
 */
class PlatformSupervisorProvider(
    private val transport: PlatformChannelMcpTransport,
    private val preferredChannelId: String = "",
) : SupervisorDataProvider {

    @Volatile
    private var chosenChannelId: String = ""

    override suspend fun loadSnapshot(): SupervisorSnapshot = withContext(Dispatchers.IO) {
        val channels = transport.listChannels()
        val channel = channels.firstOrNull { it.id == preferredChannelId }
            ?: channels.firstOrNull { it.kind != "dm" }
        chosenChannelId = channel?.id ?: ""

        val result = transport.callTool("list_tasks", JSONObject())
        val tasks = parseTasks(result)

        val seats = mutableListOf<SupervisorSeat>()
        val seen = mutableSetOf<String>()
        for (participant in channel?.participantDetails ?: emptyList()) {
            if (participant.isAgent == false) continue
            seen.add(participant.agentId)
            seats.add(
                makeSeat(
                    id = participant.agentId,
                    name = participant.agentName,
                    presenceState = participant.presenceState,
                    lastActionAt = participant.presenceLastSeen,
                    tasks = tasks,
                ),
            )
        }
        // 名册里没有、但持有活跃任务的席位也上看板（名册滞后时不漏人）。
        for (holderId in tasks.filter { it.isActive }.mapNotNull { it.holderId }.toSet()) {
            if (holderId in seen) continue
            val holderTasks = tasks.filter { it.holderId == holderId }
            seats.add(
                makeSeat(
                    id = holderId,
                    name = holderTasks.firstOrNull()?.holderName ?: holderId,
                    presenceState = null,
                    lastActionAt = null,
                    tasks = tasks,
                ),
            )
        }

        val now = System.currentTimeMillis() / 1000.0
        SupervisorSnapshot(
            seats = seats,
            summary = SupervisorSummary(
                totalSeats = seats.size,
                workingTasks = tasks.count { it.state == "claimed" },
                reviewingTasks = tasks.count { it.state == "reviewing" },
                needsDecisionTasks = tasks.count { it.state == "needs_decision" },
                queuedTasks = tasks.count { it.state == "queued" },
                stalledSeats = seats.count { it.isStalled(now) },
            ),
        )
    }

    override suspend fun loadTaskEvents(taskId: String): List<SupervisorTaskEvent> =
        withContext(Dispatchers.IO) {
            val result = transport.callTool("get_task", JSONObject().put("task_id", taskId))
            val rawEvents = result.optJSONArray("events")
                ?: result.optJSONObject("task")?.optJSONArray("events")
            if (rawEvents != null && rawEvents.length() > 0) {
                return@withContext (0 until rawEvents.length()).mapNotNull { index ->
                    val dict = rawEvents.optJSONObject(index) ?: return@mapNotNull null
                    val kind = firstString(dict, listOf("kind", "type", "event"))
                    val text = firstString(dict, listOf("text", "message", "summary"))
                    SupervisorTaskEvent(
                        id = "$index",
                        label = eventLabel(kind, text),
                        at = firstDouble(dict, listOf("at", "created_at", "ts")),
                        isAlert = kind == "stalled",
                    )
                }
            }
            // 无事件流：由任务字段合成记录点，并如实标注。
            val taskDict = result.optJSONObject("task") ?: result
            val points = mutableListOf<SupervisorTaskEvent>()
            firstDouble(taskDict, listOf("claimed_at"))?.let {
                points.add(SupervisorTaskEvent("claimed", "任务领取", it, synthesized = true))
            }
            (firstDouble(taskDict, listOf("last_progress_at", "progress_at"))
                ?: firstDouble(taskDict, listOf("updated_at")))?.let {
                points.add(SupervisorTaskEvent("progress", "最后进度", it, synthesized = true))
            }
            firstDouble(taskDict, listOf("lease_until", "lease_expires_at"))?.let {
                points.add(SupervisorTaskEvent("lease", "租约到期", it, synthesized = true))
            }
            points.sortedBy { it.at ?: 0.0 }
        }

    override suspend fun nudge(seat: SupervisorSeat) {
        val channelId = chosenChannelId
        check(channelId.isNotBlank()) { "未配置频道，无法催办" }
        val task = seat.currentTask
        check(task != null) { "该席位当前无任务，无需催办" }
        val now = System.currentTimeMillis() / 1000.0
        val idleText = SupervisorTime.minutesAgo(task.lastProgressAt, now)
        val leaseText = task.leaseExpiresAt?.let { "，租约剩 ${supervisorCountdown(it - now)}" } ?: ""
        val title = task.title.ifBlank { task.id }
        val text = "@${seat.name} 催办：任务「$title」最后进度在 $idleText$leaseText，请汇报当前进度或说明阻塞。"
        withContext(Dispatchers.IO) {
            transport.postMessage(channelId, text)
        }
    }

    private fun makeSeat(
        id: String,
        name: String,
        presenceState: String?,
        lastActionAt: Double?,
        tasks: List<ParsedTask>,
    ): SupervisorSeat {
        val active = tasks
            .filter { it.holderId == id && it.isActive }
            .maxByOrNull { it.updatedAt }
        val currentTask = active?.let {
            SupervisorCurrentTask(
                id = it.id,
                title = it.title,
                status = it.state,
                claimedAt = it.claimedAt,
                leaseExpiresAt = it.leaseExpiresAt,
                lastProgressAt = it.lastProgressAt,
            )
        }
        val queuedCount = tasks.count { it.state == "queued" && (it.reservedForId ?: it.assigneeId) == id }
        return SupervisorSeat(
            id = id,
            name = name,
            presenceState = presenceState,
            lastActionAt = lastActionAt,
            currentTask = currentTask,
            queuedCount = queuedCount,
        )
    }

    private fun parseTasks(result: JSONObject): List<ParsedTask> {
        val rows = result.optJSONArray("tasks") ?: return emptyList()
        return (0 until rows.length()).mapNotNull { index ->
            val dict = rows.optJSONObject(index) ?: return@mapNotNull null
            val id = firstString(dict, listOf("task_id", "id"))
            if (id.isBlank()) return@mapNotNull null
            val updatedAt = firstDouble(dict, listOf("updated_at")) ?: 0.0
            ParsedTask(
                id = id,
                title = firstString(dict, listOf("title")),
                state = firstString(dict, listOf("state", "status")),
                assigneeId = firstString(dict, listOf("assignee_id", "assigneeId")).ifBlank { null },
                claimedById = firstString(dict, listOf("claimed_by_id", "claimedById")).ifBlank { null },
                claimedByName = firstString(dict, listOf("claimed_by_name", "claimedByName", "assignee_name")).ifBlank { null },
                reservedForId = firstString(dict, listOf("reserved_for_id", "reservedForId")).ifBlank { null },
                claimedAt = firstDouble(dict, listOf("claimed_at")),
                leaseExpiresAt = firstDouble(dict, listOf("lease_until", "lease_expires_at")),
                // 最后进度：平台有 last_progress_at 用之，否则以任务最后动态时间兜底。
                lastProgressAt = firstDouble(dict, listOf("last_progress_at", "progress_at"))
                    ?: updatedAt.takeIf { it > 0 },
                updatedAt = updatedAt,
            )
        }
    }

    private fun eventLabel(kind: String, text: String): String {
        val base = when (kind) {
            "created" -> "任务创建"
            "claimed" -> "任务领取"
            "progress" -> "进度更新"
            "submitted" -> "已提交交付"
            "approved" -> "审查通过"
            "needs_decision" -> "等待决定"
            "requeued" -> "已重排"
            "released" -> "已释放"
            "cancelled" -> "已取消"
            "done" -> "已完成"
            "" -> "事件"
            else -> kind
        }
        return if (text.isNotBlank()) "$base：$text" else base
    }

    private data class ParsedTask(
        val id: String,
        val title: String,
        val state: String,
        val assigneeId: String?,
        val claimedById: String?,
        val claimedByName: String?,
        val reservedForId: String?,
        val claimedAt: Double?,
        val leaseExpiresAt: Double?,
        val lastProgressAt: Double?,
        val updatedAt: Double,
    ) {
        val holderId: String? get() = claimedById ?: assigneeId
        val holderName: String? get() = claimedByName
        val isActive: Boolean get() = state == "claimed" || state == "reviewing" || state == "needs_decision"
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
