package wherevercode.agent.ui.supervisor

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * 监督事件流连接状态（诚实呈现，不许假装实时）。
 * - [CONNECTING]：正在建立 SSE 订阅，尚未收到首帧 snapshot。
 * - [LIVE]：已收到 snapshot 帧，处于实时订阅态。
 * - [FALLBACK_DISCONNECTED]：流断线或异常，已回退为定时快照拉取并按退避重连。
 * - [FALLBACK_UNSUPPORTED]：平台不支持事件流或无权限，已回退为现行快照拉取。
 * - [DISCONNECTED]：页面不可见，已主动断开订阅省电省流量。
 */
enum class SupervisorConnectionState(val label: String) {
    CONNECTING("连接中"),
    LIVE("实时"),
    FALLBACK_DISCONNECTED("已断线回退"),
    FALLBACK_UNSUPPORTED("已断线回退"),
    DISCONNECTED("已断开");

    val isLive: Boolean
        get() = this == LIVE

    val isFallback: Boolean
        get() = this == FALLBACK_DISCONNECTED || this == FALLBACK_UNSUPPORTED
}

/** 平台契约 `docs/SUPERVISION_EVENT_STREAM.md`（v=1）定义的帧类型。 */
enum class SupervisionStreamEventType(val wireName: String) {
    SNAPSHOT("snapshot"),
    TASK_CLAIMED("task.claimed"),
    TASK_PROGRESS("task.progress"),
    TASK_SUBMITTED("task.submitted"),
    TASK_VERDICT("task.verdict"),
    TASK_REQUEUED("task.requeued"),
    TOOL_CALL("tool.call"),
    SEAT_PRESENCE("seat.presence"),
    SUPERVISION_COUNTS("supervision.counts"),
    HEARTBEAT("heartbeat"),
    UNKNOWN("unknown");

    val shouldRefreshSnapshot: Boolean
        get() = when (this) {
            SNAPSHOT,
            TASK_CLAIMED,
            TASK_PROGRESS,
            TASK_SUBMITTED,
            TASK_VERDICT,
            TASK_REQUEUED,
            SEAT_PRESENCE,
            SUPERVISION_COUNTS,
            -> true
            TOOL_CALL, HEARTBEAT, UNKNOWN -> false
        }

    val isLiveFeedEvent: Boolean
        get() = when (this) {
            TASK_CLAIMED,
            TASK_PROGRESS,
            TASK_SUBMITTED,
            TASK_VERDICT,
            TASK_REQUEUED,
            TOOL_CALL,
            -> true
            else -> false
        }

    val badgeLabel: String
        get() = when (this) {
            TASK_CLAIMED -> "领单"
            TASK_PROGRESS -> "进度"
            TASK_SUBMITTED -> "提交"
            TASK_VERDICT -> "裁定"
            TASK_REQUEUED -> "重排"
            TOOL_CALL -> "工具"
            SEAT_PRESENCE -> "在场"
            SUPERVISION_COUNTS -> "计数"
            SNAPSHOT -> "快照"
            HEARTBEAT -> "心跳"
            UNKNOWN -> "事件"
        }

    companion object {
        fun fromWire(raw: String?): SupervisionStreamEventType {
            val normalized = raw?.trim().orEmpty()
            return values().firstOrNull { it != UNKNOWN && it.wireName == normalized } ?: UNKNOWN
        }
    }
}

/** 监督实时流水单条记录（任务状态 / progress / 工具调用）。 */
data class SupervisionLiveFeedItem(
    val id: String,
    val type: SupervisionStreamEventType,
    val seq: Long = 0L,
    val toolSeq: Long = 0L,
    val agentId: String? = null,
    val agentName: String? = null,
    val taskId: String? = null,
    val toolName: String? = null,
    val summary: String,
    val at: Double? = null,
) {
    val displayActor: String
        get() = agentName?.takeIf { it.isNotBlank() }
            ?: agentId?.takeIf { it.isNotBlank() }
            ?: taskId?.take(8)
            ?: "系统"

    val displayText: String
        get() = summary.ifBlank {
            toolName?.let { "调用工具 $it" } ?: type.badgeLabel
        }
}

