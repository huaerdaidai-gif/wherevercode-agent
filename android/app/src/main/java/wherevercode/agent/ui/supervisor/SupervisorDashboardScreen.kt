package wherevercode.agent.ui.supervisor

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.testTag

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * 监督看板取数口：快照（名册+任务组合）、详情轨迹、催办。
 * 失败必须抛真实错误，由界面原样展示，不许用空态掩盖。
 */
interface SupervisorDataProvider {
    suspend fun loadSnapshot(): SupervisorSnapshot

    suspend fun loadTaskEvents(taskId: String): List<SupervisorTaskEvent> = emptyList()

    suspend fun loadTaskDetail(taskId: String): SupervisorDecisionTask? = null

    suspend fun decideTask(
        taskId: String,
        action: SupervisorDecisionAction,
        reason: String,
        expectedVersion: Int? = null,
    ): SupervisorDecisionResult {
        throw UnsupportedOperationException("当前数据源不支持任务裁定")
    }

    suspend fun loadSeatTaskDetail(taskId: String): SupervisorTaskDetail? = null

    suspend fun loadReassignCandidates(channelId: String? = null): List<SupervisorChannelMember> = emptyList()

    suspend fun requeueTask(
        taskId: String,
        reason: String,
        expectedVersion: Int? = null,
    ): SupervisorTaskActionResult {
        throw UnsupportedOperationException("当前数据源不支持重排任务")
    }

    suspend fun cancelTask(
        taskId: String,
        reason: String,
        expectedVersion: Int? = null,
    ): SupervisorTaskActionResult {
        throw UnsupportedOperationException("当前数据源不支持取消任务")
    }

    suspend fun reassignTask(
        taskId: String,
        agentId: String,
        reason: String,
        expectedVersion: Int? = null,
    ): SupervisorTaskActionResult {
        throw UnsupportedOperationException("当前数据源不支持转派任务")
    }

    suspend fun loadTaskDiff(taskId: String, filename: String? = null): SupervisorTaskDiff {
        throw UnsupportedOperationException("当前数据源不支持读取任务 Diff")
    }

    suspend fun submitReviewVerdict(
        reviewTaskId: String,
        reviewState: String?,
        verdict: SupervisorReviewVerdict,
        summary: String,
    ): SupervisorReviewVerdictResult {
        throw UnsupportedOperationException("当前数据源不支持提交审查结论")
    }

    suspend fun nudge(seat: SupervisorSeat) {
        throw UnsupportedOperationException("当前数据源不支持催办")
    }

    suspend fun renameSeatId(oldId: String, newId: String): SupervisorSeatIdRenameResult {
        throw UnsupportedOperationException("当前数据源不支持席位 ID 迁移")
    }

    /** 机主删除席位（delete_seat，二次确认后调用）；默认不支持。 */
    suspend fun deleteSeat(seatId: String): Boolean {
        throw UnsupportedOperationException("当前数据源不支持删除席位")
    }

    /** 会话直播快照（轮询刷新，非推送）；默认不支持，界面如实展示错误。 */
    suspend fun loadSessionLive(agentId: String, afterSeq: Long? = null): SessionLiveSnapshot {
        throw UnsupportedOperationException("当前数据源不支持会话直播")
    }

    /** 下发会话输入（指令 / 点按 / 按键）；默认不支持，界面如实展示错误。 */
    suspend fun sendSessionInput(
        agentId: String,
        kind: SessionLiveInputKind,
        text: String? = null,
        x: Double? = null,
        y: Double? = null,
        key: String? = null,
        sessionId: String? = null,
        idempotencyKey: String? = null,
    ): SessionLiveInputResult {
        throw UnsupportedOperationException("当前数据源不支持会话输入下发")
    }

    /**
     * 订阅平台监督事件流（契约：`GET /api/open/v1/supervision/events`）。
     * 返回 null 表示当前数据源不支持事件流，界面自动回退为现行快照轮询。
     */
    fun observeSupervisionEvents(
        afterSeq: Long,
        projectId: String? = null,
    ): Flow<SupervisionStreamSignal>? = null
}

/** 监督仪表盘界面状态；错误文本必须是取数调用返回的真实错误，不允许用空态掩盖。 */
data class SupervisorUiState(
    val seats: List<SupervisorSeat> = emptyList(),
    val deviceGroups: List<SupervisorDeviceGroup> = emptyList(),
    val pendingDecisions: List<SupervisorDecisionTask> = emptyList(),
    val summary: SupervisorSummary = SupervisorSummary(),
    val sourceMode: SupervisorSourceMode = SupervisorSourceMode.PLATFORM,
    val errorText: String? = null,
    val isLoading: Boolean = false,
    val connectionState: SupervisorConnectionState = SupervisorConnectionState.CONNECTING,
    val liveFeed: List<SupervisionLiveFeedItem> = emptyList(),
    val seatLiveActivity: Map<String, SupervisionLiveFeedItem> = emptyMap(),
)

/** 状态语义色（与 iOS 同一套）。 */
fun SupervisorSeatState.color(): Color = when (this) {
    SupervisorSeatState.STALLED -> Color(0xFFD93025)
    SupervisorSeatState.LEASE_EXPIRING -> Color(0xFFF29900)
    SupervisorSeatState.WORKING -> Color(0xFF1E8E3E)
    SupervisorSeatState.REVIEWING -> Color(0xFF1A73E8)
    SupervisorSeatState.NEEDS_DECISION -> Color(0xFFB06000)
    SupervisorSeatState.QUEUED -> Color(0xFF9334E6)
    SupervisorSeatState.IDLE -> Color(0xFF80868B)
}

private val TextSecondary = Color(0xFF6B6B6B)
private val TrackColor = Color(0xFFEBE9E6)
private val ChipSelectedBg = Color(0xFF292524)
private val ChipBorder = Color(0xFFE0DDD9)

/** 监督根界面：可见时订阅实时事件流（断线/不支持自动回退 30 秒轮询），不可见时断开省电省流量。 */
@Composable
fun SupervisorRoot(
    provider: SupervisorDataProvider,
    onOpenTasks: () -> Unit,
    onOpenTask: (String) -> Unit = {},
    /** N2：控制页「席位管理」卡进入时为 true——同板同能力，标题/引导切落点。 */
    seatManagementMode: Boolean = false,
) {
    var state by remember { mutableStateOf(SupervisorSnapshotCache.lastState?.copy(isLoading = false) ?: SupervisorUiState(isLoading = true)) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var selectedDecisionTask by remember { mutableStateOf<SupervisorDecisionTask?>(null) }
    val scope = rememberCoroutineScope()

    val lifecycleOwner = LocalLifecycleOwner.current
    val controller = remember(provider, scope) {
        SupervisorRealtimeController(
            provider = provider,
            scope = scope,
            onStateChange = { state = it },
        )
    }

    fun refresh() {
        controller.manualRefresh()
    }

    DisposableEffect(lifecycleOwner, controller) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> controller.setVisible(true)
                Lifecycle.Event.ON_STOP -> controller.setVisible(false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            controller.setVisible(true)
        }
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            controller.dispose()
        }
    }

    val now = System.currentTimeMillis() / 1000.0
    val decisionTask = selectedDecisionTask
    val selectedSeat = selectedId?.let { id -> state.seats.firstOrNull { it.id == id } }
    when {
        decisionTask != null -> {
            SupervisorDecisionTaskDetailScreen(
                initialTask = decisionTask,
                provider = provider,
                onBack = { selectedDecisionTask = null },
                onDecisionApplied = { updated ->
                    selectedDecisionTask = updated
                    refresh()
                },
            )
        }
        selectedSeat != null -> {
            SupervisorSeatDetailScreen(
                seat = selectedSeat,
                provider = provider,
                now = now,
                onBack = { selectedId = null },
                onOpenTask = onOpenTask,
                onDecisionApplied = { refresh() },
                onRefresh = { refresh() },
                onSeatIdRenamed = { newId ->
                    selectedId = newId
                    refresh()
                },
            )
        }
        else -> {
            SupervisorDashboardScreen(
                state = state,
                onRefresh = { controller.manualRefresh() },
                now = now,
                onSeatClick = { selectedId = it.id },
                onDecisionTaskClick = { selectedDecisionTask = it },
                onOpenApprovals = onOpenTasks,
                onOpenTask = onOpenTask,
                seatManagementMode = seatManagementMode,
            )
        }
    }
}

