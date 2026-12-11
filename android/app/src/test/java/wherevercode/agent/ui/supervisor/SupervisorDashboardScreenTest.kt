package wherevercode.agent.ui.supervisor

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollToNode
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * 270 返工 D：监督页整页单 LazyColumn 可连续滚动。
 * 用足够多设备组/待决/席位数据把页面撑到远超一屏，
 * 从头部依次滚到设备组末尾、待决末尾、席位末尾，
 * 证明各段都在同一滚动流里、没有被父容器裁切钉死。
 */
@RunWith(RobolectricTestRunner::class)
class SupervisorDashboardScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `dashboard scrolls from header through device groups decisions to last seat`() {
        val now = 1_794_390_000.0
        val deviceGroups = (0 until 20).map { index ->
            SupervisorDeviceGroup(
                id = "device-$index",
                name = "设备组-%02d".format(index),
                online = true,
                healthy = true,
                agentCount = 1,
                activeAgentCount = 1,
                lastReportAt = now,
                stale = false,
            )
        }
        val pending = (0 until 20).map { index ->
            SupervisorDecisionTask(
                id = "decision-$index",
                title = "待决任务-%02d".format(index),
                state = "needs_decision",
                updatedAt = now,
            )
        }
        val seats = (0 until 30).map { index ->
            SupervisorSeat(
                id = "seat-$index",
                name = "席位-%02d".format(index),
                presenceState = "online",
                lastActionAt = now,
                currentTask = null,
                queuedCount = 0,
            )
        }
        composeRule.setContent {
            SupervisorDashboardScreen(
                state = SupervisorUiState(
                    seats = seats,
                    deviceGroups = deviceGroups,
                    pendingDecisions = pending,
                    summary = SupervisorSummary(
                        totalSeats = seats.size,
                        needsDecisionTasks = pending.size,
                    ),
                    isLoading = false,
                    connectionState = SupervisorConnectionState.LIVE,
                ),
                onRefresh = {},
                now = now,
            )
        }

        // 头部先可见；末尾席位此时不在一屏内。
        composeRule.onNodeWithText("席位监督").assertIsDisplayed()
        composeRule.onNodeWithText("席位-29").assertDoesNotExist()

        val list = composeRule.onNodeWithTag("supervisor_dashboard_list")
        // 依次滚到设备组末尾、待决区末尾、席位末尾：每段都可达。
        list.performScrollToNode(hasText("设备组-19"))
        composeRule.onNodeWithText("设备组-19").assertIsDisplayed()
        list.performScrollToNode(hasText("待决任务-19"))
        composeRule.onNodeWithText("待决任务-19").assertIsDisplayed()
        list.performScrollToNode(hasText("席位-29"))
        composeRule.onNodeWithText("席位-29").assertIsDisplayed()
        // 再滚回头部，整页可往返滚动而非钉死上半截。
        list.performScrollToNode(hasText("席位监督"))
        composeRule.onNodeWithText("席位监督").assertIsDisplayed()
    }
}
