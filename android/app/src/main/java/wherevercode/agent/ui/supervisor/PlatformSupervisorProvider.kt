package wherevercode.agent.ui.supervisor

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import wherevercode.agent.core.agent.PlatformChannelMcpTransport

/**
 * 监督卡片是展示侧唯一快照来源；任务/轮次字段都只读消费。
 * 传输层本地优先：远程未配全时回落本地平台。
 */
class PlatformSupervisorProvider(
    private val transport: PlatformChannelMcpTransport,
    private val preferredChannelId: String = "",
) : SupervisorDataProvider {

    @Volatile
    private var chosenChannelId: String = ""

    @Volatile
    private var chosenChannelMemberIds: Set<String> = emptySet()

    @Volatile
    private var chosenChannelMembers: List<SupervisorChannelMember> = emptyList()

    override suspend fun loadSnapshot(): SupervisorSnapshot = withContext(Dispatchers.IO) {
        val channels = transport.listChannels()
        val channel = channels.firstOrNull { it.id == preferredChannelId }
            ?: channels.firstOrNull { it.kind != "dm" }
        chosenChannelId = channel?.id ?: ""
        chosenChannelMemberIds = channel?.participantIds?.toSet().orEmpty()
        chosenChannelMembers = extractMembers(channel)

        val result = transport.callTool("supervision_card", JSONObject())
        val seats = SupervisorSeatJson.parseSeats(result)
        val deviceGroups = SupervisorSeatJson.parseDeviceGroups(result)

        val now = System.currentTimeMillis() / 1000.0
        SupervisorSnapshot(
            seats = seats,
            deviceGroups = deviceGroups,
            summary = SupervisorSummary(
                totalSeats = seats.size,
                workingTasks = seats.count { it.currentTask?.status == "claimed" || it.displayTurnState == "running" },
                reviewingTasks = seats.count { it.currentTask?.status == "reviewing" || it.displayTurnState == "reviewing" },
                needsDecisionTasks = seats.count { it.currentTask?.status == "needs_decision" },
                queuedTasks = seats.sumOf { it.queuedCount },
                stalledSeats = seats.count { it.isStalled(now) },
            ),
        )
    }

    override suspend fun loadTaskEvents(taskId: String): List<SupervisorTaskEvent> =
        withContext(Dispatchers.IO) {
            val result = transport.callTool("get_task", JSONObject().put("task_id", taskId))
            parseTaskEvents(result)
        }

    override suspend fun loadTaskDetail(taskId: String): SupervisorTaskDetail? =
        withContext(Dispatchers.IO) {
            val result = transport.callTool("get_task", JSONObject().put("task_id", taskId))
            val taskDict = result.optJSONObject("task") ?: result
            val parsedTask = SupervisorSeatJson.parseTask(taskDict) ?: return@withContext null
            SupervisorTaskDetail(task = parsedTask, events = parseTaskEvents(result))
        }

    override suspend fun loadReassignCandidates(channelId: String?): List<SupervisorChannelMember> =
        withContext(Dispatchers.IO) {
            val channels = transport.listChannels()
            val targetId = channelId?.takeIf { it.isNotBlank() }
                ?: chosenChannelId.takeIf { it.isNotBlank() }
                ?: preferredChannelId.takeIf { it.isNotBlank() }
            val channel = targetId?.let { id -> channels.firstOrNull { it.id == id } }
                ?: channels.firstOrNull { it.kind != "dm" }
            val members = extractMembers(channel)
            if (members.isNotEmpty()) members else chosenChannelMembers
        }

    override suspend fun requeueTask(
        taskId: String,
        reason: String,
        expectedVersion: Int?,
    ): SupervisorTaskActionResult = withContext(Dispatchers.IO) {
        val args = SupervisorTaskActionPayload.buildRequeueArgs(taskId, reason, expectedVersion)
        val result = transport.callTool(SupervisorTaskExecutionAction.REQUEUE.toolName, args)
        parseActionResult(SupervisorTaskExecutionAction.REQUEUE, result, "任务已重新入队。")
    }

    override suspend fun cancelTask(
        taskId: String,
        reason: String,
        expectedVersion: Int?,
    ): SupervisorTaskActionResult = withContext(Dispatchers.IO) {
        val args = SupervisorTaskActionPayload.buildCancelArgs(taskId, reason, expectedVersion)
        val result = transport.callTool(SupervisorTaskExecutionAction.CANCEL.toolName, args)
        parseActionResult(SupervisorTaskExecutionAction.CANCEL, result, "任务已取消。")
    }

    override suspend fun reassignTask(
        taskId: String,
        agentId: String,
        reason: String,
        expectedVersion: Int?,
    ): SupervisorTaskActionResult = withContext(Dispatchers.IO) {
        val args = SupervisorTaskActionPayload.buildReassignArgs(taskId, agentId, reason, expectedVersion)
        val result = transport.callTool(SupervisorTaskExecutionAction.REASSIGN.toolName, args)
        val newAssignee = result.optJSONObject("task")?.optString("assignee_name", "")?.ifBlank { agentId } ?: agentId
        parseActionResult(SupervisorTaskExecutionAction.REASSIGN, result, "任务已转派给 $newAssignee。")
    }

    private fun parseActionResult(
        action: SupervisorTaskExecutionAction,
        result: JSONObject,
        successMessage: String,
    ): SupervisorTaskActionResult {
        val ok = result.optBoolean("ok", false)
        if (!ok) {
            val err = firstString(result, listOf("error", "message", "detail")).ifBlank {
                "平台未确认 ${action.toolName} 执行成功"
            }
            throw IllegalStateException(err)
        }
        val newState = firstString(result, listOf("state")).ifBlank {
            result.optJSONObject("task")?.let { firstString(it, listOf("state", "status")) }?.ifBlank { null }
        }
        return SupervisorTaskActionResult(
            ok = true,
            action = action,
            message = successMessage,
            newState = newState,
        )
    }

    private fun parseTaskEvents(result: JSONObject): List<SupervisorTaskEvent> {
        val rawEvents = result.optJSONArray("events")
            ?: result.optJSONObject("task")?.optJSONArray("events")
        if (rawEvents != null && rawEvents.length() > 0) {
            return (0 until rawEvents.length()).mapNotNull { index ->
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
        return points.sortedBy { it.at ?: 0.0 }
    }

    private fun extractMembers(
        channel: wherevercode.agent.core.agent.ChannelSummary?,
    ): List<SupervisorChannelMember> {
        if (channel == null) return emptyList()
        if (channel.participantDetails.isNotEmpty()) {
            return channel.participantDetails
                .filter { it.agentId.isNotBlank() }
                .map {
                    SupervisorChannelMember(
                        id = it.agentId,
                        name = it.agentName.ifBlank { it.agentId },
                        role = it.role,
                    )
                }
        }
        return channel.participantIds
            .filter { it.isNotBlank() }
            .map { SupervisorChannelMember(id = it, name = it, role = null) }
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
        val seatId = seat.id.trim()
        val mentions = if (seatId.isNotEmpty() && seatId in chosenChannelMemberIds) {
            listOf(seatId)
        } else {
            null
        }
        withContext(Dispatchers.IO) {
            transport.postMessage(channelId, text, mentions)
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
