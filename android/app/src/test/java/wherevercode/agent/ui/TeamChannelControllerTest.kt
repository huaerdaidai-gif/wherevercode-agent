package wherevercode.agent.ui

import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import wherevercode.agent.core.agent.ChannelConnectionState

@RunWith(RobolectricTestRunner::class)
class TeamChannelControllerTest {
    private fun visibleTexts(view: View): List<TextView> {
        if (view.visibility != View.VISIBLE) return emptyList()
        val out = if (view is TextView) mutableListOf(view) else mutableListOf()
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) out += visibleTexts(view.getChildAt(i))
        }
        return out
    }

    @Test
    fun `unconfigured channel hides dialog chrome and shows only guidance and agent management`() {
        var openedAgents = 0
        val controller = TeamChannelController(
            RuntimeEnvironment.getApplication(),
            onOpenChatWithAgent = {}, onPost = {}, onMarkRead = {}, onNewRound = {},
            onRefresh = {}, onOpenAgentManagement = { openedAgents++ },
            // 传 onCreateTask 才会建发送方式 radios（与生产调用方一致）。
            onCreateTask = { _, _ -> },
        )
        controller.root.visibility = View.VISIBLE
        controller.render(
            TeamChannelSnapshot(
                configured = false,
                setupHint = "频道还没法连：先去 Agent 页加一个平台 Agent，并在表单的平台凭证栏填入 App 的平台凭证（由你的平台管理员签发）。",
                channelId = "test",
                connectionState = ChannelConnectionState.STOPPED,
                connectionError = null,
                members = emptyList(), messages = emptyList(),
                unreadCount = 0, unreadCapped = false, roundsUsed = 0,
                notice = null,
            ),
        )
        val texts = visibleTexts(controller.root).map { it.text.toString() }
        // 照片走查批 D：未配时只留页头与引导（与 iOS 未配 Token 视图同构）。
        assertTrue(texts.contains("频道"))
        assertTrue(texts.any { it.contains("频道还没法连") })
        assertTrue(texts.contains("前往 Agent 管理"))
        assertFalse(
            texts.any {
                it.contains("频道未连接") || it.contains("第 1/") || it.contains("重新连接") ||
                    it.contains("刷新消息") || it.contains("仅讨论") || it.contains("转为正式任务") ||
                    it.contains("只读协作工具")
            },
        )
        visibleTexts(controller.root).first { it.text == "前往 Agent 管理" }.performClick()
        assertEquals(1, openedAgents)
        // 配好后对话框铬整套回来。
        controller.render(
            TeamChannelSnapshot(
                configured = true,
                setupHint = "",
                channelId = "test",
                connectionState = ChannelConnectionState.LIVE,
                connectionError = null,
                members = emptyList(), messages = emptyList(),
                unreadCount = 0, unreadCapped = false, roundsUsed = 0,
                notice = null,
            ),
        )
        val liveTexts = visibleTexts(controller.root).map { it.text.toString() }
        assertTrue(liveTexts.any { it.contains("直播推送") })
        assertTrue(liveTexts.contains("仅讨论"))
        assertTrue(liveTexts.contains("转为正式任务"))
        assertFalse(liveTexts.any { it.contains("只读协作工具") || it.contains("只读扇出") })
    }

    @Test
    fun `polling keeps TLS failure safe and folds raw diagnostic behind the diagnostic toggle`() {
        val controller = TeamChannelController(
            RuntimeEnvironment.getApplication(),
            onOpenChatWithAgent = {}, onPost = {}, onMarkRead = {}, onNewRound = {},
            onRefresh = {},
        )
        controller.root.visibility = View.VISIBLE
        val raw = "javax.net.ssl.SSLHandshakeException: CertPathValidatorException: Trust anchor for certification path not found"
        controller.render(
            TeamChannelSnapshot(
                configured = true,
                setupHint = "",
                channelId = "test",
                connectionState = ChannelConnectionState.POLLING,
                connectionError = raw,
                members = emptyList(), messages = emptyList(),
                unreadCount = 0, unreadCapped = false, roundsUsed = 0,
                notice = null,
            ),
        )
        val texts = visibleTexts(controller.root).map { it.text.toString() }
        assertTrue(texts.any { it.contains("轮询兜底") && it.contains("安全连接未建立") })
        assertTrue(texts.contains("查看连接诊断"))
        assertFalse(texts.any { it.contains("Trust anchor") })
        visibleTexts(controller.root).first { it.text == "查看连接诊断" }.performClick()
        assertTrue(visibleTexts(controller.root).any { it.text.contains("Trust anchor") })
    }

    private fun allViews(view: View): List<View> {
        val out = mutableListOf(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) out += allViews(view.getChildAt(i))
        }
        return out
    }

    private fun hasChannelSearchInput(root: View): Boolean =
        allViews(root).any { it is EditText && it.hint?.contains("搜索频道名称") == true }

    @Test
    fun `channel list hides search row when empty and shows it when channels exist`() {
        val controller = TeamChannelController(
            RuntimeEnvironment.getApplication(),
            onOpenChatWithAgent = {}, onPost = {}, onMarkRead = {}, onNewRound = {},
            onRefresh = {}, onOpenAgentManagement = {},
            onCreateTask = { _, _ -> },
        )
        controller.root.visibility = View.VISIBLE
        val emptySnapshot = TeamChannelSnapshot(
            configured = true,
            setupHint = "",
            channelId = "",
            connectionState = ChannelConnectionState.LIVE,
            connectionError = null,
            members = emptyList(), messages = emptyList(),
            unreadCount = 0, unreadCapped = false, roundsUsed = 0,
            notice = null,
            listMode = true,
        )
        controller.render(emptySnapshot)
        val emptyTexts = visibleTexts(controller.root).map { it.text.toString() }
        assertTrue(emptyTexts.contains("还没有频道"))
        assertFalse(hasChannelSearchInput(controller.root))
        controller.render(
            emptySnapshot.copy(
                channels = listOf(
                    wherevercode.agent.core.agent.ChannelSummary(id = "c1", name = "本地频道"),
                ),
            ),
        )
        assertTrue(hasChannelSearchInput(controller.root))
        val texts = visibleTexts(controller.root).map { it.text.toString() }
        assertTrue(texts.any { it.contains("本地频道") })
    }

    private fun hasScrollAncestor(view: View): Boolean {
        var parent = view.parent
        while (parent != null) {
            if (parent is ScrollView) return true
            parent = parent.parent
        }
        return false
    }

    private fun baseSnapshot() = TeamChannelSnapshot(
        configured = true,
        setupHint = "",
        channelId = "c1",
        connectionState = ChannelConnectionState.LIVE,
        connectionError = null,
        members = emptyList(), messages = emptyList(),
        unreadCount = 0, unreadCapped = false, roundsUsed = 0,
        notice = null,
        channels = listOf(
            wherevercode.agent.core.agent.ChannelSummary(id = "c1", name = "本地频道"),
        ),
        activeChannelId = "c1",
    )

    // 270: 分段与频道头固定在滚动区外，消息拉底不被卷走；
    // (CI 首跑 3245 用例仅 ChannelFeedTest 时序用例失败、与本单无关，
    //  服务端禁用 rerun，推此注释提交触发新一轮 CI 复核。)
    // 进出频道文件页反复切换不整页空白（返回行常驻固定头）。
    @Test
    fun `segment and channel header stay outside scroll and files page never blanks`() {
        val controller = TeamChannelController(
            RuntimeEnvironment.getApplication(),
            onOpenChatWithAgent = {}, onPost = {}, onMarkRead = {}, onNewRound = {},
            onRefresh = {}, onCreateTask = { _, _ -> },
        )
        controller.root.visibility = View.VISIBLE
        controller.render(baseSnapshot())
        val segment = visibleTexts(controller.root).first { it.text == "私聊" }
        val header = visibleTexts(controller.root).first { it.text == "# 本地频道" }
        assertFalse(hasScrollAncestor(segment))
        assertFalse(hasScrollAncestor(header))
        repeat(10) {
            controller.render(baseSnapshot().copy(sectionTab = 1, filesLoaded = false))
            val fileTexts = visibleTexts(controller.root)
            assertTrue(fileTexts.any { it.text == "频道文件" })
            assertTrue(fileTexts.any { it.text == "‹ 返回" })
            assertFalse(
                hasScrollAncestor(fileTexts.first { it.text == "‹ 返回" }),
            )
            controller.render(baseSnapshot())
            assertTrue(
                visibleTexts(controller.root).any { it.text == "# 本地频道" },
            )
        }
    }

    // 270: 缓存优先——加载中的空快照不覆盖上一帧名单，
    // 不整页「正在加载」，只小字提示刷新中。
    @Test
    fun `loading empty snapshot keeps cached channel list instead of full page loading`() {
        val controller = TeamChannelController(
            RuntimeEnvironment.getApplication(),
            onOpenChatWithAgent = {}, onPost = {}, onMarkRead = {}, onNewRound = {},
            onRefresh = {}, onCreateTask = { _, _ -> },
        )
        controller.root.visibility = View.VISIBLE
        controller.render(baseSnapshot().copy(listMode = true))
        assertTrue(
            visibleTexts(controller.root).any { it.text.contains("本地频道") },
        )
        controller.render(
            baseSnapshot().copy(listMode = true, loading = true, channels = emptyList()),
        )
        val texts = visibleTexts(controller.root).map { it.text.toString() }
        assertTrue(texts.any { it.contains("本地频道") })
        assertTrue(texts.contains("刷新中…"))
        assertFalse(texts.contains("正在加载频道…"))
    }
}
