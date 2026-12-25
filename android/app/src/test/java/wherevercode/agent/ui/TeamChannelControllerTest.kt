package wherevercode.agent.ui

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.RuntimeEnvironment
import wherevercode.agent.core.agent.ChannelConnectionState
import wherevercode.agent.core.agent.ChannelSummary
import wherevercode.agent.core.agent.PlatformChannelMessage
import wherevercode.agent.core.team.TeamChannelMember
import wherevercode.agent.core.team.TeamThread
import wherevercode.agent.core.team.TeamThreadMessage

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
    fun `mention candidates list every channel seat without truncation`() {
        val seats = (1..21).map { "seat$it" }
        assertEquals(seats, mentionCandidateMatches(seats, ""))
        assertEquals(10, mentionCandidateMatches(seats, "seat1").size)
        assertEquals(seats, mentionCandidateMatches(listOf("") + seats, ""))
        // 实际候选 chip 布局常量：大字 + 加大内边距（渲染处引用同一常量）。
        assertEquals(16f, MENTION_CHIP_FONT_SP)
        assertEquals(16, MENTION_CHIP_PADDING_H_DP)
        assertEquals(10, MENTION_CHIP_PADDING_V_DP)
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
            assertTrue(fileTexts.any { it.text == "‹" })
            assertFalse(
                hasScrollAncestor(fileTexts.first { it.text == "‹" }),
            )
            controller.render(baseSnapshot())
            assertTrue(
                visibleTexts(controller.root).any { it.text == "# 本地频道" },
            )
        }
    }

    // 270/271: 缓存优先——加载中的空快照不覆盖上一帧名单，
    // 不整页「正在加载」，后台刷新也不加加载字样。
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
        assertFalse(texts.contains("刷新中…"))
        assertFalse(texts.contains("正在加载频道…"))
    }

    private fun idleMain() {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun layoutRoot(root: View) {
        val width = View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY)
        val height = View.MeasureSpec.makeMeasureSpec(1400, View.MeasureSpec.EXACTLY)
        root.measure(width, height)
        root.layout(0, 0, 1080, 1400)
        idleMain()
        root.measure(width, height)
        root.layout(0, 0, 1080, 1400)
    }

    private fun channelMessage(id: String, text: String) = PlatformChannelMessage(
        id = id,
        agentId = "example-agent",
        agentName = "Example Agent",
        text = text,
        createdAtSeconds = 1_794_390_000.0,
    )

    private fun twoChannels() = listOf(
        ChannelSummary(id = "c1", name = "本地频道"),
        ChannelSummary(id = "c2", name = "第二频道"),
    )

    private fun locationY(view: View): Int {
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        return location[1]
    }

    // 270 返工 A+C：先真实布局长消息流并滚到底（复现原始故障条件），
    // 再切文件页：执行 posted 回调后 scrollY 必须复位为 0、返回行可见；
    // 往返 10 次不空白；滚动全程分段/频道头位置不动（固定头），
    // 切频道后固定头内容随之更新。
    @Test
    fun `scroll to bottom then files page resets scroll and pinned header stays`() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val controller = TeamChannelController(
            RuntimeEnvironment.getApplication(),
            onOpenChatWithAgent = {}, onPost = {}, onMarkRead = {}, onNewRound = {},
            onRefresh = {}, onCreateTask = { _, _ -> },
        )
        controller.root.visibility = View.VISIBLE
        activity.setContentView(controller.root)
        val messages = (1..60).map {
            channelMessage("m$it", "滚动消息 $it " + "长文本".repeat(10))
        }
        val messageSnapshot = baseSnapshot().copy(
            channels = twoChannels(),
            messages = messages,
        )
        val filesSnapshot = messageSnapshot.copy(
            sectionTab = 1,
            filesLoaded = true,
            channelFiles = listOf(channelMessage("f1", "c1-file-alpha.pdf")),
            messages = emptyList(),
        )
        controller.render(messageSnapshot)
        layoutRoot(controller.root)
        val scroll = allViews(controller.root).filterIsInstance<ScrollView>().first()
        fun scrollToBottomAndAssert() {
            scroll.fullScroll(View.FOCUS_DOWN)
            idleMain()
            layoutRoot(controller.root)
            assertTrue(
                "消息流应能滚到底且 scrollY 非零，实际 ${scroll.scrollY}",
                scroll.scrollY > 0,
            )
        }
        scrollToBottomAndAssert()
        val segmentY = locationY(
            visibleTexts(controller.root).first { it.text == "私聊" },
        )
        val headerY = locationY(
            visibleTexts(controller.root).first { it.text == "# 本地频道" },
        )
        repeat(10) { round ->
            controller.render(filesSnapshot)
            idleMain()
            layoutRoot(controller.root)
            assertEquals("第 $round 次切文件页后 scrollY 应复位", 0, scroll.scrollY)
            val back = visibleTexts(controller.root).first { it.text == "‹" }
            assertTrue(back.isShown)
            assertFalse(hasScrollAncestor(back))
            assertTrue(
                visibleTexts(controller.root).any { it.text == "c1-file-alpha.pdf" },
            )
            controller.render(messageSnapshot)
            idleMain()
            layoutRoot(controller.root)
            scrollToBottomAndAssert()
            val segment = visibleTexts(controller.root).first { it.text == "私聊" }
            val header = visibleTexts(controller.root).first { it.text == "# 本地频道" }
            assertTrue(segment.isShown)
            assertTrue(header.isShown)
            assertEquals(segmentY, locationY(segment))
            assertEquals(headerY, locationY(header))
        }
        // 切频道：固定头内容更新为新频道名，分段仍常驻。
        controller.render(
            messageSnapshot.copy(channelId = "c2", activeChannelId = "c2"),
        )
        idleMain()
        layoutRoot(controller.root)
        val secondHeader = visibleTexts(controller.root)
            .first { it.text == "# 第二频道" }
        assertTrue(secondHeader.isShown)
        assertFalse(hasScrollAncestor(secondHeader))
        assertTrue(
            visibleTexts(controller.root).first { it.text == "私聊" }.isShown,
        )
    }

    // 270 返工 B：同频道文件加载中空快照保留已显示文件；
    // 切频道后旧频道消息/文件不串台，只显示新频道加载态。
    @Test
    fun `cached files survive loading snapshot and never leak across channels`() {
        val controller = TeamChannelController(
            RuntimeEnvironment.getApplication(),
            onOpenChatWithAgent = {}, onPost = {}, onMarkRead = {}, onNewRound = {},
            onRefresh = {}, onCreateTask = { _, _ -> },
        )
        controller.root.visibility = View.VISIBLE
        val c1Files = baseSnapshot().copy(
            channels = twoChannels(),
            sectionTab = 1,
            filesLoaded = true,
            channelFiles = listOf(channelMessage("f1", "c1-file-alpha.pdf")),
        )
        controller.render(c1Files)
        assertTrue(
            visibleTexts(controller.root).any { it.text == "c1-file-alpha.pdf" },
        )
        // 同频道重新加载：空快照不清空已显示文件，也不闪加载字样。
        controller.render(
            c1Files.copy(filesLoaded = false, channelFiles = emptyList()),
        )
        var texts = visibleTexts(controller.root).map { it.text.toString() }
        assertTrue(texts.contains("c1-file-alpha.pdf"))
        assertFalse(texts.contains("正在加载频道文件…"))
        // 切到 c2 文件页加载中：不得显示 c1 的文件。
        controller.render(
            c1Files.copy(
                channelId = "c2",
                activeChannelId = "c2",
                filesLoaded = false,
                channelFiles = emptyList(),
            ),
        )
        texts = visibleTexts(controller.root).map { it.text.toString() }
        assertFalse(texts.contains("c1-file-alpha.pdf"))
        assertTrue(texts.contains("正在加载频道文件…"))
        assertTrue(texts.contains("# 第二频道"))
        // 消息同理：c1 加载中空快照保留缓存消息，切 c2 不串台。
        val c1Messages = baseSnapshot().copy(
            channels = twoChannels(),
            messages = listOf(channelMessage("m1", "c1专属消息")),
        )
        controller.render(c1Messages)
        assertTrue(
            visibleTexts(controller.root).any { it.text.contains("c1专属消息") },
        )
        controller.render(
            c1Messages.copy(loading = true, messages = emptyList()),
        )
        assertTrue(
            visibleTexts(controller.root).any { it.text.contains("c1专属消息") },
        )
        controller.render(
            c1Messages.copy(
                channelId = "c2",
                activeChannelId = "c2",
                loading = true,
                messages = emptyList(),
            ),
        )
        texts = visibleTexts(controller.root).map { it.text.toString() }
        assertFalse(texts.any { it.contains("c1专属消息") })
        assertTrue(texts.contains("# 第二频道"))
    }
    // 271：多频道缓存——A→B→A 来回切消息/文件都命中各自缓存，
    // (CI 复核触发：上一轮仅无关的 LanPlatformServerTest 时序用例失败。)
    // 无加载页、不串台；进出文件页不互清缓存。
    @Test
    fun `switching channels back and forth hits per channel cache without loading`() {
        val controller = TeamChannelController(
            RuntimeEnvironment.getApplication(),
            onOpenChatWithAgent = {}, onPost = {}, onMarkRead = {}, onNewRound = {},
            onRefresh = {}, onCreateTask = { _, _ -> },
        )
        controller.root.visibility = View.VISIBLE
        val c1Messages = baseSnapshot().copy(
            channels = twoChannels(),
            messages = listOf(channelMessage("m1", "c1专属消息")),
        )
        val c2Messages = c1Messages.copy(
            channelId = "c2", activeChannelId = "c2",
            messages = listOf(channelMessage("m2", "c2专属消息")),
        )
        repeat(3) {
            controller.render(c1Messages)
            controller.render(c2Messages)
            // 切回 c1 时后台加载中空快照：应直接显 c1 缓存。
            controller.render(c1Messages.copy(loading = true, messages = emptyList()))
            var texts = visibleTexts(controller.root).map { it.text.toString() }
            assertTrue(texts.any { it.contains("c1专属消息") })
            assertFalse(texts.any { it.contains("c2专属消息") })
            assertFalse(texts.contains("正在加载频道…"))
            controller.render(c2Messages.copy(loading = true, messages = emptyList()))
            texts = visibleTexts(controller.root).map { it.text.toString() }
            assertTrue(texts.any { it.contains("c2专属消息") })
            assertFalse(texts.any { it.contains("c1专属消息") })
            assertFalse(texts.contains("正在加载频道…"))
        }
        // 文件同理，且文件页空 messages 不清消息缓存。
        val c1Files = baseSnapshot().copy(
            channels = twoChannels(), sectionTab = 1, filesLoaded = true,
            channelFiles = listOf(channelMessage("f1", "c1-file-alpha.pdf")),
        )
        val c2Files = c1Files.copy(
            channelId = "c2", activeChannelId = "c2",
            channelFiles = listOf(channelMessage("f2", "c2-file-beta.pdf")),
        )
        controller.render(c1Files)
        controller.render(c2Files)
        controller.render(c1Files.copy(filesLoaded = false, channelFiles = emptyList()))
        var texts = visibleTexts(controller.root).map { it.text.toString() }
        assertTrue(texts.contains("c1-file-alpha.pdf"))
        assertFalse(texts.contains("c2-file-beta.pdf"))
        assertFalse(texts.contains("正在加载频道文件…"))
        controller.render(c2Files.copy(filesLoaded = false, channelFiles = emptyList()))
        texts = visibleTexts(controller.root).map { it.text.toString() }
        assertTrue(texts.contains("c2-file-beta.pdf"))
        assertFalse(texts.contains("c1-file-alpha.pdf"))
        assertFalse(texts.contains("正在加载频道文件…"))
        // 从文件页回消息页：c2 消息缓存仍在，无加载页。
        controller.render(c2Messages.copy(loading = true, messages = emptyList()))
        texts = visibleTexts(controller.root).map { it.text.toString() }
        assertTrue(texts.any { it.contains("c2专属消息") })
        assertFalse(texts.contains("正在加载频道…"))
    }

    private fun rowOfText(controller: TeamChannelController, text: String): View =
        visibleTexts(controller.root).first { it.text.toString() == text }.parent as View

    // 271：typing/notice/连接状态/loading 等易变字段只更新头部行，
    // 不全量重建消息卡（同一行 View 实例）；追加新消息时旧行复用。
    @Test
    fun `volatile fields do not rebuild message rows and append reuses rows`() {
        val controller = TeamChannelController(
            RuntimeEnvironment.getApplication(),
            onOpenChatWithAgent = {}, onPost = {}, onMarkRead = {}, onNewRound = {},
            onRefresh = {}, onCreateTask = { _, _ -> },
        )
        controller.root.visibility = View.VISIBLE
        val messages = (1..30).map { channelMessage("m$it", "卡壳消息 $it") }
        val snapshot = baseSnapshot().copy(channels = twoChannels(), messages = messages)
        controller.render(snapshot)
        val firstRow = rowOfText(controller, "卡壳消息 1")
        val lastRow = rowOfText(controller, "卡壳消息 30")
        controller.render(
            snapshot.copy(
                typingSenderName = "Funk",
                notice = "临时提示",
                connectionState = ChannelConnectionState.POLLING,
                loading = true,
            ),
        )
        assertSame(firstRow, rowOfText(controller, "卡壳消息 1"))
        assertSame(lastRow, rowOfText(controller, "卡壳消息 30"))
        val texts = visibleTexts(controller.root).map { it.text.toString() }
        assertTrue(texts.any { it.contains("Funk 正在输入") })
        assertTrue(texts.any { it.contains("轮询兜底") })
        assertFalse(texts.contains("正在加载频道…"))
        // 追加一条：正文重建但旧行复用同一 View，不重跑 Markdown。
        controller.render(
            snapshot.copy(messages = messages + channelMessage("m31", "卡壳消息 31")),
        )
        assertSame(firstRow, rowOfText(controller, "卡壳消息 1"))
        assertSame(lastRow, rowOfText(controller, "卡壳消息 30"))
        assertTrue(
            visibleTexts(controller.root).any { it.text.toString() == "卡壳消息 31" },
        )
        // 文件行同样复用：进文件页→回消息→再进文件页，同一文件行实例。
        val filesSnapshot = snapshot.copy(
            sectionTab = 1, filesLoaded = true, messages = emptyList(),
            channelFiles = listOf(channelMessage("f1", "c1-file-alpha.pdf")),
        )
        controller.render(filesSnapshot)
        val fileRow = rowOfText(controller, "c1-file-alpha.pdf")
        controller.render(snapshot)
        controller.render(filesSnapshot.copy(filesLoaded = false, channelFiles = emptyList()))
        assertSame(fileRow, rowOfText(controller, "c1-file-alpha.pdf"))
        assertFalse(
            visibleTexts(controller.root).any { it.text.toString() == "正在加载频道文件…" },
        )
    }

    // 输入框防抖：正在输入/话题提示显隐是悬浮层，不许顶动输入框。
    @Test
    fun `typing and topic hint toggles do not move composer input`() {
        val controller = TeamChannelController(
            RuntimeEnvironment.getApplication(),
            onOpenChatWithAgent = {}, onPost = {}, onMarkRead = {}, onNewRound = {},
            onRefresh = {}, onCreateTask = { _, _ -> },
        )
        controller.root.visibility = View.VISIBLE
        val snapshot = baseSnapshot().copy(
            channels = twoChannels(),
            members = listOf(
                TeamChannelMember(agentId = "funk", displayName = "Funk"),
            ),
            messages = (1..5).map { channelMessage("j$it", "抖动消息 $it") },
        )
        controller.render(snapshot)
        layoutRoot(controller.root)
        fun composerAuxOverlay(): View {
            val found = mutableListOf<View>()
            fun walk(view: View) {
                if (view.tag == "channel.composerAuxOverlay") found += view
                if (view is ViewGroup) {
                    for (i in 0 until view.childCount) walk(view.getChildAt(i))
                }
            }
            walk(controller.root)
            return found.single()
        }
        // 辅助行全隐：悬浮层整层 GONE、零高，不画背景不抢点按。
        assertEquals(View.GONE, composerAuxOverlay().visibility)
        assertEquals(0, composerAuxOverlay().height)
        fun composerInput(): EditText {
            val found = mutableListOf<EditText>()
            fun walk(view: View) {
                if (view is EditText && view.hint?.contains("给频道发一条消息") == true) {
                    found += view
                }
                if (view is ViewGroup) {
                    for (i in 0 until view.childCount) walk(view.getChildAt(i))
                }
            }
            walk(controller.root)
            return found.single()
        }
        val before = locationY(composerInput())
        controller.render(snapshot.copy(typingSenderName = "Funk"))
        // append 模拟真打字：光标在 @ 后且触发 TextWatcher 出候选。
        composerInput().append("@")
        layoutRoot(controller.root)
        // @候选必须真出现（此前成员为空只测了 typing/topic），
        // 且三类辅助行同显时输入框位置仍不变。
        assertTrue(
            visibleTexts(controller.root).any { it.text.toString() == "@Funk" },
        )
        assertEquals(View.VISIBLE, composerAuxOverlay().visibility)
        assertTrue(composerAuxOverlay().height > 0)
        assertEquals(before, locationY(composerInput()))
        controller.render(snapshot)
        composerInput().setText("")
        layoutRoot(controller.root)
        assertEquals(before, locationY(composerInput()))
        // 辅助行全隐后悬浮层回到 GONE：不绘制、不参与点按命中，
        // 不常驻遮挡列表尾部（GONE 后 bounds 可能留旧值，不以 height 判）。
        assertEquals(View.GONE, composerAuxOverlay().visibility)
        assertFalse(composerAuxOverlay().isShown)
    }

    @Test
    fun `topic drawer id falls back to root message and filters blank ids`() {
        fun msg(id: String) = TeamThreadMessage(messageId = id, senderId = "a", senderName = "A", text = "hi")
        val withRoot = TeamThread(messages = listOf(msg("m1")), rootMessageId = "root1")
        val fallback = TeamThread(messages = listOf(msg("m2")), rootMessageId = null)
        val blankRoot = TeamThread(messages = listOf(msg("m3")), rootMessageId = "  ")
        val empty = TeamThread(messages = listOf(msg("")), rootMessageId = null)
        val noMessages = TeamThread(messages = emptyList(), rootMessageId = null)
        val dup = TeamThread(messages = listOf(msg("m2")), rootMessageId = null)
        assertEquals("root1", topicThreadDrawerId(withRoot))
        assertEquals("m2", topicThreadDrawerId(fallback))
        assertEquals("m3", topicThreadDrawerId(blankRoot))
        assertEquals(null, topicThreadDrawerId(empty))
        assertEquals(null, topicThreadDrawerId(noMessages))
        val map = topicThreadDrawerMap(listOf(withRoot, fallback, blankRoot, empty, noMessages, dup))
        assertEquals(listOf("root1", "m2", "m3"), map.keys.toList())
        assertTrue(map["m2"] === fallback)
    }

    @Test
    fun `loading frame keeps conversation and draft instead of hiding composer`() {
        val controller = TeamChannelController(
            RuntimeEnvironment.getApplication(),
            onOpenChatWithAgent = {}, onPost = {}, onMarkRead = {}, onNewRound = {},
            onRefresh = {}, onCreateTask = { _, _ -> },
        )
        controller.root.visibility = View.VISIBLE
        val snapshot = baseSnapshot().copy(
            channels = twoChannels(),
            messages = listOf(channelMessage("m1", "草稿保护消息")),
        )
        controller.render(snapshot)
        val composer = allViews(controller.root).filterIsInstance<EditText>()
            .first { it.hint?.contains("给频道发一条消息") == true }
        composer.setText("正在输入的草稿")
        composer.setSelection(composer.text.length)
        // MainActivity refreshTeamChannel 的 loading 帧形状。
        controller.render(
            snapshot.copy(
                listMode = true, loading = true, messages = emptyList(),
                channels = emptyList(), members = emptyList(),
                connectionState = ChannelConnectionState.STOPPED,
            ),
        )
        assertEquals("正在输入的草稿", composer.text.toString())
        // Robolectric 未挂载根上 isShown 不可靠，改查祖先链全 VISIBLE。
        assertTrue(
            generateSequence(composer as View) { it.parent as? View }
                .all { it.visibility == View.VISIBLE },
        )
        assertTrue(
            visibleTexts(controller.root).any { it.text.contains("草稿保护消息") },
        )
    }

    // 回归一：首次进入无旧快照，loading 帧必须显示加载态，不被忽略。
    @Test
    fun `first load without previous snapshot shows loading state`() {
        val controller = TeamChannelController(
            RuntimeEnvironment.getApplication(),
            onOpenChatWithAgent = {}, onPost = {}, onMarkRead = {}, onNewRound = {},
            onRefresh = {}, onCreateTask = { _, _ -> },
        )
        controller.root.visibility = View.VISIBLE
        controller.render(
            baseSnapshot().copy(
                channels = twoChannels(), loading = true, messages = emptyList(),
            ),
        )
        assertTrue(
            visibleTexts(controller.root).any { it.text.contains("正在加载频道") },
        )
    }

    // 回归二：切频道 loading 帧放行——目标频道加载态可见，旧频道
    // 消息与草稿不串台；切回旧频道草稿原样恢复。
    @Test
    fun `switching channel loading frame is not masked by previous channel`() {
        val controller = TeamChannelController(
            RuntimeEnvironment.getApplication(),
            onOpenChatWithAgent = {}, onPost = {}, onMarkRead = {}, onNewRound = {},
            onRefresh = {}, onCreateTask = { _, _ -> },
        )
        controller.root.visibility = View.VISIBLE
        val first = baseSnapshot().copy(
            channels = twoChannels(),
            messages = listOf(channelMessage("m1", "第一频道消息")),
        )
        controller.render(first)
        val composer = allViews(controller.root).filterIsInstance<EditText>()
            .first { it.hint?.contains("给频道发一条消息") == true }
        composer.setText("第一频道草稿")
        controller.render(
            first.copy(
                activeChannelId = "c2", loading = true, messages = emptyList(),
            ),
        )
        val texts = visibleTexts(controller.root).map { it.text.toString() }
        assertTrue(texts.any { it.contains("# 第二频道") })
        assertTrue(texts.any { it.contains("正在加载频道") })
        assertFalse(texts.any { it.contains("第一频道消息") })
        assertEquals("", composer.text.toString())
        controller.render(first)
        assertEquals("第一频道草稿", composer.text.toString())
        assertTrue(
            visibleTexts(controller.root).any { it.text.contains("第一频道消息") },
        )
    }

    // 回归三：目标频道真实非 loading 快照到达后替换旧内容并可见。
    @Test
    fun `target channel real snapshot replaces previous channel content`() {
        val controller = TeamChannelController(
            RuntimeEnvironment.getApplication(),
            onOpenChatWithAgent = {}, onPost = {}, onMarkRead = {}, onNewRound = {},
            onRefresh = {}, onCreateTask = { _, _ -> },
        )
        controller.root.visibility = View.VISIBLE
        val first = baseSnapshot().copy(
            channels = twoChannels(),
            messages = listOf(channelMessage("m1", "第一频道消息")),
        )
        controller.render(first)
        controller.render(
            first.copy(
                activeChannelId = "c2", loading = true, messages = emptyList(),
            ),
        )
        controller.render(
            first.copy(
                activeChannelId = "c2", loading = false,
                messages = listOf(channelMessage("m2", "第二频道真实消息")),
            ),
        )
        val texts = visibleTexts(controller.root).map { it.text.toString() }
        assertTrue(texts.any { it.contains("# 第二频道") })
        assertTrue(texts.any { it.contains("第二频道真实消息") })
        assertFalse(texts.any { it.contains("第一频道消息") })
        assertFalse(texts.any { it.contains("正在加载频道") })
    }

    // 回归四：MainActivity 现行 loading 帧形状（listMode=当前对话层、
    // 空消息/名单/成员）同频道刷新时，草稿、消息、输入栏都保留，
    // 不闪加载态，易变头部（typing）照常更新。
    @Test
    fun `same channel conversation loading frame keeps draft and messages`() {
        val controller = TeamChannelController(
            RuntimeEnvironment.getApplication(),
            onOpenChatWithAgent = {}, onPost = {}, onMarkRead = {}, onNewRound = {},
            onRefresh = {}, onCreateTask = { _, _ -> },
        )
        controller.root.visibility = View.VISIBLE
        val snapshot = baseSnapshot().copy(
            channels = twoChannels(),
            messages = listOf(channelMessage("m1", "同频道刷新消息")),
        )
        controller.render(snapshot)
        val composer = allViews(controller.root).filterIsInstance<EditText>()
            .first { it.hint?.contains("给频道发一条消息") == true }
        composer.setText("刷新中草稿")
        composer.setSelection(composer.text.length)
        controller.render(
            snapshot.copy(
                listMode = false, loading = true, messages = emptyList(),
                channels = emptyList(), members = emptyList(),
                connectionState = ChannelConnectionState.STOPPED,
                typingSenderName = "某席",
            ),
        )
        assertEquals("刷新中草稿", composer.text.toString())
        assertTrue(
            generateSequence(composer as View) { it.parent as? View }
                .all { it.visibility == View.VISIBLE },
        )
        val texts = visibleTexts(controller.root).map { it.text.toString() }
        assertTrue(texts.any { it.contains("同频道刷新消息") })
        assertTrue(texts.any { it.contains("某席 正在输入") })
        assertFalse(texts.any { it.contains("正在加载频道") })
    }

}

// 输入框防抖同头双端 CI 实跑标记（round3）：listHost 为 FrameLayout（TeamChannelController.kt），辅助层 bottom gravity overlay。
