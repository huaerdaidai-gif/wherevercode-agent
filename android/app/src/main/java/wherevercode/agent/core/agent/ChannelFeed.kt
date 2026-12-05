package wherevercode.agent.core.agent

import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import wherevercode.agent.core.mcp.WsConnection

/** 频道连接状态（频道页顶栏如实显示；LIVE = WS 推送，POLLING = 断线兜底）。 */
enum class ChannelConnectionState {
    CONNECTING, LIVE, POLLING, STOPPED,
}

/** 连接状态的统一文案：频道页与设置「连接管理」摘要共用，两处不许各写一套。 */
fun channelConnectionStateLabel(state: ChannelConnectionState): String = when (state) {
    ChannelConnectionState.CONNECTING -> "○ 正在连接频道…"
    ChannelConnectionState.LIVE -> "● 直播推送（WS 已连）"
    ChannelConnectionState.POLLING -> "○ 轮询兜底（每 15 秒补读；约 45 秒后重连推送）"
    ChannelConnectionState.STOPPED -> "○ 频道未连接"
}

/**
 * 解析端点 WS 事件 JSON。`{"type":"message", "message": {...}}` 返回
 * 一条消息；hello / ping / 未知类型返回 null（调用方忽略）。
 * 消息字段与 [PlatformChannelMessage] 一一对应；id 为空的直接丢弃。
 */
fun parseChannelWsEvent(text: String): PlatformChannelMessage? {
    val obj = try {
        JSONObject(text)
    } catch (_: Exception) {
        return null
    }
    if (obj.optString("type") != "message") return null
    val msg = obj.optJSONObject("message") ?: return null
    if (msg.optString("id").isBlank()) return null
    // 与轮询同一解析口径：WS 推来的消息也带二期字段（回复/撤回/
    // 置顶/反应/附件引用/转发），否则推送与刷新看到的同一条消息不一致。
    return parsePlatformChannelMessage(msg)
}

/** 频道输入中信令事件（零 token，不调模型）。 */
data class ChannelTypingEvent(
    val channelId: String,
    val senderId: String,
    val senderName: String,
    val isTyping: Boolean = true,
)

/**
 * 解析端点 WS 正在输入信令 JSON。`{"type":"typing", "sender_id":..., "sender_name":...}`
 * 或带 agent_id/agent_name 的信令帧。其他类型返回 null。
 */
fun parseChannelTypingWsEvent(text: String): ChannelTypingEvent? {
    val obj = try {
        JSONObject(text)
    } catch (_: Exception) {
        return null
    }
    if (obj.optString("type") != "typing") return null
    val senderId = obj.optString("sender_id").ifBlank { obj.optString("agent_id") }
    if (senderId.isBlank()) return null
    val senderName = obj.optString("sender_name").ifBlank { obj.optString("agent_name", senderId) }
    val channelId = obj.optString("channel_id")
    val isTyping = if (obj.has("is_typing")) obj.optBoolean("is_typing", true) else true
    return ChannelTypingEvent(
        channelId = channelId,
        senderId = senderId,
        senderName = senderName,
        isTyping = isTyping,
    )
}

/**
 * feed 订阅重绑决策（推送主模式整改，2026-11-20）：WS 订阅绑「当前
 * 打开的频道/私聊」——已订阅频道与正在看的频道不一致（或还没订）
 * 就需要（重）绑，一致则保持现有订阅不动。纯函数，单测覆盖
 * （ChannelFeedRebindTest）。轮询不参与这个决策：它只在
 * [ChannelFeed] 内部 WS 断开时兜底，重连后自动回推送。
 */
fun channelFeedRebindNeeded(boundChannelId: String?, activeChannelId: String): Boolean =
    boundChannelId != activeChannelId

