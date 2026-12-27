package wherevercode.agent.ui

import android.content.Context
import android.text.InputType
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.RadioGroup
import android.widget.RadioButton
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import wherevercode.agent.R
import wherevercode.agent.core.agent.ChannelConnectionState
import wherevercode.agent.core.agent.channelConnectionStateLabel
import wherevercode.agent.core.agent.ChannelSummary
import wherevercode.agent.core.agent.PlatformChannelMessage
import wherevercode.agent.core.gateway.GatewayTrafficDiag
import wherevercode.agent.core.gateway.GatewayTrafficSource
import wherevercode.agent.core.team.ChannelExtras
import wherevercode.agent.core.team.ChannelTaskCard
import wherevercode.agent.core.team.MessageCenter
import wherevercode.agent.core.team.ScheduledChannelPost
import wherevercode.agent.core.team.TeamChannelMember
import wherevercode.agent.core.team.channelRoleLabel
import wherevercode.agent.core.team.TRANSIENT_NOTICE_TTL_MS
import wherevercode.agent.core.team.transientNoticeVisible
import wherevercode.agent.core.team.TeamChatLimits
import wherevercode.agent.core.team.TeamChatRules
import wherevercode.agent.core.team.TeamThread
import wherevercode.agent.core.team.TeamThreadMessage
import wherevercode.agent.core.team.groupTopicThreads
import wherevercode.agent.core.team.teamMessageFromChannel
import wherevercode.agent.core.team.teamThreadTitle
import wherevercode.agent.ui.common.CommonCardRow
import wherevercode.agent.ui.common.CommonDrawerSheet
import wherevercode.agent.ui.common.CommonSecondaryHeader
import wherevercode.agent.ui.common.CommonTokens

/** 频道页快照（MainActivity 在后台线程组装；本控制器不读 store、不造数据）。 */
data class TeamChannelSnapshot(
    val configured: Boolean,
    val setupHint: String,
    val channelId: String,
    val connectionState: ChannelConnectionState,
    val connectionError: String?,
    val members: List<TeamChannelMember>,
    /** 本机不是该频道成员（参与者名单已知且本机不在册）：空态显示无权限提示而非邀请发帖。 */
    val notChannelMember: Boolean = false,
    /** 私聊发起名单（频道全体成员减本机自己；与成员行分开，理由见 dmCandidates）。 */
    val dmCandidates: List<TeamChannelMember> = emptyList(),
    val messages: List<PlatformChannelMessage>,
    val unreadCount: Int,
    val unreadCapped: Boolean,
    val roundsUsed: Int,
    val notice: String?,
    /** 频道补全一期：本会话已从频道显式派发的任务卡（回显；状态在任务列表）。 */
    val taskCards: List<ChannelTaskCard> = emptyList(),
    /** 2026-11-13 频道权限：可代人署名的发帖者（App 自己），见 teamMessageFromChannel。 */
    val trustedAttributionPosterIds: Set<String> = setOf(wherevercode.agent.core.team.TeamVoice.COORDINATOR_ID),
    /** 本机在平台上的 agent_id 集合（判断“自己的消息”用：撤回只对自己的显示）。 */
    val selfAgentIds: Set<String> = emptySet(),
    /** 全部频道（团队空间切换行；含 kind/archived，频道补全三期）。 */
    val channels: List<ChannelSummary> = emptyList(),
    /** 当前正在看的频道 id（可能与端点默认频道不同：切换/私聊时）。 */
    val activeChannelId: String = "",
    /** 私聊分段是否选中（方案 A：频道页内「频道／私聊」分段切换）。 */
    val dmMode: Boolean = false,
    /** 私聊频道列表（kind=dm）。 */
    val dmChannels: List<ChannelSummary> = emptyList(),
    /** 消息中心聚合（@我 + 未读，频道补全三期）。 */
    val messageCenter: MessageCenter? = null,
    /** 待发的定时消息（频道补全二期）。 */
    val scheduled: List<ScheduledChannelPost> = emptyList(),
    /** 本频道通知档：全部消息 / 仅@我 / 静音（与 iOS 同词；本机偏好，频道补全三期）。 */
    val notifyMode: String = "全部消息",
    /** 频道内搜索词（非空且 searchResults 非 null 时列表显示搜索结果）。 */
    val searchQuery: String = "",
    val searchResults: List<PlatformChannelMessage>? = null,
    /** 输入中信令提示：正在输入成员名称（零 token，频道孤儿项补全）。 */
    val typingSenderName: String? = null,
    /** 当前激活的自由话题根消息 id（非空时仅聚焦该话题串，频道孤儿项补全）。 */
    val activeTopicThreadRootId: String? = null,
    /** №12 历史浏览窗口（非 null 时主列表显示该窗口而非直播消息）。 */
    val browseMessages: List<PlatformChannelMessage>? = null,
    /** 浏览窗口里要高亮并滚到的一条（搜索跳原文/日期跳转的目标）。 */
    val browseHighlightId: String? = null,
    val browseHasOlder: Boolean = false,
    val browseHasNewer: Boolean = false,
    /** №12 当前频道的新成员历史可见状态（平台 history_visible）。 */
    val historyVisible: Boolean = true,
    /** 本机在当前频道是否 owner/协调员（可改历史开关）。 */
    val canManageHistory: Boolean = false,
    /** 是否显示历史开关行（仅普通频道显示，私聊不显示）。 */
    val showHistoryToggle: Boolean = false,
    /** 218 分段二（消息/文件/任务，与 iOS 同位）：0 消息 1 文件 2 任务。 */
    val sectionTab: Int = 0,
    /** 文件分段数据：服务端 kind=file/image/link 过滤拉取（合并去重）。 */
    val channelFiles: List<PlatformChannelMessage> = emptyList(),
    val filesLoaded: Boolean = false,
    /** 派单任务（App 内嵌任务服务，仅本地平台频道）：本频道绑定的任务。 */
    val dispatchAvailable: Boolean = false,
    val dispatchTasks: List<DispatchTaskItem> = emptyList(),
    val dispatchError: String? = null,
    /** 频道区第一层列表页（对齐 iOS，Funk 2026-11-25 批）：true = 列表层（频道/私聊名单），点行才进对话层。 */
    val listMode: Boolean = false,
    /** 列表里每个频道/私聊的本机通知档（长按菜单静音项文案用）：id → 全部消息/仅@我/静音。 */
    val channelNotifyModes: Map<String, String> = emptyMap(),
    /** 全量对齐批四：会话级「忽略消息」频道/私聊 id 集合（与 iOS 内存态同口径，不落盘）。 */
    val ignoredChannelIds: Set<String> = emptySet(),
    /** 当前频道的层级标签（237，Issue #22）：本机 / 云端；对话层头部副标题用，私聊为空。 */
    val activeLayerLabel: String = "",
    /** 频道名单与消息正在后台加载时显示加载态。 */
    val loading: Boolean = false,
)

/**
 * WhereverCode 团队频道页（P3，2026-11-11）：有界团队聊天 + 只读扇出。
 *
 * 结构与 [ConsoleScreenController] 同款：控制器 + `root` + `render()`，
 * `MainActivity` 只保留路由与数据组装。固定头建一次；`render()` 只
 * 重建其下的消息区与扇出区；底部输入栏固定。
 *
 * 有界（写进界面，不只写进文档）：
 * - 成员是注册表里的全部 Agent（maintainer 2026-11-11 22:19：全部拉入频道，
 *   不只 2–3 个）：本机 App 打头，其余按 Agent 页顺序列出；成员行可
 *   横滑，不怕人多。平台 Agent（Example Agent 等）是端点直连成员；设备/
 *   云端 Agent 由调度器当中转——频道里 `@名字` 叫它，调度器把消息
 *   转到它的 Hand/API，回复再贴回频道。
 * - 消息上限：一条最多 20000 字（与平台/iOS 统一），超了发不出去，当场明说。
 * - 轮次上限 3 轮：用户每发一条消息计一轮，到顶后输入栏锁住，点
 *   “开始新一轮”才继续。
 * - 频道不执行代码、派发只走显式动作（频道补全一期，supersede 旧
 *   「建议-only」口径）：页上没有任何改任务状态、认领、标记完成的
 *   入口；派发只有两条显式路——输入栏「作为任务发送」与每条消息的
 *   「转为正式任务」，都先开创建任务表单、确认后才建单，派发后频道
 *   内留任务卡回显。频道讨论中的 @ 作为消息提醒。
 *
 * 连接状态如实显示：WS 推送是“直播”，断了是“轮询兜底”+ 原因，
 * 绝不把兜底说成直播。没有真实数据就明标“暂无……”，绝不造假。
 */
/** 话题抽屉条目 ID 唯一规则：rootMessageId 优先，缺失/空白回退根消息 id；都空返回 null。 */
internal fun topicThreadDrawerId(thread: TeamThread): String? =
    thread.rootMessageId?.takeIf { it.isNotBlank() }
        ?: thread.messages.firstOrNull()?.messageId?.takeIf { it.isNotBlank() }

/** 话题抽屉 id→thread 映射：与渲染共用同一 ID 规则，空 ID 过滤，同 ID 只留首个。 */
internal fun topicThreadDrawerMap(threads: List<TeamThread>): Map<String, TeamThread> {
    val out = linkedMapOf<String, TeamThread>()
    for (thread in threads) {
        val id = topicThreadDrawerId(thread) ?: continue
        if (!out.containsKey(id)) out[id] = thread
    }
    return out
}

/**
 * @ 候选匹配（与 iOS mentionMatches 同口径）：只打 @ 时列频道全部席位，
 * 不截断——21 席靠横向滚动看全；输入名字时按包含过滤，同样不设上限。
 */
internal const val MENTION_CHIP_FONT_SP = 16f
internal const val MENTION_CHIP_PADDING_H_DP = 16
internal const val MENTION_CHIP_PADDING_V_DP = 10

internal fun mentionCandidateMatches(names: List<String>, token: String): List<String> =
    names.filter {
        it.isNotEmpty() && it.contains(token, ignoreCase = true) &&
            !it.equals(token, ignoreCase = true)
    }