@Composable
fun SupervisorDashboardScreen(
    state: SupervisorUiState,
    onRefresh: () -> Unit,
    now: Double = System.currentTimeMillis() / 1000.0,
    onSeatClick: (SupervisorSeat) -> Unit = {},
    onDecisionTaskClick: (SupervisorDecisionTask) -> Unit = {},
    onOpenApprovals: () -> Unit = {},
    onOpenTask: (String) -> Unit = {},
    seatManagementMode: Boolean = false,
) {
    var filter by remember { mutableStateOf(SupervisorFilter.ALL) }
    val showPendingDecisions = state.pendingDecisions.isNotEmpty() &&
        (filter == SupervisorFilter.ALL || filter == SupervisorFilter.WAITING)
    // 270 监督页全页可滑：旧版外层非滚动 Column 把标题/汇总/筛选/
    // 流水/设备组钉死在上半截，只有底部席位 LazyColumn 能在剩余
    // 下半截滚动。整页合并为单个 LazyColumn：原固定段逐段 item，
    // 待决/席位条目（key 不变）提升到同一滚动流，保留懒加载。
    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("supervisor_dashboard_list"),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item(key = "supervisor_header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            if (seatManagementMode) "席位管理" else "席位监督",
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                        )
                        SupervisorConnectionBadge(connectionState = state.connectionState)
                    }
                    if (seatManagementMode) {
                        // N2 落点引导：改名/删除复用席位卡与详情既有能力；
                        // 新建席位不在此页，仍在控制 → Agent（与 iOS 卡副标题同口径）。
                        Text(
                            "点席位卡「管理席位（改 ID）」改名，详情内可删除席位；新建席位在控制 → Agent。",
                            fontSize = 11.sp,
                            color = TextSecondary,
                        )
                    }
                    if (state.sourceMode == SupervisorSourceMode.LOCAL || (!state.isLoading && state.errorText == null)) {
                        Text(
                            state.sourceMode.label,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (state.sourceMode == SupervisorSourceMode.LOCAL) {
                                Color(0xFFB06000)
                            } else {
                                TextSecondary
                            },
                        )
                    }
                }
                Button(onClick = onRefresh) { Text("刷新") }
            }
        }
        if (state.errorText == null && !state.isLoading || state.seats.isNotEmpty() || state.pendingDecisions.isNotEmpty()) {
            item(key = "supervisor_summary") {
                Column {
                    SupervisorSummaryView(
                        summary = state.summary,
                        selectedFilter = filter,
                        onSelectFilter = { filter = it },
                    )
                    Spacer(Modifier.height(10.dp))
                    if (state.pendingDecisions.isNotEmpty()) {
                        OutlinedButton(onClick = onOpenApprovals, modifier = Modifier.fillMaxWidth()) {
                            Text("前往任务中心待审批区（${state.pendingDecisions.size}）")
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                    FilterRow(filter = filter, onSelect = { filter = it })
                    Spacer(Modifier.height(10.dp))
                    SupervisionLiveFeedCard(
                        events = state.liveFeed,
                        connectionState = state.connectionState,
                    )
                }
            }
            state.deviceGroups.forEachIndexed { index, group ->
                item(key = "supervisor_device_group_$index") {
                    SupervisorDeviceGroupCard(group)
                }
            }
        }
        when {
            state.isLoading && state.seats.isEmpty() && state.pendingDecisions.isEmpty() -> {
                item(key = "supervisor_loading") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        CircularProgressIndicator()
                    }
                }
            }
            state.errorText != null -> {
                item(key = "supervisor_error") {
                    SupervisorErrorCard(state.errorText)
                }
            }
            state.seats.isEmpty() && state.pendingDecisions.isEmpty() -> {
                item(key = "supervisor_empty") {
                    Text("暂无席位数据", color = TextSecondary)
                }
            }
            else -> {
                val visible = filterSeatsForBoard(state.seats, filter, now)
                if (visible.isEmpty() && !showPendingDecisions) {
                    item(key = "supervisor_filter_empty") {
                        Text("该筛选下暂无席位", color = TextSecondary)
                    }
                } else {
                    if (showPendingDecisions) {
                        item(key = "pending_decisions_header") {
                            Text(
                                "待决任务（${state.pendingDecisions.size}）",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = SupervisorSeatState.NEEDS_DECISION.color(),
                            )
                        }
                        items(state.pendingDecisions, key = { "decision_${it.id}" }) { task ->
                            SupervisorPendingDecisionCard(
                                task = task,
                                now = now,
                                onClick = { onDecisionTaskClick(task) },
                            )
                        }
                    }
                    items(visible, key = { it.id }) { seat ->
                        SupervisorSeatCard(
                            seat = seat,
                            liveActivity = state.seatLiveActivity[seat.id],
                            now = now,
                            onClick = { onSeatClick(seat) },
                            onOpenTask = onOpenTask,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun SupervisorConnectionBadge(connectionState: SupervisorConnectionState) {
    val dotColor = when (connectionState) {
        SupervisorConnectionState.LIVE -> Color(0xFF1E8E3E)
        SupervisorConnectionState.FALLBACK_DISCONNECTED,
        SupervisorConnectionState.FALLBACK_UNSUPPORTED,
        -> Color(0xFFF29900)
        SupervisorConnectionState.CONNECTING,
        SupervisorConnectionState.DISCONNECTED,
        -> Color(0xFF80868B)
    }
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(dotColor.copy(alpha = 0.12f))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor),
        )
        Text(
            text = connectionState.label,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = dotColor,
        )
    }
}

@Composable
private fun FilterRow(filter: SupervisorFilter, onSelect: (SupervisorFilter) -> Unit) {
    val shape = RoundedCornerShape(50)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SupervisorFilter.chipFilters.forEach { option ->
            val isSelected = option == filter
            Box(
                modifier = Modifier
                    .clip(shape)
                    .background(if (isSelected) ChipSelectedBg else Color.White)
                    .border(1.dp, if (isSelected) ChipSelectedBg else ChipBorder, shape)
                    .semantics { selected = isSelected }
                    .clickable(role = Role.Button) { onSelect(option) }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(
                    option.label,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isSelected) Color.White else ChipSelectedBg,
                )
            }
        }
    }
}

private fun SupervisorSummaryItem.accentColor(): Color = when (this) {
    SupervisorSummaryItem.TOTAL_SEATS -> Color(0xFF202124)
    SupervisorSummaryItem.WORKING -> SupervisorSeatState.WORKING.color()
    SupervisorSummaryItem.REVIEWING -> SupervisorSeatState.REVIEWING.color()
    SupervisorSummaryItem.NEEDS_DECISION -> SupervisorSeatState.NEEDS_DECISION.color()
    SupervisorSummaryItem.QUEUED -> SupervisorSeatState.QUEUED.color()
    SupervisorSummaryItem.ZOMBIE -> Color(0xFF7A4A21)
    SupervisorSummaryItem.STALLED -> SupervisorSeatState.STALLED.color()
    SupervisorSummaryItem.BLOCKED -> Color(0xFFB3261E)
    SupervisorSummaryItem.LEASE -> Color(0xFFF29900)
    SupervisorSummaryItem.QUOTA -> Color(0xFF137333)
    SupervisorSummaryItem.WAKE -> Color(0xFF1A73E8)
    SupervisorSummaryItem.ANOMALY -> Color(0xFF9334E6)
}