/**
 * 静默看门狗判定（频道推送修复，2026-12-06，与 iOS SilenceWatchdog
 * 同口径）：已 LIVE 的 WS 可能连着（hello 已收、ping 在应答）却几小
 * 时不推一条消息帧，而轮询兜底只在套接字报错/关闭后才跑，于是 feed
 * 永远信这个套接字。光看连接状态分不清「频道安静」与「套接字哑
 * 了」，只能靠补读验证：静默满阈值就游标轮询一次，轮询的新消息数
 * 决定是哪种情况。纯判定，单测覆盖。
 */
class SilenceWatchdog(
    private val thresholdMs: Long = DEFAULT_THRESHOLD_MS,
) {
    /**
     * 仅当 feed 处于 LIVE 且距上一条消息帧已满阈值时返回 true。
     * [lastMessageAtMs] 为 null 表示一条都没到过——刚连上却从未
     * 交付的套接字同样值得验证。
     */
    fun shouldCatchUp(nowMs: Long, lastMessageAtMs: Long?, isLive: Boolean): Boolean {
        if (!isLive) return false
        val last = lastMessageAtMs ?: return true
        return nowMs - last >= thresholdMs
    }

    companion object {
        const val DEFAULT_THRESHOLD_MS: Long = 60_000L
    }
}

/** 一条频道消息 → 落盘 JSON（字段名与 [parsePlatformChannelMessage] 读取口径一致）。 */
private fun channelMessageToJson(message: PlatformChannelMessage): JSONObject {
    val obj = JSONObject()
    obj.put("id", message.id)
    obj.put("agent_id", message.agentId)
    obj.put("agent_name", message.agentName)
    obj.put("text", message.text)
    obj.put("created_at", message.createdAtSeconds)
    message.replyTo?.let { obj.put("reply_to", it) }
    obj.put("recalled", message.recalled)
    obj.put("pinned", message.pinned)
    if (message.reactions.isNotEmpty()) {
        val array = JSONArray()
        for (reaction in message.reactions) {
            array.put(
                JSONObject().apply {
                    put("emoji", reaction.emoji)
                    put("count", reaction.count)
                    put("mine", reaction.mine)
                },
            )
        }
        obj.put("reactions", array)
    }
    message.attachmentRef?.let { obj.put("attachment_ref", it) }
    message.forwardOf?.let { obj.put("forward_of", it) }
    message.mentions?.let { mentions ->
        val array = JSONArray()
        for (id in mentions) array.put(id)
        obj.put("mentions", array)
    }
    obj.put("mentions_all", message.mentionsAll)
    return obj
}

/**
 * 每频道一份的消息落盘缓存（频道推送修复，2026-12-06，与 iOS
 * ChannelMessageDiskStore 同口径）：消息以 JSON 存一个文件，旧在
 * 前、新在后，最多留最新 [MAX_STORED_MESSAGES] 条。冷启动先渲染
 * 缓存，feed 的游标轮询再捡比它更新的。文件损坏/缺失读作空——
 * 缓存只是冷启动的加速，坏了不能拖垮 feed。纯文件逻辑，单测覆盖
 * （临时目录）。
 */
class ChannelMessageDiskStore(channelId: String, directory: File) {
    private val file: File

    init {
        directory.mkdirs()
        val safe = channelId.filter { it.isLetterOrDigit() }
        val name = safe.ifEmpty { "channel" }
        file = File(directory, "channel-$name.json")
    }