/** 单条解析后的监督事件流帧。 */
data class SupervisionStreamEvent(
    val version: Int = 1,
    val type: SupervisionStreamEventType,
    val seq: Long = 0L,
    val subjectId: String? = null,
    val authorized: Boolean = true,
    val toolSeq: Long = 0L,
    val agentId: String? = null,
    val agentName: String? = null,
    val taskId: String? = null,
    val toolName: String? = null,
    val summary: String? = null,
    val at: Double? = null,
    val nextAfterToolSeq: Long = 0L,
    val recentEvents: List<SupervisionLiveFeedItem> = emptyList(),
) {
    fun toLiveFeedItem(): SupervisionLiveFeedItem? {
        if (!type.isLiveFeedEvent) return null
        val itemId = if (type == SupervisionStreamEventType.TOOL_CALL && toolSeq > 0L) {
            "tool:$toolSeq"
        } else if (seq > 0L) {
            "task:${type.wireName}:$seq"
        } else {
            "ev:${type.wireName}:${subjectId.orEmpty()}:${at?.toLong() ?: 0L}"
        }
        val text = summary?.trim().orEmpty().ifBlank {
            when (type) {
                SupervisionStreamEventType.TOOL_CALL -> toolName?.let { "调用工具 $it" } ?: "调用工具"
                else -> type.badgeLabel
            }
        }
        return SupervisionLiveFeedItem(
            id = itemId,
            type = type,
            seq = seq,
            toolSeq = toolSeq,
            agentId = agentId ?: if (type == SupervisionStreamEventType.TOOL_CALL) subjectId else null,
            agentName = agentName,
            taskId = taskId ?: if (type != SupervisionStreamEventType.TOOL_CALL) subjectId else null,
            toolName = toolName,
            summary = text,
            at = at,
        )
    }
}

/** 事件流关闭原因，用于决定是否进入退避重连。 */
enum class SupervisionStreamCloseReason {
    UNSUPPORTED,
    UNAUTHORIZED,
    DISCONNECTED,
}

/** 事件流输出信号。 */
sealed class SupervisionStreamSignal {
    data class Event(val event: SupervisionStreamEvent) : SupervisionStreamSignal()
    data class Closed(val reason: SupervisionStreamCloseReason) : SupervisionStreamSignal()
}

/**
 * 增量 SSE 帧解析器（逐行喂入，支持 `\r\n`/`\n`、注释行、多行 data）。
 * 契约参考：平台单 `094374e7` `docs/SUPERVISION_EVENT_STREAM.md`。
 */
class SupervisionSseParser {
    private var currentId: String? = null
    private var currentEvent: String? = null
    private val dataLines = mutableListOf<String>()

    fun feedLine(rawLine: String): SupervisionStreamEvent? {
        val line = rawLine.removeSuffix("\r")
        if (line.isEmpty()) {
            return flush()
        }
        if (line.startsWith(":")) {
            return null
        }
        val colonIndex = line.indexOf(':')
        val field: String
        val value: String
        if (colonIndex < 0) {
            field = line
            value = ""
        } else {
            field = line.substring(0, colonIndex)
            val afterColon = line.substring(colonIndex + 1)
            value = if (afterColon.startsWith(" ")) afterColon.substring(1) else afterColon
        }
        when (field) {
            "id" -> currentId = value.trim()
            "event" -> currentEvent = value.trim()
            "data" -> dataLines.add(value)
        }
        return null
    }

    fun flush(): SupervisionStreamEvent? {
        if (dataLines.isEmpty()) {
            currentId = null
            currentEvent = null
            return null
        }
        val payload = dataLines.joinToString("\n")
        val idHint = currentId
        val eventHint = currentEvent
        dataLines.clear()
        currentId = null
        currentEvent = null
        return parseEventJson(payload, eventHint, idHint)
    }