@Composable
private fun SupervisorSummaryView(
    summary: SupervisorSummary,
    selectedFilter: SupervisorFilter,
    onSelectFilter: (SupervisorFilter) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SupervisorSummaryItem.values().toList().chunked(6).forEach { rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                rowItems.forEach { item ->
                    SummaryStat(
                        label = item.label,
                        value = item.count(summary),
                        color = item.accentColor(),
                        isSelected = item.isSelected(selectedFilter),
                        onClick = { onSelectFilter(item.targetFilter) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            }
            summary.missingTaskCountsText?.let { missing ->
                Text(missing, fontSize = 11.sp, color = Color(0xFFB3261E))
            }
            // 任务状态分段条（按任务数占比）。
            val parts = listOf(
                summary.workingTasks to SupervisorSeatState.WORKING.color(),
                summary.reviewingTasks to SupervisorSeatState.REVIEWING.color(),
                summary.needsDecisionTasks to SupervisorSeatState.NEEDS_DECISION.color(),
                summary.queuedTasks to SupervisorSeatState.QUEUED.color(),
                summary.zombieTasks to Color(0xFF7A4A21),
            )
            val total = parts.sumOf { it.first }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(6.dp)
                    .clip(RoundedCornerShape(3.dp))
                    .background(TrackColor),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (total > 0) {
                    parts.filter { it.first > 0 }.forEach { (count, color) ->
                        Box(
                            Modifier
                                .weight(count.toFloat())
                                .height(6.dp)
                                .background(color),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SummaryStat(
    label: String,
    value: Int,
    color: Color,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(10.dp)
    val containerColor = if (isSelected) ChipSelectedBg else Color.White
    val borderColor = if (isSelected) ChipSelectedBg else ChipBorder
    val valueColor = if (isSelected) Color.White else color
    val labelColor = if (isSelected) Color.White.copy(alpha = 0.85f) else TextSecondary
    Column(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(containerColor)
            .border(1.dp, borderColor, shape)
            .semantics { selected = isSelected }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 2.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("$value", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = valueColor, maxLines = 1)
        Text(label, fontSize = 11.sp, color = labelColor, maxLines = 1)
    }
}

@Composable
private fun SupervisorErrorCard(errorText: String?) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = errorText ?: "取数失败",
            color = Color(0xFFD93025),
            modifier = Modifier.padding(12.dp),
        )
    }
}

@Composable
private fun SupervisorDeviceGroupCard(group: SupervisorDeviceGroup) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(group.name, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            val online = group.online?.let { if (it) "在线" else "离线" } ?: "在线未知"
            val health = group.healthy?.let { if (it) "健康" else "异常" } ?: "健康未知"
            Text(
                "设备 · $online · $health · Agent ${group.agentCount} · 活动 ${group.activeAgentCount}" +
                    if (group.stale) " · 报告滞后" else "",
                fontSize = 11.sp,
                color = if (group.stale || group.online == false || group.healthy == false) Color(0xFFD93025) else TextSecondary,
            )
            group.agents.forEach { agent ->
                val percent = if (agent.stepsTotal != null && agent.stepsTotal > 0 && agent.stepsDone != null && agent.stepsDone in 0..agent.stepsTotal) " · ${kotlin.math.round(100.0 * agent.stepsDone / agent.stepsTotal).toInt()}%" else ""
                Text("· ${agent.name} · ${agent.state ?: "状态未知"}$percent${agent.currentStep?.let { " · $it" } ?: ""}", fontSize = 10.sp, color = TextSecondary)
            }
        }
    }
}

private fun liveFeedBadgeColor(type: SupervisionStreamEventType): Color = when (type) {
    SupervisionStreamEventType.TOOL_CALL -> Color(0xFF1A73E8)
    SupervisionStreamEventType.TASK_PROGRESS -> Color(0xFF1E8E3E)
    SupervisionStreamEventType.TASK_CLAIMED -> Color(0xFF9334E6)
    SupervisionStreamEventType.TASK_SUBMITTED -> Color(0xFF0B8043)
    SupervisionStreamEventType.TASK_VERDICT -> Color(0xFFB06000)
    SupervisionStreamEventType.TASK_REQUEUED -> Color(0xFFD93025)
    else -> Color(0xFF5F6368)
}

private fun formatLiveFeedTime(at: Double?): String {
    if (at == null || at <= 0.0) return "--:--:--"
    return java.time.Instant.ofEpochSecond(at.toLong())
        .atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss"))
}

@Composable
private fun SupervisionLiveFeedCard(
    events: List<SupervisionLiveFeedItem>,
    connectionState: SupervisorConnectionState,
) {
    var expanded by remember { mutableStateOf(true) }
    val listState = rememberLazyListState()
    LaunchedEffect(events.size) {
        if (expanded && events.isNotEmpty()) {
            listState.animateScrollToItem(events.lastIndex)
        }
    }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("实时流水", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        "${events.size} 条",
                        fontSize = 11.sp,
                        color = TextSecondary,
                    )
                }
                Text(
                    text = if (expanded) "收起" else "展开",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color(0xFF1A73E8),
                    modifier = Modifier.clickable(role = Role.Button) { expanded = !expanded },
                )
            }
            if (expanded) {
                if (events.isEmpty()) {
                    Text(
                        text = if (connectionState.isLive) {
                            "暂无实时流水（等待席位进度或工具调用）"
                        } else {
                            "暂无实时流水（当前：${connectionState.label}）"
                        },
                        fontSize = 11.sp,
                        color = TextSecondary,
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 148.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        items(events, key = { it.id }) { item ->
                            val badgeColor = liveFeedBadgeColor(item.type)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color(0xFFF7F7F5))
                                    .padding(horizontal = 8.dp, vertical = 5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = formatLiveFeedTime(item.at),
                                    fontSize = 10.sp,
                                    color = TextSecondary,
                                )
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(badgeColor.copy(alpha = 0.14f))
                                        .padding(horizontal = 5.dp, vertical = 1.dp),
                                ) {
                                    Text(
                                        text = item.type.badgeLabel,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = badgeColor,
                                    )
                                }
                                Text(
                                    text = "${item.displayActor} · ${item.displayText}",
                                    fontSize = 11.sp,
                                    color = Color(0xFF202124),
                                    maxLines = 1,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SupervisorSeatCard(
    seat: SupervisorSeat,
    liveActivity: SupervisionLiveFeedItem? = null,
    now: Double,
    onClick: () -> Unit = {},
    onOpenTask: (String) -> Unit = {},
) {
    val state = seat.displayState(now)
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp)) {
            Box(
                Modifier
                    .width(4.dp)
                    .height(64.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(state.color()),
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(presenceColor(seat.presenceState)),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(seat.name, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(state.color().copy(alpha = 0.12f))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(seat.stalledText(now) ?: state.label, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = state.color())
                    }
                }

                seat.turnStateLabel()?.let { turnLabel ->
                    Text(
                        buildString {
                            append("轮次 · ").append(turnLabel)
                            seat.displayStage?.takeIf { it.isNotBlank() }?.let { append(" · 阶段 · ").append(it) }
                            if (seat.turnPaused) append(" · 已暂停")
                            if (seat.turnStale) append(" · 报告滞后")
                        },
                        fontSize = 11.sp,
                        color = TextSecondary,
                        maxLines = 1,
                    )
                }

                val doingText = seat.liveDoingText(liveActivity)
                val unreported = seat.isUnreported(liveActivity)
                if (doingText != null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xFFE8F5E9))
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(Color(0xFF1E8E3E)),
                        )
                        Text(
                            text = "正在做：$doingText",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color(0xFF137333),
                            maxLines = 2,
                        )
                    }
                } else if (unreported) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xFFFEF7E0))
                            .padding(horizontal = 8.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(
                            Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(Color(0xFFB06000)),
                        )
                        Text(
                            text = "无汇报 · 席位未上报进度",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color(0xFFB06000),
                            maxLines = 1,
                        )
                    }
                }

                val task = seat.currentTask
                if (task == null) {
                    val latest = seat.taskTimeline.firstOrNull()
                    Text(
                        if (latest != null)
                            "最近单 · ${latest.title.ifBlank { latest.id }} · ${latest.state}"
                        else "当前无任务",
                        fontSize = 12.sp,
                        color = TextSecondary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFFf7f7f5))
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    )
                } else {
                    TextButton(onClick = { onOpenTask(task.id) }) {
                        Text(task.title.ifBlank { "未命名任务" }, fontSize = 13.sp, maxLines = 1)
                    }
                    val percent = seat.verifiedProgressPercent
                    val done = seat.stepsDone ?: task.stepsDone
                    val total = seat.stepsTotal ?: task.stepsTotal
                    if (percent != null && done != null && total != null) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            SupervisorBar(percent / 100.0, if (seat.isStalled(now)) Color(0xFFD93025) else Color(0xFF1E8E3E), Modifier.weight(1f))
                            Spacer(Modifier.width(6.dp))
                            Text("$done/$total 步 · $percent%", fontSize = 11.sp, color = if (seat.isStalled(now)) Color(0xFFD93025) else TextSecondary)
                        }
                        seat.currentStep?.takeIf { it.isNotBlank() }?.let { step ->
                            Text("当前步骤 · $step", fontSize = 11.sp, color = TextSecondary, maxLines = 2)
                        }
                    } else {
                        Text(
                            "阶段 · ${seat.displayStage ?: "—"} · 最后活动 ${SupervisorTime.minutesAgo(seat.turnLastActivityAt ?: task.lastProgressAt ?: seat.lastActionAt, now)}",
                            fontSize = 11.sp,
                            color = TextSecondary,
                            maxLines = 2,
                        )
                    }
                    seat.progressMessage?.takeIf { it.isNotBlank() }?.let { message ->
                        Text("进度说明 · $message", fontSize = 11.sp, color = TextSecondary, maxLines = 3)
                    }
                    task.lastProgressAt?.let { progressAt ->
                        Text(
                            "最后进度 ${SupervisorTime.minutesAgo(progressAt, now)}",
                            fontSize = 11.sp,
                            color = if (seat.isStalled(now)) Color(0xFFD93025) else TextSecondary,
                        )
                    }
                    task.leaseExpiresAt?.let { leaseExpiresAt ->
                        Text(
                            "租约剩余 ${supervisorCountdown(leaseExpiresAt - now)}",
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (seat.isLeaseExpiring(now)) Color(0xFFF29900) else TextSecondary,
                        )
                    }
                }

                // 271 席位增删改入口可见：卡内直达详情改席位 ID
                // （rename_seat_id）；新增席位在控制 → Agent。
                TextButton(onClick = onClick) {
                    Text("管理席位（改 ID） ›", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
                val extra = listOfNotNull(
                    seat.reviewerText?.let { "审查人 $it" },
                    seat.latestDeliveryText?.let { "最近交付 $it" },
                    seat.anomalyText?.let { "异常 $it" },
                    seat.quotaText?.let { "额度 $it" },
                    seat.wakeMethod?.let { "唤醒 $it" },
                ).joinToString(" · ")
                if (extra.isNotBlank()) Text(extra, fontSize = 11.sp, color = TextSecondary)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("在场：${SupervisorTime.minutesAgo(seat.lastActionAt, now)}", fontSize = 11.sp, color = TextSecondary)
                    Spacer(Modifier.weight(1f))
                    Text(
                        "排队 ${seat.taskCounts.queuedWork} · 待审 ${seat.taskCounts.pendingReview} · 僵尸 ${seat.taskCounts.zombieSubtask} · 在办 ${seat.taskCounts.inProgress} · 待决 ${seat.taskCounts.needsDecision}",
                        fontSize = 11.sp,
                        color = TextSecondary,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(Color(0xFFf2f0ed))
                            .padding(horizontal = 7.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }
}

private fun presenceColor(presenceState: String?): Color = when (presenceState) {
    "online" -> Color(0xFF1E8E3E)
    "background" -> Color(0xFFF29900)
    else -> Color(0xFFBDC1C6)
}

/** 细条形量表：底槽 + 按比例填充。 */
@Composable
private fun SupervisorBar(fraction: Double, color: Color, modifier: Modifier = Modifier) {
    Box(
        modifier
            .height(5.dp)
            .clip(RoundedCornerShape(3.dp))
            .background(TrackColor),
    ) {
        Box(
            Modifier
                .fillMaxWidth(fraction.coerceIn(0.0, 1.0).toFloat())
                .height(5.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(color),
        )
    }
}

// MARK: - 席位详情

@Composable
fun SupervisorSeatDetailScreen(
    seat: SupervisorSeat,
    provider: SupervisorDataProvider,
    now: Double,
    onBack: () -> Unit,
    onOpenTask: (String) -> Unit,
    onDecisionApplied: () -> Unit = {},
    onRefresh: () -> Unit = {},
    onSeatIdRenamed: (String) -> Unit = {},
) {
    var events by remember(seat.id) { mutableStateOf<List<SupervisorTaskEvent>?>(null) }
    var detailTask by remember(seat.id) { mutableStateOf<SupervisorCurrentTask?>(null) }
    var detailReloadNonce by remember(seat.id) { mutableStateOf(0) }
    var nudgeText by remember(seat.id) { mutableStateOf<String?>(null) }
    var nudgeIsError by remember(seat.id) { mutableStateOf(false) }
    var nudging by remember(seat.id) { mutableStateOf(false) }
    var decidedState by remember(seat.id, seat.currentTask?.id) { mutableStateOf<String?>(null) }
    var decisionBanner by remember(seat.id, seat.currentTask?.id) { mutableStateOf<String?>(null) }
    var actionFeedback by remember(seat.id) { mutableStateOf<String?>(null) }
    var actionFeedbackIsError by remember(seat.id) { mutableStateOf(false) }
    var executingAction by remember(seat.id) { mutableStateOf<SupervisorTaskExecutionAction?>(null) }
    var activeDialog by remember(seat.id) { mutableStateOf<SupervisorTaskExecutionAction?>(null) }
    var actionReason by remember(seat.id) { mutableStateOf("") }
    var reassignCandidates by remember(seat.id) { mutableStateOf<List<SupervisorChannelMember>>(emptyList()) }
    var loadingCandidates by remember(seat.id) { mutableStateOf(false) }
    var candidatesError by remember(seat.id) { mutableStateOf<String?>(null) }
    var selectedReassignAgentId by remember(seat.id) { mutableStateOf<String?>(null) }
    var showRenameInputDialog by remember(seat.id) { mutableStateOf(false) }
    var showRenameConfirmDialog by remember(seat.id) { mutableStateOf(false) }
    var newSeatIdInput by remember(seat.id) { mutableStateOf("") }
    var renamingSeatId by remember(seat.id) { mutableStateOf(false) }
    var showDeleteSeatConfirmDialog by remember(seat.id) { mutableStateOf(false) }
    var deletingSeat by remember(seat.id) { mutableStateOf(false) }
    var deleteSeatFeedback by remember(seat.id) { mutableStateOf<String?>(null) }
    var renameFeedback by remember(seat.id) { mutableStateOf<String?>(null) }
    var renameResult by remember(seat.id) { mutableStateOf<SupervisorSeatIdRenameResult?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(seat.currentTask?.id, decidedState, detailReloadNonce) {
        val currentTask = seat.currentTask
        if (currentTask == null) {
            detailTask = null
            events = emptyList()
            return@LaunchedEffect
        }
        try {
            val detail = provider.loadSeatTaskDetail(currentTask.id)
            if (detail != null) {
                detailTask = detail.task
                events = detail.events
            } else {
                detailTask = null
                events = provider.loadTaskEvents(currentTask.id)
            }
        } catch (e: Exception) {
            detailTask = null
            events = emptyList()
        }
    }

    val effectiveTask = detailTask ?: seat.currentTask
    val availableActions = remember(effectiveTask, now) {
        effectiveTask?.let { SupervisorTaskActionMatrix.availableActions(it, now) }.orEmpty()
    }

    if (showDeleteSeatConfirmDialog) {
        AlertDialog(
            onDismissRequest = { if (!deletingSeat) showDeleteSeatConfirmDialog = false },
            title = { Text("确认删除席位？") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "确认删除席位「${seat.name}」（ID：${seat.id}）？\n机主删除席位：软删除并撤销该席位令牌，任务和消息历史保留。机主席位不可删除；仍有 claimed 在途单的席位会被服务端拒绝，未领取的排队单将解绑为未指派。",
                        fontSize = 13.sp,
                    )
                    if (deletingSeat) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp))
                        }
                    }
                    deleteSeatFeedback?.let {
                        Text(it, fontSize = 12.sp, color = Color(0xFFD93025))
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (!deletingSeat) {
                            deletingSeat = true
                            deleteSeatFeedback = null
                            scope.launch {
                                try {
                                    provider.deleteSeat(seat.id)
                                    showDeleteSeatConfirmDialog = false
                                    onRefresh()
                                    onBack()
                                } catch (e: Exception) {
                                    deleteSeatFeedback = e.message ?: "删除席位失败"
                                } finally {
                                    deletingSeat = false
                                }
                            }
                        }
                    },
                    enabled = !deletingSeat,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD93025)),
                ) { Text(if (deletingSeat) "删除中…" else "确认删除") }
            },
            dismissButton = {
                TextButton(
                    onClick = { showDeleteSeatConfirmDialog = false },
                    enabled = !deletingSeat,
                ) { Text("取消") }
            },
        )
    }

    if (showRenameInputDialog) {
        AlertDialog(
            onDismissRequest = { showRenameInputDialog = false },
            title = { Text("修改席位 ID") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("输入新的席位 ID。下一步会再次确认正式迁移。", fontSize = 13.sp)
                    OutlinedTextField(
                        value = newSeatIdInput,
                        onValueChange = { newSeatIdInput = it },
                        label = { Text("新席位 ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        newSeatIdInput = newSeatIdInput.trim()
                        showRenameInputDialog = false
                        showRenameConfirmDialog = true
                    },
                    enabled = newSeatIdInput.trim().isNotEmpty() && newSeatIdInput.trim() != seat.id,
                ) { Text("继续") }
            },
            dismissButton = {
                TextButton(onClick = { showRenameInputDialog = false }) { Text("取消") }
            },
        )
    }

    if (showRenameConfirmDialog) {
        AlertDialog(
            onDismissRequest = { if (!renamingSeatId) showRenameConfirmDialog = false },
            title = { Text(if (renameResult == null) "确认正式迁移席位 ID？" else "席位 ID 迁移成功") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (renameResult == null) {
                        Text(
                            "即将正式迁移席位 ID：\n${seat.id} → $newSeatIdInput\n\n此操作会更新席位标识，并由服务端保留旧 ID 别名以兼容迁移。请确认这是预期变更。",
                            fontSize = 13.sp,
                        )
                    } else {
                        val completed = renameResult!!
                        Text(
                            "已完成正式迁移：\n${completed.oldId} → ${completed.newId}\n旧 ID 别名有效至：${completed.aliasExpiresAt}",
                            fontSize = 13.sp,
                            color = Color(0xFF1E8E3E),
                        )
                    }
                    if (renamingSeatId) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp))
                        }
                    }
                    renameFeedback?.takeIf { renameResult == null }?.let {
                        Text(it, fontSize = 12.sp, color = Color(0xFFD93025))
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val completed = renameResult
                        if (completed != null) {
                            showRenameConfirmDialog = false
                            onSeatIdRenamed(completed.newId)
                        } else if (!renamingSeatId) {
                            renamingSeatId = true
                            renameFeedback = null
                            scope.launch {
                                try {
                                    val result = provider.renameSeatId(seat.id, newSeatIdInput.trim())
                                    renameResult = result
                                    renameFeedback = "席位 ID 已成功迁移。"
                                } catch (e: Exception) {
                                    renameFeedback = e.message ?: "席位 ID 迁移失败"
                                } finally {
                                    renamingSeatId = false
                                }
                            }
                        }
                    },
                    enabled = !renamingSeatId,
                    colors = if (renameResult == null) {
                        ButtonDefaults.buttonColors(containerColor = Color(0xFFD93025))
                    } else {
                        ButtonDefaults.buttonColors()
                    },
                ) {
                    Text(
                        when {
                            renamingSeatId -> "迁移中…"
                            renameResult != null -> "完成并刷新"
                            else -> "确认正式迁移"
                        },
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showRenameConfirmDialog = false },
                    enabled = !renamingSeatId,
                ) { Text(if (renameResult == null) "返回" else "稍后") }
            },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onBack) { Text("‹ 返回") }
            Spacer(Modifier.width(10.dp))
            Text(seat.name, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                DataRow("席位 ID", seat.id)
                if (seat.id == "app" || seat.id == "local-app") {
                    Text(
                        "机主身份已合并隐藏，不可改名或删除。",
                        fontSize = 12.sp,
                        color = TextSecondary,
                    )
                } else {
                OutlinedButton(
                    onClick = {
                        newSeatIdInput = ""
                        renameFeedback = null
                        renameResult = null
                        showRenameInputDialog = true
                    },
                    enabled = !renamingSeatId,
                ) { Text("修改席位 ID") }
                OutlinedButton(
                    onClick = {
                        deleteSeatFeedback = null
                        showDeleteSeatConfirmDialog = true
                    },
                    enabled = !deletingSeat,
                ) { Text("删除席位", color = Color(0xFFD93025)) }
                }
                renameFeedback?.let { message ->
                    Text(
                        message,
                        fontSize = 12.sp,
                        color = if (renameResult != null) Color(0xFF1E8E3E) else Color(0xFFD93025),
                    )
                }
            }
        }

        SupervisorSeatCard(seat = seat, now = now)

        SessionLiveSection(seat = seat, provider = provider)

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("运行数据", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = TextSecondary)
                DataRow("在场", "${seat.presenceState ?: "未知"} · ${SupervisorTime.minutesAgo(seat.lastActionAt, now)}")
                DataRow("轮次状态", seat.turnStateLabel() ?: "—")
                seat.displayStage?.takeIf { it.isNotBlank() }?.let { DataRow("阶段", it) }
                seat.deviceId?.let { DataRow("设备 ID", it) }
                seat.deviceName?.let { DataRow("设备名称", it) }
                seat.lastReportAt?.let { DataRow("最后报告", SupervisorTime.minutesAgo(it, now)) }
                seat.agentKind?.let { DataRow("Agent 类型", it) }
                seat.turnOnline?.let { DataRow("设备在线", if (it) "在线" else "离线") }
                seat.turnHealthy?.let { DataRow("设备健康", if (it) "健康" else "异常") }
                if (seat.turnPaused) DataRow("轮次覆盖", "已暂停")
                if (seat.turnStale) DataRow("轮次覆盖", "报告滞后")
                seat.verifiedProgressPercent?.let { percent ->
                    val done = seat.stepsDone ?: seat.currentTask?.stepsDone
                    val total = seat.stepsTotal ?: seat.currentTask?.stepsTotal
                    if (done != null && total != null) DataRow("步骤进度", "$done/$total 步 · $percent%")
                }
                seat.currentStep?.takeIf { it.isNotBlank() }?.let { DataRow("当前步骤", it) }
                seat.progressMessage?.takeIf { it.isNotBlank() }?.let { DataRow("进度说明", it) }
                DataRow("最后活动", SupervisorTime.minutesAgo(seat.turnLastActivityAt ?: seat.currentTask?.lastProgressAt, now))
                DataRow("最后进度", SupervisorTime.minutesAgo(seat.currentTask?.lastProgressAt, now))
                DataRow(
                    "租约剩余",
                    seat.currentTask?.leaseExpiresAt?.let { supervisorCountdown(it - now) } ?: "—",
                )
                DataRow("排队数", "${seat.queuedCount}")
                DataRow("待审数", "${seat.taskCounts.pendingReview}")
                DataRow("僵尸数", "${seat.taskCounts.zombieSubtask}")
                DataRow("在办数", "${seat.taskCounts.inProgress}")
                DataRow("待决数", "${seat.taskCounts.needsDecision}")
                seat.tasks.forEach { task ->
                    DataRow("任务", "${task.title.ifBlank { task.id }} · ${task.supervisionLine()}")
                }
            }
        }

        if (seat.taskTimeline.isNotEmpty()) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("派单全流程", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = TextSecondary)
                    seat.taskTimeline.forEach { timelineTask ->
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                "${timelineTask.title.ifBlank { timelineTask.id }} · ${timelineTask.state}" +
                                    (timelineTask.verdict?.let { " · $it" } ?: ""),
                                fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                            )
                            if (timelineTask.eventsTruncated) {
                                Text("事件过多，仅显示首尾。", fontSize = 11.sp, color = TextSecondary)
                            }
                            timelineTask.events.forEach { event ->
                                Row(verticalAlignment = Alignment.Top) {
                                    Box(
                                        Modifier.padding(top = 4.dp).size(8.dp)
                                            .clip(CircleShape)
                                            .background(Color(0xFF1E8E3E)),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Column {
                                        Text(
                                            "${supervisorDateTime(event.at)} · ${event.who} · ${event.kind}",
                                            fontSize = 11.sp, color = TextSecondary,
                                        )
                                        if (event.text.isNotBlank()) {
                                            Text(event.text, fontSize = 12.sp, maxLines = 4)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (seat.currentTask != null) {
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("任务轨迹", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = TextSecondary)
                    val loaded = events
                    when {
                        loaded == null -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                            CircularProgressIndicator()
                        }
                        loaded.isEmpty() -> Text("暂无轨迹记录", fontSize = 12.sp, color = TextSecondary)
                        else -> {
                            loaded.forEach { event ->
                                Row(verticalAlignment = Alignment.Top) {
                                    Box(
                                        Modifier
                                            .padding(top = 4.dp)
                                            .size(8.dp)
                                            .clip(CircleShape)
                                            .background(if (event.isAlert) Color(0xFFD93025) else Color(0xFF1E8E3E)),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Column {
                                        Text(
                                            event.label,
                                            fontSize = 13.sp,
                                            color = if (event.isAlert) Color(0xFFD93025) else Color(0xFF202124),
                                        )
                                        Text(supervisorDateTime(event.at), fontSize = 11.sp, color = TextSecondary)
                                    }
                                }
                            }
                            if (loaded.any { it.synthesized }) {
                                Text("平台未返回事件流，以上为任务字段记录点。", fontSize = 11.sp, color = TextSecondary)
                            }
                        }
                    }
                }
            }

            val currentTask = seat.currentTask
            val effectiveIsNeedsDecision = currentTask.isNeedsDecision && decidedState == null
            if (effectiveIsNeedsDecision) {
                SupervisorDecisionSection(
                    taskId = currentTask.id,
                    expectedVersion = currentTask.version,
                    provider = provider,
                    onDecided = { result ->
                        decidedState = result.state
                        decisionBanner = if (result.state == "done") "裁定已生效：已确认完成。" else "裁定已生效：已取消任务。"
                        onDecisionApplied()
                    },
                )
            }
            decisionBanner?.let { banner ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        banner,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFF1E8E3E),
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = { onOpenTask(currentTask.id) }, modifier = Modifier.weight(1f)) { Text("查看任务") }
                Button(
                    onClick = {
                        nudging = true
                        scope.launch {
                            try {
                                provider.nudge(seat)
                                nudgeText = "催办已发出（频道 @ 帖）。"
                                nudgeIsError = false
                            } catch (e: Exception) {
                                nudgeText = e.message ?: "催办失败"
                                nudgeIsError = true
                            } finally {
                                nudging = false
                            }
                        }
                    },
                    enabled = !nudging,
                    modifier = Modifier.weight(1f),
                ) { Text(if (nudging) "发送中…" else "催办") }
            }
            nudgeText?.let {
                Text(it, fontSize = 12.sp, color = if (nudgeIsError) Color(0xFFD93025) else TextSecondary)
            }

            if (effectiveTask != null && availableActions.isNotEmpty()) {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("执行动作", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = TextSecondary)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (SupervisorTaskExecutionAction.REQUEUE in availableActions) {
                                OutlinedButton(
                                    onClick = {
                                        actionReason = "监督页重排入队"
                                        activeDialog = SupervisorTaskExecutionAction.REQUEUE
                                    },
                                    enabled = executingAction == null,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        if (executingAction == SupervisorTaskExecutionAction.REQUEUE) "重排中…" else "重排入队",
                                        fontSize = 12.sp,
                                    )
                                }
                            }
                            if (SupervisorTaskExecutionAction.REASSIGN in availableActions) {
                                OutlinedButton(
                                    onClick = {
                                        actionReason = "监督页转派席位"
                                        selectedReassignAgentId = null
                                        candidatesError = null
                                        activeDialog = SupervisorTaskExecutionAction.REASSIGN
                                        loadingCandidates = true
                                        scope.launch {
                                            try {
                                                val list = provider.loadReassignCandidates(effectiveTask.channelId)
                                                reassignCandidates = list
                                                selectedReassignAgentId = list.firstOrNull {
                                                    it.id != (effectiveTask.assigneeId ?: seat.id)
                                                }?.id ?: list.firstOrNull()?.id
                                            } catch (e: Exception) {
                                                reassignCandidates = emptyList()
                                                candidatesError = e.message ?: "读取频道成员名单失败"
                                            } finally {
                                                loadingCandidates = false
                                            }
                                        }
                                    },
                                    enabled = executingAction == null,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        if (executingAction == SupervisorTaskExecutionAction.REASSIGN) "转派中…" else "转派席位",
                                        fontSize = 12.sp,
                                    )
                                }
                            }
                            if (SupervisorTaskExecutionAction.CANCEL in availableActions) {
                                Button(
                                    onClick = {
                                        actionReason = "监督页取消任务"
                                        activeDialog = SupervisorTaskExecutionAction.CANCEL
                                    },
                                    enabled = executingAction == null,
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD93025)),
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text(
                                        if (executingAction == SupervisorTaskExecutionAction.CANCEL) "取消中…" else "取消任务",
                                        fontSize = 12.sp,
                                    )
                                }
                            }
                        }
                        actionFeedback?.let { feedback ->
                            Text(
                                feedback,
                                fontSize = 12.sp,
                                color = if (actionFeedbackIsError) Color(0xFFD93025) else Color(0xFF1E8E3E),
                            )
                        }
                    }
                }
            }
        }
    }

    val dialogAction = activeDialog
    if (dialogAction != null && effectiveTask != null) {
        val taskTitle = effectiveTask.title.ifBlank { effectiveTask.id }
        when (dialogAction) {
            SupervisorTaskExecutionAction.REQUEUE -> {
                AlertDialog(
                    onDismissRequest = { if (executingAction == null) activeDialog = null },
                    title = { Text("重排入队") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("将任务「$taskTitle」重新放回排队（queued），清除当前过期租约或释放待裁定状态。", fontSize = 13.sp)
                            OutlinedTextField(
                                value = actionReason,
                                onValueChange = { actionReason = it },
                                label = { Text("重排理由") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    },
                    confirmButton = {
                        Button(
                            onClick = {
                                val reason = actionReason.trim()
                                activeDialog = null
                                executingAction = SupervisorTaskExecutionAction.REQUEUE
                                scope.launch {
                                    try {
                                        val res = provider.requeueTask(
                                            taskId = effectiveTask.id,
                                            reason = reason,
                                            expectedVersion = effectiveTask.version,
                                        )
                                        actionFeedback = res.message
                                        actionFeedbackIsError = false
                                        detailReloadNonce += 1
                                        onRefresh()
                                    } catch (e: Exception) {
                                        actionFeedback = e.message ?: "重排失败"
                                        actionFeedbackIsError = true
                                    } finally {
                                        executingAction = null
                                    }
                                }
                            },
                            enabled = actionReason.isNotBlank() && executingAction == null,
                        ) { Text("确认重排") }
                    },
                    dismissButton = {
                        TextButton(onClick = { activeDialog = null }) { Text("返回") }
                    },
                )
            }
            SupervisorTaskExecutionAction.CANCEL -> {
                AlertDialog(
                    onDismissRequest = { if (executingAction == null) activeDialog = null },
                    title = { Text("确认取消任务？", color = Color(0xFFD93025)) },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "任务：「$taskTitle」\n影响：取消后任务将进入终态（cancelled），不可直接恢复；若当前正在执行，将清除认领与租约并作废待派发记录。",
                                fontSize = 13.sp,
                            )
                            OutlinedTextField(
                                value = actionReason,
                                onValueChange = { actionReason = it },
                                label = { Text("取消理由") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    },
                    confirmButton = {
                        Button(
                            onClick = {
                                val reason = actionReason.trim()
                                activeDialog = null
                                executingAction = SupervisorTaskExecutionAction.CANCEL
                                scope.launch {
                                    try {
                                        val res = provider.cancelTask(
                                            taskId = effectiveTask.id,
                                            reason = reason,
                                            expectedVersion = effectiveTask.version,
                                        )
                                        actionFeedback = res.message
                                        actionFeedbackIsError = false
                                        detailReloadNonce += 1
                                        onRefresh()
                                    } catch (e: Exception) {
                                        actionFeedback = e.message ?: "取消任务失败"
                                        actionFeedbackIsError = true
                                    } finally {
                                        executingAction = null
                                    }
                                }
                            },
                            enabled = actionReason.isNotBlank() && executingAction == null,
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFD93025)),
                        ) { Text("确认取消") }
                    },
                    dismissButton = {
                        TextButton(onClick = { activeDialog = null }) { Text("返回") }
                    },
                )
            }
            SupervisorTaskExecutionAction.REASSIGN -> {
                AlertDialog(
                    onDismissRequest = { if (executingAction == null) activeDialog = null },
                    title = { Text("转派席位") },
                    text = {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("为任务「$taskTitle」选择新的频道成员席位：", fontSize = 13.sp)
                            when {
                                loadingCandidates -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                                    CircularProgressIndicator(modifier = Modifier.size(24.dp))
                                }
                                candidatesError != null -> Text(candidatesError ?: "", fontSize = 12.sp, color = Color(0xFFD93025))
                                reassignCandidates.isEmpty() -> Text("未获取到频道成员名单，无法转派。", fontSize = 12.sp, color = TextSecondary)
                                else -> {
                                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        reassignCandidates.forEach { member ->
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clickable { selectedReassignAgentId = member.id }
                                                    .padding(vertical = 2.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                            ) {
                                                RadioButton(
                                                    selected = selectedReassignAgentId == member.id,
                                                    onClick = { selectedReassignAgentId = member.id },
                                                )
                                                Spacer(Modifier.width(6.dp))
                                                val suffix = member.role?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
                                                Text("${member.name}$suffix", fontSize = 13.sp)
                                            }
                                        }
                                    }
                                }
                            }
                            OutlinedTextField(
                                value = actionReason,
                                onValueChange = { actionReason = it },
                                label = { Text("转交理由") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    },
                    confirmButton = {
                        Button(
                            onClick = {
                                val targetAgent = selectedReassignAgentId ?: return@Button
                                val reason = actionReason.trim()
                                activeDialog = null
                                executingAction = SupervisorTaskExecutionAction.REASSIGN
                                scope.launch {
                                    try {
                                        val res = provider.reassignTask(
                                            taskId = effectiveTask.id,
                                            agentId = targetAgent,
                                            reason = reason,
                                            expectedVersion = effectiveTask.version,
                                        )
                                        actionFeedback = res.message
                                        actionFeedbackIsError = false
                                        detailReloadNonce += 1
                                        onRefresh()
                                    } catch (e: Exception) {
                                        actionFeedback = e.message ?: "转派失败"
                                        actionFeedbackIsError = true
                                    } finally {
                                        executingAction = null
                                    }
                                }
                            },
                            enabled = !selectedReassignAgentId.isNullOrBlank() && actionReason.isNotBlank() && executingAction == null,
                        ) { Text("确认转派") }
                    },
                    dismissButton = {
                        TextButton(onClick = { activeDialog = null }) { Text("返回") }
                    },
                )
            }
        }
    }
}