    /** 读回缓存（旧在前）。文件缺失或内容损坏一律返回空列表。 */
    @Synchronized
    fun load(): List<PlatformChannelMessage> {
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (_: Exception) {
            return emptyList()
        }
        val array = try {
            JSONArray(text)
        } catch (_: Exception) {
            return emptyList()
        }
        val messages = mutableListOf<PlatformChannelMessage>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val message = parsePlatformChannelMessage(obj)
            if (message.id.isNotBlank()) messages += message
        }
        return messages
    }

    /**
     * 追加新消息：按 id 去重（已存的以先存为准，与 iOS 同口径），
     * 只留最新 [MAX_STORED_MESSAGES] 条，原子写（临时文件 + 改名）。
     * 写失败静默——落盘是尽力而为，永不拖垮消息流。
     */
    @Synchronized
    fun append(messages: List<PlatformChannelMessage>) {
        if (messages.isEmpty()) return
        val byId = LinkedHashMap<String, PlatformChannelMessage>()
        for (message in load()) byId[message.id] = message
        for (message in messages) {
            if (message.id.isNotBlank() && !byId.containsKey(message.id)) {
                byId[message.id] = message
            }
        }
        var all = byId.values.toList()
        if (all.size > MAX_STORED_MESSAGES) {
            all = all.drop(all.size - MAX_STORED_MESSAGES)
        }
        val array = JSONArray()
        for (message in all) array.put(channelMessageToJson(message))
        writeAtomically(array.toString())
    }

    private fun writeAtomically(text: String) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        try {
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {
            // 落盘失败不冒泡：feed 照常工作，只是没有冷启动历史。
        }
    }

    companion object {
        const val MAX_STORED_MESSAGES: Int = 200
    }
}

/**
 * V5 频道消息流（P3，2026-11-11）：WS 推送为主，轮询只作断线兜底。
 *
 * 规则（maintainer 19:43、21:01 两次定过：不搞过时的技术，轮询不留作主路径）：
 * - 正常时：先拉一页最新消息，再起 WS；新消息由服务端推过来，
 *   [onMessages] 在工作线程回调，调用方自己切 UI 线程。
 * - WS 一断：状态切 POLLING，每 15 秒轮询一次（after_id = 已见的
 *   最新一条，断档的消息靠游标捡回来——与 example-agent 回复游标修复
 *   同款思路），45 秒后重新连 WS；连上立刻回 LIVE。
 * - 静默看门狗（2026-12-06 推送修复，与 iOS 同口径）：WS 连着却不
 *   推消息帧时状态一直是 LIVE、轮询兜底永远轮不到。看门狗在 WS
 *   会话期间每 15 秒查一次：LIVE 且 60 秒无消息帧就游标补读一
 *   次；补到新消息 = WS 漏推实锤，关掉套接字让主循环落回轮询并
 *   重连；补不到 = 频道真安静，只重置计时（每分钟补读一次，不
 *   重连）。
 * - 落盘（同上）：交付过的消息追加进 [diskStore]（每频道一份、
 *   最新 200 条）；启动时先把缓存渲染出来、游标顶到缓存末尾，
 *   首轮轮询再捡更新的，冷启动频道不再空白等人。
 * - 去重：WS 推来的与轮询拉到的可能重叠，按 id 去重（会话内最多记
 *   1000 条，超了丢最旧的）。
 * - 本类不发消息、不标已读、不管轮次上限——那是频道页控制器的事。
 * - [stop] 后工作线程退出；[start] 幂等（已在跑时直接返回）。
 */