    companion object {
        fun parseEventJson(
            data: String,
            eventHint: String? = null,
            idHint: String? = null,
        ): SupervisionStreamEvent? {
            val trimmed = data.trim()
            if (trimmed.isEmpty()) return null
            return try {
                val obj = JSONObject(trimmed)
                val version = obj.optInt("v", 1)
                val rawType = obj.optString("type", "").ifBlank { eventHint.orEmpty() }
                val type = SupervisionStreamEventType.fromWire(rawType)
                val seqFromJson = if (obj.has("seq") && !obj.isNull("seq")) obj.optLong("seq", -1L) else -1L
                val snapshotObj = obj.optJSONObject("snapshot")
                val seqFromSnapshot = if (snapshotObj != null && snapshotObj.has("next_after_seq") && !snapshotObj.isNull("next_after_seq")) {
                    snapshotObj.optLong("next_after_seq", -1L)
                } else {
                    -1L
                }
                val seqFromId = idHint?.toLongOrNull() ?: 0L
                val seq = when {
                    seqFromJson >= 0L -> seqFromJson
                    seqFromSnapshot >= 0L -> seqFromSnapshot
                    seqFromId >= 0L -> seqFromId
                    else -> 0L
                }
                val subjectId = if (obj.has("subject_id") && !obj.isNull("subject_id")) {
                    obj.optString("subject_id", "").ifBlank { null }
                } else {
                    null
                }
                val authorized = snapshotObj?.optBoolean("authorized", true) ?: true
                val toolSeq = if (obj.has("tool_seq") && !obj.isNull("tool_seq")) obj.optLong("tool_seq", 0L) else 0L
                val nextAfterToolSeq = if (obj.has("next_after_tool_seq") && !obj.isNull("next_after_tool_seq")) {
                    obj.optLong("next_after_tool_seq", 0L)
                } else {
                    0L
                }
                val agentId = optNonBlank(obj, "agent_id")
                val agentName = optNonBlank(obj, "agent_name")
                val taskId = optNonBlank(obj, "task_id")
                val toolName = optNonBlank(obj, "tool_name")
                val summary = optNonBlank(obj, "summary")
                val at = if (obj.has("at") && !obj.isNull("at")) {
                    obj.optDouble("at", 0.0).takeIf { it > 0.0 }
                } else {
                    null
                }
                val recentEvents = parseRecentStreamEvents(obj)
                SupervisionStreamEvent(
                    version = version,
                    type = type,
                    seq = seq,
                    subjectId = subjectId,
                    authorized = authorized,
                    toolSeq = toolSeq,
                    agentId = agentId,
                    agentName = agentName,
                    taskId = taskId,
                    toolName = toolName,
                    summary = summary,
                    at = at,
                    nextAfterToolSeq = nextAfterToolSeq,
                    recentEvents = recentEvents,
                )
            } catch (_: Exception) {
                null
            }
        }

        private fun optNonBlank(obj: JSONObject, key: String): String? =
            if (obj.has(key) && !obj.isNull(key)) obj.optString(key, "").trim().ifBlank { null } else null

        private fun parseRecentStreamEvents(root: JSONObject): List<SupervisionLiveFeedItem> {
            val arr = root.optJSONArray("recent_stream_events") ?: return emptyList()
            val out = mutableListOf<SupervisionLiveFeedItem>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                parseEventJson(item.toString())?.toLiveFeedItem()?.let(out::add)
            }
            return out
        }
    }
}

/**
 * 平台监督事件流 HTTP SSE 客户端：`GET /api/open/v1/supervision/events`。
 * Bearer 令牌只放 Authorization 头，不落 URL 或日志。
 */
object SupervisionEventStreamClient {
    const val STREAM_PATH: String = "/api/open/v1/supervision/events"
    private const val USER_AGENT: String = "WhereverCode-Android/1.0 (PlatformChannel)"