/**
 * 会话直播区块：席位详情可见时每约 3 秒轮询快照（轮询刷新，不是推送直播），
 * 离开详情或切后台即停止。无会话帧时如实展示任务动态并标注来源；
 * 可下发指令文本，也可在画面区点按发送归一化坐标 tap。
 */
@Composable
private fun SessionLiveSection(seat: SupervisorSeat, provider: SupervisorDataProvider) {
    var snapshot by remember(seat.id) { mutableStateOf<SessionLiveSnapshot?>(null) }
    var frames by remember(seat.id) { mutableStateOf<List<SessionLiveFrame>>(emptyList()) }
    var errorText by remember(seat.id) { mutableStateOf<String?>(null) }
    var instruction by remember(seat.id) { mutableStateOf("") }
    var sending by remember(seat.id) { mutableStateOf(false) }
    var feedback by remember(seat.id) { mutableStateOf<String?>(null) }
    var feedbackIsError by remember(seat.id) { mutableStateOf(false) }
    var lastTapText by remember(seat.id) { mutableStateOf<String?>(null) }
    var tapAreaSize by remember(seat.id) { mutableStateOf(IntSize.Zero) }
    val scope = rememberCoroutineScope()

    val lifecycleOwner = LocalLifecycleOwner.current
    var visible by remember(seat.id) { mutableStateOf(true) }
    DisposableEffect(lifecycleOwner, seat.id) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> visible = true
                Lifecycle.Event.ON_STOP -> visible = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        visible = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(seat.id, visible) {
        if (!visible) return@LaunchedEffect
        var afterSeq: Long? = snapshot?.nextAfterSeq
        var knownSessionId: String? = snapshot?.session?.sessionId
        while (true) {
            try {
                val fresh = provider.loadSessionLive(seat.id, afterSeq)
                val freshSessionId = fresh.session?.sessionId
                frames = if (knownSessionId != null && freshSessionId != knownSessionId) {
                    fresh.frames
                } else {
                    mergeSessionLiveFrames(frames, fresh.frames)
                }
                knownSessionId = freshSessionId
                snapshot = fresh
                afterSeq = fresh.nextAfterSeq ?: afterSeq
                errorText = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                errorText = e.message ?: "会话直播快照读取失败"
            }
            delay(3_000)
        }
    }

    fun sendInput(
        kind: SessionLiveInputKind,
        text: String? = null,
        x: Double? = null,
        y: Double? = null,
        onSuccess: () -> Unit = {},
    ) {
        sending = true
        scope.launch {
            try {
                val result = provider.sendSessionInput(
                    agentId = seat.id,
                    kind = kind,
                    text = text,
                    x = x,
                    y = y,
                    sessionId = snapshot?.session?.sessionId,
                    idempotencyKey = UUID.randomUUID().toString(),
                )
                val idSuffix = result.inputId?.let { "（$it）" } ?: ""
                feedback = "已下发 ${kind.wireName}：${result.status ?: "已受理"}$idSuffix"
                feedbackIsError = false
                onSuccess()
            } catch (e: Exception) {
                feedback = e.message ?: "会话输入下发失败"
                feedbackIsError = true
            } finally {
                sending = false
            }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("会话直播", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = TextSecondary)
            Text(
                "轮询刷新：可见时每约 3 秒拉取一次快照，不是推送直播。",
                fontSize = 11.sp,
                color = TextSecondary,
            )
            errorText?.let {
                Text(it, fontSize = 12.sp, color = Color(0xFFD93025))
            }
            val session = snapshot?.session
            if (session != null) {
                Text(
                    "会话：${session.title ?: session.sessionId} · ${session.state ?: "状态未知"}",
                    fontSize = 13.sp,
                )
                session.lastFrameAt?.let {
                    Text("最后帧：$it", fontSize = 11.sp, color = TextSecondary)
                }
            } else {
                Text(
                    if (snapshot == null) "正在读取会话快照…" else "暂无会话",
                    fontSize = 12.sp,
                    color = TextSecondary,
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(160.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(Color(0xFFF5F5F4))
                    .border(1.dp, ChipBorder, RoundedCornerShape(8.dp))
                    .onSizeChanged { tapAreaSize = it }
                    .pointerInput(seat.id, session?.sessionId) {
                        detectTapGestures { offset ->
                            val normalized = normalizeSessionLiveTap(
                                offset.x,
                                offset.y,
                                tapAreaSize.width,
                                tapAreaSize.height,
                            )
                            if (normalized == null) {
                                feedback = "画面区尺寸未知，无法换算点按坐标"
                                feedbackIsError = true
                            } else {
                                val (tapX, tapY) = normalized
                                lastTapText = "点按坐标 x=${"%.3f".format(tapX)}，y=${"%.3f".format(tapY)}"
                                sendInput(SessionLiveInputKind.TAP, x = tapX, y = tapY)
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("画面区（点按发送 tap）", fontSize = 12.sp, color = TextSecondary)
                    lastTapText?.let {
                        Text(it, fontSize = 12.sp, color = TextSecondary)
                    }
                }
            }

            if (frames.isNotEmpty()) {
                Text(
                    "会话帧（最近 ${minOf(frames.size, 20)} 条）",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextSecondary,
                )
                frames.takeLast(20).forEach { frame ->
                    Column {
                        val meta = listOfNotNull(frame.kind, frame.source, frame.at)
                            .joinToString(" · ")
                        if (meta.isNotBlank()) {
                            Text("#${frame.seq} $meta", fontSize = 11.sp, color = TextSecondary)
                        } else {
                            Text("#${frame.seq}", fontSize = 11.sp, color = TextSecondary)
                        }
                        Text(frame.text.ifBlank { "（空帧）" }, fontSize = 13.sp)
                    }
                }
            } else {
                val activity = snapshot?.activity.orEmpty()
                if (activity.isNotEmpty()) {
                    Text(
                        "无会话帧，以下为任务动态（来源：任务动态）",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = TextSecondary,
                    )
                    activity.takeLast(20).forEach { item ->
                        Column {
                            val meta = listOfNotNull(item.title, item.kind, item.at)
                                .joinToString(" · ")
                            if (meta.isNotBlank()) {
                                Text(meta, fontSize = 11.sp, color = TextSecondary)
                            }
                            Text(item.text.ifBlank { "（无文本）" }, fontSize = 13.sp)
                        }
                    }
                } else if (snapshot != null) {
                    Text("暂无会话帧与任务动态", fontSize = 12.sp, color = TextSecondary)
                }
            }

            val recentInputs = snapshot?.inputs.orEmpty().takeLast(5)
            if (recentInputs.isNotEmpty()) {
                Text(
                    "最近输入",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextSecondary,
                )
                recentInputs.forEach { input ->
                    val created = input.createdAt?.let { " · $it" } ?: ""
                    Text(
                        "${input.kind ?: "输入"} · ${input.status ?: "状态未知"}$created",
                        fontSize = 12.sp,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = instruction,
                    onValueChange = { instruction = it },
                    label = { Text("指令") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                Button(
                    onClick = {
                        sendInput(
                            SessionLiveInputKind.INSTRUCTION,
                            text = instruction,
                            onSuccess = { instruction = "" },
                        )
                    },
                    enabled = instruction.isNotBlank() && !sending,
                ) { Text(if (sending) "发送中…" else "发送") }
            }
            feedback?.let {
                Text(
                    it,
                    fontSize = 12.sp,
                    color = if (feedbackIsError) Color(0xFFD93025) else Color(0xFF1E8E3E),
                )
            }
        }
    }
}

@Composable
private fun DataRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, fontSize = 13.sp, color = TextSecondary)
        Spacer(Modifier.weight(1f))
        Text(value, fontSize = 13.sp)
    }
}

// MARK: - 云端待决任务卡、详情与机主裁定

@Composable
private fun SupervisorPendingDecisionCard(
    task: SupervisorDecisionTask,
    now: Double,
    onClick: () -> Unit,
) {
    val accent = SupervisorSeatState.NEEDS_DECISION.color()
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp)) {
            Box(
                Modifier
                    .width(4.dp)
                    .height(60.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(accent),
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        task.title.ifBlank { task.id },
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(6.dp))
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(50))
                            .background(accent.copy(alpha = 0.14f))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        Text(task.displayStateLabel, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = accent)
                    }
                }
                val meta = buildString {
                    task.assigneeName?.takeIf { it.isNotBlank() }?.let { append(it) }
                    if (task.round != null && task.maxRounds != null) {
                        if (isNotEmpty()) append(" · ")
                        append("第 ${task.round}/${task.maxRounds} 轮")
                    }
                    task.updatedAt?.let {
                        if (isNotEmpty()) append(" · ")
                        append(SupervisorTime.minutesAgo(it, now))
                    }
                }
                if (meta.isNotBlank()) {
                    Text(meta, fontSize = 11.sp, color = TextSecondary, maxLines = 1)
                }
                task.displayDecisionReason?.let { reason ->
                    Text(reason, fontSize = 12.sp, color = accent, maxLines = 2)
                }
                Text("点进详情裁定 ›", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = accent)
            }
        }
    }
}

