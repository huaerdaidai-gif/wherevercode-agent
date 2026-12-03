package wherevercode.agent.ui.supervisor

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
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

    suspend fun submitReviewVerdict(
        workTaskId: String,
        verdict: SupervisorReviewVerdict,
        feedback: String,
    ): SupervisorReviewResult {
        throw UnsupportedOperationException("当前数据源不支持任务审查")
    }

    suspend fun nudge(seat: SupervisorSeat) {
        throw UnsupportedOperationException("当前数据源不支持催办")
    }
}

/** 监督仪表盘界面状态；错误文本必须是取数调用返回的真实错误，不允许用空态掩盖。 */
data class SupervisorUiState(
    val seats: List<SupervisorSeat> = emptyList(),
    val deviceGroups: List<SupervisorDeviceGroup> = emptyList(),
    val pendingDecisions: List<SupervisorDecisionTask> = emptyList(),
    val pendingReviews: List<SupervisorDecisionTask> = emptyList(),
    val summary: SupervisorSummary = SupervisorSummary(),
    val errorText: String? = null,
    val isLoading: Boolean = false,
)

/** 看板筛选：全部 / 异常（停摆+租约将尽）/ 执行中 / 等待（待审+待决+排队）。 */
enum class SupervisorFilter(val label: String) {
    ALL("全部"),
    ABNORMAL("异常"),
    WORKING("执行中"),
    WAITING("等待");

    fun includes(state: SupervisorSeatState): Boolean = when (this) {
        ALL -> true
        ABNORMAL -> state.isAbnormal
        WORKING -> state == SupervisorSeatState.WORKING || state == SupervisorSeatState.LEASE_EXPIRING
        WAITING -> state == SupervisorSeatState.REVIEWING ||
            state == SupervisorSeatState.NEEDS_DECISION ||
            state == SupervisorSeatState.QUEUED
    }
}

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