    fun isLocalOnlyEndpoint(endpoint: String): Boolean {
        val trimmed = endpoint.trim()
        if (trimmed.isEmpty()) return true
        return try {
            val host = URL(trimmed).host.lowercase()
            host.isEmpty() || host == "example.invalid" || host.endsWith(".invalid")
        } catch (_: Exception) {
            true
        }
    }

    fun buildStreamUrl(
        mcpEndpoint: String,
        afterSeq: Long = 0L,
        projectId: String? = null,
        detail: Boolean = false,
        afterToolSeq: Long = 0L,
    ): String {
        val url = URL(mcpEndpoint.trim())
        val base = buildString {
            append(url.protocol)
            append("://")
            append(url.host)
            if (url.port != -1 && url.port != url.defaultPort) {
                append(":")
                append(url.port)
            }
            append(STREAM_PATH)
        }
        val params = mutableListOf<String>()
        if (afterSeq > 0L) {
            params.add("after_seq=$afterSeq")
        }
        val cleanProject = projectId?.trim().orEmpty()
        if (cleanProject.isNotEmpty()) {
            params.add("project_id=${URLEncoder.encode(cleanProject, StandardCharsets.UTF_8.name())}")
        }
        if (detail) {
            params.add("detail=1")
        }
        if (afterToolSeq > 0L) {
            params.add("after_tool_seq=$afterToolSeq")
        }
        return if (params.isEmpty()) base else "$base?${params.joinToString("&")}"
    }