@Composable
fun SupervisorDecisionTaskDetailScreen(
    initialTask: SupervisorDecisionTask,
    provider: SupervisorDataProvider,
    onBack: () -> Unit,
    onDecisionApplied: (SupervisorDecisionTask) -> Unit = {},
) {
    var task by remember(initialTask.id) { mutableStateOf(initialTask) }
    var events by remember(initialTask.id) { mutableStateOf<List<SupervisorTaskEvent>?>(null) }
    var decisionBanner by remember(initialTask.id) { mutableStateOf<String?>(null) }

    LaunchedEffect(initialTask.id, task.state) {
        try {
            provider.loadTaskDetail(initialTask.id)?.let { refreshed ->
                task = refreshed
            }
        } catch (_: Exception) {
            // 详情拉取失败保留已有快照字段，不掩盖页面内容。
        }
        events = try {
            provider.loadTaskEvents(initialTask.id)
        } catch (_: Exception) {
            emptyList()
        }
    }

    val badgeColor = when (task.state.lowercase()) {
        "needs_decision" -> SupervisorSeatState.NEEDS_DECISION.color()
        "done" -> Color(0xFF1E8E3E)
        "cancelled" -> Color(0xFFD93025)
        else -> Color(0xFF1A73E8)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = onBack) { Text("‹ 返回") }
            Spacer(Modifier.width(10.dp))
            Text("任务详情", fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            Box(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(badgeColor.copy(alpha = 0.14f))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            ) {
                Text(task.displayStateLabel, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = badgeColor)
            }
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(task.title.ifBlank { task.id }, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                DataRow("任务编号", task.id)
                DataRow("当前状态", task.displayStateLabel)
                task.assigneeName?.takeIf { it.isNotBlank() }?.let { DataRow("执行席位", it) }
                task.reviewerName?.takeIf { it.isNotBlank() }?.let { DataRow("审查席位", it) }
                if (task.round != null && task.maxRounds != null) {
                    DataRow("轮次", "${task.round}/${task.maxRounds}")
                }
                task.displayDecisionReason?.let { DataRow("待决原因", it) }
                task.branch?.takeIf { it.isNotBlank() }?.let { DataRow("分支", it) }
                task.commit?.takeIf { it.isNotBlank() }?.let { DataRow("提交", it.take(12)) }
                task.updatedAt?.let { DataRow("更新时间", supervisorDateTime(it)) }
                task.summary?.takeIf { it.isNotBlank() }?.let { summary ->
                    Spacer(Modifier.height(4.dp))
                    Text("交付摘要", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = TextSecondary)
                    Text(summary, fontSize = 13.sp)
                }
            }
        }

        decisionBanner?.let { banner ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Text(
                    banner,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color(0xFF1E8E3E),
                    modifier = Modifier.padding(12.dp),
                )
            }
        }

        // 仅 needs_decision 状态显示机主裁定区；非待决状态完全不显示。
        if (task.isNeedsDecision) {
            SupervisorDecisionSection(
                taskId = task.id,
                expectedVersion = task.version,
                provider = provider,
                onDecided = { result ->
                    val updated = result.task ?: task.copy(
                        state = result.state,
                        decisionReason = null,
                    )
                    task = updated
                    decisionBanner = if (result.state == "done") {
                        "裁定已生效：任务已确认完成。"
                    } else {
                        "裁定已生效：任务已取消。"
                    }
                    onDecisionApplied(updated)
                },
            )
        }

        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("任务轨迹", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = TextSecondary)
                val loaded = events
                when {
                    loaded == null -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                        CircularProgressIndicator()
                    }
                    loaded.isEmpty() -> Text("暂无轨迹记录", fontSize = 12.sp, color = TextSecondary)
                    else -> {
                        loaded.forEach { event ->
                            Row(verticalAlignment = Alignment.Top) {
                                Box(
                                    Modifier
                                        .padding(top = 4.dp)
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(if (event.isAlert) Color(0xFFD93025) else Color(0xFF1E8E3E)),
                                )
                                Spacer(Modifier.width(8.dp))
                                Column {
                                    Text(
                                        event.label,
                                        fontSize = 13.sp,
                                        color = if (event.isAlert) Color(0xFFD93025) else Color(0xFF202124),
                                    )
                                    Text(supervisorDateTime(event.at), fontSize = 11.sp, color = TextSecondary)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SupervisorDecisionSection(
    taskId: String,
    expectedVersion: Int?,
    provider: SupervisorDataProvider,
    onDecided: (SupervisorDecisionResult) -> Unit,
) {
    var reason by remember(taskId) { mutableStateOf("") }
    var submitting by remember(taskId) { mutableStateOf(false) }
    var errorText by remember(taskId) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun submit(action: SupervisorDecisionAction) {
        val trimmed = reason.trim()
        if (trimmed.isEmpty()) {
            errorText = "请填写裁定理由"
            return
        }
        submitting = true
        errorText = null
        scope.launch {
            try {
                val result = provider.decideTask(
                    taskId = taskId,
                    action = action,
                    reason = trimmed,
                    expectedVersion = expectedVersion,
                )
                onDecided(result)
            } catch (e: Exception) {
                errorText = e.message?.takeIf { it.isNotBlank() } ?: "裁定失败"
            } finally {
                submitting = false
            }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "机主裁定",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = SupervisorSeatState.NEEDS_DECISION.color(),
            )
            Text(
                "直接提交至云端平台，裁定后看板与详情状态即时刷新。",
                fontSize = 12.sp,
                color = TextSecondary,
            )
            OutlinedTextField(
                value = reason,
                onValueChange = {
                    reason = it
                    if (errorText != null) errorText = null
                },
                label = { Text("裁定理由（必填）") },
                enabled = !submitting,
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { submit(SupervisorDecisionAction.DONE) },
                    enabled = !submitting && reason.trim().isNotEmpty(),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E8E3E)),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (submitting) "提交中…" else SupervisorDecisionAction.DONE.label)
                }
                OutlinedButton(
                    onClick = { submit(SupervisorDecisionAction.CANCEL) },
                    enabled = !submitting && reason.trim().isNotEmpty(),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFD93025)),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (submitting) "提交中…" else SupervisorDecisionAction.CANCEL.label)
                }
            }
            errorText?.let { err ->
                Text(err, fontSize = 12.sp, color = Color(0xFFD93025))
            }
        }
    }
}