class ChannelFeed(
    private val channelId: String,
    private val transport: PlatformChannelTransport,
    private val wsFactory: (onText: (String) -> Unit, onClosed: (String) -> Unit) -> WsConnection,
    private val onMessages: (List<PlatformChannelMessage>) -> Unit,
    private val onConnectionChange: (ChannelConnectionState, String?) -> Unit = { _, _ -> },
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
    private val reconnectAfterMs: Long = RECONNECT_AFTER_MS,
    private val onTyping: (ChannelTypingEvent) -> Unit = {},
    private val diskStore: ChannelMessageDiskStore? = null,
    private val silenceThresholdMs: Long = SilenceWatchdog.DEFAULT_THRESHOLD_MS,
    private val watchdogCheckMs: Long = WATCHDOG_CHECK_MS,
) {
    @Volatile
    var connectionState: ChannelConnectionState = ChannelConnectionState.STOPPED
        private set

    @Volatile
    var lastError: String? = null
        private set

    @Volatile
    private var running = false

    @Volatile
    private var worker: Thread? = null

    @Volatile
    private var currentWs: WsConnection? = null

    @Volatile
    private var watchdogThread: Thread? = null

    private val seenIds = LinkedHashSet<String>()

    @Volatile
    private var lastSeenId: String? = null

    /** 最近一次交付/收到帧的时刻（WS 帧与轮询交付都算）；看门狗据此判静默。 */
    @Volatile
    private var lastMessageAtMs: Long? = null

    private val silenceWatchdog = SilenceWatchdog(silenceThresholdMs)

    fun start() {
        if (running) return
        running = true
        setState(ChannelConnectionState.CONNECTING, null)
        worker = Thread({ loop() }, "channel-feed-$channelId").also {
            it.isDaemon = true
            it.start()
        }
    }

    fun stop() {
        running = false
        currentWs?.close()
        watchdogThread?.interrupt()
        worker?.interrupt()
        setState(ChannelConnectionState.STOPPED, null)
    }

    /**
     * 回前台立即重连（№12 WS 修复）：正在轮询兜底时打断等待，让主
     * 循环马上重试 WS，而不是等满 45 秒。未启动时无操作。
     */
    fun reconnectNow() {
        if (!running) return
        if (connectionState == ChannelConnectionState.POLLING) {
            worker?.interrupt()
        }
    }

    /**
     * 整页重同步（置顶/反应/撤回等动作成功后由上层调用）：清游标与
     * 去重集后重拉最新一页，让已见消息带着最新状态再次下发——增量
     * 游标与去重本来永远不会把旧消息的状态变化带回来。调用方按 id
     * upsert；删除类动作的条目移除由调用方自己处理。
     */
    fun resync() {
        if (!running) return
        Thread({
            synchronized(seenIds) { seenIds.clear() }
            lastSeenId = null
            pollOnce()
        }, "channel-feed-resync-$channelId").also {
            it.isDaemon = true
            it.start()
        }
    }

    private fun loop() {
        deliverPersisted()
        pollOnce()
        while (running) {
            setState(ChannelConnectionState.CONNECTING, null)
            val ws = try {
                wsFactory(::onWsText) { reason -> lastError = reason }
            } catch (e: Exception) {
                lastError = (e.message ?: e.javaClass.simpleName).take(200)
                null
            }
            if (ws == null || !running) {
                pollFallback()
                continue
            }
            currentWs = ws
            startWatchdog(ws)
            try {
                ws.run(::onWsText) // 阻塞直到关闭/出错/本地 close
            } catch (e: Exception) {
                lastError = (e.message ?: e.javaClass.simpleName).take(200)
            } finally {
                stopWatchdog()
                currentWs = null
            }
            if (!running) break
            setState(ChannelConnectionState.POLLING, lastError)
            pollFallback()
        }
        setState(ChannelConnectionState.STOPPED, null)
    }

    /**
     * 冷启动先渲染落盘缓存：把缓存消息按新消息同路交付（种下去重
     * 集与游标），首轮轮询只捡比缓存更新的。不再回写落盘（它们本
     * 来就在盘上）。缓存读失败按空处理，feed 照常工作。
     */
    private fun deliverPersisted() {
        val cached = try {
            diskStore?.load()
        } catch (_: Exception) {
            null
        } ?: return
        if (cached.isEmpty()) return
        deliver(cached, persist = false)
    }

    /**
     * 静默看门狗线程（WS 会话期间存活）：每 [watchdogCheckMs] 查一
     * 次，LIVE 且静默满阈值就补读验证。补到新消息说明 WS 在漏推：
     * 关掉套接字（run() 随之返回，主循环落回轮询并重连）；补不到
     * 说明频道真安静，只重置静默计时。会话结束（套接字易主/停
     * 止）时线程自退。
     */
    private fun startWatchdog(ws: WsConnection) {
        val thread = Thread({
            while (running && currentWs === ws) {
                try {
                    Thread.sleep(watchdogCheckMs)
                } catch (_: InterruptedException) {
                    break
                }
                if (!running || currentWs !== ws) break
                if (connectionState != ChannelConnectionState.LIVE) continue
                val now = System.currentTimeMillis()
                if (!silenceWatchdog.shouldCatchUp(now, lastMessageAtMs, isLive = true)) continue
                val fresh = pollOnce()
                if (fresh > 0) {
                    try {
                        ws.close()
                    } catch (_: Exception) {
                    }
                    break
                }
                lastMessageAtMs = System.currentTimeMillis()
            }
        }, "channel-feed-watchdog-$channelId")
        thread.isDaemon = true
        watchdogThread = thread
        thread.start()
    }

    private fun stopWatchdog() {
        watchdogThread?.interrupt()
        watchdogThread = null
    }

    /** 断线兜底：轮询 [reconnectAfterMs]，到点回主循环重连 WS。 */
    private fun pollFallback() {
        val deadline = System.currentTimeMillis() + reconnectAfterMs
        while (running && System.currentTimeMillis() < deadline) {
            pollOnce()
            try {
                Thread.sleep(pollIntervalMs)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    /** 轮询一次，返回本次新交付的消息数（看门狗靠它判 WS 是否漏推）。 */
    private fun pollOnce(): Int {
        val messages = try {
            runBlocking { transport.pollMessages(channelId, lastSeenId, POLL_LIMIT) }
        } catch (e: Exception) {
            lastError = (e.message ?: e.javaClass.simpleName).take(200)
            return 0
        }
        return deliver(messages)
    }

    private fun onWsText(text: String) {
        // 任何帧都证明套接字在说话：看门狗的静默计时从这里重启，
        // 真消息落地时 deliver() 还会再记一次。
        lastMessageAtMs = System.currentTimeMillis()
        if (connectionState != ChannelConnectionState.LIVE) {
            setState(ChannelConnectionState.LIVE, null)
        }
        val typing = parseChannelTypingWsEvent(text)
        if (typing != null) {
            onTyping(typing)
            return
        }
        val message = parseChannelWsEvent(text) ?: return
        deliver(listOf(message))
    }

    /**
     * 去重 + 更新游标 + 交给调用方（调用方在工作线程收到回调），
     * 返回新交付数。交付即证明 feed 活着（轮询交付也算），看门狗
     * 计时随之重置；[persist] 为真时新消息同时落盘（冷启动缓存的
     * 回放不再回写）。
     */
    private fun deliver(messages: List<PlatformChannelMessage>, persist: Boolean = true): Int {
        if (messages.isEmpty()) return 0
        val fresh = synchronized(seenIds) {
            val picked = messages.filter { it.id.isNotBlank() && seenIds.add(it.id) }
            if (seenIds.size > MAX_SEEN_IDS) {
                val drop = seenIds.size - MAX_SEEN_IDS
                val iterator = seenIds.iterator()
                repeat(drop) { if (iterator.hasNext()) { iterator.next(); iterator.remove() } }
            }
            picked
        }
        if (fresh.isEmpty()) return 0
        lastSeenId = fresh.last().id
        lastMessageAtMs = System.currentTimeMillis()
        if (persist) {
            try {
                diskStore?.append(fresh)
            } catch (_: Exception) {
                // 落盘失败不拖垮消息流（store 内部已吞错，这里是双保险）。
            }
        }
        onMessages(fresh)
        return fresh.size
    }

    private fun setState(state: ChannelConnectionState, error: String?) {
        connectionState = state
        if (error != null) lastError = error
        onConnectionChange(state, error)
    }

    companion object {
        // 219 alignment: first-load (and fallback poll) batch cap matches
        // the iOS first-screen window of 50. At 20 the Android topic
        // count over the loaded window (2) trailed iOS (5); counting
        // rule B unifies the window only if the load size matches too.
        // The 100-message buffer cap is unchanged.
        const val POLL_LIMIT: Int = 50
        const val POLL_INTERVAL_MS: Long = 15_000L
        const val RECONNECT_AFTER_MS: Long = 45_000L
        const val MAX_SEEN_IDS: Int = 1000

        /** 看门狗检查间隔（与 iOS 同为 15 秒；静默阈值见 [SilenceWatchdog]）。 */
        const val WATCHDOG_CHECK_MS: Long = 15_000L
    }
}