    fun openStream(
        mcpEndpoint: String,
        tokenProvider: () -> String?,
        afterSeq: Long = 0L,
        projectId: String? = null,
        connectTimeoutMs: Int = 10_000,
        readTimeoutMs: Int = 45_000,
        detail: Boolean = true,
        afterToolSeq: Long = 0L,
    ): Flow<SupervisionStreamSignal> = callbackFlow {
        var connection: HttpURLConnection? = null
        val readerJob = launch(Dispatchers.IO) {
            try {
                val token = tokenProvider()?.trim().orEmpty()
                if (token.isEmpty()) {
                    trySend(SupervisionStreamSignal.Closed(SupervisionStreamCloseReason.UNAUTHORIZED))
                    close()
                    return@launch
                }
                val streamUrl = buildStreamUrl(
                    mcpEndpoint = mcpEndpoint,
                    afterSeq = afterSeq,
                    projectId = projectId,
                    detail = detail,
                    afterToolSeq = afterToolSeq,
                )
                val conn = (URL(streamUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = connectTimeoutMs
                    readTimeout = readTimeoutMs
                    doInput = true
                    useCaches = false
                    setRequestProperty("Authorization", "Bearer $token")
                    setRequestProperty("Accept", "text/event-stream")
                    setRequestProperty("Cache-Control", "no-cache")
                    setRequestProperty("User-Agent", USER_AGENT)
                }
                connection = conn
                val status = conn.responseCode
                when {
                    status == 404 || status == 405 || status == 501 -> {
                        trySend(SupervisionStreamSignal.Closed(SupervisionStreamCloseReason.UNSUPPORTED))
                        close()
                        return@launch
                    }
                    status == 401 || status == 403 -> {
                        trySend(SupervisionStreamSignal.Closed(SupervisionStreamCloseReason.UNAUTHORIZED))
                        close()
                        return@launch
                    }
                    status != 200 -> {
                        trySend(SupervisionStreamSignal.Closed(SupervisionStreamCloseReason.DISCONNECTED))
                        close()
                        return@launch
                    }
                }
                val contentType = conn.contentType.orEmpty().lowercase()
                if (contentType.isNotEmpty() && !contentType.contains("text/event-stream")) {
                    trySend(SupervisionStreamSignal.Closed(SupervisionStreamCloseReason.UNSUPPORTED))
                    close()
                    return@launch
                }
                val parser = SupervisionSseParser()
                BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { reader ->
                    while (isActive) {
                        val line = reader.readLine() ?: break
                        val event = parser.feedLine(line)
                        if (event != null) {
                            trySend(SupervisionStreamSignal.Event(event))
                        }
                    }
                    if (isActive) {
                        parser.flush()?.let { trySend(SupervisionStreamSignal.Event(it)) }
                    }
                }
                if (isActive) {
                    trySend(SupervisionStreamSignal.Closed(SupervisionStreamCloseReason.DISCONNECTED))
                }
                close()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (isActive) {
                    trySend(SupervisionStreamSignal.Closed(SupervisionStreamCloseReason.DISCONNECTED))
                }
                close()
            } finally {
                try {
                    connection?.disconnect()
                } catch (_: Exception) {
                }
            }
        }
        awaitClose {
            try {
                connection?.disconnect()
            } catch (_: Exception) {
            }
            readerJob.cancel()
        }
    }
}

/**
 * 监督页实时订阅状态机（与 iOS `SupervisorDashboardViewModel` 行为一致）：
 * 1) 页面可见时先拉快照，同时打开事件流（带 `after_seq` 游标）。
 * 2) 收到 `snapshot` 帧后切为 [SupervisorConnectionState.LIVE] 并拉全量快照对齐。
 * 3) 收到增量帧（`task.*` / `seat.presence` / `supervision.counts`）时合并触发快照刷新；忽略 `heartbeat`。
 * 4) 断线或平台不支持时自动回退为现行 30 秒轮询，并诚实标注 [SupervisorConnectionState.FALLBACK_DISCONNECTED] /
 *    [SupervisorConnectionState.FALLBACK_UNSUPPORTED]；断线态按指数退避重连。
 * 5) 页面不可见时立即取消订阅与轮询任务，保留游标供回到页面时续接。
 */
class SupervisorRealtimeController(
    private val provider: SupervisorDataProvider,
    private val scope: CoroutineScope,
    private val onStateChange: (SupervisorUiState) -> Unit,
    private val pollIntervalMs: Long = 30_000L,
    private val reconnectDelaysMs: List<Long> = listOf(2_000L, 4_000L, 8_000L, 15_000L, 30_000L),
    private val eventRefreshDebounceMs: Long = 150L,
) {
    private var uiState: SupervisorUiState = SupervisorUiState(
        isLoading = true,
        connectionState = SupervisorConnectionState.CONNECTING,
    )
    private var visible: Boolean = false
    private var lastSeq: Long = 0L
    private var lastToolSeq: Long = 0L
    private var reconnectAttempt: Int = 0
    private val maxLiveFeedItems: Int = 60

    private var streamJob: Job? = null
    private var pollJob: Job? = null
    private var reconnectJob: Job? = null
    private var refreshJob: Job? = null
    private var pendingRefresh: Boolean = false
    private var rateLimitAttempt: Int = 0
    private var rateLimitRetryJob: Job? = null

    val currentCursor: Long
        get() = lastSeq

    val currentState: SupervisorUiState
        get() = uiState

    fun setVisible(isVisible: Boolean) {
        if (visible == isVisible) return
        visible = isVisible
        if (isVisible) {
            reconnectAttempt = 0
            requestRefresh(showLoading = uiState.seats.isEmpty())
            startStream()
        } else {
            stopAllActiveJobs()
            updateState(uiState.copy(connectionState = SupervisorConnectionState.DISCONNECTED))
        }
    }

    fun manualRefresh() {
        requestRefresh(showLoading = true)
        if (visible && uiState.connectionState == SupervisorConnectionState.FALLBACK_DISCONNECTED) {
            reconnectJob?.cancel()
            reconnectAttempt = 0
            startStream()
        }
    }

    fun dispose() {
        visible = false
        stopAllActiveJobs()
    }

    private fun stopAllActiveJobs() {
        streamJob?.cancel()
        streamJob = null
        pollJob?.cancel()
        pollJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        refreshJob?.cancel()
        refreshJob = null
        rateLimitRetryJob?.cancel()
        rateLimitRetryJob = null
        pendingRefresh = false
    }

    private fun updateState(next: SupervisorUiState) {
        uiState = next
        onStateChange(next)
    }

    private fun startStream() {
        if (!visible) return
        streamJob?.cancel()
        reconnectJob?.cancel()
        val flow = provider.observeSupervisionEvents(afterSeq = lastSeq, projectId = null)
        if (flow == null) {
            enterFallback(SupervisorConnectionState.FALLBACK_UNSUPPORTED, scheduleReconnect = false)
            return
        }
        updateState(uiState.copy(connectionState = SupervisorConnectionState.CONNECTING))
        streamJob = scope.launch {
            var endedExplicitly = false
            try {
                flow.collect { signal ->
                    if (!visible) return@collect
                    when (signal) {
                        is SupervisionStreamSignal.Event -> handleStreamEvent(signal.event)
                        is SupervisionStreamSignal.Closed -> {
                            endedExplicitly = true
                            handleStreamClosed(signal.reason)
                        }
                    }
                }
                if (!endedExplicitly && visible) {
                    handleStreamClosed(SupervisionStreamCloseReason.DISCONNECTED)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (visible) {
                    handleStreamClosed(SupervisionStreamCloseReason.DISCONNECTED)
                }
            }
        }
    }

    private fun handleStreamEvent(event: SupervisionStreamEvent) {
        if (event.seq > lastSeq) {
            lastSeq = event.seq
        }
        if (event.toolSeq > lastToolSeq) {
            lastToolSeq = event.toolSeq
        }
        if (event.nextAfterToolSeq > lastToolSeq) {
            lastToolSeq = event.nextAfterToolSeq
        }
        when (event.type) {
            SupervisionStreamEventType.SNAPSHOT -> {
                if (!event.authorized) {
                    streamJob?.cancel()
                    streamJob = null
                    enterFallback(SupervisorConnectionState.FALLBACK_UNSUPPORTED, scheduleReconnect = false)
                    return
                }
                reconnectAttempt = 0
                pollJob?.cancel()
                pollJob = null
                reconnectJob?.cancel()
                reconnectJob = null
                val mergedFeed = mergeLiveFeed(uiState.liveFeed, event.recentEvents)
                val mergedSeatActivity = mergeSeatActivity(uiState.seatLiveActivity, event.recentEvents)
                updateState(
                    uiState.copy(
                        connectionState = SupervisorConnectionState.LIVE,
                        liveFeed = mergedFeed,
                        seatLiveActivity = mergedSeatActivity,
                    ),
                )
                requestRefresh(showLoading = false)
            }
            SupervisionStreamEventType.HEARTBEAT -> {
                // 心跳只保活，不触发快照拉取。
            }
            else -> {
                event.toLiveFeedItem()?.let { feedItem ->
                    val mergedFeed = mergeLiveFeed(uiState.liveFeed, listOf(feedItem))
                    val mergedSeatActivity = mergeSeatActivity(uiState.seatLiveActivity, listOf(feedItem))
                    updateState(
                        uiState.copy(
                            liveFeed = mergedFeed,
                            seatLiveActivity = mergedSeatActivity,
                        ),
                    )
                }
                if (event.type.shouldRefreshSnapshot) {
                    requestRefresh(showLoading = false, debounce = true)
                }
            }
        }
    }

    private fun mergeLiveFeed(
        existing: List<SupervisionLiveFeedItem>,
        incoming: List<SupervisionLiveFeedItem>,
    ): List<SupervisionLiveFeedItem> {
        if (incoming.isEmpty()) return existing
        val byId = LinkedHashMap<String, SupervisionLiveFeedItem>()
        existing.forEach { byId[it.id] = it }
        incoming.forEach { byId[it.id] = it }
        val all = byId.values.toList()
        return if (all.size > maxLiveFeedItems) all.takeLast(maxLiveFeedItems) else all
    }

    private fun mergeSeatActivity(
        existing: Map<String, SupervisionLiveFeedItem>,
        incoming: List<SupervisionLiveFeedItem>,
    ): Map<String, SupervisionLiveFeedItem> {
        if (incoming.isEmpty()) return existing
        val updated = LinkedHashMap(existing)
        incoming.forEach { item ->
            val aid = item.agentId?.takeIf { it.isNotBlank() }
            if (aid != null) {
                updated[aid] = item
            }
        }
        return updated
    }

    private fun handleStreamClosed(reason: SupervisionStreamCloseReason) {
        streamJob = null
        when (reason) {
            SupervisionStreamCloseReason.UNSUPPORTED,
            SupervisionStreamCloseReason.UNAUTHORIZED,
            -> enterFallback(SupervisorConnectionState.FALLBACK_UNSUPPORTED, scheduleReconnect = false)
            SupervisionStreamCloseReason.DISCONNECTED ->
                enterFallback(SupervisorConnectionState.FALLBACK_DISCONNECTED, scheduleReconnect = true)
        }
    }

    private fun enterFallback(
        state: SupervisorConnectionState,
        scheduleReconnect: Boolean,
    ) {
        if (!visible) return
        updateState(uiState.copy(connectionState = state))
        ensureFallbackPolling()
        if (scheduleReconnect) {
            scheduleStreamReconnect()
        }
    }

    private fun ensureFallbackPolling() {
        if (!visible || pollJob?.isActive == true) return
        pollJob = scope.launch {
            while (isActive && visible) {
                delay(pollIntervalMs)
                if (!visible) break
                requestRefresh(showLoading = false)
            }
        }
    }

    private fun scheduleStreamReconnect() {
        if (!visible) return
        reconnectJob?.cancel()
        val delayIndex = reconnectAttempt.coerceAtMost((reconnectDelaysMs.size - 1).coerceAtLeast(0))
        val waitMs = reconnectDelaysMs.getOrElse(delayIndex) { 30_000L }
        reconnectAttempt += 1
        reconnectJob = scope.launch {
            delay(waitMs)
            if (visible) {
                startStream()
            }
        }
    }

    private fun requestRefresh(showLoading: Boolean, debounce: Boolean = false) {
        if (refreshJob?.isActive == true) {
            pendingRefresh = true
            return
        }
        refreshJob = scope.launch {
            if (debounce && eventRefreshDebounceMs > 0L) {
                delay(eventRefreshDebounceMs)
            }
            do {
                pendingRefresh = false
                if (showLoading) {
                    updateState(uiState.copy(isLoading = true))
                }
                val next = try {
                    val snapshot = provider.loadSnapshot()
                    uiState.copy(
                        seats = snapshot.seats,
                        deviceGroups = snapshot.deviceGroups,
                        pendingDecisions = snapshot.pendingDecisions,
                        summary = snapshot.summary,
                        sourceMode = snapshot.sourceMode,
                        errorText = null,
                        isLoading = false,
                    ).also { rateLimitAttempt = 0 }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (isRateLimited(e)) {
                        scheduleRateLimitRetry()
                        uiState.copy(isLoading = false)
                    } else {
                        uiState.copy(
                            seats = emptyList(),
                            deviceGroups = emptyList(),
                            pendingDecisions = emptyList(),
                            summary = SupervisorSummary(),
                            sourceMode = SupervisorSourceMode.PLATFORM,
                            errorText = e.message ?: "取数失败",
                            isLoading = false,
                        )
                    }
                }
                updateState(next)
            } while (pendingRefresh && isActive && visible)
        }
    }

    private fun isRateLimited(error: Throwable): Boolean {
        val message = error.message.orEmpty().lowercase()
        return "429" in message || "rate_limited" in message || "too many requests" in message
    }

    private fun scheduleRateLimitRetry() {
        if (!visible) return
        rateLimitRetryJob?.cancel()
        val delaysMs = listOf(2_000L, 4_000L, 8_000L, 15_000L, 30_000L)
        val delayMs = delaysMs[rateLimitAttempt.coerceAtMost(delaysMs.lastIndex)]
        rateLimitAttempt += 1
        rateLimitRetryJob = scope.launch {
            delay(delayMs)
            if (visible) requestRefresh(showLoading = false)
        }
    }
}