@Composable
fun SupervisorTaskDiffScreen(
    taskId: String,
    provider: SupervisorDataProvider,
    onBack: () -> Unit = {},
) {
    var diff by remember(taskId) { mutableStateOf<SupervisorTaskDiff?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var summary by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(true) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(taskId) { loading = true; error = null; try { diff = provider.loadTaskDiff(taskId) } catch (t: Throwable) { error = t.message ?: "读取 Diff 失败" }; loading = false }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) { Text("代码 Diff 审查"); TextButton(onClick = onBack) { Text("返回") } }
        when { loading -> CircularProgressIndicator(); error != null -> Text(error!!); diff != null -> {
            Text("${diff!!.sourceLabel} · ${diff!!.totalFiles} 个文件，+${diff!!.totalAdditions}/-${diff!!.totalDeletions}")
            LazyColumn(Modifier.weight(1f)) { items(diff!!.files) { file -> Card(Modifier.fillMaxWidth().padding(vertical = 4.dp)) { Column(Modifier.padding(8.dp)) { Text("${file.statusBadge} ${file.filename}"); file.parsedLines.forEach { line -> Text(line.text) } } } } }
            if (diff!!.canSubmitVerdict) { OutlinedTextField(summary, { summary = it }, Modifier.fillMaxWidth(), label = { Text("审查总评") }); Row { Button(onClick = { scope.launch { provider.submitReviewVerdict(diff!!.reviewTaskId ?: taskId, diff!!.reviewState, SupervisorReviewVerdict.APPROVE, summary) } }) { Text("整单批准") }; OutlinedButton(onClick = { scope.launch { provider.submitReviewVerdict(diff!!.reviewTaskId ?: taskId, diff!!.reviewState, SupervisorReviewVerdict.CHANGES_REQUESTED, summary) } }) { Text("打回返工") } } }
        } }
    }
}
