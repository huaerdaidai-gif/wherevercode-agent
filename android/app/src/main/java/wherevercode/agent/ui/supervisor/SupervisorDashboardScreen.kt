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

    suspend fun loadTaskDetail(taskId: String): SupervisorTaskDetail? = null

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

    suspend fun nudge(seat: SupervisorSeat) {
        throw UnsupportedOperationException("当前数据源不支持催办")
    }
}

/** 监督仪表盘界面状态；错误文本必须是取数调用返回的真实错误，不允许用空态掩盖。 */
data class SupervisorUiState(
    val seats: List<SupervisorSeat> = emptyList(),
    val deviceGroups: List<SupervisorDeviceGroup> = emptyList(),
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
    val scope = rememberCoroutineScope()

    fun refresh() {
        scope.launch {
            state = state.copy(isLoading = true)
            state = try {
                val snapshot = provider.loadSnapshot()
                SupervisorUiState(seats = snapshot.seats, deviceGroups = snapshot.deviceGroups, summary = snapshot.summary)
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
    val selectedSeat = selectedId?.let { id -> state.seats.firstOrNull { it.id == id } }
    if (selectedSeat != null) {
        SupervisorSeatDetailScreen(
            seat = selectedSeat,
            provider = provider,
            now = now,
            onBack = { selectedId = null },
            onOpenTasks = onOpenTasks,
            onRefresh = { refresh() },
        )
    } else {
        SupervisorDashboardScreen(
            state = state,
            onRefresh = { refresh() },
            now = now,
            onSeatClick = { selectedId = it.id },
        )
    }
}

@Composable
fun SupervisorDashboardScreen(
    state: SupervisorUiState,
    onRefresh: () -> Unit,
    now: Double = System.currentTimeMillis() / 1000.0,
    onSeatClick: (SupervisorSeat) -> Unit = {},
) {
    var filter by remember { mutableStateOf(SupervisorFilter.ALL) }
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

        if (state.errorText == null && !state.isLoading || state.seats.isNotEmpty()) {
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
            state.isLoading && state.seats.isEmpty() -> {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    CircularProgressIndicator()
                }
            }
            state.errorText != null -> SupervisorErrorCard(state.errorText)
            state.seats.isEmpty() -> Text("暂无席位数据", color = TextSecondary)
            else -> {
                val visible = sortedForBoard(state.seats.filter { filter.includes(it.displayState(now)) }, now)
                if (visible.isEmpty()) {
                    Text("该筛选下暂无席位", color = TextSecondary)
                } else {
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
    onRefresh: () -> Unit = {},
) {
    var events by remember(seat.id) { mutableStateOf<List<SupervisorTaskEvent>?>(null) }
    var detailTask by remember(seat.id) { mutableStateOf<SupervisorCurrentTask?>(null) }
    var detailReloadNonce by remember(seat.id) { mutableStateOf(0) }
    var nudgeText by remember(seat.id) { mutableStateOf<String?>(null) }
    var nudgeIsError by remember(seat.id) { mutableStateOf(false) }
    var nudging by remember(seat.id) { mutableStateOf(false) }
    var actionFeedback by remember(seat.id) { mutableStateOf<String?>(null) }
    var actionFeedbackIsError by remember(seat.id) { mutableStateOf(false) }
    var executingAction by remember(seat.id) { mutableStateOf<SupervisorTaskExecutionAction?>(null) }
    var activeDialog by remember(seat.id) { mutableStateOf<SupervisorTaskExecutionAction?>(null) }
    var actionReason by remember(seat.id) { mutableStateOf("") }
    var reassignCandidates by remember(seat.id) { mutableStateOf<List<SupervisorChannelMember>>(emptyList()) }
    var loadingCandidates by remember(seat.id) { mutableStateOf(false) }
    var candidatesError by remember(seat.id) { mutableStateOf<String?>(null) }
    var selectedReassignAgentId by remember(seat.id) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(seat.currentTask?.id, detailReloadNonce) {
        val currentTask = seat.currentTask
        if (currentTask == null) {
            detailTask = null
            events = emptyList()
            return@LaunchedEffect
        }
        try {
            val detail = provider.loadTaskDetail(currentTask.id)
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

@Composable
private fun DataRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, fontSize = 13.sp, color = TextSecondary)
        Spacer(Modifier.weight(1f))
        Text(value, fontSize = 13.sp)
    }
}