class TeamChannelController(
    private val context: Context,
    private val onOpenChatWithAgent: (agentId: String) -> Unit,
    private val onPost: (text: String) -> Unit,
    private val onMarkRead: () -> Unit,
    private val onNewRound: () -> Unit,
    private val onRefresh: () -> Unit,
    private val onCreateTask: ((String, () -> Unit) -> Unit)? = null,
    private val onReconnect: () -> Unit = {},
    /** 未连接空态里的「前往 Agent 管理」（双端对齐批D，与 iOS 同文同钮）。 */
    private val onOpenAgentManagement: () -> Unit = {},
    /** 页头「＋ 新建」（与 iOS 同位同序；菜单内容由调用方给）。 */
    private val onCreateNew: (View) -> Unit = {},
    /** 空态「新建频道」钮：与 iOS 空态钮同行为——直达新建频道页，不经页头菜单。 */
    private val onCreateChannelDirect: () -> Unit = {},
    /** 页内标题行 ☰（221 与 iOS 对齐：频道页自带页眉，进页藏壳层顶栏）。 */
    private val onOpenDrawer: () -> Unit = {},
    // ---- 频道补全二/三/四期动作（默认空实现，旧调用方不受影响）----
    private val onSwitchChannel: (String) -> Unit = {},
    private val onToggleDmMode: (Boolean) -> Unit = {},
    private val onStartDm: (agentId: String) -> Unit = {},
    private val onMessageRecall: (messageId: String) -> Unit = {},
    private val onMessageDelete: (messageId: String) -> Unit = {},
    private val onTogglePin: (messageId: String, pinned: Boolean) -> Unit = { _, _ -> },
    private val onReact: (messageId: String, emoji: String, on: Boolean) -> Unit = { _, _, _ -> },
    private val onForward: (message: TeamThreadMessage) -> Unit = {},
    private val onShowReaders: (messageId: String) -> Unit = {},
    private val onPostEx: ((text: String, replyToId: String?, attachmentRef: String?) -> Unit)? = null,
    private val onSchedulePost: ((text: String, delaySeconds: Long) -> Unit)? = null,
    private val onCancelScheduled: (id: String) -> Unit = {},
    private val onNotifyModeChange: (String) -> Unit = {},
    private val onSearch: (String) -> Unit = {},
    /** №12 带过滤的搜索（发言人/起止时间/分类）；默认回落普通搜索。 */
    private val onSearchFiltered: (query: String, sender: String?, fromTs: Long?, toTs: Long?, kind: String?) -> Unit =
        { q, _, _, _, _ -> onSearch(q) },
    private val onClearSearch: () -> Unit = {},
    /** №12 搜索结果点按：跳到原文上下文。 */
    private val onJumpToMessage: (message: PlatformChannelMessage) -> Unit = {},
    /** №12 历史浏览窗口翻页与退出。 */
    private val onBrowseLoadOlder: () -> Unit = {},
    private val onBrowseLoadNewer: () -> Unit = {},
    private val onExitBrowse: () -> Unit = {},
    /** №12 跳到日期（参数为该日 00:00 的 Unix 秒）。 */
    private val onJumpToDate: (fromTs: Long) -> Unit = {},
    /** №12 新成员历史可见开关变更。 */
    private val onHistoryVisibleChange: (Boolean) -> Unit = {},
    private val onOpenAttachmentRef: (String) -> Unit = {},
    private val onRequestAttachmentRef: () -> Unit = {},
    private val onRequestAttachmentUpload: () -> Unit = {},
    private val onSelectTopicThread: (rootMessageId: String?) -> Unit = {},
    /** 218 分段二切换（消息/文件/任务）。 */
    private val onSectionTabChange: (Int) -> Unit = {},
    /** 对话层顶栏「‹」：回第一层列表页（与 iOS 导航返回同位）。 */
    private val onShowChannelList: () -> Unit = {},
    /** 237：对话层顶栏/标题点按——打开「切换频道」面板（列表页降为面板，Issue #22）。 */
    private val onOpenChannelSwitcher: () -> Unit = {},
    /** 列表行长按/管理列表：打开指定频道的设置页（第二轮对齐）。 */
    private val onChannelSettings: (String) -> Unit = {},
    /** 私聊设置入口（iOS 私聊设置同位）。 */
    private val onDmSettings: (String) -> Unit = {},
    /** 列表行长按：设指定频道/私聊的通知档（本机偏好）。 */
    private val onSetChannelNotify: (channelId: String, mode: String) -> Unit = { _, _ -> },
    /** 列表行长按：归档/取消归档指定频道。 */
    private val onToggleChannelArchived: (channelId: String, archived: Boolean) -> Unit = { _, _ -> },
    /** 「关联任务」（全量对齐批，与 iOS 长按菜单/＋菜单同位）：打开关联现有任务单。 */
    private val onShowLinkTasks: (String) -> Unit = {},
    /** 全量对齐批二：从频道移除文件（按消息 id，主 Activity 落盘过滤）。 */
    private val onRemoveChannelFile: (String) -> Unit = {},
    /** 全量对齐批四：列表行长按——切换「忽略消息」（会话级，主 Activity 持有集合）。 */
    private val onToggleChannelIgnored: (String) -> Unit = {},
    /** 全量对齐批四：私聊行长按——删除私聊（二次确认后真删，与 iOS 同口径）。 */
    private val onCloseDm: (String) -> Unit = {},
) {
    val root: LinearLayout = UiKit.vertical(context).apply {
        visibility = View.GONE
    }

    /**
     * 消息列表宿主（对话组件收敛）：与单聊页共用 [MessageListView]；
     * 内容 padding 沿用频道现状（16/8/16/20）。
     */
    private val messageListView: MessageListView = MessageListView(context).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f,
        )
        content.setPadding(dp(16), dp(8), dp(16), dp(20))
    }

    /** 消息 + 扇出区容器：每次 render() 重建。固定头与输入栏不在其中。 */
    private val bodyContainer: LinearLayout = messageListView.content

    /**
     * 270 频道 P0：分段（频道/私聊）与频道头固定容器，挂在 root
     * 滚动区之外。旧版把这两行加进 bodyContainer（ScrollView 内容），
     * 消息流自动拉底后它们被卷出视口、看似消失；固定后常驻。
     */
    private val pinnedHeader: LinearLayout = UiKit.vertical(context).apply {
        setPadding(dp(16), dp(8), dp(16), 0)
        visibility = View.GONE
    }

    /** 上一帧分区键：变化时复位滚动（见 render）。 */
    private var lastSectionKey: String? = null

    /**
     * 270/271 缓存优先：按频道保留上一帧非空消息/文件，及上一帧
     * 非空频道/私聊名单。加载中的空快照不覆盖缓存，避免整页
     * 「正在加载」与刷新空白；权威空结果照常生效并清该频道缓存。
     * 271：缓存必须是多频道 LRU——270 单槽位只记最后一个频道，
     * A→B→A 来回切必然失效、每回都重显加载。最多留 8 个频道。
     */
    private val cachedMessagesByChannel =
        LinkedHashMap<String, List<PlatformChannelMessage>>(16, 0.75f, true)
    private val cachedFilesByChannel =
        LinkedHashMap<String, List<PlatformChannelMessage>>(16, 0.75f, true)
    private var cachedChannels: List<ChannelSummary> = emptyList()
    private var cachedDmChannels: List<ChannelSummary> = emptyList()

    /** 草稿按频道隔离：切频道存旧取新，旧频道草稿不串到目标频道。 */
    private val draftByChannel = mutableMapOf<String, String>()
    private var composerChannelId: String? = null

    private fun putChannelCache(
        cache: LinkedHashMap<String, List<PlatformChannelMessage>>,
        channelId: String,
        value: List<PlatformChannelMessage>,
    ) {
        if (channelId.isBlank()) return
        cache[channelId] = value
        while (cache.size > 8) {
            cache.remove(cache.keys.first())
        }
    }

    /**
     * 271 行 View 复用：消息/文件卡按内容键缓存，跨 render、跨频道
     * 切换复用同一 View，不再每帧新建全部卡片并重跑 Markdown 渲染
     * （真机卡壳假死主因之一）。上限 400 行，LRU 淘汰只丢引用，
     * 已挂载的行不受影响。同一行在一帧内出现两次（重复 id）时
     * 第二次走新建不进缓存（rowsInUse 守卫），避免重复挂载崩溃。
     */
    private val messageRowCache =
        LinkedHashMap<List<Any?>, LinearLayout>(64, 0.75f, true)
    private val fileRowCache =
        LinkedHashMap<List<Any?>, LinearLayout>(64, 0.75f, true)

    /** 本帧已挂载的行：同一行一帧出现两次时第二次新建，不抢已挂载的。 */
    private val rowsInUse = mutableSetOf<LinearLayout>()

    private fun trimRowCache(cache: LinkedHashMap<*, LinearLayout>) {
        while (cache.size > 400) {
            cache.remove(cache.keys.first())
        }
    }

    /** 上一帧渲染签名：完全相同则跳过全量重建（轮询空转不闪白）。 */
    private var lastRenderSignature: List<Any?>? = null

    /** 自动拉底上下文（当前消息流的频道+话题标识）：与上次不同 = 刚进入/切换，无条件落到最新。 */
    private var flowContextKey: String? = null

    /** 本人刚发出一条消息：下一次 render 无条件拉底（不等贴底判定）。 */
    private var forceStickAfterSend = false

    /** 「回到最新」悬浮钮（与 iOS ↓、安卓单聊同口径）：离底才出现，点按拉底。 */
    private val scrollBottomButton: TextView = UiKit.text(context, "↓", 18f, R.color.on_accent).apply {
        tag = "scrollNav"
        gravity = android.view.Gravity.CENTER
        background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(
                androidx.core.content.ContextCompat.getColor(context, R.color.accent),
            )
        }
        visibility = View.GONE
        setOnClickListener { messageListView.scrollToBottom() }
    }

    /** 「回到顶部」悬浮钮（Funk 2026-11-28 令，与 ↓ 反向成对）：离顶才出现，点按拉顶。 */
    private val scrollTopButton: TextView = UiKit.text(context, "↑", 18f, R.color.on_accent).apply {
        tag = "scrollNav"
        gravity = android.view.Gravity.CENTER
        background = android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.OVAL
            setColor(
                androidx.core.content.ContextCompat.getColor(context, R.color.accent),
            )
        }
        visibility = View.GONE
        setOnClickListener { messageListView.scrollToTop() }
    }

    private val connectionLine: TextView = UiKit.text(context, "", 11f, R.color.text_tertiary)
    private val roundLine: TextView = UiKit.text(context, "", 11f, R.color.text_tertiary)
    private val noticeLine: TextView = UiKit.text(context, "", 11f, R.color.text_tertiary)
    /** 重连/刷新行与底部输入栏（对话框铬）：未配时藏掉，配好后回来。 */
    private lateinit var inputBar: LinearLayout
    private val diagnosticToggle: TextView = UiKit.text(context, "查看连接诊断", 10f, CommonTokens.link).apply {
        visibility = View.GONE
        setPadding(dp(16), 0, dp(16), dp(3))
    }
    private val diagnosticLine: TextView = UiKit.text(context, "", 10f, R.color.text_tertiary).apply {
        visibility = View.GONE
        setPadding(dp(16), 0, dp(16), dp(4))
    }

    /**
     * 输入区（对话组件收敛）：与单聊页共用 [ChatComposerView] 的
     * INLINE 排布（说明行 + 输入框/发送钮同行）。发送语义留在本类
     * （[sendMessage]），组件只发发送请求。hint 沿用频道现状。
     */
    private val composer: ChatComposerView =
        ChatComposerView(context, ChatComposerView.Arrangement.INLINE).apply {
            input.hint = "给频道发一条消息（≤20000 字），@名字 叫一位 Agent…"
            onSendRequest = { sendMessage() }
        }

    private var snapshot: TeamChannelSnapshot? = null
    private var asTask = false

    /** 正在回复的消息（发送时带 reply_to；发送/取消后清空）。 */
    private var replyingTo: TeamThreadMessage? = null

    /** 待随下一条消息发出的附件引用（引用制；只存引用字符串）。 */
    private var pendingAttachmentRef: String? = null
    // 临时提示计时（快照通知只短暂出现，见 transientNoticeVisible）。
    private var lastNoticeText: String? = null
    private var lastNoticeAtMs: Long = 0
    private val clearNoticeRunnable = Runnable {
        if (noticeLine.text.toString() == lastNoticeText) {
            noticeLine.text = ""
            // 列表层没有常驻提示行：文案过期清空时把行一并收起，
            // 不留空白带（对话层提示行是对话框铬的一部分，保持原样）。
            if (snapshot?.listMode == true) noticeLine.visibility = View.GONE
        }
    }

    private val replyBanner: TextView = UiKit.text(context, "", 11f, CommonTokens.link).apply {
        visibility = View.GONE
        setPadding(dp(16), 0, dp(16), dp(2))
        setOnClickListener { clearReply() }
    }

    /**
     * 新开/续上文提示（2026-11-28 与 iOS 对齐，Funk 问「@某某时到底
     * 是新开对话还是旧对话，怎么感觉没有区分开」）：规则双端一致——
     * 话题线内回复＝续上文；主频道带 @ 发送＝新开话题——但界面必须
     * 明示，发送前让用户看见自己在哪种。
     */
    private val topicHintLine: TextView = UiKit.text(context, "", 11f, R.color.text_secondary).apply {
        visibility = View.GONE
        setPadding(dp(16), 0, dp(16), dp(2))
    }

    private val typingBanner: TextView = UiKit.text(context, "", 11f, R.color.text_secondary).apply {
        visibility = View.GONE
        setPadding(dp(16), 0, dp(16), dp(2))
    }

    private val searchInput: EditText = EditText(context).apply {
        hint = "搜本频道消息…"
        inputType = InputType.TYPE_CLASS_TEXT
        minLines = 1
        maxLines = 1
        // 238 对齐批：iOS roundedBorder 同形——白底圆角描边框，不用系统下划线。
        setBackgroundResource(R.drawable.bg_input_rect)
        setPadding(dp(12), dp(8), dp(12), dp(8))
    }

    // ---- №12 搜索过滤（控制器持有，点选即重跑搜索）----
    private var filterSender: String? = null
    private var filterRangeIndex: Int = 0 // 0 全部时间 1 今天 2 近7天 3 近30天
    private var filterKind: String? = null // null / image / file / link

    // ---- №12 @ 成员选择器 ----
    private val mentionBar: LinearLayout = UiKit.horizontal(context).apply {
        setPadding(dp(16), dp(4), dp(8), dp(4))
    }
    private val mentionScroller: HorizontalScrollView = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        visibility = View.GONE
        addView(mentionBar)
    }
    /**
     * 输入框防抖悬浮层：正在输入/@候选/话题提示叠在消息列表底部，
     * 不进 root 纵向排版。辅助行全隐时整层 GONE——零高、不画背景、
     * 不参与点按命中，不许常驻一块背景盖住列表尾部（与 iOS 同口径）。
     */
    private val composerAuxOverlay: LinearLayout = UiKit.vertical(context).apply {
        tag = "channel.composerAuxOverlay"
        visibility = View.GONE
        setBackgroundColor(
            androidx.core.content.ContextCompat.getColor(context, R.color.surface),
        )
        addView(typingBanner)
        addView(mentionScroller)
        addView(topicHintLine)
    }

    /** 任一辅助行可见才显示悬浮层；全隐整层 GONE。每次改辅助行显隐后调用。 */
    private fun syncComposerAuxOverlayVisibility() {
        composerAuxOverlay.visibility = if (
            typingBanner.visibility == View.VISIBLE ||
            mentionScroller.visibility == View.VISIBLE ||
            topicHintLine.visibility == View.VISIBLE
        ) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    private var mentionRangeStart: Int = -1
    private var mentionRangeEnd: Int = -1

    private fun clearReply() {
        replyingTo = null
        replyBanner.visibility = View.GONE
        if (snapshot?.activeTopicThreadRootId != null) {
            onSelectTopicThread(null)
        }
    }

    /** 调用方（附件引用输入框）回填待发附件引用。 */
    fun setPendingAttachmentRef(ref: String?) {
        pendingAttachmentRef = ref?.takeIf { it.isNotBlank() }
        noticeLine.text = if (pendingAttachmentRef != null) {
            "附件引用已添加，将随下一条消息发出：$pendingAttachmentRef"
        } else {
            "附件引用已清除。"
        }
    }

    /** 页头导航钮与标题（render 按层级更新：列表层 ☰＋「频道」，对话层 ‹＋当前频道名）。 */
    private lateinit var navButton: TextView
    private lateinit var titleText: TextView
    private lateinit var subtitleText: TextView

    init {
        val titleRow = UiKit.horizontal(context).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        // 221 与 iOS 对齐：☰ 进页内标题行（进频道页时壳层顶栏隐藏，
        // 与项目页同式）；点它仍开同一个抽屉。238 对齐批：钮形与 iOS
        // 同式——38dp 白底圆形描边（iOS topNavBar 同尺寸同描边）。
        titleRow.addView(
            UiKit.text(context, "☰", 17f, R.color.text_primary, bold = true).apply {
                navButton = this
                gravity = android.view.Gravity.CENTER
                setBackgroundResource(R.drawable.bg_circle_btn)
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                    leftMargin = dp(16)
                    topMargin = dp(10)
                    bottomMargin = dp(4)
                }
                setOnClickListener {
                    val snap = snapshot
                    if (snap != null && !snap.listMode && snap.dmMode) {
                        onShowChannelList()
                    } else {
                        onOpenDrawer()
                    }
                }
            },
        )
        titleRow.addView(
            UiKit.vertical(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
                addView(
                    UiKit.text(context, "频道", 20f, R.color.text_primary, bold = true).apply {
                        titleText = this
                        setPadding(dp(10), dp(12), dp(8), 0)
                    },
                )
                addView(
                    UiKit.text(context, "", 11f, R.color.text_tertiary).apply {
                        subtitleText = this
                        setPadding(dp(2), 0, dp(8), dp(2))
                        visibility = View.GONE
                    },
                )
            },
        )
        titleRow.addView(
            UiKit.text(context, "＋ 新建", 14f, R.color.text_primary, bold = true).apply {
                setBackgroundResource(R.drawable.bg_capsule_btn)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    rightMargin = dp(16)
                    topMargin = dp(10)
                }
                setOnClickListener { onCreateNew(this) }
            },
        )
        root.addView(titleRow)
        connectionLine.setPadding(dp(16), 0, dp(16), dp(2))
        root.addView(connectionLine)
        // 220 与 iOS 对齐：状态行不带「重新连接／刷新消息」钮（重连自动、刷新靠重进与轮询兜底）。
        root.addView(diagnosticToggle)
        root.addView(diagnosticLine)
        diagnosticToggle.setOnClickListener {
            val expanded = diagnosticLine.visibility != View.VISIBLE
            diagnosticLine.visibility = if (expanded) View.VISIBLE else View.GONE
            diagnosticToggle.text = if (expanded) "收起连接诊断" else "查看连接诊断"
        }
        roundLine.setPadding(dp(16), 0, dp(16), dp(2))
        root.addView(roundLine)
        noticeLine.setPadding(dp(16), 0, dp(16), dp(6))
        root.addView(noticeLine)
        // 270：固定头（分段+频道头）在滚动区之外，拉底不卷走。
        root.addView(pinnedHeader)
        // 消息列表 + 「回到最新」悬浮钮（钮叠在列表右下角，与 iOS ↓ 同位）。
        val listHost = android.widget.FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            messageListView.layoutParams = android.widget.FrameLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT,
            )
            addView(messageListView)
            addView(
                scrollBottomButton,
                android.widget.FrameLayout.LayoutParams(dp(40), dp(40)).apply {
                    gravity = android.view.Gravity.BOTTOM or android.view.Gravity.END
                    setMargins(0, 0, dp(16), dp(16))
                },
            )
            addView(
                scrollTopButton,
                android.widget.FrameLayout.LayoutParams(dp(40), dp(40)).apply {
                    gravity = android.view.Gravity.BOTTOM or android.view.Gravity.END
                    setMargins(0, 0, dp(16), dp(64))
                },
            )
        }
        // 输入框防抖：易变辅助行悬浮叠在消息列表底部（composerAuxOverlay），
        // 显隐只盖住列表尾部，不参与 root 纵向排版，输入框位置恒定；
        // 全隐时整层 GONE，零高不遮挡不抢点按。
        listHost.addView(
            composerAuxOverlay,
            android.widget.FrameLayout.LayoutParams(
                android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                android.widget.FrameLayout.LayoutParams.WRAP_CONTENT,
            ).apply { gravity = android.view.Gravity.BOTTOM },
        )
        root.addView(listHost)
        messageListView.scrollView.setOnScrollChangeListener { _, _, _, _, _ ->
            updateScrollBottomButton()
        }
        // 全量对齐批：回复条移到输入栏正上方（iOS 回复条同位，此前在列表上方）。
        root.addView(replyBanner)
        inputBar = buildInputBar()
        root.addView(inputBar)
        composer.input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                updateMentionBar()
                updateTopicHint()
            }
        })
    }

    /**
     * 对话框铬（照片走查批 D）：发送方式说明、连接状态行、
     * 诊断、轮次、提示、底部输入栏。未配时整套藏掉，只留页头与引导
     * （与 iOS 未配 Token 视图同构）；配好后整套回来。诊断行平时藏
     * 着，点「查看连接诊断」才展开（与原有行为一致）。
     */
    private fun setDialogChromeVisible(visible: Boolean, hasDiagnostic: Boolean) {
        val v = if (visible) View.VISIBLE else View.GONE
        connectionLine.visibility = v
        diagnosticToggle.visibility =
            if (!visible) View.GONE else if (hasDiagnostic) View.VISIBLE else View.GONE
        diagnosticLine.visibility = View.GONE
        roundLine.visibility = v
        noticeLine.visibility = v
        inputBar.visibility = v
        if (!visible) mentionScroller.visibility = View.GONE
        if (!visible) topicHintLine.visibility = View.GONE
        syncComposerAuxOverlayVisibility()
    }

    private fun buildInputBar(): LinearLayout {
        val bar = UiKit.vertical(context).apply {
            setPadding(dp(16), dp(8), dp(16), dp(12))
        }
        if (onCreateTask != null) {
            // 220 与 iOS 对齐：模式切换用分段条（与 iOS 同形），不用单选钮。
            // 238 对齐批：分段条改 iOS 灰轨道＋白选中（segmentedTrack 同套）。
            val modesOuter = UiKit.horizontal(context).apply { setPadding(0, 0, 0, dp(6)) }
            val modes = segmentedTrack()
            modesOuter.addView(modes)
            lateinit var discussion: TextView
            lateinit var task: TextView
            fun refreshModes() {
                styleSegment(discussion, !asTask)
                styleSegment(task, asTask)
                composer.input.hint = if (asTask) "任务目标与验收要求…" else "给频道发一条消息（≤20000 字），@名字 叫一位 Agent…"
            }
            fun modeSegment(label: String, taskMode: Boolean) =
                UiKit.text(context, label, 13f, R.color.text_primary).apply {
                    gravity = android.view.Gravity.CENTER
                    setPadding(dp(14), dp(6), dp(14), dp(6))
                    layoutParams = LinearLayout.LayoutParams(
                        0,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        1f,
                    )
                    setOnClickListener {
                        asTask = taskMode
                        refreshModes()
                    }
                }
            discussion = modeSegment("仅讨论", taskMode = false)
            task = modeSegment("转为正式任务", taskMode = true)
            modes.addView(discussion)
            modes.addView(task)
            bar.addView(modesOuter)
            refreshModes()
        }
        // 220 与 iOS 对齐：附件引用/定时发送收进输入框左侧「＋」菜单（与 iOS 同位同形）。
        // 238 对齐批：＋ 钮改 iOS 同形 38dp 浅灰圆钮；输入框改白色胶囊
        // 描边、发送钮改灰胶囊（只改本页持有的 composer 实例外观，
        // 单聊页的 ChatComposerView 实例不受影响）。
        val composerRow = UiKit.horizontal(context).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        composerRow.addView(
            UiKit.text(context, "＋", 16f, R.color.text_primary, bold = true).apply {
                gravity = android.view.Gravity.CENTER
                setBackgroundResource(R.drawable.bg_circle_filled)
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                    rightMargin = dp(8)
                }
                setOnClickListener {
                    // 全量对齐批：＋菜单与 iOS 同集合同序六项。关联任务开
                    // 关联单；从网盘/从项目选择在 iOS 侧同样未落地（网盘
                    // 适配器卡均标待开发），点开如实给待开发提示；上传
                    // 附件走本 App 的附件引用机制（引用制，不传二进制）。
                    val options = mutableListOf("加附件引用")
                    if (onSchedulePost != null) options.add("定时发送")
                    options.addAll(listOf("关联任务", "从网盘选择", "从项目选择", "上传附件"))
                    ListDialog.show(context, "更多", null, options) { which ->
                        when (options.getOrNull(which)) {
                            "加附件引用" -> onRequestAttachmentRef()
                            "定时发送" -> showScheduleMenu()
                            "关联任务" -> onShowLinkTasks("")
                            "从网盘选择" -> noticeLine.text = "从网盘选择：待开发。"
                            "从项目选择" -> noticeLine.text = "从项目选择：待开发。"
                            "上传附件" -> onRequestAttachmentUpload()
                        }
                    }
                }
            },
        )
        composer.layoutParams = LinearLayout.LayoutParams(
            0,
            LinearLayout.LayoutParams.WRAP_CONTENT,
            1f,
        )
        composer.input.setBackgroundResource(R.drawable.bg_input_pill)
        composer.input.setPadding(dp(16), dp(10), dp(16), dp(10))
        composer.sendLabel?.apply {
            // 238 全部对齐批：发送钮与 iOS 同形——浅灰圆钮「↑」，两种
            // 模式共用（模式由分段条与下方说明行表达，不再切文字）。
            text = "↑"
            setBackgroundResource(R.drawable.bg_circle_filled)
            setTextColor(androidx.core.content.ContextCompat.getColor(context, R.color.text_primary))
            setPadding(0, 0, 0, 0)
            minHeight = dp(40)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
        }
        composerRow.addView(composer)
        bar.addView(composerRow)
        // 238 对齐批：模式说明行移到输入栏下方（iOS 同位同文），
        // 仅在任务模式可用时出现（与上方分段条同一条件）。
        if (onCreateTask != null) {
            bar.addView(
                UiKit.text(
                    context,
                    "仅讨论会发送频道消息；作为任务发送会打开创建表单，确认后进入任务列表。",
                    11f,
                    R.color.text_tertiary,
                ).apply { setPadding(dp(2), dp(8), dp(2), 0) },
            )
        }
        return bar
    }


    /** 定时发送菜单：选延时后把当前输入交给调用方入队（发送前可取消）。 */
    private fun showScheduleMenu() {
        val text = composer.input.text.toString().trim()
        if (text.isBlank()) {
            noticeLine.text = "先写好消息，再设定时发送。"
            return
        }
        val options = listOf("10 分钟后" to 600L, "1 小时后" to 3600L, "3 小时后" to 10800L)
        ListDialog.show(context, "定时发送", null, options.map { it.first }) { which ->
            val delay = options.getOrNull(which)?.second ?: return@show
            onSchedulePost?.invoke(text, delay)
            if (composer.input.text.toString().trim() == text) composer.input.setText("")
        }
    }

    /** 话题提示文案与可见性：话题内/回复态优先，其次主频道带 @。 */
    private fun updateTopicHint() {
        val inThread = snapshot?.activeTopicThreadRootId != null || replyingTo != null
        val text = composer.input.text?.toString().orEmpty()
        when {
            inThread -> {
                topicHintLine.text = "在话题中回复 · 续上文"
                topicHintLine.visibility = View.VISIBLE
            }
            text.contains("@") -> {
                topicHintLine.text = "主频道发送 · 将新开一个话题"
                topicHintLine.visibility = View.VISIBLE
            }
            else -> topicHintLine.visibility = View.GONE
        }
        syncComposerAuxOverlayVisibility()
    }

    /** 日期分隔条（2026-11-28 与 iOS 对齐）：居中灰字胶囊，跨天才出。 */
    private fun dayDividerView(label: String): View {
        val pill = UiKit.text(context, label, 11f, R.color.text_secondary).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(
                    androidx.core.content.ContextCompat.getColor(context, R.color.surface_alt),
                )
                cornerRadius = dp(9).toFloat()
            }
            setPadding(dp(10), dp(2), dp(10), dp(2))
        }
        return UiKit.horizontal(context).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(8), 0, dp(2))
            addView(pill)
        }
    }

    /**
     * 跨天判定：与 prevDayStart 不同日且时间有效时返回（分隔条视图,
     * 新日界）；同日或无效时间返回（null, 原日界）——无效时间的消息
     * 不出条、也不打断日期链（与 iOS 同口径）。
     */
    private fun dayDividerIfNeeded(
        createdAtSeconds: Double,
        prevDayStart: Long,
        nowSec: Double,
    ): Pair<View?, Long> {
        val ds = ChannelExtras.dayStartMillis(createdAtSeconds)
        if (ds == Long.MIN_VALUE || ds == prevDayStart) return null to prevDayStart
        val label = ChannelExtras.dayDividerLabel(createdAtSeconds, nowSec)
        return (if (label.isEmpty()) null else dayDividerView(label)) to ds
    }

    private fun sendMessage() {
        val text = composer.input.text.toString().trim()
        if (asTask) {
            if (text.isBlank()) {
                noticeLine.text = "请填写任务目标"
                return
            }
            onCreateTask?.invoke(text) {
                if (composer.input.text.toString().trim() == text) composer.input.setText("")
            }
            return
        }
        val snap = snapshot ?: return
        if (!snap.configured) {
            noticeLine.text = "频道尚未连接；消息未发送。"
            return
        }
        // @所有人门闩（频道补全二期阻塞③）：只有 owner/协调者可发。
        // 本机 App 即协调者（TeamVoice.COORDINATOR_ID = "local-app"），
        // 且在快照的特权集里，本机发出的 @all 放行；若本机身份将来不
        // 再是协调者（特权集里没有本机），此处拦截并提示。服务端广播
        // 语义待定，本轮不另造工具名。
        // 机主最高权限：本机 App 操作者 @所有人恒放行，不再拦截。
        val error = TeamChatRules.validatePost(text, snap.roundsUsed)
        if (error != null) {
            noticeLine.text = error
            return
        }
        noticeLine.text = ""
        composer.input.setText("")
        // 发送后收键盘（2026-11-27 与 iOS 对齐：Funk 真机反馈——
        // 发送完输入框自动收回，双端同口径）。
        composer.input.clearFocus()
        (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(composer.input.windowToken, 0)
        val replyId = replyingTo?.messageId
        val attachment = pendingAttachmentRef
        clearReply()
        pendingAttachmentRef = null
        forceStickAfterSend = true
        if (onPostEx != null && (replyId != null || attachment != null)) {
            onPostEx.invoke(text, replyId, attachment)
        } else {
            onPost(text)
        }
    }

    fun render(rawSnapshot: TeamChannelSnapshot) {
        // 紧急修复（Funk 2026-12-24）：feed 每条消息/typing/连接变化都
        // 触发 refreshTeamChannel，调用方先渲染 loading+listMode 空快照。
        // 已有真实快照时这帧会整页重建、藏输入栏丢焦点，表现为自动
        // 刷屏、打字回退无法输入。同频道已有内容时忽略 loading 帧，
        // 保持当前界面与草稿，等真实快照增量替换；首次进入无快照
        // 时仍正常显示加载态。
        val previous = snapshot
        // 只忽略同频道刷新帧：目标频道不同的 loading 帧是切频道，
        // 必须放行显示目标频道加载态，不能被旧频道快照长期遮蔽；
        // 首次进入 previous 为空同样放行显示加载态。
        fun channelIdentityOf(snap: TeamChannelSnapshot): String =
            snap.activeChannelId.ifBlank { snap.channelId }
        // 只拦会藏输入栏的形状：同频道对话层被 loading 帧翻成列表层。
        // 同层级 loading 帧走下方缓存优先路径（typing/连接等易变头部
        // 与分段切换照常更新），不一律 return 吞掉。
        if (rawSnapshot.loading && previous != null && previous.configured &&
            !previous.loading && rawSnapshot.listMode && !previous.listMode &&
            channelIdentityOf(rawSnapshot).isNotBlank() &&
            channelIdentityOf(rawSnapshot) == channelIdentityOf(previous)
        ) return
        // 切频道草稿隔离：存回旧频道、取目标频道草稿（无则清空），
        // 避免旧草稿在目标频道被误发；切回时原样恢复。
        val incomingChannelId = channelIdentityOf(rawSnapshot)
        if (incomingChannelId.isNotBlank() && incomingChannelId != composerChannelId) {
            composerChannelId?.let { draftByChannel[it] = composer.input.text.toString() }
            composerChannelId = incomingChannelId
            val restored = draftByChannel[incomingChannelId].orEmpty()
            if (composer.input.text.toString() != restored) {
                composer.input.setText(restored)
                composer.input.setSelection(restored.length)
            }
        }
        // 270 缓存优先 + 增量不先清空：加载中的空列表不覆盖上一帧
        // 非空缓存（同频道消息/文件、频道/私聊名单）；先显缓存，
        // 网络回来后新快照自然增量替换。权威空结果照常生效。
        var snapshot = rawSnapshot
        // 271：按频道查多槽缓存，来回切频道命中各自缓存、无加载页；
        // 只补本频道缓存，绝不串台。
        val cacheChannelId = snapshot.activeChannelId.ifBlank { snapshot.channelId }
        val cachedMessages = cachedMessagesByChannel[cacheChannelId]
        if (snapshot.loading && snapshot.messages.isEmpty() &&
            !cachedMessages.isNullOrEmpty()
        ) {
            snapshot = snapshot.copy(messages = cachedMessages)
        }
        val cachedFiles = cachedFilesByChannel[cacheChannelId]
        if (!snapshot.filesLoaded && snapshot.channelFiles.isEmpty() &&
            !cachedFiles.isNullOrEmpty()
        ) {
            snapshot = snapshot.copy(channelFiles = cachedFiles)
        }
        if (snapshot.loading && snapshot.channels.isEmpty() && cachedChannels.isNotEmpty()) {
            snapshot = snapshot.copy(channels = cachedChannels)
        }
        if (snapshot.loading && snapshot.dmChannels.isEmpty() && cachedDmChannels.isNotEmpty()) {
            snapshot = snapshot.copy(dmChannels = cachedDmChannels)
        }
        // 271：权威空结果只在本页签内清缓存——文件页快照常带空
        // messages、消息页快照常带空 channelFiles，跨页签互清会让
        // 进出文件页后消息/文件又变回加载态。
        if (snapshot.messages.isNotEmpty()) {
            putChannelCache(cachedMessagesByChannel, cacheChannelId, snapshot.messages)
        } else if (!snapshot.loading && snapshot.sectionTab == 0 && !snapshot.listMode) {
            cachedMessagesByChannel.remove(cacheChannelId)
        }
        if (snapshot.channelFiles.isNotEmpty()) {
            putChannelCache(cachedFilesByChannel, cacheChannelId, snapshot.channelFiles)
        } else if (snapshot.filesLoaded && snapshot.sectionTab == 1) {
            cachedFilesByChannel.remove(cacheChannelId)
        }
        if (snapshot.channels.isNotEmpty()) cachedChannels = snapshot.channels
        if (snapshot.dmChannels.isNotEmpty()) cachedDmChannels = snapshot.dmChannels
        this.snapshot = snapshot
        // 270 文件页整页空白根因：消息流拉底后 scrollY 很大，切到
        // 内容骤减的文件/任务/列表页无人复位，ScrollView 视口停在
        // 内容下方空白区，连返回行都够不着，须重开 App。分区键
        // 变化且不在消息流时复位到顶；消息流切频道走原拉底逻辑。
        val sectionKey = "${snapshot.listMode}|${snapshot.dmMode}|" +
            "${snapshot.sectionTab}|${snapshot.activeChannelId}"
        if (sectionKey != lastSectionKey) {
            val wasSectionKey = lastSectionKey
            lastSectionKey = sectionKey
            if (wasSectionKey != null &&
                (snapshot.listMode || snapshot.sectionTab != 0)
            ) {
                messageListView.scrollView.post {
                    messageListView.scrollView.scrollTo(0, 0)
                }
            }
        }
        // 自动拉底判定要在重建内容之前取：此刻列表里还是上一帧消息，
        // 是否贴底决定新消息到达时跟不跟随（与安卓单聊 stickToBottom 同口径）。
        val stickBeforeRender = messageListView.isNearBottom()
        val flowKey = flowContextKeyOf(snapshot)
        if (flowKey == null) {
            flowContextKey = null
            scrollBottomButton.visibility = View.GONE
            scrollTopButton.visibility = View.GONE
        }
        updateTopicHint()
        val dividerNowSec = System.currentTimeMillis() / 1000.0
        val diagnostic = snapshot.connectionError?.takeIf { it.isNotBlank() }
        val certificateFailure = diagnostic?.let(::isCertificateFailure) == true
        connectionLine.text = channelConnectionStateLabel(snapshot.connectionState) +
            if (snapshot.connectionState == ChannelConnectionState.POLLING && certificateFailure) {
                " · 证书验证失败，安全连接未建立"
            } else {
                ""
            } +
            // 聚合在线数（平台席位实例登记，与 iOS 顶栏同口径）。
            snapshot.members.count { it.presenceState == "online" }
                .takeIf { it > 0 }?.let { " · $it 位 Agent 在线" }.orEmpty()
        diagnosticLine.text = diagnostic.orEmpty()
        diagnosticToggle.text = "查看连接诊断"
        // 218：去掉「第 X/3 轮」计数呈现（与 iOS 统一）；到顶提示保留。
        // 全量对齐批（Funk 2026-11-26「全部对齐」）：去掉消息流里常驻的
        // 「开始新一轮」条（iOS 无此条）——到顶提示行本身可点即解锁，
        // 与主流聊天软件「只在需要时出现」的做法一致。
        val atRoundCap = snapshot.roundsUsed >= TeamChatLimits.MAX_ROUNDS
        roundLine.text = if (atRoundCap) {
            "已到 ${TeamChatLimits.MAX_ROUNDS} 轮上限，点“开始新一轮”继续"
        } else {
            ""
        }
        roundLine.setOnClickListener(if (atRoundCap) { { onNewRound() } } else { null })
        // 临时提示：同一条通知只在首次出现后的 TTL 内显示，过期自动
        // 隐去（延迟回调负责无新快照时也清行）；新通知重新计时。
        if (snapshot.notice != lastNoticeText) {
            lastNoticeText = snapshot.notice
            lastNoticeAtMs = System.currentTimeMillis()
            noticeLine.removeCallbacks(clearNoticeRunnable)
            if (!snapshot.notice.isNullOrBlank()) {
                noticeLine.postDelayed(clearNoticeRunnable, TRANSIENT_NOTICE_TTL_MS + 50)
            }
        }
        noticeLine.text = if (
            transientNoticeVisible(lastNoticeText, lastNoticeAtMs, System.currentTimeMillis())
        ) {
            lastNoticeText.orEmpty()
        } else {
            ""
        }
        if (snapshot.typingSenderName != null) {
            typingBanner.text = "${snapshot.typingSenderName} 正在输入…"
            typingBanner.visibility = View.VISIBLE
        } else {
            typingBanner.visibility = View.GONE
        }
        syncComposerAuxOverlayVisibility()
        // 271 正文签名：只比会影响正文/固定头的内容。连接状态、诊断
        // 原文、轮次、临时提示、正在输入、成员在线态（presence）都
        // 只影响上方已更新的轻量头部行——270 把整个 snapshot 进签名，
        // 这些易变字段一跳就全量重建全部消息/文件卡，主线程卡壳
        // 假死。loading/filesLoaded 在已有缓存内容时同样归一化，
        // 后台刷新不重建、也不再闪加载字样。成员只取正文用到的
        // id+显示名（在线数已在连接行更新）。
        val bodySnapshot = snapshot.copy(
            connectionState = ChannelConnectionState.LIVE,
            connectionError = if (diagnostic != null) "diagnostic" else null,
            members = emptyList(),
            dmCandidates = emptyList(),
            roundsUsed = 0,
            notice = null,
            typingSenderName = null,
            loading = snapshot.loading && snapshot.messages.isEmpty() &&
                (!snapshot.listMode ||
                    (snapshot.channels.isEmpty() && snapshot.dmChannels.isEmpty())),
            filesLoaded = snapshot.filesLoaded || snapshot.channelFiles.isNotEmpty(),
        )
        val renderSignature = listOf<Any?>(
            bodySnapshot,
            snapshot.members.map { it.agentId to it.displayName },
            snapshot.dmCandidates.map { it.agentId to it.displayName },
            searchToolsVisible, filterSender, filterRangeIndex,
            filterKind, replyingTo, asTask, pendingAttachmentRef,
            channelListQuery,
        )
        if (!forceStickAfterSend && renderSignature == lastRenderSignature) return
        lastRenderSignature = renderSignature
        rowsInUse.clear()
        bodyContainer.removeAllViews()
        pinnedHeader.removeAllViews()
        pinnedHeader.visibility = View.GONE
        updateChannelHeader(snapshot)
        // 238 对齐批：列表层让正文容器撑满视口，空态才能与 iOS 一样
        // 垂直居中；对话层恢复包裹高度，消息滚动语义不变。
        (bodyContainer.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { lp ->
            lp.height = if (snapshot.listMode) {
                LinearLayout.LayoutParams.MATCH_PARENT
            } else {
                LinearLayout.LayoutParams.WRAP_CONTENT
            }
            bodyContainer.layoutParams = lp
        }
        // 238 全部对齐批：连接状态行位置随层级——频道对话层由
        // channelSelectorRow 挂进选择行左列（iOS workspace header
        // 同位）；其余层级回到页头下方的根位置（index 1）。
        val inChannelConversation = snapshot.configured && !snapshot.listMode && !snapshot.dmMode
        if (!inChannelConversation && connectionLine.parent !== root) {
            (connectionLine.parent as? android.view.ViewGroup)?.removeView(connectionLine)
            connectionLine.setPadding(dp(16), 0, dp(16), dp(2))
            root.addView(connectionLine, 1)
        }
        if (!snapshot.configured) {
            // 照片走查批 D：未配时只留页头与引导，对话框铬整套藏掉
            // （与 iOS 未配 Token 视图同构）；引导文案与 iOS 同文。
            setDialogChromeVisible(false, diagnostic != null)
            bodyContainer.addView(note(snapshot.setupHint))
            bodyContainer.addView(
                // 黑胶囊钮，对 iOS 黑色「前往 Agent 管理」钮（原为浅色 chip）。
                UiKit.text(context, "前往 Agent 管理", 12f, R.color.on_accent, bold = true).apply {
                    setBackgroundResource(R.drawable.bg_pill_dark)
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(10) }
                    setOnClickListener { onOpenAgentManagement() }
                },
            )
            return
        }
        if (snapshot.listMode) {
            // 第一层 = 列表页（与 iOS 同构）：分段常驻 + 名称搜索 +
            // 频道/私聊名单或空态；对话框铬（输入栏等）整套藏掉，
            // 提示行单独留着回显管理操作结果。
            setDialogChromeVisible(false, diagnostic != null)
            if (noticeLine.text.isNotBlank()) noticeLine.visibility = View.VISIBLE
            pinnedHeader.visibility = View.VISIBLE
            pinnedHeader.addView(segmentRow(snapshot))
            // 238：与 iOS 对齐——列表为空（无频道/无私聊）时不显示搜索框。
            val hasSearchableEntries = if (snapshot.dmMode) {
                snapshot.dmChannels.isNotEmpty()
            } else {
                snapshot.channels.any { it.kind != "dm" }
            }
            if (hasSearchableEntries) {
                bodyContainer.addView(channelListSearchRow())
            }
            val listContainer = UiKit.vertical(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.MATCH_PARENT,
                )
            }
            channelListContainer = listContainer
            fillChannelList(listContainer, snapshot)
            bodyContainer.addView(listContainer)
            return
        }
        // 237/270：分段（频道/私聊）与频道头常驻对话层——挂固定头
        // （滚动区外），拉底后不被卷走（旧版在滚动内容里会消失）。
        pinnedHeader.visibility = View.VISIBLE
        pinnedHeader.addView(segmentRow(snapshot))
        if (!snapshot.dmMode) {
            // 238 对齐批：频道选择行（iOS topWorkspaceHeader 同位）。
            pinnedHeader.addView(channelSelectorRow(snapshot))
        }
        // 全页化（Funk 2026-11-28 批准效果图，与 iOS 同构）：去掉常驻
        // 分段（消息/文件/任务）、成员行、工具行与消息中心条，消息
        // 占满整页；文件/任务从标题行 ⋯ 菜单进全页（页内带返回行、
        // 输入栏整套藏起，与 iOS sheet 同式）；搜索/过滤行仅在菜单
        // 开启搜索或已有搜索结果时出现；消息中心计数进 ⋯ 菜单。
        if (!snapshot.dmMode && snapshot.sectionTab == 1) {
            pinnedHeader.addView(sectionBackRow("频道文件"))
            bodyContainer.addView(filesSection(snapshot))
            setDialogChromeVisible(false, diagnostic != null)
            return
        }
        if (!snapshot.dmMode && snapshot.sectionTab == 2) {
            pinnedHeader.addView(sectionBackRow("任务列表"))
            bodyContainer.addView(tasksSection(snapshot))
            setDialogChromeVisible(false, diagnostic != null)
            return
        }
        if (!snapshot.dmMode && (searchToolsVisible || snapshot.searchResults != null)) {
            bodyContainer.addView(searchRow(snapshot))
            bodyContainer.addView(filterRow(snapshot))
        }
        if (snapshot.unreadCount > 0) {
            bodyContainer.addView(unreadRow(snapshot))
        }
        // 全量对齐批：去掉列表上方的「置顶消息」常驻卡（iOS 对话页无此卡；
        // 置顶计数仍在消息中心行内呈现）。
        if (snapshot.scheduled.isNotEmpty()) {
            bodyContainer.addView(scheduledSection(snapshot.scheduled))
        }
        val searchResults = snapshot.searchResults
        val browse = snapshot.browseMessages
        if (browse != null) {
            bodyContainer.addView(browseSection(snapshot, browse))
        } else if (searchResults != null) {
            if (searchResults.isEmpty()) {
                bodyContainer.addView(
                    messagesEmptyState("没有找到匹配的消息", "换个关键词或清除搜索条件再试"),
                )
            } else {
                // 全量对齐批：iOS 搜索结果上方无结果说明行，此处不再加。
                var searchPrevDayStart = Long.MIN_VALUE
                val searchById = searchResults.associateBy { it.id }
                searchResults.forEach { raw ->
                    val (divider, newDayStart) =
                        dayDividerIfNeeded(raw.createdAtSeconds, searchPrevDayStart, dividerNowSec)
                    searchPrevDayStart = newDayStart
                    divider?.let { bodyContainer.addView(it) }
                    val rowView = messageRow(
                        teamMessageFromChannel(raw, snapshot.trustedAttributionPosterIds),
                        replyQuoteOf(searchById, raw),
                        isOwn = raw.agentId in snapshot.selfAgentIds,
                    )
                    rowView.setOnClickListener { onJumpToMessage(raw) }
                    bodyContainer.addView(rowView)
                }
            }
        } else if (snapshot.messages.isEmpty()) {
            if (snapshot.loading) {
                bodyContainer.addView(
                    messagesEmptyState("正在加载频道…", "频道名单和消息加载完成后显示"),
                )
            } else if (snapshot.notChannelMember) {
                bodyContainer.addView(note("无权限：你不是该频道成员。"))
            } else {
                bodyContainer.addView(
                    messagesEmptyState("暂无频道消息", "在下方输入框发送消息开始协同讨论"),
                )
            }
        } else if (snapshot.activeTopicThreadRootId != null) {
            val allViews = snapshot.messages.map { teamMessageFromChannel(it, snapshot.trustedAttributionPosterIds) }
            val activeRootId = snapshot.activeTopicThreadRootId
            val topicThreads = groupTopicThreads(allViews)
            val activeThread = topicThreads.firstOrNull { it.rootMessageId == activeRootId }
            // 全量对齐批：话题横幅与 iOS 同式——单条横幅「当前话题：<话题
            // 标题>」＋右侧「返回全部」；点返回全部一次同时清话题聚焦与
            // 回复态（clearReply 内部已连带退出话题），不再分两步。
            val bannerTitle = activeThread?.topicTitle?.takeIf { it.isNotBlank() }
                ?: activeThread?.messages?.firstOrNull()?.text?.take(40)
                // 批五（6.3）：线程尚无回复时 groupTopicThreads 不成线程，
                // 横幅回退到根消息原文（与 iOS activeTopicTitle 同义、
                // 与线程标题同形：trim、换行转空格、取 30 字）。
                ?: allViews.firstOrNull { it.messageId == activeRootId }?.text
                    ?.trim()?.replace("\n", " ")?.take(30)?.takeIf { it.isNotBlank() }
                ?: "话题讨论"
            val threadHeader = UiKit.horizontal(context).apply {
                setPadding(dp(16), dp(8), dp(16), dp(8))
                setBackgroundColor(
                    androidx.core.content.ContextCompat.getColor(context, R.color.accent_soft),
                )
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(
                    UiKit.text(context, "当前话题：$bannerTitle", 12f, CommonTokens.link, bold = true).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                        )
                    },
                )
                addView(
                    UiKit.text(context, "返回全部", 12f, CommonTokens.link, bold = true).apply {
                        setPadding(dp(10), dp(2), dp(2), dp(2))
                        setOnClickListener { clearReply() }
                    },
                )
            }
            bodyContainer.addView(threadHeader)
            val msgs = activeThread?.messages ?: allViews.filter { it.messageId == activeRootId || it.replyToId == activeRootId }
            var threadPrevDayStart = Long.MIN_VALUE
            val messagesById = snapshot.messages.associateBy { it.id }
            msgs.forEach { view ->
                val (divider, newDayStart) =
                    dayDividerIfNeeded(view.createdAtSeconds, threadPrevDayStart, dividerNowSec)
                threadPrevDayStart = newDayStart
                divider?.let { bodyContainer.addView(it) }
                val raw = messagesById[view.messageId]
                bodyContainer.addView(
                    messageRow(
                        view,
                        raw?.let { replyQuoteOf(messagesById, it) },
                        isOwn = view.senderId in snapshot.selfAgentIds,
                    ),
                )
            }
        } else {
            // 221 与 iOS 对齐：主消息流平铺——不按任务分串、不加串头，
            // 每条一张卡片按时间顺序排；话题聚焦走话题分支与话题清单。
            var flowPrevDayStart = Long.MIN_VALUE
            // 271：引用与任务卡先建索引，避免逐条线性扫描 O(n^2)。
            val flowById = snapshot.messages.associateBy { it.id }
            val cardsBySource = snapshot.taskCards.groupBy { it.sourceMessageId }
            snapshot.messages.forEach { raw ->
                val (divider, newDayStart) =
                    dayDividerIfNeeded(raw.createdAtSeconds, flowPrevDayStart, dividerNowSec)
                flowPrevDayStart = newDayStart
                divider?.let { bodyContainer.addView(it) }
                val view = teamMessageFromChannel(raw, snapshot.trustedAttributionPosterIds)
                bodyContainer.addView(
                    messageRow(
                        view,
                        replyQuoteOf(flowById, raw),
                        isOwn = view.senderId in snapshot.selfAgentIds,
                    ),
                )
                // 全量对齐批一（9.17）：从本条消息关联出的任务卡就地跟在
                // 消息下方成卡（带状态与详情入口），不再只躺在任务分节。
                cardsBySource[raw.id].orEmpty()
                    .forEach { card ->
                        bodyContainer.addView(taskCardView(card, snapshot.members))
                    }
            }
        }
        // 全量对齐批：消息流不再常驻「开始新一轮」行（iOS 无此行）；
        // 轮次到顶时靠页头 roundLine 提示行点按解锁（见 render 开头）。
        // 全量对齐批一：带来源消息的关联卡已在主循环里就地跟在消息下方
        // 渲染，流末分节只收没有来源消息（或来源不在当前列表）的卡，
        // 避免同卡两现。
        val flowMessageIds = snapshot.messages.map { it.id }.toHashSet()
        val endCards = snapshot.taskCards.filter {
            it.sourceMessageId.isEmpty() || it.sourceMessageId !in flowMessageIds
        }
        if (endCards.isNotEmpty() && snapshot.sectionTab != 2) {
            bodyContainer.addView(taskCardsSection(endCards, snapshot.members))
        }
        // 配好后对话框铬整套回来（含诊断钮按有无诊断显隐）。
        setDialogChromeVisible(true, diagnostic != null)
        // 自动拉底（Funk 2026-11-28 点名缺失，补齐与 iOS 频道页同口径）：
        // 进入/切换频道或话题落到最新；贴底时新消息跟随；本人刚发送无条件拉底。
        if (flowKey != null) {
            if (flowKey != flowContextKey || forceStickAfterSend || stickBeforeRender) {
                messageListView.scrollToBottom()
            }
            flowContextKey = flowKey
        }
        forceStickAfterSend = false
        updateScrollBottomButton()
    }

    private fun unreadRow(snapshot: TeamChannelSnapshot): LinearLayout {
        val row = UiKit.horizontal(context).apply { setPadding(0, 0, 0, dp(8)) }
        row.addView(
            UiKit.text(
                context,
                if (snapshot.unreadCapped) "50+ 条未读" else "${snapshot.unreadCount} 条未读",
                12f,
                R.color.accent,
                bold = true,
            ).apply { setPadding(0, 0, dp(10), 0) },
        )
        row.addView(
            UiKit.text(context, "标为已读", 12f, CommonTokens.link, bold = true).apply {
                setBackgroundResource(R.drawable.bg_chip_accent)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener { onMarkRead() }
            },
        )
        return row
    }

    /**
     * 分段条轨道（238 对齐批）：iOS 系统分段同形——浅灰轨道＋白色
     * 选中胶囊（描边），未选中透明；全页分段（频道/私聊、消息/文件/
     * 任务、仅讨论/转为正式任务）共用这一套，禁止再用紫色 accent_soft。
     */
    private fun segmentedTrack(): LinearLayout =
        UiKit.horizontal(context).apply {
            setBackgroundResource(R.drawable.bg_segment_track)
            setPadding(dp(2), dp(2), dp(2), dp(2))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

    /** 分段单格的选中/未选中样式（与 [segmentedTrack] 配套）。 */
    private fun styleSegment(view: TextView, active: Boolean) {
        if (active) {
            view.setBackgroundResource(R.drawable.bg_segment_active)
        } else {
            view.background = null
        }
        view.setTypeface(null, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    }

    /** 「频道／私聊」分段（方案 A，Funk 2026-11-20 09:31 定；238 改 iOS 分段条形态）。 */
    private fun segmentRow(snapshot: TeamChannelSnapshot): LinearLayout {
        val outer = UiKit.horizontal(context).apply { setPadding(0, dp(2), 0, dp(8)) }
        val track = segmentedTrack()
        fun segment(label: String, active: Boolean, dm: Boolean) =
            UiKit.text(context, label, 13f, R.color.text_primary, bold = active).apply {
                gravity = android.view.Gravity.CENTER
                styleSegment(this, active)
                setPadding(dp(14), dp(6), dp(14), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f,
                )
                setOnClickListener { onToggleDmMode(dm) }
            }
        track.addView(segment("频道", !snapshot.dmMode, dm = false))
        track.addView(segment("私聊", snapshot.dmMode, dm = true))
        outer.addView(track)
        return outer
    }
    /**
     * 页头随层级更新（238 对齐批，与 iOS 同构）：列表层与频道对话层
     * 都是常驻页头 ☰＋「频道」——频道名/层级移到正文区的频道选择行
     * （见 [channelSelectorRow]，与 iOS topWorkspaceHeader 同位）；
     * 只有私聊对话层保留 ‹＋对方名（返回私聊名单）。
     */
    private fun updateChannelHeader(snapshot: TeamChannelSnapshot) {
        if (!::navButton.isInitialized || !::titleText.isInitialized) return
        if (snapshot.listMode || !snapshot.dmMode) {
            navButton.text = "☰"
            titleText.text = "频道"
            if (::subtitleText.isInitialized) subtitleText.visibility = View.GONE
        } else {
            navButton.text = "‹"
            titleText.text = snapshot.channels
                .firstOrNull { it.id == snapshot.activeChannelId }?.name
                ?.takeIf { it.isNotBlank() } ?: "频道"
            if (::subtitleText.isInitialized) subtitleText.visibility = View.GONE
        }
    }

    /**
     * 频道选择行（238 对齐批，iOS topWorkspaceHeader 同位同形）：
     * 「# 频道名 ⌄」（点开切换面板）＋层级副标，右侧 ⋯ 打开频道菜单（文件/任务/搜索/话题/日期/历史/计数/设置）。
     * 只在频道对话层出现；私聊对话层不用。
     */
    private fun channelSelectorRow(snapshot: TeamChannelSnapshot): LinearLayout {
        val row = UiKit.horizontal(context).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(6))
        }
        val name = snapshot.channels
            .firstOrNull { it.id == snapshot.activeChannelId }?.name
            ?.takeIf { it.isNotBlank() } ?: "频道"
        val left = UiKit.vertical(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
            )
        }
        val nameRow = UiKit.horizontal(context).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            setOnClickListener { onOpenChannelSwitcher() }
        }
        nameRow.addView(UiKit.text(context, "# $name", 18f, R.color.text_primary, bold = true))
        nameRow.addView(
            UiKit.text(context, "⌄", 13f, R.color.text_secondary, bold = true).apply {
                setPadding(dp(5), 0, 0, 0)
            },
        )
        left.addView(nameRow)
        if (snapshot.activeLayerLabel.isNotBlank()) {
            left.addView(
                UiKit.text(context, snapshot.activeLayerLabel, 11f, R.color.text_secondary).apply {
                    setPadding(0, dp(1), 0, 0)
                },
            )
        }
        // 连接状态行挂进左列（iOS 同位：名/层级/连接状态三行一组）；
        // 文本由 render 每轮写好，这里只换父容器。
        (connectionLine.parent as? android.view.ViewGroup)?.removeView(connectionLine)
        connectionLine.setPadding(0, dp(1), 0, 0)
        left.addView(connectionLine)
        row.addView(left)
        row.addView(
            UiKit.text(context, "⋯", 20f, R.color.text_primary, bold = true).apply {
                gravity = android.view.Gravity.CENTER
                setBackgroundResource(R.drawable.bg_circle_btn)
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
                setOnClickListener { showChannelMenu(it, snapshot) }
            },
        )
        return row
    }

    /** 标题行 ⋯ 菜单（全页化，与 iOS 同目）：文件/任务全页、搜索开关、话题、跳日期、历史开关、消息中心计数、频道设置。 */
    private fun showChannelMenu(anchor: View, snapshot: TeamChannelSnapshot) {
        val menu = android.widget.PopupMenu(context, anchor)
        menu.menu.add(0, 1, 0, "频道文件")
        menu.menu.add(0, 2, 1, "任务列表")
        menu.menu.add(0, 3, 2, "搜索消息")
        val topicCount = groupTopicThreads(
            snapshot.messages.map { teamMessageFromChannel(it, snapshot.trustedAttributionPosterIds) },
        ).size
        menu.menu.add(0, 4, 3, if (topicCount > 0) "话题列表 ($topicCount)" else "话题列表")
        menu.menu.add(0, 5, 4, "跳到日期")
        if (snapshot.showHistoryToggle) {
            menu.menu.add(0, 6, 5, if (snapshot.historyVisible) "新成员看历史：开" else "新成员看历史：关")
        }
        snapshot.messageCenter?.let { center ->
            // 计数随当前显示集（搜索/筛选结果集优先），与 iOS 同口径。
            val countScope = snapshot.searchResults ?: snapshot.messages
            val pinned = ChannelExtras.pinnedMessages(countScope).size
            menu.menu.add(0, 7, 6, "未读 ${center.unreadCount} · @我未读 ${center.unreadMentionCount} · 置顶 $pinned（按当前已加载消息统计）").isEnabled = false
        }
        menu.menu.add(0, 8, 7, "频道设置")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> onSectionTabChange(1)
                2 -> onSectionTabChange(2)
                3 -> {
                    searchToolsVisible = !searchToolsVisible
                    render(snapshot)
                }
                4 -> showTopicThreadsDialog(snapshot)
                5 -> showJumpToDateDialog()
                6 -> {
                    if (snapshot.canManageHistory) {
                        onHistoryVisibleChange(!snapshot.historyVisible)
                    } else {
                        noticeLine.text = "只有频道 owner/协调员能改“新成员看历史”开关。"
                        noticeLine.visibility = View.VISIBLE
                    }
                }
                8 -> onChannelSettings(snapshot.activeChannelId)
            }
            true
        }
        menu.show()
    }

    /** 跳到日期（原工具行同逻辑）：选一天 → onJumpToDate(当天零点秒)。 */
    private fun showJumpToDateDialog() {
        val cal = java.util.Calendar.getInstance()
        android.app.DatePickerDialog(
            context,
            { _, year, month, day ->
                val picked = java.util.Calendar.getInstance().apply {
                    set(year, month, day, 0, 0, 0)
                    set(java.util.Calendar.MILLISECOND, 0)
                }
                onJumpToDate(picked.timeInMillis / 1000)
            },
            cal.get(java.util.Calendar.YEAR),
            cal.get(java.util.Calendar.MONTH),
            cal.get(java.util.Calendar.DAY_OF_MONTH),
        ).show()
    }

    /** 文件/任务全页顶行：复用公共二级顶栏（返回 + 标题）。 */
    private fun sectionBackRow(title: String): CommonSecondaryHeader {
        val header = CommonSecondaryHeader(context)
        header.setTitle(title)
        header.setOnBack { onSectionTabChange(0) }
        return header
    }

    // ---- 第一层列表页（频道区对齐 iOS，Funk 2026-11-25 批） ----

    /** 列表页搜索过滤词（频道按名称＋成员名、私聊按名称＋成员名/角色；本机过滤，不查服务端）。 */
    private var channelListQuery: String = ""

    /** 搜索/过滤行可见性（全页化：默认收起，从标题行 ⋯ 菜单开启；已有搜索结果时强制显示）。 */
    private var searchToolsVisible: Boolean = false

    /** 列表容器（搜索输入只重填它，不整页重渲染，保住输入焦点）。 */
    private var channelListContainer: LinearLayout? = null

    /** 搜索清除钮（iOS 搜索框同位：输入非空才显示，点按清空）。 */
    private val channelListClearButton = UiKit.text(context, "✕", 14f, R.color.text_secondary).apply {
        visibility = View.GONE
        setPadding(dp(10), dp(6), dp(4), dp(6))
        setOnClickListener { channelListSearchInput.setText("") }
    }

    private val channelListSearchInput: EditText = EditText(context).apply {
        hint = "搜索频道名称、简介或消息…"
        // 全量对齐批四（1.7）：搜索框铬与 iOS 统一——放大镜图标＋框内 ✕。
        setCompoundDrawablesWithIntrinsicBounds(android.R.drawable.ic_menu_search, 0, 0, 0)
        compoundDrawablePadding = dp(6)
        inputType = InputType.TYPE_CLASS_TEXT
        minLines = 1
        maxLines = 1
        setPadding(dp(10), dp(6), dp(10), dp(6))
        addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val q = s?.toString().orEmpty()
                channelListClearButton.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
                if (q != channelListQuery) {
                    channelListQuery = q
                    val snap = snapshot
                    val box = channelListContainer
                    if (snap != null && box != null) fillChannelList(box, snap)
                }
            }
        })
    }

    private fun channelListSearchRow(): LinearLayout {
        // 跨 render 复用同一输入框：先从上一轮父容器摘下再挂新行。
        (channelListSearchInput.parent as? android.view.ViewGroup)?.removeView(channelListSearchInput)
        (channelListClearButton.parent as? android.view.ViewGroup)?.removeView(channelListClearButton)
        val row = UiKit.horizontal(context).apply { setPadding(0, 0, 0, dp(8)) }
        row.addView(
            channelListSearchInput.apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
            },
        )
        channelListClearButton.visibility =
            if (channelListSearchInput.text.isNullOrEmpty()) View.GONE else View.VISIBLE
        row.addView(channelListClearButton)
        return row
    }

    private fun fillChannelList(container: LinearLayout, snapshot: TeamChannelSnapshot) {
        container.removeAllViews()
        // 270 缓存优先：有缓存名单时 loading 只作小字提示，不整页
        // 盖掉名单；仅无任何名单时才整页加载态。
        if (snapshot.loading && snapshot.channels.isEmpty() &&
            snapshot.dmChannels.isEmpty()
        ) {
            container.addView(note("正在加载频道…"))
            return
        }
        // 271：已有缓存名单时后台刷新不加「刷新中…」字样，
        // 来回切/刷新无加载感；无名单的整页加载态在上方已处理。
        val page = if (snapshot.dmMode) dmListPage(snapshot) else channelListPage(snapshot)
        page.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.MATCH_PARENT,
        )
        container.addView(page)
    }

    /** 频道列表（第一层）：点行进对话层；空态文案与 iOS 一字不差。 */
    private fun channelListPage(snapshot: TeamChannelSnapshot): LinearLayout {
        val col = UiKit.vertical(context)
        val all = ChannelExtras.groupChannels(snapshot.channels)
        val q = channelListQuery.trim()
        val shown = if (q.isEmpty()) all
            else all.filter { ch ->
                // 全量对齐批四（1.8）：过滤域与 iOS 对齐——名称＋类别词
                // （团队频道）＋最近消息正文；原有成员名域保留（并集）。
                ch.name.contains(q, ignoreCase = true) ||
                    (if (ch.kind == "dm") "私聊" else "团队频道").contains(q, ignoreCase = true) ||
                    ch.lastMessageText.contains(q, ignoreCase = true) ||
                    ch.participantDetails.any { it.agentName.contains(q, ignoreCase = true) }
            }
        if (shown.isEmpty()) {
            col.addView(
                if (q.isEmpty()) {
                    channelListEmptyState(
                        title = "还没有频道",
                        hint = "频道是多个 Agent 协作的对话空间，可以聊天、派发任务。",
                        actionLabel = "新建频道",
                    )
                } else {
                    channelListEmptyState(
                        title = "未找到匹配的频道",
                        hint = "点击右上角「＋」可创建团队讨论频道",
                        iconDrawable = "ic_hash",
                    )
                },
            )
            return col
        }
        // 271 增删改入口可见：列表顶部常驻新建入口，不只藏在页头菜单。
        col.addView(
            UiKit.text(context, "＋ 新建频道", 14f, R.color.accent, bold = true).apply {
                setPadding(dp(4), dp(10), dp(4), dp(10))
                setOnClickListener { onCreateChannelDirect() }
            },
        )
        shown.forEach { ch -> col.addView(channelListRow(ch)) }
        return col
    }

    private fun channelListRow(ch: ChannelSummary): CommonCardRow {
        val row = CommonCardRow(context)
        val memberCount = ch.participantDetails.size.takeIf { it > 0 }
            ?: ch.participantIds.size
        row.bind(
            CommonCardRow.RowData(
                id = ch.id,
                title = "# " + ch.name + (if (ch.archived) "（已归档）" else ""),
                subtitle = if (memberCount > 0) "$memberCount 位成员" else null,
            ),
        )
        row.setOnRowClick { onSwitchChannel(ch.id) }
        row.setOnLongClickListener {
            showChannelRowMenu(ch)
            true
        }
        // 271：管理入口行内可见（改名/成员/归档/删除），不再只靠长按。
        row.addView(
            UiKit.text(context, "管理频道 ›", 12f, R.color.accent, bold = true).apply {
                setPadding(dp(4), dp(6), dp(4), dp(2))
                setOnClickListener { showChannelRowMenu(ch) }
            },
        )
        row.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(8) }
        return row
    }

    /** 频道行长按菜单（全量对齐批四：与 iOS 行长按同目——免打扰/忽略/归档；频道设置为安卓并集项在首位；免打扰走本机通知档静音值，忽略走会话级集合，归档走服务端）。 */
    private fun showChannelRowMenu(ch: ChannelSummary) {
        val snap = snapshot ?: return
        val mode = snap.channelNotifyModes[ch.id] ?: "全部消息"
        val ignored = ch.id in snap.ignoredChannelIds
        val items = arrayOf(
            "频道设置（改名/成员/删除）",
            if (mode == "静音") "取消免打扰" else "设为免打扰",
            if (ignored) "取消忽略" else "忽略消息",
            if (ch.archived) "取消归档" else "归档频道",
        )
        android.app.AlertDialog.Builder(context)
            .setTitle("# ${ch.name}")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> onChannelSettings(ch.id)
                    1 -> onSetChannelNotify(ch.id, if (mode == "静音") "全部消息" else "静音")
                    2 -> onToggleChannelIgnored(ch.id)
                    3 -> onToggleChannelArchived(ch.id, !ch.archived)
                }
            }
            .show()
    }

    /** 私聊列表（第一层）：已有私聊点行进对话层；下方是发起私聊名单（只给频道成员）。空态文案与 iOS 一字不差。 */
    private fun dmListPage(snapshot: TeamChannelSnapshot): LinearLayout {
        val col = UiKit.vertical(context)
        val q = channelListQuery.trim()
        val shown = if (q.isEmpty()) snapshot.dmChannels
            else snapshot.dmChannels.filter { dm ->
                // 全量对齐批四（2.5）：过滤域与 iOS filteredDMs 对齐——
                // 名称/对方名/角色/最近消息正文。
                dm.name.contains(q, ignoreCase = true) ||
                    dm.lastMessageText.contains(q, ignoreCase = true) ||
                    dm.participantDetails.any {
                        it.agentName.contains(q, ignoreCase = true) ||
                            (it.role?.contains(q, ignoreCase = true) == true)
                    }
            }
        if (shown.isEmpty()) {
            col.addView(
                channelListEmptyState(
                    title = "暂无私聊",
                    hint = "点右上角「＋ 新建 → 发起私聊」，与频道成员开始 1:1 私聊\n（私聊只在频道成员之间，与单 Agent 对话并存）",
                    iconDrawable = "ic_team",
                ),
            )
        } else {
            shown.forEach { dm -> col.addView(dmListRow(dm)) }
        }
        if (snapshot.dmCandidates.isNotEmpty()) {
            col.addView(
                UiKit.text(context, "发起私聊", 12f, R.color.text_secondary, bold = true).apply {
                    setPadding(0, dp(14), 0, dp(4))
                },
            )
            snapshot.dmCandidates.forEach { member ->
                col.addView(
                    UiKit.text(context, member.displayName, 14f, R.color.text_primary).apply {
                        setPadding(dp(4), dp(9), dp(4), dp(9))
                        setOnClickListener { onStartDm(member.agentId) }
                    },
                )
            }
        }
        return col
    }

    /** 私聊行（全量对齐批四 2.2：与 iOS directMessageRow 同构——圆形头像＋名称＋身份徽标＋时间／最近消息预览／对方身份行）。 */
    private fun dmListRow(dm: ChannelSummary): LinearLayout {
        val peer = dm.participantDetails.firstOrNull { !it.isSelf }
        val displayName = peer?.agentName?.takeIf { it.isNotBlank() } ?: dm.name
        val isAgent = peer?.isAgent != false
        val row = UiKit.horizontal(context).apply {
            setPadding(dp(4), dp(10), dp(4), dp(10))
            setOnClickListener { onSwitchChannel(dm.id) }
            setOnLongClickListener {
                showDmRowMenu(dm)
                true
            }
        }
        // 头像：圆形底＋名称首字（Agent 暖橙、用户蓝灰，与 iOS 同色）。
        val avatar = UiKit.text(
            context,
            displayName.trim().firstOrNull()?.toString() ?: "私",
            16f,
            R.color.on_accent,
            bold = true,
        ).apply {
            gravity = android.view.Gravity.CENTER
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(if (isAgent) 0xFFD98561.toInt() else 0xFF7394B3.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44)).apply {
                rightMargin = dp(12)
            }
        }
        row.addView(avatar)
        val col = UiKit.vertical(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleRow = UiKit.horizontal(context)
        titleRow.addView(
            UiKit.text(context, displayName, 15f, R.color.text_primary, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        titleRow.addView(
            UiKit.text(context, if (isAgent) "Agent" else "用户", 10f, R.color.text_secondary, bold = true).apply {
                setPadding(dp(6), dp(2), 0, dp(2))
            },
        )
        if (dm.lastMessageAtSeconds > 0) {
            titleRow.addView(
                UiKit.text(
                    context,
                    ChannelExtras.listTimeLabel(dm.lastMessageAtSeconds, System.currentTimeMillis() / 1000.0),
                    11f,
                    R.color.text_tertiary,
                ).apply { setPadding(dp(6), 0, 0, 0) },
            )
        }
        col.addView(titleRow)
        col.addView(
            UiKit.text(
                context,
                dm.lastMessageText.ifBlank { "暂无新消息" },
                13f,
                R.color.text_secondary,
            ).apply {
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
            },
        )
        col.addView(
            UiKit.text(context, peer?.role?.takeIf { it.isNotBlank() } ?: "私聊", 11f, R.color.text_tertiary).apply {
                setPadding(0, dp(2), 0, 0)
            },
        )
        row.addView(col)
        // 271：私聊管理入口行内可见（设置/归档/删除），不再只靠长按。
        row.addView(
            UiKit.text(context, "管理 ›", 12f, R.color.accent, bold = true).apply {
                setPadding(dp(8), dp(8), dp(4), dp(8))
                setOnClickListener { showDmRowMenu(dm) }
            },
        )
        return row
    }

    /** 私聊行长按菜单（全量对齐批四 2.6：与 iOS 行长按同目——私聊设置（安卓并集项）/免打扰/忽略消息/删除私聊）。 */
    private fun showDmRowMenu(dm: ChannelSummary) {
        val snap = snapshot ?: return
        val mode = snap.channelNotifyModes[dm.id] ?: "全部消息"
        val ignored = dm.id in snap.ignoredChannelIds
        val items = arrayOf(
            "私聊设置",
            if (mode == "静音") "取消免打扰" else "设为免打扰",
            if (ignored) "取消忽略" else "忽略消息",
            if (dm.archived) "取消归档私聊" else "归档私聊",
            "删除私聊",
        )
        android.app.AlertDialog.Builder(context)
            .setTitle(dm.name)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> onDmSettings(dm.id)
                    1 -> onSetChannelNotify(dm.id, if (mode == "静音") "全部消息" else "静音")
                    2 -> onToggleChannelIgnored(dm.id)
                    3 -> onToggleChannelArchived(dm.id, !dm.archived)
                    4 -> onCloseDm(dm.id)
                }
            }
            .show()
    }

    /**
     * 列表空态（238 对齐批，与 iOS channelEmptyState 同形）：整页
     * 垂直居中、标题 20sp、说明 14sp 居中、「新建频道」280dp 宽
     * 圆角矩形深色钮（圆角 12，非胶囊）；钮直达新建页（iOS 同行为）。
     */
    private fun channelListEmptyState(
        title: String,
        hint: String,
        actionLabel: String? = null,
        iconDrawable: String? = null,
    ): LinearLayout {
        val col = UiKit.vertical(context).apply {
            gravity = android.view.Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.MATCH_PARENT,
            )
            setPadding(dp(16), dp(40), dp(16), dp(40))
        }
        // 全量对齐批四（1.9/2.4）：空态线性图标与 iOS 同位（频道 #／私聊团队），
        // 在标题上方居中呈现；不传图标的空态保持原形。
        if (iconDrawable != null) {
            col.addView(
                UiKit.namedIcon(context, iconDrawable, 36, R.color.text_tertiary).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(10) }
                },
            )
        }
        col.addView(
            UiKit.text(context, title, 20f, R.color.text_primary, bold = true).apply {
                gravity = android.view.Gravity.CENTER
            },
        )
        col.addView(
            UiKit.text(context, hint, 14f, R.color.text_secondary).apply {
                gravity = android.view.Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(16) }
            },
        )
        if (actionLabel != null) {
            col.addView(
                UiKit.text(context, actionLabel, 16f, R.color.on_accent, bold = true).apply {
                    gravity = android.view.Gravity.CENTER
                    setBackgroundResource(R.drawable.bg_btn_dark_r12)
                    setPadding(dp(18), dp(12), dp(18), dp(12))
                    layoutParams = LinearLayout.LayoutParams(
                        dp(280),
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { topMargin = dp(16) }
                    setOnClickListener { onCreateChannelDirect() }
                },
            )
        }
        return col
    }

    /** 频道内搜索行（平台 q 搜索；结果由调用方回填快照）。 */
    private fun searchRow(snapshot: TeamChannelSnapshot): LinearLayout {
        // searchInput 跨 render 复用，先从上一轮的父容器摘下再挂新行。
        (searchInput.parent as? android.view.ViewGroup)?.removeView(searchInput)
        val row = UiKit.horizontal(context).apply { setPadding(0, 0, 0, dp(8)) }
        if (searchInput.text.toString() != snapshot.searchQuery && snapshot.searchResults == null) {
            searchInput.setText(snapshot.searchQuery)
        }
        row.addView(
            searchInput.apply {
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            },
        )
        // 全量对齐批：与 iOS 同态——无结果集时是「搜索」钮；有结果集时
        // 「搜索」钮隐去、只剩「清除」，且「话题」不带计数后缀。
        if (snapshot.searchResults == null) {
            row.addView(
                UiKit.text(
                    context, "搜索", 12f,
                    if (searchInput.text.isNullOrBlank()) R.color.text_tertiary else CommonTokens.link,
                    bold = true,
                ).apply {
                    setPadding(dp(10), dp(6), dp(4), dp(6))
                    setOnClickListener { runSearch() }
                },
            )
        }
        val topicCount = groupTopicThreads(
            snapshot.messages.map { teamMessageFromChannel(it, snapshot.trustedAttributionPosterIds) }
        ).size
        row.addView(
            UiKit.text(
                context,
                if (snapshot.searchResults == null && topicCount > 0) "话题 ($topicCount)" else "话题",
                12f, CommonTokens.link, bold = true,
            ).apply {
                setPadding(dp(10), dp(6), dp(4), dp(6))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { leftMargin = dp(6) }
                setOnClickListener { showTopicThreadsDialog(snapshot) }
            },
        )
        if (snapshot.searchResults != null) {
            row.addView(
                UiKit.text(context, "清除", 12f, R.color.text_secondary).apply {
                    setPadding(dp(10), dp(6), dp(4), dp(6))
                    setOnClickListener {
                        searchInput.setText("")
                        filterSender = null
                        filterRangeIndex = 0
                        filterKind = null
                        onClearSearch()
                    }
                },
            )
        }
        return row
    }

    // ---- №12 搜索过滤 / 工具行 / 历史浏览 / @ 选择器 ----

    private fun smallChip(label: String, first: Boolean = false, onClick: () -> Unit): TextView =
        UiKit.text(context, label, 11f, CommonTokens.link).apply {
            setPadding(dp(10), dp(5), dp(10), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = if (first) 0 else dp(6) }
            setOnClickListener { onClick() }
        }

    /** 用当前过滤状态跑一次搜索（关键词可为空：分类/成员/时间单独成搜）。 */
    private fun runSearch() {
        val (fromTs, toTs) = when (filterRangeIndex) {
            1 -> {
                val cal = java.util.Calendar.getInstance().apply {
                    set(java.util.Calendar.HOUR_OF_DAY, 0)
                    set(java.util.Calendar.MINUTE, 0)
                    set(java.util.Calendar.SECOND, 0)
                    set(java.util.Calendar.MILLISECOND, 0)
                }
                (cal.timeInMillis / 1000) to null
            }
            2 -> (System.currentTimeMillis() / 1000 - 7 * 86400) to null
            3 -> (System.currentTimeMillis() / 1000 - 30 * 86400) to null
            else -> null to null
        }
        onSearchFiltered(
            searchInput.text.toString().trim(),
            filterSender, fromTs, toTs, filterKind,
        )
    }

    /**
     * 过滤行：成员 / 时间 / 分类三枚下拉菜单（全量对齐批，与 iOS filterBar
     * 同形：点开出菜单选一项，不再点按循环）。选完即重跑搜索；选回
     * 「全部」时列表即时恢复全量（本端无 iOS 的复位不重跑问题）。
     */
    private fun filterRow(snapshot: TeamChannelSnapshot): View {
        val inner = UiKit.horizontal(context).apply { setPadding(0, 0, 0, dp(8)) }
        inner.addView(smallChip("成员：" + (filterSender ?: "全部成员"), first = true) {
            val names = snapshot.members.map { it.displayName }
                .filter { it.isNotBlank() }.distinct()
            val options = listOf<String?>(null) + names
            ListDialog.show(
                context, "成员", null,
                options.map { it ?: "全部成员" },
                selectedIndex = options.indexOf(filterSender).coerceAtLeast(0),
            ) { which ->
                filterSender = options.getOrNull(which)
                snapshot.let { render(it) }
                runSearch()
            }
        })
        val rangeLabels = listOf("全部时间", "今天", "近7天", "近30天")
        inner.addView(smallChip("时间：" + rangeLabels[filterRangeIndex]) {
            ListDialog.show(
                context, "时间", null, rangeLabels,
                selectedIndex = filterRangeIndex,
            ) { which ->
                filterRangeIndex = which
                snapshot.let { render(it) }
                runSearch()
            }
        })
        val kindLabels = listOf(null to "全部", "image" to "图片", "file" to "文件", "link" to "链接")
        val kindIndex = kindLabels.indexOfFirst { it.first == filterKind }.coerceAtLeast(0)
        inner.addView(smallChip("分类：" + kindLabels[kindIndex].second) {
            ListDialog.show(
                context, "分类", null, kindLabels.map { it.second },
                selectedIndex = kindIndex,
            ) { which ->
                filterKind = kindLabels.getOrNull(which)?.first
                snapshot.let { render(it) }
                runSearch()
            }
        })
        return HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(inner)
        }
    }

    /** 工具行（238 对齐批，与 iOS toolsBar 同形）：无「工具：」标签，跳到日期在左、新成员历史开关右对齐。 */
    /** 历史浏览窗口（搜索跳原文 / 日期跳转共用）：横幅 + 翻页 + 高亮目标。 */
    private fun browseSection(
        snapshot: TeamChannelSnapshot,
        browse: List<PlatformChannelMessage>,
    ): LinearLayout {
        val col = UiKit.vertical(context)
        col.addView(note("正在查看历史消息；点“回到最新”返回实时消息。"))
        if (snapshot.browseHasOlder) {
            col.addView(smallChip("加载更早") { onBrowseLoadOlder() })
        }
        if (browse.isEmpty()) {
            col.addView(note("这一段没有消息。"))
        }
        var highlightView: View? = null
        var browsePrevDayStart = Long.MIN_VALUE
        val browseById = browse.associateBy { it.id }
        val browseNowSec = System.currentTimeMillis() / 1000.0
        browse.forEach { raw ->
            val (divider, newDayStart) =
                dayDividerIfNeeded(raw.createdAtSeconds, browsePrevDayStart, browseNowSec)
            browsePrevDayStart = newDayStart
            divider?.let { col.addView(it) }
            val rowView = messageRow(
                teamMessageFromChannel(raw, snapshot.trustedAttributionPosterIds),
                replyQuoteOf(browseById, raw),
                isOwn = raw.agentId in snapshot.selfAgentIds,
                highlight = raw.id == snapshot.browseHighlightId,
            )
            if (raw.id == snapshot.browseHighlightId) highlightView = rowView
            col.addView(rowView)
        }
        if (snapshot.browseHasNewer) {
            col.addView(smallChip("加载更新") { onBrowseLoadNewer() })
        }
        col.addView(smallChip("回到最新") { onExitBrowse() })
        highlightView?.let { hv ->
            val scroll = messageListView.scrollView
            scroll.post {
                val hvLoc = IntArray(2)
                hv.getLocationInWindow(hvLoc)
                val scLoc = IntArray(2)
                scroll.getLocationInWindow(scLoc)
                scroll.smoothScrollTo(0, (scroll.scrollY + hvLoc[1] - scLoc[1] - dp(48)).coerceAtLeast(0))
            }
        }
        return col
    }

    /** @ 成员选择器：输入 @词 时在输入栏上方列出匹配成员，点选补全。 */
    private fun updateMentionBar() {
        val text = composer.input.text.toString()
        val caret = composer.input.selectionStart.coerceIn(0, text.length)
        var at = -1
        var i = caret - 1
        while (i >= 0) {
            val ch = text[i]
            if (ch == '@') {
                at = i
                break
            }
            if (ch == ' ' || ch == '\n') break
            i--
        }
        if (at < 0 || (at > 0 && text[at - 1] != ' ' && text[at - 1] != '\n')) {
            mentionScroller.visibility = View.GONE
            syncComposerAuxOverlayVisibility()
            return
        }
        val token = text.substring(at + 1, caret)
        val names = buildList {
            // 本机 App 操作者具备 @所有人 权限；与 iOS 候选首项保持一致。
            add("所有人")
            addAll(
                snapshot?.members?.map { it.displayName }
                    ?.filter { it.isNotBlank() }?.distinct().orEmpty()
            )
        }
        val matches = mentionCandidateMatches(names, token)
        if (matches.isEmpty()) {
            mentionScroller.visibility = View.GONE
            syncComposerAuxOverlayVisibility()
            return
        }
        mentionRangeStart = at
        mentionRangeEnd = caret
        mentionBar.removeAllViews()
        matches.forEachIndexed { index, name ->
            mentionBar.addView(
                UiKit.text(context, "@$name", MENTION_CHIP_FONT_SP, CommonTokens.link, bold = true).apply {
                    setBackgroundResource(R.drawable.bg_chip)
                    setPadding(dp(MENTION_CHIP_PADDING_H_DP), dp(MENTION_CHIP_PADDING_V_DP), dp(MENTION_CHIP_PADDING_H_DP), dp(MENTION_CHIP_PADDING_V_DP))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { if (index > 0) leftMargin = dp(6) }
                    setOnClickListener { applyMention(name) }
                },
            )
        }
        mentionScroller.visibility = View.VISIBLE
        syncComposerAuxOverlayVisibility()
    }

    private fun applyMention(name: String) {
        val text = composer.input.text.toString()
        if (mentionRangeStart < 0 || mentionRangeEnd < mentionRangeStart) return
        val end = mentionRangeEnd.coerceAtMost(text.length)
        val newText = text.substring(0, mentionRangeStart) + "@" + name + " " +
            text.substring(end)
        composer.input.setText(newText)
        composer.input.setSelection(
            (mentionRangeStart + name.length + 2).coerceAtMost(newText.length),
        )
        mentionScroller.visibility = View.GONE
        syncComposerAuxOverlayVisibility()
    }

    private fun showTopicThreadsDialog(snapshot: TeamChannelSnapshot) {
        val allViews = snapshot.messages.map { teamMessageFromChannel(it, snapshot.trustedAttributionPosterIds) }
        val topicThreads = groupTopicThreads(allViews)
        if (topicThreads.isEmpty()) {
            noticeLine.text = "当前频道暂无自由话题。点击任意消息下的「话题」即可发起。"
            return
        }
        // 全量对齐批：与 iOS 话题 sheet 同式——标题「自由话题列表」，条目
        // 标题／N 条消息／发送者预览；抽屉条目复用公共 CommonDrawerSheet。
        val dialog = android.app.Dialog(context)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val sheet = UiKit.vertical(context).apply {
            setBackgroundResource(R.drawable.bg_channel_sheet)
            setPadding(dp(20), dp(16), dp(20), dp(20))
        }
        sheet.addView(UiKit.text(context, "自由话题列表", 17f, R.color.text_primary, bold = true))
        val drawer = CommonDrawerSheet(context)
        val drawerThreads = topicThreadDrawerMap(topicThreads)
        if (drawerThreads.isEmpty()) {
            noticeLine.text = "当前频道暂无自由话题。点击任意消息下的「话题」即可发起。"
            return
        }
        drawer.setOnItemSelected { item ->
            val thread = drawerThreads[item.id] ?: return@setOnItemSelected
            dialog.dismiss()
            onSelectTopicThread(topicThreadDrawerId(thread))
            thread.messages.firstOrNull()?.let { root ->
                replyingTo = root
                replyBanner.text = "回复 ${root.senderName}：${root.text.take(30)}"
                replyBanner.visibility = View.VISIBLE
            }
        }
        drawer.render(
            drawerThreads.map { (drawerId, thread) ->
                val root = thread.messages.firstOrNull()
                val preview = root?.let { "${it.senderName}：${it.text.take(40)}" }
                CommonDrawerSheet.DrawerItem(
                    id = drawerId,
                    label = thread.topicTitle ?: "话题讨论",
                    subtitle = listOf("${thread.messages.size} 条消息", preview)
                        .filterNotNull()
                        .joinToString(" · "),
                )
            },
        )
        sheet.addView(drawer)
        dialog.setContentView(sheet)
        dialog.show()
        dialog.window?.let { window ->
            window.setBackgroundDrawable(
                android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT),
            )
            window.setGravity(android.view.Gravity.BOTTOM)
            window.setLayout(
                android.view.WindowManager.LayoutParams.MATCH_PARENT,
                android.view.WindowManager.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    /** 218 分段二（与 iOS 的消息/文件/任务分段同位同名；220 改分段条形态，与 iOS 同形）。 */
    /**
     * 文件分段（全量对齐批，与 iOS 文件页签同结构）：「频道文件汇总 (N)」
     * 标题 + 条目；空态文案与 iOS 同文「暂无共享文件」。条目仍是服务端
     * kind 过滤拉回的文件类消息（引用制呈现同消息行）。
     */
    private fun filesSection(snapshot: TeamChannelSnapshot): LinearLayout {
        val col = UiKit.vertical(context)
        // 全量对齐批（10.8）：网盘适配器卡与 iOS 文件页签同构——四家
        // 服务商均如实标「待开发」（入口先行、未实现不冒充，产品既定
        // 口径）；iOS 侧该卡同样为待开发状态。
        val driveCard = UiKit.vertical(context).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(10) }
        }
        driveCard.addView(
            UiKit.text(context, "统一网盘适配器", 13f, R.color.text_secondary, bold = true),
        )
        listOf("Google Drive", "OneDrive", "WebDAV", "Cloudreve")
            .chunked(2)
            .forEach { pair ->
                val rowLayout = UiKit.horizontal(context).apply {
                    setPadding(0, dp(6), 0, 0)
                }
                pair.forEach { name ->
                    val cell = UiKit.vertical(context).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                        )
                    }
                    cell.addView(UiKit.text(context, name, 12f, R.color.text_primary))
                    cell.addView(UiKit.text(context, "待开发", 11f, R.color.text_tertiary))
                    rowLayout.addView(cell)
                }
                if (pair.size == 1) {
                    rowLayout.addView(
                        View(context).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                            )
                        },
                    )
                }
                driveCard.addView(rowLayout)
            }
        col.addView(driveCard)
        col.addView(
            UiKit.text(
                context, "频道文件汇总 (${snapshot.channelFiles.size})",
                12f, R.color.text_primary, bold = true,
            ).apply { setPadding(0, 0, 0, dp(6)) },
        )
        // 270/271 缓存优先：已有文件直接显，后台刷新不加加载字样；
        // 仅无任何文件且未加载完时才显示加载提示。
        if (!snapshot.filesLoaded && snapshot.channelFiles.isEmpty()) {
            col.addView(note("正在加载频道文件…"))
        }
        if (snapshot.channelFiles.isNotEmpty()) {
            snapshot.channelFiles.forEach { raw ->
                col.addView(channelFileRow(raw))
            }
        } else if (snapshot.filesLoaded) {
            col.addView(note("暂无共享文件"))
        }
        return col
    }

    /** 频道文件条目解析结果（与 iOS channelFileEntry 同口径）。 */
    private data class ChannelFileEntry(
        val name: String,
        val sizeText: String,
        val linkUrl: String?,
        val projectName: String?,
    )

    private fun parseChannelFileEntry(raw: PlatformChannelMessage): ChannelFileEntry {
        val ref = raw.attachmentRef?.trim().orEmpty()
        var name = ""
        var sizeText = ""
        var linkUrl: String? = null
        var projectName: String? = null
        if (ref.startsWith("{")) {
            runCatching {
                val obj = org.json.JSONObject(ref)
                name = obj.optString("name")
                val url = obj.optString("url")
                if (url.isNotBlank()) {
                    linkUrl = url
                    if (name.isBlank()) name = url
                }
                projectName = obj.optString("project").trim().ifBlank { null }
                val size = obj.optLong("size", 0L)
                if (size > 0) sizeText = formatFileBytes(size)
            }
        }
        if (linkUrl == null && (ref.startsWith("http://") || ref.startsWith("https://"))) {
            linkUrl = ref
        }
        if (name.isBlank() && !ref.startsWith("{")) name = ref
        if (name.isBlank()) name = raw.text.take(30).ifBlank { "附件" }
        return ChannelFileEntry(name, sizeText, linkUrl, projectName)
    }

    private fun formatFileBytes(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
        bytes >= 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun fileToast(text: String) {
        android.widget.Toast.makeText(
            context, text, android.widget.Toast.LENGTH_SHORT,
        ).show()
    }

    /**
     * 文件分段条目（全量对齐批二，与 iOS 文件行同构）：文件名＋
     * 大小·上传者·时间元信息＋关联项目胶囊；点按出动作菜单——
     * 打开引用／下载（仅链接型）／分享链接或复制引用／从频道移除，
     * 动作按引用类型显隐，不做空按钮。
     */
    /** 271：文件行复用（见 fileRowCache）；内容变了键就变、自动新建。 */
    private fun channelFileRow(raw: PlatformChannelMessage): LinearLayout {
        // 显式字段键：不依赖消息对象本身的 equals 实现。
        val key = listOf<Any?>(
            raw.id, raw.agentName, raw.text, raw.createdAtSeconds, raw.attachmentRef,
        )
        val cached = fileRowCache[key]
        if (cached != null && cached !in rowsInUse) {
            // 文件行挂在 section 容器里，整页重建后 parent 仍是旧
            // 容器（非空），复用前先摘下；本帧已用的不抢（见 rowsInUse）。
            (cached.parent as? android.view.ViewGroup)?.removeView(cached)
            rowsInUse += cached
            return cached
        }
        val row = buildChannelFileRow(raw)
        rowsInUse += row
        if (cached == null) {
            fileRowCache[key] = row
            trimRowCache(fileRowCache)
        }
        return row
    }

    private fun buildChannelFileRow(raw: PlatformChannelMessage): LinearLayout {
        val entry = parseChannelFileEntry(raw)
        val row = UiKit.vertical(context).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
        }
        row.addView(UiKit.text(context, entry.name, 13f, R.color.text_primary, bold = true))
        val timeText = if (raw.createdAtSeconds > 0) {
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                .format(Date((raw.createdAtSeconds * 1000).toLong()))
        } else {
            ""
        }
        val meta = listOf(entry.sizeText, raw.agentName, timeText)
            .filter { it.isNotBlank() }.joinToString(" · ")
        if (meta.isNotBlank()) {
            row.addView(UiKit.text(context, meta, 10f, R.color.text_tertiary))
        }
        entry.projectName?.let { project ->
            row.addView(
                UiKit.text(context, project, 10f, R.color.text_secondary).apply {
                    setBackgroundResource(R.drawable.bg_chip)
                    setPadding(dp(6), dp(2), dp(6), dp(2))
                },
            )
        }
        row.setOnClickListener { showChannelFileActions(raw, entry) }
        return row
    }

    private fun showChannelFileActions(
        raw: PlatformChannelMessage,
        entry: ChannelFileEntry,
    ) {
        val ref = raw.attachmentRef?.trim().orEmpty()
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        labels += "打开引用"
        actions += {
            if (entry.linkUrl != null) {
                // 一包 C 诊断：打开链接外部进程，形态一不覆盖、TUN 捕获。
                GatewayTrafficDiag.recordSurface(
                    GatewayTrafficSource.OPEN_LINK, entry.linkUrl,
                )
                runCatching {
                    context.startActivity(
                        android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(entry.linkUrl),
                        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }.onFailure { fileToast("没有可打开此链接的应用") }
            } else {
                android.app.AlertDialog.Builder(context)
                    .setTitle("附件引用")
                    .setMessage(ref.ifBlank { "（空引用）" })
                    .setPositiveButton("复制引用") { _, _ ->
                        copyFileText(ref)
                        fileToast("已复制引用")
                    }
                    .setNegativeButton("关闭", null)
                    .show()
            }
        }
        if (entry.linkUrl != null) {
            labels += "下载到本地"
            actions += { downloadChannelFile(entry) }
            labels += "分享链接"
            actions += {
                val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(android.content.Intent.EXTRA_TEXT, entry.linkUrl)
                }
                context.startActivity(
                    android.content.Intent.createChooser(send, "分享链接")
                        .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        } else {
            labels += "复制引用"
            actions += {
                copyFileText(ref)
                fileToast("已复制引用")
            }
        }
        labels += "从频道移除"
        actions += {
            onRemoveChannelFile(raw.id)
            fileToast("已从频道移除")
        }
        ListDialog.show(context, "频道文件", null, labels) { which ->
            actions.getOrNull(which)?.invoke()
        }
    }

    private fun copyFileText(text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        clipboard.setPrimaryClip(
            android.content.ClipData.newPlainText("file", text),
        )
    }

    private fun downloadChannelFile(entry: ChannelFileEntry) {
        val url = entry.linkUrl ?: return
        // 一包 C 诊断：DownloadManager 系统进程下载，形态一不覆盖、TUN 捕获。
        GatewayTrafficDiag.recordSurface(GatewayTrafficSource.DOWNLOAD, url)
        runCatching {
            val request = android.app.DownloadManager.Request(android.net.Uri.parse(url))
                .setTitle(entry.name)
                .setNotificationVisibility(
                    android.app.DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED,
                )
                .setDestinationInExternalPublicDir(
                    android.os.Environment.DIRECTORY_DOWNLOADS, entry.name,
                )
            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE)
                as android.app.DownloadManager
            dm.enqueue(request)
            fileToast("已开始下载：${entry.name}")
        }.onFailure { fileToast("下载失败：${it.message ?: "未知错误"}") }
    }

    /**
     * 任务分段（缺口如实记录，218）：服务端没有按频道的任务接口，
     * 这里只显示本机从本频道派发的任务卡（本会话回显，与 iOS 读本机
     * 任务同口径）；频道历史任务无法从服务端拉取，不占位冒充。
     */
    private fun tasksSection(snapshot: TeamChannelSnapshot): LinearLayout {
        val col = UiKit.vertical(context)
        if (snapshot.dispatchAvailable) {
            col.addView(dispatchTasksSection(snapshot))
        } else {
            col.addView(note("服务端暂无按频道的任务接口：此处只显示本机从本频道派发的任务，频道历史任务无法从服务端拉取，完整任务请到任务列表查看。"))
        }
        // 全量对齐批：关联任务区与 iOS 同构——「频道关联任务 (N)」分节头 +
        // 右上「＋ 新建关联」+ iOS 同文空态；去掉原「两套账」说明行。
        val header = UiKit.horizontal(context).apply { setPadding(0, dp(10), 0, 0) }
        header.addView(
            UiKit.text(
                context, "频道关联任务 (${snapshot.taskCards.size})",
                12f, R.color.text_primary, bold = true,
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
            },
        )
        header.addView(
            UiKit.text(context, "＋ 新建关联", 12f, R.color.text_primary, bold = true).apply {
                setBackgroundResource(R.drawable.bg_chip)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener { onShowLinkTasks("") }
            },
        )
        col.addView(header)
        if (snapshot.taskCards.isEmpty()) {
            col.addView(note("当前频道暂无关联的执行任务"))
            col.addView(note("在消息中长按或点击右上角可将任务关联至频道"))
        } else {
            snapshot.taskCards.forEach { card -> col.addView(taskCardView(card, snapshot.members)) }
        }
        return col
    }

    /**
     * 一张关联/派发任务卡（全量对齐批一：与派单卡同式——标题＋状态标签、
     * 负责人/轮次/ID 元信息行、派发时间、查看详情；带 taskId 的关联卡
     * 整卡可点进派单详情，回显卡无 taskId 只展示）。
     */
    private fun taskCardView(
        card: ChannelTaskCard,
        members: List<TeamChannelMember> = emptyList(),
    ): LinearLayout {
        val cardView = UiKit.vertical(context).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(5) }
            if (card.taskId.isNotEmpty()) {
                setOnClickListener {
                    showDispatchTaskDetailDialog(
                        context, card.taskId,
                        members.map { it.agentId to it.displayName },
                    ) { onRefresh() }
                }
            }
        }
        val titleRow = UiKit.horizontal(context)
        titleRow.addView(
            UiKit.text(context, card.goal.take(200), 12f, R.color.text_primary, bold = true)
                .apply {
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                    )
                },
        )
        if (card.stateLabel.isNotBlank()) {
            titleRow.addView(
                UiKit.text(context, card.stateLabel, 11f, R.color.text_secondary, bold = true),
            )
        }
        cardView.addView(titleRow)
        val meta = mutableListOf<String>()
        if (card.assigneeName.isNotBlank()) meta += "负责人：${card.assigneeName}"
        if (card.round > 0) meta += "第 ${card.round} 轮"
        if (card.taskId.isNotEmpty()) meta += "ID：${card.taskId.take(8)}"
        if (meta.isNotEmpty()) {
            cardView.addView(
                UiKit.text(context, meta.joinToString(" · "), 10f, R.color.text_tertiary)
                    .apply { setPadding(0, dp(2), 0, 0) },
            )
        }
        val time = formatTime(card.createdAtSeconds)
        if (time.isNotBlank()) {
            cardView.addView(
                UiKit.text(context, "派发于 $time", 10f, R.color.text_tertiary)
                    .apply { setPadding(0, dp(2), 0, 0) },
            )
        }
        if (card.taskId.isNotEmpty()) {
            cardView.addView(
                UiKit.text(context, "查看详情 ›", 11f, CommonTokens.link, bold = true)
                    .apply { setPadding(0, dp(4), 0, 0) },
            )
        }
        return cardView
    }

    /**
     * 派单任务区（任务派工打通，W11）：数据来自 App 内嵌任务服务
     * （list_tasks 按 channel_id 过滤），区别于下方本机协同任务卡。
     * 派单/详情/操作都在本区内完成，动作后走 onRefresh 重建快照。
     */
    private fun dispatchTasksSection(snapshot: TeamChannelSnapshot): LinearLayout {
        val col = UiKit.vertical(context).apply { setPadding(0, 0, 0, dp(8)) }
        val header = UiKit.horizontal(context)
        header.addView(
            UiKit.text(
                context, "派单任务 (${snapshot.dispatchTasks.size})",
                12f, R.color.text_primary, bold = true,
            ).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
            },
        )
        header.addView(
            UiKit.text(context, "＋ 派单", 12f, R.color.text_primary, bold = true).apply {
                setBackgroundResource(R.drawable.bg_chip)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener {
                    showCreateDispatchTaskDialog(
                        context,
                        snapshot.activeChannelId,
                        snapshot.members.map { it.agentId to it.displayName },
                    ) { onRefresh() }
                }
            },
        )
        col.addView(header)
        if (snapshot.dispatchError != null) {
            col.addView(note("派单任务加载失败：${snapshot.dispatchError}"))
        } else if (snapshot.dispatchTasks.isEmpty()) {
            col.addView(note("本频道还没有派单任务。点「派单」把活派给一位 Agent，进度和交付会回到本频道。"))
        } else {
            for (task in snapshot.dispatchTasks) {
                col.addView(dispatchTaskCard(snapshot, task))
            }
        }
        return col
    }

    private fun dispatchTaskCard(snapshot: TeamChannelSnapshot, task: DispatchTaskItem): LinearLayout {
        val card = UiKit.vertical(context).apply {
            setBackgroundResource(R.drawable.bg_card)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
            setOnClickListener {
                showDispatchTaskDetailDialog(
                    context, task.taskId,
                    snapshot.members.map { it.agentId to it.displayName },
                ) { onRefresh() }
            }
        }
        val titleRow = UiKit.horizontal(context)
        titleRow.addView(
            UiKit.text(context, task.title, 13f, R.color.text_primary, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
            },
        )
        titleRow.addView(UiKit.text(context, task.stateLabel, 11f, R.color.text_secondary, bold = true))
        card.addView(titleRow)
        card.addView(
            UiKit.text(context, task.goal, 12f, R.color.text_secondary).apply {
                setPadding(0, dp(3), 0, 0)
                maxLines = 2
            },
        )
        val meta = StringBuilder("执行：${task.assigneeName}")
        if (task.reviewerName != null) meta.append(" · 审查：${task.reviewerName}")
        if (task.maxRounds > 1) meta.append(" · 第 ${task.round}/${task.maxRounds} 轮")
        card.addView(
            UiKit.text(context, meta.toString(), 10f, R.color.text_tertiary).apply {
                setPadding(0, dp(3), 0, 0)
            },
        )
        return card
    }

    /** 消息中心（聚合 @我 与未读；点条目不跳转，只呈现，频道补全三期）。
     *  218 计数口径 B（与 iOS 同定义同注记）：置顶并入本行；三项均为
     *  当前已加载消息内统计，行下明示范围，不冒充全局数。 */
    /** 待发定时消息区（发送前可取消，频道补全二期）。 */
    private fun scheduledSection(items: List<ScheduledChannelPost>): LinearLayout {
        val col = UiKit.vertical(context).apply { setPadding(0, 0, 0, dp(8)) }
        col.addView(UiKit.text(context, "定时发送（待发）", 12f, R.color.text_primary, bold = true))
        items.sortedBy { it.dueAtSeconds }.forEach { item ->
            val row = UiKit.horizontal(context).apply { setPadding(0, dp(3), 0, 0) }
            row.addView(
                UiKit.text(
                    context,
                    "${formatScheduledTime(item.dueAtSeconds)} 发：${item.text.take(60)}",
                    11f,
                    R.color.text_tertiary,
                ).apply {
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                },
            )
            row.addView(
                UiKit.text(context, "取消", 11f, CommonTokens.link, bold = true).apply {
                    setPadding(dp(8), dp(3), dp(8), dp(3))
                    setOnClickListener { onCancelScheduled(item.id) }
                },
            )
            col.addView(row)
        }
        return col
    }

    private fun actionChip(label: String, onClick: () -> Unit): TextView =
        UiKit.text(context, label, 10f, R.color.text_secondary).apply {
            setBackgroundResource(R.drawable.bg_chip)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { leftMargin = dp(6) }
            setOnClickListener { onClick() }
        }

    /**
     * 一条频道消息（221 与 iOS 卡片式对齐）：白卡圆角描边，头部是
     * 头像圈＋姓名（粗）＋右侧时间，其下回复引用行、正文与元信息行；
     * 动作（回复/发起话题/置顶/反应/转发/已读/撤回/删除/复制/转为
     * 正式任务）收进长按菜单，与 iOS 长按菜单同集合同顺序。
     */
    /** 271：回复引用 O(1) 查父消息，文案与 ChannelExtras.replyQuote 同口径。 */
    private fun replyQuoteOf(
        byId: Map<String, PlatformChannelMessage>,
        message: PlatformChannelMessage,
    ): String? {
        val parent = message.replyTo?.let { byId[it] } ?: return null
        val excerpt = ChannelExtras.displayText(parent).replace("\n", " ").take(40)
        return "｜回复：$excerpt"
    }

    /**
     * 271：消息行复用（见 messageRowCache）。复用前清掉搜索/浏览
     * 分支可能挂的点按跳转，长按菜单在 buildMessageRow 内按
     * message/isOwn 绑定、已进缓存键，不会串。
     */
    private fun messageRow(
        message: TeamThreadMessage,
        replyQuote: String? = null,
        isOwn: Boolean = false,
        highlight: Boolean = false,
    ): LinearLayout {
        // 显式字段键（行面 + 长按菜单用到的全部字段），不依赖
        // TeamThreadMessage 本身的 equals 实现。
        val key = listOf<Any?>(
            message.messageId, message.senderName, message.createdAtSeconds,
            message.text, message.forwardOf, message.attachmentRef,
            message.reactions, message.recalled, message.pinned,
            replyQuote, isOwn, highlight,
        )
        val cached = messageRowCache[key]
        if (cached != null && cached !in rowsInUse) {
            // 浏览/搜索行挂在 section 容器里，复用前先从旧容器摘下；
            // 本帧已挂载的同一行不抢，重复 id 走新建。
            (cached.parent as? android.view.ViewGroup)?.removeView(cached)
            cached.setOnClickListener(null)
            cached.isClickable = false
            rowsInUse += cached
            return cached
        }
        val row = buildMessageRow(message, replyQuote, isOwn, highlight)
        rowsInUse += row
        if (cached == null) {
            messageRowCache[key] = row
            trimRowCache(messageRowCache)
        }
        return row
    }

    private fun buildMessageRow(
        message: TeamThreadMessage,
        replyQuote: String? = null,
        isOwn: Boolean = false,
        highlight: Boolean = false,
    ): LinearLayout {
        val col = UiKit.vertical(context).apply {
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(
                    if (highlight) {
                        androidx.core.content.ContextCompat.getColor(context, R.color.accent_soft)
                    } else {
                        android.graphics.Color.WHITE
                    },
                )
                setStroke(dp(1), android.graphics.Color.rgb(232, 230, 225))
            }
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(4)
                bottomMargin = dp(4)
            }
        }
        // 头部：头像圈（姓名首字，颜色按姓名稳定取）＋姓名＋右侧时间。
        val header = UiKit.horizontal(context).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val avatarColors = intArrayOf(
            android.graphics.Color.rgb(110, 132, 155),
            android.graphics.Color.rgb(150, 118, 92),
            android.graphics.Color.rgb(104, 142, 110),
            android.graphics.Color.rgb(140, 110, 160),
            android.graphics.Color.rgb(96, 128, 168),
            android.graphics.Color.rgb(168, 120, 96),
        )
        val avatarColor =
            avatarColors[(message.senderName.hashCode() and Int.MAX_VALUE) % avatarColors.size]
        header.addView(
            UiKit.text(
                context,
                message.senderName.trim().take(1).uppercase(),
                13f,
                android.R.color.white,
                bold = true,
            ).apply {
                gravity = android.view.Gravity.CENTER
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(avatarColor)
                }
                layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply {
                    marginEnd = dp(8)
                }
            },
        )
        header.addView(
            UiKit.text(context, message.senderName, 14f, R.color.text_primary, bold = true),
        )
        header.addView(
            View(context).apply {
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
            },
        )
        header.addView(
            UiKit.text(context, formatTime(message.createdAtSeconds), 11f, R.color.text_tertiary),
        )
        col.addView(header)
        if (replyQuote != null) {
            col.addView(
                UiKit.text(context, replyQuote, 11f, R.color.text_tertiary)
                    .apply { setPadding(0, dp(4), 0, 0) },
            )
        }
        message.forwardOf?.takeIf { it.isNotBlank() }?.let {
            col.addView(UiKit.text(context, "转发自 $it", 10f, R.color.text_tertiary))
        }
        val rendered = ChannelMarkdownRenderer.render(message.text)
        val msgTv = UiKit.text(context, rendered, 13f, R.color.text_primary).apply {
            if (message.text.contains("http://") || message.text.contains("https://")) {
                movementMethod = android.text.method.LinkMovementMethod.getInstance()
            }
        }
        col.addView(msgTv)
        message.attachmentRef?.takeIf { it.isNotBlank() }?.let { ref ->
            col.addView(
                UiKit.text(context, "附件：$ref", 11f, CommonTokens.link).apply {
                    setPadding(0, dp(2), 0, 0)
                    setOnClickListener { onOpenAttachmentRef(ref) }
                },
            )
        }
        val reactionLine = ChannelExtras.reactionText(message.reactions)
        if (reactionLine.isNotBlank()) {
            col.addView(
                UiKit.text(context, reactionLine, 11f, R.color.text_secondary)
                    .apply { setPadding(0, dp(2), 0, 0) },
            )
        }
        // 全量对齐批：@所有人不再在正文下另起一行标签（iOS 为正文内联
        // 呈现）；发送侧的 owner/协调者门闩在 sendMessage 不变。
        if (!message.recalled) {
            col.setOnLongClickListener {
                showMessageActions(message, isOwn)
                true
            }
        }
        return col
    }

    /** 长按消息菜单（221 与 iOS 长按菜单同集合同顺序）。 */
    private fun showMessageActions(message: TeamThreadMessage, isOwn: Boolean) {
        val labels = mutableListOf<String>()
        val handlers = mutableListOf<() -> Unit>()
        fun add(label: String, handler: () -> Unit) {
            labels += label
            handlers += handler
        }
        add("回复") {
            replyingTo = message
            replyBanner.text = "回复 ${message.senderName}：${message.text.take(30)}"
            replyBanner.visibility = View.VISIBLE
        }
        add("发起话题") {
            onSelectTopicThread(message.messageId)
            replyingTo = message
            replyBanner.text = "回复 ${message.senderName}：${message.text.take(30)}"
            replyBanner.visibility = View.VISIBLE
        }
        add(if (message.pinned) "取消置顶" else "置顶") {
            onTogglePin(message.messageId, !message.pinned)
        }
        ChannelExtras.REACTION_CHOICES.take(2).forEach { emoji ->
            add(emoji) {
                val on = !ChannelExtras.myReaction(message.reactions, emoji)
                onReact(message.messageId, emoji, on)
            }
        }
        add("转发") { onForward(message) }
        add("已读情况") { onShowReaders(message.messageId) }
        if (isOwn) {
            add("撤回") { onMessageRecall(message.messageId) }
        }
        add("删除") { onMessageDelete(message.messageId) }
        add("复制文本") {
            val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                as android.content.ClipboardManager
            clipboard.setPrimaryClip(
                android.content.ClipData.newPlainText("message", message.text),
            )
        }
        // 全量对齐批：菜单项与 iOS 同名「关联任务」，打开关联现有任务单
        // （原「转为正式任务」是把消息转成新任务，与 iOS 语义不同；
        // 转任务仍可走输入栏模式分段）。
        add("关联任务") { onShowLinkTasks(message.messageId) }
        ListDialog.show(context, message.senderName, null, labels) { which ->
            handlers.getOrNull(which)?.invoke()
        }
    }

    /** 一个任务的讨论串头：任务编号 + 标题，无任务归属的写“综合讨论”。 */
    private fun threadHeaderRow(thread: TeamThread): LinearLayout {
        val row = UiKit.horizontal(context).apply { setPadding(0, dp(8), 0, dp(2)) }
        row.addView(
            UiKit.text(context, teamThreadTitle(thread), 12f, R.color.text_primary, bold = true),
        )
        return row
    }

    /** 已从频道派发的任务卡区（回显）：只展示目标与去向，状态不在频道内改。 */
    private fun taskCardsSection(
        cards: List<ChannelTaskCard>,
        members: List<TeamChannelMember> = emptyList(),
    ): LinearLayout {
        val col = UiKit.vertical(context).apply { setPadding(0, dp(10), 0, 0) }
        col.addView(
            UiKit.text(context, "已从频道派发", 14f, R.color.text_primary, bold = true),
        )
        col.addView(
            UiKit.text(
                context,
                "任务已进入任务列表，进度与结果在任务列表查看；频道内不改任务状态。",
                11f,
                R.color.text_tertiary,
            ).apply { setPadding(0, 0, 0, dp(6)) },
        )
        cards.forEach { card -> col.addView(taskCardView(card, members)) }
        return col
    }

    /**
     * 消息空态（238 对齐批，与 iOS messagesTab 空态同形）：居中大
     * 图标＋标题（17sp 半粗）＋副文案（12sp 灰），上下大留白。
     * 搜索无结果时同形换文案（iOS 同口径）。
     */
    private fun messagesEmptyState(title: String, subtitle: String): LinearLayout {
        val col = UiKit.vertical(context).apply {
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setPadding(dp(16), dp(60), dp(16), dp(60))
        }
        col.addView(
            UiKit.namedIcon(context, "ic_chat", 34, R.color.text_tertiary).apply {
            },
        )
        col.addView(
            UiKit.text(context, title, 17f, R.color.text_primary, bold = true).apply {
                gravity = android.view.Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(12) }
            },
        )
        col.addView(
            UiKit.text(context, subtitle, 12f, R.color.text_secondary).apply {
                gravity = android.view.Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(6) }
            },
        )
        return col
    }

    private fun note(text: String): TextView =
        UiKit.text(context, text, 12f, R.color.text_tertiary).apply {
            setPadding(0, dp(4), 0, dp(4))
        }

    // 批五（4.18）：定时条时间跟随系统 24 小时制设置（与 iOS 系统
    // 短时间样式同规）；消息行共用 formatTime 不动。
    private fun formatScheduledTime(createdAtSeconds: Double): String {
        if (createdAtSeconds <= 0) return ""
        return try {
            val pattern = if (android.text.format.DateFormat.is24HourFormat(context)) {
                "HH:mm"
            } else {
                "h:mm a"
            }
            SimpleDateFormat(pattern, Locale.getDefault())
                .format(Date((createdAtSeconds * 1000).toLong()))
        } catch (_: Exception) {
            ""
        }
    }

    private fun formatTime(createdAtSeconds: Double): String {
        if (createdAtSeconds <= 0) return ""
        return try {
            SimpleDateFormat("HH:mm", Locale.getDefault())
                .format(Date((createdAtSeconds * 1000).toLong()))
        } catch (_: Exception) {
            ""
        }
    }

    private fun isCertificateFailure(error: String): Boolean {
        val normalized = error.lowercase(Locale.ROOT)
        return listOf("certificate", "certpath", "trust anchor", "sslhandshake", "证书", "证书链")
            .any(normalized::contains)
    }

    /** 当前快照是否正显示消息流本体（非频道列表/文件/任务/搜索/浏览态）；
     *  是则返回其上下文标识（频道 + 话题），否则 null。 */
    private fun flowContextKeyOf(snapshot: TeamChannelSnapshot): String? {
        if (!snapshot.configured || snapshot.listMode) return null
        if (!snapshot.dmMode && snapshot.sectionTab != 0) return null
        if (snapshot.searchResults != null || snapshot.browseMessages != null) return null
        return snapshot.activeChannelId + "|" + (snapshot.activeTopicThreadRootId ?: "")
    }

    /** 滚动钮显隐：消息流内，离底显「回到最新」、离顶显「回到顶部」（与单聊同口径）。 */
    private fun updateScrollBottomButton() {
        val inFlow = flowContextKey != null
        scrollBottomButton.visibility =
            if (inFlow && !messageListView.isNearBottom()) View.VISIBLE else View.GONE
        scrollTopButton.visibility =
            if (inFlow && !messageListView.isNearTop()) View.VISIBLE else View.GONE
    }

    private fun dp(value: Int): Int = UiKit.dp(context, value)
}
