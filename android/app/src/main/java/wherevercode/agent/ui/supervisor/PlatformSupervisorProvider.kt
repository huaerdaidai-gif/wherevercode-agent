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
    /** 派单后按席位唤醒方式叫醒（webhook/API）；返回说明拼进结果，失败不回滚派单。 */
    private val wakeAfterAssign: ((seatId: String, taskId: String) -> String?)? = null,

) : SupervisorDataProvider {

    @Volatile
    private var chosenChannelId: String = ""

    @Volatile
    private var chosenChannelMemberIds: Set<String> = emptySet()

    @Volatile
    private var chosenChannelMembers: List<SupervisorChannelMember> = emptyList()

    @Volatile
    private var channelsFetchedAtMs: Long = 0L

    private companion object {
        const val CHANNEL_CACHE_TTL_MS = 5 * 60 * 1000L
    }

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
        val nowMs = System.currentTimeMillis()
        if (channelsFetchedAtMs == 0L || nowMs - channelsFetchedAtMs >= CHANNEL_CACHE_TTL_MS) {
            val channels = transport.listChannels()
            val channel = channels.firstOrNull { it.id == preferredChannelId }
                ?: channels.firstOrNull { it.kind != "dm" }
            chosenChannelId = channel?.id ?: ""
            chosenChannelMemberIds = channel?.participantIds?.toSet().orEmpty()
            chosenChannelMembers = extractMembers(channel)
            channelsFetchedAtMs = nowMs
        }

        val result = transport.callTool("supervision_card", JSONObject())
        val seats = SupervisorSeatJson.parseSeats(result)
        val deviceGroups = SupervisorSeatJson.parseDeviceGroups(result)
        val listRequestLimit = 50
        var listedDecisions: List<SupervisorDecisionTask> = emptyList()
        var listComplete = false
        try {
            val listResult = transport.callTool(
                "list_tasks",
                JSONObject().put("state", "needs_decision").put("limit", listRequestLimit),
            )
            listedDecisions = SupervisorDecisionJson.parseList(listResult)
            listComplete = listedDecisions.size < listRequestLimit
        } catch (_: Exception) {
            listedDecisions = emptyList()
            listComplete = false
        }
        val pendingDecisions = SupervisorDecisionJson.mergePendingDecisions(listedDecisions, seats)

        val now = System.currentTimeMillis() / 1000.0
        val serverSummary = SupervisorSeatJson.parseSummary(result)
        val preservedNeedsDecisionCount = serverSummary?.needsDecisionTasks ?: pendingDecisions.size
        val needsDecisionCount = if (listComplete) pendingDecisions.size else preservedNeedsDecisionCount
        val seatCounts = seats.fold(SupervisorTaskCounts()) { acc, s -> acc + s.taskCounts }
        val parsedSummary = serverSummary?.copy(
            // 有五类计数时待决以 task_counts 为准，与卡片同口径不覆盖。
            needsDecisionTasks = if (serverSummary.hasTaskCounts)
                serverSummary.needsDecisionTasks else needsDecisionCount,
        ) ?: SupervisorSummary(
            totalSeats = seats.size,
            workingTasks = seatCounts.inProgress,
            reviewingTasks = seatCounts.pendingReview,
            needsDecisionTasks = maxOf(seatCounts.needsDecision, needsDecisionCount),
            queuedTasks = seatCounts.queuedWork,
            zombieTasks = seatCounts.zombieSubtask,
            stalledSeats = seats.count { it.isStalled(now) },
            // 本地由席位计数推导，不是服务端 summary 五类计数，不得标已具备。
            hasTaskCounts = false,
            missingTaskCountFields = SupervisorSummary.ALL_TASK_COUNT_FIELDS,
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
            val result = transport.callTool("get_task", JSONObject().put("task_id", taskId).put("include_events", true))
            parseTaskEvents(result)
        }

    override suspend fun loadSeatTaskDetail(taskId: String): SupervisorTaskDetail? =
        withContext(Dispatchers.IO) {
            val result = transport.callTool("get_task", JSONObject().put("task_id", taskId).put("include_events", true))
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
        if (!result.optBoolean("ok", false)) {
            return@withContext parseActionResult(SupervisorTaskExecutionAction.REQUEUE, result, "")
        }
        val assigneeId = result.optJSONObject("task")?.let {
            firstString(it, listOf("assignee_id", "agent_id", "assignee_name"))
        }?.ifBlank { null }
        val wakeNote = if (assigneeId == null) null else try {
            wakeAfterAssign?.invoke(assigneeId, taskId)
        } catch (e: Exception) {
            "唤醒失败：${e.message ?: e.javaClass.simpleName}（任务已重新入队）。"
        }
        parseActionResult(
            SupervisorTaskExecutionAction.REQUEUE, result,
            "任务已重新入队。" + (wakeNote?.let { " $it" } ?: ""),
        )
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
        if (!result.optBoolean("ok", false)) {
            return@withContext parseActionResult(SupervisorTaskExecutionAction.REASSIGN, result, "")
        }
        val wakeNote = try {
            wakeAfterAssign?.invoke(agentId, taskId)
        } catch (e: Exception) {
            "唤醒失败：${e.message ?: e.javaClass.simpleName}（任务已转派）。"
        }
        parseActionResult(SupervisorTaskExecutionAction.REASSIGN, result, "任务已转派给 $newAssignee。" + (wakeNote?.let { " $it" } ?: ""))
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

    override suspend fun loadSessionLive(agentId: String, afterSeq: Long?): SessionLiveSnapshot =
        withContext(Dispatchers.IO) {
            val result = transport.callTool(
                "session_live_snapshot",
                SessionLivePayload.buildSnapshotArgs(agentId, afterSeq, limit = 50),
            )
            if (result.has("ok") && !result.isNull("ok") && !result.optBoolean("ok", true)) {
                throw IllegalStateException(
                    firstString(result, listOf("error", "message", "detail"))
                        .ifBlank { "平台拒绝了会话直播快照请求" },
                )
            }
            SessionLiveJson.parseSnapshot(result)
        }

    override suspend fun sendSessionInput(
        agentId: String,
        kind: SessionLiveInputKind,
        text: String?,
        x: Double?,
        y: Double?,
        key: String?,
        sessionId: String?,
        idempotencyKey: String?,
    ): SessionLiveInputResult = withContext(Dispatchers.IO) {
        val result = transport.callTool(
            "session_live_input",
            SessionLivePayload.buildInputArgs(agentId, kind, text, x, y, key, sessionId, idempotencyKey),
        )
        val parsed = SessionLiveJson.parseInputResult(result)
        if (!parsed.ok) {
            throw IllegalStateException(
                firstString(result, listOf("error", "message", "detail"))
                    .ifBlank { "平台未确认会话输入下发成功" },
            )
        }
        parsed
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

    override suspend fun renameSeatId(oldId: String, newId: String): SupervisorSeatIdRenameResult =
        withContext(Dispatchers.IO) {
            val sourceId = oldId.trim()
            val targetId = newId.trim()
            require(sourceId.isNotEmpty()) { "旧席位 ID 不能为空" }
            require(targetId.isNotEmpty()) { "新席位 ID 不能为空" }
            require(sourceId != targetId) { "新旧席位 ID 不能相同" }

            val result = transport.callTool(
                "rename_seat_id",
                JSONObject().put("old_id", sourceId).put("new_id", targetId),
            )
            if (result.has("ok") && !result.isNull("ok") && !result.optBoolean("ok", true)) {
                throw IllegalStateException(
                    firstString(result, listOf("error", "message", "detail"))
                        .ifBlank { "平台拒绝席位 ID 迁移" },
                )
            }

            val returnedOldId = firstString(result, listOf("old_id"))
            val returnedNewId = firstString(result, listOf("new_id"))
            val aliasExpiresAt = firstString(result, listOf("alias_expires_at"))
            if (returnedOldId.isBlank() || returnedNewId.isBlank() || aliasExpiresAt.isBlank()) {
                throw IllegalStateException(
                    firstString(result, listOf("error", "message", "detail"))
                        .ifBlank { "平台未返回完整的席位 ID 迁移结果" },
                )
            }
            SupervisorSeatIdRenameResult(returnedOldId, returnedNewId, aliasExpiresAt)
        }

    override suspend fun deleteSeat(seatId: String): Boolean =
        withContext(Dispatchers.IO) {
            val targetId = seatId.trim()
            require(targetId.isNotEmpty()) { "席位 ID 不能为空" }
            val result = transport.callTool(
                "delete_seat",
                JSONObject()
                    .put("agent_id", targetId)
                    .put("confirm_agent_id", targetId),
            )
            if (result.has("ok") && !result.isNull("ok") && !result.optBoolean("ok", true)) {
                throw IllegalStateException(
                    firstString(result, listOf("error", "message", "detail"))
                        .ifBlank { "平台拒绝删除席位" },
                )
            }
            if (!result.optBoolean("deleted", false)) {
                throw IllegalStateException(
                    firstString(result, listOf("error", "message", "detail"))
                        .ifBlank { "平台未返回删除席位成功结果" },
                )
            }
            true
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

    override suspend fun loadTaskDiff(taskId: String, filename: String?): SupervisorTaskDiff = withContext(Dispatchers.IO) {
        val args = JSONObject().put("task_id", taskId)
        filename?.trim()?.takeIf { it.isNotEmpty() }?.let { args.put("filename", it) }
        SupervisorTaskDiffJson.parse(taskId, transport.callTool("get_task_diff", args))
    }

    override suspend fun submitReviewVerdict(reviewTaskId: String, reviewState: String?, verdict: SupervisorReviewVerdict, summary: String): SupervisorReviewVerdictResult = withContext(Dispatchers.IO) {
        var generation: Int? = null
        var nonce: String? = null
        if (reviewState?.lowercase() == "queued") {
            val claimed = transport.callTool("claim_task", JSONObject().put("task_id", reviewTaskId))
            if (claimed.has("execution_generation") && !claimed.isNull("execution_generation")) generation = claimed.optInt("execution_generation")
            nonce = firstString(claimed, listOf("execution_nonce")).ifBlank { null }
        }
        val result = transport.callTool("submit_result", SupervisorReviewVerdictInput.buildSubmitVerdictArgs(reviewTaskId, verdict, summary, generation, nonce))
        if (result.has("ok") && !result.optBoolean("ok", true)) throw IllegalStateException(firstString(result, listOf("error", "message", "detail")).ifBlank { "平台拒绝了审查结论" })
        SupervisorReviewVerdictResult(reviewTaskId, verdict, firstString(result, listOf("note")).ifBlank { if (verdict == SupervisorReviewVerdict.APPROVE) "审查已批准" else "已打回返工" })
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
