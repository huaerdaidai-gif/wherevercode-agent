package wherevercode.agent.ui.supervisor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** 监督仪表盘界面状态；错误文本必须是取数调用返回的真实错误，不允许用空态掩盖。 */
data class SupervisorUiState(
    val seats: List<SupervisorSeat> = emptyList(),
    val errorText: String? = null,
    val isLoading: Boolean = false,
)

fun interface SupervisorDataProvider {
    suspend fun load(): List<SupervisorSeat>
}

@Composable
fun SupervisorDashboardScreen(
    state: SupervisorUiState,
    onRefresh: () -> Unit,
    now: Double = System.currentTimeMillis() / 1000.0,
) {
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
            Text("席位监督")
            Button(onClick = onRefresh) { Text("刷新") }
        }

        Spacer(Modifier.height(12.dp))

        when {
            state.isLoading -> {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                    CircularProgressIndicator()
                }
            }
            state.errorText != null -> SupervisorErrorCard(state.errorText)
            state.seats.isEmpty() -> Text("暂无席位数据", color = Color(0xFF6B6B6B))
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(state.seats, key = { it.id }) { seat ->
                    SupervisorSeatCard(seat = seat, now = now)
                }
            }
        }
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
private fun SupervisorSeatCard(seat: SupervisorSeat, now: Double) {
    val stalled = seat.isStalled(now)
    val leaseExpiring = seat.isLeaseExpiring(now)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(seat.name, modifier = Modifier.weight(1f))
                if (!seat.presenceState.isNullOrBlank()) {
                    Text(seat.presenceState, color = Color(0xFF6B6B6B))
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "在场：${SupervisorTime.minutesAgo(seat.lastActionAt, now)}",
                    color = Color(0xFF6B6B6B),
                )
                if (stalled) Text("停摆", color = Color(0xFFD93025))
                if (leaseExpiring) Text("租约将尽", color = Color(0xFFF29900))
            }

            TaskSection(seat = seat, now = now)
            Text("排队 ${seat.queuedCount}", color = Color(0xFF6B6B6B))
        }
    }
}

@Composable
private fun TaskSection(seat: SupervisorSeat, now: Double) {
    val task = seat.currentTask
    if (task == null) {
        Text("当前无任务", color = Color(0xFF6B6B6B))
        return
    }

    val status = task.status.ifBlank { "未知状态" }
    val meta = remember(task, now) { taskMeta(task, now) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(task.title.ifBlank { "未命名任务" }, modifier = Modifier.weight(1f))
            Text(status, color = Color(0xFF6B6B6B))
        }
        Text(meta, color = Color(0xFF6B6B6B))
    }
}

private fun taskMeta(task: SupervisorCurrentTask, now: Double): String {
    val parts = mutableListOf<String>()
    SupervisorTime.minutesAgo(task.claimedAt, now).takeIf { it != "—" }
        ?.let { parts.add("领取：$it") }
    task.leaseExpiresAt?.let { parts.add("租约：${formatEpochSeconds(it)}") }
    SupervisorTime.minutesAgo(task.lastProgressAt, now).takeIf { it != "—" }
        ?.let { parts.add("进度：$it") }
    return if (parts.isEmpty()) "任务时间信息缺失" else parts.joinToString(" · ")
}

private fun formatEpochSeconds(seconds: Double): String {
    if (seconds <= 0.0) return "—"
    return java.time.Instant.ofEpochSecond(seconds.toLong())
        .atZone(java.time.ZoneId.systemDefault())
        .format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm"))
}