/** 监督根界面：持有刷新节奏（30 秒）与列表/详情切换。 */
@Composable
fun SupervisorRoot(
    provider: SupervisorDataProvider,
    onOpenTasks: () -> Unit,
) {
    var state by remember { mutableStateOf(SupervisorUiState(isLoading = true)) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var selectedDecisionTask by remember { mutableStateOf<SupervisorDecisionTask?>(null) }
    val scope = rememberCoroutineScope()

    fun refresh() {
        scope.launch {
            state = state.copy(isLoading = true)
            state = try {
                val snapshot = provider.loadSnapshot()
                SupervisorUiState(
                    seats = snapshot.seats,
                    deviceGroups = snapshot.deviceGroups,
                    pendingDecisions = snapshot.pendingDecisions,
                    pendingReviews = snapshot.pendingReviews,
                    summary = snapshot.summary,
                )
            } catch (e: Exception) {
                SupervisorUiState(errorText = e.message ?: "取数失败")
            }
        }
    }

    LaunchedEffect(Unit) {
        refresh()
        while (true) {
            delay(30_000)
            refresh()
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
                onOpenTasks = onOpenTasks,
                onDecisionApplied = { refresh() },
            )
        }
        else -> {
            SupervisorDashboardScreen(
                state = state,
                onRefresh = { refresh() },
                now = now,
                onSeatClick = { selectedId = it.id },
                onDecisionTaskClick = { selectedDecisionTask = it },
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
) {
    var filter by remember { mutableStateOf(SupervisorFilter.ALL) }
    val actionableTasks = remember(state.pendingDecisions, state.pendingReviews) {
        val seen = hashSetOf<String>()
        buildList {
            state.pendingDecisions.forEach { if (seen.add(it.id)) add(it) }
            state.pendingReviews.forEach { if (seen.add(it.id)) add(it) }
        }
    }
    val showActionableTasks = actionableTasks.isNotEmpty() &&
        (filter == SupervisorFilter.ALL || filter == SupervisorFilter.WAITING)
    val hasAnyContent = state.seats.isNotEmpty() || actionableTasks.isNotEmpty()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("席位监督", fontSize = 18.sp, fontWeight = FontWeight.Bold)
            Button(onClick = onRefresh) { Text("刷新") }
        }

        Spacer(Modifier.height(12.dp))

        if (state.errorText == null && !state.isLoading || hasAnyContent) {
            SupervisorSummaryView(summary = state.summary)
            Spacer(Modifier.height(10.dp))
            FilterRow(filter = filter, onSelect = { filter = it })
            Spacer(Modifier.height(10.dp))
            state.deviceGroups.forEach { group ->
                SupervisorDeviceGroupCard(group)
                Spacer(Modifier.height(6.dp))
            }
        }

        when {
            state.isLoading && !hasAnyContent -> {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    CircularProgressIndicator()
                }
            }
            state.errorText != null -> SupervisorErrorCard(state.errorText)
            !hasAnyContent -> Text("暂无席位数据", color = TextSecondary)
            else -> {
                val visible = sortedForBoard(state.seats.filter { filter.includes(it.displayState(now)) }, now)
                if (visible.isEmpty() && !showActionableTasks) {
                    Text("该筛选下暂无席位", color = TextSecondary)
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (showActionableTasks) {
                            item(key = "actionable_tasks_header") {
                                val headerTitle = when {
                                    state.pendingDecisions.isNotEmpty() && state.pendingReviews.isNotEmpty() ->
                                        "待处理任务（待决 ${state.pendingDecisions.size} · 待审 ${state.pendingReviews.size}）"
                                    state.pendingDecisions.isNotEmpty() ->
                                        "待决任务（${state.pendingDecisions.size}）"
                                    else ->
                                        "待审任务（${state.pendingReviews.size}）"
                                }
                                val headerColor = if (state.pendingDecisions.isNotEmpty()) {
                                    SupervisorSeatState.NEEDS_DECISION.color()
                                } else {
                                    SupervisorSeatState.REVIEWING.color()
                                }
                                Text(
                                    headerTitle,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = headerColor,
                                )
                            }
                            items(actionableTasks, key = { "actionable_${it.id}" }) { task ->
                                SupervisorPendingDecisionCard(
                                    task = task,
                                    now = now,
                                    onClick = { onDecisionTaskClick(task) },
                                )
                            }
                        }
                        items(visible, key = { it.id }) { seat ->
                            SupervisorSeatCard(seat = seat, now = now, onClick = { onSeatClick(seat) })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FilterRow(filter: SupervisorFilter, onSelect: (SupervisorFilter) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SupervisorFilter.values().forEach { option ->
            val selected = option == filter
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (selected) Color(0xFF292524) else Color.White)
                    .clickable { onSelect(option) }
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text(
                    option.label,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = if (selected) Color.White else Color(0xFF292524),
                )
            }
        }
    }
}

@Composable
private fun SupervisorSummaryView(summary: SupervisorSummary) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth()) {
                SummaryStat("总席位", summary.totalSeats, Color(0xFF202124), Modifier.weight(1f))
                SummaryStat("执行中", summary.workingTasks, SupervisorSeatState.WORKING.color(), Modifier.weight(1f))
                SummaryStat("待审", summary.reviewingTasks, SupervisorSeatState.REVIEWING.color(), Modifier.weight(1f))
                SummaryStat("待决", summary.needsDecisionTasks, SupervisorSeatState.NEEDS_DECISION.color(), Modifier.weight(1f))
                SummaryStat("排队", summary.queuedTasks, SupervisorSeatState.QUEUED.color(), Modifier.weight(1f))
                SummaryStat("停摆", summary.stalledSeats, SupervisorSeatState.STALLED.color(), Modifier.weight(1f))
            }
            // 任务状态分段条（按任务数占比）。
            val parts = listOf(
                summary.workingTasks to SupervisorSeatState.WORKING.color(),
                summary.reviewingTasks to SupervisorSeatState.REVIEWING.color(),
                summary.needsDecisionTasks to SupervisorSeatState.NEEDS_DECISION.color(),
                summary.queuedTasks to SupervisorSeatState.QUEUED.color(),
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
private fun SummaryStat(label: String, value: Int, color: Color, modifier: Modifier = Modifier) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text("$value", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = color)
        Text(label, fontSize = 11.sp, color = TextSecondary)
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

@Composable
private fun SupervisorSeatCard(seat: SupervisorSeat, now: Double, onClick: () -> Unit = {}) {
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
                        Text(state.label, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = state.color())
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

                val task = seat.currentTask
                if (task == null) {
                    Text(
                        "当前无任务",
                        fontSize = 12.sp,
                        color = TextSecondary,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFFf7f7f5))
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                    )
                } else {
                    Text(task.title.ifBlank { "未命名任务" }, fontSize = 13.sp, maxLines = 1)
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

                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("在场：${SupervisorTime.minutesAgo(seat.lastActionAt, now)}", fontSize = 11.sp, color = TextSecondary)
                    Spacer(Modifier.weight(1f))
                    Text(
                        "排队 ${seat.queuedCount}",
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
    onOpenTasks: () -> Unit,
    onDecisionApplied: () -> Unit = {},
) {
    var events by remember(seat.id) { mutableStateOf<List<SupervisorTaskEvent>?>(null) }
    var nudgeText by remember(seat.id) { mutableStateOf<String?>(null) }
    var nudgeIsError by remember(seat.id) { mutableStateOf(false) }
    var nudging by remember(seat.id) { mutableStateOf(false) }
    var decidedState by remember(seat.id, seat.currentTask?.id) { mutableStateOf<String?>(null) }
    var decisionBanner by remember(seat.id, seat.currentTask?.id) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(seat.currentTask?.id, decidedState) {
        events = try {
            seat.currentTask?.let { provider.loadTaskEvents(it.id) } ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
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

        SupervisorSeatCard(seat = seat, now = now)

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
            val effectiveIsReviewing = currentTask.isReviewing && decidedState == null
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
            if (effectiveIsReviewing) {
                SupervisorReviewSection(
                    workTaskId = currentTask.id,
                    provider = provider,
                    onReviewed = { result ->
                        decidedState = result.verdict.wireValue
                        decisionBanner = result.note?.takeIf { it.isNotBlank() }
                            ?: if (result.verdict == SupervisorReviewVerdict.APPROVE) {
                                "审查已通过。"
                            } else {
                                "已提交修改意见。"
                            }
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
                OutlinedButton(onClick = onOpenTasks, modifier = Modifier.weight(1f)) { Text("查看任务") }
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
    val accent = if (task.isReviewing) {
        SupervisorSeatState.REVIEWING.color()
    } else {
        SupervisorSeatState.NEEDS_DECISION.color()
    }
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
                    if (task.isReviewing) {
                        task.reviewerName?.takeIf { it.isNotBlank() }?.let {
                            if (isNotEmpty()) append(" · ")
                            append("审：$it")
                        }
                    }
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
                if (task.isNeedsDecision) {
                    task.displayDecisionReason?.let { reason ->
                        Text(reason, fontSize = 12.sp, color = accent, maxLines = 2)
                    }
                    Text("点进详情裁定 ›", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = accent)
                } else if (task.isReviewing) {
                    task.commit?.takeIf { it.isNotBlank() }?.let { sha ->
                        Text("提交 ${sha.take(12)}", fontSize = 12.sp, color = TextSecondary, maxLines = 1)
                    }
                    Text("点进详情审查 ›", fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = accent)
                }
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

        // 按任务状态呈现对应操作区：待决走 decide，待审走 verdict，其他状态不显示。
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
        } else if (task.isReviewing) {
            val detailScope = rememberCoroutineScope()
            SupervisorReviewSection(
                workTaskId = task.id,
                provider = provider,
                onReviewed = { result ->
                    decisionBanner = result.note?.takeIf { it.isNotBlank() }
                        ?: if (result.verdict == SupervisorReviewVerdict.APPROVE) {
                            "审查已通过。"
                        } else {
                            "已提交修改意见。"
                        }
                    detailScope.launch {
                        val refreshed = try {
                            provider.loadTaskDetail(task.id)
                        } catch (_: Exception) {
                            null
                        }
                        val updated = refreshed ?: task.copy(
                            state = if (result.verdict == SupervisorReviewVerdict.APPROVE) "approved" else "queued",
                        )
                        task = updated
                        onDecisionApplied(updated)
                    }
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
private fun SupervisorReviewSection(
    workTaskId: String,
    provider: SupervisorDataProvider,
    onReviewed: (SupervisorReviewResult) -> Unit,
) {
    var feedback by remember(workTaskId) { mutableStateOf("") }
    var submitting by remember(workTaskId) { mutableStateOf(false) }
    var errorText by remember(workTaskId) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun submit(verdict: SupervisorReviewVerdict) {
        val trimmed = feedback.trim()
        if (trimmed.isEmpty()) {
            errorText = "请填写审查意见"
            return
        }
        submitting = true
        errorText = null
        scope.launch {
            try {
                val result = provider.submitReviewVerdict(
                    workTaskId = workTaskId,
                    verdict = verdict,
                    feedback = trimmed,
                )
                onReviewed(result)
            } catch (e: Exception) {
                errorText = e.message?.takeIf { it.isNotBlank() } ?: "审查提交失败"
            } finally {
                submitting = false
            }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                "机主代审",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                color = SupervisorSeatState.REVIEWING.color(),
            )
            Text(
                "经平台审查子单流程提交（自动领取审查子单并校验绑定凭证），失败原样报错。",
                fontSize = 12.sp,
                color = TextSecondary,
            )
            OutlinedTextField(
                value = feedback,
                onValueChange = {
                    feedback = it
                    if (errorText != null) errorText = null
                },
                label = { Text("审查意见（必填）") },
                enabled = !submitting,
                minLines = 2,
                maxLines = 4,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { submit(SupervisorReviewVerdict.APPROVE) },
                    enabled = !submitting && feedback.trim().isNotEmpty(),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1E8E3E)),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (submitting) "提交中…" else SupervisorReviewVerdict.APPROVE.label)
                }
                OutlinedButton(
                    onClick = { submit(SupervisorReviewVerdict.CHANGES_REQUESTED) },
                    enabled = !submitting && feedback.trim().isNotEmpty(),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFD93025)),
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (submitting) "提交中…" else SupervisorReviewVerdict.CHANGES_REQUESTED.label)
                }
            }
            errorText?.let { err ->
                Text(err, fontSize = 12.sp, color = Color(0xFFD93025))
            }
        }
    }
}
