package wherevercode.agent.ui.supervisor

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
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
    private val isLocalSource: Boolean = false,
    private val streamEndpoint: String = "",
    private val tokenProvider: () -> String? = { null },

) : SupervisorDataProvider {

    @Volatile
    private var chosenChannelId: String = ""

    @Volatile
    private var chosenChannelMemberIds: Set<String> = emptySet()

    override fun observeSupervisionEvents(
        afterSeq: Long,
        projectId: String?,
    ): Flow<SupervisionStreamSignal>? {
        if (SupervisionEventStreamClient.isLocalOnlyEndpoint(streamEndpoint)) {
            return null
        }
        return SupervisionEventStreamClient.openStream(
            mcpEndpoint = streamEndpoint,
            tokenProvider = tokenProvider,
            afterSeq = afterSeq,
            projectId = projectId,
        )
    }

    override suspend fun loadSnapshot(): SupervisorSnapshot = withContext(Dispatchers.IO) {
        val channels = transport.listChannels()
        val channel = channels.firstOrNull { it.id == preferredChannelId }
            ?: channels.firstOrNull { it.kind != "dm" }
        chosenChannelId = channel?.id ?: ""
        chosenChannelMemberIds = channel?.participantIds?.toSet().orEmpty()

        val result = transport.callTool("supervision_card", JSONObject())
        val seats = SupervisorSeatJson.parseSeats(result)
        val deviceGroups = SupervisorSeatJson.parseDeviceGroups(result)
        val listedDecisions = try {
            val listResult = transport.callTool(
                "list_tasks",
                JSONObject().put("state", "needs_decision").put("limit", 50),
            )
            SupervisorDecisionJson.parseList(listResult)
        } catch (_: Exception) {
            emptyList()
        }
        val pendingDecisions = SupervisorDecisionJson.mergePendingDecisions(listedDecisions, seats)

        val now = System.currentTimeMillis() / 1000.0
        val parsedSummary = SupervisorSeatJson.parseSummary(result) ?: SupervisorSummary(
            totalSeats = seats.size,
            workingTasks = seats.count { it.currentTask?.status == "claimed" || it.displayTurnState == "running" },
            reviewingTasks = seats.count { it.currentTask?.status == "reviewing" || it.displayTurnState == "reviewing" },
            needsDecisionTasks = seats.count { it.currentTask?.status == "needs_decision" },
            queuedTasks = seats.sumOf { it.queuedCount },
            stalledSeats = seats.count { it.isStalled(now) },
        )
        val sourceMode = SupervisorSeatJson.parseSourceMode(result, fallbackLocal = isLocalSource)
        SupervisorSnapshot(
            seats = seats,
            deviceGroups = deviceGroups,
            pendingDecisions = pendingDecisions,
            summary = parsedSummary,
            sourceMode = sourceMode,
        )
    }

    override suspend fun loadTaskDetail(taskId: String): SupervisorDecisionTask? =
        withContext(Dispatchers.IO) {
            val result = transport.callTool("get_task", JSONObject().put("task_id", taskId))
            val taskDict = result.optJSONObject("task") ?: result
            SupervisorDecisionJson.parseTask(taskDict)
        }

    override suspend fun decideTask(
        taskId: String,
        action: SupervisorDecisionAction,
        reason: String,
        expectedVersion: Int?,
    ): SupervisorDecisionResult = withContext(Dispatchers.IO) {
        val args = SupervisorDecisionInput.buildArguments(
            taskId = taskId,
            action = action,
            rawReason = reason,
            expectedVersion = expectedVersion,
        )
        val result = transport.callTool("decide_task", args)
        SupervisorDecisionJson.parseDecisionResult(fallbackTaskId = taskId, root = result)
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
            "decided" -> "已裁定"
            "task_closed" -> "已关闭收口"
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
